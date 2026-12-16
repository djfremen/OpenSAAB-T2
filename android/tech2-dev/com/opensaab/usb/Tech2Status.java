// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

/** NoMoreGlobal BinAnalyzer.DetermineSsaStatus heuristic for one saved SSA region.
 * The labels describe card contents only. They cannot establish vehicle access.
 */
enum Tech2Status {
    INIT_AUTH, PRE_AUTH, POST_AUTH, UNKNOWN_INVALID, UNKNOWN_INSUFFICIENT_DATA;

    private static final int VIN = 0x14, VIN_LENGTH = 17;
    private static final int CODES = 0x26, CODES_LENGTH = 8;
    private static final int ORIGINAL_SEED = 0x30;

    String label() {
        switch (this) {
            case INIT_AUTH: return "INIT-AUTH";
            case PRE_AUTH: return "PRE-AUTH";
            case POST_AUTH: return "POST-AUTH";
            default: return "Unknown";
        }
    }

    static Tech2Status determine(byte[] snapshot) {
        if (snapshot == null || snapshot.length < 714) return UNKNOWN_INSUFFICIENT_DATA;
        if (snapshot.length != 714) return UNKNOWN_INVALID;

        boolean codesErased = all(snapshot, CODES, CODES_LENGTH, 0xff);
        if (codesErased && all(snapshot, VIN, VIN_LENGTH, 0xff)
                && (all(snapshot, ORIGINAL_SEED, 2, 0xff) || all(snapshot, ORIGINAL_SEED, 2, 0))) {
            return INIT_AUTH;
        }
        if (!hasVin(snapshot)) return UNKNOWN_INVALID;
        if (codesErased) return PRE_AUTH;
        return all(snapshot, CODES, CODES_LENGTH, 0) ? UNKNOWN_INVALID : POST_AUTH;
    }

    private static boolean all(byte[] data, int offset, int length, int value) {
        for (int i = offset; i < offset + length; i++) {
            if ((data[i] & 0xff) != value) return false;
        }
        return true;
    }

    // Match the C# padding rule. This does not validate a complete 17-character VIN.
    private static boolean hasVin(byte[] data) {
        boolean found = false;
        for (int i = VIN; i < VIN + VIN_LENGTH; i++) {
            int c = data[i] & 0xff;
            if (c == 0 || c == 0xff) continue;
            if (!((c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9'))) return false;
            if (c == 'I' || c == 'O' || c == 'Q') return false;
            found = true;
        }
        return found;
    }
}
