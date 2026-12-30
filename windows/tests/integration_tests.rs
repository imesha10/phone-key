use phone_key_windows::adb::parse_adb_usb_devices;
use phone_key_windows::config::{load_or_create_at, Config};
use phone_key_windows::icon::{render_keyboard_icon_bgra, TrayIconState};
use phone_key_windows::injector::{InputEngine, KeyOp, MockInputBackend, RecordedEvent};
use phone_key_windows::keymap::{is_modifier, lookup_key, normalize_key_id, ALL_CANONICAL_KEYS};
use phone_key_windows::identity::Identity;
use phone_key_windows::pairing::{
    clean_device_name, nonce_commitment, verification_code, IssuedCredentials, PairedDevices,
};
use phone_key_windows::protocol::*;
use phone_key_windows::server::{Access, ConnectionStatus, PairPrompt, PhoneKeyServer, ServerOptions};
use phone_key_windows::storage::{from_hex, sha256, to_hex};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{ClientConfig, ClientConnection, DigitallySignedStruct, SignatureScheme, StreamOwned};
use std::io::{Cursor, Read, Write};
use std::net::{IpAddr, Ipv4Addr, SocketAddr, TcpStream, UdpSocket};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

// ============================================================================
// 1. Binary Framing & Bounds Guard Tests
// ============================================================================

#[test]
fn framing_big_endian_roundtrip_and_max_limit() {
    let payload = b"{\"ok\":true}";
    let encoded = encode_frame(FRAME_HELLO_ACK, payload).expect("encode should succeed");
    assert_eq!(encoded[0], 0x02);
    assert_eq!(&encoded[1..5], &(payload.len() as u32).to_be_bytes());
    assert_eq!(&encoded[5..], payload);

    let mut cursor = Cursor::new(encoded);
    let frame = read_frame(&mut cursor, Duration::from_secs(1)).expect("decode should succeed");
    assert_eq!(frame.frame_type, FRAME_HELLO_ACK);
    assert_eq!(frame.payload, payload);

    // Exact boundary 65536 MUST succeed
    let max_payload = vec![0xABu8; MAX_PAYLOAD_LEN];
    let max_encoded = encode_frame(FRAME_TEXT_INPUT, &max_payload).expect("65536 must succeed");
    let mut cursor = Cursor::new(max_encoded);
    let decoded = read_frame(&mut cursor, Duration::from_secs(1)).expect("65536 must decode");
    assert_eq!(decoded.payload.len(), MAX_PAYLOAD_LEN);

    // 65537 MUST be rejected on both encode and decode
    let oversized = vec![0u8; MAX_PAYLOAD_LEN + 1];
    assert!(matches!(
        encode_frame(FRAME_TEXT_INPUT, &oversized),
        Err(ProtocolError::PayloadTooLarge(65537))
    ));

    let mut bad_header = vec![FRAME_TEXT_INPUT];
    bad_header.extend_from_slice(&((MAX_PAYLOAD_LEN + 1) as u32).to_be_bytes());
    let mut cursor = Cursor::new(bad_header);
    assert!(matches!(
        read_frame(&mut cursor, Duration::from_secs(1)),
        Err(FrameReadError::PayloadTooLarge(65537))
    ));
}

struct ChunkedReader {
    data: Vec<u8>,
    pos: usize,
    chunk_size: usize,
}

impl Read for ChunkedReader {
    fn read(&mut self, buf: &mut [u8]) -> std::io::Result<usize> {
        if self.pos >= self.data.len() {
            return Ok(0);
        }
        let n = (self.data.len() - self.pos)
            .min(self.chunk_size)
            .min(buf.len());
        buf[..n].copy_from_slice(&self.data[self.pos..self.pos + n]);
        self.pos += n;
        Ok(n)
    }
}

