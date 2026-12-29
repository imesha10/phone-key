use phone_key_windows::adb::parse_adb_usb_devices;
use phone_key_windows::config::{load_or_create_at, Config, ConfigStore};
use phone_key_windows::icon::{render_keyboard_icon_bgra, TrayIconState};
use phone_key_windows::injector::{InputEngine, KeyOp, MockInputBackend, RecordedEvent};
use phone_key_windows::keymap::{is_modifier, lookup_key, normalize_key_id, ALL_CANONICAL_KEYS};
use phone_key_windows::protocol::{
    encode_frame, handle_udp_discover, read_frame, write_frame, write_json_frame, ControlPayload,
    FrameReadError, HelloAckPayload, HelloPayload, KeyEventPayload, LockStatePayload, MacroPayload,
    OfferPacket, ProtocolError, TextInputPayload, FRAME_CONTROL, FRAME_HELLO, FRAME_HELLO_ACK,
    FRAME_KEY_EVENT, FRAME_LOCK_STATE, FRAME_MACRO, FRAME_PING, FRAME_PONG, FRAME_TEXT_INPUT,
    MAX_PAYLOAD_LEN, PROTOCOL_MAGIC,
};
use phone_key_windows::server::{ConnectionStatus, PhoneKeyServer, ServerOptions};
use std::io::{Cursor, Read};
use std::net::{IpAddr, Ipv4Addr, TcpStream, UdpSocket};
use std::sync::Arc;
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
    let reply = handle_udp_discover(discover, 55133, "DEV-PC", false).expect("must reply");
    let offer: OfferPacket = serde_json::from_slice(&reply).unwrap();
    assert_eq!(offer.magic, PROTOCOL_MAGIC);
    assert_eq!(offer.msg_type, "offer");
    assert_eq!(offer.tcp_port, 55133);
    assert_eq!(offer.host_name, "DEV-PC");
    assert!(!offer.auth_required);

    let reply_auth = handle_udp_discover(discover, 55133, "DEV-PC", true).expect("must reply");
    let offer_auth: OfferPacket = serde_json::from_slice(&reply_auth).unwrap();
    assert!(offer_auth.auth_required);

    // Wrong magic (e.g. Phone Mic) MUST be silently ignored
    assert!(handle_udp_discover(
        br#"{"magic":"HANDY_PHONE_MIC_V1","type":"discover"}"#,
        55133,
        "DEV-PC",
        false
    )
    .is_none());

    // Wrong type or malformed JSON MUST be silently ignored
    assert!(handle_udp_discover(
        br#"{"magic":"PHONE_KEY_V1","type":"offer"}"#,
        55133,
        "DEV-PC",
        false
    )
    .is_none());
    assert!(handle_udp_discover(b"not json", 55133, "DEV-PC", false).is_none());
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
// 7. Live Loopback Server Integration Tests (UDP, TCP, PIN, Failover, Safety)
// ============================================================================

fn start_test_server(
    pin: &str,
    backend: MockInputBackend,
    heartbeat_ms: u64,
    dead_peer_ms: u64,
) -> PhoneKeyServer<MockInputBackend> {
    let cfg = Config {
        pin: pin.to_string(),
        tcp_port: 0,
        udp_port: 0,
        adb_reverse_enabled: false,
    };
    let store = Arc::new(ConfigStore::in_memory(cfg));
    let opts = ServerOptions {
        bind_ip: IpAddr::V4(Ipv4Addr::LOCALHOST),
        tcp_port: 0,
        udp_port: 0,
        host_name: "TEST-HOST".to_string(),
        heartbeat_interval: Duration::from_millis(heartbeat_ms),
        dead_peer_timeout: Duration::from_millis(dead_peer_ms),
        handshake_timeout: Duration::from_secs(2),
    };
    PhoneKeyServer::start(opts, store, backend, Arc::new(|| {})).expect("server must start")
}

fn connect_hello(
    addr: std::net::SocketAddr,
    device: &str,
    transport: &str,
    pin: &str,
) -> (TcpStream, HelloAckPayload) {
    let mut stream = TcpStream::connect(addr).expect("tcp connect");
    stream.set_nodelay(true).unwrap();
    stream
        .set_read_timeout(Some(Duration::from_secs(2)))
        .unwrap();

    let hello = HelloPayload {
        version: 1,
        device_name: device.to_string(),
        transport: transport.to_string(),
        pin: pin.to_string(),
    };
    write_json_frame(&mut stream, FRAME_HELLO, &hello).unwrap();

    let ack_frame = read_frame(&mut stream, Duration::from_secs(2)).expect("must read HELLO_ACK");
    assert_eq!(ack_frame.frame_type, FRAME_HELLO_ACK);
    let ack: HelloAckPayload = serde_json::from_slice(&ack_frame.payload).unwrap();
    (stream, ack)
}

