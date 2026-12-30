//! Pairing: which phones may control this PC, and how a new one is admitted.
//!
//! A phone is admitted by comparing a 6-digit code on both screens. The code depends on the
//! certificate each side actually saw plus one random nonce from each side, and the phone commits
//! to its nonce before it learns ours. Someone in the middle therefore cannot steer both codes to
//! match and is left with a one-in-a-million guess, which [`PairingWindow`] allows only once.

use crate::logging;
use crate::protocol::constant_time_eq;
use crate::storage::{random_bytes, sha256, to_hex, write_atomically};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::PathBuf;
use std::sync::Mutex;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const COMMIT_LABEL: &[u8] = b"PHONE_KEY_V2 commit";
const CODE_LABEL: &[u8] = b"PHONE_KEY_V2 code";
const MAX_DEVICE_NAME_CHARS: usize = 40;

pub fn nonce_commitment(phone_nonce: &[u8]) -> [u8; 32] {
    sha256(&[COMMIT_LABEL, phone_nonce])
}

/// The 6-digit code shown on both screens.
pub fn verification_code(fingerprint: &[u8; 32], phone_nonce: &[u8], pc_nonce: &[u8]) -> String {
    let digest = sha256(&[CODE_LABEL, fingerprint, phone_nonce, pc_nonce]);
    let mut head = [0u8; 8];
    head.copy_from_slice(&digest[..8]);
    format!("{:06}", u64::from_be_bytes(head) % 1_000_000)
}

/// Phone names end up in a confirmation dialog, the tray and the log, so they must not be able to
/// inject line breaks or push the rest of the text out of view.
pub fn clean_device_name(raw: &str) -> String {
    let name: String = raw
        .chars()
        .filter(|c| !c.is_control() && !is_invisible_format_char(*c))
        .take(MAX_DEVICE_NAME_CHARS)
        .collect();
    let name = name.trim();
    if name.is_empty() {
        "Android phone".to_string()
    } else {
        name.to_string()
    }
}

/// Zero-width and text-direction characters, which can make a name read as something else.
fn is_invisible_format_char(c: char) -> bool {
    matches!(c, '\u{200B}'..='\u{200F}' | '\u{2028}'..='\u{202E}' | '\u{2060}'..='\u{206F}' | '\u{FEFF}')
}

/// Lets exactly one pairing attempt through after the user explicitly asked for it.
#[derive(Default)]
pub struct PairingWindow {
    open_until: Mutex<Option<Instant>>,
}

impl PairingWindow {
    pub fn open(&self, duration: Duration) {
        *lock(&self.open_until) = Some(Instant::now() + duration);
    }

    pub fn is_open(&self) -> bool {
        lock(&self.open_until).is_some_and(|until| Instant::now() < until)
    }

    /// Consumes the window. Every further attempt fails until the user opens it again.
    pub fn take(&self) -> bool {
        lock(&self.open_until)
            .take()
            .is_some_and(|until| Instant::now() < until)
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct PairedDevice {
    pub id: String,
    pub name: String,
    /// Only a hash is stored, so this file alone cannot be used to impersonate a phone.
    pub token_sha256: String,
    #[serde(default)]
    pub paired_at: u64,
}

/// Credentials handed to a phone once, inside the encrypted connection.
#[derive(Debug, Clone)]
pub struct IssuedCredentials {
    pub device_id: String,
    pub token: String,
}

impl IssuedCredentials {
    pub fn generate() -> Result<Self, String> {
        Ok(Self {
            device_id: to_hex(&random_bytes::<8>()?),
            token: to_hex(&random_bytes::<32>()?),
        })
    }
}

#[derive(Default, Serialize, Deserialize)]
struct StoredDevices {
    devices: Vec<PairedDevice>,
}

pub struct PairedDevices {
    path: Option<PathBuf>,
    devices: Mutex<Vec<PairedDevice>>,
}

impl PairedDevices {
    pub fn in_memory() -> Self {
        Self {
            path: None,
            devices: Mutex::new(Vec::new()),
        }
    }

    /// Loads the list. A missing or damaged file means nobody is paired, never that everybody is.
    pub fn load(path: PathBuf) -> Self {
        let devices = match fs::read_to_string(&path) {
            Ok(text) => match serde_json::from_str::<StoredDevices>(&text) {
                Ok(stored) => stored.devices,
                Err(e) => {
                    logging::warn(format!(
                        "Cannot parse {}: {}; phones must be paired again",
                        path.display(),
                        e
                    ));
                    Vec::new()
                }
            },
            Err(_) => Vec::new(),
        };
        Self {
            path: Some(path),
            devices: Mutex::new(devices),
        }
    }

    pub fn count(&self) -> usize {
        lock(&self.devices).len()
    }

    pub fn is_authorized(&self, device_id: &str, token: &str) -> bool {
        let presented = to_hex(&sha256(&[token.as_bytes()]));
        lock(&self.devices)
            .iter()
            .any(|d| d.id == device_id && constant_time_eq(&d.token_sha256, &presented))
    }

    pub fn add(&self, name: &str, credentials: &IssuedCredentials) -> Result<(), String> {
        let mut devices = lock(&self.devices);
        let mut updated = devices.clone();
        updated.push(PairedDevice {
            id: credentials.device_id.clone(),
            name: name.to_string(),
            token_sha256: to_hex(&sha256(&[credentials.token.as_bytes()])),
            paired_at: SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_secs())
                .unwrap_or(0),
        });
        self.save(&updated)?;
        *devices = updated;
        Ok(())
    }

    pub fn forget_all(&self) -> Result<(), String> {
        let mut devices = lock(&self.devices);
        self.save(&[])?;
        devices.clear();
        Ok(())
    }

    fn save(&self, devices: &[PairedDevice]) -> Result<(), String> {
        let Some(path) = &self.path else {
            return Ok(());
        };
        let stored = StoredDevices {
            devices: devices.to_vec(),
        };
        let json = serde_json::to_string_pretty(&stored).map_err(|e| e.to_string())?;
        write_atomically(path, json.as_bytes())
            .map_err(|e| format!("cannot write {}: {}", path.display(), e))
    }
}

fn lock<T>(mutex: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|e| e.into_inner())
}
