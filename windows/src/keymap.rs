/// Windows Virtual-Key + extended-key specification matching `PROTOCOL.md` Section 5.2.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct KeySpec {
    pub id: &'static str,
    pub vk: u16,
    pub extended: bool,
}

/// Normalizes shorthand modifier aliases per `PROTOCOL.md` Section 5.1:
/// `"ctrl"` -> `"lctrl"`, `"shift"` -> `"lshift"`, `"alt"` -> `"lalt"`, `"win"` -> `"lwin"`.
pub fn normalize_key_id(id: &str) -> &str {
    match id {
        "ctrl" => "lctrl",
        "shift" => "lshift",
        "alt" => "lalt",
        "win" => "lwin",
        other => other,
    }
}

/// Returns true if the (normalized or shorthand) key ID is a modifier key.
pub fn is_modifier(id: &str) -> bool {
    matches!(
        normalize_key_id(id),
        "lctrl" | "rctrl" | "lshift" | "rshift" | "lalt" | "ralt" | "lwin" | "rwin"
    )
}

/// Returns true if the key ID toggles a Windows lock indicator.
pub fn is_lock_key(id: &str) -> bool {
    matches!(id, "caps_lock" | "num_lock" | "scroll_lock")
}

/// Complete canonical key table matching `PROTOCOL.md` Section 5.2 (95 canonical keys).
pub const ALL_CANONICAL_KEYS: &[KeySpec] = &[
    // Letters (a-z): 0x41..0x5A
    KeySpec { id: "a", vk: 0x41, extended: false },
    KeySpec { id: "b", vk: 0x42, extended: false },
    KeySpec { id: "c", vk: 0x43, extended: false },
    KeySpec { id: "d", vk: 0x44, extended: false },
    KeySpec { id: "e", vk: 0x45, extended: false },
    KeySpec { id: "f", vk: 0x46, extended: false },
    KeySpec { id: "g", vk: 0x47, extended: false },
    KeySpec { id: "h", vk: 0x48, extended: false },
    KeySpec { id: "i", vk: 0x49, extended: false },
    KeySpec { id: "j", vk: 0x4A, extended: false },
    KeySpec { id: "k", vk: 0x4B, extended: false },
    KeySpec { id: "l", vk: 0x4C, extended: false },
    KeySpec { id: "m", vk: 0x4D, extended: false },
    KeySpec { id: "n", vk: 0x4E, extended: false },
    KeySpec { id: "o", vk: 0x4F, extended: false },
    KeySpec { id: "p", vk: 0x50, extended: false },
    KeySpec { id: "q", vk: 0x51, extended: false },
    KeySpec { id: "r", vk: 0x52, extended: false },
    KeySpec { id: "s", vk: 0x53, extended: false },
    KeySpec { id: "t", vk: 0x54, extended: false },
    KeySpec { id: "u", vk: 0x55, extended: false },
    KeySpec { id: "v", vk: 0x56, extended: false },
    KeySpec { id: "w", vk: 0x57, extended: false },
    KeySpec { id: "x", vk: 0x58, extended: false },
    KeySpec { id: "y", vk: 0x59, extended: false },
    KeySpec { id: "z", vk: 0x5A, extended: false },
    // Digits (0-9): 0x30..0x39
    KeySpec { id: "0", vk: 0x30, extended: false },
    KeySpec { id: "1", vk: 0x31, extended: false },
    KeySpec { id: "2", vk: 0x32, extended: false },
    KeySpec { id: "3", vk: 0x33, extended: false },
    KeySpec { id: "4", vk: 0x34, extended: false },
    KeySpec { id: "5", vk: 0x35, extended: false },
    KeySpec { id: "6", vk: 0x36, extended: false },
    KeySpec { id: "7", vk: 0x37, extended: false },
    KeySpec { id: "8", vk: 0x38, extended: false },
    KeySpec { id: "9", vk: 0x39, extended: false },
    // Punctuation & Symbols (US-104 Base Keys)
    KeySpec { id: "grave", vk: 0xC0, extended: false },      // VK_OEM_3
    KeySpec { id: "minus", vk: 0xBD, extended: false },      // VK_OEM_MINUS
    KeySpec { id: "equal", vk: 0xBB, extended: false },      // VK_OEM_PLUS
    KeySpec { id: "lbracket", vk: 0xDB, extended: false },   // VK_OEM_4
    KeySpec { id: "rbracket", vk: 0xDD, extended: false },   // VK_OEM_6
    KeySpec { id: "backslash", vk: 0xDC, extended: false },  // VK_OEM_5
    KeySpec { id: "semicolon", vk: 0xBA, extended: false },  // VK_OEM_1
    KeySpec { id: "apostrophe", vk: 0xDE, extended: false }, // VK_OEM_7
    KeySpec { id: "comma", vk: 0xBC, extended: false },      // VK_OEM_COMMA
    KeySpec { id: "period", vk: 0xBE, extended: false },     // VK_OEM_PERIOD
    KeySpec { id: "slash", vk: 0xBF, extended: false },      // VK_OEM_2
    // Whitespace, Editing & Control
    KeySpec { id: "enter", vk: 0x0D, extended: false },      // VK_RETURN
    KeySpec { id: "tab", vk: 0x09, extended: false },        // VK_TAB
    KeySpec { id: "backspace", vk: 0x08, extended: false },  // VK_BACK
    KeySpec { id: "space", vk: 0x20, extended: false },      // VK_SPACE
    KeySpec { id: "escape", vk: 0x1B, extended: false },     // VK_ESCAPE
    KeySpec { id: "delete", vk: 0x2E, extended: true },      // VK_DELETE
    KeySpec { id: "insert", vk: 0x2D, extended: true },      // VK_INSERT
    // Navigation & Arrows
    KeySpec { id: "left", vk: 0x25, extended: true },        // VK_LEFT
    KeySpec { id: "right", vk: 0x27, extended: true },       // VK_RIGHT
    KeySpec { id: "up", vk: 0x26, extended: true },          // VK_UP
    KeySpec { id: "down", vk: 0x28, extended: true },        // VK_DOWN
    KeySpec { id: "home", vk: 0x24, extended: true },        // VK_HOME
    KeySpec { id: "end", vk: 0x23, extended: true },         // VK_END
    KeySpec { id: "page_up", vk: 0x21, extended: true },     // VK_PRIOR
    KeySpec { id: "page_down", vk: 0x22, extended: true },   // VK_NEXT
    // System & Lock Keys
    KeySpec { id: "print_screen", vk: 0x2C, extended: true }, // VK_SNAPSHOT
    KeySpec { id: "pause", vk: 0x13, extended: false },       // VK_PAUSE
    KeySpec { id: "menu", vk: 0x5D, extended: true },         // VK_APPS
    KeySpec { id: "caps_lock", vk: 0x14, extended: false },   // VK_CAPITAL
    KeySpec { id: "num_lock", vk: 0x90, extended: true },     // VK_NUMLOCK
    KeySpec { id: "scroll_lock", vk: 0x91, extended: false }, // VK_SCROLL
    // Function Keys (f1-f12): 0x70..0x7B
    KeySpec { id: "f1", vk: 0x70, extended: false },
    KeySpec { id: "f2", vk: 0x71, extended: false },
    KeySpec { id: "f3", vk: 0x72, extended: false },
    KeySpec { id: "f4", vk: 0x73, extended: false },
    KeySpec { id: "f5", vk: 0x74, extended: false },
    KeySpec { id: "f6", vk: 0x75, extended: false },
    KeySpec { id: "f7", vk: 0x76, extended: false },
    KeySpec { id: "f8", vk: 0x77, extended: false },
    KeySpec { id: "f9", vk: 0x78, extended: false },
    KeySpec { id: "f10", vk: 0x79, extended: false },
    KeySpec { id: "f11", vk: 0x7A, extended: false },
    KeySpec { id: "f12", vk: 0x7B, extended: false },
    // Modifiers (Explicit Sides)
    KeySpec { id: "lctrl", vk: 0xA2, extended: false },  // VK_LCONTROL
    KeySpec { id: "rctrl", vk: 0xA3, extended: true },   // VK_RCONTROL
    KeySpec { id: "lshift", vk: 0xA0, extended: false }, // VK_LSHIFT
    KeySpec { id: "rshift", vk: 0xA1, extended: false }, // VK_RSHIFT
    KeySpec { id: "lalt", vk: 0xA4, extended: false },   // VK_LMENU
    KeySpec { id: "ralt", vk: 0xA5, extended: true },    // VK_RMENU
    KeySpec { id: "lwin", vk: 0x5B, extended: true },    // VK_LWIN
    KeySpec { id: "rwin", vk: 0x5C, extended: true },    // VK_RWIN
    // Media & Volume Keys
    KeySpec { id: "media_play_pause", vk: 0xB3, extended: true }, // VK_MEDIA_PLAY_PAUSE
    KeySpec { id: "media_next", vk: 0xB0, extended: true },       // VK_MEDIA_NEXT_TRACK
    KeySpec { id: "media_prev", vk: 0xB1, extended: true },       // VK_MEDIA_PREV_TRACK
    KeySpec { id: "media_stop", vk: 0xB2, extended: true },       // VK_MEDIA_STOP
    KeySpec { id: "volume_up", vk: 0xAF, extended: true },        // VK_VOLUME_UP
    KeySpec { id: "volume_down", vk: 0xAE, extended: true },      // VK_VOLUME_DOWN
    KeySpec { id: "volume_mute", vk: 0xAD, extended: true },      // VK_VOLUME_MUTE
];

/// Looks up a canonical key ID (also accepting modifier shorthands `"ctrl"`, `"shift"`, `"alt"`, `"win"`).
pub fn lookup_key(id: &str) -> Option<KeySpec> {
    let norm = normalize_key_id(id);
    // Fast direct match for single-char ASCII letters and digits
    if norm.len() == 1 {
        let b = norm.as_bytes()[0];
        if b.is_ascii_lowercase() {
            return Some(ALL_CANONICAL_KEYS[(b - b'a') as usize]);
        }
        if b.is_ascii_digit() {
            return Some(ALL_CANONICAL_KEYS[26 + (b - b'0') as usize]);
        }
    }
    ALL_CANONICAL_KEYS.iter().copied().find(|k| k.id == norm)
}

pub const KEY_ENTER: KeySpec = KeySpec { id: "enter", vk: 0x0D, extended: false };
pub const KEY_TAB: KeySpec = KeySpec { id: "tab", vk: 0x09, extended: false };
