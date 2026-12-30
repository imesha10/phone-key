#![windows_subsystem = "windows"]

use phone_key_windows::config::log_file_path;
use phone_key_windows::identity::Identity;
use phone_key_windows::injector::MockInputBackend;
use phone_key_windows::logging;
use phone_key_windows::pairing::PairedDevices;
use phone_key_windows::protocol::{DEFAULT_TCP_PORT, DEFAULT_UDP_PORT};
use phone_key_windows::server::{detect_host_name, Access, PairPrompt, PhoneKeyServer, ServerOptions};
use phone_key_windows::tray;
use std::io::{self, Read, Write};
use std::net::{IpAddr, Ipv4Addr};
use std::sync::Arc;
use std::time::Duration;

fn run_headless_test(args: &[String]) -> Result<(), String> {
    let mut bind_ip: IpAddr = IpAddr::V4(Ipv4Addr::LOCALHOST);
    let mut tcp_port: u16 = DEFAULT_TCP_PORT;
    let mut udp_port: u16 = DEFAULT_UDP_PORT;
    let mut pairing_open = false;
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
            "--pair" => {
                pairing_open = true;
                i += 1;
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

    let options = ServerOptions {
        bind_ip,
        host_name,
        ..ServerOptions::production(tcp_port, udp_port)
    };
    // Nothing is persisted and input goes to a mock, so this mode can confirm codes by itself.
    let access = Access {
        identity: Identity::ephemeral()?,
        devices: PairedDevices::in_memory(),
        confirm_pairing: Arc::new(|prompt: &PairPrompt| {
            println!(
                "{}",
                serde_json::json!({"pairing_code": prompt.code, "device_name": prompt.device_name})
            );
            true
        }),
    };

    let mut server = PhoneKeyServer::start(
        options,
        access,
        MockInputBackend::new(),
        Arc::new(|| {}),
    )
    .map_err(|e| format!("Failed starting headless test server: {}", e))?;

    if pairing_open {
        server.open_pairing(Duration::from_secs(3600));
    }

    let ready_json = serde_json::json!({
        "ready": true,
        "bind": bind_ip.to_string(),
        "tcp_port": server.tcp_addr().port(),
        "udp_port": server.udp_addr().port(),
        "host_name": server.host_name(),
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
