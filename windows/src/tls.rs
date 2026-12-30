//! Encrypted TCP stream that can be read and written from two threads.
//!
//! The session reader blocks on the raw socket *without* holding the TLS lock, so the writer
//! thread can send at any time and neither side has to wake up periodically to check for work.

use rustls::{ServerConfig, ServerConnection};
use std::io::{self, ErrorKind, Read, Write};
use std::net::TcpStream;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

const NET_BUFFER_LEN: usize = 8 * 1024;

/// Performs the TLS 1.3 server handshake, giving up at `deadline`.
pub fn accept(
    sock: TcpStream,
    config: Arc<ServerConfig>,
    deadline: Instant,
) -> io::Result<(TlsReader, TlsWriter)> {
    let mut conn = ServerConnection::new(config).map_err(invalid)?;
    let mut sock_ref = &sock;
    while conn.is_handshaking() {
        while conn.wants_write() {
            conn.write_tls(&mut sock_ref)?;
        }
        if !conn.is_handshaking() {
            break;
        }
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining.is_zero() {
            return Err(ErrorKind::TimedOut.into());
        }
        sock.set_read_timeout(Some(remaining.max(Duration::from_millis(1))))?;
        if conn.read_tls(&mut sock_ref)? == 0 {
            return Err(ErrorKind::UnexpectedEof.into());
        }
        if let Err(e) = conn.process_new_packets() {
            // Tell the peer why before giving up.
            let _ = conn.write_tls(&mut sock_ref);
            return Err(invalid(e));
        }
    }
    while conn.wants_write() {
        conn.write_tls(&mut sock_ref)?;
    }

    let conn = Arc::new(Mutex::new(conn));
    let writer = TlsWriter {
        sock: sock.try_clone()?,
        conn: Arc::clone(&conn),
    };
    let reader = TlsReader {
        sock,
        conn,
        net: vec![0u8; NET_BUFFER_LEN],
        start: 0,
        end: 0,
        deadline: Some(deadline),
    };
    Ok((reader, writer))
}

pub struct TlsReader {
    sock: TcpStream,
    conn: Arc<Mutex<ServerConnection>>,
    net: Vec<u8>,
    start: usize,
    end: usize,
    deadline: Option<Instant>,
}

impl TlsReader {
    /// Reads fail once `deadline` has passed, no matter how slowly bytes trickle in. Starts out as
    /// the handshake deadline and is lifted once the peer has authenticated.
    pub fn set_deadline(&mut self, deadline: Option<Instant>) {
        self.deadline = deadline;
    }

    pub fn set_read_timeout(&self, timeout: Duration) -> io::Result<()> {
        self.sock.set_read_timeout(Some(timeout))
    }
}

impl Read for TlsReader {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        loop {
            {
                let mut conn = lock(&self.conn);
                loop {
                    match conn.reader().read(buf) {
                        Ok(n) => return Ok(n),
                        Err(e) if e.kind() == ErrorKind::WouldBlock => {}
                        // The peer closed without a TLS close notification.
                        Err(e) if e.kind() == ErrorKind::UnexpectedEof => return Ok(0),
                        Err(e) => return Err(e),
                    }
                    if self.start == self.end {
                        break;
                    }
                    let mut pending = &self.net[self.start..self.end];
                    let used = conn.read_tls(&mut pending)?;
                    self.start += used;
                    conn.process_new_packets().map_err(invalid)?;
                    // Key updates and alerts may require an answer.
                    while conn.wants_write() {
                        conn.write_tls(&mut &self.sock)?;
                    }
                }
            }
            if self.deadline.is_some_and(|dl| Instant::now() >= dl) {
                return Err(ErrorKind::TimedOut.into());
            }
            let n = (&self.sock).read(&mut self.net)?;
            if n == 0 {
                return Ok(0);
            }
            self.start = 0;
            self.end = n;
        }
    }
}

pub struct TlsWriter {
    sock: TcpStream,
    conn: Arc<Mutex<ServerConnection>>,
}

impl Write for TlsWriter {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        let mut conn = lock(&self.conn);
        let n = conn.writer().write(buf)?;
        while conn.wants_write() {
            conn.write_tls(&mut &self.sock)?;
        }
        Ok(n)
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

fn lock(conn: &Mutex<ServerConnection>) -> MutexGuard<'_, ServerConnection> {
    conn.lock().unwrap_or_else(|e| e.into_inner())
}

fn invalid(e: rustls::Error) -> io::Error {
    io::Error::new(ErrorKind::InvalidData, e)
}
