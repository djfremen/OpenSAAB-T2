// SPDX-License-Identifier: MPL-2.0
//! Beta safety boundary shared by the Android live adapter backends, in every session
//! mode. It is a capability limit, not a credential check: nothing unlocks it.
//! Reads, code clearing ($04), $27, $3B, $AE and the $A2 state query are untouched.

/// GMW3110 ProgrammingMode, RequestDownload, TransferData and (KWP/UDS) transfer exit.
const PROGRAMMING: [u8; 4] = [0xa5, 0x34, 0x36, 0x37];

/// The paused service that this raw request starts, if any. Only ISO-TP single
/// and first frames name a service; continuation and flow-control bytes do not.
pub(crate) fn programming_service(id: u32, data: &[u8]) -> Option<u8> {
    // $101 uses extended addressing (FE = all nodes, FD = gateways). Its target
    // byte is never an ISO-TP request header, so skip it before reading the PCI.
    let first = *data.first()?;
    let at = usize::from(first == 0xfe || id == 0x101 && first >= 0x40);
    let service = match data.get(at)? {
        1..=7 => data.get(at + 1),
        0x10..=0x1f => data.get(at + 2),
        _ => None,
    }?;
    PROGRAMMING.contains(service).then_some(*service)
}

/// Called before a frame is queued. The wording is recognized by Android's PolicyBlock.
pub(crate) fn check_programming(adapter: &str, controller: usize, id: u32, data: &[u8]) -> Result<(), String> {
    match programming_service(id, data) {
        None => Ok(()),
        Some(service) => Err(format!(
            "Programming safety pause blocked before vehicle: adapter={adapter} controller={controller} CAN_ID={id:03X} service={service:02X}; no ECU rejection"
        )),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn programming_services_are_found_in_every_request_encoding() {
        for service in PROGRAMMING {
            for id in [0x7e0, 0x7e1, 0x241, 0x245, 0x25f, 0x011] {
                for pci in 1..=7 {
                    assert_eq!(programming_service(id, &[pci, service, 1, 0, 0, 0, 0, 0]), Some(service));
                }
                for pci in [0x10, 0x1f] {
                    assert_eq!(programming_service(id, &[pci, 0x82, service, 0, 0, 0, 0, 0]), Some(service));
                }
            }
            for target in [0xfe, 0xfd] {
                assert_eq!(programming_service(0x101, &[target, 2, service, 1, 0, 0, 0, 0]), Some(service));
                assert_eq!(programming_service(0x101, &[target, 0x10, 0x82, service, 0, 0, 0, 0]), Some(service));
            }
            assert_eq!(programming_service(0x7e0, &[1, service]), Some(service));
            let error = check_programming("test", 0, 0x7e0, &[1, service]).unwrap_err();
            assert!(error.contains(&format!("CAN_ID=7E0 service={service:02X};")), "{error}");
        }
    }
    #[test]
    fn payload_bytes_continuations_and_ordinary_services_are_not_programming() {
        for service in PROGRAMMING {
            // Seeds, keys, DIDs and padding may contain any of these byte values.
            for data in [
                vec![0x21, service, service, service, 0, 0, 0, 0],
                vec![0x2f, service, 0, 0, 0, 0, 0, 0],
                vec![0x30, service, service, 0, 0, 0, 0, 0],
                vec![4, 0x27, 2, service, service, 0, 0, 0],
                vec![4, 0x3b, service, service, 0, 0, 0, 0],
                vec![2, 0x1a, service, 0, 0, 0, 0, 0],
                vec![0x10, service, 0x3b, service, 0, 0, 0, 0],
                vec![1, 0x20, service, service, 0, 0, 0, 0],
                vec![0, service, 0, 0, 0, 0, 0, 0],
                vec![0xfe, 0x30, service, 0, 0, 0, 0, 0],
            ] {
                assert_eq!(programming_service(0x7e0, &data), None, "{data:02X?}");
            }
        }
        for data in [
            &[2, 0x1a, 0x90, 0, 0, 0, 0, 0][..],
            &[3, 0xa9, 0x81, 0x12, 0, 0, 0, 0],
            &[3, 0xaa, 1, 1, 0, 0, 0, 0],
            &[4, 0x2c, 0xf3, 0x12, 0x34, 0, 0, 0],
            &[1, 0x04, 0, 0, 0, 0, 0, 0],
            &[2, 0x27, 1, 0, 0, 0, 0, 0],
            &[2, 0x27, 0x0b, 0, 0, 0, 0, 0],
            &[3, 0xae, 3, 2, 0, 0, 0, 0],
            &[2, 0x10, 2, 0, 0, 0, 0, 0],
            &[],
            &[0xfe],
            &[0x10, 8],
        ] {
            assert_eq!(programming_service(0x241, data), None, "{data:02X?}");
        }
        for service in [0xa2, 0x3e, 0x28, 0x20, 0x04] {
            assert_eq!(programming_service(0x101, &[0xfe, 1, service, 0, 0, 0, 0, 0]), None);
        }
    }
}
