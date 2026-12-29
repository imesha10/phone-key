#[cfg(windows)]
use std::ffi::OsStr;
#[cfg(windows)]
use std::os::windows::ffi::OsStrExt;
#[cfg(windows)]
use std::ptr::{null, null_mut};

#[cfg(windows)]
const RUN_SUBKEY: &str = "Software\\Microsoft\\Windows\\CurrentVersion\\Run";
#[cfg(windows)]
const VALUE_NAME: &str = "PhoneKey";

#[cfg(windows)]
fn to_wide_null(s: &str) -> Vec<u16> {
    OsStr::new(s)
        .encode_wide()
        .chain(std::iter::once(0))
        .collect()
}

/// Checks whether `HKCU\Software\Microsoft\Windows\CurrentVersion\Run\PhoneKey` is present.
#[cfg(windows)]
pub fn is_autostart_enabled() -> bool {
    use windows_sys::Win32::System::Registry::{
        RegCloseKey, RegOpenKeyExW, RegQueryValueExW, HKEY, HKEY_CURRENT_USER, KEY_READ,
    };

    let subkey = to_wide_null(RUN_SUBKEY);
    let value = to_wide_null(VALUE_NAME);
    let mut hkey: HKEY = null_mut();

    let open_res =
        unsafe { RegOpenKeyExW(HKEY_CURRENT_USER, subkey.as_ptr(), 0, KEY_READ, &mut hkey) };
    if open_res != 0 {
        return false;
    }

    let mut data_len: u32 = 0;
    let query_res = unsafe {
        RegQueryValueExW(
            hkey,
            value.as_ptr(),
            null_mut(),
            null_mut(),
            null_mut(),
            &mut data_len,
        )
    };
    unsafe {
        RegCloseKey(hkey);
    }
    query_res == 0 && data_len > 0
}

/// Enables or disables `HKCU\Software\Microsoft\Windows\CurrentVersion\Run\PhoneKey`.
#[cfg(windows)]
pub fn set_autostart_enabled(enable: bool) -> Result<(), String> {
    use windows_sys::Win32::System::Registry::{
        RegCloseKey, RegDeleteValueW, RegOpenKeyExW, RegSetValueExW, HKEY, HKEY_CURRENT_USER,
        KEY_WRITE, REG_SZ,
    };

    let subkey = to_wide_null(RUN_SUBKEY);
    let value = to_wide_null(VALUE_NAME);
    let mut hkey: HKEY = null_mut();

    let open_res =
        unsafe { RegOpenKeyExW(HKEY_CURRENT_USER, subkey.as_ptr(), 0, KEY_WRITE, &mut hkey) };
    if open_res != 0 {
        return Err(format!("RegOpenKeyExW failed with code {}", open_res));
    }

    let res = if enable {
        let exe = std::env::current_exe()
            .map_err(|e| format!("current_exe failed: {}", e))?;
        let quoted = format!("\"{}\"", exe.display());
        let wide = to_wide_null(&quoted);
        let byte_len = (wide.len() * std::mem::size_of::<u16>()) as u32;
        let code = unsafe {
            RegSetValueExW(
                hkey,
                value.as_ptr(),
                0,
                REG_SZ,
                wide.as_ptr() as *const u8,
                byte_len,
            )
        };
        if code == 0 {
            Ok(())
        } else {
            Err(format!("RegSetValueExW failed with code {}", code))
        }
    } else {
        let code = unsafe { RegDeleteValueW(hkey, value.as_ptr()) };
        // ERROR_FILE_NOT_FOUND (2) is fine when already disabled
        if code == 0 || code == 2 {
            Ok(())
        } else {
            Err(format!("RegDeleteValueW failed with code {}", code))
        }
    };

    let _ = null::<u8>();
    unsafe {
        RegCloseKey(hkey);
    }
    res
}

#[cfg(not(windows))]
pub fn is_autostart_enabled() -> bool {
    false
}

#[cfg(not(windows))]
pub fn set_autostart_enabled(_enable: bool) -> Result<(), String> {
    Ok(())
}
