// SPDX-License-Identifier: MPL-2.0
use opensaab_kline_startup::{
    framing::{Decoder, Frame},
    Link,
};
use std::{
    fs,
    io::{BufRead, BufReader, Read, Write},
    net::TcpStream,
    time::{Duration, Instant},
};
struct Bridge {
    socket: BufReader<TcpStream>,
    failed: bool,
    cancelled: bool,
    until: Instant,
    origin: &'static str,
}
impl Bridge {
    fn line(&mut self, s: &str) -> Result<String, String> {
        self.socket
            .get_mut()
            .write_all(format!("{s}\n").as_bytes())
            .map_err(|_| "bridge_write")?;
        let mut line = String::new();
        let n = self
            .socket
            .by_ref()
            .take(32776)
            .read_line(&mut line)
            .map_err(|_| "bridge_read")?;
        if n == 0 || n >= 32776 || !line.ends_with('\n') {
            return Err("bridge_line".into());
        }
        if line.trim() == "ERROR cancelled" {
            self.cancelled = true;
            return Err("cancelled".into());
        }
        Ok(line.trim().into())
    }
}
fn hex(b: &[u8]) -> String {
    b.iter().map(|v| format!("{v:02X}")).collect()
}
fn unhex(s: &str) -> Result<Vec<u8>, String> {
    if s.len() % 2 != 0 || s.len() > 32768 || !s.is_ascii() {
        return Err("bridge_hex".into());
    }
    (0..s.len())
        .step_by(2)
        .map(|i| u8::from_str_radix(&s[i..i + 2], 16).map_err(|_| "bridge_hex".into()))
        .collect()
}
impl Link for Bridge {
    fn origin(&self) -> &'static str {
        self.origin
    }
    fn stage(&mut self, s: &str) {
        println!("STAGE {s}");
    }
    fn cancelled(&self) -> bool {
        self.cancelled
    }
    fn exchange(&mut self, f: Frame) -> Result<Frame, String> {
        let cleanup = f.opcode == 5 || f.opcode == 32;
        if self.failed || (!cleanup && Instant::now() >= self.until) {
            return Err("stream_unavailable".into());
        }
        let result = (|| {
            if self.line(&format!("TX {}", hex(&f.encode().map_err(|_| "encode")?)))? != "TXOK" {
                return Err("usb_write".into());
            }
            let until = Instant::now() + Duration::from_secs(3);
            let mut decoder = Decoder::default();
            while Instant::now() < until {
                let s = self.line("READ")?;
                if s == "EMPTY" {
                    continue;
                }
                let b = unhex(s.strip_prefix("RX ").ok_or("bridge_reply")?)?;
                let mut frames = Vec::new();
                decoder
                    .feed(&b, |x| frames.push(x))
                    .map_err(|_| "frame_checksum_or_length")?;
                if frames.is_empty() {
                    continue;
                }
                decoder.finish().map_err(|_| "partial_extra_frame")?;
                if frames.len() != 1 || frames[0].opcode != f.opcode {
                    return Err("frame_correlation".into());
                }
                return Ok(frames.remove(0));
            }
            Err("adapter_timeout".into())
        })();
        if result.is_err() {
            self.failed = true;
        }
        result
    }
}
fn main() {
    let a: Vec<String> = std::env::args().collect();
    if a.len() == 2 && a[1] == "--print-allowlist" {
        println!("{}", opensaab_kline_startup::gate());
        return;
    }
    if a.len() != 4 {
        std::process::exit(2);
    }
    let port: u16 = a[1].parse().expect("port");
    let token = &a[2];
    let socket = TcpStream::connect(("127.0.0.1", port)).expect("local bridge");
    socket
        .set_read_timeout(Some(Duration::from_secs(2)))
        .unwrap();
    socket
        .set_write_timeout(Some(Duration::from_secs(2)))
        .unwrap();
    let mut bridge = Bridge {
        socket: BufReader::new(socket),
        failed: false,
        cancelled: false,
        until: Instant::now() + Duration::from_secs(30),
        origin: "physical",
    };
    let mut result = match bridge.line(&format!("HELLO {token}")) {
        Ok(s) if s == "READY kline-vin" => opensaab_kline_startup::run(&mut bridge),
        Ok(s) if s == "READY kline-vin replay" => {
            bridge.origin = "replay";
            opensaab_kline_startup::run(&mut bridge)
        }
        _ => {
            serde_json::json!({"status":"failed","reason":"bridge_authentication","origin":"physical"})
        }
    };
    let closed = bridge.line("QUIT").map(|s| s == "CLOSED").unwrap_or(false);
    result["usb_closed"] = serde_json::json!(closed);
    if !closed && result["status"] == "vin_received" {
        result["status"] = serde_json::json!("vin_received_cleanup_failed");
    }
    fs::write(&a[3], serde_json::to_vec_pretty(&result).unwrap()).expect("save result");
    println!("FINISH {}", result["status"]);
}
