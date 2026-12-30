# Phone Key Wire Protocol (Version 2)

This specification defines the exact network and input protocol shared between the **Phone Key Windows** desktop receiver (`windows/`) and the **Phone Key Android** client (`android/`).

Both implementations MUST conform byte-for-byte to this document.

**Security model.** Version 2 replaces the unencrypted version 1. Every TCP connection is TLS 1.3. The phone recognises the PC by the fingerprint of its certificate, the PC recognises the phone by a random 256-bit token, and both are exchanged once, during pairing. There is no unencrypted fallback and no way to connect without pairing.

---

## 1. Ports & Transports

| Port | Protocol | Purpose |
| --- | --- | --- |
| `55133` | TCP | Primary input & control stream (identical over LAN Wi-Fi and over USB `adb reverse tcp:55133 tcp:55133`) |
| `55134` | UDP | Home-LAN auto-discovery |

> **Port Isolation:** `55133` / `55134` are intentionally distinct from *Phone Mic for Handy* (`55123` / `55124`) so both companion apps can run side-by-side simultaneously with zero port conflicts.

### Transport Rules

- **TLS 1.3 only:** The phone starts a TLS 1.3 handshake immediately after connecting, over Wi-Fi and USB alike. The PC presents one long-lived self-signed certificate and MUST NOT offer session tickets. The phone MUST abort unless the SHA-256 of the DER certificate matches a paired PC (or it is pairing, see Section 4). Host names and certificate dates are not checked.
- **Loopback is not trusted:** Any app on the phone can listen on `127.0.0.1:55133`, so USB connections are authenticated exactly like Wi-Fi ones.
- **Version 1 phones:** If the first byte received is `0x01` (an unencrypted `HELLO`) instead of `0x16` (TLS), the PC replies with one unencrypted `HELLO_ACK` carrying `"error":"unsupported_version"` and closes. It MUST NOT act on anything else received this way.
- **Unauthenticated connections:** At most `4` per address and `32` in total may be open. TLS handshake and first frame must complete within `5000 ms` altogether.
- **`TCP_NODELAY`:** MUST be enabled immediately on both client and server TCP sockets upon connection.
- **USB Priority:** When an Android device is attached via USB, the Windows receiver invokes `adb -s <serial> reverse tcp:55133 tcp:55133`. The Android client prioritizes connecting to `127.0.0.1:55133` with `"transport": "usb"`.
- **Wi-Fi Fallback:** When USB is unavailable, the Android client discovers the PC via UDP `55134` (or uses a cached/manual IP address) and connects to `<pc_ip>:55133` with `"transport": "wifi"`.
- **Live USB ↔ Wi-Fi Failover & Single Active Session:** The Windows receiver maintains a single active phone session.
  - When `adb reverse` succeeds while a `"wifi"` session is active, the PC sends `0x06 CONTROL` `{"cmd":"switch_to_usb"}` over the Wi-Fi socket.
  - When a new authenticated `HELLO` arrives (such as a `"usb"` connection upgrading a `"wifi"` connection), the PC MUST first emit `KEYUP` for any keys held by the superseded session, close the superseded socket cleanly, and immediately promote the new session as active without dropping subsequent input.

---

## 2. UDP LAN Discovery (`55134`)

UDP payloads are UTF-8 JSON objects. Packets whose `magic` does not equal `"PHONE_KEY_V1"` MUST be silently ignored.

### Phone → PC (`discover`)

Broadcast to `255.255.255.255:55134` and the active Wi-Fi interface subnet broadcast address:

```json
{"magic":"PHONE_KEY_V1","type":"discover"}
```

### PC → Phone (`offer`)

Unicast UDP reply to the sender's `(ip, port)`:

```json
{"magic":"PHONE_KEY_V1","type":"offer","tcp_port":55133,"host_name":"","auth_required":true,"version":2,"pc_id":"9ab4fee81e89ba07","pairing":false}
```

