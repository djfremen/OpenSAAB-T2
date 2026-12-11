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
        try{String[] parts=version.split("-",2)[0].split("\\.");modern=Integer.parseInt(parts[0])>0||Integer.parseInt(parts[1])>=3;}catch(Exception unknown){}
        return "OpenSAAB "+version+" "+(modern?(isHeadunit32(c)?"Android (32-bit Legacy)":"Android (64-bit)"):(isHeadunit32(c)?"ARM32":"ARM64"));
    }
    private AppBuildProfile() {}
}
