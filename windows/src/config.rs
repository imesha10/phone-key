use crate::logging;
use crate::protocol::{DEFAULT_TCP_PORT, DEFAULT_UDP_PORT};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::SystemTime;

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct Config {
    #[serde(default)]
    pub pin: String,
    #[serde(default = "default_tcp_port")]
    pub tcp_port: u16,
    #[serde(default = "default_udp_port")]
    pub udp_port: u16,
    #[serde(default = "default_adb_enabled")]
    pub adb_reverse_enabled: bool,
}

fn default_tcp_port() -> u16 {
    DEFAULT_TCP_PORT
}

fn default_udp_port() -> u16 {
    DEFAULT_UDP_PORT
}

fn default_adb_enabled() -> bool {
    true
}

impl Default for Config {
    fn default() -> Self {
        Self {
            pin: String::new(),
            tcp_port: DEFAULT_TCP_PORT,
            udp_port: DEFAULT_UDP_PORT,
            adb_reverse_enabled: true,
        }
    }
}

pub fn config_dir() -> PathBuf {
    if let Ok(appdata) = std::env::var("APPDATA") {
        if !appdata.trim().is_empty() {
            return PathBuf::from(appdata).join("PhoneKey");
        }
    }
    std::env::current_dir()
        .unwrap_or_else(|_| PathBuf::from("."))
        .join("PhoneKey")
}

pub fn config_file_path() -> PathBuf {
    config_dir().join("config.json")
}

pub fn log_file_path() -> PathBuf {
    config_dir().join("phone-key.log")
}

/// Ensures the config directory and `config.json` exist, creating defaults if missing.
pub fn load_or_create_at(path: &Path) -> Config {
    if let Some(parent) = path.parent() {
        let _ = fs::create_dir_all(parent);
    }

    if !path.exists() {
        let default_cfg = Config::default();
        if let Ok(json) = serde_json::to_string_pretty(&default_cfg) {
            let _ = fs::write(path, format!("{json}\n"));
        }
        return default_cfg;
    }

    match fs::read_to_string(path) {
        Ok(content) => match serde_json::from_str::<Config>(&content) {
            Ok(cfg) => cfg,
            Err(e) => {
                logging::warn(format!(
                    "Failed to parse config at {}: {}; using defaults",
                    path.display(),
                    e
                ));
                Config::default()
            }
        },
        Err(e) => {
            logging::warn(format!(
                "Failed to read config at {}: {}; using defaults",
                path.display(),
                e
            ));
            Config::default()
        }
    }
}

/// Thread-safe config holder that optionally hot-reloads `config.json` when modified on disk.
pub struct ConfigStore {
    path: Option<PathBuf>,
    state: Mutex<(Config, Option<SystemTime>)>,
}

impl ConfigStore {
    pub fn from_disk(path: PathBuf) -> Self {
        let cfg = load_or_create_at(&path);
        let mtime = fs::metadata(&path).and_then(|m| m.modified()).ok();
        Self {
            path: Some(path),
            state: Mutex::new((cfg, mtime)),
        }
    }

    pub fn in_memory(config: Config) -> Self {
        Self {
            path: None,
            state: Mutex::new((config, None)),
        }
    }

    pub fn current(&self) -> Config {
        let mut guard = match self.state.lock() {
            Ok(g) => g,
            Err(e) => e.into_inner(),
        };

        if let Some(ref path) = self.path {
            if let Ok(meta) = fs::metadata(path) {
                if let Ok(mtime) = meta.modified() {
                    if guard.1 != Some(mtime) {
                        if let Ok(content) = fs::read_to_string(path) {
                            if let Ok(parsed) = serde_json::from_str::<Config>(&content) {
                                guard.0 = parsed;
                                guard.1 = Some(mtime);
                            }
                        }
                    }
                }
            }
        }

        guard.0.clone()
    }

    pub fn pin(&self) -> String {
        self.current().pin
    }

    pub fn auth_required(&self) -> bool {
        !self.pin().is_empty()
    }

    pub fn config_path(&self) -> Option<&Path> {
        self.path.as_deref()
    }
}