| Field | Type | Description |
| --- | --- | --- |
| `magic` | `string` | MUST be `"PHONE_KEY_V1"`. Unchanged so that old and new versions still find each other |
| `type` | `string` | `"offer"` |
| `tcp_port` | `integer` | TCP port listening for connections (`55133`) |
| `host_name` | `string` | Windows PC hostname while `pairing` is `true`, otherwise `""` |
| `auth_required` | `boolean` | Always `true`; only read by version 1 phones |
| `version` | `integer` | Protocol version of the PC. Missing means version 1 |
| `pc_id` | `string` | First 8 bytes of the certificate fingerprint as lowercase hex |
| `pairing` | `boolean` | `true` while the PC accepts a new phone |

Offers are not authenticated. They are hints about where to connect; only the certificate check decides whether a PC is genuine. After an offer leads to a failed connection the phone keeps evaluating further offers.

---

## 3. Binary Framing (Big-Endian / Network Byte Order)

Inside the TLS connection, every message uses an exact 5-byte header followed immediately by `payload_len` payload bytes:

```text
+-----------------+----------------------+----------------------+
| frame_type (u8) | payload_len (u32 BE) | payload (N bytes)    |
|     1 byte      |       4 bytes        |  payload_len bytes   |
+-----------------+----------------------+----------------------+
```

- **Maximum `payload_len`:** `65536` bytes (`0x00010000`). Any frame with `payload_len > 65536` MUST be rejected immediately and the TCP connection closed (after releasing all held keys on the PC).
- **Unknown `frame_type`:** If `payload_len <= 65536`, receivers SHOULD read and discard `payload_len` bytes and continue processing subsequent frames.
- **Malformed JSON on known frames:** Log and ignore without crashing (except malformed `HELLO`, which MUST close the connection).

### Frame Type Registry

| Hex | Name | Direction | Payload Encoding |
| --- | --- | --- | --- |
| `0x01` | `HELLO` | Phone → PC | UTF-8 JSON handshake |
| `0x02` | `HELLO_ACK` | PC → Phone | UTF-8 JSON handshake response |
| `0x04` | `PING` | Bidirectional | 8-byte `u64` BE millisecond timestamp |
| `0x05` | `PONG` | Bidirectional | Exact 8-byte echo of `PING` timestamp |
| `0x06` | `CONTROL` | Bidirectional | UTF-8 JSON control command |
| `0x10` | `KEY_EVENT` | Phone → PC | UTF-8 JSON physical key event (`down` / `up` / `tap`) |
| `0x11` | `TEXT_INPUT` | Phone → PC | UTF-8 JSON Unicode text injection |
| `0x12` | `MACRO` | Phone → PC | UTF-8 JSON deterministic macro trigger |
| `0x13` | `LOCK_STATE` | PC → Phone | UTF-8 JSON Windows lock-key indicator state |
| `0x20` | `PAIR_START` | Phone → PC | UTF-8 JSON pairing request |
| `0x21` | `PAIR_CHALLENGE` | PC → Phone | UTF-8 JSON PC nonce, or refusal |
| `0x22` | `PAIR_REVEAL` | Phone → PC | UTF-8 JSON phone nonce |
| `0x23` | `PAIR_RESULT` | PC → Phone | UTF-8 JSON credentials, or refusal |
| `0x24` | `PAIR_DONE` | Bidirectional | UTF-8 JSON confirmation |

*(Frame type `0x03` is intentionally unassigned to remain cleanly aligned with `HANDY_PHONE_MIC_V1`.)*

---

## 4. Pairing, Handshake, Liveness & Control Frames

### Pairing (`0x20`–`0x24`)

Pairing uses its own TLS connection, on which the phone accepts any certificate. What protects it is that a person compares a 6-digit code on both screens. All binary values are lowercase hex.

```text
Phone                                                     PC
  |  PAIR_START     {version, device_name, commit}  ----->  |  window open? close it.
  |  <-----  PAIR_CHALLENGE  {ok, error, host_name, nonce}  |
  |  PAIR_REVEAL    {nonce}                         ----->  |  commit matches?
  |        both screens show the code, both people confirm  |
  |  <-----  PAIR_RESULT     {ok, error, device_id, token}  |
  |  PAIR_DONE      {ok}                            ----->  |  store phone
  |  <-----  PAIR_DONE       {ok}                           |
  |  store PC                                               |
```

