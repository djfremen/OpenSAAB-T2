// SPDX-License-Identifier: MPL-2.0
//! Offline interactive frontend protocol shared by Android and headless operators.
//! The frontend displays guest VRAM and submits real encoder keys. It does not
//! synthesize menus or diagnostic results. One atomic mailbox, one producer.
use crate::{artifacts, bus::Tech2Bus, recovery};
use m68k::CpuCore;
use std::{
    fs, io,
    path::Path,
    time::{Duration, Instant},
};

pub enum Poll {
    Continue,
    Paused,
    Stop,
}
#[derive(Debug, PartialEq)]
enum Command {
    Enter,
    Key(u8),
    Stop,
}
fn parse(text: &str) -> io::Result<Command> {
    let text = text.trim();
    match text {
        "enter" => Ok(Command::Enter),
        "stop" => Ok(Command::Stop),
        _ => text
            .strip_prefix("0x")
            .and_then(|s| u8::from_str_radix(s, 16).ok())
            .filter(|n| *n <= 31)
            .map(Command::Key)
            .ok_or_else(|| {
                io::Error::new(
                    io::ErrorKind::InvalidData,
                    "expected enter, stop, or one 0x00..0x1f encoder code",
                )
            }),
    }
}

// Arrow navigation cannot enter an operation. Capture immediately before an
// action instead of copying the entire guest/card for every highlighted row.
fn needs_checkpoint(command: &Command) -> bool {
    !matches!(
        command,
        Command::Stop | Command::Key(crate::bus::KEY_UP | crate::bus::KEY_DOWN)
    )
}

