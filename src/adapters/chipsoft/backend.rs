// SPDX-License-Identifier: MPL-2.0
//! Original CANdi requests over Android-owned Chipsoft USB. No ECU client here.
use crate::{
    adapters::common::policy::{check_programming, CommandGate, Profile},
    adapters::common::usb::SocketUsb,
    can_adapter::{Backend, CompletionSource, Event},
    candi_cpu::{CanFrame, CanTransmission},
    chipsoft_channel::{command, decode_read, words, Client, PROTOCOLS},
};
use std::{
    fs::OpenOptions,
    io::{BufReader, Write},
    net::TcpStream,
    path::Path,
    sync::{
        atomic::{AtomicBool, Ordering},
        mpsc::{self, Receiver, SyncSender},
        Arc,
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};
// Captured only after original Service > Check Ignition Key Status. This is
// a diagnostic DeviceControl request, not a general read-service allowance.
#[derive(Default)]
struct KeyStatusGate {
    enabled: bool,
    sent: u8,
}
impl KeyStatusGate {
    fn allowed(&mut self, controller: usize, tx: &CanTransmission) -> bool {
        if !self.enabled
            || self.sent >= 3
            || controller != 2
            || tx.frame.id != 0x241
            || tx.frame.data != [3, 0xae, 3, 2, 0, 0, 0, 0]
            || crate::can_adapter::electrical_route(controller, tx).is_err()
        {
            return false;
        }
        self.sent += 1;
        true
    }
}
const CHIPSOFT_RX_FLAG_TX_ECHO: u32 = 0x0001;
const CHIPSOFT_RX_FLAG_START_OF_MESSAGE: u32 = 0x0002;
const CHIPSOFT_RX_FLAG_RX_BREAK: u32 = 0x0004;
const CHIPSOFT_RX_FLAG_TX_INDICATION: u32 = 0x0008;
const CHIPSOFT_RX_FLAG_CAN_29BIT: u32 = 0x0100;
const CHIPSOFT_RX_FLAG_SW_CAN_HV_TX_BIT: u32 = 0x0400;
const CHIPSOFT_RX_FLAG_SW_CAN_HV_RX: u32 = 0x0001_0000;
const CHIPSOFT_RX_FLAG_SW_CAN_HS_RX: u32 = 0x0002_0000;
const CHIPSOFT_RX_FLAG_SW_CAN_NS_RX: u32 = 0x0004_0000;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum ChipsoftRxAction {
    Deliver { extended: bool },
    Ignore(&'static str),
}

fn classify_chipsoft_rx(protocol: u32, flags: u32) -> Result<ChipsoftRxAction, String> {
    if flags & (CHIPSOFT_RX_FLAG_TX_ECHO | CHIPSOFT_RX_FLAG_TX_INDICATION) != 0 {
        return Ok(ChipsoftRxAction::Ignore("tx_echo_or_indication"));
    }
    if flags & (CHIPSOFT_RX_FLAG_START_OF_MESSAGE | CHIPSOFT_RX_FLAG_RX_BREAK) != 0 {
        return Ok(ChipsoftRxAction::Ignore("bus_status_flag"));
    }
    let allowed = CHIPSOFT_RX_FLAG_CAN_29BIT
        | if protocol == 0x8008 {
            CHIPSOFT_RX_FLAG_SW_CAN_HV_RX
                | CHIPSOFT_RX_FLAG_SW_CAN_HS_RX
                | CHIPSOFT_RX_FLAG_SW_CAN_NS_RX
                | CHIPSOFT_RX_FLAG_SW_CAN_HV_TX_BIT
        } else {
            0
        };
    if flags & !allowed != 0 {
        return Err(format!("Unverified Chipsoft RX flags {flags:08X}"));
    }
    Ok(ChipsoftRxAction::Deliver {
        extended: flags & CHIPSOFT_RX_FLAG_CAN_29BIT != 0,
    })
}

pub struct Bridge {
    input: Option<SyncSender<(usize, CanTransmission)>>,
    output: Receiver<Event>,
    errors: Receiver<String>,
    stop: Arc<AtomicBool>,
    worker: Option<JoinHandle<()>>,
    confirmations: u64,
    gate: CommandGate,
    full_native: bool,
    key_status: KeyStatusGate,
    profile: Profile,
    policy: Option<Arc<std::sync::Mutex<crate::seatbelt::Policy>>>,
}
// Interactive firmware must be allowed to wait for the operator. These total
// budgets belong to bounded research profiles, not an in-progress module Add.
fn session_budget_error(
    full_native: bool,
    elapsed: Duration,
    received: u64,
) -> Option<&'static str> {
    if full_native {
        None
    } else if elapsed > Duration::from_secs(300) {
        Some("Chipsoft native session expired")
    } else if received > 400000 {
        Some("Chipsoft receive budget exceeded")
    } else {
        None
    }
}
impl Bridge {
    pub fn start(
        token: &str,
        directory: &Path,
        symbol_only: bool,
        seeds: bool,
        audible: bool,
    ) -> Result<Self, String> {
        let full_native = match std::env::var("TECH2_CHIPSOFT_FULL_NATIVE") {
            Err(std::env::VarError::NotPresent) => false,
            Ok(v) if v == "0" => false,
            Ok(v) if v == "1" => true,
            _ => return Err("TECH2_CHIPSOFT_FULL_NATIVE must be 0 or 1".into()),
        };
        let key_status = match std::env::var("TECH2_CHIPSOFT_KEY_STATUS") {
            Err(std::env::VarError::NotPresent) => false,
            Ok(v) if v == "0" => false,
            Ok(v) if v == "1" => true,
            _ => return Err("TECH2_CHIPSOFT_KEY_STATUS must be 0 or 1".into()),
        };
        if (symbol_only as u8 + seeds as u8 + audible as u8 + key_status as u8 + full_native as u8)
            > 1
        {
            return Err("Seed collection cannot combine with a write mode".into());
        }
        let policy = if audible {
            Some(Arc::new(std::sync::Mutex::new(
                crate::seatbelt::Policy::load_audible(
                    &directory
                        .parent()
                        .ok_or("Missing app files directory")?
                        .join("chipsoft-audible-authority.json"),
                )?,
            )))
        } else if symbol_only {
            Some(Arc::new(std::sync::Mutex::new(
                crate::seatbelt::Policy::load(
                    &directory
                        .parent()
                        .ok_or("Missing app files directory")?
                        .join("chipsoft-symbol-authority.json"),
                )?,
            )))
        } else {
            None
        };
        let stream =
            TcpStream::connect_timeout(&"127.0.0.1:35674".parse().unwrap(), Duration::from_secs(2))
                .map_err(|e| e.to_string())?;
        stream.set_nodelay(true).map_err(|e| e.to_string())?;
        stream
            .set_read_timeout(Some(Duration::from_secs(1)))
            .map_err(|e| e.to_string())?;
        stream
            .set_write_timeout(Some(Duration::from_secs(1)))
            .map_err(|e| e.to_string())?;
        let mut usb = SocketUsb(BufReader::new(stream));
        if usb.command(&format!("HELLO {token}"))?
            != if full_native {
                "READY chipsoft-full-native"
            } else if key_status {
                "READY chipsoft-key-status"
            } else if symbol_only {
                "READY chipsoft-symbol-only"
            } else if audible {
                "READY chipsoft-audible"
            } else if seeds {
                "READY chipsoft-seeds"
            } else {
                "READY chipsoft-native"
            }
        {
            return Err("App not in Chipsoft native mode".into());
        }
        let mut log = OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(directory.join("native-chipsoft.log"))
            .map_err(|e| e.to_string())?;
        writeln!(
            log,
            "SESSION command_policy={} requests=original-firmware",
            if full_native {
                "full-native"
            } else {
                "restricted"
            }
        )
        .map_err(|e| e.to_string())?;
        let (input, commands) = mpsc::sync_channel::<(usize, CanTransmission)>(128);
        let (events, output) = mpsc::sync_channel(8192);
        let (failed, errors) = mpsc::sync_channel(1);
        let (ready, started) = mpsc::sync_channel(1);
        let stop = Arc::new(AtomicBool::new(false));
        let cancelled = stop.clone();
        let worker_policy = policy.clone();
        let diagnostics_dir = directory.to_path_buf();
        let direct_serial = false;
        let worker = thread::spawn(move || {
            let mut c = Client::new(usb);
            let mut opened = [false; 2];
            let began = Instant::now();
            let mut rx_count = 0u64;
            let mut host_stopped = false;
            let mut diagnostics = crate::adapter_diagnostics::Recorder::new(&diagnostics_dir,"chipsoft",if direct_serial {"usb_cdc"} else {"android_usb"});
            let operation = (|| -> Result<(), String> {
                if let Err(failure) = super::identity::open_channels_detailed(&mut c, &mut opened, |payload, accepted| {
                    diagnostics.chipsoft_reply(payload, accepted);
                    if accepted {
                        diagnostics.stage("channel_open");
                    }
                }) {
                    diagnostics.adapter_error(failure.step, failure.opcode, failure.protocol, failure.status);
                    return Err(failure.message);
                }
                diagnostics.ready();
                ready.try_send(()).map_err(|_| "Native startup cancelled")?;
                while !cancelled.load(Ordering::Relaxed) {
                    if let Some(error) =
                        session_budget_error(full_native, began.elapsed(), rx_count)
                    {
                        return Err(error.into());
                    }
                    for _ in 0..32 {
                        match commands.try_recv() {
                            Ok((controller, tx)) => {
                                if let Some(p) = &worker_policy {
                                    p.lock()
                                        .map_err(|_| "BCM policy lock failed")?
                                        .before(controller, &tx)?;
                                }
                                let f = crate::chipsoft_channel::transmit(controller, &tx)?;
                                writeln!(log,"TX t_us={} controller={controller} ticket={} id={:03X} data={:02X?} origin=original-candi",began.elapsed().as_micros(),tx.ticket,tx.frame.id,tx.frame.data).map_err(|e|e.to_string())?;
                                let reply = match c.checked(&f) {
                                    Ok(r) => r,
                                    Err(e) if e == "HOST_STOPPED" => {
                                        host_stopped = true;
                                        return Ok(());
                                    }
                                    Err(e) => return Err(e),
                                };
                                if reply.payload.len() != 8 || reply.payload[4..] != [0; 4] {
                                    return Err("Unexpected Chipsoft transmit result".into());
                                }
                                println!("NATIVE_USB_TX adapter=chipsoft controller={controller} ticket={} id={:03X} data={:02X?} device_reply=accepted electrical_ack=unverified",tx.ticket,tx.frame.id,tx.frame.data);
                                events
                                    .try_send(Event::Completed {
                                        controller,
                                        ticket: tx.ticket,
                                        source: CompletionSource::ChipsoftDeviceReplyCompatibility,
                                    })
                                    .map_err(|_| "Chipsoft completion queue full")?;
                            }
                            Err(mpsc::TryRecvError::Empty) => break,
                            Err(mpsc::TryRecvError::Disconnected) => return Ok(()),
                        }
                    }
                    for p in PROTOCOLS {
                        let reply = match c.exchange(&command(0x10, words(&[p, 10]))) {
                            Ok(r) => r,
                            Err(e) if e == "HOST_STOPPED" => {
                                host_stopped = true;
                                return Ok(());
                            }
                            Err(e) => return Err(e),
                        };
                        if reply.status == 0x85 && reply.payload.is_empty() {
                            continue;
                        }
                        for raw in decode_read(&reply)? {
                            rx_count = rx_count.saturating_add(1);
                            if let Some(error) =
                                session_budget_error(full_native, began.elapsed(), rx_count)
                            {
                                return Err(error.into());
                            }
                            let controller = if raw.protocol == 5 { 0 } else { 2 };
                            let extended = match classify_chipsoft_rx(raw.protocol, raw.flags)? {
                                ChipsoftRxAction::Ignore(_) => continue,
                                ChipsoftRxAction::Deliver { extended } => extended,
                            };
                            let frame = CanFrame {
                                id: raw.id,
                                extended,
                                rtr: false,
                                dlc: raw.data.len() as u8,
                                data: raw.data,
                            };
                            frame.validate()?;
                            // Format once, then write one record. Formatting a
                            // File directly performs many small writes per frame
                            // on a busy bus. Preserve immediate capture and both
                            // clock domains for receive-delay analysis.
                            log.write_all(format!("RX controller={controller} id={:03X} flags={:08X} timestamp={} data={:02X?} host_t_us={}\n",frame.id,raw.flags,raw.timestamp,frame.data,began.elapsed().as_micros()).as_bytes()).map_err(|e|e.to_string())?;
                            if let Some(p) = &worker_policy {
                                let mut p = p.lock().map_err(|_| "BCM policy lock failed")?;
                                p.observe(controller, frame.id, &frame.data)?;
                                if controller == 2 && frame.id == 0x642 {
                                    println!("BCM_REMINDER_POLICY write_acknowledged={} desired_readback={} symbol_only_readback={} rejection={:?}",p.acknowledged,p.desired_readback,p.symbol_only,p.rejection);
                                }
                            }
                            events
                                .try_send(Event::Received(controller, frame))
                                .map_err(|_| "Chipsoft receive queue full")?;
                        }
                    }
                }
                Ok(())
            })();
            let mut clean = true;
            for i in (0..2).rev() {
                if opened[i] {
                    let step = if PROTOCOLS[i] == 0x8008 { "disconnect_swcan" } else { "disconnect_hscan" };
                    match c.checked_detailed(&command(5, words(&[PROTOCOLS[i]]))) {
                        Ok(_) => diagnostics.cleanup_step(step, true, None),
                        Err(crate::chipsoft_channel::CheckedError::Status { status, .. }) => {
                            clean = false;
                            diagnostics.cleanup_step(step, false, Some(status));
                        }
                        Err(crate::chipsoft_channel::CheckedError::Transport(_)) => {
                            clean = false;
                            diagnostics.cleanup_step(step, false, None);
                        }
                    }
                }
            }
            match c.checked_detailed(&command(0x20, vec![])) {
                Ok(_) => diagnostics.cleanup_step("close_device", true, None),
                Err(crate::chipsoft_channel::CheckedError::Status { status, .. }) => {
                    clean = false;
                    diagnostics.cleanup_step("close_device", false, Some(status));
                }
                Err(crate::chipsoft_channel::CheckedError::Transport(_)) => {
                    clean = false;
                    diagnostics.cleanup_step("close_device", false, None);
                }
            }
            let host_quit_ok = c.transport
                .command(if clean { "QUIT" } else { "ABORT" })
                .as_deref()
                == Ok("CLOSED");
            diagnostics.cleanup_step("host_quit", host_quit_ok, None);
            if !host_quit_ok {
                clean = false;
            }
            diagnostics.finish(operation.is_err(),clean,if direct_serial {None} else {Some(clean)});
            println!("NATIVE_USB_CLOSED adapter=chipsoft cleanup_ok={clean} opened_hs={} opened_sw={} rx={rx_count}", opened[0], opened[1]);
            if let Err(e) = operation {
                let _ = failed.try_send(e);
            } else if !clean {
                let _ = failed.try_send("Chipsoft cleanup incomplete".into());
            } else if host_stopped && diagnostics_dir.join("native-stop").is_file() {
                // Android may finish QUIT before the main loop observes the
                // operator stop marker. Publish that clean stop before dropping
                // the event sender; an unmarked disconnect remains an error.
                cancelled.store(true, Ordering::Release);
            }
        });
        let mut bridge = Self {
            input: Some(input),
            output,
            errors,
            stop,
            worker: Some(worker),
            confirmations: 0,
            gate: CommandGate::default(),
            full_native,
            key_status: KeyStatusGate {
                enabled: key_status,
                sent: 0,
            },
            profile: Profile::collection(seeds),
            policy,
        };
        if started.recv_timeout(Duration::from_secs(15)).is_err() {
            bridge.close();
            return Err(bridge
                .errors
                .try_recv()
                .unwrap_or("Chipsoft startup failed".into()));
        }
        Ok(bridge)
    }
}
impl Backend for Bridge {
    fn poll(&mut self) -> Result<Vec<Event>, String> {
        if let Ok(e) = self.errors.try_recv() {
            self.close();
            return Err(e);
        }
        let mut out = Vec::new();
        for _ in 0..128 {
            match self.output.try_recv() {
                Ok(e) => {
                    if matches!(e, Event::Completed { .. }) {
                        self.confirmations += 1;
                    }
                    out.push(e)
                }
                Err(mpsc::TryRecvError::Empty) => break,
                Err(mpsc::TryRecvError::Disconnected) => {
                    if let Ok(e) = self.errors.try_recv() {
                        self.close();
                        return Err(e);
                    }
                    if self.input.is_some() && self.stop.load(Ordering::Acquire) {
                        break;
                    }
                    return Err("Chipsoft worker ended".into());
                }
            }
        }
        Ok(out)
    }
    fn transmit(&mut self, controller: usize, tx: CanTransmission) -> Result<(), String> {
        // Full native mode removes the diagnostic-service allowlist only.
        // Keep physical route, frame-size and wire-encoding validation.
        crate::chipsoft_channel::transmit(controller, &tx)?;
        check_programming("chipsoft", controller, tx.frame.id, &tx.frame.data)?;
        if !self.full_native
            && !self
                .gate
                .allowed(controller, &tx, self.profile, Instant::now())
            && !self.key_status.allowed(controller, &tx)
            && !self
                .policy
                .as_ref()
                .is_some_and(|p| p.lock().is_ok_and(|p| p.allows(controller, &tx)))
        {
            let offset = usize::from(tx.frame.data.first() == Some(&0xfe));
            let service = tx.frame.data.get(offset + 1).copied();
            return Err(format!(
                "Chipsoft command guard blocked before USB: controller={} CAN_ID={:03X} service={} profile={:?}; no ECU rejection",
                controller,
                tx.frame.id,
                service.map(|s| format!("{s:02X}")).unwrap_or_else(|| "unknown".into()),
                self.profile
            ));
        }
        self.input
            .as_ref()
            .ok_or("Chipsoft closed")?
            .try_send((controller, tx))
            .map_err(|_| "Chipsoft transmit queue full".into())
    }
    fn confirmations(&self) -> u64 {
        self.confirmations
    }
    fn close(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        self.input.take();
        if let Some(w) = self.worker.take() {
            let _ = w.join();
        }
    }
}
impl Drop for Bridge {
    fn drop(&mut self) {
        self.close();
    }
}

#[cfg(test)]
mod key_status_tests {
    use super::*;
    #[test]
    fn chipsoft_rx_flags_tolerate_swcan_hv_and_ignore_echo_or_status_while_rejecting_unknown() {
        assert_eq!(classify_chipsoft_rx(5, 0), Ok(ChipsoftRxAction::Deliver { extended: false }));
        assert_eq!(classify_chipsoft_rx(5, 0x0100), Ok(ChipsoftRxAction::Deliver { extended: true }));
        assert_eq!(classify_chipsoft_rx(0x8008, 0x0001_0000), Ok(ChipsoftRxAction::Deliver { extended: false }));
        assert_eq!(classify_chipsoft_rx(0x8008, 0x0002_0000), Ok(ChipsoftRxAction::Deliver { extended: false }));
        assert_eq!(classify_chipsoft_rx(0x8008, 0x0004_0000), Ok(ChipsoftRxAction::Deliver { extended: false }));
        assert_eq!(classify_chipsoft_rx(0x8008, 0x0400), Ok(ChipsoftRxAction::Deliver { extended: false }));
        assert_eq!(classify_chipsoft_rx(0x8008, 0x0001_0100), Ok(ChipsoftRxAction::Deliver { extended: true }));
        assert!(classify_chipsoft_rx(5, 0x0001_0000).is_err());
        assert!(classify_chipsoft_rx(5, 0x0400).is_err());
        assert_eq!(classify_chipsoft_rx(0x8008, 0x0001), Ok(ChipsoftRxAction::Ignore("tx_echo_or_indication")));
        assert_eq!(classify_chipsoft_rx(0x8008, 0x0008), Ok(ChipsoftRxAction::Ignore("tx_echo_or_indication")));
        assert_eq!(classify_chipsoft_rx(0x8008, 0x0002), Ok(ChipsoftRxAction::Ignore("bus_status_flag")));
        assert_eq!(classify_chipsoft_rx(0x8008, 0x0004), Ok(ChipsoftRxAction::Ignore("bus_status_flag")));
        assert!(classify_chipsoft_rx(0x8008, 0x8000).unwrap_err().contains("Unverified Chipsoft RX flags"));
    }
    #[test]
    fn poll_preserves_worker_error_and_recognizes_clean_host_stop() {
        let (input, _cmd_rx) = mpsc::sync_channel(4);
        let (ev_tx, output) = mpsc::sync_channel(4);
        let (err_tx, errors) = mpsc::sync_channel(1);
        let stop = Arc::new(AtomicBool::new(false));
        let mut bridge = Bridge {
            input: Some(input),
            output,
            errors,
            stop: stop.clone(),
            worker: None,
            confirmations: 0,
            gate: CommandGate::default(),
            full_native: true,
            key_status: KeyStatusGate::default(),
            profile: Profile::Read,
            policy: None,
        };
        // Simulate worker emitting a real error and closing output before poll drains it.
        err_tx.try_send("Unverified Chipsoft RX flags 00008000".into()).unwrap();
        drop(ev_tx);
        assert_eq!(bridge.poll().unwrap_err(), "Unverified Chipsoft RX flags 00008000");

        // Simulate clean operator stop: stop flag set before output drops, no error.
        let (input2, _cmd_rx2) = mpsc::sync_channel(4);
        let (ev_tx2, output2) = mpsc::sync_channel(4);
        let (_err_tx2, errors2) = mpsc::sync_channel(1);
        let stop2 = Arc::new(AtomicBool::new(true));
        let mut bridge2 = Bridge {
            input: Some(input2),
            output: output2,
            errors: errors2,
            stop: stop2,
            worker: None,
            confirmations: 0,
            gate: CommandGate::default(),
            full_native: true,
            key_status: KeyStatusGate::default(),
            profile: Profile::Read,
            policy: None,
        };
        drop(ev_tx2);
        assert_eq!(bridge2.poll().unwrap(), vec![]);
    }
    #[test]
    fn interactive_session_survives_old_deadline_and_capture_budget() {
        assert_eq!(
            session_budget_error(false, Duration::from_secs(300), 400000),
            None
        );
        assert_eq!(
            session_budget_error(false, Duration::from_secs(301), 0),
            Some("Chipsoft native session expired")
        );
        assert_eq!(
            session_budget_error(false, Duration::ZERO, 400001),
            Some("Chipsoft receive budget exceeded")
        );
        assert_eq!(
            session_budget_error(true, Duration::from_secs(3600), 400001),
            None
        );
    }
    use crate::candi_cpu::CanElectricalState;
    fn request() -> CanTransmission {
        CanTransmission {
            ticket: 1,
            frame: CanFrame {
                id: 0x241,
                extended: false,
                rtr: false,
                dlc: 8,
                data: vec![3, 0xae, 3, 2, 0, 0, 0, 0],
            },
            btr0: 0xdd,
            btr1: 0x36,
            electrical: CanElectricalState::SingleWireGpio {
                latch: 3,
                assignment: 0,
                direction: 3,
            },
        }
    }
    #[test]
    fn full_native_forwards_guest_commands_but_preserves_transport_validation() {
        let (input, commands) = mpsc::sync_channel(16);
        let (_, output) = mpsc::sync_channel(1);
        let (_, errors) = mpsc::sync_channel(1);
        let mut bridge = Bridge {
            input: Some(input),
            output,
            errors,
            stop: Arc::new(AtomicBool::new(false)),
            worker: None,
            confirmations: 0,
            gate: CommandGate::default(),
            full_native: false,
            key_status: KeyStatusGate::default(),
            profile: Profile::Read,
            policy: None,
        };
        let mut tx = request();
        tx.frame.data = vec![4, 0x27, 2, 0x12, 0x34, 0, 0, 0];
        assert!(bridge
            .transmit(2, tx.clone())
            .unwrap_err()
            .contains("before USB"));
        assert!(commands.try_recv().is_err());
        bridge.full_native = true;
        for data in [
            vec![2, 0x10, 3, 0, 0, 0, 0, 0],
            tx.frame.data.clone(),
            vec![4, 0x3b, 1, 0x99, 0, 0, 0, 0],
        ] {
            tx.frame.data = data.clone();
            bridge.transmit(2, tx.clone()).unwrap();
            assert_eq!(commands.try_recv().unwrap().1.frame.data, data);
        }
        for full in [true, false] {
            bridge.full_native = full;
            for service in [0xa5, 0x34, 0x36, 0x37] {
                tx.frame.data = vec![2, service, 1, 0, 0, 0, 0, 0];
                let error = bridge.transmit(2, tx.clone()).unwrap_err();
                assert!(error.starts_with("Programming safety pause blocked before vehicle: adapter=chipsoft"), "{error}");
                assert!(commands.try_recv().is_err());
            }
        }
        bridge.full_native = true;
        tx.frame.extended = true;
        assert!(bridge.transmit(2, tx.clone()).is_err());
        tx.frame.extended = false;
        assert!(bridge.transmit(0, tx.clone()).is_err());
        tx.frame.data.push(0);
        assert!(bridge.transmit(2, tx).is_err());
        assert!(commands.try_recv().is_err());
    }

    #[test]
    fn key_status_requires_explicit_mode_exact_request_and_bounded_retries() {
        let tx = request();
        assert!(!crate::adapters::common::policy::diagnostic_allowed(2, &tx));
        assert!(!KeyStatusGate::default().allowed(2, &tx));
        let mut gate = KeyStatusGate {
            enabled: true,
            sent: 0,
        };
        assert!(!gate.allowed(0, &tx));
        for index in 0..8 {
            let mut changed = request();
            changed.frame.data[index] ^= 1;
            assert!(!gate.allowed(2, &changed));
        }
        for id in [0x101, 0x242, 0x7e0] {
            let mut changed = request();
            changed.frame.id = id;
            assert!(!gate.allowed(2, &changed));
        }
        let mut changed = request();
        changed.frame.extended = true;
        assert!(!gate.allowed(2, &changed));
        assert_eq!(gate.sent, 0);
        for _ in 0..3 {
            assert!(gate.allowed(2, &tx));
        }
        assert!(!gate.allowed(2, &tx));
    }
}
