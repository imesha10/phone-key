//! USB bridge: keeps `adb reverse` set up for phones that are plugged in.
//!
//! Instead of launching `adb devices` over and over, this subscribes to the adb server's own
//! device list (`host:track-devices`), which only sends something when a phone is plugged in,
//! unplugged or authorised.

use crate::logging;
use std::collections::HashSet;
use std::io::{self, ErrorKind, Read, Write};
use std::net::{Ipv4Addr, Shutdown, SocketAddr, TcpStream};
use std::path::{Path, PathBuf};
use std::process::{Command, ExitStatus, Stdio};
use std::sync::mpsc::{self, RecvTimeoutError};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

#[cfg(windows)]
use std::os::windows::process::CommandExt;

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

const DEFAULT_ADB_SERVER_PORT: u16 = 5037;
const TRACK_DEVICES_REQUEST: &[u8] = b"0012host:track-devices";
/// How often to look again for `adb.exe` when it is not installed.
const MISSING_ADB_RETRY: Duration = Duration::from_secs(60);
const MIN_SERVER_RETRY: Duration = Duration::from_secs(10);
const MAX_SERVER_RETRY: Duration = Duration::from_secs(600);
/// While a phone uses Wi-Fi although one is plugged in, repair the USB bridge this often...
const WIFI_RECHECK: Duration = Duration::from_secs(30);
/// ...but give up after this many tries: the plugged-in phone may simply be a different one.
const MAX_WIFI_RECHECKS: u32 = 3;

/// Parses an adb device list (`adb devices` output or a `track-devices` update) and returns connected USB device serials.
/// Excludes offline/unauthorized devices and wireless ADB TCP serials (`host:port`).
pub fn parse_adb_usb_devices(output: &str) -> Vec<String> {
    let mut serials = Vec::new();
    let mut saw_header = false;

    for raw_line in output.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        if line.starts_with("List of devices attached") {
            saw_header = true;
            continue;
        }
        if !saw_header && (line.starts_with('*') || line.starts_with("daemon")) {
            continue;
        }
        let mut parts = line.split_whitespace();
        let Some(serial) = parts.next() else {
            continue;
        };
        let Some(state) = parts.next() else {
            continue;
        };
        if state != "device" {
            continue;
        }
        // Skip wireless ADB over TCP (e.g. 192.168.1.25:5555 or adb-xxxx._adb-tls-connect._tcp)
        if serial.contains(':') || serial.contains("._adb") {
            continue;
        }
        serials.push(serial.to_string());
    }

    serials
}

/// Searches standard locations for `adb.exe` without spawning any subprocesses.
pub fn find_adb_executable() -> Option<PathBuf> {
    let exe_name = if cfg!(windows) { "adb.exe" } else { "adb" };

    // 1. Check PATH directories directly
    if let Ok(path_var) = std::env::var("PATH") {
        for dir in std::env::split_paths(&path_var) {
            let candidate = dir.join(exe_name);
            if candidate.is_file() {
                return Some(candidate);
            }
        }
    }

    // 2. Check %LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe
    if let Ok(local_app_data) = std::env::var("LOCALAPPDATA") {
        let candidate = PathBuf::from(local_app_data)
            .join("Android")
            .join("Sdk")
            .join("platform-tools")
            .join(exe_name);
        if candidate.is_file() {
            return Some(candidate);
        }
    }

    // 3. Check %ANDROID_HOME%\platform-tools\adb.exe
    if let Ok(android_home) = std::env::var("ANDROID_HOME") {
        let candidate = PathBuf::from(android_home)
            .join("platform-tools")
            .join(exe_name);
        if candidate.is_file() {
            return Some(candidate);
        }
    }

    // 4. Check %ANDROID_SDK_ROOT%\platform-tools\adb.exe
    if let Ok(sdk_root) = std::env::var("ANDROID_SDK_ROOT") {
        let candidate = PathBuf::from(sdk_root)
            .join("platform-tools")
            .join(exe_name);
        if candidate.is_file() {
            return Some(candidate);
        }
    }

    None
}