#[test]
fn server_udp_discovery_pin_auth_ping_pong_lock_state_and_disconnect_release() {
    let backend = MockInputBackend::new();
    backend.set_lock_state(LockStatePayload {
        caps_lock: true,
        num_lock: true,
        scroll_lock: false,
    });
    let mut server = start_test_server("2468", backend.clone(), 500, 3500);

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
    assert_eq!(offer.host_name, "TEST-HOST");
    assert!(offer.auth_required);

    // 2. Wrong PIN rejected cleanly
    let (mut bad_stream, bad_ack) = connect_hello(server.tcp_addr(), "Intruder", "wifi", "0000");
    assert!(!bad_ack.ok);
    assert_eq!(bad_ack.error.as_deref(), Some("invalid_pin"));
    assert!(matches!(
        read_frame(&mut bad_stream, Duration::from_secs(1)),
        Err(FrameReadError::Eof) | Err(FrameReadError::Io(_))
    ));

    // 3. Unsupported version rejected cleanly
    {
        let mut s = TcpStream::connect(server.tcp_addr()).unwrap();
        s.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
        write_json_frame(
            &mut s,
            FRAME_HELLO,
            &HelloPayload {
                version: 99,
                device_name: "FuturePhone".into(),
                transport: "wifi".into(),
                pin: "2468".into(),
            },
        )
        .unwrap();
        let f = read_frame(&mut s, Duration::from_secs(2)).unwrap();
        let ack: HelloAckPayload = serde_json::from_slice(&f.payload).unwrap();
        assert!(!ack.ok);
        assert_eq!(ack.error.as_deref(), Some("unsupported_version"));
    }

    // 4. Correct PIN connects, returns HELLO_ACK + initial LOCK_STATE
    let (mut client, ack) = connect_hello(server.tcp_addr(), "Galaxy S23", "wifi", "2468");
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
    let backend = MockInputBackend::new();
    let mut server = start_test_server("", backend.clone(), 1000, 3500);

    // 1. Connect over Wi-Fi and hold Shift
    let (mut wifi_client, wifi_ack) = connect_hello(server.tcp_addr(), "Galaxy S23", "wifi", "");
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
    let (mut usb_client, usb_ack) = connect_hello(server.tcp_addr(), "Galaxy S23", "usb", "");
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
    let backend = MockInputBackend::new();
    // Use short timeouts so test finishes fast
    let mut server = start_test_server("", backend.clone(), 150, 450);

    let (mut client, ack) = connect_hello(server.tcp_addr(), "Galaxy S23", "usb", "");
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
    let backend = MockInputBackend::new();
    let mut server = start_test_server("7777", backend.clone(), 1000, 3500);

    // 1. Establish valid session
    let (mut client, ack) = connect_hello(server.tcp_addr(), "Galaxy S23", "usb", "7777");
    assert!(ack.ok);
    let _ = read_frame(&mut client, Duration::from_secs(2)).unwrap(); // initial LOCK_STATE

    // 2. Unauthorized intruder with wrong PIN MUST NOT disrupt active session!
    let (_bad_stream, bad_ack) = connect_hello(server.tcp_addr(), "BadPhone", "wifi", "0000");
    assert!(!bad_ack.ok);
    assert_eq!(bad_ack.error.as_deref(), Some("invalid_pin"));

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

    use std::io::Write;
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
fn config_store_hot_reloads_pin_changes_from_disk() {
    let temp_dir = std::env::temp_dir().join(format!(
        "phone-key-hotreload-{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    let cfg_path = temp_dir.join("config.json");
    let store = ConfigStore::from_disk(cfg_path.clone());
    assert!(!store.auth_required());
    assert_eq!(store.pin(), "");

    // Ensure filesystem mtime ticks forward
    std::thread::sleep(Duration::from_millis(25));
    std::fs::write(&cfg_path, r#"{"pin":"4321"}"#).unwrap();
    assert!(store.auth_required());
    assert_eq!(store.pin(), "4321");

    let _ = std::fs::remove_dir_all(&temp_dir);
}

// ============================================================================
// 8. Config, ADB Parser & Tray Icon Tests
// ============================================================================

#[test]
fn config_auto_create_and_load() {
    let temp_dir = std::env::temp_dir().join(format!(
        "phone-key-test-{}",
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    let cfg_path = temp_dir.join("config.json");

    let cfg = load_or_create_at(&cfg_path);
    assert_eq!(cfg, Config::default());
    assert!(cfg_path.is_file());

    // Update config on disk with a PIN and reload
    std::fs::write(&cfg_path, r#"{"pin":"9876","tcp_port":55133,"udp_port":55134}"#).unwrap();
    let reloaded = load_or_create_at(&cfg_path);
    assert_eq!(reloaded.pin, "9876");
    assert!(reloaded.adb_reverse_enabled);

    let _ = std::fs::remove_dir_all(&temp_dir);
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
    stream: &mut TcpStream,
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
