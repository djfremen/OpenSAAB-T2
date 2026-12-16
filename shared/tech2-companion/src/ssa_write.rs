// SPDX-License-Identifier: MPL-2.0
//! Bounded, checksum-verified 714-byte SSA PCMCIA write-back wire builders and ACK validators.
//!
//! Strictly limited to the SSA region (segment `0x0F`, base address `0x2E0000`, sector `0x07`,
//! 714 bytes written in 17 x 40-byte + 1 x 34-byte even-aligned chunks). Never exposes arbitrary
//! flash addresses, full-card flashing, or unverified retries.

use crate::{CHUNK_LEN, SSA_LEN};

pub const SSA_SLOT: u8 = 0x00;
pub const SSA_SEGMENT: u8 = 0x0f;
pub const SSA_SECTOR: u8 = 0x07;
pub const SSA_BASE_ADDR: u32 = 0x2e_0000;
pub const SSA_END_ADDR: u32 = SSA_BASE_ADDR + SSA_LEN as u32;
pub const SSA_SECTOR_END_ADDR: u32 = 0x30_0000;
/// Strategic 40-byte offsets inside sector 7 (`0x2E02CA..0x2FFFFF`) probed before erase
/// to confirm the physical card is a Saab SSA card rather than a non-Saab GM card whose
/// sector 7 holds program data starting at `0x2CA`.
pub const SECTOR_TAIL_PROBE_ADDRS: [u32; 4] = [0x2e_02ca, 0x2e_0400, 0x2e_1000, 0x2f_0000];

pub const STATUS_BUSY: u8 = 0x55;
pub const STATUS_READY: u8 = 0xaa;

