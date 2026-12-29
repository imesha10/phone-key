use crate::config::ConfigStore;
use crate::injector::{InputBackend, InputEngine};
use crate::logging;
use crate::protocol::{
    constant_time_eq, handle_udp_discover, now_unix_millis, read_frame, read_frame_before,
    write_frame, write_json_frame, ControlPayload, FrameReadError, HelloAckPayload, HelloPayload,
    KeyEventPayload, LockStatePayload, MacroPayload, TextInputPayload, DEAD_PEER_TIMEOUT_MS,
    FRAME_CONTROL, FRAME_HELLO, FRAME_HELLO_ACK, FRAME_KEY_EVENT, FRAME_LOCK_STATE, FRAME_MACRO,
    FRAME_PING, FRAME_PONG, FRAME_TEXT_INPUT, HANDSHAKE_TIMEOUT_MS, HEARTBEAT_INTERVAL_MS,
    PROTOCOL_VERSION,
};
use std::io;
use std::net::{IpAddr, Ipv4Addr, Shutdown, SocketAddr, TcpListener, TcpStream, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{mpsc, Arc, Mutex};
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
    pub heartbeat_interval: Duration,
    pub dead_peer_timeout: Duration,
    pub handshake_timeout: Duration,
}

impl ServerOptions {
    pub fn production(tcp_port: u16, udp_port: u16) -> Self {
        Self {
            bind_ip: IpAddr::V4(Ipv4Addr::UNSPECIFIED),
            tcp_port,
            udp_port,
            host_name: detect_host_name(),
            heartbeat_interval: Duration::from_millis(HEARTBEAT_INTERVAL_MS),
            dead_peer_timeout: Duration::from_millis(DEAD_PEER_TIMEOUT_MS),
            handshake_timeout: Duration::from_millis(HANDSHAKE_TIMEOUT_MS),
        }
    }
}

