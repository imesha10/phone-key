# ⌨️ Phone Key

**Zero-driver Android keyboard & text-editing companion for Windows** — built in the exact studio spirit of [Phone Mic for Handy](https://github.com/imesha10/phone-mic-android).

Type, edit, fix dictated words, run Neovim `:w` macros, or drive full Windows shortcut chords straight from your phone over **USB (`adb reverse`)** or **home Wi-Fi**, with automatic live failover and zero Windows kernel drivers.

---

## ✨ Highlights

- 🔌 **Zero Windows Drivers:** Single standalone Rust Windows system-tray executable (`phone-key-windows.exe`) using native Win32 `SendInput` — no virtual HID drivers, no admin install, no console window flashes.
- ⚡ **USB Priority + Auto LAN Wi-Fi Failover:** Connects automatically over USB (`127.0.0.1:55133` via silent `adb reverse`) when plugged in, or auto-discovers your PC over LAN (`UDP 55134` → `TCP 55133`, `TCP_NODELAY`) with seamless live USB ↔ Wi-Fi upgrading.
- 🎙️ **Side-by-Side with Phone Mic for Handy:** Dedicated ports (`55133` / `55134`, magic `PHONE_KEY_V1`) never collide with Phone Mic (`55123` / `55124`), so you can dictate with Handy and touch-up text, punctuation, or Neovim commands from your phone at the exact same time.
- 🛡️ **Stuck-Key Safety Guarantee:** Active held keys are strictly tracked on Windows and immediately auto-released on `release_all`, app background/pause, socket drop, or dead-peer timeout (`3.5 s` while a key is held).
- 🔒 **Encrypted & Paired:** Everything between phone and PC is encrypted with TLS 1.3, over Wi-Fi and USB. Only phones you paired by comparing a 6-digit code on both screens can control the PC, and the phone only talks to PCs you paired it with.
- 🔋 **Easy on the Battery:** No polling while idle, growing pauses between searches, and the screen and Wi-Fi radio are only kept awake while you are actually typing.
- 🎨 **Material 3 Dynamic Color Studio UI:** Native Kotlin Android 12+ (`minSdk 31`, `targetSdk 35`) crafted for comfortable one-handed portrait ergonomics (tuned for Samsung Galaxy S23 and modern phones) with an in-app GitHub Releases updater.

---

## 🏗️ Architecture & Monorepo Layout

```text
phone-key/
├── PROTOCOL.md                     # Byte-for-byte wire protocol specification (version 2)
├── README.md                       # You are here
├── .github/workflows/release.yml   # Dual-platform CI + strictly incremental GitHub Releases
├── windows/                        # Standalone Rust Windows system-tray receiver (Win32 SendInput)
└── android/                        # Native Kotlin Material 3 Android client (com.phonekey.app)
```

### Transport Flow

```text
  [Android Phone]                                       [Windows PC Tray App]
   ├── USB Priority: 127.0.0.1:55133 ◀── adb reverse ──▶ 0.0.0.0:55133 (TLS 1.3 over TCP)
   └── Wi-Fi LAN:    UDP broadcast  ──────────────────▶ 0.0.0.0:55134 (UDP Discovery)
                     <pc_ip>:55133  ◀── unicast offer ─  (auto-upgrades via switch_to_usb)
```

- **Framing:** Big-endian 5-byte binary header `[frame_type: u8][payload_len: u32 BE][payload]` (hard `65536`-byte cap).
- **Liveness:** The phone sends a `PING` every second while you type or hold a key, and every 5 seconds otherwise. The PC gives up on a silent phone after `3.5 s` if a key is held, after `12 s` if not.
- **Lock-Key Sync:** Windows pushes live `Caps Lock`, `Num Lock`, and `Scroll Lock` states to the phone on connect and whenever toggled.

See [PROTOCOL.md](PROTOCOL.md) for the complete wire format, canonical key ID table, Unicode `SendInput` rules, and macro definitions.

---

## 📱 Two Portrait-Optimized Modes

Switch instantaneously from the compact studio top bar:

### 💬 1. Chat & Edit Mode *(Primary companion next to Handy)*
- **Compose Sub-Mode:** Uses your native Android keyboard (Gboard / Samsung Keyboard — swipe typing, autocorrect, emojis, paste) with a **recent-sent history strip** (tap to re-send, long-press to edit) and a one-tap **`↵ Enter`** toggle (send text-only to patch a single word, or send + Enter for chat/prompts).
- **Live Sub-Mode:** Streams keystrokes and Gboard autocorrect word replacements directly to Windows in real time via a minimal-diff engine (including sentinel backspace support on an empty buffer).
- **Always-Visible Companion Deck (right above your phone keyboard):**
  - **Punctuation & Neovim Quick Row:** `.` `,` `?` `!` `:` `;` `"` `'` `(` `)` `-` `_` `/` `Enter` `Shift+↵` and **`:w`** (Neovim save!).
  - **Word-Editing & Precision Cursor Strip:** True hold-to-repeat `⌫`, **`⌫ Word`** (`Ctrl+Backspace`), **`Del Word`** (`Ctrl+Delete`), `Undo`, `Esc`, word/character arrows (`◀ Word`, `◀`, `▼`, `▲`, `▶`, `Word ▶`), plus a tactile **Thumb Cursor Scrubber** bar with crisp haptic ticks.

### 🎹 2. Full Windows Keyboard Mode
Hides the Android soft IME and gives your thumbs a dedicated full Windows layout:
- **Smart 3-State Modifiers (`Ctrl`, `Shift`, `Alt`, `Win`):**
  1. **Single tap → Armed (one-shot):** Applies cleanly to the next key tap (stack `Ctrl + Shift + P`) and auto-disarms.
  2. **Double-tap → Locked:** Sends physical `KEY_EVENT down` immediately and holds across repeated taps (e.g. lock `Alt`, tap `Tab` repeatedly, tap `Alt` again to release).
  3. **Touch-and-hold → Multi-touch chord:** Hold a modifier with one finger while tapping keys with another.
- **Smart Long-Press vs. Hardware Hold:**
  - **Smart Long-Press (default):** Short tap sends the primary key; brief hold sends the top-right secondary symbol hint (`;` → `:`, `/` → `?`, `,` → `<`, `.` → `>`).
  - **Hardware Hold toggle:** Raw physical `down`/`up` key holding (ideal for continuous navigation like `j`/`k` in Neovim). Navigation/editing keys (`Arrows`, `Backspace`, `Del`, `Space`, `Tab`, `Enter`, `PgUp`, `PgDn`) always support physical hold.
- **Function & Neovim Strip (`Fn` toggle):**
  - **Nav / Vim layer:** `Esc`, `Tab`, `Home`, `End`, `PgUp`, `PgDn`, `Del`, **`:w`**, **`:wq`**, `/`, `Undo`, `Paste`.
  - **Fn layer:** `F1`–`F12`, `PrtSc`, `Ins`, `Menu`.
- **Ergonomic Tuning:** Adaptive key height (*Compact / Balanced / Tall*) and haptic feedback (*Off / Subtle / Crisp*) in Settings.

---

## 🚀 Installation

### 🪟 Windows (Zero Drivers)
1. Download `phone-key-windows-v<VERSION>.exe` from [GitHub Releases](https://github.com/imesha10/phone-key/releases/latest).
2. Double-click to run — **Phone Key** lives silently in your Windows system tray (right-click the keyboard tray icon for status, local IP copy, **Pair a New Phone…**, **Forget Paired Phones**, **Start with Windows**, **Open Config Folder**, **Release Stuck Keys**, and **Check for Updates**).
3. *(Optional for USB priority)* Have Android Platform Tools (`adb.exe`) installed in `PATH` or `%LOCALAPPDATA%\Android\Sdk\platform-tools\` and enable **USB Debugging** on your phone. Without `adb.exe`, Phone Key works seamlessly over Wi-Fi.
4. *(Firewall note)* If Windows Defender Firewall prompts on first launch, allow Private networks so UDP `55134` / TCP `55133` LAN discovery works over Wi-Fi.

### 🤖 Android (Android 12+)
1. Download the signed `phone-key-android-v<VERSION>.apk` from [GitHub Releases](https://github.com/imesha10/phone-key/releases/latest).
2. Install on any Android 12+ (`API 31+`) device.
3. Pair it with your PC once (see below). From then on it connects automatically over USB or Wi-Fi.
4. Future releases can be checked and installed straight over the existing app from **Settings → Check for App Updates**.

### 🔗 Pairing (once per phone)
1. On the PC, right-click the tray icon and choose **Pair a New Phone…**. The PC accepts one attempt within the next 2 minutes.
2. On the phone, tap **Pair with PC** (at the top of the app, or in Settings).
3. Both screens show a 6-digit code. If they are the same, confirm on both. If they differ, cancel: somebody may be interfering with your network.

To revoke access, choose **Forget Paired Phones** on the PC. The PC keeps its identity and the list of paired phones in `%APPDATA%\PhoneKey\` (`identity.json`, `paired-phones.json`). Keep `identity.json` private; if you delete it, all phones have to be paired again.

> **Updating from version 1.x:** Update the phone and the PC together, because old and new versions cannot talk to each other. Then pair once. The former PIN setting no longer exists.

---

## 🛠️ Building From Source

### Windows (`windows/`)
Requires [Rust stable](https://rustup.rs/) on Windows:
```powershell
cd windows
cargo test
cargo build --release
# Output: windows\target\release\phone-key-windows.exe
```

### Android (`android/`)
Requires JDK 17 and Android SDK (`compileSdk 35`):
```powershell
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
cd android
.\gradlew.bat testDebugUnitTest assembleDebug
```

---

## 📦 Incremental Releases (CI / CD)

Releases are automated by [`.github/workflows/release.yml`](.github/workflows/release.yml) and are **strictly incremental**:

- Every published release gets its own permanent `vX.Y.Z` tag and GitHub Release entry — **previous releases are never deleted, pruned, or overwritten**.
- Attempting to reuse an existing release tag fails fast in CI so release history stays immutable and auditable.
- Pushing to `main` runs both Rust (`cargo test` + release build) and Android (`testDebugUnitTest` + build) without publishing a release.
- Pushing a new semver tag (or running `workflow_dispatch` with a new `release_version`) builds, tests, signs, checksums, and publishes:
  - `phone-key-android-v<VERSION>.apk` (signed with monotonic `APP_VERSION_CODE = MAJOR*10000 + MINOR*100 + PATCH`)
  - `phone-key-windows-v<VERSION>.exe`
  - `SHA256SUMS.txt`

### Required Repository Secrets (for Signed Android Releases)

Configure these four GitHub Actions secrets in **Settings → Secrets and variables → Actions**:
- `ANDROID_KEYSTORE_BASE64` — Base64-encoded PKCS#12/JKS release keystore
- `ANDROID_KEYSTORE_PASSWORD` — Keystore password
- `ANDROID_KEY_ALIAS` — Signing key alias
- `ANDROID_KEY_PASSWORD` — Signing key password

### Cutting a New Release

```bash
git tag -a v1.0.0 -m "Phone Key v1.0.0"
git push origin v1.0.0
```

Or trigger **Actions → Phone Key CI & Incremental Release → Run workflow** with `release_version` set to a new version (e.g. `1.0.1`).

Verify downloaded artifacts locally against `SHA256SUMS.txt`:
```powershell
Get-FileHash phone-key-windows-v1.0.0.exe, phone-key-android-v1.0.0.apk -Algorithm SHA256
```
