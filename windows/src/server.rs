use crate::identity::Identity;
use crate::injector::{InputBackend, InputEngine};
use crate::logging;
use crate::pairing::{
    clean_device_name, nonce_commitment, verification_code, IssuedCredentials, PairedDevices,
    PairingWindow,
};
use crate::protocol::*;
use crate::storage::{from_hex, random_bytes, to_hex};
use crate::tls::{self, TlsReader, TlsWriter};
use std::collections::HashMap;
use std::io;
use std::net::{IpAddr, Ipv4Addr, Shutdown, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{mpsc, Arc, Mutex, MutexGuard};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ConnectionStatus {
    Waiting {
        local_ip: String,
        tcp_port: u16,
    },
    Connected {
        device_name: String,
        transport: String,
        peer_addr: String,
        lock_state: LockStatePayload,
    },
}

impl ConnectionStatus {
    pub fn tooltip_text(&self) -> String {
        match self {
            ConnectionStatus::Waiting { local_ip, tcp_port } => {
                format!("Phone Key — Waiting ({}:{})", local_ip, tcp_port)
            }
            ConnectionStatus::Connected {
                device_name,
                transport,
                ..
            } => {
                let label = if transport.eq_ignore_ascii_case("usb") {
                    "USB"
                } else {
                    "Wi-Fi"
                };
                format!("Phone Key — Connected ({}): {}", label, device_name)
            }
        }
    }

    pub fn menu_status_line(&self) -> String {
        match self {
            ConnectionStatus::Waiting { .. } => "Status: Waiting for Phone...".to_string(),
            ConnectionStatus::Connected {
                device_name,
                transport,
                lock_state,
                ..
            } => {
                let label = if transport.eq_ignore_ascii_case("usb") {
                    "USB"
                } else {
                    "Wi-Fi"
                };
                if lock_state.caps_lock {
                    format!("Connected ({}): {} [CAPS]", label, device_name)
                } else {
                    format!("Connected ({}): {}", label, device_name)
                }
            }
        }
    }
}

enum OutboundMsg {
    Raw(u8, Vec<u8>),
    SwitchToUsb,
    CheckLockState,
    Shutdown,
}

struct ActiveSessionHandle {
    session_id: u64,
    transport: String,
    outbound_tx: mpsc::Sender<OutboundMsg>,
    shutdown_stream: Option<TcpStream>,
}

/// Detects the machine's primary local LAN IPv4 address (no packets are sent on the wire).
pub fn detect_local_ip() -> String {
    for probe in ["8.8.8.8:80", "1.1.1.1:80", "192.168.1.1:80", "10.0.0.1:80"] {
        if let Ok(sock) = UdpSocket::bind("0.0.0.0:0") {
            if sock.connect(probe).is_ok() {
                if let Ok(addr) = sock.local_addr() {
                    if let IpAddr::V4(v4) = addr.ip() {
                        if !v4.is_loopback() && !v4.is_unspecified() {
                            return v4.to_string();
                        }
                    }
                }
            }
        }
    }
    "127.0.0.1".to_string()
}

/// Returns the Windows PC hostname (`GetComputerNameW` with env fallback).
pub fn detect_host_name() -> String {
    #[cfg(windows)]
    {
        use windows_sys::Win32::System::SystemInformation::{
            ComputerNameNetBIOS, GetComputerNameExW,
        };
        let mut buf = [0u16; 256];
        let mut size = buf.len() as u32;
        let ok = unsafe { GetComputerNameExW(ComputerNameNetBIOS, buf.as_mut_ptr(), &mut size) };
        if ok != 0 && size > 0 {
            let name = String::from_utf16_lossy(&buf[..size as usize]);
            if !name.trim().is_empty() {
                return name;
            }
        }
    }

    if let Ok(name) = std::env::var("COMPUTERNAME") {
        if !name.trim().is_empty() {
            return name;
        }
    }
    if let Ok(name) = std::env::var("HOSTNAME") {
        if !name.trim().is_empty() {
            return name;
        }
    }
    "Windows-PC".to_string()
}

pub struct ServerOptions {
    pub bind_ip: IpAddr,
    pub tcp_port: u16,
    pub udp_port: u16,
    pub host_name: String,
    /// Silence tolerated while the phone holds a key down.
    pub held_key_timeout: Duration,
    /// Silence tolerated otherwise.
    pub idle_timeout: Duration,
    pub lock_poll_interval: Duration,
    pub handshake_timeout: Duration,
    pub pairing_confirm_timeout: Duration,
}

impl ServerOptions {
    pub fn production(tcp_port: u16, udp_port: u16) -> Self {
        Self {
            bind_ip: IpAddr::V4(Ipv4Addr::UNSPECIFIED),
            tcp_port,
            udp_port,
            host_name: detect_host_name(),
            held_key_timeout: Duration::from_millis(HELD_KEY_TIMEOUT_MS),
            idle_timeout: Duration::from_millis(IDLE_TIMEOUT_MS),
            lock_poll_interval: Duration::from_millis(LOCK_POLL_INTERVAL_MS),
            handshake_timeout: Duration::from_millis(HANDSHAKE_TIMEOUT_MS),
            pairing_confirm_timeout: Duration::from_millis(PAIRING_CONFIRM_TIMEOUT_MS),
        }
    }
}

/// What the person at the PC is asked before a new phone may control it.
#[derive(Debug, Clone)]
pub struct PairPrompt {
    pub device_name: String,
    pub code: String,
}

/// Who may connect, and how the user is asked about new phones.
pub struct Access {
    pub identity: Identity,
    pub devices: PairedDevices,
    /// Blocks until the person at the PC answered whether the codes match.
    pub confirm_pairing: Arc<dyn Fn(&PairPrompt) -> bool + Send + Sync>,
}

/// Connections that have not authenticated yet, in total and per address. Paired phones need one.
const MAX_PENDING_TOTAL: usize = 32;
const MAX_PENDING_PER_IP: usize = 4;
/// At most one line about rejected connections is logged per interval.
const REJECT_LOG_INTERVAL: Duration = Duration::from_secs(10);
/// Discovery blocks until a packet arrives; this only bounds shutdown if the wake-up packet is lost.
const UDP_FALLBACK_WAKE: Duration = Duration::from_secs(10);
/// First byte of every TLS connection (a handshake record).
const TLS_HANDSHAKE_BYTE: u8 = 0x16;

#[derive(Default)]
struct RejectLog {
    last: Option<Instant>,
    suppressed: u32,
}

struct SharedState<B: InputBackend> {
    access: Access,
    pairing: PairingWindow,
    pending: Mutex<HashMap<IpAddr, usize>>,
    reject_log: Mutex<RejectLog>,
    host_name: String,
    tcp_port: u16,
    held_key_timeout: Duration,
    idle_timeout: Duration,
    lock_poll_interval: Duration,
    handshake_timeout: Duration,
    pairing_confirm_timeout: Duration,
    shutdown: AtomicBool,
    next_session_id: AtomicU64,
    active_session_id: AtomicU64,
    session_mgr: Mutex<Option<ActiveSessionHandle>>,
    input_engine: Mutex<InputEngine<B>>,
    status: Mutex<ConnectionStatus>,
    on_status_change: Arc<dyn Fn() + Send + Sync>,
}

/// Counts one unauthenticated connection until it is dropped.
struct PendingSlot<B: InputBackend> {
    shared: Arc<SharedState<B>>,
    ip: IpAddr,
}

impl<B: InputBackend> Drop for PendingSlot<B> {
    fn drop(&mut self) {
        let mut pending = lock(&self.shared.pending);
        if let Some(count) = pending.get_mut(&self.ip) {
            *count -= 1;
            if *count == 0 {
                pending.remove(&self.ip);
            }
        }
    }
}

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|e| e.into_inner())
}

