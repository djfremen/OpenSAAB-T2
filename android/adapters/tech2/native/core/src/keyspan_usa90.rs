// SPDX-License-Identifier: MPL-2.0
//! Transport-independent Keyspan USA-90 / USA-19HS USB-to-RS232 wire codec.
//!
//! Covers the 34-byte `Usa90PortControlMessage`, 14-byte `Usa90PortStatusMessage`,
//! Config 2 bulk endpoint constants, baud divider math, and `RXMODE_BYHAND` packet
//! decoding verified on a physical Keyspan USA-19HS (`06CD:0121`) against a legacy
//! Vetronix Tech 2 on December 9, 2026.
//!
//! No USB library or OS bindings live here: macOS (`IOKit`/`IOUSBHost`), Android
//! (`UsbDeviceConnection`), Linux, and Windows hosts supply their own bulk transfers.

pub const USB_VENDOR_ID: u16 = 0x06cd;
pub const USA19HS_PRODUCT_ID: u16 = 0x0121;
pub const BULK_CONFIGURATION_VALUE: u8 = 2;
pub const BULK_INTERFACE_NUMBER: u8 = 0;

pub const EP_TX_DATA: u8 = 0x01;
pub const EP_CTRL_OUT: u8 = 0x02;
pub const EP_RX_DATA: u8 = 0x81;
pub const EP_STATUS_IN: u8 = 0x82;

pub const MAX_BULK_PACKET_BYTES: usize = 64;
pub const CONTROL_MESSAGE_LEN: usize = 34;
pub const STATUS_MESSAGE_LEN: usize = 14;
pub const BAUD_CLOCK_HZ: u32 = 14_769_231;