- `phone_nonce` and `pc_nonce` are 32 random bytes each.
- `commit = SHA-256("PHONE_KEY_V2 commit" || phone_nonce)`
- `code = first 8 bytes of SHA-256("PHONE_KEY_V2 code" || fingerprint || phone_nonce || pc_nonce)`, read as big-endian `u64`, modulo `1000000`, padded to 6 digits. `fingerprint` is the SHA-256 of the certificate the respective side sees or presents.

Example: with `fingerprint` = 32 × `0x11`, `phone_nonce` = 32 × `0x22` and `pc_nonce` = 32 × `0x33`, the code is `153883` and `commit` is `69b36f6ffb974d048cba156ef61357bf1667ca7bfd45a0aa557f72e44d1e6a06`.

Rules:

1. The PC only accepts `PAIR_START` within `120 s` after its user chose *"Pair a New Phone…"*. The first `PAIR_START` uses the window up, whatever its outcome. Someone in the middle sees different fingerprints on each side, cannot influence the code because of the commitment, and therefore gets a single one-in-a-million guess.
2. The phone MUST NOT retry on its own after receiving a successful `PAIR_CHALLENGE`.
3. The phone sends `PAIR_DONE {"ok":true}` only after its user confirmed the code **and** `PAIR_RESULT` was successful. The PC stores the phone only after receiving it, and the phone stores the PC only after the PC's `PAIR_DONE`.
4. The PC stores a SHA-256 hash of `token`, never the token itself.
5. `device_name` is untrusted. The PC removes control and invisible formatting characters and limits it to 40 characters before showing it.

Refusals carry `"ok":false` and one of these errors: `"pairing_closed"`, `"pairing_declined"`, `"pairing_failed"`, `"unsupported_version"`.

### `0x01` `HELLO` (Phone → PC)

MUST be the first frame of a normal connection.

```json
{"version":2,"device_name":"Galaxy S23","transport":"usb","device_id":"1ca6222923ad3e29","token":"<64 hex digits>"}
```

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `version` | `integer` | Yes | Protocol version; MUST be `2` |
| `device_name` | `string` | Yes | Human-readable phone name (`Settings.Global.DEVICE_NAME`, falling back to `Build.MANUFACTURER + " " + Build.MODEL`) |
| `transport` | `string` | Yes | `"usb"` or `"wifi"` |
| `device_id` | `string` | Yes | Received in `PAIR_RESULT` |
| `token` | `string` | Yes | Received in `PAIR_RESULT` |

### `0x02` `HELLO_ACK` (PC → Phone)

Sent immediately by the PC in response to `HELLO`.

Success:

```json
{"ok":true,"host_name":"WORKSTATION","error":null,"caps_lock":false,"num_lock":true,"scroll_lock":false}
```

Rejection (PC MUST flush and immediately close the socket, and MUST NOT disturb an existing session):

```json
{"ok":false,"host_name":"WORKSTATION","error":"not_paired","caps_lock":false,"num_lock":false,"scroll_lock":false}
```

| Field | Type | Description |
| --- | --- | --- |
| `ok` | `boolean` | `true` if handshake succeeded, `false` if rejected |
| `host_name` | `string` | Windows PC hostname |
| `error` | `string \| null` | `null` on success; `"not_paired"` or `"unsupported_version"` on rejection |
| `caps_lock` | `boolean` | Current Windows Caps Lock state |
| `num_lock` | `boolean` | Current Windows Num Lock state |
| `scroll_lock` | `boolean` | Current Windows Scroll Lock state |

### `0x04` `PING` / `0x05` `PONG` (Liveness)