impl<B: InputBackend> SharedState<B> {
    fn set_status(&self, new_status: ConnectionStatus) {
        if let Ok(mut g) = self.status.lock() {
            *g = new_status;
        }
        (self.on_status_change)();
    }

    fn set_waiting(&self) {
        let local_ip = detect_local_ip();
        self.set_status(ConnectionStatus::Waiting {
            local_ip,
            tcp_port: self.tcp_port,
        });
    }

    fn release_all_keys(&self) -> usize {
        if let Ok(mut eng) = self.input_engine.lock() {
            eng.release_all()
        } else {
            0
        }
    }

    /// Ends the current session, if any, and releases its keys.
    fn drop_active_session(&self) {
        // Hold the lock throughout so a session promoted meanwhile is not switched off by mistake.
        let mut mgr = lock(&self.session_mgr);
        if let Some(old) = mgr.take() {
            self.active_session_id.store(0, Ordering::SeqCst);
            let _ = old.outbound_tx.send(OutboundMsg::Shutdown);
            if let Some(stream) = old.shutdown_stream {
                let _ = stream.shutdown(Shutdown::Both);
            }
        }
        self.release_all_keys();
        drop(mgr);
    }

    fn log_rejected(&self, message: String) {
        let mut state = lock(&self.reject_log);
        if state.last.is_some_and(|t| t.elapsed() < REJECT_LOG_INTERVAL) {
            state.suppressed += 1;
            return;
        }
        let suffix = match state.suppressed {
            0 => String::new(),
            n => format!(" ({} similar messages not shown)", n),
        };
        state.last = Some(Instant::now());
        state.suppressed = 0;
        logging::warn(format!("{}{}", message, suffix));
    }