#[test]
fn framing_handles_fragmented_byte_by_byte_stream() {
    let mut wire = encode_frame(FRAME_PING, &123456789u64.to_be_bytes()).unwrap();
    wire.extend_from_slice(&encode_frame(FRAME_CONTROL, br#"{"cmd":"release_all"}"#).unwrap());

    let mut reader = ChunkedReader {
        data: wire,
        pos: 0,
        chunk_size: 1,
    };

    let f1 = read_frame(&mut reader, Duration::from_secs(1)).unwrap();
    assert_eq!(f1.frame_type, FRAME_PING);
    assert_eq!(f1.payload, 123456789u64.to_be_bytes());

    let f2 = read_frame(&mut reader, Duration::from_secs(1)).unwrap();
    assert_eq!(f2.frame_type, FRAME_CONTROL);
    assert_eq!(f2.payload, br#"{"cmd":"release_all"}"#);
}

// ============================================================================
// 2. UDP Discovery Tests
// ============================================================================

#[test]
fn udp_discover_offer_and_magic_filtering() {
    let discover = br#"{"magic":"PHONE_KEY_V1","type":"discover"}"#;
    let offer = |pairing| -> OfferPacket {
        let reply = handle_udp_discover(discover, 55133, "DEV-PC", "ab12", pairing);
        serde_json::from_slice(&reply.expect("must reply")).unwrap()
    };

    let normal = offer(false);
    assert_eq!(normal.magic, PROTOCOL_MAGIC);
    assert_eq!(normal.msg_type, "offer");
    assert_eq!(normal.tcp_port, 55133);
    assert_eq!(normal.version, 2);
    assert_eq!(normal.pc_id, "ab12");
    assert!(normal.auth_required);
    assert!(!normal.pairing);
    assert_eq!(normal.host_name, "", "PC name must not be announced to the whole network");

    let pairing = offer(true);
    assert!(pairing.pairing);
    assert_eq!(pairing.host_name, "DEV-PC");

    // Wrong magic (e.g. Phone Mic), wrong type or malformed JSON MUST be silently ignored
    for bad in [
        br#"{"magic":"HANDY_PHONE_MIC_V1","type":"discover"}"#.as_slice(),
        br#"{"magic":"PHONE_KEY_V1","type":"offer"}"#,
        b"not json",
    ] {
        assert!(handle_udp_discover(bad, 55133, "DEV-PC", "ab12", true).is_none());
    }
}

// ============================================================================
// 3. Complete Canonical Key ID Mapping Audit against PROTOCOL.md Section 5.2
// ============================================================================

#[test]
fn keymap_matches_protocol_md_table_100_percent() {
    // 95 canonical keys in Section 5.2
    assert_eq!(ALL_CANONICAL_KEYS.len(), 95);

    // Letters a..z -> 0x41..0x5A, extended=false
    for (idx, ch) in ('a'..='z').enumerate() {
        let id = ch.to_string();
        let spec = lookup_key(&id).unwrap_or_else(|| panic!("missing letter {}", id));
        assert_eq!(spec.vk, 0x41 + idx as u16);
        assert!(!spec.extended);
    }

    // Digits 0..9 -> 0x30..0x39, extended=false
    for (idx, ch) in ('0'..='9').enumerate() {
        let id = ch.to_string();
        let spec = lookup_key(&id).unwrap_or_else(|| panic!("missing digit {}", id));
        assert_eq!(spec.vk, 0x30 + idx as u16);
        assert!(!spec.extended);
    }

    // Function keys f1..f12 -> 0x70..0x7B, extended=false
    for n in 1..=12u16 {
        let id = format!("f{}", n);
        let spec = lookup_key(&id).unwrap_or_else(|| panic!("missing {}", id));
        assert_eq!(spec.vk, 0x6F + n);
        assert!(!spec.extended);
    }

    // Explicit verification of every remaining canonical key and extended flag from PROTOCOL.md
    let expected: &[(&str, u16, bool)] = &[
        // Punctuation & Symbols
        ("grave", 0xC0, false),
        ("minus", 0xBD, false),
        ("equal", 0xBB, false),
        ("lbracket", 0xDB, false),
        ("rbracket", 0xDD, false),
        ("backslash", 0xDC, false),
        ("semicolon", 0xBA, false),
        ("apostrophe", 0xDE, false),
        ("comma", 0xBC, false),
        ("period", 0xBE, false),
        ("slash", 0xBF, false),
        // Whitespace, Editing & Control
        ("enter", 0x0D, false),
        ("tab", 0x09, false),
        ("backspace", 0x08, false),
        ("space", 0x20, false),
        ("escape", 0x1B, false),
        ("delete", 0x2E, true),
        ("insert", 0x2D, true),
        // Navigation & Arrows
        ("left", 0x25, true),
        ("right", 0x27, true),
        ("up", 0x26, true),
        ("down", 0x28, true),
        ("home", 0x24, true),
        ("end", 0x23, true),
        ("page_up", 0x21, true),
        ("page_down", 0x22, true),
        // System & Lock Keys
        ("print_screen", 0x2C, true),
        ("pause", 0x13, false),
        ("menu", 0x5D, true),
        ("caps_lock", 0x14, false),
        ("num_lock", 0x90, true),
        ("scroll_lock", 0x91, false),
        // Modifiers (explicit + aliases)
        ("lctrl", 0xA2, false),
        ("rctrl", 0xA3, true),
        ("lshift", 0xA0, false),
        ("rshift", 0xA1, false),
        ("lalt", 0xA4, false),
        ("ralt", 0xA5, true),
        ("lwin", 0x5B, true),
        ("rwin", 0x5C, true),
        ("ctrl", 0xA2, false),
        ("shift", 0xA0, false),
        ("alt", 0xA4, false),
        ("win", 0x5B, true),
        // Media & Volume
        ("media_play_pause", 0xB3, true),
        ("media_next", 0xB0, true),
        ("media_prev", 0xB1, true),
        ("media_stop", 0xB2, true),
        ("volume_up", 0xAF, true),
        ("volume_down", 0xAE, true),
        ("volume_mute", 0xAD, true),
    ];

    for &(id, vk, extended) in expected {
        let spec = lookup_key(id).unwrap_or_else(|| panic!("missing key {}", id));
        assert_eq!(spec.vk, vk, "VK mismatch for {}", id);
        assert_eq!(spec.extended, extended, "extended mismatch for {}", id);
    }

    assert_eq!(normalize_key_id("ctrl"), "lctrl");
    assert_eq!(normalize_key_id("shift"), "lshift");
    assert_eq!(normalize_key_id("alt"), "lalt");
    assert_eq!(normalize_key_id("win"), "lwin");
    assert!(is_modifier("ctrl"));
    assert!(is_modifier("rwin"));
    assert!(!is_modifier("enter"));
    assert!(lookup_key("nonexistent_key").is_none());
}

// ============================================================================
// 4. KEY_EVENT Semantics & Held-Key Release-All Safety Tests
// ============================================================================

#[test]
fn key_event_tap_respects_modifier_order_and_already_held_modifiers() {
    let backend = MockInputBackend::new();
    let mut engine = InputEngine::new(backend.clone());

    // Tap Ctrl+Shift+P with nothing held
    engine.handle_key_event(&KeyEventPayload {
        action: "tap".into(),
        key: "p".into(),
        modifiers: vec!["ctrl".into(), "shift".into(), "lctrl".into()], // duplicate lctrl deduped!
    });

    let lctrl = lookup_key("lctrl").unwrap();
    let lshift = lookup_key("lshift").unwrap();
    let key_p = lookup_key("p").unwrap();

    assert_eq!(
        backend.flatten_ops(),
        vec![
            KeyOp::KeyDown(lctrl),
            KeyOp::KeyDown(lshift),
            KeyOp::KeyDown(key_p),
            KeyOp::KeyUp(key_p),
            KeyOp::KeyUp(lshift),
            KeyOp::KeyUp(lctrl),
        ]
    );
    assert!(engine.active_held_keys().is_empty());

    // Now hold lctrl via "down", then tap with ["ctrl", "shift"] + "p":
    // lctrl must NOT be re-pressed or released by tap!
    backend.clear_events();
    engine.handle_key_event(&KeyEventPayload {
        action: "down".into(),
        key: "ctrl".into(),
        modifiers: vec![],
    });
    // Duplicate modifier down MUST be a no-op
    engine.handle_key_event(&KeyEventPayload {
        action: "down".into(),
        key: "lctrl".into(),
        modifiers: vec![],
    });
    assert_eq!(backend.flatten_ops(), vec![KeyOp::KeyDown(lctrl)]);

    backend.clear_events();
    engine.handle_key_event(&KeyEventPayload {
        action: "tap".into(),
        key: "p".into(),
        modifiers: vec!["ctrl".into(), "shift".into()],
    });
    assert_eq!(
        backend.flatten_ops(),
        vec![
            KeyOp::KeyDown(lshift),
            KeyOp::KeyDown(key_p),
            KeyOp::KeyUp(key_p),
            KeyOp::KeyUp(lshift),
        ]
    );
    assert_eq!(engine.active_held_keys(), &["lctrl"]);
}

#[test]
fn held_keys_typematic_repeat_and_release_all_order() {
    let backend = MockInputBackend::new();
    let mut engine = InputEngine::new(backend.clone());

    let lalt = lookup_key("lalt").unwrap();
    let lctrl = lookup_key("lctrl").unwrap();
    let left = lookup_key("left").unwrap();
    let a = lookup_key("a").unwrap();

    // Press modifiers then non-modifiers (including repeat down on non-modifier)
    for key in ["alt", "ctrl", "left", "left", "a"] {
        engine.handle_key_event(&KeyEventPayload {
            action: "down".into(),
            key: key.into(),
            modifiers: vec![],
        });
    }

    assert_eq!(
        backend.flatten_ops(),
        vec![
            KeyOp::KeyDown(lalt),
            KeyOp::KeyDown(lctrl),
            KeyOp::KeyDown(left),
            KeyOp::KeyDown(left), // typematic repeat emitted!
            KeyOp::KeyDown(a),
        ]
    );
    // Held set only has 1 entry for `left`
    assert_eq!(engine.active_held_keys(), &["lalt", "lctrl", "left", "a"]);

    // Up for unheld key is ignored safely
    backend.clear_events();
    engine.handle_key_event(&KeyEventPayload {
        action: "up".into(),
        key: "z".into(),
        modifiers: vec![],
    });
    assert!(backend.flatten_ops().is_empty());

    // release_all MUST emit KeyUp for non-modifiers FIRST, then modifiers!
    let released = engine.release_all();
    assert_eq!(released, 4);
    assert!(engine.active_held_keys().is_empty());
    assert_eq!(
        backend.flatten_ops(),
        vec![
            KeyOp::KeyUp(a),
            KeyOp::KeyUp(left),
            KeyOp::KeyUp(lctrl),
            KeyOp::KeyUp(lalt),
        ]
    );

    // Calling release_all again is a clean no-op
    backend.clear_events();
    assert_eq!(engine.release_all(), 0);
    assert!(backend.flatten_ops().is_empty());
}

// ============================================================================
// 5. TEXT_INPUT Unicode, Emoji Surrogate Pairs, Newlines, Tabs & Trailing Enter
// ============================================================================

#[test]
fn text_input_utf16_emoji_surrogate_pairs_and_whitespace() {
    let backend = MockInputBackend::new();
    let mut engine = InputEngine::new(backend.clone());

    let enter = lookup_key("enter").unwrap();
    let tab = lookup_key("tab").unwrap();
    let lshift = lookup_key("lshift").unwrap();

    // Test CRLF, standalone CR, LF, Tab, BMP non-ASCII (é), and supplementary emoji (👋 U+1F44B)
    engine.handle_text_input(&TextInputPayload {
        text: "A\r\nB\rC\té👋".into(),
        enter: true,
        shift_enter: true, // shift_enter MUST take precedence over enter!
    });

    let mut expected_emoji_units = [0u16; 2];
    let emoji_slice = '👋'.encode_utf16(&mut expected_emoji_units);
    assert_eq!(emoji_slice, &[0xD83D, 0xDC4B]);

    let events = backend.snapshot_events();
    // First batch is the text body (including contiguous surrogate pair), second batch is Shift+Enter
    assert_eq!(events.len(), 2);
    assert_eq!(
        events[0],
        RecordedEvent::Batch(vec![
            KeyOp::UnicodeUnit('A' as u16),
            KeyOp::KeyDown(enter),
            KeyOp::KeyUp(enter),
            KeyOp::UnicodeUnit('B' as u16),
            KeyOp::KeyDown(enter),
            KeyOp::KeyUp(enter),
            KeyOp::UnicodeUnit('C' as u16),
            KeyOp::KeyDown(tab),
            KeyOp::KeyUp(tab),
            KeyOp::UnicodeUnit('é' as u16),
            KeyOp::UnicodeUnit(0xD83D),
            KeyOp::UnicodeUnit(0xDC4B),
        ])
    );
    assert_eq!(
        events[1],
        RecordedEvent::Batch(vec![
            KeyOp::KeyDown(lshift),
            KeyOp::KeyDown(enter),
            KeyOp::KeyUp(enter),
            KeyOp::KeyUp(lshift),
        ])
    );

    // Verify large emoji string never splits a surrogate pair across batches
    backend.clear_events();
    let many_emojis: String = "👋".repeat(200);
    engine.handle_text_input(&TextInputPayload {
        text: many_emojis,
        enter: true,
        shift_enter: false,
    });
    for ev in backend.snapshot_events() {
        if let RecordedEvent::Batch(ops) = ev {
            let mut i = 0;
            while i < ops.len() {
                if let KeyOp::UnicodeUnit(u) = ops[i] {
                    if (0xD800..=0xDBFF).contains(&u) {
                        assert!(
                            i + 1 < ops.len(),
                            "high surrogate split at end of batch!"
                        );
                        assert_eq!(ops[i + 1], KeyOp::UnicodeUnit(0xDC4B));
                        i += 2;
                        continue;
                    }
                }
                i += 1;
            }
        }
    }
}

// ============================================================================
// 6. All 12 MACRO Expansion Tests
// ============================================================================

#[test]
fn macro_neovim_save_and_save_quit_exact_sequences() {
    let backend = MockInputBackend::new();
    let mut engine = InputEngine::new(backend.clone());

    let esc = lookup_key("escape").unwrap();
    let enter = lookup_key("enter").unwrap();

    engine.handle_macro(&MacroPayload {
        id: "neovim_save".into(),
    });
    assert_eq!(
        backend.snapshot_events(),
        vec![
            RecordedEvent::Batch(vec![KeyOp::KeyDown(esc), KeyOp::KeyUp(esc)]),
            RecordedEvent::Sleep(Duration::from_millis(25)),
            RecordedEvent::Batch(vec![
                KeyOp::UnicodeUnit(':' as u16),
                KeyOp::UnicodeUnit('w' as u16),
            ]),
            RecordedEvent::Batch(vec![KeyOp::KeyDown(enter), KeyOp::KeyUp(enter)]),
        ]
    );

    backend.clear_events();
    engine.handle_macro(&MacroPayload {
        id: "neovim_save_quit".into(),
    });
    assert_eq!(
        backend.snapshot_events(),
        vec![
            RecordedEvent::Batch(vec![KeyOp::KeyDown(esc), KeyOp::KeyUp(esc)]),
            RecordedEvent::Sleep(Duration::from_millis(25)),
            RecordedEvent::Batch(vec![
                KeyOp::UnicodeUnit(':' as u16),
                KeyOp::UnicodeUnit('w' as u16),
                KeyOp::UnicodeUnit('q' as u16),
            ]),
            RecordedEvent::Batch(vec![KeyOp::KeyDown(enter), KeyOp::KeyUp(enter)]),
        ]
    );
}

#[test]
fn macro_all_ctrl_editing_shortcuts_and_unknown_ignored() {
    let backend = MockInputBackend::new();
    let mut engine = InputEngine::new(backend.clone());
    let lctrl = lookup_key("lctrl").unwrap();

    let cases = [
        ("word_backspace", "backspace"),
        ("word_delete", "delete"),
        ("word_left", "left"),
        ("word_right", "right"),
        ("undo", "z"),
        ("redo", "y"),
        ("select_all", "a"),
        ("copy", "c"),
        ("cut", "x"),
        ("paste", "v"),
    ];

    for (macro_id, target_key) in cases {
        backend.clear_events();
        engine.handle_macro(&MacroPayload {
            id: macro_id.into(),
        });
        let spec = lookup_key(target_key).unwrap();
        assert_eq!(
            backend.flatten_ops(),
            vec![
                KeyOp::KeyDown(lctrl),
                KeyOp::KeyDown(spec),
                KeyOp::KeyUp(spec),
                KeyOp::KeyUp(lctrl),
            ],
            "macro {} mismatch",
            macro_id
        );
    }

    // Unknown macro safely ignored
    backend.clear_events();
    engine.handle_macro(&MacroPayload {
        id: "unknown_macro".into(),
    });
    assert!(backend.flatten_ops().is_empty());
}

// ============================================================================
// 7. Live Loopback Server Integration Tests (Encryption, Auth, Failover, Safety)
// ============================================================================

struct TestPc {
    server: PhoneKeyServer<MockInputBackend>,
    backend: MockInputBackend,
    credentials: IssuedCredentials,
    fingerprint: [u8; 32],
    prompts: Arc<Mutex<Vec<PairPrompt>>>,
}

fn test_options() -> ServerOptions {
    ServerOptions {
        bind_ip: IpAddr::V4(Ipv4Addr::LOCALHOST),
        tcp_port: 0,
        udp_port: 0,
        host_name: "TEST-HOST".to_string(),
        held_key_timeout: Duration::from_millis(3500),
        idle_timeout: Duration::from_secs(12),
        lock_poll_interval: Duration::from_millis(100),
        handshake_timeout: Duration::from_secs(2),
        pairing_confirm_timeout: Duration::from_secs(2),
    }
}

/// Starts a server that already knows one phone. `accept_pairing` is what the person at the PC
/// answers when asked about a new one.
fn start_pc(options: ServerOptions, accept_pairing: bool) -> TestPc {
    let identity = Identity::ephemeral().unwrap();
    let fingerprint = *identity.fingerprint();
    let devices = PairedDevices::in_memory();
    let credentials = IssuedCredentials::generate().unwrap();
    devices.add("Galaxy S23", &credentials).unwrap();
    let prompts = Arc::new(Mutex::new(Vec::new()));
    let seen = Arc::clone(&prompts);
    let access = Access {
        identity,
        devices,
        confirm_pairing: Arc::new(move |p: &PairPrompt| {
            seen.lock().unwrap().push(p.clone());
            accept_pairing
        }),
    };
    let backend = MockInputBackend::new();
    let server = PhoneKeyServer::start(options, access, backend.clone(), Arc::new(|| {}))
        .expect("server must start");
    TestPc {
        server,
        backend,
        credentials,
        fingerprint,
        prompts,
    }
}

type Client = StreamOwned<ClientConnection, TcpStream>;

/// Accepts any certificate; tests compare the fingerprint themselves, as a phone does.
#[derive(Debug)]
struct AcceptAny;

impl ServerCertVerifier for AcceptAny {
    fn verify_server_cert(
        &self,
        _: &CertificateDer<'_>,
        _: &[CertificateDer<'_>],
        _: &ServerName<'_>,
        _: &[u8],
        _: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        Ok(ServerCertVerified::assertion())
    }
    fn verify_tls12_signature(
        &self,
        _: &[u8],
        _: &CertificateDer<'_>,
        _: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        unreachable!("the server must only speak TLS 1.3")
    }
    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        rustls::crypto::verify_tls13_signature(message, cert, dss, &algorithms())
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        algorithms().supported_schemes()
    }
}

#[allow(deprecated)]
fn provider() -> rustls::crypto::CryptoProvider {
    rustls::crypto::ring::default_provider()
}

fn algorithms() -> rustls::crypto::WebPkiSupportedAlgorithms {
    provider().signature_verification_algorithms
}

/// Opens an encrypted connection and returns it with the certificate fingerprint it saw.
fn connect_tls(addr: SocketAddr) -> (Client, [u8; 32]) {
    let config = ClientConfig::builder_with_provider(Arc::new(provider()))
        .with_protocol_versions(&[&rustls::version::TLS13])
        .unwrap()
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(AcceptAny))
        .with_no_client_auth();
    let mut conn =
        ClientConnection::new(Arc::new(config), ServerName::try_from("phone-key.local").unwrap())
            .unwrap();
    let mut sock = TcpStream::connect(addr).expect("tcp connect");
    sock.set_nodelay(true).unwrap();
    sock.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
    while conn.is_handshaking() {
        conn.complete_io(&mut sock).expect("tls handshake");
    }
    let fingerprint = sha256(&[conn.peer_certificates().unwrap()[0].as_ref()]);
    (StreamOwned::new(conn, sock), fingerprint)
}

fn connect_hello(
    addr: SocketAddr,
    transport: &str,
    credentials: &IssuedCredentials,
) -> (Client, HelloAckPayload) {
    let (mut client, _) = connect_tls(addr);
    let ack = say_hello(&mut client, PROTOCOL_VERSION, transport, credentials);
    (client, ack)
}

fn say_hello(
    client: &mut Client,
    version: u32,
    transport: &str,
    credentials: &IssuedCredentials,
) -> HelloAckPayload {
    let hello = HelloPayload {
        version,
        device_name: "Galaxy S23".to_string(),
        transport: transport.to_string(),
        device_id: credentials.device_id.clone(),
        token: credentials.token.clone(),
    };
    write_json_frame(client, FRAME_HELLO, &hello).unwrap();
    read_json(client, FRAME_HELLO_ACK)
}

fn read_json<T: serde::de::DeserializeOwned>(client: &mut Client, frame_type: u8) -> T {
    let frame = read_frame(client, Duration::from_secs(2)).expect("must read frame");
    assert_eq!(frame.frame_type, frame_type);
    serde_json::from_slice(&frame.payload).unwrap()
}

fn send_key(client: &mut Client, action: &str, key: &str) {
    let event = KeyEventPayload {
        action: action.into(),
        key: key.into(),
        modifiers: vec![],
    };
    write_json_frame(client, FRAME_KEY_EVENT, &event).unwrap();
}

fn assert_closed(client: &mut Client) {
    let closed = read_frame(client, Duration::from_secs(2));
    assert!(
        matches!(closed, Err(FrameReadError::Eof) | Err(FrameReadError::Io(_))),
        "connection must be closed, got {:?}",
        closed
    );
}

fn stranger() -> IssuedCredentials {
    IssuedCredentials::generate().unwrap()
}

/// Runs the phone's side of pairing up to the PC's verdict. Returns the code the phone shows.
fn pair_until_result(client: &mut Client, seen: &[u8; 32]) -> (String, PairResultPayload) {
    let phone_nonce = [7u8; 32];
    let start = PairStartPayload {
        version: PROTOCOL_VERSION,
        device_name: "New\nPhone".into(),
        commit: to_hex(&nonce_commitment(&phone_nonce)),
    };
    write_json_frame(client, FRAME_PAIR_START, &start).unwrap();
    let challenge: PairChallengePayload = read_json(client, FRAME_PAIR_CHALLENGE);
    assert!(challenge.ok, "pairing refused: {:?}", challenge.error);
    let reveal = PairRevealPayload {
        nonce: to_hex(&phone_nonce),
    };
    write_json_frame(client, FRAME_PAIR_REVEAL, &reveal).unwrap();
    let code = verification_code(seen, &phone_nonce, &from_hex(&challenge.nonce).unwrap());
    (code, read_json(client, FRAME_PAIR_RESULT))
}

#[test]
fn server_udp_discovery_auth_ping_pong_lock_state_and_disconnect_release() {
    let TestPc {
        mut server,
        backend,
        credentials,
        fingerprint,
        ..
    } = start_pc(test_options(), false);
    backend.set_lock_state(LockStatePayload {
        caps_lock: true,
        num_lock: true,
        scroll_lock: false,
    });

    // 1. Live UDP discovery test
    let udp_client = UdpSocket::bind("127.0.0.1:0").unwrap();
    udp_client
        .set_read_timeout(Some(Duration::from_secs(1)))
        .unwrap();
    udp_client
        .send_to(
            br#"{"magic":"PHONE_KEY_V1","type":"discover"}"#,
            server.udp_addr(),
        )
        .unwrap();
    let mut buf = [0u8; 512];
    let (n, _) = udp_client.recv_from(&mut buf).expect("must receive offer");
    let offer: OfferPacket = serde_json::from_slice(&buf[..n]).unwrap();
    assert_eq!(offer.magic, PROTOCOL_MAGIC);
    assert_eq!(offer.type_field_check(), "offer");
    assert_eq!(offer.tcp_port, server.tcp_addr().port());
    assert_eq!(offer.host_name, "");
    assert_eq!(offer.pc_id, to_hex(&fingerprint[..8]));

    // 2. Unknown phone rejected cleanly
    let (mut bad_stream, bad_ack) = connect_hello(server.tcp_addr(), "wifi", &stranger());
    assert!(!bad_ack.ok);
    assert_eq!(bad_ack.error.as_deref(), Some(ERROR_NOT_PAIRED));
    assert_closed(&mut bad_stream);

    // 3. Unsupported version rejected cleanly
    {
        let (mut s, _) = connect_tls(server.tcp_addr());
        let ack = say_hello(&mut s, 99, "wifi", &credentials);
        assert!(!ack.ok);
        assert_eq!(ack.error.as_deref(), Some(ERROR_UNSUPPORTED_VERSION));
    }

    // 4. Paired phone connects, returns HELLO_ACK + initial LOCK_STATE
    let (mut client, ack) = connect_hello(server.tcp_addr(), "wifi", &credentials);
    assert!(ack.ok);
    assert_eq!(ack.error, None);
    assert_eq!(ack.host_name, "TEST-HOST");
    assert!(ack.caps_lock);
    assert!(ack.num_lock);
    assert!(!ack.scroll_lock);

    let lock_frame = read_frame(&mut client, Duration::from_secs(2)).unwrap();
    assert_eq!(lock_frame.frame_type, FRAME_LOCK_STATE);
    let locks: LockStatePayload = serde_json::from_slice(&lock_frame.payload).unwrap();
    assert_eq!(
        locks,
        LockStatePayload {
            caps_lock: true,
            num_lock: true,
            scroll_lock: false
        }
    );

    // 5. PING -> PONG exact 8-byte echo
    let ping_ts = 1_735_471_234_567u64.to_be_bytes();
    write_frame(&mut client, FRAME_PING, &ping_ts).unwrap();
    let pong = read_until_frame_type(&mut client, FRAME_PONG, Duration::from_secs(2));
    assert_eq!(pong.payload, ping_ts);

    // 6. Unknown frame type (<= 65536 bytes) discarded cleanly without dropping session
    write_frame(&mut client, 0x7F, b"future-extension-data").unwrap();

    // 7. Dynamic LOCK_STATE change pushes new 0x13 LOCK_STATE frame
    backend.set_lock_state(LockStatePayload {
        caps_lock: false,
        num_lock: true,
        scroll_lock: true,
    });
    let updated_lock = read_until_frame_type(&mut client, FRAME_LOCK_STATE, Duration::from_secs(2));
    let updated: LockStatePayload = serde_json::from_slice(&updated_lock.payload).unwrap();
    assert_eq!(
        updated,
        LockStatePayload {
            caps_lock: false,
            num_lock: true,
            scroll_lock: true
        }
    );

    // 8. notify_usb_reverse_ready sends CONTROL switch_to_usb over Wi-Fi session
    assert!(server.is_wifi_active());
    server.notify_usb_reverse_ready();
    let ctrl_frame = read_until_frame_type(&mut client, FRAME_CONTROL, Duration::from_secs(2));
    let ctrl: ControlPayload = serde_json::from_slice(&ctrl_frame.payload).unwrap();
    assert_eq!(ctrl.cmd, "switch_to_usb");

    // 9. Hold keys, then drop TCP abruptly -> server MUST immediately emit KeyUp for all held keys!
    backend.clear_events();
    write_json_frame(
        &mut client,
        FRAME_KEY_EVENT,
        &KeyEventPayload {
            action: "down".into(),
            key: "ctrl".into(),
            modifiers: vec![],
        },
    )
    .unwrap();
    write_json_frame(
        &mut client,
        FRAME_KEY_EVENT,
        &KeyEventPayload {
            action: "down".into(),
            key: "j".into(),
            modifiers: vec![],
        },
    )
    .unwrap();
    wait_for(|| backend.flatten_ops().len() >= 2, Duration::from_secs(2));

    // Abruptly drop socket without sending KEYUP!
    drop(client);

    let lctrl = lookup_key("lctrl").unwrap();
    let key_j = lookup_key("j").unwrap();
    wait_for(
        || {
            let ops = backend.flatten_ops();
            ops.contains(&KeyOp::KeyUp(key_j)) && ops.contains(&KeyOp::KeyUp(lctrl))
        },
        Duration::from_secs(2),
    );

    let ops = backend.flatten_ops();
    let j_up_pos = ops.iter().position(|o| *o == KeyOp::KeyUp(key_j)).unwrap();
    let ctrl_up_pos = ops.iter().position(|o| *o == KeyOp::KeyUp(lctrl)).unwrap();
    assert!(j_up_pos < ctrl_up_pos, "non-modifier must release before modifier");

    server.shutdown();
}

#[test]
fn server_usb_supersedes_wifi_releasing_held_keys_with_zero_dropped_input() {
    let TestPc {
        mut server,
        backend,
        credentials,
        ..
    } = start_pc(test_options(), false);

    // 1. Connect over Wi-Fi and hold Shift
    let (mut wifi_client, wifi_ack) = connect_hello(server.tcp_addr(), "wifi", &credentials);
    assert!(wifi_ack.ok);
    let _ = read_frame(&mut wifi_client, Duration::from_secs(2)).unwrap(); // initial LOCK_STATE

    write_json_frame(
        &mut wifi_client,
        FRAME_KEY_EVENT,
        &KeyEventPayload {
            action: "down".into(),
            key: "shift".into(),
            modifiers: vec![],
        },
    )
    .unwrap();
    let lshift = lookup_key("lshift").unwrap();
    wait_for(
        || backend.flatten_ops().contains(&KeyOp::KeyDown(lshift)),
        Duration::from_secs(2),
    );

    // 2. USB connection arrives and authenticates -> MUST release Wi-Fi's held Shift,
    // close Wi-Fi socket, update status to USB, and accept USB input with zero drops!
    let (mut usb_client, usb_ack) = connect_hello(server.tcp_addr(), "usb", &credentials);
    assert!(usb_ack.ok);
    let _ = read_frame(&mut usb_client, Duration::from_secs(2)).unwrap(); // initial LOCK_STATE

    // Send text immediately on USB
    write_json_frame(
        &mut usb_client,
        FRAME_TEXT_INPUT,
        &TextInputPayload {
            text: "ok".into(),
            enter: false,
            shift_enter: false,
        },
    )
    .unwrap();

    wait_for(
        || {
            let ops = backend.flatten_ops();
            ops.contains(&KeyOp::KeyUp(lshift))
                && ops.contains(&KeyOp::UnicodeUnit('o' as u16))
                && ops.contains(&KeyOp::UnicodeUnit('k' as u16))
        },
        Duration::from_secs(2),
    );

    let ops = backend.flatten_ops();
    let shift_up_pos = ops.iter().position(|o| *o == KeyOp::KeyUp(lshift)).unwrap();
    let o_pos = ops
        .iter()
        .position(|o| *o == KeyOp::UnicodeUnit('o' as u16))
        .unwrap();
    assert!(
        shift_up_pos < o_pos,
        "old Wi-Fi held key must release BEFORE new USB input!"
    );

    // Server status MUST show USB (NOT Waiting from Wi-Fi teardown!)
    assert!(matches!(
        server.status(),
        ConnectionStatus::Connected { ref transport, .. } if transport == "usb"
    ));

    // Old Wi-Fi socket MUST be closed
    assert!(matches!(
        read_frame(&mut wifi_client, Duration::from_secs(2)),
        Err(FrameReadError::Eof) | Err(FrameReadError::Io(_))
    ));

    server.shutdown();
}

#[test]
fn server_dead_peer_watchdog_releases_held_keys() {
    // Use a short timeout so the test finishes fast
    let options = ServerOptions {
        held_key_timeout: Duration::from_millis(400),
        ..test_options()
    };
    let TestPc {
        mut server,
        backend,
        credentials,
        ..
    } = start_pc(options, false);

    let (mut client, ack) = connect_hello(server.tcp_addr(), "usb", &credentials);
    assert!(ack.ok);
    let _ = read_frame(&mut client, Duration::from_secs(1)).unwrap();

    write_json_frame(
        &mut client,
        FRAME_KEY_EVENT,
        &KeyEventPayload {
            action: "down".into(),
            key: "alt".into(),
            modifiers: vec![],
        },
    )
    .unwrap();
    let lalt = lookup_key("lalt").unwrap();
    wait_for(
        || backend.flatten_ops().contains(&KeyOp::KeyDown(lalt)),
        Duration::from_secs(1),
    );

    // Keep socket open but go completely silent -> dead-peer watchdog MUST fire and release alt!
    wait_for(
        || backend.flatten_ops().contains(&KeyOp::KeyUp(lalt)),
        Duration::from_secs(2),
    );

    server.shutdown();
}

#[test]
fn server_wire_macro_release_all_oversized_and_failed_auth_preserves_session() {
    let TestPc {
        mut server,
        backend,
        credentials,
        ..
    } = start_pc(test_options(), false);

    // 1. Establish valid session
    let (mut client, ack) = connect_hello(server.tcp_addr(), "usb", &credentials);
    assert!(ack.ok);
    let _ = read_frame(&mut client, Duration::from_secs(2)).unwrap(); // initial LOCK_STATE

    // 2. Unauthorized intruder MUST NOT disrupt active session!
    let (_bad_stream, bad_ack) = connect_hello(server.tcp_addr(), "wifi", &stranger());
    assert!(!bad_ack.ok);
    assert_eq!(bad_ack.error.as_deref(), Some(ERROR_NOT_PAIRED));

    // 3. Active session continues working: send MACRO neovim_save over TCP
    write_json_frame(
        &mut client,
        FRAME_MACRO,
        &MacroPayload {
            id: "neovim_save".into(),
        },
    )
    .unwrap();
    let esc = lookup_key("escape").unwrap();
    let enter = lookup_key("enter").unwrap();
    wait_for(
        || {
            let ops = backend.flatten_ops();
            ops.contains(&KeyOp::KeyDown(esc))
                && ops.contains(&KeyOp::UnicodeUnit(':' as u16))
                && ops.contains(&KeyOp::UnicodeUnit('w' as u16))
                && ops.contains(&KeyOp::KeyUp(enter))
        },
        Duration::from_secs(2),
    );

    // 4. Hold key + send CONTROL release_all -> releases key while keeping session alive!
    backend.clear_events();
    write_json_frame(
        &mut client,
        FRAME_KEY_EVENT,
        &KeyEventPayload {
            action: "down".into(),
            key: "win".into(),
            modifiers: vec![],
        },
    )
    .unwrap();
    let lwin = lookup_key("lwin").unwrap();
    wait_for(
        || backend.flatten_ops().contains(&KeyOp::KeyDown(lwin)),
        Duration::from_secs(2),
    );

    write_json_frame(
        &mut client,
        FRAME_CONTROL,
        &ControlPayload {
            cmd: "release_all".into(),
        },
    )
    .unwrap();
    wait_for(
        || backend.flatten_ops().contains(&KeyOp::KeyUp(lwin)),
        Duration::from_secs(2),
    );

    // 5. Hold key again, then send oversized frame header (>65536) -> server MUST close & release!
    backend.clear_events();
    write_json_frame(
        &mut client,
        FRAME_KEY_EVENT,
        &KeyEventPayload {
            action: "down".into(),
            key: "ctrl".into(),
            modifiers: vec![],
        },
    )
    .unwrap();
    let lctrl = lookup_key("lctrl").unwrap();
    wait_for(
        || backend.flatten_ops().contains(&KeyOp::KeyDown(lctrl)),
        Duration::from_secs(2),
    );

    let mut bad_hdr = vec![FRAME_TEXT_INPUT];
    bad_hdr.extend_from_slice(&((MAX_PAYLOAD_LEN + 1) as u32).to_be_bytes());
    client.write_all(&bad_hdr).unwrap();
    client.flush().unwrap();

    wait_for(
        || backend.flatten_ops().contains(&KeyOp::KeyUp(lctrl)),
        Duration::from_secs(2),
    );

    server.shutdown();
}

#[test]
fn silent_phone_is_kept_longer_when_no_key_is_held() {
    let options = ServerOptions {
        held_key_timeout: Duration::from_millis(200),
        idle_timeout: Duration::from_millis(1200),
        ..test_options()
    };
    let pc = start_pc(options, false);
    let (mut client, ack) = connect_hello(pc.server.tcp_addr(), "wifi", &pc.credentials);
    assert!(ack.ok);

    // Well past the held-key limit an idle phone is still connected...
    std::thread::sleep(Duration::from_millis(700));
    send_key(&mut client, "tap", "a");
    let a = lookup_key("a").unwrap();
    wait_for(|| pc.backend.flatten_ops().contains(&KeyOp::KeyUp(a)), Duration::from_secs(1));

    // ...but not forever.
    wait_for(
        || matches!(pc.server.status(), ConnectionStatus::Waiting { .. }),
        Duration::from_secs(3),
    );
}

#[test]
fn unencrypted_connections_are_never_acted_on() {
    let pc = start_pc(test_options(), false);

    // An old (version 1) phone is told to update...
    let mut old_phone = TcpStream::connect(pc.server.tcp_addr()).unwrap();
    old_phone.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
    let v1_hello = br#"{"version":1,"device_name":"Old","transport":"wifi","pin":""}"#;
    let mut burst = encode_frame(FRAME_HELLO, v1_hello).unwrap();
    burst.extend(encode_frame(FRAME_TEXT_INPUT, br#"{"text":"calc","enter":true}"#).unwrap());
    old_phone.write_all(&burst).unwrap();
    let reply = read_frame(&mut old_phone, Duration::from_secs(2)).unwrap();
    let ack: HelloAckPayload = serde_json::from_slice(&reply.payload).unwrap();
    assert!(!ack.ok);
    assert_eq!(ack.error.as_deref(), Some(ERROR_UNSUPPORTED_VERSION));

    // ...and anything else in the clear is dropped.
    let mut raw = TcpStream::connect(pc.server.tcp_addr()).unwrap();
    raw.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
    let _ = raw.write_all(&encode_frame(FRAME_TEXT_INPUT, br#"{"text":"calc"}"#).unwrap());
    assert!(!matches!(raw.read(&mut [0u8; 16]), Ok(n) if n > 0));

    assert!(pc.backend.flatten_ops().is_empty());
}

#[test]
fn input_sent_without_authenticating_is_ignored() {
    let pc = start_pc(test_options(), false);
    let (mut client, _) = connect_tls(pc.server.tcp_addr());
    let text = TextInputPayload {
        text: "calc".into(),
        enter: true,
        shift_enter: false,
    };
    write_json_frame(&mut client, FRAME_TEXT_INPUT, &text).unwrap();
    assert_closed(&mut client);

    // The right device id with a wrong token is not enough either.
    let forged = IssuedCredentials {
        device_id: pc.credentials.device_id.clone(),
        token: stranger().token,
    };
    let (_, ack) = connect_hello(pc.server.tcp_addr(), "wifi", &forged);
    assert_eq!(ack.error.as_deref(), Some(ERROR_NOT_PAIRED));
    assert!(pc.backend.flatten_ops().is_empty());
}

#[test]
fn pairing_admits_a_phone_after_both_sides_confirm() {
    let pc = start_pc(test_options(), true);
    pc.server.open_pairing(Duration::from_secs(5));

    let (mut client, seen) = connect_tls(pc.server.tcp_addr());
    assert_eq!(seen, pc.fingerprint);
    let (phone_code, result) = pair_until_result(&mut client, &seen);
    assert!(result.ok);
    let credentials = IssuedCredentials {
        device_id: result.device_id,
        token: result.token,
    };

    let prompt = pc.prompts.lock().unwrap()[0].clone();
    assert_eq!(prompt.code, phone_code, "both screens must show the same code");
    assert_eq!(prompt.device_name, "NewPhone", "line breaks must not reach the dialog");

    // Not valid until the person at the phone confirmed as well.
    let (_, early) = connect_hello(pc.server.tcp_addr(), "wifi", &credentials);
    assert_eq!(early.error.as_deref(), Some(ERROR_NOT_PAIRED));

    write_json_frame(&mut client, FRAME_PAIR_DONE, &PairDonePayload { ok: true }).unwrap();
    let saved: PairDonePayload = read_json(&mut client, FRAME_PAIR_DONE);
    assert!(saved.ok);
    let (_session, ack) = connect_hello(pc.server.tcp_addr(), "wifi", &credentials);
    assert!(ack.ok);

    // The window admits one attempt only, which is what makes a 6-digit code strong enough.
    let (mut second, _) = connect_tls(pc.server.tcp_addr());
    assert_eq!(start_refusal(&mut second), ERROR_PAIRING_CLOSED);
}

#[test]
fn pairing_is_refused_when_closed_declined_or_tampered_with() {
    // Not opened by the user.
    let pc = start_pc(test_options(), true);
    let (mut client, _) = connect_tls(pc.server.tcp_addr());
    assert_eq!(start_refusal(&mut client), ERROR_PAIRING_CLOSED);

    // Opened, but the time is up.
    pc.server.open_pairing(Duration::ZERO);
    let (mut client, _) = connect_tls(pc.server.tcp_addr());
    assert_eq!(start_refusal(&mut client), ERROR_PAIRING_CLOSED);

    // A nonce other than the committed one: someone is trying to steer the code.
    pc.server.open_pairing(Duration::from_secs(5));
    let (mut client, _) = connect_tls(pc.server.tcp_addr());
    let start = PairStartPayload {
        version: PROTOCOL_VERSION,
        device_name: "x".into(),
        commit: to_hex(&nonce_commitment(&[1u8; 32])),
    };
    write_json_frame(&mut client, FRAME_PAIR_START, &start).unwrap();
    let challenge: PairChallengePayload = read_json(&mut client, FRAME_PAIR_CHALLENGE);
    assert!(challenge.ok);
    let other = PairRevealPayload {
        nonce: to_hex(&[2u8; 32]),
    };
    write_json_frame(&mut client, FRAME_PAIR_REVEAL, &other).unwrap();
    let result: PairResultPayload = read_json(&mut client, FRAME_PAIR_RESULT);
    assert_eq!(result.error.as_deref(), Some(ERROR_PAIRING_FAILED));
    assert!(pc.prompts.lock().unwrap().is_empty(), "user must not even be asked");

    // Declined on the phone after the PC said yes.
    pc.server.open_pairing(Duration::from_secs(5));
    let (mut client, seen) = connect_tls(pc.server.tcp_addr());
    assert!(pair_until_result(&mut client, &seen).1.ok);
    write_json_frame(&mut client, FRAME_PAIR_DONE, &PairDonePayload { ok: false }).unwrap();
    assert_closed(&mut client);
    assert_eq!(pc.server.paired_device_count(), 1);

    // Declined on the PC.
    let strict = start_pc(test_options(), false);
    strict.server.open_pairing(Duration::from_secs(5));
    let (mut client, seen) = connect_tls(strict.server.tcp_addr());
    let (_, result) = pair_until_result(&mut client, &seen);
    assert_eq!(result.error.as_deref(), Some(ERROR_PAIRING_DECLINED));
    assert!(result.token.is_empty());
    assert_eq!(strict.server.paired_device_count(), 1);
}

#[test]
fn forgetting_phones_disconnects_and_locks_them_out() {
    let pc = start_pc(test_options(), false);
    let (mut client, ack) = connect_hello(pc.server.tcp_addr(), "wifi", &pc.credentials);
    assert!(ack.ok);
    send_key(&mut client, "down", "shift");
    let lshift = lookup_key("lshift").unwrap();
    wait_for(|| pc.backend.flatten_ops().contains(&KeyOp::KeyDown(lshift)), Duration::from_secs(1));

    pc.server.forget_all_devices().unwrap();
    assert!(pc.backend.flatten_ops().contains(&KeyOp::KeyUp(lshift)));
    assert!(matches!(pc.server.status(), ConnectionStatus::Waiting { .. }));
    let (_, ack) = connect_hello(pc.server.tcp_addr(), "wifi", &pc.credentials);
    assert_eq!(ack.error.as_deref(), Some(ERROR_NOT_PAIRED));
}

#[test]
fn unfinished_connections_are_limited_and_cannot_be_kept_alive() {
    let options = ServerOptions {
        handshake_timeout: Duration::from_millis(600),
        ..test_options()
    };
    let pc = start_pc(options, false);
    let addr = pc.server.tcp_addr();

    // Four connections may be half-open per address; the fifth is closed at once.
    let mut idle: Vec<TcpStream> = (0..4).map(|_| TcpStream::connect(addr).unwrap()).collect();
    std::thread::sleep(Duration::from_millis(100));
    let started = Instant::now();
    let mut fifth = TcpStream::connect(addr).unwrap();
    fifth.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
    assert!(!matches!(fifth.read(&mut [0u8; 1]), Ok(n) if n > 0));
    assert!(started.elapsed() < Duration::from_millis(300));

    // Trickling bytes does not extend the time limit.
    let mut dripper = idle.pop().unwrap();
    let _ = dripper.write_all(&[0x16]);
    let deadline = Instant::now() + Duration::from_secs(3);
    while dripper.write_all(&[0x03]).is_ok() {
        assert!(Instant::now() < deadline, "slow connection was never closed");
        std::thread::sleep(Duration::from_millis(100));
    }

    // Afterwards real phones get in again.
    let (_client, ack) = connect_hello(addr, "wifi", &pc.credentials);
    assert!(ack.ok);
}

/// Starts pairing and returns the error the PC answers with.
fn start_refusal(client: &mut Client) -> String {
    let start = PairStartPayload {
        version: PROTOCOL_VERSION,
        device_name: "x".into(),
        commit: to_hex(&[0u8; 32]),
    };
    write_json_frame(client, FRAME_PAIR_START, &start).unwrap();
    let challenge: PairChallengePayload = read_json(client, FRAME_PAIR_CHALLENGE);
    assert!(!challenge.ok);
    challenge.error.unwrap()
}

// ============================================================================
// 8. Config, ADB Parser & Tray Icon Tests
// ============================================================================

/// A fresh directory that is removed again at the end of the test.
struct TempDir(PathBuf);

impl TempDir {
    fn new() -> Self {
        static NEXT: AtomicU32 = AtomicU32::new(0);
        let n = NEXT.fetch_add(1, Ordering::Relaxed);
        let dir = std::env::temp_dir().join(format!("phone-key-test-{}-{}", std::process::id(), n));
        std::fs::create_dir_all(&dir).unwrap();
        Self(dir)
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

#[test]
fn config_auto_create_and_load() {
    let dir = TempDir::new();
    let cfg_path = dir.0.join("config.json");

    let cfg = load_or_create_at(&cfg_path);
    assert_eq!(cfg, Config::default());
    assert!(cfg_path.is_file());

    // A file from version 1 (still containing a PIN) keeps working, with or without a BOM.
    for prefix in ["", "\u{feff}"] {
        let text = format!("{prefix}{}", r#"{"pin":"9876","tcp_port":50001}"#);
        std::fs::write(&cfg_path, text).unwrap();
        let reloaded = load_or_create_at(&cfg_path);
        assert_eq!(reloaded.tcp_port, 50001);
        assert!(reloaded.adb_reverse_enabled);
    }

    // A typo falls back to defaults.
    std::fs::write(&cfg_path, r#"{"tcp_port":50001,}"#).unwrap();
    assert_eq!(load_or_create_at(&cfg_path), Config::default());
}

#[test]
fn identity_survives_restarts_and_is_replaced_only_when_damaged() {
    let dir = TempDir::new();
    let path = dir.0.join("identity.json");
    let first = *Identity::load_or_create(&path).unwrap().fingerprint();
    assert_eq!(*Identity::load_or_create(&path).unwrap().fingerprint(), first);

    std::fs::write(&path, "{ damaged").unwrap();
    let replaced = *Identity::load_or_create(&path).unwrap().fingerprint();
    assert_ne!(replaced, first);
    assert_eq!(*Identity::load_or_create(&path).unwrap().fingerprint(), replaced);
}

#[test]
fn paired_phones_are_stored_hashed_and_a_damaged_list_admits_nobody() {
    let dir = TempDir::new();
    let path = dir.0.join("paired-phones.json");
    let credentials = stranger();
    let authorized = |devices: &PairedDevices| {
        devices.is_authorized(&credentials.device_id, &credentials.token)
    };

    let devices = PairedDevices::load(path.clone());
    assert!(!authorized(&devices));
    assert!(!devices.is_authorized("", ""));
    devices.add("Galaxy S23", &credentials).unwrap();

    let reloaded = PairedDevices::load(path.clone());
    assert!(authorized(&reloaded));
    let on_disk = std::fs::read_to_string(&path).unwrap();
    assert!(!on_disk.contains(&credentials.token));

    std::fs::write(&path, on_disk.replace('[', "")).unwrap();
    assert!(!authorized(&PairedDevices::load(path.clone())));

    reloaded.forget_all().unwrap();
    assert!(!authorized(&reloaded));
    assert_eq!(PairedDevices::load(path).count(), 0);
}

#[test]
fn verification_code_matches_the_published_example_and_depends_on_every_input() {
    // Same example as in PROTOCOL.md and the Android unit tests.
    let (fp, phone, pc) = ([0x11u8; 32], [0x22u8; 32], [0x33u8; 32]);
    let code = verification_code(&fp, &phone, &pc);
    assert_eq!(code, "153883");
    assert_eq!(to_hex(&nonce_commitment(&phone)), "69b36f6ffb974d048cba156ef61357bf1667ca7bfd45a0aa557f72e44d1e6a06");

    // A man in the middle has a different certificate, so the codes differ.
    assert_ne!(verification_code(&[0x12; 32], &phone, &pc), code);
    assert_ne!(verification_code(&fp, &[0x23; 32], &pc), code);
    assert_ne!(verification_code(&fp, &phone, &[0x34; 32]), code);
}

#[test]
fn device_names_cannot_distort_the_confirmation_dialog() {
    assert_eq!(clean_device_name("  Galaxy S23 "), "Galaxy S23");
    assert_eq!(clean_device_name("a\r\nb\tc\u{202e}d\u{200b}"), "abcd");
    assert_eq!(clean_device_name("\n\n"), "Android phone");
    assert_eq!(clean_device_name(&"x".repeat(500)).chars().count(), 40);
}

#[test]
fn adb_devices_parser_filters_usb_only() {
    let sample = "\
* daemon not running; starting now at tcp:5037
* daemon started successfully
List of devices attached
R5CW1234ABC\tdevice
192.168.1.42:5555\tdevice
adb-R5CW1234ABC-abc._adb-tls-connect._tcp\tdevice
ZX1G2234\tunauthorized
emulator-5554\tdevice
DEAD1234\toffline
";
    let usb = parse_adb_usb_devices(sample);
    assert_eq!(usb, vec!["R5CW1234ABC", "emulator-5554"]);
}

#[test]
fn tray_icon_renders_valid_32x32_bgra_buffers() {
    for state in [
        TrayIconState::Waiting,
        TrayIconState::ConnectedUsb,
        TrayIconState::ConnectedWifi,
    ] {
        let buf = render_keyboard_icon_bgra(state);
        assert_eq!(buf.len(), 32 * 32 * 4);
        // Must have both transparent background pixels and opaque keyboard pixels
        assert!(buf.chunks_exact(4).any(|px| px[3] == 0));
        assert!(buf.chunks_exact(4).any(|px| px[3] == 255));
    }
}

// ============================================================================
// Helpers
// ============================================================================

trait OfferExt {
    fn type_field_check(&self) -> &str;
}
impl OfferExt for OfferPacket {
    fn type_field_check(&self) -> &str {
        &self.msg_type
    }
}

fn read_until_frame_type(
    stream: &mut Client,
    expected_type: u8,
    timeout: Duration,
) -> phone_key_windows::protocol::RawFrame {
    let deadline = Instant::now() + timeout;
    while Instant::now() < deadline {
        match read_frame(stream, Duration::from_millis(500)) {
            Ok(frame) if frame.frame_type == expected_type => return frame,
            Ok(_) => continue,
            Err(FrameReadError::Timeout) => continue,
            Err(e) => panic!("unexpected read error waiting for 0x{:02X}: {}", expected_type, e),
        }
    }
    panic!("timed out waiting for frame type 0x{:02X}", expected_type);
}

fn wait_for(predicate: impl Fn() -> bool, timeout: Duration) {
    let start = Instant::now();
    while start.elapsed() < timeout {
        if predicate() {
            return;
        }
        std::thread::sleep(Duration::from_millis(10));
    }
    assert!(predicate(), "condition not met within {:?}", timeout);
}