- Payload: exact `8` bytes (`u64` big-endian Unix millisecond timestamp).
- **Cadence:** Only the phone sends `PING`: every `1000 ms` while a key is held or there was input within the last `10 s`, otherwise every `5000 ms`. This lets both radios sleep while nobody is typing.
- **Echo rule:** Upon receiving `0x04 PING` (`payload_len == 8`), the peer MUST immediately respond with `0x05 PONG` carrying the exact same 8 bytes.
- **Dead phone:** The PC closes the connection and releases all held keys if no frame of any kind arrives for `3500 ms` while a key is held, or for `12000 ms` otherwise.
- **Dead PC:** The phone closes the connection if a `PING` stays unanswered for `3500 ms`; it may notice this only when the next `PING` is due.

### `0x06` `CONTROL` (Bidirectional)

UTF-8 JSON `{"cmd":"<command>"}`:

- **PC → Phone:**
  - `{"cmd":"switch_to_usb"}` — Sent over an active Wi-Fi session as soon as `adb reverse tcp:55133 tcp:55133` succeeds on a USB-connected phone, prompting immediate upgrade to `127.0.0.1:55133`.
- **Phone → PC:**
  - `{"cmd":"release_all"}` — Instructs the PC to immediately emit `KEYUP` for every key currently in `active_held_keys` and clear the set. The Android client MUST send `release_all` on graceful disconnect, activity/service pause or stop while keys/modifiers are held, or manual reset.

---

## 5. `0x10` `KEY_EVENT` (Phone → PC)

UTF-8 JSON:

```json
{"action":"tap","key":"p","modifiers":["ctrl","shift"]}
```

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `action` | `string` | Yes | `"down"`, `"up"`, or `"tap"` |
| `key` | `string` | Yes | Lowercase canonical key ID from Section 5.2 |
| `modifiers` | `string[]` | No (default `[]`) | Optional modifier keys applied around a `"tap"` (e.g. `["ctrl","shift"]`, `["alt"]`, `["win"]`, or side-specific `lctrl`/`rctrl`/`lshift`/`rshift`/`lalt`/`ralt`/`lwin`/`rwin`) |

### 5.1 Exact Execution & Stuck-Key Safety Semantics

The Windows receiver MUST normalize modifier shorthand aliases (`"ctrl"` → `"lctrl"`, `"shift"` → `"lshift"`, `"alt"` → `"lalt"`, `"win"` → `"lwin"`) everywhere (both in `key` and in `modifiers`) and maintain an `active_held_keys` set of currently depressed canonical keys.

1. **`action == "tap"`:**
   - Deduplicate normalized `modifiers` in order.
   - Compute `temp_modifiers`: each modifier in `modifiers` that is NOT already present in `active_held_keys`.
   - Emit `KEYDOWN` for each modifier in `temp_modifiers` (in order).
   - Emit `KEYDOWN` for `key`.
   - Emit `KEYUP` for `key`.
   - Emit `KEYUP` for each modifier in `temp_modifiers` (in **reverse** order).
   - Note: Modifiers that were already held via an earlier `"down"` remain held in `active_held_keys` after the tap completes.
2. **`action == "down"`:**
   - `modifiers` MUST be omitted or `[]` (PC ignores `modifiers` on `"down"`/`"up"`).
   - If normalized `key` is a modifier (`lctrl`, `rctrl`, `lshift`, `rshift`, `lalt`, `ralt`, `lwin`, `rwin`) and is already in `active_held_keys`, treat duplicate `"down"` as a no-op.
   - Otherwise, add normalized `key` to `active_held_keys` and emit `KEYDOWN`. (For non-modifier keys already in `active_held_keys`, repeated `"down"` frames emit repeated `KEYDOWN` events to support Windows typematic repeat while keeping a single entry in `active_held_keys`.)
3. **`action == "up"`:**
   - `modifiers` MUST be omitted or `[]`.
   - If normalized `key` is present in `active_held_keys`, remove it and emit `KEYUP`. (If not present, ignore safely.)