pub struct Session<'a> {
    dir: &'a Path,
    live: bool,
    started: Instant,
    next: Instant,
    next_frame: Instant,
    next_limits: Instant,
    screen: String,
    menu_state: String,
    input_sequence: u64,
    frame: artifacts::LiveFrame,
    checkpoint: Option<recovery::Checkpoint>,
    waiting: Option<Instant>,
    connection_wait: Option<Instant>,
}
impl<'a> Session<'a> {
    pub fn new(dir: &'a Path, live: bool) -> Self {
        Self {
            dir,
            live,
            started: Instant::now(),
            next: Instant::now(),
            next_frame: Instant::now(),
            next_limits: Instant::now(),
            screen: String::new(),
            menu_state: String::new(),
            input_sequence: 0,
            frame: artifacts::LiveFrame::default(),
            checkpoint: None,
            waiting: None,
            connection_wait: None,
        }
    }
    pub fn poll(&mut self, cpu: &mut CpuCore, bus: &mut Tech2Bus) -> io::Result<Poll> {
        let now = Instant::now();
        if now.duration_since(self.started) >= Duration::from_secs(1800) {
            println!("SESSION: 30-minute deadline reached; restart to continue");
            return Ok(Poll::Stop);
        }
        if now < self.next {
            return Ok(if self.waiting.is_some() {
                Poll::Paused
            } else {
                Poll::Continue
            });
        }
        self.next = now + Duration::from_millis(10);
        if now >= self.next_limits {
            self.next_limits = now + Duration::from_secs(1);
            // Trace owns bounded rotation (32 MiB segments, four files). The
            // old 16 MiB session limit stopped live collection before its first
            // rotation. Keep the guard only for the non-rotating console log.
            for name in ["tech2.log"] {
                if fs::metadata(self.dir.join(name)).is_ok_and(|m| m.len() > 16 * 1024 * 1024) {
                    println!("SESSION: Log size limit reached; restart to continue");
                    return Ok(Poll::Stop);
                }
            }
        }
        // Input is polled independently from rendering and log housekeeping.
        if now >= self.next_frame {
            self.next_frame = now + Duration::from_millis(if bus.pending_candi.is_some() && !bus.demand_boot_complete { 150 } else { 33 });
            // Publish by rename so a reader never sees a partially written PPM.
            self.frame.publish(bus, self.dir)?;
            let status=bus.connection_snapshot(self.live);
            fs::write(self.dir.join("connection-status.json.tmp"),serde_json::to_vec_pretty(&status)?)?;
            fs::rename(self.dir.join("connection-status.json.tmp"),self.dir.join("connection-status.json"))?;
            if let Some(display)=&bus.firmware_display {
                fs::write(self.dir.join("host-display.json.tmp"),serde_json::to_vec_pretty(&display.snapshot())?)?;
                fs::rename(self.dir.join("host-display.json.tmp"),self.dir.join("host-display.json"))?;
            }
            let screen = bus.screen_text();
            let (columns, rows) = bus.lcd.text_dimensions();
            let fy = bus.lcd.fy.max(1) as usize;
            // Read the guest's XOR graphics bar directly, before image scaling.
            // A border or a few glyph pixels do not establish a selected row.
            let highlighted: Vec<usize> = if bus.lcd.overlay_mode & 3 == 1 && bus.lcd.display_mode & 0x30 != 0 {
                (0..rows).filter(|row| {
                    let solid = (row*fy..((row+1)*fy).min(240)).filter(|y| {
                        let count = (0..40).map(|x| bus.lcd.vram[(bus.lcd.sad2+y*bus.lcd.ap+x)%bus.lcd.vram.len()].count_ones()).sum::<u32>();
                        count >= 240
                    }).count();
                    solid >= fy.div_ceil(2)
                }).collect()
            } else { Vec::new() };
            let mut menu = tech2_emu::native_menu::inspect(&screen, &highlighted, columns, fy);
            menu["key_encoders"] = serde_json::json!(tech2_emu::native_menu::KEYS);
            menu["input_sequence"] = serde_json::json!(self.input_sequence);
            menu["input_idle"] = serde_json::json!(bus.key_queue.is_empty() && bus.key_active.is_none());
            let encoded = menu.to_string();
            if encoded != self.menu_state {
                fs::write(self.dir.join("native-menu.json.tmp"), &encoded)?;
                fs::rename(self.dir.join("native-menu.json.tmp"), self.dir.join("native-menu.json"))?;
                self.menu_state = encoded;
            }

            if screen != self.screen {
                fs::write(self.dir.join("screen.txt.tmp"), &screen)?;
                fs::rename(self.dir.join("screen.txt.tmp"), self.dir.join("screen.txt"))?;
                println!(
                    "LCD: {}",
                    screen.split_whitespace().collect::<Vec<_>>().join(" ")
                );
                self.screen = screen;
            }
            if self.waiting.is_none() {
                if let Some(reason) = recovery::automatic_reason(bus, self.live) {
                    let checking = self.screen.to_ascii_lowercase().contains("checking") && self.screen.to_ascii_lowercase().contains("working");
                    let demand = bus.pending_candi.is_some() || bus.demand_boot_complete;
                    let give_connection_time = checking && demand && (bus.demand_guest_init.is_some() || now.duration_since(*self.connection_wait.get_or_insert(now)) < Duration::from_secs(30));
                    if !give_connection_time {
                        println!("SESSION: {reason} Returning to previous menu in 5 seconds.");
                        self.waiting = Some(now);
                    }
                }
            }
        }
        let path = self.dir.join("interactive-key.txt");
        let command = match fs::metadata(&path) {
            Ok(meta) => {
                if meta.len() > 32 {
                    return Err(io::Error::new(
                        io::ErrorKind::InvalidData,
                        "key mailbox exceeds 32 bytes",
                    ));
                }
                let text = fs::read_to_string(&path)?;
                let command = parse(&text)?;
                // Preserve the mailbox until the prior down/up pair is consumed.
                // STOP and paused recovery must remain responsive regardless of guest state.
                if command != Command::Stop
                    && self.waiting.is_none()
                    && (!bus.key_queue.is_empty() || bus.key_active.is_some())
                {
                    return Ok(Poll::Continue);
                }
                fs::remove_file(path)?;
                Some(command)
            }
            Err(e) if e.kind() == io::ErrorKind::NotFound => None,
            Err(e) => return Err(e),
        };
        if command == Some(Command::Stop) {
            return Ok(Poll::Stop);
        }
        if let Some(started) = self.waiting {
            if command == Some(Command::Key(crate::bus::KEY_EXIT))
                || now.duration_since(started) >= Duration::from_secs(5)
            {
                if let Some(saved) = self.checkpoint.take() {
                    saved.restore(cpu, bus);
                    self.waiting = None;
                    self.connection_wait = None;
                    self.screen.clear();
                    println!("SESSION: Operation cancelled; restored previous guest menu (offline recovery)");
                } else {
                    println!("SESSION: No prior menu checkpoint; restart required");
                    return Ok(Poll::Stop);
                }
            }
            return Ok(Poll::Paused);
        }
        if let Some(command) = command {
            self.input_sequence += 1;
            if !self.live && needs_checkpoint(&command) && recovery::can_checkpoint(bus) {
                self.checkpoint =
                    Some(recovery::Checkpoint::capture(cpu, bus).map_err(io::Error::other)?);
            }
            let code = match command {
                Command::Enter if bus.guest_splash_reached() => crate::bus::KEY_ENTER_DEFAULT,
                Command::Enter => crate::bus::KEY_SELECT,
                Command::Key(code) => code,
                Command::Stop => unreachable!(),
            };
            println!(
                "KEYPAD: encoder={code:#04x} source=interactive-frontend wall_ms={}",
                std::time::SystemTime::now()
                    .duration_since(std::time::UNIX_EPOCH)
                    .unwrap_or_default()
                    .as_millis()
            );
            bus.trace_event("native_operator_key", &format!("encoder={code:#04x}"));
            if code == crate::bus::KEY_EXIT {
                bus.exit_key();
            } else {
                bus.press_key(code);
            }
        }
        Ok(Poll::Continue)
    }

