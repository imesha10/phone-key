use crate::logging;
use crate::protocol::{DEFAULT_TCP_PORT, DEFAULT_UDP_PORT};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};

/// User-editable settings. Nothing here affects who may connect: that is decided only by pairing
/// (see `pairing.rs`), so a typo in this file can never open the PC to strangers.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct Config {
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

pub fn identity_file_path() -> PathBuf {
    config_dir().join("identity.json")
}

pub fn paired_devices_file_path() -> PathBuf {
    config_dir().join("paired-phones.json")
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
        // Some Windows editors save UTF-8 with a byte-order mark, which JSON does not allow.
        Ok(content) => match serde_json::from_str::<Config>(content.trim_start_matches('\u{feff}')) {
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