    fn is_wifi_active(&self) -> bool {
        if let Ok(g) = self.session_mgr.lock() {
            if let Some(ref handle) = *g {
                return handle.transport.eq_ignore_ascii_case("wifi");
            }
        }
        false
    }

    fn notify_usb_reverse_ready(&self) {
        if let Ok(g) = self.session_mgr.lock() {
            if let Some(ref handle) = *g {
                if handle.transport.eq_ignore_ascii_case("wifi") {
                    logging::info(
                        "USB adb reverse ready while on Wi-Fi; sending CONTROL switch_to_usb",
                    );
                    let _ = handle.outbound_tx.send(OutboundMsg::SwitchToUsb);
                }
            }
        }
    }
}

pub struct PhoneKeyServer<B: InputBackend> {
    shared: Arc<SharedState<B>>,
    tcp_addr: SocketAddr,
    udp_addr: SocketAddr,
    tcp_thread: Option<JoinHandle<()>>,
    udp_thread: Option<JoinHandle<()>>,
}

impl<B: InputBackend> PhoneKeyServer<B> {
    pub fn start(
        options: ServerOptions,
        access: Access,
        backend: B,
        on_status_change: Arc<dyn Fn() + Send + Sync>,
    ) -> io::Result<Self> {
        let tcp_listener = TcpListener::bind((options.bind_ip, options.tcp_port))?;
        let tcp_addr = tcp_listener.local_addr()?;

        let udp_socket = UdpSocket::bind((options.bind_ip, options.udp_port))?;
        udp_socket.set_read_timeout(Some(UDP_FALLBACK_WAKE))?;
        let udp_addr = udp_socket.local_addr()?;

        let initial_ip = detect_local_ip();
        let shared = Arc::new(SharedState {
            access,
            pairing: PairingWindow::default(),
            pending: Mutex::new(HashMap::new()),
            reject_log: Mutex::new(RejectLog::default()),
            host_name: options.host_name,
            tcp_port: tcp_addr.port(),
            held_key_timeout: options.held_key_timeout,
            idle_timeout: options.idle_timeout,
            lock_poll_interval: options.lock_poll_interval,
            handshake_timeout: options.handshake_timeout,
            pairing_confirm_timeout: options.pairing_confirm_timeout,
            shutdown: AtomicBool::new(false),
            next_session_id: AtomicU64::new(1),
            active_session_id: AtomicU64::new(0),
            session_mgr: Mutex::new(None),
            input_engine: Mutex::new(InputEngine::new(backend)),
            status: Mutex::new(ConnectionStatus::Waiting {
                local_ip: initial_ip,
                tcp_port: tcp_addr.port(),
            }),
            on_status_change,
        });

        let udp_shared = Arc::clone(&shared);
        let udp_thread = thread::Builder::new()
            .name("phone-key-udp".to_string())
            .spawn(move || run_udp_discovery(udp_socket, udp_shared))?;

        let tcp_shared = Arc::clone(&shared);
        let tcp_thread = thread::Builder::new()
            .name("phone-key-tcp".to_string())
            .spawn(move || run_tcp_listener(tcp_listener, tcp_shared))?;

        logging::info(format!(
            "Phone Key server listening on TCP {} and UDP {} (host={})",
            tcp_addr, udp_addr, shared.host_name
        ));

        Ok(Self {
            shared,
            tcp_addr,
            udp_addr,
            tcp_thread: Some(tcp_thread),
            udp_thread: Some(udp_thread),
        })
    }

    pub fn tcp_addr(&self) -> SocketAddr {
        self.tcp_addr
    }

    pub fn udp_addr(&self) -> SocketAddr {
        self.udp_addr
    }

    pub fn host_name(&self) -> &str {
        &self.shared.host_name
    }

    pub fn status(&self) -> ConnectionStatus {
        self.shared
            .status
            .lock()
            .map(|g| g.clone())
            .unwrap_or_else(|_| ConnectionStatus::Waiting {
                local_ip: detect_local_ip(),
                tcp_port: self.tcp_addr.port(),
            })
    }

    pub fn release_all_keys(&self) -> usize {
        self.shared.release_all_keys()
    }

    /// Lets one new phone start pairing within `duration`.
    pub fn open_pairing(&self, duration: Duration) {
        self.shared.pairing.open(duration);
        logging::info("Pairing window opened");
    }

    pub fn paired_device_count(&self) -> usize {
        self.shared.access.devices.count()
    }

    /// Removes every paired phone and disconnects the current one.
    pub fn forget_all_devices(&self) -> Result<(), String> {
        self.shared.access.devices.forget_all()?;
        self.shared.drop_active_session();
        self.shared.set_waiting();
        logging::info("All paired phones were removed");
        Ok(())
    }

    pub fn is_wifi_active(&self) -> bool {
        self.shared.is_wifi_active()
    }

