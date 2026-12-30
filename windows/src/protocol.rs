use serde::{Deserialize, Serialize};
use std::io::{self, ErrorKind, Read, Write};
use std::time::{Duration, Instant};

/// Discovery magic. Unchanged since protocol version 1 so that old and new apps can still find
/// each other and explain that an update is needed.
pub const PROTOCOL_MAGIC: &str = "PHONE_KEY_V1";
pub const PROTOCOL_VERSION: u32 = 2;

pub const DEFAULT_TCP_PORT: u16 = 55133;
pub const DEFAULT_UDP_PORT: u16 = 55134;

pub const MAX_PAYLOAD_LEN: usize = 65536;
pub const HEADER_LEN: usize = 5;

pub const HANDSHAKE_TIMEOUT_MS: u64 = 5000;
/// How long a silent phone is tolerated while it holds a key down (stuck-key safety).
pub const HELD_KEY_TIMEOUT_MS: u64 = 3500;
/// How long a silent phone is tolerated otherwise. Idle phones ping every 5 s.
pub const IDLE_TIMEOUT_MS: u64 = 12_000;
/// How often physical Caps/Num/Scroll Lock changes are picked up while a phone is connected.
pub const LOCK_POLL_INTERVAL_MS: u64 = 1000;
/// How long the pairing window stays open after "Pair a New Phone".
pub const PAIRING_WINDOW_MS: u64 = 120_000;
/// How long either person may take to compare the codes.
pub const PAIRING_CONFIRM_TIMEOUT_MS: u64 = 120_000;

pub const FRAME_HELLO: u8 = 0x01;
pub const FRAME_HELLO_ACK: u8 = 0x02;
pub const FRAME_PING: u8 = 0x04;
pub const FRAME_PONG: u8 = 0x05;
pub const FRAME_CONTROL: u8 = 0x06;
pub const FRAME_KEY_EVENT: u8 = 0x10;
pub const FRAME_TEXT_INPUT: u8 = 0x11;
pub const FRAME_MACRO: u8 = 0x12;
pub const FRAME_LOCK_STATE: u8 = 0x13;
pub const FRAME_PAIR_START: u8 = 0x20;
pub const FRAME_PAIR_CHALLENGE: u8 = 0x21;
pub const FRAME_PAIR_REVEAL: u8 = 0x22;
pub const FRAME_PAIR_RESULT: u8 = 0x23;
pub const FRAME_PAIR_DONE: u8 = 0x24;

pub const ERROR_UNSUPPORTED_VERSION: &str = "unsupported_version";
pub const ERROR_NOT_PAIRED: &str = "not_paired";
pub const ERROR_PAIRING_CLOSED: &str = "pairing_closed";
pub const ERROR_PAIRING_DECLINED: &str = "pairing_declined";
pub const ERROR_PAIRING_FAILED: &str = "pairing_failed";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct RawFrame {
    pub frame_type: u8,
    pub payload: Vec<u8>,
}

#[derive(Debug)]
pub enum FrameReadError {
    Eof,
    Timeout,
    PayloadTooLarge(usize),
    Io(io::Error),
}

impl std::fmt::Display for FrameReadError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            FrameReadError::Eof => write!(f, "EOF"),
            FrameReadError::Timeout => write!(f, "timeout"),
            FrameReadError::PayloadTooLarge(n) => {
                write!(f, "payload length {} exceeds max {}", n, MAX_PAYLOAD_LEN)
            }
            FrameReadError::Io(e) => write!(f, "io error: {}", e),
        }
    }
}

impl std::error::Error for FrameReadError {}

#[derive(Debug)]
pub enum ProtocolError {
    PayloadTooLarge(usize),
    Json(serde_json::Error),
    Io(io::Error),
}

impl std::fmt::Display for ProtocolError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            ProtocolError::PayloadTooLarge(n) => {
                write!(f, "payload length {} exceeds max {}", n, MAX_PAYLOAD_LEN)
            }
            ProtocolError::Json(e) => write!(f, "json error: {}", e),
            ProtocolError::Io(e) => write!(f, "io error: {}", e),
        }
    }
}

impl std::error::Error for ProtocolError {}

impl From<io::Error> for ProtocolError {
    fn from(value: io::Error) -> Self {
        ProtocolError::Io(value)
    }
}

impl From<serde_json::Error> for ProtocolError {
    fn from(value: serde_json::Error) -> Self {
        ProtocolError::Json(value)
    }
}

