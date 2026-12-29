use crate::keymap::{is_lock_key, is_modifier, lookup_key, normalize_key_id, KeySpec, KEY_ENTER, KEY_TAB};
use crate::logging;
use crate::protocol::{KeyEventPayload, LockStatePayload, MacroPayload, TextInputPayload};
use std::sync::{Arc, Mutex};
use std::time::Duration;

/// Atomic input operation passed to an `InputBackend`.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum KeyOp {
    KeyDown(KeySpec),
    KeyUp(KeySpec),
    /// A single UTF-16 code unit injected via `KEYEVENTF_UNICODE` (down + up).
    UnicodeUnit(u16),
}

/// Abstract input backend so protocol, held-key tracking, text injection, and macros can be
/// thoroughly unit-tested and run in `--headless-test` without sending live Win32 keystrokes.
pub trait InputBackend: Send + 'static {
    fn send_batch(&mut self, ops: &[KeyOp]);
    fn sleep(&mut self, duration: Duration);
    fn query_lock_state(&self) -> LockStatePayload;
}

/// Events recorded by `MockInputBackend` for unit and integration tests.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum RecordedEvent {
    Batch(Vec<KeyOp>),
    Sleep(Duration),
}

/// In-memory mock backend that records all operations without touching the OS keyboard state.
#[derive(Debug, Clone)]
pub struct MockInputBackend {
    pub events: Arc<Mutex<Vec<RecordedEvent>>>,
    pub lock_state: Arc<Mutex<LockStatePayload>>,
}

impl Default for MockInputBackend {
    fn default() -> Self {
        Self::new()
    }
}

impl MockInputBackend {
    pub fn new() -> Self {
        Self {
            events: Arc::new(Mutex::new(Vec::new())),
            lock_state: Arc::new(Mutex::new(LockStatePayload::default())),
        }
    }

    pub fn set_lock_state(&self, state: LockStatePayload) {
        if let Ok(mut g) = self.lock_state.lock() {
            *g = state;
        }
    }

    pub fn snapshot_events(&self) -> Vec<RecordedEvent> {
        self.events.lock().map(|g| g.clone()).unwrap_or_default()
    }

    pub fn flatten_ops(&self) -> Vec<KeyOp> {
        self.snapshot_events()
            .into_iter()
            .flat_map(|ev| match ev {
                RecordedEvent::Batch(ops) => ops,
                RecordedEvent::Sleep(_) => Vec::new(),
            })
            .collect()
    }

    pub fn clear_events(&self) {
        if let Ok(mut g) = self.events.lock() {
            g.clear();
        }
    }
}

impl InputBackend for MockInputBackend {
    fn send_batch(&mut self, ops: &[KeyOp]) {
        if ops.is_empty() {
            return;
        }
        if let Ok(mut g) = self.events.lock() {
            g.push(RecordedEvent::Batch(ops.to_vec()));
        }
    }

    fn sleep(&mut self, duration: Duration) {
        if let Ok(mut g) = self.events.lock() {
            g.push(RecordedEvent::Sleep(duration));
        }
    }

    fn query_lock_state(&self) -> LockStatePayload {
        self.lock_state
            .lock()
            .map(|g| *g)
            .unwrap_or_default()
    }
}

/// Real Win32 `SendInput` / `GetKeyState` backend.
#[cfg(windows)]
pub struct Win32InputBackend;

#[cfg(windows)]
impl Win32InputBackend {
    pub fn new() -> Self {
        Self
    }

    fn build_inputs(ops: &[KeyOp]) -> Vec<windows_sys::Win32::UI::Input::KeyboardAndMouse::INPUT> {
        use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
            MapVirtualKeyW, INPUT, INPUT_0, INPUT_KEYBOARD, KEYBDINPUT, KEYEVENTF_EXTENDEDKEY,
            KEYEVENTF_KEYUP, KEYEVENTF_UNICODE, MAPVK_VK_TO_VSC,
        };