pub const ACK_WRITE_OK: [u8; 4] = [0x84, 0x56, STATUS_READY, 0x7c];
pub const ACK_ERASE_BUSY: [u8; 4] = [0x87, 0x56, STATUS_BUSY, 0xce];
pub const ACK_ERASE_READY: [u8; 4] = [0x87, 0x56, STATUS_READY, 0x79];

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ErasePollState {
    Busy,
    Ready,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum WriteFrameError {
    InvalidSsaLength,
    InvalidChunkRange,
    InvalidFrameLength,
    BadChecksum,
    UnexpectedReply,
}

fn build_frame(opcode: u8, params: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(params.len() + 3);
    out.push(opcode);
    out.push(0x55u8.wrapping_add(params.len() as u8));
    out.extend_from_slice(params);
    let sum = out.iter().fold(0u8, |acc, &b| acc.wrapping_add(b));
    out.push(0u8.wrapping_sub(sum));
    out
}

pub fn verify_checksum(frame: &[u8]) -> bool {
    !frame.is_empty() && frame.iter().fold(0u8, |acc, &b| acc.wrapping_add(b)) == 0
}

/// `0x87` Erase SSA 128 KB sector (`slot 0x00, segment 0x0F, sector 0x07` -> `87 58 00 0F 07 0B`).
pub fn cmd_erase_ssa_sector() -> [u8; 6] {
    let f = build_frame(0x87, &[SSA_SLOT, SSA_SEGMENT, SSA_SECTOR]);
    [f[0], f[1], f[2], f[3], f[4], f[5]]
}

/// `0x88` Poll PCMCIA erase status (`88 56 00 22`). Reply echoes opcode `0x87`.
pub fn cmd_poll_erase_status() -> [u8; 4] {
    let f = build_frame(0x88, &[0x00]);
    [f[0], f[1], f[2], f[3]]
}

/// `0x84` Prepare Step 1: write `FF FF` at `0x0F:2E0000` (even 16-bit word).
pub fn cmd_prepare_write_word() -> Vec<u8> {
    build_frame(
        0x84,
        &[
            SSA_SEGMENT,
            ((SSA_BASE_ADDR >> 16) & 0xff) as u8,
            ((SSA_BASE_ADDR >> 8) & 0xff) as u8,
            (SSA_BASE_ADDR & 0xff) as u8,
            0xff,
            0xff,
        ],
    )
}

/// `0x89` Prepare Step 2: range checksum over `0x2E0000..0x2E02CA` (`BASE + 714`, matching
/// NoMoreGlobal and Kotlin). Reply is 5 bytes `89 57 hi lo crc`.
pub fn cmd_prepare_range_checksum() -> Vec<u8> {
    cmd_range_checksum(SSA_BASE_ADDR, SSA_END_ADDR)
}

/// `0x89` Range checksum over any bounded address range inside segment `0x0F` sector `0x07`.
pub fn cmd_range_checksum(start: u32, end: u32) -> Vec<u8> {
    build_frame(
        0x89,
        &[
            SSA_SEGMENT,
            ((start >> 16) & 0xff) as u8,
            ((start >> 8) & 0xff) as u8,
            (start & 0xff) as u8,
            ((end >> 16) & 0xff) as u8,
            ((end >> 8) & 0xff) as u8,
            (end & 0xff) as u8,
        ],
    )
}

/// `0x81` Bounded read inside segment `0x0F` sector `0x07` (`0x2E0000..0x300000`), up to 40 bytes.
pub fn cmd_read_sector_chunk(addr: u32, len: u8) -> Result<Vec<u8>, WriteFrameError> {
    let end = addr.checked_add(len as u32);
    if len == 0
        || len as usize > CHUNK_LEN
        || addr < SSA_BASE_ADDR
        || end.is_none_or(|e| e > SSA_SECTOR_END_ADDR)
    {
        return Err(WriteFrameError::InvalidChunkRange);
    }
    Ok(build_frame(
        0x81,
        &[
            SSA_SEGMENT,
            ((addr >> 16) & 0xff) as u8,
            ((addr >> 8) & 0xff) as u8,
            (addr & 0xff) as u8,
            len,
        ],
    ))
}

/// `0x84` Write one bounded, even-aligned SSA chunk inside `0x0F:2E0000..2E02CA`.
pub fn cmd_write_ssa_chunk(offset: usize, chunk: &[u8]) -> Result<Vec<u8>, WriteFrameError> {
    if chunk.is_empty()
        || chunk.len() > CHUNK_LEN
        || !offset.is_multiple_of(2)
        || !chunk.len().is_multiple_of(2)
        || offset
            .checked_add(chunk.len())
            .is_none_or(|end| end > SSA_LEN)
    {
        return Err(WriteFrameError::InvalidChunkRange);
    }
    let addr = SSA_BASE_ADDR + offset as u32;
    let mut params = Vec::with_capacity(4 + chunk.len());
    params.push(SSA_SEGMENT);
    params.push(((addr >> 16) & 0xff) as u8);
    params.push(((addr >> 8) & 0xff) as u8);
    params.push((addr & 0xff) as u8);
    params.extend_from_slice(chunk);
    Ok(build_frame(0x84, &params))
}

/// Build all 18 write frames for a 714-byte SSA image (17 x 40B + 1 x 34B).
pub fn build_all_ssa_write_chunks(ssa: &[u8]) -> Result<Vec<Vec<u8>>, WriteFrameError> {
    if ssa.len() != SSA_LEN {
        return Err(WriteFrameError::InvalidSsaLength);
    }
    let mut frames = Vec::with_capacity(18);
    let mut off = 0usize;
    while off < SSA_LEN {
        let len = CHUNK_LEN.min(SSA_LEN - off);
        frames.push(cmd_write_ssa_chunk(off, &ssa[off..off + len])?);
        off += len;
    }
    Ok(frames)
}

/// Validate a 4-byte erase or poll reply (`87 56 55 CE` = Busy, `87 56 AA 79` = Ready).
pub fn parse_erase_status_reply(frame: &[u8]) -> Result<ErasePollState, WriteFrameError> {
    if frame.len() != 4 {
        return Err(WriteFrameError::InvalidFrameLength);
    }
    if !verify_checksum(frame) {
        return Err(WriteFrameError::BadChecksum);
    }
    if frame == ACK_ERASE_READY {
        Ok(ErasePollState::Ready)
    } else if frame == ACK_ERASE_BUSY {
        Ok(ErasePollState::Busy)
    } else {
        Err(WriteFrameError::UnexpectedReply)
    }
}

/// Validate a 4-byte `0x84` write ACK (`84 56 AA 7C`).
pub fn validate_write_ack(frame: &[u8]) -> Result<(), WriteFrameError> {
    if frame.len() != 4 {
        return Err(WriteFrameError::InvalidFrameLength);
    }
    if !verify_checksum(frame) {
        return Err(WriteFrameError::BadChecksum);
    }
    if frame == ACK_WRITE_OK {
        Ok(())
    } else {
        Err(WriteFrameError::UnexpectedReply)
    }
}

/// Validate a 5-byte `0x89` range checksum reply (`89 57 hi lo crc`).
pub fn validate_range_checksum_reply(frame: &[u8]) -> Result<u16, WriteFrameError> {
    if frame.len() != 5 {
        return Err(WriteFrameError::InvalidFrameLength);
    }
    if !verify_checksum(frame) {
        return Err(WriteFrameError::BadChecksum);
    }
    if frame[0] != 0x89 || frame[1] != 0x57 {
        return Err(WriteFrameError::UnexpectedReply);
    }
    Ok(u16::from_be_bytes([frame[2], frame[3]]))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn exact_erase_and_poll_vectors() {
        assert_eq!(cmd_erase_ssa_sector(), [0x87, 0x58, 0x00, 0x0f, 0x07, 0x0b]);
        assert_eq!(cmd_poll_erase_status(), [0x88, 0x56, 0x00, 0x22]);
        assert_eq!(
            parse_erase_status_reply(&ACK_ERASE_BUSY),
            Ok(ErasePollState::Busy)
        );
        assert_eq!(
            parse_erase_status_reply(&ACK_ERASE_READY),
            Ok(ErasePollState::Ready)
        );
        assert_eq!(
            parse_erase_status_reply(&[0x87, 0x56, 0x00, 0x23]),
            Err(WriteFrameError::UnexpectedReply)
        );
    }

    #[test]
    fn exact_prepare_and_chunk_vectors() {
        let prep1 = cmd_prepare_write_word();
        assert_eq!(
            prep1,
            vec![0x84, 0x5b, 0x0f, 0x2e, 0x00, 0x00, 0xff, 0xff, 0xe6]
        );
        assert!(verify_checksum(&prep1));

        let prep2 = cmd_prepare_range_checksum();
        assert_eq!(
            prep2,
            vec![0x89, 0x5c, 0x0f, 0x2e, 0x00, 0x00, 0x2e, 0x02, 0xca, 0xe4]
        );
        assert!(verify_checksum(&prep2));
        let tail_probe = cmd_read_sector_chunk(0x2e_02ca, 40).unwrap();
        assert_eq!(
            tail_probe,
            vec![0x81, 0x5a, 0x0f, 0x2e, 0x02, 0xca, 0x28, 0xf4]
        );
        assert!(verify_checksum(&tail_probe));
        assert_eq!(validate_write_ack(&ACK_WRITE_OK), Ok(()));
        assert_eq!(
            validate_range_checksum_reply(&[0x89, 0x57, 0x01, 0xfe, 0x21]),
            Ok(0x01fe)
        );

        let ssa = [0xaa; SSA_LEN];
        let chunks = build_all_ssa_write_chunks(&ssa).unwrap();
        assert_eq!(chunks.len(), 18);
        assert_eq!(chunks[0].len(), 40 + 7);
        assert_eq!(chunks[17].len(), 34 + 7);
        assert_eq!(&chunks[17][2..6], &[0x0f, 0x2e, 0x02, 0xa8]);
        assert!(chunks.iter().all(|c| verify_checksum(c)));
    }

    #[test]
    fn rejects_odd_or_out_of_bounds_write_chunks() {
        assert_eq!(
            cmd_write_ssa_chunk(1, &[0x00, 0x01]),
            Err(WriteFrameError::InvalidChunkRange)
        );
        assert_eq!(
            cmd_write_ssa_chunk(0, &[0x00]),
            Err(WriteFrameError::InvalidChunkRange)
        );
        assert_eq!(
            cmd_write_ssa_chunk(712, &[0x00, 0x01, 0x02, 0x03]),
            Err(WriteFrameError::InvalidChunkRange)
        );
    }
}
