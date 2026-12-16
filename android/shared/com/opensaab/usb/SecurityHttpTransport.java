// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.content.Context;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Shared bounded HTTP POST transport for OpenSAAB security authorization (emulator + physical Tech 2). */
public final class SecurityHttpTransport implements SecurityApiClient.Transport {
    public static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 30_000;
    private final String bearer;
    private final BooleanSupplier cancelled;
    private final Consumer<String> status;
    private final Runnable onUnauthorized;
    private volatile HttpURLConnection active;

    public SecurityHttpTransport(Context context, BooleanSupplier cancelled, Consumer<String> status) {
        this(SecurityAuthorization.bearer(context), cancelled, status, () -> SecurityAuthorization.forget(context));
    }

    public SecurityHttpTransport(String bearer, BooleanSupplier cancelled, Consumer<String> status, Runnable onUnauthorized) {
        this.bearer = bearer == null ? "" : bearer;
        this.cancelled = cancelled == null ? () -> false : cancelled;
        this.status = status;
        this.onUnauthorized = onUnauthorized;
    }

    public void disconnectActive() {
        HttpURLConnection current = active;
        if (current != null) current.disconnect();
    }

    @Override
    public SecurityApiClient.Response post(String endpoint, byte[] payload) throws IOException {
        boolean fallback = SecurityApiClient.FALLBACK.equals(endpoint);
        if (status != null) {
            status.accept(fallback
                    ? "OpenSAAB is unavailable. Contacting Bojer using the fallback you allowed…"
                    : "Contacting the OpenSAAB security-access API… Keep your internet connection active.");
        }
        if (cancelled.getAsBoolean()) throw new IOException("Security processing cancelled");
        HttpURLConnection http = (HttpURLConnection) new URL(endpoint).openConnection();
        active = http;
        try {
            if (cancelled.getAsBoolean()) throw new IOException("Security processing cancelled");
            http.setConnectTimeout(CONNECT_TIMEOUT_MS);
            http.setReadTimeout(READ_TIMEOUT_MS);
            http.setInstanceFollowRedirects(false);
            if (!fallback) {
                http.setRequestProperty("Authorization", "Bearer " + bearer);
                http.setRequestProperty("X-OpenSAAB-Consent", "security-storage-24h-v1");
            }
            http.setRequestMethod("POST");
            http.setRequestProperty("Content-Type", "application/json");
            http.setDoOutput(true);
            http.setFixedLengthStreamingMode(payload.length);
            try (OutputStream out = http.getOutputStream()) {
                out.write(payload);
            }
            int code = http.getResponseCode();
            if (!fallback && code == 401) {
                if (onUnauthorized != null) onUnauthorized.run();
                throw new IOException("The security service rejected this request. Update OpenSAAB or report the problem.");
            }
            if (code != 200) return new SecurityApiClient.Response(code, new byte[0]);
            try (InputStream in = http.getInputStream()) {
                return new SecurityApiClient.Response(code, bounded(in, MAX_RESPONSE_BYTES));
            }
        } finally {
            http.disconnect();
            active = null;
        }
    }

    static byte[] bounded(InputStream in, int maximum) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (out.size() + n > maximum) throw new IOException("Unexpected file/response size");
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }
}