/// Encodes a binary frame: `[frame_type: u8][payload_len: u32 BE][payload]`.
pub fn encode_frame(frame_type: u8, payload: &[u8]) -> Result<Vec<u8>, ProtocolError> {
    if payload.len() > MAX_PAYLOAD_LEN {
        return Err(ProtocolError::PayloadTooLarge(payload.len()));
    }
    let mut buf = Vec::with_capacity(HEADER_LEN + payload.len());
    buf.push(frame_type);
    buf.extend_from_slice(&(payload.len() as u32).to_be_bytes());
    buf.extend_from_slice(payload);
    Ok(buf)
}

pub fn write_frame<W: Write>(
    writer: &mut W,
    frame_type: u8,
    payload: &[u8],
) -> Result<(), ProtocolError> {
    let bytes = encode_frame(frame_type, payload)?;
    writer.write_all(&bytes)?;
    writer.flush()?;
    Ok(())
}

pub fn write_json_frame<W: Write, T: Serialize>(
    writer: &mut W,
    frame_type: u8,
    value: &T,
) -> Result<(), ProtocolError> {
    let payload = serde_json::to_vec(value)?;
    write_frame(writer, frame_type, &payload)
}

fn read_exact_with_deadline<R: Read>(
    reader: &mut R,
    buf: &mut [u8],
    allow_initial_timeout: bool,
    deadline: Option<Instant>,
) -> Result<(), FrameReadError> {
    let mut offset = 0;
    while offset < buf.len() {
        // Checked before every read, so a peer trickling single bytes cannot outlast it.
        if offset > 0 && deadline.is_some_and(|dl| Instant::now() >= dl) {
            return Err(FrameReadError::Timeout);
        }
        match reader.read(&mut buf[offset..]) {
            Ok(0) => return Err(FrameReadError::Eof),
            Ok(n) => offset += n,
            Err(e) if e.kind() == ErrorKind::Interrupted => continue,
            Err(e) if e.kind() == ErrorKind::WouldBlock || e.kind() == ErrorKind::TimedOut => {
                if offset == 0 && allow_initial_timeout {
                    return Err(FrameReadError::Timeout);
                }
                if let Some(dl) = deadline {
                    if Instant::now() >= dl {
                        return Err(FrameReadError::Timeout);
                    }
                    continue;
                }
                return Err(FrameReadError::Timeout);
            }
            Err(e) => return Err(FrameReadError::Io(e)),
        }
    }
    Ok(())
}

/// Reads one binary frame cleanly.
///
/// If 0 bytes have arrived before a socket read timeout, returns `Err(FrameReadError::Timeout)`
/// without losing framing alignment. Once any byte of a frame arrives, continues reading the rest
/// of the frame up to `mid_frame_timeout` so split TCP segments never corrupt framing.
pub fn read_frame<R: Read>(
    reader: &mut R,
    mid_frame_timeout: Duration,
) -> Result<RawFrame, FrameReadError> {
    let mut header = [0u8; HEADER_LEN];
    let deadline = Instant::now() + mid_frame_timeout;
    read_exact_with_deadline(reader, &mut header, true, Some(deadline))?;

    let frame_type = header[0];
    let payload_len = u32::from_be_bytes([header[1], header[2], header[3], header[4]]) as usize;
    if payload_len > MAX_PAYLOAD_LEN {
        return Err(FrameReadError::PayloadTooLarge(payload_len));
    }

    let mut payload = vec![0u8; payload_len];
    if payload_len > 0 {
        let payload_deadline = Instant::now() + mid_frame_timeout;
        read_exact_with_deadline(reader, &mut payload, false, Some(payload_deadline))?;
    }

    Ok(RawFrame {
        frame_type,
        payload,
    })
}

/// Reads a frame that MUST complete before `deadline` (used for the 5s HELLO handshake).
pub fn read_frame_before<R: Read>(
    reader: &mut R,
    deadline: Instant,
) -> Result<RawFrame, FrameReadError> {
    let mut header = [0u8; HEADER_LEN];
    read_exact_with_deadline(reader, &mut header, false, Some(deadline))?;

    let frame_type = header[0];
    let payload_len = u32::from_be_bytes([header[1], header[2], header[3], header[4]]) as usize;
    if payload_len > MAX_PAYLOAD_LEN {
        return Err(FrameReadError::PayloadTooLarge(payload_len));
    }

    let mut payload = vec![0u8; payload_len];
    if payload_len > 0 {
        read_exact_with_deadline(reader, &mut payload, false, Some(deadline))?;
    }

    Ok(RawFrame {
        frame_type,
        payload,
    })
}

