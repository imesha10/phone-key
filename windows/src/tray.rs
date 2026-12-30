#[cfg(windows)]
use crate::adb::AdbReverseHelper;
#[cfg(windows)]
use crate::autostart;
#[cfg(windows)]
use crate::config::{
    config_dir, config_file_path, identity_file_path, load_or_create_at, paired_devices_file_path,
};
#[cfg(windows)]
use crate::icon::{create_tray_hicon, TrayIconState};
#[cfg(windows)]
use crate::identity::Identity;
#[cfg(windows)]
use crate::injector::Win32InputBackend;
#[cfg(windows)]
use crate::logging;
#[cfg(windows)]
use crate::pairing::PairedDevices;
#[cfg(windows)]
use crate::protocol::PAIRING_WINDOW_MS;
#[cfg(windows)]
use crate::server::{
    detect_local_ip, Access, ConnectionStatus, PairPrompt, PhoneKeyServer, ServerOptions,
};

#[cfg(windows)]
pub const RELEASES_LATEST_URL: &str = "https://github.com/imesha10/phone-key/releases/latest";

#[cfg(not(windows))]
pub const RELEASES_LATEST_URL: &str = "https://github.com/imesha10/phone-key/releases/latest";

#[cfg(windows)]
mod win32_tray {
    use super::*;
    use std::cell::RefCell;
    use std::ffi::OsStr;
    use std::mem::{size_of, zeroed};
    use std::os::windows::ffi::OsStrExt;
    use std::ptr::{null, null_mut};
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::Arc;
    use std::time::Duration;
    use windows_sys::Win32::Foundation::{
        CloseHandle, GetLastError, GlobalFree, ERROR_ALREADY_EXISTS, HANDLE, HWND, LPARAM, LRESULT,
        POINT, WPARAM,
    };
    use windows_sys::Win32::System::DataExchange::{
        CloseClipboard, EmptyClipboard, OpenClipboard, SetClipboardData,
    };
    use windows_sys::Win32::System::LibraryLoader::GetModuleHandleW;
    use windows_sys::Win32::System::Memory::{GlobalAlloc, GlobalLock, GlobalUnlock, GMEM_MOVEABLE};
    use windows_sys::Win32::System::Threading::CreateMutexW;
    use windows_sys::Win32::UI::Shell::{
        ShellExecuteW, Shell_NotifyIconW, NIF_ICON, NIF_MESSAGE, NIF_TIP, NIM_ADD, NIM_DELETE,
        NIM_MODIFY, NOTIFYICONDATAW, NOTIFY_ICON_MESSAGE,
    };
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        AppendMenuW, CreatePopupMenu, CreateWindowExW, DefWindowProcW, DestroyIcon, DestroyMenu,
        DestroyWindow, DispatchMessageW, GetCursorPos, GetMessageW, MessageBoxW, PostMessageW,
        PostQuitMessage,
        RegisterClassW, RegisterWindowMessageW, SetForegroundWindow, TrackPopupMenu,
        TranslateMessage, CW_USEDEFAULT, HICON, IDYES, MB_DEFBUTTON2, MB_ICONERROR,
        MB_ICONINFORMATION, MB_ICONQUESTION, MB_ICONWARNING, MB_OK, MB_SETFOREGROUND, MB_TOPMOST,
        MB_YESNO, MESSAGEBOX_STYLE, MF_CHECKED, MF_GRAYED, MF_SEPARATOR, MF_STRING,
        MF_UNCHECKED, MSG, SW_SHOWNORMAL, TPM_BOTTOMALIGN, TPM_LEFTALIGN, TPM_RIGHTBUTTON, WM_APP,
        WM_CLOSE, WM_COMMAND, WM_DESTROY, WM_ENDSESSION, WM_LBUTTONUP, WM_NULL,
        WM_QUERYENDSESSION, WM_RBUTTONUP, WNDCLASSW, WS_OVERLAPPED,
    };

    const SINGLE_INSTANCE_MUTEX: &str = "Local\\PhoneKeyWindowsSingleInstance";
    const WINDOW_CLASS_NAME: &str = "PhoneKeyTrayHiddenWindow";
    const TRAY_ICON_UID: u32 = 1;
    const CF_UNICODETEXT: u32 = 13;

    const WM_APP_TRAY: u32 = WM_APP + 1;
    const WM_APP_STATUS_CHANGED: u32 = WM_APP + 2;

    const MENU_ID_STATUS: usize = 1001;
    const MENU_ID_COPY_IP: usize = 1002;
    const MENU_ID_AUTOSTART: usize = 1003;
    const MENU_ID_OPEN_CONFIG: usize = 1004;
    const MENU_ID_RELEASE_KEYS: usize = 1005;
    const MENU_ID_CHECK_UPDATES: usize = 1006;
    const MENU_ID_QUIT: usize = 1007;
    const MENU_ID_PAIR: usize = 1008;
    const MENU_ID_FORGET_PHONES: usize = 1009;

    struct TrayAppState {
        hwnd: HWND,
        server: PhoneKeyServer<Win32InputBackend>,
        adb_helper: Option<AdbReverseHelper>,
        icon_waiting: HICON,
        icon_usb: HICON,
        icon_wifi: HICON,
        taskbar_created_msg: u32,
        last_local_ip: String,
    }

    thread_local! {
        static APP_STATE: RefCell<Option<TrayAppState>> = const { RefCell::new(None) };
    }

    /// Runs `f` with the tray state, if there is one.
    ///
    /// `f` must not call anything that lets Windows deliver messages (menus, message boxes, tray
    /// icon updates, destroying the window): `wnd_proc` would then run while the state is borrowed.
    /// If that ever happens anyway, the nested call sees `None` instead of crashing the app.
    fn with_state<R>(f: impl FnOnce(&mut TrayAppState) -> R) -> Option<R> {
        APP_STATE.with(|cell| cell.try_borrow_mut().ok()?.as_mut().map(f))
    }

    /// Shows a message box on top of other windows and returns the pressed button.
    fn message_box(text: &str, style: MESSAGEBOX_STYLE) -> i32 {
        let text = to_wide_null(text);
        let title = to_wide_null("Phone Key");
        unsafe {
            MessageBoxW(
                null_mut(),
                text.as_ptr(),
                title.as_ptr(),
                style | MB_TOPMOST | MB_SETFOREGROUND,
            )
        }
    }

    /// Asks the person at the PC to compare codes. "No" is the default button on purpose.
    fn confirm_pairing(prompt: &PairPrompt) -> bool {
        let (left, right) = prompt.code.split_at(3);
        let text = format!(
            "\"{}\" wants to control this PC's keyboard.\n\n        {} {}\n\nDoes your phone show exactly this code?\n\nChoose No if you did not start this.",
            prompt.device_name, left, right
        );
        message_box(&text, MB_YESNO | MB_ICONQUESTION | MB_DEFBUTTON2) == IDYES
    }

    fn to_wide_null(s: &str) -> Vec<u16> {
        OsStr::new(s)
            .encode_wide()
            .chain(std::iter::once(0))
            .collect()
    }

    fn fill_tip(buf: &mut [u16; 128], text: &str) {
        buf.fill(0);
        let wide: Vec<u16> = text.encode_utf16().take(127).collect();
        buf[..wide.len()].copy_from_slice(&wide);
    }

    fn copy_text_to_clipboard(hwnd: HWND, text: &str) {
        let wide = to_wide_null(text);
        let bytes = wide.len() * size_of::<u16>();
        unsafe {
            if OpenClipboard(hwnd) == 0 {
                return;
            }
            EmptyClipboard();
            let hmem = GlobalAlloc(GMEM_MOVEABLE, bytes);
            if !hmem.is_null() {
                let ptr = GlobalLock(hmem);
                if !ptr.is_null() {
                    std::ptr::copy_nonoverlapping(wide.as_ptr() as *const u8, ptr as *mut u8, bytes);
                    GlobalUnlock(hmem);
                    if SetClipboardData(CF_UNICODETEXT, hmem).is_null() {
                        GlobalFree(hmem);
                    }
                } else {
                    GlobalFree(hmem);
                }
            }
            CloseClipboard();
        }
    }

    fn shell_open(hwnd: HWND, target: &str) {
        let op = to_wide_null("open");
        let file = to_wide_null(target);
        unsafe {
            ShellExecuteW(
                hwnd,
                op.as_ptr(),
                file.as_ptr(),
                null(),
                null(),
                SW_SHOWNORMAL,
            );
        }
    }

    fn build_notify_data(state: &TrayAppState) -> NOTIFYICONDATAW {
        let status = state.server.status();
        let hicon = match &status {
            ConnectionStatus::Waiting { .. } => state.icon_waiting,
            ConnectionStatus::Connected { transport, .. } => {
                if transport.eq_ignore_ascii_case("usb") {
                    state.icon_usb
                } else {
                    state.icon_wifi
                }
            }
        };

        let mut nid: NOTIFYICONDATAW = unsafe { zeroed() };
        nid.cbSize = size_of::<NOTIFYICONDATAW>() as u32;
        nid.hWnd = state.hwnd;
        nid.uID = TRAY_ICON_UID;
        nid.uFlags = NIF_ICON | NIF_MESSAGE | NIF_TIP;
        nid.uCallbackMessage = WM_APP_TRAY;
        nid.hIcon = hicon;
        fill_tip(&mut nid.szTip, &status.tooltip_text());
        nid
    }

    fn publish_tray_icon(message: NOTIFY_ICON_MESSAGE) {
        if let Some(nid) = with_state(|state| build_notify_data(state)) {
            unsafe {
                Shell_NotifyIconW(message, &nid);
            }
        }
    }

    fn remove_tray_icon(hwnd: HWND) {
        let mut nid: NOTIFYICONDATAW = unsafe { zeroed() };
        nid.cbSize = size_of::<NOTIFYICONDATAW>() as u32;
        nid.hWnd = hwnd;
        nid.uID = TRAY_ICON_UID;
        unsafe {
            Shell_NotifyIconW(NIM_DELETE, &nid);
        }
    }

    fn show_context_menu(hwnd: HWND) {
        let ip = detect_local_ip();
        let Some((status, port, paired)) = with_state(|state| {
            state.last_local_ip = ip.clone();
            (
                state.server.status(),
                state.server.tcp_addr().port(),
                state.server.paired_device_count(),
            )
        }) else {
            return;
        };

        let status_text = match status {
            ConnectionStatus::Waiting { .. } if paired == 0 => "Status: No phone paired yet".to_string(),
            other => other.menu_status_line(),
        };
        let status_line = to_wide_null(&status_text);
        let ip_line = to_wide_null(&format!("IP: {}:{}  (Click to Copy)", ip, port));
        let pair_line = to_wide_null("Pair a New Phone...");
        let forget_line = to_wide_null(&format!("Forget Paired Phones ({})", paired));
        let autostart_line = to_wide_null("Start with Windows");
        let config_line = to_wide_null("Open Config Folder");
        let release_line = to_wide_null("Release Stuck Keys");
        let updates_line = to_wide_null("Check for Updates");
        let quit_line = to_wide_null("Quit");

        let autostart_flag = if autostart::is_autostart_enabled() {
            MF_STRING | MF_CHECKED
        } else {
            MF_STRING | MF_UNCHECKED
        };
        let forget_flag = if paired == 0 { MF_STRING | MF_GRAYED } else { MF_STRING };

        unsafe {
            let hmenu = CreatePopupMenu();
            if hmenu.is_null() {
                return;
            }

            AppendMenuW(hmenu, MF_STRING | MF_GRAYED, MENU_ID_STATUS, status_line.as_ptr());
            AppendMenuW(hmenu, MF_STRING, MENU_ID_COPY_IP, ip_line.as_ptr());
            AppendMenuW(hmenu, MF_SEPARATOR, 0, null());
            AppendMenuW(hmenu, MF_STRING, MENU_ID_PAIR, pair_line.as_ptr());
            AppendMenuW(hmenu, forget_flag, MENU_ID_FORGET_PHONES, forget_line.as_ptr());
            AppendMenuW(hmenu, MF_SEPARATOR, 0, null());
            AppendMenuW(hmenu, autostart_flag, MENU_ID_AUTOSTART, autostart_line.as_ptr());
            AppendMenuW(hmenu, MF_STRING, MENU_ID_OPEN_CONFIG, config_line.as_ptr());
            AppendMenuW(hmenu, MF_STRING, MENU_ID_RELEASE_KEYS, release_line.as_ptr());
            AppendMenuW(hmenu, MF_STRING, MENU_ID_CHECK_UPDATES, updates_line.as_ptr());
            AppendMenuW(hmenu, MF_SEPARATOR, 0, null());
            AppendMenuW(hmenu, MF_STRING, MENU_ID_QUIT, quit_line.as_ptr());

            let mut pt: POINT = zeroed();
            GetCursorPos(&mut pt);
            SetForegroundWindow(hwnd);
            TrackPopupMenu(
                hmenu,
                TPM_LEFTALIGN | TPM_BOTTOMALIGN | TPM_RIGHTBUTTON,
                pt.x,
                pt.y,
                0,
                hwnd,
                null(),
            );
            PostMessageW(hwnd, WM_NULL, 0, 0);
            DestroyMenu(hmenu);
        }
    }

    fn handle_menu_command(hwnd: HWND, cmd_id: usize) {
        match cmd_id {
            MENU_ID_COPY_IP => {
                let ip = with_state(|state| state.last_local_ip.clone())
                    .filter(|ip| !ip.is_empty())
                    .unwrap_or_else(detect_local_ip);
                copy_text_to_clipboard(hwnd, &ip);
                logging::info(format!("Copied local IP {} to clipboard", ip));
            }
            MENU_ID_PAIR => {
                with_state(|state| {
                    state
                        .server
                        .open_pairing(Duration::from_millis(PAIRING_WINDOW_MS))
                });
                message_box(
                    "Ready to pair for the next 2 minutes.\n\nOn your phone, open Phone Key > Settings and tap \"Pair with PC\". Both screens will then show a 6-digit code to compare.",
                    MB_OK | MB_ICONINFORMATION,
                );
            }
            MENU_ID_FORGET_PHONES => {
                let answer = message_box(
                    "Remove all paired phones?\n\nThey can no longer control this PC until you pair them again.",
                    MB_YESNO | MB_ICONWARNING | MB_DEFBUTTON2,
                );
                if answer == IDYES {
                    if let Some(Err(e)) = with_state(|state| state.server.forget_all_devices()) {
                        logging::error(format!("Failed to remove paired phones: {}", e));
                        message_box(
                            &format!("The paired phones could not be removed.\n\n{}", e),
                            MB_OK | MB_ICONERROR,
                        );
                    }
                }
            }
            MENU_ID_AUTOSTART => {
                let next = !autostart::is_autostart_enabled();
                if let Err(e) = autostart::set_autostart_enabled(next) {
                    logging::warn(format!("Failed toggling Start with Windows: {}", e));
                } else {
                    logging::info(format!("Start with Windows set to {}", next));
                }
            }
            MENU_ID_OPEN_CONFIG => {
                let dir = config_dir();
                let _ = std::fs::create_dir_all(&dir);
                shell_open(hwnd, &dir.to_string_lossy());
            }
            MENU_ID_RELEASE_KEYS => {
                let count = with_state(|state| state.server.release_all_keys()).unwrap_or(0);
                logging::info(format!("Manual Release Stuck Keys released {} key(s)", count));
            }
            MENU_ID_CHECK_UPDATES => {
                shell_open(hwnd, RELEASES_LATEST_URL);
            }
            MENU_ID_QUIT => unsafe {
                DestroyWindow(hwnd);
            },
            _ => {}
        }
    }

    /// Takes the state out first, so nothing is borrowed while the threads shut down.
    fn shut_down_app(hwnd: HWND) {
        let Some(mut state) = APP_STATE.with(|cell| cell.borrow_mut().take()) else {
            return;
        };
        remove_tray_icon(hwnd);
        if let Some(mut adb) = state.adb_helper.take() {
            adb.stop();
        }
        state.server.shutdown();
        for icon in [state.icon_waiting, state.icon_usb, state.icon_wifi] {
            if !icon.is_null() {
                unsafe {
                    DestroyIcon(icon);
                }
            }
        }
    }

    unsafe extern "system" fn wnd_proc(
        hwnd: HWND,
        msg: u32,
        wparam: WPARAM,
        lparam: LPARAM,
    ) -> LRESULT {
        let is_taskbar_created = with_state(|state| {
            state.taskbar_created_msg != 0 && msg == state.taskbar_created_msg
        });
        if is_taskbar_created == Some(true) {
            publish_tray_icon(NIM_ADD);
            return 0;
        }

        match msg {
            WM_APP_TRAY => {
                let event = (lparam as u32) & 0xFFFF;
                if event == WM_RBUTTONUP || event == WM_LBUTTONUP {
                    show_context_menu(hwnd);
                }
                0
            }
            WM_APP_STATUS_CHANGED => {
                publish_tray_icon(NIM_MODIFY);
                0
            }
            WM_COMMAND => {
                handle_menu_command(hwnd, wparam & 0xFFFF);
                0
            }
            WM_QUERYENDSESSION => 1,
            WM_ENDSESSION => {
                if wparam != 0 {
                    with_state(|state| state.server.release_all_keys());
                    remove_tray_icon(hwnd);
                }
                0
            }
            WM_CLOSE => {
                DestroyWindow(hwnd);
                0
            }
            WM_DESTROY => {
                shut_down_app(hwnd);
                PostQuitMessage(0);
                0
            }
            _ => DefWindowProcW(hwnd, msg, wparam, lparam),
        }
    }

    pub fn run_tray_app() -> Result<(), String> {
        // 1. Single-instance mutex guard
        let mutex_name = to_wide_null(SINGLE_INSTANCE_MUTEX);
        let mutex_handle: HANDLE = unsafe { CreateMutexW(null(), 1, mutex_name.as_ptr()) };
        if mutex_handle.is_null() {
            return Err("Failed to create single-instance mutex".to_string());
        }
        if unsafe { GetLastError() } == ERROR_ALREADY_EXISTS {
            logging::info("Another Phone Key instance is already running; exiting cleanly");
            unsafe {
                CloseHandle(mutex_handle);
            }
            return Ok(());
        }

        // 2. Load config (auto-creates %APPDATA%\PhoneKey\config.json if missing) and identity
        let cfg = load_or_create_at(&config_file_path());
        let identity = match Identity::load_or_create(&identity_file_path()) {
            Ok(identity) => identity,
            Err(e) => {
                message_box(
                    &format!("Phone Key cannot start because its identity file is not usable.\n\n{}", e),
                    MB_OK | MB_ICONERROR,
                );
                unsafe {
                    CloseHandle(mutex_handle);
                }
                return Err(format!("Failed to load identity: {}", e));
            }
        };
        let access = Access {
            identity,
            devices: PairedDevices::load(paired_devices_file_path()),
            confirm_pairing: Arc::new(confirm_pairing),
        };

        // 3. Create hidden message-only tray window
        let hinstance = unsafe { GetModuleHandleW(null()) };
        let class_name = to_wide_null(WINDOW_CLASS_NAME);
        let window_title = to_wide_null("Phone Key");

        let wc = WNDCLASSW {
            style: 0,
            lpfnWndProc: Some(wnd_proc),
            cbClsExtra: 0,
            cbWndExtra: 0,
            hInstance: hinstance,
            hIcon: null_mut(),
            hCursor: null_mut(),
            hbrBackground: null_mut(),
            lpszMenuName: null(),
            lpszClassName: class_name.as_ptr(),
        };
        unsafe {
            RegisterClassW(&wc);
        }

        let hwnd = unsafe {
            CreateWindowExW(
                0,
                class_name.as_ptr(),
                window_title.as_ptr(),
                WS_OVERLAPPED,
                CW_USEDEFAULT,
                CW_USEDEFAULT,
                CW_USEDEFAULT,
                CW_USEDEFAULT,
                null_mut(),
                null_mut(),
                hinstance,
                null(),
            )
        };
        if hwnd.is_null() {
            unsafe {
                CloseHandle(mutex_handle);
            }
            return Err("Failed to create hidden Win32 tray window".to_string());
        }

        // 4. Start PHONE_KEY_V1 networking server with real Win32 SendInput backend
        let hwnd_atomic = Arc::new(AtomicUsize::new(hwnd as usize));
        let notify_hwnd = Arc::clone(&hwnd_atomic);
        let on_status_change: Arc<dyn Fn() + Send + Sync> = Arc::new(move || {
            let h = notify_hwnd.load(Ordering::Relaxed) as HWND;
            if !h.is_null() {
                unsafe {
                    PostMessageW(h, WM_APP_STATUS_CHANGED, 0, 0);
                }
            }
        });

        let options = ServerOptions::production(cfg.tcp_port, cfg.udp_port);
        let server = match PhoneKeyServer::start(
            options,
            access,
            Win32InputBackend::new(),
            on_status_change,
        ) {
            Ok(s) => s,
            Err(e) => {
                logging::error(format!("Failed to start Phone Key server: {}", e));
                unsafe {
                    DestroyWindow(hwnd);
                    CloseHandle(mutex_handle);
                }
                return Err(format!("Failed to start server: {}", e));
            }
        };

        // 5. Start background USB adb reverse helper (fails gracefully if adb.exe absent)
        let adb_helper = if cfg.adb_reverse_enabled {
            Some(AdbReverseHelper::start(
                server.tcp_addr().port(),
                server.wifi_active_checker(),
                server.usb_reverse_notifier(),
            ))
        } else {
            None
        };

        let taskbar_msg_name = to_wide_null("TaskbarCreated");
        let taskbar_created_msg = unsafe { RegisterWindowMessageW(taskbar_msg_name.as_ptr()) };

        let state = TrayAppState {
            hwnd,
            server,
            adb_helper,
            icon_waiting: create_tray_hicon(TrayIconState::Waiting),
            icon_usb: create_tray_hicon(TrayIconState::ConnectedUsb),
            icon_wifi: create_tray_hicon(TrayIconState::ConnectedWifi),
            taskbar_created_msg,
            last_local_ip: detect_local_ip(),
        };

        APP_STATE.with(|cell| {
            *cell.borrow_mut() = Some(state);
        });
        publish_tray_icon(NIM_ADD);

        // 6. Standard Win32 message loop
        let mut msg: MSG = unsafe { zeroed() };
        loop {
            let ret = unsafe { GetMessageW(&mut msg, null_mut(), 0, 0) };
            if ret <= 0 {
                break;
            }
            unsafe {
                TranslateMessage(&msg);
                DispatchMessageW(&msg);
            }
        }

        // Cleanup if loop exited without WM_DESTROY
        shut_down_app(hwnd);

        unsafe {
            CloseHandle(mutex_handle);
        }
        Ok(())
    }
}

#[cfg(windows)]
pub fn run_tray_app() -> Result<(), String> {
    win32_tray::run_tray_app()
}

#[cfg(not(windows))]
pub fn run_tray_app() -> Result<(), String> {
    Err("Windows tray mode is only supported on Windows".to_string())
}
