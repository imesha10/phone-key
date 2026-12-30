//! Long-lived TLS identity of this PC.
//!
//! Every PC owns one self-signed certificate. Phones remember its SHA-256 fingerprint when they
//! are paired and refuse to talk to anything that cannot prove possession of the matching key.

use crate::logging;
use crate::storage::{from_hex, sha256, to_hex, write_atomically};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
use rustls::ServerConfig;
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::Path;
use std::sync::Arc;

#[derive(Serialize, Deserialize)]
struct StoredIdentity {
    cert_der: String,
    key_pkcs8_der: String,
}

pub struct Identity {
    fingerprint: [u8; 32],
    tls_config: Arc<ServerConfig>,
}

impl Identity {
    /// Creates a throwaway identity that is never written to disk (tests, `--headless-test`).
    pub fn ephemeral() -> Result<Self, String> {
        let (cert, key) = generate()?;
        Self::from_der(cert, key)
    }

    /// Loads the identity at `path`, creating it on first run.
    ///
    /// A damaged file is replaced with a fresh identity. That is safe but means phones have to be
    /// paired again, because they no longer recognise the PC.
    pub fn load_or_create(path: &Path) -> Result<Self, String> {
        match fs::read_to_string(path) {
            Ok(text) => match Self::from_stored(&text) {
                Ok(identity) => return Ok(identity),
                Err(e) => logging::warn(format!(
                    "Identity file {} is unusable ({}); creating a new one. Phones must be paired again",
                    path.display(),
                    e
                )),
            },
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
            // Do not replace an identity we merely failed to read (locked file, permissions).
            Err(e) => return Err(format!("cannot read {}: {}", path.display(), e)),
        }

        let (cert, key) = generate()?;
        let stored = StoredIdentity {
            cert_der: to_hex(&cert),
            key_pkcs8_der: to_hex(&key),
        };
        let json = serde_json::to_string_pretty(&stored).map_err(|e| e.to_string())?;
        write_atomically(path, json.as_bytes())
            .map_err(|e| format!("cannot write {}: {}", path.display(), e))?;
        Self::from_der(cert, key)
    }

    fn from_stored(text: &str) -> Result<Self, String> {
        let stored: StoredIdentity = serde_json::from_str(text).map_err(|e| e.to_string())?;
        let cert = from_hex(&stored.cert_der).ok_or("bad certificate encoding")?;
        let key = from_hex(&stored.key_pkcs8_der).ok_or("bad key encoding")?;
        Self::from_der(cert, key)
    }

    fn from_der(cert: Vec<u8>, key: Vec<u8>) -> Result<Self, String> {
        let fingerprint = sha256(&[&cert]);
        // Deprecated upstream only for lacking post-quantum key exchange, which Android's TLS stack
        // does not offer either. `ring` keeps the build free of extra native toolchains.
        #[allow(deprecated)]
        let provider = Arc::new(rustls::crypto::ring::default_provider());
        let mut config = ServerConfig::builder_with_provider(provider)
            .with_protocol_versions(&[&rustls::version::TLS13])
            .map_err(|e| e.to_string())?
            .with_no_client_auth()
            .with_single_cert(
                vec![CertificateDer::from(cert)],
                PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key)),
            )
            .map_err(|e| e.to_string())?;
        // No session resumption: every connection proves possession of the certificate key again.
        config.send_tls13_tickets = 0;
        Ok(Self {
            fingerprint,
            tls_config: Arc::new(config),
        })
    }

    /// SHA-256 of the DER certificate, exactly what phones pin.
    pub fn fingerprint(&self) -> &[u8; 32] {
        &self.fingerprint
    }

    /// Short public identifier used in discovery so a phone can find *its* PC. Not a secret, and
    /// never sufficient on its own: the phone still checks the full fingerprint.
    pub fn pc_id(&self) -> String {
        to_hex(&self.fingerprint[..8])
    }

    pub fn tls_config(&self) -> Arc<ServerConfig> {
        Arc::clone(&self.tls_config)
    }
}

fn generate() -> Result<(Vec<u8>, Vec<u8>), String> {
    let key = rcgen::KeyPair::generate().map_err(|e| e.to_string())?;
    let mut params =
        rcgen::CertificateParams::new(vec!["phone-key.local".to_string()]).map_err(|e| e.to_string())?;
    params
        .distinguished_name
        .push(rcgen::DnType::CommonName, "Phone Key");
    let cert = params.self_signed(&key).map_err(|e| e.to_string())?;
    Ok((cert.der().to_vec(), key.serialize_der()))
}
