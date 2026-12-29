#![windows_subsystem = "windows"]

use phone_key_windows::config::{log_file_path, Config, ConfigStore};
use phone_key_windows::injector::MockInputBackend;
use phone_key_windows::logging;
use phone_key_windows::protocol::{DEFAULT_TCP_PORT, DEFAULT_UDP_PORT};
use phone_key_windows::server::{detect_host_name, PhoneKeyServer, ServerOptions};
use phone_key_windows::tray;
use std::io::{self, Read, Write};
use std::net::{IpAddr, Ipv4Addr};
use std::sync::Arc;
use std::time::Duration;

fn run_headless_test(args: &[String]) -> Result<(), String> {
    let mut bind_ip: IpAddr = IpAddr::V4(Ipv4Addr::LOCALHOST);
    let mut tcp_port: u16 = DEFAULT_TCP_PORT;
    let mut udp_port: u16 = DEFAULT_UDP_PORT;
    let mut pin = String::new();
    let mut host_name = detect_host_name();

    let mut i = 0;
    while i < args.len() {
        match args[i].as_str() {
            "--bind" if i + 1 < args.len() => {
                bind_ip = args[i + 1]
                    .parse::<IpAddr>()
                    .map_err(|e| format!("Invalid --bind IP: {}", e))?;
                i += 2;
            }
            "--tcp-port" if i + 1 < args.len() => {
                tcp_port = args[i + 1]
                    .parse::<u16>()
                    .map_err(|e| format!("Invalid --tcp-port: {}", e))?;
                i += 2;
            }
            "--udp-port" if i + 1 < args.len() => {
                udp_port = args[i + 1]
                    .parse::<u16>()
                    .map_err(|e| format!("Invalid --udp-port: {}", e))?;
                i += 2;
            }
            "--pin" if i + 1 < args.len() => {
                pin = args[i + 1].clone();
                i += 2;
            }
            "--host-name" if i + 1 < args.len() => {
                host_name = args[i + 1].clone();
                i += 2;
            }
            _ => {
                i += 1;
            }
        }
    }

    logging::init_logger(None, true);

    let cfg = Config {
        pin: pin.clone(),
        tcp_port,
        udp_port,
        adb_reverse_enabled: false,
    };
    let config_store = Arc::new(ConfigStore::in_memory(cfg));
    let backend = MockInputBackend::new();

    let options = ServerOptions {
        bind_ip,
        tcp_port,
        udp_port,
        host_name,
        heartbeat_interval: Duration::from_millis(1000),
        dead_peer_timeout: Duration::from_millis(3500),
        handshake_timeout: Duration::from_millis(5000),
    };

    let mut server = PhoneKeyServer::start(
        options,
        config_store,
        backend,
        Arc::new(|| {}),
    )
    .map_err(|e| format!("Failed starting headless test server: {}", e))?;

    let ready_json = serde_json::json!({
        "ready": true,
        "bind": bind_ip.to_string(),
        "tcp_port": server.tcp_addr().port(),
        "udp_port": server.udp_addr().port(),
        "host_name": server.host_name(),
        "auth_required": !pin.is_empty(),
    });
    let mut stdout = io::stdout();
    let _ = writeln!(stdout, "{}", ready_json);
    let _ = stdout.flush();

    // Block until stdin closes (EOF) or the process is terminated externally
    let mut sink = [0u8; 64];
    loop {
        match io::stdin().read(&mut sink) {
            Ok(0) => break,
            Ok(_) => {}
            Err(_) => break,
        }
    }

    server.shutdown();
    Ok(())
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    if args.iter().any(|a| a == "--headless-test") {
        if let Err(e) = run_headless_test(&args) {
            let _ = writeln!(io::stderr(), "Error: {}", e);
            std::process::exit(1);
        }
        return;
    }

    logging::init_logger(Some(log_file_path()), false);
    logging::info("Starting Phone Key Windows receiver");

    if let Err(e) = tray::run_tray_app() {
        logging::error(format!("Tray application error: {}", e));
        std::process::exit(1);
    }
}