        let mut inputs = Vec::with_capacity(ops.len() * 2);
        for op in ops {
            match *op {
                KeyOp::KeyDown(spec) => {
                    let scan = unsafe { MapVirtualKeyW(spec.vk as u32, MAPVK_VK_TO_VSC) as u16 };
                    let flags = if spec.extended { KEYEVENTF_EXTENDEDKEY } else { 0 };
                    inputs.push(INPUT {
                        r#type: INPUT_KEYBOARD,
                        Anonymous: INPUT_0 {
                            ki: KEYBDINPUT {
                                wVk: spec.vk,
                                wScan: scan,
                                dwFlags: flags,
                                time: 0,
                                dwExtraInfo: 0,
                            },
                        },
                    });
                }
                KeyOp::KeyUp(spec) => {
                    let scan = unsafe { MapVirtualKeyW(spec.vk as u32, MAPVK_VK_TO_VSC) as u16 };
                    let flags = KEYEVENTF_KEYUP | if spec.extended { KEYEVENTF_EXTENDEDKEY } else { 0 };
                    inputs.push(INPUT {
                        r#type: INPUT_KEYBOARD,
                        Anonymous: INPUT_0 {
                            ki: KEYBDINPUT {
                                wVk: spec.vk,
                                wScan: scan,
                                dwFlags: flags,
                                time: 0,
                                dwExtraInfo: 0,
                            },
                        },
                    });
                }
                KeyOp::UnicodeUnit(code_unit) => {
                    inputs.push(INPUT {
                        r#type: INPUT_KEYBOARD,
                        Anonymous: INPUT_0 {
                            ki: KEYBDINPUT {
                                wVk: 0,
                                wScan: code_unit,
                                dwFlags: KEYEVENTF_UNICODE,
                                time: 0,
                                dwExtraInfo: 0,
                            },
                        },
                    });
                    inputs.push(INPUT {
                        r#type: INPUT_KEYBOARD,
                        Anonymous: INPUT_0 {
                            ki: KEYBDINPUT {
                                wVk: 0,
                                wScan: code_unit,
                                dwFlags: KEYEVENTF_UNICODE | KEYEVENTF_KEYUP,
                                time: 0,
                                dwExtraInfo: 0,
                            },
                        },
                    });
                }
            }
        }
        inputs
    }
}

#[cfg(windows)]
impl Default for Win32InputBackend {
    fn default() -> Self {
        Self::new()
    }
}

#[cfg(windows)]
impl InputBackend for Win32InputBackend {
    fn send_batch(&mut self, ops: &[KeyOp]) {
        use std::mem::size_of;
        use windows_sys::Win32::UI::Input::KeyboardAndMouse::{SendInput, INPUT};

        if ops.is_empty() {
            return;
        }
        let inputs = Self::build_inputs(ops);
        unsafe {
            let sent = SendInput(
                inputs.len() as u32,
                inputs.as_ptr(),
                size_of::<INPUT>() as i32,
            );
            if sent as usize != inputs.len() {
                logging::warn(format!(
                    "SendInput sent {} of {} events (possibly blocked by UIPI/elevated window)",
                    sent,
                    inputs.len()
                ));
            }
        }
    }

    fn sleep(&mut self, duration: Duration) {
        std::thread::sleep(duration);
    }

    fn query_lock_state(&self) -> LockStatePayload {
        use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
            GetKeyState, VK_CAPITAL, VK_NUMLOCK, VK_SCROLL,
        };
        unsafe {
            LockStatePayload {
                caps_lock: (GetKeyState(VK_CAPITAL as i32) & 1) != 0,
                num_lock: (GetKeyState(VK_NUMLOCK as i32) & 1) != 0,
                scroll_lock: (GetKeyState(VK_SCROLL as i32) & 1) != 0,
            }
        }
    }
}

/// Result of dispatching a `KEY_EVENT`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct KeyEventOutcome {
    pub lock_key_touched: bool,
}

/// Stateful input engine maintaining `active_held_keys` and implementing `PHONE_KEY_V1`
/// `KEY_EVENT`, `TEXT_INPUT`, `MACRO`, and `release_all` semantics.
pub struct InputEngine<B: InputBackend> {
    backend: B,
    active_held_keys: Vec<String>,
}