    pub fn notify_usb_reverse_ready(&self) {
        self.shared.notify_usb_reverse_ready();
    }

    pub fn wifi_active_checker(&self) -> Arc<dyn Fn() -> bool + Send + Sync> {
        let s = Arc::clone(&self.shared);
        Arc::new(move || s.is_wifi_active())
    }

    pub fn usb_reverse_notifier(&self) -> Arc<dyn Fn() + Send + Sync> {
        let s = Arc::clone(&self.shared);
        Arc::new(move || s.notify_usb_reverse_ready())
    }

    pub fn shutdown(&mut self) {
        if self.shared.shutdown.swap(true, Ordering::SeqCst) {
            return;
        }
        logging::info("Shutting down Phone Key server...");

        // Terminate active session and release all held keys immediately
        self.shared.drop_active_session();

        // Wake the blocking TCP listener and the blocking UDP receiver
        let loopback = |addr: SocketAddr| match addr.ip() {
            IpAddr::V4(v4) if v4.is_unspecified() => {
                SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), addr.port())
            }
            _ => addr,
        };
        let _ = TcpStream::connect_timeout(&loopback(self.tcp_addr), Duration::from_millis(200));
        if let Ok(waker) = UdpSocket::bind((Ipv4Addr::LOCALHOST, 0)) {
            let _ = waker.send_to(&[0], loopback(self.udp_addr));
        }

        if let Some(h) = self.tcp_thread.take() {
            let _ = h.join();
        }
        if let Some(h) = self.udp_thread.take() {
            let _ = h.join();
        }

        // Final safety release after all threads stopped
        self.shared.release_all_keys();
    }
}

impl<B: InputBackend> Drop for PhoneKeyServer<B> {
    fn drop(&mut self) {
        self.shutdown();
    }
}

fn run_udp_discovery<B: InputBackend>(socket: UdpSocket, shared: Arc<SharedState<B>>) {
    let pc_id = shared.access.identity.pc_id();
    let mut buf = [0u8; 2048];
    while !shared.shutdown.load(Ordering::Relaxed) {
        match socket.recv_from(&mut buf) {
            Ok((len, src)) => {
                if let Some(reply) = handle_udp_discover(
                    &buf[..len],
                    shared.tcp_port,
                    &shared.host_name,
                    &pc_id,
                    shared.pairing.is_open(),
                ) {
                    let _ = socket.send_to(&reply, src);
                }
            }
            Err(e)
                if matches!(
                    e.kind(),
                    io::ErrorKind::WouldBlock
                        | io::ErrorKind::TimedOut
                        | io::ErrorKind::Interrupted
                        // Windows reports this when a phone closed its socket before our reply.
                        | io::ErrorKind::ConnectionReset
                ) => {}
            Err(e) => {
                if !shared.shutdown.load(Ordering::Relaxed) {
                    logging::warn(format!("UDP discovery recv error: {}", e));
                    thread::sleep(Duration::from_secs(1));
                }
            }
        }
    }
}

/// Reserves a slot for a connection that has not authenticated yet.
fn reserve_slot<B: InputBackend>(shared: &Arc<SharedState<B>>, ip: IpAddr) -> Option<PendingSlot<B>> {
    let mut pending = lock(&shared.pending);
    if pending.values().sum::<usize>() >= MAX_PENDING_TOTAL {
        return None;
    }
    let count = pending.entry(ip).or_insert(0);
    if *count >= MAX_PENDING_PER_IP {
        return None;
    }
    *count += 1;
    drop(pending);
    Some(PendingSlot {
        shared: Arc::clone(shared),
        ip,
    })
}

fn run_tcp_listener<B: InputBackend>(listener: TcpListener, shared: Arc<SharedState<B>>) {
    loop {
        let incoming = listener.accept();
        if shared.shutdown.load(Ordering::SeqCst) {
            break;
        }
        match incoming {
            Ok((stream, peer)) => {
                let Some(slot) = reserve_slot(&shared, peer.ip()) else {
                    shared.log_rejected(format!("Too many unfinished connections from {}", peer.ip()));
                    continue;
                };
                let conn_shared = Arc::clone(&shared);
                let _ = thread::Builder::new()
                    .name(format!("phone-key-conn-{}", peer))
                    .spawn(move || handle_tcp_connection(stream, peer, conn_shared, slot));
            }
            Err(e) => {
                logging::warn(format!("TCP accept error: {}", e));
                thread::sleep(Duration::from_millis(200));
            }
        }
    }
}

/// Phones running version 1 speak unencrypted. Tell them to update; never act on what they send.
fn turn_away_version_1(stream: &mut TcpStream, host_name: &str, deadline: Instant) {
    let _ = stream.set_read_timeout(Some(Duration::from_millis(500)));
    if read_frame_before(stream, deadline).is_ok() {
        let ack = HelloAckPayload::err(host_name, ERROR_UNSUPPORTED_VERSION);
        let _ = write_json_frame(stream, FRAME_HELLO_ACK, &ack);
    }
}

