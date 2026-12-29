/// Programmatic 32x32 32-bit ARGB Windows tray icon generator.
/// Renders a crisp keyboard glyph with high contrast on both Windows 11 Dark and Light taskbars,
/// plus a clear status badge (Idle / USB Connected / Wi-Fi Connected).

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TrayIconState {
    Waiting,
    ConnectedUsb,
    ConnectedWifi,
}

const ICON_SIZE: usize = 32;

/// Generates a 32x32 top-down BGRA pixel buffer (4 bytes per pixel).
pub fn render_keyboard_icon_bgra(state: TrayIconState) -> Vec<u8> {
    let mut pixels = vec![0u8; ICON_SIZE * ICON_SIZE * 4];

    let set_px = |buf: &mut [u8], x: usize, y: usize, r: u8, g: u8, b: u8, a: u8| {
        if x < ICON_SIZE && y < ICON_SIZE {
            let idx = (y * ICON_SIZE + x) * 4;
            buf[idx] = b;
            buf[idx + 1] = g;
            buf[idx + 2] = r;
            buf[idx + 3] = a;
        }
    };

    // Rounded keyboard chassis: x in 1..=30, y in 5..=26
    // Dark slate outer rim + crisp light border so it pops cleanly on BOTH dark & light taskbars
    for y in 5usize..=26 {
        for x in 1usize..=30 {
            let dx_left = x.saturating_sub(1);
            let dx_right = 30usize.saturating_sub(x);
            let dy_top = y.saturating_sub(5);
            let dy_bot = 26usize.saturating_sub(y);
            let is_outer_corner =
                (dx_left == 0 || dx_right == 0) && (dy_top == 0 || dy_bot == 0);
            if is_outer_corner {
                continue;
            }

            let is_outer_border = x == 1 || x == 30 || y == 5 || y == 26
                || ((dx_left == 1 || dx_right == 1) && (dy_top == 1 || dy_bot == 1));
            let is_inner_rim = !is_outer_border
                && (x == 2 || x == 29 || y == 6 || y == 25);

            if is_outer_border {
                // Deep charcoal outline (#161B22)
                set_px(&mut pixels, x, y, 22, 27, 34, 255);
            } else if is_inner_rim {
                // Crisp bright silver-white inner bezel (#E6EDF3)
                set_px(&mut pixels, x, y, 230, 237, 243, 255);
            } else {
                // Rich studio slate deck (#222934)
                set_px(&mut pixels, x, y, 34, 41, 52, 255);
            }
        }
    }

    // Helper to paint a crisp white keycap
    let draw_key = |buf: &mut [u8], x0: usize, y0: usize, w: usize, h: usize| {
        for dy in 0..h {
            for dx in 0..w {
                set_px(buf, x0 + dx, y0 + dy, 244, 247, 251, 255);
            }
        }
    };

    // Row 1: 6 keycaps (y = 9..12)
    for i in 0..6 {
        draw_key(&mut pixels, 4 + i * 4, 9, 3, 3);
    }
    // Row 2: 6 keycaps (y = 14..17)
    for i in 0..6 {
        draw_key(&mut pixels, 4 + i * 4, 14, 3, 3);
    }
    // Row 3: Left mod, Spacebar, Right mod (y = 19..22)
    draw_key(&mut pixels, 4, 19, 4, 3);
    draw_key(&mut pixels, 10, 19, 12, 3);
    draw_key(&mut pixels, 24, 19, 4, 3);

    // Status indicator dot in bottom-right corner (center 26, 25, radius ~5)
    let badge_color: Option<(u8, u8, u8)> = match state {
        TrayIconState::Waiting => None,
        TrayIconState::ConnectedUsb => Some((34, 211, 126)),  // Emerald green for USB
        TrayIconState::ConnectedWifi => Some((56, 189, 248)), // Crisp sky blue for Wi-Fi
    };

    if let Some((br, bg, bb)) = badge_color {
        let cx = 25i32;
        let cy = 24i32;
        for y in 18..32 {
            for x in 19..32 {
                let dx = x as i32 - cx;
                let dy = y as i32 - cy;
                let dist_sq = dx * dx + dy * dy;
                if dist_sq <= 16 {
                    // Inner glowing badge
                    set_px(&mut pixels, x, y, br, bg, bb, 255);
                } else if dist_sq <= 28 {
                    // Crisp dark halo for contrast
                    set_px(&mut pixels, x, y, 16, 20, 26, 255);
                }
            }
        }
    }

    pixels
}

#[cfg(windows)]
pub fn create_tray_hicon(state: TrayIconState) -> windows_sys::Win32::UI::WindowsAndMessaging::HICON {
    use std::mem::size_of;
    use std::ptr::{null, null_mut};
    use windows_sys::Win32::Graphics::Gdi::{
        CreateBitmap, CreateDIBSection, DeleteObject, BITMAPINFO, BITMAPINFOHEADER, BI_RGB,
        DIB_RGB_COLORS,
    };
    use windows_sys::Win32::UI::WindowsAndMessaging::{CreateIconIndirect, ICONINFO};

    let bgra = render_keyboard_icon_bgra(state);

    let bmi = BITMAPINFO {
        bmiHeader: BITMAPINFOHEADER {
            biSize: size_of::<BITMAPINFOHEADER>() as u32,
            biWidth: ICON_SIZE as i32,
            biHeight: -(ICON_SIZE as i32), // Top-down DIB
            biPlanes: 1,
            biBitCount: 32,
            biCompression: BI_RGB,
            biSizeImage: 0,
            biXPelsPerMeter: 0,
            biYPelsPerMeter: 0,
            biClrUsed: 0,
            biClrImportant: 0,
        },
        bmiColors: [unsafe { std::mem::zeroed() }],
    };

    unsafe {
        let mut bits_ptr: *mut core::ffi::c_void = null_mut();
        let hbm_color = CreateDIBSection(
            null_mut(),
            &bmi,
            DIB_RGB_COLORS,
            &mut bits_ptr,
            null_mut(),
            0,
        );
        if hbm_color.is_null() || bits_ptr.is_null() {
            return null_mut();
        }
        std::ptr::copy_nonoverlapping(bgra.as_ptr(), bits_ptr as *mut u8, bgra.len());

        let hbm_mask = CreateBitmap(ICON_SIZE as i32, ICON_SIZE as i32, 1, 1, null());
        let icon_info = ICONINFO {
            fIcon: 1,
            xHotspot: 0,
            yHotspot: 0,
            hbmMask: hbm_mask,
            hbmColor: hbm_color,
        };
        let hicon = CreateIconIndirect(&icon_info);

        DeleteObject(hbm_color);
        if !hbm_mask.is_null() {
            DeleteObject(hbm_mask);
        }
        hicon
    }
}
