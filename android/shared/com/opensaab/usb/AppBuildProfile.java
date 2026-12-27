// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.content.Context;

/** Installed APK identity, never inferred from the device's CPU marketing name. */
public final class AppBuildProfile {
    public static boolean isHeadunit32(Context context) {
        return "com.opensaab.tech2.headunit32".equals(context.getPackageName())
            || "com.opensaab.tech2.headunit32.test".equals(context.getPackageName());
    }
    public static String abi(Context context) {
        return isHeadunit32(context) ? "armeabi-v7a" : "arm64-v8a";
    }
    public static String name(Context context) {
        return isHeadunit32(context) ? "headunit-arm32-development" : "arm64";
    }
    public static String installedVersion(Context c){try{return c.getPackageManager().getPackageInfo(c.getPackageName(),0).versionName;}catch(Exception e){return "unknown";}}
    public static String programName(Context c){
        String version=installedVersion(c);boolean modern=false;
        if("com.opensaab.checker".equals(c.getPackageName()))return "OpenSAAB Setup "+version+" Universal";
        try{String[] parts=version.split("-",2)[0].split("\\.");modern=Integer.parseInt(parts[0])>0||Integer.parseInt(parts[1])>=3;}catch(Exception unknown){}
        return "OpenSAAB "+version+" "+(modern?(isHeadunit32(c)?"Android (32-bit Legacy)":"Android (64-bit)"):(isHeadunit32(c)?"ARM32":"ARM64"));
    }
    static org.json.JSONObject buildMetadata(Context context) throws Exception {
        try (java.io.InputStream in = context.getAssets().open("build.json")) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[1024];
            for (int n; (n = in.read(buffer)) != -1;) {
                if (out.size() + n > 4096) throw new java.io.IOException("Build metadata limit");
                out.write(buffer, 0, n);
            }
            org.json.JSONObject metadata = new org.json.JSONObject(
                new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
            if (!installedVersion(context).equals(metadata.getString("version_name")))
                throw new java.io.IOException("Version mismatch");
            return metadata;
        }
    }
    /** Only the pinned slim profile shares the byte-identical USB and MX+ worker. */
    public static String mxWorker(Context context) {
        if ("com.opensaab.tech2.serialdev".equals(context.getPackageName())
                && installedVersion(context).matches("0\\.3\\.0-dev\\.(slim|writeback|ch340)\\.[1-9][0-9]?")) {
            try {
                org.json.JSONObject build = buildMetadata(context);
                if ("arm64-v8a".equals(build.optString("architecture"))
                        && "libtech2_emu.so".equals(build.optString("mx_worker")))
                    return "libtech2_emu.so";
            } catch (Exception invalid) { /* A missing separate worker disables this route. */ }
        }
        return "libtech2_mx.so";
    }
    /** Packaged build.json capability gate for Physical Tech 2 companion in release builds. */
    public static boolean physicalTech2Enabled(Context context) {
        if (!"com.opensaab.tech2".equals(context.getPackageName())) return false;
        try {
            org.json.JSONObject build = buildMetadata(context);
            return "arm64-v8a".equals(build.optString("architecture"))
                    && build.optBoolean("physical_tech2", false);
        } catch (Exception invalid) {
            return false;
        }
    }
    private AppBuildProfile() {}
}