fn handle_tcp_connection<B: InputBackend>(
    mut stream: TcpStream,
    peer_addr: SocketAddr,
    shared: Arc<SharedState<B>>,
    slot: PendingSlot<B>,
) {
    let peer = peer_addr.to_string();
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(shared.handshake_timeout));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(3)));

    // --- Phase 1: encryption and authentication (MUST NOT disrupt any existing session) ---
    let deadline = Instant::now() + shared.handshake_timeout;
    let mut first_byte = [0u8; 1];
    match stream.peek(&mut first_byte) {
        Ok(1) if first_byte[0] == TLS_HANDSHAKE_BYTE => {}
        Ok(1) if first_byte[0] == FRAME_HELLO => {
            shared.log_rejected(format!(
                "Phone at {} runs an old, unencrypted app version and must be updated",
                peer
            ));
            turn_away_version_1(&mut stream, &shared.host_name, deadline);
            let _ = stream.shutdown(Shutdown::Both);
            return;
        }
        _ => {
            let _ = stream.shutdown(Shutdown::Both);
            return;
        }
    }

    let Ok(raw) = stream.try_clone() else {
        return;
    };
    let tls_config = shared.access.identity.tls_config();
    let (mut reader, mut writer) = match tls::accept(raw, tls_config, deadline) {
        Ok(pair) => pair,
        Err(e) => {
            shared.log_rejected(format!("Encrypted connection from {} failed: {}", peer, e));
            let _ = stream.shutdown(Shutdown::Both);
            return;
        }
    };

    let _ = reader.set_read_timeout(shared.handshake_timeout);
    let first_frame = match read_frame_before(&mut reader, deadline) {
        Ok(f) => f,
        Err(e) => {
            shared.log_rejected(format!("Handshake read failed from {}: {}", peer, e));
            let _ = stream.shutdown(Shutdown::Both);
            return;
        }
    };

    if first_frame.frame_type == FRAME_PAIR_START {
        // Pairing is single-shot, so it does not need to keep occupying a slot.
        drop(slot);
        match pair_new_phone(&first_frame.payload, &mut reader, &mut writer, &shared) {
            Ok(name) => logging::info(format!("Paired with {:?} ({})", name, peer)),
            Err(e) => shared.log_rejected(format!("Pairing with {} not completed: {}", peer, e)),
        }
        let _ = stream.shutdown(Shutdown::Both);
        return;
    }

    let hello: HelloPayload = match (
        first_frame.frame_type,
        serde_json::from_slice(&first_frame.payload),
    ) {
        (FRAME_HELLO, Ok(h)) => h,
        _ => {
            shared.log_rejected(format!("Expected a valid HELLO from {}; closing", peer));
            let _ = stream.shutdown(Shutdown::Both);
            return;
        }
    };

    let refusal = if hello.version != PROTOCOL_VERSION {
        Some(ERROR_UNSUPPORTED_VERSION)
    } else if !shared
        .access
        .devices
        .is_authorized(&hello.device_id, &hello.token)
    {
        Some(ERROR_NOT_PAIRED)
    } else {
        None
    };
    if let Some(error) = refusal {
        shared.log_rejected(format!("Rejected {}: {}", peer, error));
        let ack = HelloAckPayload::err(&shared.host_name, error);
        let _ = write_json_frame(&mut writer, FRAME_HELLO_ACK, &ack);
        let _ = stream.shutdown(Shutdown::Both);
        return;
    }
    drop(slot);
    reader.set_deadline(None);

    let device_name = clean_device_name(&hello.device_name);
    let transport = if hello.transport.eq_ignore_ascii_case("usb") {
        "usb"
    } else {
        "wifi"
    };

    // --- Phase 2: Promote authenticated session & gracefully supersede any prior session ---
    let session_id = shared.next_session_id.fetch_add(1, Ordering::SeqCst);
    let (outbound_tx, outbound_rx) = mpsc::channel::<OutboundMsg>();

    let shutdown_stream = stream.try_clone().ok();

    let initial_locks = {
        let mut mgr = match shared.session_mgr.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };
        // "Forget Paired Phones" may have run since the first check.
        if !shared
            .access
            .devices
            .is_authorized(&hello.device_id, &hello.token)
        {
            let _ = stream.shutdown(Shutdown::Both);
            return;
        }
        let mut engine = match shared.input_engine.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };

        // Release any keys held by a superseded session atomically BEFORE promoting new session
        if let Some(old) = mgr.take() {
            logging::info(format!(
                "Superseding previous {} session (#{}) with {} session (#{} from {})",
                old.transport, old.session_id, transport, session_id, device_name
            ));
            engine.release_all();
            let _ = old.outbound_tx.send(OutboundMsg::Shutdown);
            if let Some(old_stream) = old.shutdown_stream {
                let _ = old_stream.shutdown(Shutdown::Both);
            }
        }

        shared.active_session_id.store(session_id, Ordering::SeqCst);
        let locks = engine.lock_state();

        *mgr = Some(ActiveSessionHandle {
            session_id,
            transport: transport.to_string(),
            outbound_tx: outbound_tx.clone(),
            shutdown_stream,
        });

        locks
    };

    logging::info(format!(
        "Session #{} connected: device={:?} transport={:?} peer={}",
        session_id, device_name, transport, peer
    ));

    // Send HELLO_ACK and initial LOCK_STATE synchronously before starting reader loop
    let ack = HelloAckPayload::ok(&shared.host_name, initial_locks);
    if let Err(e) = write_json_frame(&mut writer, FRAME_HELLO_ACK, &ack) {
        logging::warn(format!("Failed writing HELLO_ACK to {}: {}", peer, e));
        cleanup_session(session_id, &shared);
        let _ = stream.shutdown(Shutdown::Both);
        return;
    }
    if let Err(e) = write_json_frame(&mut writer, FRAME_LOCK_STATE, &initial_locks) {
        logging::warn(format!("Failed writing initial LOCK_STATE to {}: {}", peer, e));
        cleanup_session(session_id, &shared);
        let _ = stream.shutdown(Shutdown::Both);
        return;
    }

    shared.set_status(ConnectionStatus::Connected {
        device_name: device_name.clone(),
        transport: transport.to_string(),
        peer_addr: peer.clone(),
        lock_state: initial_locks,
    });

    // --- Phase 3: Writer + Lock-State Polling Thread ---
    let writer_shared = Arc::clone(&shared);
    let writer_transport = transport.to_string();
    let writer_peer = peer.clone();
    let writer_handle = thread::Builder::new()
        .name(format!("phone-key-writer-{}", session_id))
        .spawn(move || {
            run_session_writer(
                writer,
                outbound_rx,
                session_id,
                initial_locks,
                device_name,
                writer_transport,
                writer_peer,
                writer_shared,
            )
        })
        .ok();

    // --- Phase 4: Main Session Reader Loop ---
    // The phone sends a PING every second while a key is held and every 5 s when idle, so this
    // thread simply blocks: silence for longer than the current limit means the phone is gone.
    let mut silence_limit = Duration::ZERO;
    while !shared.shutdown.load(Ordering::Relaxed)
        && shared.active_session_id.load(Ordering::SeqCst) == session_id
    {
        let holding_keys = !lock(&shared.input_engine).active_held_keys().is_empty();
        let wanted = if holding_keys {
            shared.held_key_timeout
        } else {
            shared.idle_timeout
        };
        if wanted != silence_limit {
            silence_limit = wanted;
            if reader.set_read_timeout(silence_limit).is_err() {
                break;
            }
        }
        match read_frame(&mut reader, silence_limit) {
            Ok(frame) => {
                match frame.frame_type {
                    FRAME_PING => {
                        if frame.payload.len() == 8 {
                            let _ = outbound_tx.send(OutboundMsg::Raw(FRAME_PONG, frame.payload));
                        } else {
                            logging::warn(format!(
                                "Ignoring malformed PING with len {}",
                                frame.payload.len()
                            ));
                        }
                    }
                    FRAME_PONG => {
                        // Any frame counts as a sign of life.
                    }
                    FRAME_CONTROL => match serde_json::from_slice::<ControlPayload>(&frame.payload)
                    {
                        Ok(ctrl) => {
                            if ctrl.cmd == "release_all" {
                                if let Ok(mut engine) = shared.input_engine.lock() {
                                    if shared.active_session_id.load(Ordering::SeqCst) == session_id
                                    {
                                        engine.release_all();
                                    }
                                }
                            } else {
                                logging::info(format!("Ignoring CONTROL cmd {:?}", ctrl.cmd));
                            }
                        }
                        Err(e) => {
                            logging::warn(format!("Malformed CONTROL JSON: {}", e));
                        }
                    },
                    FRAME_KEY_EVENT => {
                        match serde_json::from_slice::<KeyEventPayload>(&frame.payload) {
                            Ok(ev) => {
                                let lock_touched = if let Ok(mut engine) =
                                    shared.input_engine.lock()
                                {
                                    if shared.active_session_id.load(Ordering::SeqCst) == session_id
                                    {
                                        engine.handle_key_event(&ev).lock_key_touched
                                    } else {
                                        false
                                    }
                                } else {
                                    false
                                };
                                if lock_touched {
                                    let _ = outbound_tx.send(OutboundMsg::CheckLockState);
                                }
                            }
                            Err(e) => {
                                logging::warn(format!("Malformed KEY_EVENT JSON: {}", e));
                            }
                        }
                    }
                    FRAME_TEXT_INPUT => {
                        match serde_json::from_slice::<TextInputPayload>(&frame.payload) {
                            Ok(ev) => {
                                if let Ok(mut engine) = shared.input_engine.lock() {
                                    if shared.active_session_id.load(Ordering::SeqCst) == session_id
                                    {
                                        engine.handle_text_input(&ev);
                                    }
                                }
                            }
                            Err(e) => {
                                logging::warn(format!("Malformed TEXT_INPUT JSON: {}", e));
                            }
                        }
                    }
                    FRAME_MACRO => match serde_json::from_slice::<MacroPayload>(&frame.payload) {
                        Ok(ev) => {
                            if let Ok(mut engine) = shared.input_engine.lock() {
                                if shared.active_session_id.load(Ordering::SeqCst) == session_id {
                                    engine.handle_macro(&ev);
                                }
                            }
                        }
                        Err(e) => {
                            logging::warn(format!("Malformed MACRO JSON: {}", e));
                        }
                    },
                    unknown => {
                        // Spec Section 3: discard unknown frame types with payload_len <= 65536
                        logging::info(format!(
                            "Discarded unknown frame_type 0x{:02X} ({} bytes)",
                            unknown,
                            frame.payload.len()
                        ));
                    }
                }
            }
            Err(FrameReadError::Timeout) => {
                logging::warn(format!(
                    "Session #{} timed out (no frames for {:?}); closing",
                    session_id, silence_limit
                ));
                break;
            }
            Err(FrameReadError::PayloadTooLarge(len)) => {
                logging::warn(format!(
                    "Session #{} violated max payload limit ({} bytes); closing immediately",
                    session_id, len
                ));
                break;
            }
            Err(FrameReadError::Eof) => {
                logging::info(format!("Session #{} disconnected cleanly (EOF)", session_id));
                break;
            }
            Err(FrameReadError::Io(e)) => {
                if shared.active_session_id.load(Ordering::SeqCst) == session_id
                    && !shared.shutdown.load(Ordering::Relaxed)
                {
                    logging::info(format!("Session #{} IO closed: {}", session_id, e));
                }
                break;
            }
        }
    }

    // --- Phase 5: Guaranteed cleanup & held-key release ---
    let _ = outbound_tx.send(OutboundMsg::Shutdown);
    let _ = stream.shutdown(Shutdown::Both);
    if let Some(h) = writer_handle {
        let _ = h.join();
    }
    cleanup_session(session_id, &shared);
}

