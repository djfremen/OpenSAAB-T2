// SPDX-License-Identifier: MPL-2.0
//! Bounded CH340 serial setup for an explicitly selected Tech 2 RS-232 cable.
//! See docs/CH340_TECH2.md for the WCH 3.4/3.5 observations and scope.
//! Host owns device identity, permission, exclusive claim and bounded I/O.

/// USB setup bytes, with the high (zero) length byte omitted. The same
/// representation crosses JNI and the macOS companion worker interface.
pub type Control = [u8; 7];

const fn out(request: u8, value: u16, index: u16) -> Control {
    let [vl, vh] = value.to_le_bytes();
    let [il, ih] = index.to_le_bytes();
    [0x40, request, vl, vh, il, ih, 0]
}

const fn read_pair(lo: u8, hi: u8) -> Control {
    [0xc0, 0x95, lo, hi, 0, 0, 2]
}

const DTR_RTS: u8 = 0x20 | 0x40;
const OPEN: Control = out(0xa4, !DTR_RTS as u16, 0);
/// Best-effort deassert on every path after attempting OPEN, before release.
pub const CLOSE: Control = out(0xa4, 0xff, 0);

/// Return one control at a time. Replay the tiny, bounded transcript from
/// this handle only. Each successful transfer contributes its byte count
/// followed by its data (a single zero for OUT). Never append an I/O error.
/// This keeps all revision decisions in Rust without exposing a native handle.
pub fn next_setup(mut transcript: &[u8]) -> Result<Option<Control>, &'static str> {
    macro_rules! transfer {
        ($request:expr) => {{
            let request = $request;
            let Some((&len, rest)) = transcript.split_first() else {
                return Ok(Some(request));
            };
            if len > request[6] || (len != request[6] && (request[1] != 0x5f || len == 0)) {
                return Err("Invalid CH340 transfer length");
            }
            let (reply, tail) = rest
                .split_at_checked(usize::from(len))
                .ok_or("Truncated CH340 transfer")?;
            transcript = tail;
            reply
        }};
    }

    let revision = transfer!([0xc0, 0x5f, 0, 0, 0, 0, 7])[0];
    if !(0x20..=0x3f).contains(&revision) {
        return Err("Unsupported CH340 revision");
    }
    transfer!(out(0xa1, 0, 0));
    if revision == 0x25 {
        let value = transfer!(read_pair(5, 5))[1] & !0x10;
        transfer!(out(0x9a, 0x0505, u16::from_le_bytes([value; 2])));
    }

    // 19,200 baud at prescaler 2: 750,000 / 39, reload 256 - 39.
    const _: () = assert!(crate::SERIAL_BAUD == 19_200);
    // Short packets (including the four-byte entry ACK) must drain without
    // filling all 32 bytes. Linux ch341 keeps bit 7 clear through 0x27,
    // where its effect can be inverted. This is independent of the LCR layout.
    let baud = if revision > 0x27 { 0xd982 } else { 0xd902 };
    transfer!(out(0x9a, 0x1312, baud));
    transfer!(out(0x9a, 0x0f2c, 7));

    // The modern line register may start with either UART direction disabled.
    // Older parts use a split layout. Retain their WCH-specific masks.
    let pair = transfer!(read_pair(0x18, 0x25));
    let line = if revision >= 0x30 {
        const RX_TX_8N1: u8 = 0x80 | 0x40 | 0x03;
        [RX_TX_8N1, 0]
    } else {
        [pair[0] & 0x50, pair[1] & 0xf8]
    };
    if pair != line {
        transfer!(out(0x9a, 0x2518, u16::from_le_bytes(line)));
    }
    // Clear any RTS/CTS mode inherited from a prior host session before
    // driving the modem lines manually. A failed OUT must stop setup.
    transfer!(out(0x9a, 0x2727, 0));
    transfer!(OPEN);
    // Read modem status separately. An asserted input is not an entry ACK.
    transfer!(read_pair(6, 7));
    if !transcript.is_empty() {
        return Err("Unexpected trailing CH340 transfer");
    }
    Ok(None)
}

/// Only data from bulk IN 0x82 belongs here. There is no packet prefix.
pub fn uart(packet: &[u8]) -> Result<&[u8], &'static str> {
    if packet.len() > 32 {
        Err("Oversized CH340 packet")
    } else {
        Ok(packet)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn setup_vectors() {
        for revision in 0x20..=0x3f {
            let mut log = vec![];
            let mut check = |request, response: &[u8]| {
                assert_eq!(next_setup(&log), Ok(Some(request)));
                log.push(response.len() as u8);
                log.extend(response);
            };
            check([0xc0, 0x5f, 0, 0, 0, 0, 7], &[revision, 0]);
            check([0x40, 0xa1, 0, 0, 0, 0, 0], &[]);
            if revision == 0x25 {
                check([0xc0, 0x95, 5, 5, 0, 0, 2], &[0, 0x5a]);
                check([0x40, 0x9a, 5, 5, 0x4a, 0x4a, 0], &[]);
            }
            let prescale = if revision <= 0x27 { 2 } else { 0x82 };
            check([0x40, 0x9a, 0x12, 0x13, prescale, 0xd9, 0], &[]);
            check([0x40, 0x9a, 0x2c, 0x0f, 7, 0, 0], &[]);
            check([0xc0, 0x95, 0x18, 0x25, 0, 0, 2], &[0xff, 0x8f]);
            let (lo, hi) = if revision >= 0x30 {
                (0xc3, 0)
            } else {
                (0x50, 0x88)
            };
            check([0x40, 0x9a, 0x18, 0x25, lo, hi, 0], &[]);
            check([0x40, 0x9a, 0x27, 0x27, 0, 0, 0], &[]);
            check([0x40, 0xa4, 0x9f, 0, 0, 0, 0], &[]);
            check([0xc0, 0x95, 6, 7, 0, 0, 2], &[0x0f, 0]);
            assert_eq!(next_setup(&log), Ok(None));
            log.push(0);
            assert!(next_setup(&log).is_err());
        }
        assert_eq!(CLOSE, [0x40, 0xa4, 0xff, 0, 0, 0, 0]);
    }

    #[test]
    fn enables_both_directions_and_disables_flow_before_open() {
        for revision in 0x30..=0x3f {
            for initial in 0..=u8::MAX {
                let mut log = vec![1, revision, 0, 0, 0, 2, initial, 0];
                if initial != 0xc3 {
                    assert_eq!(next_setup(&log), Ok(Some(out(0x9a, 0x2518, 0xc3))));
                    log.push(0);
                }
                assert_eq!(next_setup(&log), Ok(Some(out(0x9a, 0x2727, 0))));
                log.push(0);
                assert_eq!(next_setup(&log), Ok(Some(OPEN)));
                *log.last_mut().unwrap() = 1;
                assert!(next_setup(&log).is_err());
            }
        }
    }

    #[test]
    fn invalid_transfers() {
        for bad in [
            &[0][..],
            &[1, 0x1f],
            &[1, 0x40],
            &[2, 0x30],
            &[8],
            &[1, 0x30, 1, 0],
            &[1, 0x25, 0, 1, 0],
            &[1, 0x30, 0, 0, 0, 0],
        ] {
            assert!(next_setup(bad).is_err());
        }
    }

    #[test]
    fn preserves_uart_bytes_including_status_lookalikes() {
        for len in 0..=32 {
            let packet = &[0x60; 32][..len];
            assert_eq!(uart(packet), Ok(packet));
        }
        assert!(uart(&[0; 33]).is_err());
    }
}
