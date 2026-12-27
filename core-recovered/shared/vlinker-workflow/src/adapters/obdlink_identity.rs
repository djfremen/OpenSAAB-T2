// SPDX-License-Identifier: MPL-2.0
//! OBDLink MX+ identity policy. The guest adapter includes this same file by
//! path, so discovery and the firmware session cannot accept different adapters.
pub const TESTED_FIRMWARE: &str = "STN2255 v5.12.4";
pub const TESTED_HARDWARE: &str = "OBDLink MX+ r3.1.3";

/// How a well-formed identity compares with the one exercised on real hardware.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Support {
    Tested,
    /// Allowed, but the operator is told it has not been exercised.
    Untested,
}
fn numbers(text: &str, minimum: usize, maximum: usize) -> Option<Vec<u32>> {
    let parts: Vec<_> = text.split('.').collect();
    if !(minimum..=maximum).contains(&parts.len()) {
        return None;
    }
    parts
        .into_iter()
        .map(|p| {
            ((1..=3).contains(&p.len())
                && p.bytes().all(|b| b.is_ascii_digit())
                && !(p.len() > 1 && p.starts_with('0')))
                .then(|| p.parse().ok())
                .flatten()
        })
        .collect()
}
/// STN2255 v5.12.4 and later v5 releases. Another chip, major version, older or
/// malformed reply returns None and must stop before any vehicle request.
pub fn firmware(reply: &str) -> Option<Support> {
    let words: Vec<_> = reply.split_whitespace().collect();
    let ["STN2255", version] = words[..] else {
        return None;
    };
    let v = numbers(version.strip_prefix('v')?, 3, 3)?;
    match v[..] {
        [5, 12, 4] => Some(Support::Tested),
        [5, 12, patch] if patch > 4 => Some(Support::Untested),
        [5, minor, _] if minor >= 13 => Some(Support::Untested),
        _ => None,
    }
}
/// The product must be exactly MX+; any well-formed board revision is allowed
/// because the separately checked STN firmware defines the command set.
pub fn hardware(reply: &str) -> Option<Support> {
    let words: Vec<_> = reply.split_whitespace().collect();
    let ["OBDLink", "MX+", revision] = words[..] else {
        return None;
    };
    let v = numbers(revision.strip_prefix('r')?, 2, 3)?;
    Some(if v == [3, 1, 3] { Support::Tested } else { Support::Untested })
}
/// Non-blocking operator text, or None for the tested pair. Unrecognized
/// identities are the caller's rejection and are never described as allowed.
pub fn notice(product: &str, chip: &str) -> Option<String> {
    let (h, f) = (hardware(product)?, firmware(chip)?);
    if (h, f) == (Support::Tested, Support::Tested) {
        return None;
    }
    Some(format!(
        "Untested MX+ version: {} / {} (tested with {TESTED_HARDWARE} / {TESTED_FIRMWARE}) — continuing",
        product.trim(),
        chip.trim()
    ))
}