const MAX_UNICODE_CHUNK_OPS: usize = 256;
const NEOVIM_ESC_SETTLE_MS: u64 = 25;

impl<B: InputBackend> InputEngine<B> {
    pub fn new(backend: B) -> Self {
        Self {
            backend,
            active_held_keys: Vec::new(),
        }
    }

    pub fn backend(&self) -> &B {
        &self.backend
    }

    pub fn active_held_keys(&self) -> &[String] {
        &self.active_held_keys
    }

    pub fn lock_state(&self) -> LockStatePayload {
        self.backend.query_lock_state()
    }

    /// Executes a `0x10 KEY_EVENT` frame strictly adhering to `PROTOCOL.md` Section 5.1.
    pub fn handle_key_event(&mut self, ev: &KeyEventPayload) -> KeyEventOutcome {
        let norm_key = normalize_key_id(&ev.key);
        let Some(spec) = lookup_key(norm_key) else {
            logging::warn(format!("Ignoring unknown key ID: {:?}", ev.key));
            return KeyEventOutcome {
                lock_key_touched: false,
            };
        };

        let mut lock_key_touched = false;

        match ev.action.as_str() {
            "tap" => {
                self.tap_key(spec, &ev.modifiers);
                lock_key_touched = is_lock_key(spec.id);
            }
            "down" => {
                // Modifiers field is ignored on down/up per spec.
                let already_held = self.active_held_keys.iter().any(|k| k == spec.id);
                if is_modifier(spec.id) && already_held {
                    // Duplicate modifier down is a no-op.
                    return KeyEventOutcome {
                        lock_key_touched: false,
                    };
                }
                if !already_held {
                    self.active_held_keys.push(spec.id.to_string());
                }
                self.backend.send_batch(&[KeyOp::KeyDown(spec)]);
                lock_key_touched = is_lock_key(spec.id);
            }
            "up" => {
                if let Some(pos) = self.active_held_keys.iter().position(|k| k == spec.id) {
                    self.active_held_keys.remove(pos);
                    self.backend.send_batch(&[KeyOp::KeyUp(spec)]);
                    lock_key_touched = is_lock_key(spec.id);
                }
            }
            other => {
                logging::warn(format!("Ignoring unknown KEY_EVENT action: {:?}", other));
            }
        }

        KeyEventOutcome { lock_key_touched }
    }

    fn tap_key(&mut self, key: KeySpec, raw_modifiers: &[String]) {
        // Deduplicate normalized modifiers in order, filtering out modifiers already held.
        let mut temp_mods: Vec<KeySpec> = Vec::new();
        for m in raw_modifiers {
            let norm = normalize_key_id(m);
            let Some(m_spec) = lookup_key(norm) else {
                logging::warn(format!("Ignoring unknown modifier ID: {:?}", m));
                continue;
            };
            if m_spec.id == key.id {
                continue;
            }
            if self.active_held_keys.iter().any(|h| h == m_spec.id) {
                continue;
            }
            if !temp_mods.iter().any(|existing| existing.id == m_spec.id) {
                temp_mods.push(m_spec);
            }
        }

        let mut ops = Vec::with_capacity(temp_mods.len() * 2 + 2);
        for &m in &temp_mods {
            ops.push(KeyOp::KeyDown(m));
        }
        ops.push(KeyOp::KeyDown(key));
        ops.push(KeyOp::KeyUp(key));
        for &m in temp_mods.iter().rev() {
            ops.push(KeyOp::KeyUp(m));
        }
        self.backend.send_batch(&ops);
    }

