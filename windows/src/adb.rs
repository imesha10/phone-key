use crate::logging;
use std::collections::HashSet;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

#[cfg(windows)]
use std::os::windows::process::CommandExt;

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

const POLL_INTERVAL_MS: u64 = 2500;
const WIFI_RETRY_REVERSE_SECS: u64 = 8;

/// Parses stdout from `adb devices` and returns connected USB device serials.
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

fn run_adb_hidden(adb_path: &Path, args: &[&str]) -> std::io::Result<std::process::Output> {
    let mut cmd = Command::new(adb_path);
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::null());

    #[cfg(windows)]
    {
        cmd.creation_flags(CREATE_NO_WINDOW);
    }

    cmd.output()
}

pub struct AdbReverseHelper {
    shutdown: Arc<AtomicBool>,
    handle: Option<JoinHandle<()>>,
}

impl AdbReverseHelper {
    /// Starts the lightweight background USB `adb reverse` watcher thread.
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
        let shutdown = Arc::new(AtomicBool::new(false));
        let shutdown_clone = Arc::clone(&shutdown);

        let handle = thread::Builder::new()
            .name("phone-key-adb".to_string())
            .spawn(move || {
                let mut cached_adb: Option<PathBuf> = None;
                let mut logged_missing = false;
                let mut reversed_serials: HashSet<String> = HashSet::new();
                let mut last_wifi_prompt: Option<Instant> = None;
                let port_spec = format!("tcp:{}", tcp_port);

                while !shutdown_clone.load(Ordering::Relaxed) {
                    // Resolve adb.exe lazily (re-checks if user installs Android platform-tools later)
                    if cached_adb.as_ref().map(|p| !p.is_file()).unwrap_or(true) {
                        cached_adb = find_adb_executable();
                        if cached_adb.is_none() {
                            if !logged_missing {
                                logging::info(
                                    "adb.exe not found; USB reverse helper standing by (Wi-Fi LAN mode unaffected)",
                                );
                                logged_missing = true;
                            }
                            sleep_interruptible(&shutdown_clone, Duration::from_millis(POLL_INTERVAL_MS));
                            continue;
                        } else if let Some(ref p) = cached_adb {
                            logging::info(format!("Found adb executable at {}", p.display()));
                            logged_missing = false;
                        }
                    }

                    let adb_path = match cached_adb.as_ref() {
                        Some(p) => p,
                        None => {
                            sleep_interruptible(&shutdown_clone, Duration::from_millis(POLL_INTERVAL_MS));
                            continue;
                        }
                    };

                    match run_adb_hidden(adb_path, &["devices"]) {
                        Ok(out) if out.status.success() => {
                            let stdout = String::from_utf8_lossy(&out.stdout);
                            let devices = parse_adb_usb_devices(&stdout);
                            let current_set: HashSet<String> = devices.iter().cloned().collect();

                            // Forget unplugged devices so replugging triggers reverse immediately
                            reversed_serials.retain(|s| current_set.contains(s));

                            let wifi_active = is_wifi_active();
                            let wifi_retry_due = wifi_active
                                && last_wifi_prompt
                                    .map(|t| t.elapsed() >= Duration::from_secs(WIFI_RETRY_REVERSE_SECS))
                                    .unwrap_or(true);

                            let mut any_success = false;
                            for serial in &devices {
                                let needs_reverse = !reversed_serials.contains(serial) || wifi_retry_due;
                                if !needs_reverse {
                                    continue;
                                }
                                if let Ok(rev_out) = run_adb_hidden(
                                    adb_path,
                                    &["-s", serial, "reverse", &port_spec, &port_spec],
                                ) {
                                    if rev_out.status.success() {
                                        if reversed_serials.insert(serial.clone()) {
                                            logging::info(format!(
                                                "Established adb reverse {} for USB device {}",
                                                port_spec, serial
                                            ));
                                        }
                                        any_success = true;
                                    }
                                }
                            }

                            if any_success && wifi_active {
                                last_wifi_prompt = Some(Instant::now());
                                on_usb_reverse_ready();
                            }
                        }
                        Ok(_) => {
                            // adb returned non-zero (e.g. daemon starting); retry next cycle silently
                        }
                        Err(_) => {
                            // Executable disappeared or cannot be spawned; reset cache cleanly
                            cached_adb = None;
                            reversed_serials.clear();
                        }
                    }

                    sleep_interruptible(&shutdown_clone, Duration::from_millis(POLL_INTERVAL_MS));
                }
            })
            .ok();

        Self { shutdown, handle }
    }

    pub fn stop(&mut self) {
        self.shutdown.store(true, Ordering::SeqCst);
        if let Some(h) = self.handle.take() {
            let _ = h.join();
        }
    }
}

impl Drop for AdbReverseHelper {
    fn drop(&mut self) {
        self.stop();
    }
}

fn sleep_interruptible(shutdown: &AtomicBool, total: Duration) {
    let step = Duration::from_millis(100);
    let start = Instant::now();
    while start.elapsed() < total && !shutdown.load(Ordering::Relaxed) {
        let remaining = total.saturating_sub(start.elapsed());
        thread::sleep(remaining.min(step));
    }
}