#[allow(clippy::too_many_arguments)]
fn run_session_writer<B: InputBackend>(
    mut stream: TlsWriter,
    rx: mpsc::Receiver<OutboundMsg>,
    session_id: u64,
    mut last_locks: LockStatePayload,
    device_name: String,
    transport: String,
    peer_addr: String,
    shared: Arc<SharedState<B>>,
) {
    while !shared.shutdown.load(Ordering::Relaxed)
        && shared.active_session_id.load(Ordering::SeqCst) == session_id
    {
        let mut check_locks_now = false;
        match rx.recv_timeout(shared.lock_poll_interval) {
            Ok(OutboundMsg::Raw(ftype, payload)) => {
                if write_frame(&mut stream, ftype, &payload).is_err() {
                    break;
                }
            }
            Ok(OutboundMsg::SwitchToUsb) => {
                let ctrl = ControlPayload {
                    cmd: "switch_to_usb".to_string(),
                };
                if write_json_frame(&mut stream, FRAME_CONTROL, &ctrl).is_err() {
                    break;
                }
            }
            Ok(OutboundMsg::CheckLockState) => {
                check_locks_now = true;
            }
            Ok(OutboundMsg::Shutdown) | Err(mpsc::RecvTimeoutError::Disconnected) => {
                break;
            }
            Err(mpsc::RecvTimeoutError::Timeout) => {
                check_locks_now = true;
            }
        }

        if shared.active_session_id.load(Ordering::SeqCst) != session_id
            || shared.shutdown.load(Ordering::Relaxed)
        {
            break;
        }

        // Check lock keys once per interval, or immediately after a lock key event
        if check_locks_now {
            let current_locks = shared
                .input_engine
                .lock()
                .map(|e| e.lock_state())
                .unwrap_or(last_locks);
            if current_locks != last_locks {
                last_locks = current_locks;
                if write_json_frame(&mut stream, FRAME_LOCK_STATE, &current_locks).is_err() {
                    break;
                }
                if shared.active_session_id.load(Ordering::SeqCst) == session_id {
                    shared.set_status(ConnectionStatus::Connected {
                        device_name: device_name.clone(),
                        transport: transport.clone(),
                        peer_addr: peer_addr.clone(),
                        lock_state: current_locks,
                    });
                }
            }
        }
    }
}

