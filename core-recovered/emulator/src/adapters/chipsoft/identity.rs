// SPDX-License-Identifier: MPL-2.0
//! Chipsoft Pro session startup shared by both native engines.
use super::channel::{command, setup, Client, PROTOCOLS};
use crate::adapters::common::usb::UsbTransport;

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

pub fn open_channels<T: UsbTransport>(
    client: &mut Client<T>,
    opened: &mut [bool; 2],
    observe: impl FnOnce(&[u8], bool),
) -> Result<(), String> {
    let info = client.checked(&command(1, vec![]))?;
    let accepted = pro_identity(&info.payload);
    observe(&info.payload, accepted);
    if !accepted {
        return Err("Chipsoft startup failed: invalid or unsupported adapter identity".into());
    }
    client.checked(&command(8, vec![]))?;
    for (i, protocol) in PROTOCOLS.iter().enumerate() {
        // Preserve cleanup for a partially opened channel even on a lost reply.
        opened[i] = true;
        for request in setup(*protocol)? {
            client.checked(&request)?;
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    struct Script {
        identity: Vec<u8>,
        sent: Vec<u16>,
        reject_at: usize,
    }
    impl UsbTransport for Script {
        fn write(&mut self, bytes: &[u8]) -> Result<(), String> {
            self.sent.push(u16::from_le_bytes([bytes[0], bytes[1]]));
            Ok(())
        }
        fn read(&mut self) -> Result<Vec<u8>, String> {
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
            let error = open_channels(&mut c, &mut opened, |_, _| {}).unwrap_err();
            assert!(error.contains("status=0007"));
            assert_eq!(c.transport.sent.len(), failure);
            assert_eq!(opened, [failure >= 3, failure >= 6]);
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
