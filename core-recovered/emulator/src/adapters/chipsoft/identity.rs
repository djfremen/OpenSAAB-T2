// SPDX-License-Identifier: MPL-2.0
//! Chipsoft Pro session startup shared by both native engines.
use super::channel::{command, setup, CheckedError, Client, PROTOCOLS};
use crate::adapters::common::usb::UsbTransport;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct StartupFailure {
    pub step: &'static str,
    pub opcode: Option<u16>,
    pub protocol: Option<u32>,
    pub status: Option<u16>,
    pub message: String,
}

// Firmware is observed for diagnosis. Only the reply structure and model
// determine whether to attempt the usual checked channel setup.
fn version_token(token: &str) -> bool {
    let base = match token.split_once(['-', '+']) {
        Some((base, suffix)) => {
            if suffix.is_empty()
                || suffix.len() > 20
                || !suffix
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
            {
                return false;
            }
            base
        }
        None => token,
    };
    let mut count = 0;
    for part in base.split('.') {
        if part.is_empty() || part.len() > 3 || !part.bytes().all(|b| b.is_ascii_digit()) {
            return false;
        }
        count += 1;
    }
    (2..=4).contains(&count)
}

fn pro_identity(payload: &[u8]) -> bool {
    let Ok(text) = std::str::from_utf8(payload) else {
        return false;
    };
    let Some(identity) = text
        .trim_end_matches('\0')
        .strip_prefix("CHIPSOFT J2534 Pro v. ")
    else {
        return false;
    };
    if !identity.bytes().all(|b| b.is_ascii_graphic() || b == b' ') || identity.starts_with(' ') {
        return false;
    }
    let mut fields = identity.split_ascii_whitespace();
    if !fields.next().is_some_and(version_token) {
        return false;
    }
    // Accept optional hardware and serial metadata without logging it.
    match fields.next() {
        None => return true,
        Some("HW:") => {}
        _ => return false,
    }
    let Some(hw) = fields.next() else {
        return false;
    };
    if hw.len() > 8 || !hw.bytes().all(|b| b.is_ascii_hexdigit()) {
        return false;
    }
    match fields.next() {
        None => true,
        Some("SN:") => fields.next().is_some() && fields.next().is_none(),
        _ => false,
    }
}

pub fn open_channels_detailed<T: UsbTransport>(
    client: &mut Client<T>,
    opened: &mut [bool; 2],
    observe: impl FnOnce(&[u8], bool),
) -> Result<(), StartupFailure> {
    let info = client
        .checked_detailed(&command(1, vec![]))
        .map_err(|err| match err {
            CheckedError::Status { opcode, status } => StartupFailure {
                step: "get_info",
                opcode: Some(opcode),
                protocol: None,
                status: Some(status),
                message: format!("Chipsoft opcode={opcode:04X} status={status:04X}"),
            },
            CheckedError::Transport(message) => StartupFailure {
                step: "get_info",
                opcode: Some(1),
                protocol: None,
                status: None,
                message,
            },
        })?;
    let accepted = pro_identity(&info.payload);
    observe(&info.payload, accepted);
    if !accepted {
        return Err(StartupFailure {
            step: "identity",
            opcode: Some(1),
            protocol: None,
            status: None,
            message: "Chipsoft startup failed: invalid or unsupported adapter identity".into(),
        });
    }
    client
        .checked_detailed(&command(8, vec![]))
        .map_err(|err| match err {
            CheckedError::Status { opcode, status } => StartupFailure {
                step: "device_open",
                opcode: Some(opcode),
                protocol: None,
                status: Some(status),
                message: format!("Chipsoft opcode={opcode:04X} status={status:04X}"),
            },
            CheckedError::Transport(message) => StartupFailure {
                step: "device_open",
                opcode: Some(8),
                protocol: None,
                status: None,
                message,
            },
        })?;
    for (i, protocol) in PROTOCOLS.iter().enumerate() {
        let is_swcan = *protocol == 0x8008;
        let frames = setup(*protocol).map_err(|message| StartupFailure {
            step: if is_swcan {
                "swcan_setup"
            } else {
                "hscan_setup"
            },
            opcode: None,
            protocol: Some(*protocol),
            status: None,
            message,
        })?;
        for (step_idx, request) in frames.into_iter().enumerate() {
            let step = match (is_swcan, step_idx) {
                (false, 0) => "hscan_connect",
                (false, _) => "hscan_setup",
                (true, 0) => "swcan_connect",
                (true, _) => "swcan_setup",
            };
            match client.checked_detailed(&request) {
                Ok(_) => {
                    if step_idx == 0 {
                        opened[i] = true;
                    }
                }
                Err(CheckedError::Status { opcode, status }) => {
                    // Explicit non-zero adapter reply: if CONNECT (step_idx == 0) was
                    // rejected, the channel was never opened and must not be disconnected.
                    let message = if is_swcan && opcode == 4 {
                        format!(
                            "Chipsoft opcode={opcode:04X} status={status:04X} protocol=8008 (SW-CAN CONNECT rejected)"
                        )
                    } else {
                        format!(
                            "Chipsoft opcode={opcode:04X} status={status:04X} protocol={protocol:04X}"
                        )
                    };
                    return Err(StartupFailure {
                        step,
                        opcode: Some(opcode),
                        protocol: Some(*protocol),
                        status: Some(status),
                        message,
                    });
                }
                Err(CheckedError::Transport(message)) => {
                    // Transport/timeout failure after TX: preserve cleanup for a partially
                    // opened channel on a lost CONNECT reply.
                    if step_idx == 0 {
                        opened[i] = true;
                    }
                    return Err(StartupFailure {
                        step,
                        opcode: Some(request.opcode),
                        protocol: Some(*protocol),
                        status: None,
                        message,
                    });
                }
            }
        }
    }
    Ok(())
}