fn cleanup_session<B: InputBackend>(session_id: u64, shared: &SharedState<B>) {
    let mut mgr = match shared.session_mgr.lock() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    };
    let mut engine = match shared.input_engine.lock() {
        Ok(g) => g,
        Err(e) => e.into_inner(),
    };

    if shared.active_session_id.load(Ordering::SeqCst) == session_id {
        // Only clear active state if we were NOT already superseded by a newer session
        engine.release_all();
        shared.active_session_id.store(0, Ordering::SeqCst);
        *mgr = None;
        drop(engine);
        drop(mgr);
        shared.set_waiting();
    }
}

/// Admits a new phone after both people confirmed the same code. See `pairing.rs`.
fn pair_new_phone<B: InputBackend>(
    start: &[u8],
    reader: &mut TlsReader,
    writer: &mut TlsWriter,
    shared: &SharedState<B>,
) -> Result<String, String> {
    let refuse_challenge = |writer: &mut TlsWriter, error: &str| {
        let refusal = PairChallengePayload {
            ok: false,
            error: Some(error.to_string()),
            host_name: shared.host_name.clone(),
            nonce: String::new(),
        };
        let _ = write_json_frame(writer, FRAME_PAIR_CHALLENGE, &refusal);
        Err(error.to_string())
    };
    let refuse_result = |writer: &mut TlsWriter, error: &str| {
        let refusal = PairResultPayload {
            ok: false,
            error: Some(error.to_string()),
            device_id: String::new(),
            token: String::new(),
        };
        let _ = write_json_frame(writer, FRAME_PAIR_RESULT, &refusal);
        Err(error.to_string())
    };

    let start: PairStartPayload =
        serde_json::from_slice(start).map_err(|e| format!("malformed request: {}", e))?;
    if start.version != PROTOCOL_VERSION {
        return refuse_challenge(writer, ERROR_UNSUPPORTED_VERSION);
    }
    // From here on the window is used up, whatever happens next.
    if !shared.pairing.take() {
        return refuse_challenge(writer, ERROR_PAIRING_CLOSED);
    }

    let pc_nonce = random_bytes::<32>()?;
    let credentials = IssuedCredentials::generate()?;
    let challenge = PairChallengePayload {
        ok: true,
        error: None,
        host_name: shared.host_name.clone(),
        nonce: to_hex(&pc_nonce),
    };
    write_json_frame(writer, FRAME_PAIR_CHALLENGE, &challenge).map_err(|e| e.to_string())?;

    let reveal: PairRevealPayload =
        expect_json(reader, FRAME_PAIR_REVEAL, shared.handshake_timeout)?;
    let phone_nonce = from_hex(&reveal.nonce).unwrap_or_default();
    let committed = from_hex(&start.commit).unwrap_or_default();
    if phone_nonce.len() != 32 || committed != nonce_commitment(&phone_nonce) {
        return refuse_result(writer, ERROR_PAIRING_FAILED);
    }

    let prompt = PairPrompt {
        device_name: clean_device_name(&start.device_name),
        code: verification_code(shared.access.identity.fingerprint(), &phone_nonce, &pc_nonce),
    };
    if !(shared.access.confirm_pairing)(&prompt) {
        return refuse_result(writer, ERROR_PAIRING_DECLINED);
    }

    let result = PairResultPayload {
        ok: true,
        error: None,
        device_id: credentials.device_id.clone(),
        token: credentials.token.clone(),
    };
    write_json_frame(writer, FRAME_PAIR_RESULT, &result).map_err(|e| e.to_string())?;

    // The credentials only become valid once the person at the phone confirmed the code as well.
    let done: PairDonePayload =
        expect_json(reader, FRAME_PAIR_DONE, shared.pairing_confirm_timeout)?;
    if !done.ok {
        return Err("declined on the phone".to_string());
    }
    shared
        .access
        .devices
        .add(&prompt.device_name, &credentials)?;
    write_json_frame(writer, FRAME_PAIR_DONE, &done).map_err(|e| e.to_string())?;
    Ok(prompt.device_name)
}

fn expect_json<T: serde::de::DeserializeOwned>(
    reader: &mut TlsReader,
    frame_type: u8,
    timeout: Duration,
) -> Result<T, String> {
    let deadline = Instant::now() + timeout;
    reader.set_deadline(Some(deadline));
    reader.set_read_timeout(timeout).map_err(|e| e.to_string())?;
    let frame = read_frame_before(reader, deadline).map_err(|e| e.to_string())?;
    if frame.frame_type != frame_type {
        return Err(format!("unexpected frame 0x{:02X}", frame.frame_type));
    }
    serde_json::from_slice(&frame.payload).map_err(|e| e.to_string())
}