4. **MANDATORY Auto-Release Invariant (`release_all`):**
   - On ANY of the following events, the Windows receiver MUST immediately emit `KEYUP` for every key in `active_held_keys` (non-modifier keys first, then modifier keys) and clear `active_held_keys`:
     - Receiving `0x06 CONTROL` `{"cmd":"release_all"}`
     - TCP disconnect, EOF, socket error, invalid frame length, or dead-peer timeout (`3500 ms` while keys are held)
     - Active session superseding (new `HELLO` replacing an older connection)
     - Manual *"Release Stuck Keys"* tray menu action or Windows receiver shutdown
5. **Lock-Key Sync:** After injecting `caps_lock`, `num_lock`, or `scroll_lock`, the PC checks Windows lock state and sends `0x13 LOCK_STATE` if changed.
6. **Unknown `key`:** Log and ignore without dropping the connection.

### 5.2 Complete Canonical Key ID Table

All canonical key IDs are lowercase ASCII strings. On Windows, physical keys are injected via `SendInput` (`INPUT_KEYBOARD`) populating `wVk`, `wScan = MapVirtualKeyW(wVk, MAPVK_VK_TO_VSC)` (with `MAPVK_VK_TO_VSC = 0`), and `dwFlags` including `KEYEVENTF_EXTENDEDKEY` (`0x0001`) wherever marked **Yes** below (plus `KEYEVENTF_KEYUP` (`0x0002`) on release).

#### Letters (`a`–`z`)

| Canonical Key ID | Windows VK | Hex | Extended |
| --- | --- | --- | --- |
| `a` … `z` | `VK_A` … `VK_Z` | `0x41` … `0x5A` | No |

#### Digits (`0`–`9`)

| Canonical Key ID | Windows VK | Hex | Extended |
| --- | --- | --- | --- |
| `0` … `9` | `VK_0` … `VK_9` | `0x30` … `0x39` | No |

#### Punctuation & Symbols (US-104 Base Keys)

*(Send with `"modifiers":["shift"]` for shifted glyphs such as `~ _ + { } | : " < > ? ! @ # $ % ^ & * ( )`, or use `0x11 TEXT_INPUT` for direct layout-independent Unicode characters.)*

| Canonical Key ID | Unshifted / Shifted (US) | Windows VK | Hex | Extended |
| --- | --- | --- | --- | --- |
| `grave` | `` ` `` / `~` | `VK_OEM_3` | `0xC0` | No |
| `minus` | `-` / `_` | `VK_OEM_MINUS` | `0xBD` | No |
| `equal` | `=` / `+` | `VK_OEM_PLUS` | `0xBB` | No |
| `lbracket` | `[` / `{` | `VK_OEM_4` | `0xDB` | No |
| `rbracket` | `]` / `}` | `VK_OEM_6` | `0xDD` | No |
| `backslash` | `\` / `\|` | `VK_OEM_5` | `0xDC` | No |
| `semicolon` | `;` / `:` | `VK_OEM_1` | `0xBA` | No |
| `apostrophe` | `'` / `"` | `VK_OEM_7` | `0xDE` | No |
| `comma` | `,` / `<` | `VK_OEM_COMMA` | `0xBC` | No |
| `period` | `.` / `>` | `VK_OEM_PERIOD` | `0xBE` | No |
| `slash` | `/` / `?` | `VK_OEM_2` | `0xBF` | No |

#### Whitespace, Editing & Control

| Canonical Key ID | Windows VK | Hex | Extended |
| --- | --- | --- | --- |
| `enter` | `VK_RETURN` | `0x0D` | No |
| `tab` | `VK_TAB` | `0x09` | No |
| `backspace` | `VK_BACK` | `0x08` | No |
| `space` | `VK_SPACE` | `0x20` | No |
| `escape` | `VK_ESCAPE` | `0x1B` | No |
| `delete` | `VK_DELETE` | `0x2E` | **Yes** |
| `insert` | `VK_INSERT` | `0x2D` | **Yes** |

#### Navigation & Arrows