    /// Executes `0x11 TEXT_INPUT` strictly adhering to `PROTOCOL.md` Section 6.
    pub fn handle_text_input(&mut self, ev: &TextInputPayload) {
        let normalized = ev.text.replace("\r\n", "\n").replace('\r', "\n");

        let mut batch: Vec<KeyOp> = Vec::new();
        for ch in normalized.chars() {
            // Flush chunk BEFORE adding next scalar value so surrogate pairs are NEVER split.
            if batch.len() >= MAX_UNICODE_CHUNK_OPS {
                self.backend.send_batch(&batch);
                batch.clear();
            }
            match ch {
                '\n' => {
                    batch.push(KeyOp::KeyDown(KEY_ENTER));
                    batch.push(KeyOp::KeyUp(KEY_ENTER));
                }
                '\t' => {
                    batch.push(KeyOp::KeyDown(KEY_TAB));
                    batch.push(KeyOp::KeyUp(KEY_TAB));
                }
                other => {
                    let mut utf16 = [0u16; 2];
                    let units = other.encode_utf16(&mut utf16);
                    for &unit in units.iter() {
                        batch.push(KeyOp::UnicodeUnit(unit));
                    }
                }
            }
        }
        if !batch.is_empty() {
            self.backend.send_batch(&batch);
        }

        // Trailing Enter / Shift+Enter (`shift_enter` takes precedence over `enter`).
        if ev.shift_enter {
            self.tap_key(KEY_ENTER, &[String::from("lshift")]);
        } else if ev.enter {
            self.tap_key(KEY_ENTER, &[]);
        }
    }

    /// Executes `0x12 MACRO` strictly adhering to `PROTOCOL.md` Section 7.
    pub fn handle_macro(&mut self, ev: &MacroPayload) {
        match ev.id.as_str() {
            "neovim_save" => {
                if let Some(esc) = lookup_key("escape") {
                    self.tap_key(esc, &[]);
                }
                self.backend.sleep(Duration::from_millis(NEOVIM_ESC_SETTLE_MS));
                self.handle_text_input(&TextInputPayload {
                    text: ":w".to_string(),
                    enter: false,
                    shift_enter: false,
                });
                self.tap_key(KEY_ENTER, &[]);
            }
            "neovim_save_quit" => {
                if let Some(esc) = lookup_key("escape") {
                    self.tap_key(esc, &[]);
                }
                self.backend.sleep(Duration::from_millis(NEOVIM_ESC_SETTLE_MS));
                self.handle_text_input(&TextInputPayload {
                    text: ":wq".to_string(),
                    enter: false,
                    shift_enter: false,
                });
                self.tap_key(KEY_ENTER, &[]);
            }
            "word_backspace" => self.tap_ctrl("backspace"),
            "word_delete" => self.tap_ctrl("delete"),
            "word_left" => self.tap_ctrl("left"),
            "word_right" => self.tap_ctrl("right"),
            "undo" => self.tap_ctrl("z"),
            "redo" => self.tap_ctrl("y"),
            "select_all" => self.tap_ctrl("a"),
            "copy" => self.tap_ctrl("c"),
            "cut" => self.tap_ctrl("x"),
            "paste" => self.tap_ctrl("v"),
            unknown => {
                logging::warn(format!("Ignoring unknown MACRO id: {:?}", unknown));
            }
        }
    }

    fn tap_ctrl(&mut self, key_id: &str) {
        if let Some(spec) = lookup_key(key_id) {
            self.tap_key(spec, &[String::from("ctrl")]);
        }
    }

    /// MANDATORY stuck-key safety invariant: emits `KEYUP` for every key in `active_held_keys`
    /// (non-modifier keys first, then modifier keys) and clears the held set.
    pub fn release_all(&mut self) -> usize {
        if self.active_held_keys.is_empty() {
            return 0;
        }
        let held: Vec<String> = self.active_held_keys.drain(..).collect();
        let mut non_mods = Vec::new();
        let mut mods = Vec::new();

        for id in &held {
            if let Some(spec) = lookup_key(id) {
                if is_modifier(spec.id) {
                    mods.push(spec);
                } else {
                    non_mods.push(spec);
                }
            }
        }

        // Release non-modifier keys first, then modifier keys (in reverse press order).
        let mut ops = Vec::with_capacity(non_mods.len() + mods.len());
        for spec in non_mods.into_iter().rev() {
            ops.push(KeyOp::KeyUp(spec));
        }
        for spec in mods.into_iter().rev() {
            ops.push(KeyOp::KeyUp(spec));
        }

        let count = ops.len();
        if !ops.is_empty() {
            self.backend.send_batch(&ops);
            logging::info(format!("Released {} held key(s)", count));
        }
        count
    }
}