/// Constant-time string comparison for credential hashes.
pub fn constant_time_eq(a: &str, b: &str) -> bool {
    let ab = a.as_bytes();
    let bb = b.as_bytes();
    if ab.len() != bb.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in ab.iter().zip(bb.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

// --- UDP Discovery JSON ---

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct DiscoverPacket {
    pub magic: String,
    #[serde(rename = "type")]
    pub msg_type: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct OfferPacket {
    pub magic: String,
    #[serde(rename = "type")]
    pub msg_type: String,
    pub tcp_port: u16,
    /// Empty unless the user is pairing right now, so the PC does not announce its name to
    /// everyone on the network.
    pub host_name: String,
    pub auth_required: bool,
    #[serde(default)]
    pub version: u32,
    #[serde(default)]
    pub pc_id: String,
    #[serde(default)]
    pub pairing: bool,
}

/// Validates an incoming UDP discovery packet and produces the `offer` JSON bytes if valid.
/// Packets whose `magic` is not `"PHONE_KEY_V1"` or `type` is not `"discover"` return `None`.
pub fn handle_udp_discover(
    datagram: &[u8],
    tcp_port: u16,
    host_name: &str,
    pc_id: &str,
    pairing: bool,
) -> Option<Vec<u8>> {
    let pkt: DiscoverPacket = serde_json::from_slice(datagram).ok()?;
    if pkt.magic != PROTOCOL_MAGIC || pkt.msg_type != "discover" {
        return None;
    }
    let offer = OfferPacket {
        magic: PROTOCOL_MAGIC.to_string(),
        msg_type: "offer".to_string(),
        tcp_port,
        host_name: if pairing { host_name.to_string() } else { String::new() },
        auth_required: true,
        version: PROTOCOL_VERSION,
        pc_id: pc_id.to_string(),
        pairing,
    };
    serde_json::to_vec(&offer).ok()
}

// --- TCP JSON Frame Payloads ---

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct HelloPayload {
    pub version: u32,
    pub device_name: String,
    pub transport: String,
    #[serde(default)]
    pub device_id: String,
    #[serde(default)]
    pub token: String,
}

/// Phone → PC: starts pairing. `commit` hides the phone's nonce until ours is fixed.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PairStartPayload {
    pub version: u32,
    pub device_name: String,
    pub commit: String,
}

/// PC → phone: our nonce, or the reason pairing is refused.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PairChallengePayload {
    pub ok: bool,
    pub error: Option<String>,
    pub host_name: String,
    #[serde(default)]
    pub nonce: String,
}

/// Phone → PC: the nonce it committed to.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PairRevealPayload {
    pub nonce: String,
}

/// PC → phone: credentials once the person at the PC confirmed the code.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PairResultPayload {
    pub ok: bool,
    pub error: Option<String>,
    #[serde(default)]
    pub device_id: String,
    #[serde(default)]
    pub token: String,
}

/// Phone → PC once the person at the phone confirmed too, echoed back once the PC stored it.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct PairDonePayload {
    pub ok: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct HelloAckPayload {
    pub ok: bool,
    pub host_name: String,
    pub error: Option<String>,
    pub caps_lock: bool,
    pub num_lock: bool,
    pub scroll_lock: bool,
}

impl HelloAckPayload {
    pub fn ok(host_name: impl Into<String>, locks: LockStatePayload) -> Self {
        Self {
            ok: true,
            host_name: host_name.into(),
            error: None,
            caps_lock: locks.caps_lock,
            num_lock: locks.num_lock,
            scroll_lock: locks.scroll_lock,
        }
    }

    pub fn err(host_name: impl Into<String>, error_code: impl Into<String>) -> Self {
        Self {
            ok: false,
            host_name: host_name.into(),
            error: Some(error_code.into()),
            caps_lock: false,
            num_lock: false,
            scroll_lock: false,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct ControlPayload {
    pub cmd: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct KeyEventPayload {
    pub action: String,
    pub key: String,
    #[serde(default)]
    pub modifiers: Vec<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct TextInputPayload {
    pub text: String,
    #[serde(default)]
    pub enter: bool,
    #[serde(default)]
    pub shift_enter: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct MacroPayload {
    pub id: String,
}

#[derive(Debug, Clone, Copy, Default, Serialize, Deserialize, PartialEq, Eq)]
pub struct LockStatePayload {
    pub caps_lock: bool,
    pub num_lock: bool,
    pub scroll_lock: bool,
}