#[allow(dead_code)]
pub fn open_channels<T: UsbTransport>(
    client: &mut Client<T>,
    opened: &mut [bool; 2],
    observe: impl FnOnce(&[u8], bool),
) -> Result<(), String> {
    open_channels_detailed(client, opened, observe).map_err(|failure| failure.message)
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Script {
        identity: Vec<u8>,
        sent: Vec<u16>,
        reject_at: usize,
        transport_fail_at: usize,
    }
    impl UsbTransport for Script {
        fn write(&mut self, bytes: &[u8]) -> Result<(), String> {
            self.sent.push(u16::from_le_bytes([bytes[0], bytes[1]]));
            Ok(())
        }
        fn read(&mut self) -> Result<Vec<u8>, String> {
            if self.transport_fail_at == self.sent.len() {
                return Err("USB read detached".into());
            }
            let op = *self.sent.last().unwrap();
            let mut reply = command(
                op,
                if op == 1 {
                    self.identity.clone()
                } else {
                    vec![]
                },
            );
            if self.reject_at == self.sent.len() {
                reply.status = 7;
            }
            Ok(reply.encode().unwrap())
        }
    }
    fn script(identity: &str, reject_at: usize) -> Client<Script> {
        Client::new(Script {
            identity: identity.as_bytes().to_vec(),
            sent: vec![],
            reject_at,
            transport_fail_at: 0,
        })
    }
    #[test]
    fn same_checked_setup_across_firmware_versions() {
        for fw in [
            "1.5.1",
            "1.5.2",
            "1.5.20",
            "1.97.7",
            "1.5.2-test",
            "2.0",
            "1.5.1 HW: 00000003 SN: EXAMPLE\0",
        ] {
            let mut c = script(&format!("CHIPSOFT J2534 Pro v. {fw}"), 0);
            let mut opened = [false; 2];
            open_channels(&mut c, &mut opened, |_, accepted| assert!(accepted)).unwrap();
            assert_eq!(opened, [true; 2]);
            assert_eq!(c.transport.sent, [1, 8, 4, 0x17, 0x12, 4, 0xb, 0x17, 0x12]);
        }
    }
    #[test]
    fn device_errors_stop_setup_without_replay() {
        for failure in 1..=9 {
            let mut c = script("CHIPSOFT J2534 Pro v. 1.5.1", failure);
            let mut opened = [false; 2];
            let err = open_channels_detailed(&mut c, &mut opened, |_, _| {}).unwrap_err();
            assert!(err.message.contains("status=0007"));
            assert_eq!(err.status, Some(7));
            assert_eq!(c.transport.sent.len(), failure);
            // Explicit CONNECT rejection (step 3 = HS-CAN, step 6 = SW-CAN) does NOT open the channel.
            assert_eq!(opened, [failure >= 4, failure >= 7]);
            if failure == 6 {
                assert_eq!(err.step, "swcan_connect");
                assert_eq!(err.opcode, Some(4));
                assert_eq!(err.protocol, Some(0x8008));
                assert!(err.message.contains("protocol=8008"));
            }
        }
    }
    #[test]
    fn transport_error_on_connect_marks_channel_for_cleanup() {
        for fail_at in [3usize, 6usize] {
            let mut c = Client::new(Script {
                identity: b"CHIPSOFT J2534 Pro v. 1.5.2".to_vec(),
                sent: vec![],
                reject_at: 0,
                transport_fail_at: fail_at,
            });
            let mut opened = [false; 2];
            let err = open_channels_detailed(&mut c, &mut opened, |_, _| {}).unwrap_err();
            assert!(err.status.is_none());
            assert_eq!(opened, [true, fail_at == 6]);
        }
    }
    #[test]
    fn wrong_model_or_malformed_reply_never_opens_channels() {
        for id in [
            "Mid v. 1.5.1",
            "Lite v. 1.5.2",
            "Pro v. ",
            "Pro v. 1..5",
            "Pro v. 1.5.2\0extra",
            "Pro v. 1.5.1 HW: invalid",
            "Pro v. 1.5.1 unknown",
        ] {
            let mut c = script(&format!("CHIPSOFT J2534 {id}"), 0);
            assert!(
                open_channels(&mut c, &mut [false; 2], |_, accepted| assert!(!accepted)).is_err()
            );
            assert_eq!(c.transport.sent, [1]);
        }
    }
}