/// 8 data bits, 1 stop bit, no parity (`USA_DATABITS_8 | STOPBITS_5678_1 | USA_PARITY_NONE`).
pub const LCR_8N1: u8 = 0x03;
/// Per-packet status framing used at baud <= 57600 (`RXMODE_BYHAND`).
pub const RX_MODE_BYHAND: u8 = 0x00;
/// Standard transmit framing (`TXMODE_BYHAND`).
pub const TX_MODE_BYHAND: u8 = 0x00;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum CodecError {
    InvalidBaud,
    TruncatedStatus,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct PortConfig {
    pub baud: u32,
    pub port_enabled: bool,
    pub dtr: bool,
    pub rts: bool,
    pub flush_rx: bool,
    pub flush_tx: bool,
    pub return_status: bool,
}

impl PortConfig {
    /// Hardware-verified Tech 2 download-mode configuration (19200 8N1, DTR/RTS asserted).
    pub const fn tech2_default(flush_rx: bool) -> Self {
        Self {
            baud: crate::SERIAL_BAUD,
            port_enabled: true,
            dtr: true,
            rts: true,
            flush_rx,
            flush_tx: false,
            return_status: true,
        }
    }

    /// Cleanly disable UART and deassert modem control lines before releasing the interface.
    pub const fn tech2_close() -> Self {
        Self {
            baud: crate::SERIAL_BAUD,
            port_enabled: false,
            dtr: false,
            rts: false,
            flush_rx: false,
            flush_tx: false,
            return_status: false,
        }
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct PortStatus {
    pub msr: u8,
    pub cts: u8,
    pub dcd: u8,
    pub dsr: u8,
    pub ri: u8,
    pub tx_xoff: u8,
    pub rx_break: u8,
    pub rx_overrun: u8,
    pub rx_parity: u8,
    pub rx_frame: u8,
    pub port_state: u8,
    pub message_ack: u8,
    pub char_ack: u8,
    pub control_response: u8,
}

impl PortStatus {
    pub fn decode(raw: &[u8]) -> Result<Self, CodecError> {
        if raw.len() < STATUS_MESSAGE_LEN {
            return Err(CodecError::TruncatedStatus);
        }
        Ok(Self {
            msr: raw[0],
            cts: raw[1],
            dcd: raw[2],
            dsr: raw[3],
            ri: raw[4],
            tx_xoff: raw[5],
            rx_break: raw[6],
            rx_overrun: raw[7],
            rx_parity: raw[8],
            rx_frame: raw[9],
            port_state: raw[10],
            message_ack: raw[11],
            char_ack: raw[12],
            control_response: raw[13],
        })
    }

    pub const fn cts_asserted(&self) -> bool {
        self.cts != 0
    }

    pub const fn dsr_asserted(&self) -> bool {
        self.dsr != 0
    }
}

/// Compute the 16-bit USA-19HS baud divider (`14_769_231 / (baud * 16)`).
/// For 19200 baud this yields `48` (`0x0030`).
pub fn baud_divider(baud: u32) -> Result<u16, CodecError> {
    if baud == 0 || baud > 57_600 {
        return Err(CodecError::InvalidBaud);
    }
    let denom = baud.checked_mul(16).ok_or(CodecError::InvalidBaud)?;
    let div = BAUD_CLOCK_HZ / denom;
    if div == 0 || div > u16::MAX as u32 {
        return Err(CodecError::InvalidBaud);
    }
    Ok(div as u16)
}

/// Encode a 34-byte `Usa90PortControlMessage` for bulk OUT endpoint `0x02`.
pub fn encode_control(cfg: PortConfig) -> Result<[u8; CONTROL_MESSAGE_LEN], CodecError> {
    let div = baud_divider(cfg.baud)?;
    let mut out = [0u8; CONTROL_MESSAGE_LEN];
    out[0] = 1; // set_clocking
    out[1] = (div & 0xff) as u8; // baud_lo
    out[2] = ((div >> 8) & 0xff) as u8; // baud_hi
    out[3] = 1; // set_lcr
    out[4] = LCR_8N1;
    out[5] = 1; // set_rx_mode
    out[6] = RX_MODE_BYHAND;
    out[7] = 1; // set_tx_mode
    out[8] = TX_MODE_BYHAND;
    out[9] = 1; // set_tx_flow_control
    out[10] = 0x00;
    out[11] = 1; // set_rx_flow_control
    out[12] = 0x00;
    out[13] = 0; // send_xoff
    out[14] = 0; // send_xon
    out[15] = 17; // xon_char
    out[16] = 19; // xoff_char
    out[17] = 0; // send_char
    out[18] = 0; // tx_char
    out[19] = 1; // set_rts
    out[20] = u8::from(cfg.rts);
    out[21] = 1; // set_dtr
    out[22] = u8::from(cfg.dtr);
    out[23] = 16; // rx_forwarding_length
    out[24] = 16; // rx_forwarding_timeout
    out[25] = 0; // tx_ack_setting
    out[26] = u8::from(cfg.port_enabled);
    out[27] = u8::from(cfg.flush_tx);
    out[28] = 0; // tx_break
    out[29] = 0; // loopback_mode
    out[30] = u8::from(cfg.flush_rx);
    out[31] = 0; // rx_forward
    out[32] = 0; // cancel_rx_xoff
    out[33] = u8::from(cfg.return_status);
    Ok(out)
}

/// Decode one bulk IN packet from endpoint `0x81` in `RXMODE_BYHAND` framing:
/// - If `(packet[0] & 0x80) == 0`, byte 0 is a clean status byte and `packet[1..]` are UART bytes.
/// - If `(packet[0] & 0x80) != 0`, bytes alternate `[status, data]` pairs.
pub fn decode_rx_packet(packet: &[u8]) -> Vec<u8> {
    if packet.len() <= 1 {
        return Vec::new();
    }
    if (packet[0] & 0x80) == 0 {
        packet[1..].to_vec()
    } else {
        let mut out = Vec::with_capacity(packet.len() / 2);
        let mut i = 0;
        while i + 1 < packet.len() {
            out.push(packet[i + 1]);
            i += 2;
        }
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tech2_baud_divider_is_48() {
        assert_eq!(baud_divider(19_200), Ok(48));
        assert_eq!(baud_divider(0), Err(CodecError::InvalidBaud));
        assert_eq!(baud_divider(115_200), Err(CodecError::InvalidBaud));
    }

    #[test]
    fn encodes_34_byte_tech2_control_message() {
        let raw = encode_control(PortConfig::tech2_default(true)).unwrap();
        assert_eq!(raw.len(), 34);
        assert_eq!(raw[0], 1); // set_clocking
        assert_eq!(raw[1], 48); // baud_lo
        assert_eq!(raw[2], 0); // baud_hi
        assert_eq!(raw[4], LCR_8N1);
        assert_eq!(raw[20], 1); // rts
        assert_eq!(raw[22], 1); // dtr
        assert_eq!(raw[26], 1); // port_enabled
        assert_eq!(raw[30], 1); // rx_flush
        assert_eq!(raw[33], 1); // return_status
    }

    #[test]
    fn decodes_rx_byhand_clean_and_error_interleaved_packets() {
        assert!(decode_rx_packet(&[]).is_empty());
        assert!(decode_rx_packet(&[0x00]).is_empty());
        assert_eq!(
            decode_rx_packet(&[0x00, 0xef, 0x56, 0x01, 0xba]),
            vec![0xef, 0x56, 0x01, 0xba]
        );
        assert_eq!(
            decode_rx_packet(&[0x80, 0x8b, 0x81, 0x56, 0x80, 0x00, 0x80, 0x1f]),
            vec![0x8b, 0x56, 0x00, 0x1f]
        );
    }

    #[test]
    fn decodes_live_bench_status_packet() {
        let raw = [0u8, 16, 0, 32, 0, 0, 0, 0, 0, 0, 0x80, 0, 0, 1];
        let st = PortStatus::decode(&raw).unwrap();
        assert!(st.cts_asserted());
        assert!(st.dsr_asserted());
        assert_eq!(st.port_state, 0x80);
        assert_eq!(st.control_response, 1);
        assert_eq!(
            PortStatus::decode(&raw[..13]),
            Err(CodecError::TruncatedStatus)
        );
    }
}