| Canonical Key ID | Windows VK | Hex | Extended |
| --- | --- | --- | --- |
| `left` | `VK_LEFT` | `0x25` | **Yes** |
| `right` | `VK_RIGHT` | `0x27` | **Yes** |
| `up` | `VK_UP` | `0x26` | **Yes** |
| `down` | `VK_DOWN` | `0x28` | **Yes** |
| `home` | `VK_HOME` | `0x24` | **Yes** |
| `end` | `VK_END` | `0x23` | **Yes** |
| `page_up` | `VK_PRIOR` | `0x21` | **Yes** |
| `page_down` | `VK_NEXT` | `0x22` | **Yes** |

#### System & Lock Keys

| Canonical Key ID | Windows VK | Hex | Extended |
| --- | --- | --- | --- |
| `print_screen` | `VK_SNAPSHOT` | `0x2C` | **Yes** |
| `pause` | `VK_PAUSE` | `0x13` | No |
| `menu` | `VK_APPS` | `0x5D` | **Yes** |
| `caps_lock` | `VK_CAPITAL` | `0x14` | No |
| `num_lock` | `VK_NUMLOCK` | `0x90` | **Yes** |
| `scroll_lock` | `VK_SCROLL` | `0x91` | No |

#### Function Keys (`f1`–`f12`)

| Canonical Key ID | Windows VK | Hex | Extended |
| --- | --- | --- | --- |
| `f1` … `f12` | `VK_F1` … `VK_F12` | `0x70` … `0x7B` | No |

#### Modifiers (Explicit Sides + Shorthand Aliases)

| Canonical Key ID | Alias Of | Windows VK | Hex | Extended |
| --- | --- | --- | --- | --- |
| `lctrl` | — | `VK_LCONTROL` | `0xA2` | No |
| `rctrl` | — | `VK_RCONTROL` | `0xA3` | **Yes** |
| `lshift` | — | `VK_LSHIFT` | `0xA0` | No |
| `rshift` | — | `VK_RSHIFT` | `0xA1` | No |
| `lalt` | — | `VK_LMENU` | `0xA4` | No |
| `ralt` | — | `VK_RMENU` | `0xA5` | **Yes** |
| `lwin` | — | `VK_LWIN` | `0x5B` | **Yes** |
| `rwin` | — | `VK_RWIN` | `0x5C` | **Yes** |
| `ctrl` | `lctrl` | `VK_LCONTROL` | `0xA2` | No |
| `shift` | `lshift` | `VK_LSHIFT` | `0xA0` | No |
| `alt` | `lalt` | `VK_LMENU` | `0xA4` | No |
| `win` | `lwin` | `VK_LWIN` | `0x5B` | **Yes** |

#### Media & Volume Keys

| Canonical Key ID | Windows VK | Hex | Extended |
| --- | --- | --- | --- |
| `media_play_pause` | `VK_MEDIA_PLAY_PAUSE` | `0xB3` | **Yes** |
| `media_next` | `VK_MEDIA_NEXT_TRACK` | `0xB0` | **Yes** |
| `media_prev` | `VK_MEDIA_PREV_TRACK` | `0xB1` | **Yes** |
| `media_stop` | `VK_MEDIA_STOP` | `0xB2` | **Yes** |
| `volume_up` | `VK_VOLUME_UP` | `0xAF` | **Yes** |
| `volume_down` | `VK_VOLUME_DOWN` | `0xAE` | **Yes** |
| `volume_mute` | `VK_VOLUME_MUTE` | `0xAD` | **Yes** |

---

## 6. `0x11` `TEXT_INPUT` (Phone → PC)

UTF-8 JSON:

```json
{"text":"Hello, world! 👋","enter":false,"shift_enter":false}
```

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `text` | `string` | Yes | Arbitrary UTF-8 Unicode string (may be `""`) |
| `enter` | `boolean` | No (default `false`) | If `true`, emit a trailing `VK_RETURN` tap after `text` |
| `shift_enter` | `boolean` | No (default `false`) | If `true`, emit a trailing `Shift + VK_RETURN` tap after `text` (takes precedence over `enter` if both are `true`) |

### Exact Windows Injection Behavior