fn run_adb_hidden(adb_path: &Path, args: &[&str]) -> io::Result<ExitStatus> {
    let mut cmd = Command::new(adb_path);
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null());

    #[cfg(windows)]
    {
        cmd.creation_flags(CREATE_NO_WINDOW);
    }

    cmd.status()
}

fn adb_server_addr() -> SocketAddr {
    let port = std::env::var("ANDROID_ADB_SERVER_PORT")
        .ok()
        .and_then(|p| p.trim().parse().ok())
        .unwrap_or(DEFAULT_ADB_SERVER_PORT);
    SocketAddr::from((Ipv4Addr::LOCALHOST, port))
}

/// One message from the adb server, or `None` if nothing arrived within the socket timeout.
fn read_update(stream: &mut TcpStream) -> io::Result<Option<String>> {
    let mut len_hex = [0u8; 4];
    if !read_full(stream, &mut len_hex, true)? {
        return Ok(None);
    }
    let len = std::str::from_utf8(&len_hex)
        .ok()
        .and_then(|h| usize::from_str_radix(h, 16).ok())
        .ok_or(ErrorKind::InvalidData)?;
    let mut body = vec![0u8; len];
    read_full(stream, &mut body, false)?;
    Ok(Some(String::from_utf8_lossy(&body).into_owned()))
}

/// Fills `buf`. Returns `false` if `may_be_idle` and the timeout passed before the first byte.
fn read_full(stream: &mut TcpStream, buf: &mut [u8], may_be_idle: bool) -> io::Result<bool> {
    let mut filled = 0;
    while filled < buf.len() {
        match stream.read(&mut buf[filled..]) {
            Ok(0) => return Err(ErrorKind::UnexpectedEof.into()),
            Ok(n) => filled += n,
            Err(e) if e.kind() == ErrorKind::Interrupted => {}
            Err(e) if matches!(e.kind(), ErrorKind::WouldBlock | ErrorKind::TimedOut) => {
                if filled == 0 && may_be_idle {
                    return Ok(false);
                }
                return Err(e);
            }
            Err(e) => return Err(e),
        }
    }
    Ok(true)
}

fn subscribe(server: SocketAddr) -> io::Result<TcpStream> {
    let mut stream = TcpStream::connect_timeout(&server, Duration::from_secs(2))?;
    stream.set_read_timeout(Some(Duration::from_secs(5)))?;
    stream.write_all(TRACK_DEVICES_REQUEST)?;
    let mut status = [0u8; 4];
    read_full(&mut stream, &mut status, false)?;
    if &status != b"OKAY" {
        return Err(ErrorKind::InvalidData.into());
    }
    stream.set_read_timeout(Some(WIFI_RECHECK))?;
    Ok(stream)
}

/// Handle to the background watcher. Dropping or stopping it ends the watcher thread.
pub struct AdbReverseHelper {
    stop_tx: Option<mpsc::Sender<()>>,
    socket: Arc<Mutex<Option<TcpStream>>>,
}

impl AdbReverseHelper {
    /// Starts the background USB watcher.
    ///
    /// - `tcp_port`: TCP port to reverse (`55133`).
    /// - `is_wifi_active`: returns true if the server currently has an active Wi-Fi session.
    /// - `on_usb_reverse_ready`: invoked when `adb reverse` succeeds so the server can send
    ///   `CONTROL {"cmd":"switch_to_usb"}` over an active Wi-Fi session.
    pub fn start(
        tcp_port: u16,
        is_wifi_active: Arc<dyn Fn() -> bool + Send + Sync>,
        on_usb_reverse_ready: Arc<dyn Fn() + Send + Sync>,
    ) -> Self {
        let (stop_tx, stop_rx) = mpsc::channel();
        let socket = Arc::new(Mutex::new(None));
        let watcher = Watcher {
            port_spec: format!("tcp:{}", tcp_port),
            is_wifi_active,
            on_usb_reverse_ready,
            stop_rx,
            socket: Arc::clone(&socket),
        };
        if let Err(e) = thread::Builder::new()
            .name("phone-key-adb".to_string())
            .spawn(move || watcher.run())
        {
            logging::warn(format!("Cannot start USB watcher: {}", e));
        }
        Self {
            stop_tx: Some(stop_tx),
            socket,
        }
    }