struct SharedState<B: InputBackend> {
    config: Arc<ConfigStore>,
    host_name: String,
    tcp_port: u16,
    heartbeat_interval: Duration,
    dead_peer_timeout: Duration,
    handshake_timeout: Duration,
    shutdown: AtomicBool,
    next_session_id: AtomicU64,
    active_session_id: AtomicU64,
    session_mgr: Mutex<Option<ActiveSessionHandle>>,
    input_engine: Mutex<InputEngine<B>>,
    status: Mutex<ConnectionStatus>,
    on_status_change: Arc<dyn Fn() + Send + Sync>,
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
        config: Arc<ConfigStore>,
        backend: B,
        on_status_change: Arc<dyn Fn() + Send + Sync>,
    ) -> io::Result<Self> {
        let tcp_listener = TcpListener::bind((options.bind_ip, options.tcp_port))?;
        let tcp_addr = tcp_listener.local_addr()?;

        let udp_socket = UdpSocket::bind((options.bind_ip, options.udp_port))?;
        udp_socket.set_read_timeout(Some(Duration::from_millis(300)))?;
        let udp_addr = udp_socket.local_addr()?;

        let initial_ip = detect_local_ip();
        let shared = Arc::new(SharedState {
            config,
            host_name: options.host_name,
            tcp_port: tcp_addr.port(),
            heartbeat_interval: options.heartbeat_interval,
            dead_peer_timeout: options.dead_peer_timeout,
            handshake_timeout: options.handshake_timeout,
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
        if let Ok(mut mgr) = self.shared.session_mgr.lock() {
            if let Some(old) = mgr.take() {
                self.shared.active_session_id.store(0, Ordering::SeqCst);
                let _ = old.outbound_tx.send(OutboundMsg::Shutdown);
                if let Some(stream) = old.shutdown_stream {
                    let _ = stream.shutdown(Shutdown::Both);
                }
            }
        }
        self.shared.release_all_keys();

        // Wake the blocking TCP listener immediately via a loopback connect
        let wake_addr = match self.tcp_addr.ip() {
            IpAddr::V4(v4) if v4.is_unspecified() => {
                SocketAddr::new(IpAddr::V4(Ipv4Addr::LOCALHOST), self.tcp_addr.port())
            }
            _ => self.tcp_addr,
        };
        let _ = TcpStream::connect_timeout(&wake_addr, Duration::from_millis(200));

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
    let mut buf = [0u8; 2048];
    while !shared.shutdown.load(Ordering::Relaxed) {
        match socket.recv_from(&mut buf) {
            Ok((len, src)) => {
                let auth_required = shared.config.auth_required();
                if let Some(reply) = handle_udp_discover(
                    &buf[..len],
                    shared.tcp_port,
                    &shared.host_name,
                    auth_required,
                ) {
                    let _ = socket.send_to(&reply, src);
                }
            }
            Err(e)
                if e.kind() == io::ErrorKind::WouldBlock
                    || e.kind() == io::ErrorKind::TimedOut
                    || e.kind() == io::ErrorKind::Interrupted => {}
            Err(e) => {
                if !shared.shutdown.load(Ordering::Relaxed) {
                    logging::warn(format!("UDP discovery recv error: {}", e));
                    thread::sleep(Duration::from_millis(100));
                }
            }
        }
    }
}

fn run_tcp_listener<B: InputBackend>(listener: TcpListener, shared: Arc<SharedState<B>>) {
    for incoming in listener.incoming() {
        if shared.shutdown.load(Ordering::SeqCst) {
            break;
        }
        match incoming {
            Ok(stream) => {
                if shared.shutdown.load(Ordering::SeqCst) {
                    let _ = stream.shutdown(Shutdown::Both);
                    break;
                }
                let peer = stream
                    .peer_addr()
                    .map(|a| a.to_string())
                    .unwrap_or_else(|_| "unknown".to_string());
                let conn_shared = Arc::clone(&shared);
                let _ = thread::Builder::new()
                    .name(format!("phone-key-conn-{}", peer))
                    .spawn(move || handle_tcp_connection(stream, peer, conn_shared));
            }
            Err(e) => {
                if !shared.shutdown.load(Ordering::Relaxed) {
                    logging::warn(format!("TCP accept error: {}", e));
                    thread::sleep(Duration::from_millis(50));
                }
            }
        }
    }
}

fn handle_tcp_connection<B: InputBackend>(
    mut stream: TcpStream,
    peer: String,
    shared: Arc<SharedState<B>>,
) {
    let _ = stream.set_nodelay(true);
    let _ = stream.set_read_timeout(Some(Duration::from_millis(200)));
    let _ = stream.set_write_timeout(Some(Duration::from_secs(3)));

    // --- Phase 1: HELLO handshake (MUST NOT disrupt any existing session before auth succeeds) ---
    let handshake_deadline = Instant::now() + shared.handshake_timeout;
    let first_frame = match read_frame_before(&mut stream, handshake_deadline) {
        Ok(f) => f,
        Err(e) => {
            logging::warn(format!("Handshake read failed from {}: {}", peer, e));
            let _ = stream.shutdown(Shutdown::Both);
            return;
        }
    };

    if first_frame.frame_type != FRAME_HELLO {
        logging::warn(format!(
            "Expected HELLO (0x01) from {}, got 0x{:02X}; closing",
            peer, first_frame.frame_type
        ));
        let _ = stream.shutdown(Shutdown::Both);
        return;
    }

    let hello: HelloPayload = match serde_json::from_slice(&first_frame.payload) {
        Ok(h) => h,
        Err(e) => {
            logging::warn(format!("Malformed HELLO JSON from {}: {}; closing", peer, e));
            let _ = stream.shutdown(Shutdown::Both);
            return;
        }
    };

    if hello.version != PROTOCOL_VERSION {
        logging::warn(format!(
            "Unsupported protocol version {} from {}",
            hello.version, peer
        ));
        let ack = HelloAckPayload::err(&shared.host_name, "unsupported_version");
        let _ = write_json_frame(&mut stream, FRAME_HELLO_ACK, &ack);
        let _ = stream.shutdown(Shutdown::Both);
        return;
    }

    let expected_pin = shared.config.pin();
    if !expected_pin.is_empty() && !constant_time_eq(&hello.pin, &expected_pin) {
        logging::warn(format!("Invalid PIN rejected from {}", peer));
        let ack = HelloAckPayload::err(&shared.host_name, "invalid_pin");
        let _ = write_json_frame(&mut stream, FRAME_HELLO_ACK, &ack);
        let _ = stream.shutdown(Shutdown::Both);
        return;
    }

    // --- Phase 2: Promote authenticated session & gracefully supersede any prior session ---
    let session_id = shared.next_session_id.fetch_add(1, Ordering::SeqCst);
    let (outbound_tx, outbound_rx) = mpsc::channel::<OutboundMsg>();

    let writer_stream = match stream.try_clone() {
        Ok(s) => s,
        Err(e) => {
            logging::error(format!("Failed to clone TCP stream for {}: {}", peer, e));
            let _ = stream.shutdown(Shutdown::Both);
            return;
        }
    };
    let shutdown_stream = stream.try_clone().ok();

    let initial_locks = {
        let mut mgr = match shared.session_mgr.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };
        let mut engine = match shared.input_engine.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };

        // Release any keys held by a superseded session atomically BEFORE promoting new session
        if let Some(old) = mgr.take() {
            logging::info(format!(
                "Superseding previous {} session (#{}) with {} session (#{} from {})",
                old.transport, old.session_id, hello.transport, session_id, hello.device_name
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
            transport: hello.transport.clone(),
            outbound_tx: outbound_tx.clone(),
            shutdown_stream,
        });

        locks
    };

    logging::info(format!(
        "Session #{} connected: device={:?} transport={:?} peer={}",
        session_id, hello.device_name, hello.transport, peer
    ));

    // Send HELLO_ACK and initial LOCK_STATE synchronously before starting reader loop
    let ack = HelloAckPayload::ok(&shared.host_name, initial_locks);
    if let Err(e) = write_json_frame(&mut stream, FRAME_HELLO_ACK, &ack) {
        logging::warn(format!("Failed writing HELLO_ACK to {}: {}", peer, e));
        cleanup_session(session_id, &shared);
        let _ = stream.shutdown(Shutdown::Both);
        return;
    }
    if let Err(e) = write_json_frame(&mut stream, FRAME_LOCK_STATE, &initial_locks) {
        logging::warn(format!("Failed writing initial LOCK_STATE to {}: {}", peer, e));
        cleanup_session(session_id, &shared);
        let _ = stream.shutdown(Shutdown::Both);
        return;
    }

    shared.set_status(ConnectionStatus::Connected {
        device_name: hello.device_name.clone(),
        transport: hello.transport.clone(),
        peer_addr: peer.clone(),
        lock_state: initial_locks,
    });

    // --- Phase 3: Writer + Heartbeat + Lock-State Polling Thread ---
    let writer_shared = Arc::clone(&shared);
    let writer_device = hello.device_name.clone();
    let writer_transport = hello.transport.clone();
    let writer_peer = peer.clone();
    let writer_handle = thread::Builder::new()
        .name(format!("phone-key-writer-{}", session_id))
        .spawn(move || {
            run_session_writer(
                writer_stream,
                outbound_rx,
                session_id,
                initial_locks,
                writer_device,
                writer_transport,
                writer_peer,
                writer_shared,
            )
        })
        .ok();

    // --- Phase 4: Main Session Reader Loop ---
    let mut last_rx = Instant::now();
    while !shared.shutdown.load(Ordering::Relaxed)
        && shared.active_session_id.load(Ordering::SeqCst) == session_id
    {
        match read_frame(&mut stream, shared.dead_peer_timeout) {
            Ok(frame) => {
                last_rx = Instant::now();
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
                        // Liveness updated via last_rx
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
                if last_rx.elapsed() >= shared.dead_peer_timeout {
                    logging::warn(format!(
                        "Session #{} timed out (no frames for {:?}); closing",
                        session_id,
                        last_rx.elapsed()
                    ));
                    break;
                }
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
    mut stream: TcpStream,
    rx: mpsc::Receiver<OutboundMsg>,
    session_id: u64,
    mut last_locks: LockStatePayload,
    device_name: String,
    transport: String,
    peer_addr: String,
    shared: Arc<SharedState<B>>,
) {
    let mut last_ping = Instant::now();
    let poll_step = Duration::from_millis(250);

    while !shared.shutdown.load(Ordering::Relaxed)
        && shared.active_session_id.load(Ordering::SeqCst) == session_id
    {
        let mut check_locks_now = false;
        match rx.recv_timeout(poll_step) {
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

        // 1s PING heartbeat
        if last_ping.elapsed() >= shared.heartbeat_interval {
            let ts = now_unix_millis().to_be_bytes();
            if write_frame(&mut stream, FRAME_PING, &ts).is_err() {
                break;
            }
            last_ping = Instant::now();
        }

        // Poll lock keys (~250ms or immediately after lock key event)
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
