//! Runs the USB watcher against a stand-in adb server and `adb` executable.
//! Kept in its own test binary because it changes process-wide environment variables.
#![cfg(unix)]

use phone_key_windows::adb::AdbReverseHelper;
use std::io::{Read, Write};
use std::net::TcpListener;
use std::os::unix::fs::PermissionsExt;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

fn update(list: &str) -> Vec<u8> {
    format!("{:04x}{}", list.len(), list).into_bytes()
}

#[test]
fn bridges_phones_when_the_adb_server_reports_them_without_polling() {
    let dir = std::env::temp_dir().join(format!("phone-key-adb-{}", std::process::id()));
    std::fs::create_dir_all(&dir).unwrap();
    let calls = dir.join("calls.log");
    let adb = dir.join("adb");
    std::fs::write(&adb, format!("#!/bin/sh\necho \"$*\" >> '{}'\n", calls.display())).unwrap();
    std::fs::set_permissions(&adb, std::fs::Permissions::from_mode(0o755)).unwrap();

    let adb_server = TcpListener::bind("127.0.0.1:0").unwrap();
    let port = adb_server.local_addr().unwrap().port();
    std::env::set_var("ANDROID_ADB_SERVER_PORT", port.to_string());
    let path = std::env::var("PATH").unwrap_or_default();
    std::env::set_var("PATH", format!("{}:{}", dir.display(), path));

    let offers = Arc::new(AtomicUsize::new(0));
    let counter = Arc::clone(&offers);
    let mut helper = AdbReverseHelper::start(
        55133,
        Arc::new(|| true),
        Arc::new(move || {
            counter.fetch_add(1, Ordering::SeqCst);
        }),
    );

    let (mut watcher, _) = adb_server.accept().unwrap();
    let mut request = [0u8; 22];
    watcher.read_exact(&mut request).unwrap();
    assert_eq!(&request, b"0012host:track-devices");
    watcher.write_all(b"OKAY").unwrap();
    watcher.write_all(&update("")).unwrap();

    let logged = || std::fs::read_to_string(&calls).unwrap_or_default();
    std::thread::sleep(Duration::from_millis(300));
    assert_eq!(logged(), "", "adb must not be launched while nothing is plugged in");

    let expected = "-s R5CW1234ABC reverse tcp:55133 tcp:55133\n";
    // Only authorised USB phones are bridged, and only once while they stay plugged in.
    watcher.write_all(&update("R5CW1234ABC\tunauthorized\n")).unwrap();
    watcher.write_all(&update("R5CW1234ABC\tdevice\n192.168.1.9:5555\tdevice\n")).unwrap();
    watcher.write_all(&update("R5CW1234ABC\tdevice\n")).unwrap();
    wait_for(|| offers.load(Ordering::SeqCst) == 1);
    std::thread::sleep(Duration::from_millis(200));
    assert_eq!(logged(), expected);

    // Unplugging and plugging in again sets the bridge up again.
    watcher.write_all(&update("")).unwrap();
    watcher.write_all(&update("R5CW1234ABC\tdevice\n")).unwrap();
    wait_for(|| offers.load(Ordering::SeqCst) == 2);
    assert_eq!(logged(), expected.repeat(2));

    // Stopping closes the subscription instead of leaving it behind.
    helper.stop();
    watcher.set_read_timeout(Some(Duration::from_secs(2))).unwrap();
    assert_eq!(watcher.read(&mut [0u8; 1]).unwrap(), 0);
    let _ = std::fs::remove_dir_all(&dir);
}

fn wait_for(condition: impl Fn() -> bool) {
    let deadline = Instant::now() + Duration::from_secs(3);
    while !condition() {
        assert!(Instant::now() < deadline, "condition not met in time");
        std::thread::sleep(Duration::from_millis(10));
    }
}
