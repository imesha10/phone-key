use std::fs::{self, OpenOptions};
use std::io::Write;
use std::path::PathBuf;
use std::sync::{Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

const MAX_LOG_BYTES: u64 = 2 * 1024 * 1024;

struct LoggerState {
    file_path: Option<PathBuf>,
    also_stderr: bool,
}

static LOGGER: OnceLock<Mutex<LoggerState>> = OnceLock::new();

pub fn init_logger(file_path: Option<PathBuf>, also_stderr: bool) {
    if let Some(ref p) = file_path {
        if let Some(parent) = p.parent() {
            let _ = fs::create_dir_all(parent);
        }
    }
    let state = LOGGER.get_or_init(|| {
        Mutex::new(LoggerState {
            file_path: None,
            also_stderr: false,
        })
    });
    if let Ok(mut guard) = state.lock() {
        guard.file_path = file_path;
        guard.also_stderr = also_stderr;
    }
}

fn format_timestamp() -> String {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0);
    format!("{}", secs)
}

pub fn log_line(level: &str, msg: &str) {
    let line = format!("[{}] [{}] {}\n", format_timestamp(), level, msg);
    let Some(lock) = LOGGER.get() else {
        return;
    };
    let Ok(guard) = lock.lock() else {
        return;
    };
    if guard.also_stderr {
        let _ = std::io::stderr().write_all(line.as_bytes());
    }
    if let Some(ref path) = guard.file_path {
        if let Ok(meta) = fs::metadata(path) {
            if meta.len() > MAX_LOG_BYTES {
                let _ = fs::write(path, b"");
            }
        }
        if let Ok(mut f) = OpenOptions::new().create(true).append(true).open(path) {
            let _ = f.write_all(line.as_bytes());
        }
    }
}

pub fn info(msg: impl AsRef<str>) {
    log_line("INFO", msg.as_ref());
}

pub fn warn(msg: impl AsRef<str>) {
    log_line("WARN", msg.as_ref());
}

pub fn error(msg: impl AsRef<str>) {
    log_line("ERROR", msg.as_ref());
}
