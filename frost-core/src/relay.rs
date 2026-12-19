//! Minimal, untrusted message relay for Route G.
//!
//! Newline-delimited JSON over TCP. The relay is deliberately dumb:
//! - it stores an append-only log per room and fans messages out to the room;
//! - it never sees the room passphrase (only a derived room id);
//! - it never sees plaintext DKG shares (they are encrypted per recipient);
//! - it attributes `from` from the connection, so a client cannot spoof it;
//! - it forwards the sender's Ed25519 `identity`/`sig` envelope fields but does
//!   **not** verify them: it holds no roster and no keys. Every *client* must
//!   verify the envelope and the roster binding itself;
//! - it refuses a second live connection for a participant slot in the same
//!   room, so one slot cannot be silently shadowed (liveness only — this is not
//!   an authentication mechanism).
//!
//! It is not a consensus component and holds no funds.

use std::collections::HashMap;
use std::io::{BufRead, BufReader, Write};
use std::net::{SocketAddr, TcpListener, TcpStream};
use std::sync::mpsc::Sender;
use std::sync::{Arc, Mutex};

struct Room {
    last: u64,
    messages: Vec<String>,
    senders: Vec<(u16, Sender<String>)>,
}

type Rooms = Arc<Mutex<HashMap<String, Room>>>;

pub struct RelayServer {
    listener: TcpListener,
    rooms: Rooms,
}

impl RelayServer {
    pub fn bind(addr: &str) -> std::io::Result<Self> {
        let listener = TcpListener::bind(addr)?;
        Ok(RelayServer {
            listener,
            rooms: Arc::new(Mutex::new(HashMap::new())),
        })
    }

    pub fn local_addr(&self) -> std::io::Result<SocketAddr> {
        self.listener.local_addr()
    }

    /// Accept connections forever (one thread per connection).
    pub fn run(self) {
        for stream in self.listener.incoming() {
            match stream {
                Ok(stream) => {
                    let rooms = self.rooms.clone();
                    std::thread::spawn(move || {
                        let _ = handle(stream, rooms);
                    });
                }
                Err(_) => continue,
            }
        }
    }
}

/// Convenience entry point for the `zkf-relay` binary.
pub fn serve(addr: &str) -> std::io::Result<()> {
    let server = RelayServer::bind(addr)?;
    println!("zkf-relay listening on {}", server.local_addr()?);
    server.run();
    Ok(())
}

fn handle(stream: TcpStream, rooms: Rooms) -> std::io::Result<()> {
    stream.set_nodelay(true).ok();
    let mut reader = BufReader::new(stream.try_clone()?);
    let mut line = String::new();
    if reader.read_line(&mut line)? == 0 {
        return Ok(());
    }
    let join: serde_json::Value = match serde_json::from_str(&line) {
        Ok(v) => v,
        Err(_) => return Ok(()),
    };
    if join["op"].as_str() != Some("join") {
        return Ok(());
    }
    let room_name = join["room"].as_str().unwrap_or("").to_string();
    let participant = join["participant"].as_u64().unwrap_or(0) as u16;
    if room_name.is_empty() || room_name.len() > 128 || participant == 0 || participant > 8 {
        return Ok(());
    }

    let (tx, rx) = std::sync::mpsc::channel::<String>();
    {
        let mut guard = rooms.lock().unwrap();
        let room = guard.entry(room_name.clone()).or_insert_with(|| Room {
            last: 0,
            messages: Vec::new(),
            senders: Vec::new(),
        });
        if room.senders.iter().any(|(p, _)| *p == participant) {
            // One live connection per slot. This is a liveness/anti-shadowing
            // measure, not authentication: a client may still be hostile.
            let mut w = &stream;
            let _ = writeln!(
                w,
                "{}",
                serde_json::json!({
                    "op": "error",
                    "reason": format!("participant slot {participant} is already connected to this room"),
                })
            );
            return Ok(());
        }
        let _ = tx.send(serde_json::json!({ "op": "hello", "last": room.last }).to_string());
        for m in &room.messages {
            let _ = tx.send(m.clone());
        }
        room.senders.push((participant, tx));
    }

    let writer_stream = stream.try_clone()?;
    let writer = std::thread::spawn(move || {
        let mut w = writer_stream;
        for line in rx {
            if writeln!(w, "{line}").is_err() {
                break;
            }
        }
    });

    loop {
        line.clear();
        let n = reader.read_line(&mut line).unwrap_or(0);
        if n == 0 {
            break;
        }
        let Ok(v) = serde_json::from_str::<serde_json::Value>(&line) else {
            continue;
        };
        if v["op"].as_str() != Some("send") {
            continue;
        }
        let kind = v["kind"].as_str().unwrap_or("").to_string();
        let payload = v["payload"].as_str().unwrap_or("").to_string();
        if kind.is_empty() || kind.len() > 32 || payload.len() > 1 << 20 {
            continue;
        }
        let to = v["to"].as_u64().map(|x| x as u16);
        let id = v["id"].as_str().map(|s| s.to_string());
        if id.as_ref().map(|s| s.len() > 64).unwrap_or(false) {
            continue;
        }

        // Forwarded, never trusted: a hex Ed25519 public key and its 64-byte
        // signature. Malformed envelopes are dropped rather than relayed.
        let is_hex = |s: &str| s.bytes().all(|b| b.is_ascii_hexdigit());
        let identity = v["identity"].as_str().map(|s| s.to_string());
        let sig = v["sig"].as_str().map(|s| s.to_string());
        match (&identity, &sig) {
            (None, None) => {}
            (Some(i), Some(s)) if i.len() == 64 && is_hex(i) && s.len() == 128 && is_hex(s) => {}
            _ => continue,
        }

        let mut guard = rooms.lock().unwrap();
        let Some(room) = guard.get_mut(&room_name) else {
            break;
        };
        room.last += 1;
        let msg = serde_json::json!({
            "op": "msg",
            "seq": room.last,
            "from": participant,
            "kind": kind,
            "to": to,
            "id": id,
            "payload": payload,
            "identity": identity,
            "sig": sig,
        })
        .to_string();
        room.messages.push(msg.clone());
        if room.messages.len() > 100_000 {
            room.messages.drain(..10_000);
        }
        room.senders.retain(|(_, s)| s.send(msg.clone()).is_ok());
    }

    if let Some(room) = rooms.lock().unwrap().get_mut(&room_name) {
        room.senders.retain(|(p, _)| *p != participant);
    }
    let _ = writer.join();
    Ok(())
}