    pub fn stop(&mut self) {
        self.stop_tx = None;
        if let Ok(guard) = self.socket.lock() {
            if let Some(stream) = guard.as_ref() {
                let _ = stream.shutdown(Shutdown::Both);
            }
        }
    }
}

impl Drop for AdbReverseHelper {
    fn drop(&mut self) {
        self.stop();
    }
}

struct Watcher {
    port_spec: String,
    is_wifi_active: Arc<dyn Fn() -> bool + Send + Sync>,
    on_usb_reverse_ready: Arc<dyn Fn() + Send + Sync>,
    stop_rx: mpsc::Receiver<()>,
    socket: Arc<Mutex<Option<TcpStream>>>,
}

impl Watcher {
    fn run(self) {
        let server = adb_server_addr();
        let mut logged_missing = false;
        let mut retry = MIN_SERVER_RETRY;
        while !self.stopped() {
            let Some(adb) = find_adb_executable() else {
                if !logged_missing {
                    logging::info(
                        "adb.exe not found; USB reverse helper standing by (Wi-Fi LAN mode unaffected)",
                    );
                    logged_missing = true;
                }
                self.pause(MISSING_ADB_RETRY);
                continue;
            };
            logged_missing = false;

            let subscribed = subscribe(server).or_else(|_| {
                run_adb_hidden(&adb, &["start-server"])?;
                subscribe(server)
            });
            if let Ok(stream) = subscribed {
                retry = MIN_SERVER_RETRY;
                self.watch(stream, &adb);
            }
            // The adb server is unavailable or was stopped, for example to update it.
            self.pause(retry);
            retry = (retry * 2).min(MAX_SERVER_RETRY);
        }
    }

    fn watch(&self, mut stream: TcpStream, adb: &Path) {
        if let Ok(mut guard) = self.socket.lock() {
            *guard = stream.try_clone().ok();
        }
        let mut bridged: HashSet<String> = HashSet::new();
        let mut rechecks = 0;
        while !self.stopped() {
            match read_update(&mut stream) {
                Ok(Some(list)) => {
                    let devices = parse_adb_usb_devices(&list);
                    // Forget unplugged phones so plugging them in again sets up a new bridge.
                    bridged.retain(|serial| devices.contains(serial));
                    let added: Vec<String> = devices
                        .into_iter()
                        .filter(|serial| !bridged.contains(serial))
                        .collect();
                    if self.bridge(adb, &added, &mut bridged) {
                        rechecks = 0;
                        self.offer_usb();
                    }
                }
                Ok(None) => {
                    if !(self.is_wifi_active)() {
                        rechecks = 0;
                    } else if !bridged.is_empty() && rechecks < MAX_WIFI_RECHECKS {
                        rechecks += 1;
                        let current: Vec<String> = bridged.iter().cloned().collect();
                        if self.bridge(adb, &current, &mut bridged) {
                            self.offer_usb();
                        }
                    }
                }
                Err(_) => break,
            }
        }
        if let Ok(mut guard) = self.socket.lock() {
            *guard = None;
        }
    }

    /// Runs `adb reverse` for each serial. Returns true if at least one succeeded.
    fn bridge(&self, adb: &Path, serials: &[String], bridged: &mut HashSet<String>) -> bool {
        let mut any = false;
        for serial in serials {
            let args = ["-s", serial, "reverse", &self.port_spec, &self.port_spec];
            if run_adb_hidden(adb, &args).is_ok_and(|status| status.success()) {
                any = true;
                if bridged.insert(serial.clone()) {
                    logging::info(format!(
                        "Established adb reverse {} for USB device {}",
                        self.port_spec, serial
                    ));
                }
            }
        }
        any
    }

    fn offer_usb(&self) {
        if (self.is_wifi_active)() {
            (self.on_usb_reverse_ready)();
        }
    }

    fn stopped(&self) -> bool {
        matches!(self.stop_rx.try_recv(), Err(mpsc::TryRecvError::Disconnected))
    }

    fn pause(&self, duration: Duration) {
        // Returns early only when the handle is stopped or dropped.
        let _: Result<(), RecvTimeoutError> = self.stop_rx.recv_timeout(duration);
    }
}