1. Normalize line endings in `text`: replace `\r\n` with `\n`, then standalone `\r` with `\n`.
2. Iterate through Unicode scalar values in `text`:
   - `'\n'` (`U+000A`): Emit a real `VK_RETURN` (`0x0D`) tap (`KEYDOWN` + `KEYUP`).
   - `'\t'` (`U+0009`): Emit a real `VK_TAB` (`0x09`) tap (`KEYDOWN` + `KEYUP`).
   - Any other scalar value: Encode to UTF-16 (`1` code unit for BMP `U+0000..U+FFFF`, or `2` code units — high surrogate then low surrogate — for supplementary characters such as emojis `U+10000..U+10FFFF`). For each UTF-16 `u16` code unit in order, emit `SendInput` `KEYBDINPUT` with `wVk = 0`, `wScan = code_unit`, `dwFlags = KEYEVENTF_UNICODE` (`0x0004`) followed by `dwFlags = KEYEVENTF_UNICODE | KEYEVENTF_KEYUP` (`0x0006`). Surrogate pairs MUST be emitted sequentially in a single contiguous batch so Windows pairs them cleanly.
3. After `text` is injected:
   - If `shift_enter == true`: emit `lshift` down → `enter` tap → `lshift` up.
   - Else if `enter == true`: emit `enter` tap.

---

## 7. `0x12` `MACRO` (Phone → PC)

UTF-8 JSON:

```json
{"id":"neovim_save"}
```

| Field | Type | Required | Description |
| --- | --- | --- | --- |
| `id` | `string` | Yes | Lowercase canonical macro ID from the table below |

### Deterministic Macro Definitions

| Macro `id` | Exact PC Execution Sequence | Purpose |
| --- | --- | --- |
| `neovim_save` | Tap `escape` → pause `25 ms` → inject Unicode text `":w"` → tap `enter` | Save file in Vim / Neovim |
| `neovim_save_quit` | Tap `escape` → pause `25 ms` → inject Unicode text `":wq"` → tap `enter` | Save and quit in Vim / Neovim |
| `word_backspace` | Tap `backspace` with modifiers `["ctrl"]` (`Ctrl + Backspace`) | Delete previous word |
| `word_delete` | Tap `delete` with modifiers `["ctrl"]` (`Ctrl + Delete`) | Delete next word |
| `word_left` | Tap `left` with modifiers `["ctrl"]` (`Ctrl + Left`) | Move cursor one word left |
| `word_right` | Tap `right` with modifiers `["ctrl"]` (`Ctrl + Right`) | Move cursor one word right |
| `undo` | Tap `z` with modifiers `["ctrl"]` (`Ctrl + Z`) | Undo |
| `redo` | Tap `y` with modifiers `["ctrl"]` (`Ctrl + Y`) | Redo |
| `select_all` | Tap `a` with modifiers `["ctrl"]` (`Ctrl + A`) | Select all |
| `copy` | Tap `c` with modifiers `["ctrl"]` (`Ctrl + C`) | Copy |
| `cut` | Tap `x` with modifiers `["ctrl"]` (`Ctrl + X`) | Cut |
| `paste` | Tap `v` with modifiers `["ctrl"]` (`Ctrl + V`) | Paste |

- Unknown macro `id` values MUST be logged and ignored without closing the connection.

---

## 8. `0x13` `LOCK_STATE` (PC → Phone)

UTF-8 JSON:

```json
{"caps_lock":false,"num_lock":true,"scroll_lock":false}
```

| Field | Type | Windows Source |
| --- | --- | --- |
| `caps_lock` | `boolean` | `(GetKeyState(VK_CAPITAL) & 1) != 0` |
| `num_lock` | `boolean` | `(GetKeyState(VK_NUMLOCK) & 1) != 0` |
| `scroll_lock` | `boolean` | `(GetKeyState(VK_SCROLL) & 1) != 0` |

- Initial state is returned in `0x02 HELLO_ACK` AND emitted as `0x13 LOCK_STATE` on connect and whenever any of the three lock states changes (including changes triggered from a physical keyboard connected to the PC, via polling once per second while a session is active).