    /// In offline interactive mode only (never when live or when CANdi is attached/pending),
    /// if the guest hits a firmware assertion halt (e.g. `evdtc.c:912` after offline comms
    /// timeouts) and a pre-operation menu checkpoint exists, restore the prior menu cleanly
    /// instead of crashing the offline session.
    pub fn try_recover_offline_assertion(
        &mut self,
        cpu: &mut CpuCore,
        bus: &mut Tech2Bus,
        pc: u32,
    ) -> bool {
        if self.live
            || bus.candi_link.is_some()
            || bus.pending_candi.is_some()
            || !bus.at_assertion_halt(pc)
        {
            return false;
        }
        let Some(saved) = self.checkpoint.take() else {
            return false;
        };
        let detail = bus
            .failure_reason
            .take()
            .unwrap_or_else(|| format!("guest assertion at {pc:#010x}"));
        println!(
            "SESSION: Offline vehicle operation unavailable ({detail}). Restored previous guest menu (offline recovery)."
        );
        saved.restore(cpu, bus);
        self.waiting = None;
        self.connection_wait = None;
        self.screen.clear();
        self.next_frame = Instant::now();
        self.next = Instant::now();
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rotating_trace_does_not_stop_live_session_but_unbounded_log_still_does() {
        let dir = std::env::temp_dir().join(format!("opensaab-log-limit-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        fs::File::create(dir.join("trace.jsonl")).unwrap().set_len(17 * 1024 * 1024).unwrap();
        let mut bus = Tech2Bus::new(vec![0; 0x40000], vec![], crate::bus::ExecutionMode::Fidelity);
        let mut cpu = CpuCore::new();
        let mut session = Session::new(&dir, true);
        session.next_frame = Instant::now() + Duration::from_secs(10);
        assert!(matches!(session.poll(&mut cpu, &mut bus).unwrap(), Poll::Continue));
        fs::File::create(dir.join("tech2.log")).unwrap().set_len(17 * 1024 * 1024).unwrap();
        session.next = Instant::now();
        session.next_limits = Instant::now();
        assert!(matches!(session.poll(&mut cpu, &mut bus).unwrap(), Poll::Stop));
        fs::remove_dir_all(dir).unwrap();
    }
    #[test]
    fn busy_guest_keeps_mailbox_and_stop_bypasses_backpressure() {
        let dir = std::env::temp_dir().join(format!("opensaab-input-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let mailbox = dir.join("interactive-key.txt");
        let mut bus = Tech2Bus::new(
            vec![0; 0x40000],
            vec![],
            crate::bus::ExecutionMode::Fidelity,
        );
        let mut cpu = CpuCore::new();
        bus.press_key(crate::bus::KEY_DOWN);
        let depth = bus.key_queue.len();
        let mut session = Session::new(&dir, false);
        session.next_frame = Instant::now() + Duration::from_secs(10);
        session.next_limits = session.next_frame;
        fs::write(&mailbox, "0x09\n").unwrap();
        assert!(matches!(
            session.poll(&mut cpu, &mut bus).unwrap(),
            Poll::Continue
        ));
        assert!(mailbox.exists());
        assert_eq!(bus.key_queue.len(), depth);
        fs::write(&mailbox, "stop\n").unwrap();
        session.next = Instant::now();
        assert!(matches!(
            session.poll(&mut cpu, &mut bus).unwrap(),
            Poll::Stop
        ));
        assert!(!mailbox.exists());
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn navigation_does_not_replace_recovery_but_actions_do() {
        for code in 0..32 {
            assert_eq!(
                needs_checkpoint(&Command::Key(code)),
                code != crate::bus::KEY_UP && code != crate::bus::KEY_DOWN
            );
        }
        assert!(needs_checkpoint(&Command::Enter));
        assert!(!needs_checkpoint(&Command::Stop));
    }
    #[test]
    fn mailbox_rejects_multiple_keys_and_invalid_encoder_values() {
        assert_eq!(parse("enter\n").unwrap(), Command::Enter);
        assert_eq!(parse("0x1f").unwrap(), Command::Key(31));
        assert_eq!(parse("stop").unwrap(), Command::Stop);
        for text in ["0x20", "0xff", "0x10\n0x01", "", "shell", "16"] {
            assert!(parse(text).is_err(), "{text:?}");
        }
    }

    #[test]
    fn offline_assertion_with_checkpoint_recovers_while_live_or_uncheckpointed_fails_closed() {
        let dir = std::env::temp_dir().join(format!("opensaab-assert-rec-{}", std::process::id()));
        fs::create_dir_all(&dir).unwrap();
        let epilogue = [0x60, 0xfe, 0x4f, 0xef, 0x00, 0x20];
        let mut bus = Tech2Bus::new(vec![0; 0x40000], vec![], crate::bus::ExecutionMode::Fidelity);
        bus.flash[0x10cbe..0x10cc4].copy_from_slice(&epilogue);
        let mut cpu = CpuCore::new();
        cpu.pc = 0x1234;
        let checkpoint = recovery::Checkpoint::capture(&cpu, &bus).unwrap();

        // 1) Offline interactive with checkpoint: recovers cleanly to prior PC and increments counter.
        let mut offline = Session::new(&dir, false);
        offline.checkpoint = Some(checkpoint);
        cpu.pc = 0x10cbe;
        bus.failure_reason = Some("guest assertion at 0x00010cbe: evdtc.c | 912 | 1".into());
        assert!(offline.try_recover_offline_assertion(&mut cpu, &mut bus, 0x10cbe));
        assert_eq!(cpu.pc, 0x1234);
        assert!(bus.failure_reason.is_none());
        assert_eq!(bus.host_cancelled_operations, 1);

        // 2) Offline interactive WITHOUT checkpoint: fails closed.
        cpu.pc = 0x10cbe;
        bus.failure_reason = Some("guest assertion at 0x00010cbe: evdtc.c | 912 | 1".into());
        assert!(!offline.try_recover_offline_assertion(&mut cpu, &mut bus, 0x10cbe));
        assert!(bus.failure_reason.is_some());

        // 3) Live session WITH checkpoint: MUST fail closed (never hide vehicle faults).
        let mut live = Session::new(&dir, true);
        bus.failure_reason = None;
        cpu.pc = 0x1234;
        live.checkpoint = Some(recovery::Checkpoint::capture(&cpu, &bus).unwrap());
        cpu.pc = 0x10cbe;
        bus.failure_reason = Some("guest assertion at 0x00010cbe: evdtc.c | 912 | 1".into());
        assert!(!live.try_recover_offline_assertion(&mut cpu, &mut bus, 0x10cbe));
        assert!(bus.failure_reason.is_some());

        // 4) Non-assertion fault PC even offline with checkpoint: MUST fail closed.
        offline.checkpoint = Some(recovery::Checkpoint::capture(&cpu, &bus).unwrap());
        assert!(!offline.try_recover_offline_assertion(&mut cpu, &mut bus, 0x0404));

        fs::remove_dir_all(dir).unwrap();
    }
}
