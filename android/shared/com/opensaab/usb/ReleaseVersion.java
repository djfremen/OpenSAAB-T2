// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Public Android tags and asset names. Targeted dev builds are never offered. */
public final class ReleaseVersion {
    private static final Pattern VERSION=Pattern.compile(
        "v?(\\d{1,2})\\.(\\d{1,2})\\.(\\d{1,2})(?:-(preview|beta)\\.([1-9][0-9]?))?");
    private static final int MODERN=300000;
    private static final String DOWNLOAD="https://github.com/djfremen/OpenSAAB-T2/releases/download/";

    public static int code(String tag){
        if(tag==null)return -1;
        Matcher match=VERSION.matcher(tag);
        if(!match.matches())return -1;
        int base=Integer.parseInt(match.group(1))*10000000
            +Integer.parseInt(match.group(2))*100000+Integer.parseInt(match.group(3))*1000;
        String channel=match.group(4);
        if(channel==null)return base+999;
        boolean beta="beta".equals(channel);
        if(beta!=(base>=MODERN))return -1;
        return base+(beta?500:0)+Integer.parseInt(match.group(5));
    }

    public static int catalogCode(boolean arm32,String version){
        if(version==null||version.startsWith("v"))return -1;
        if(arm32&&version.contains("-headunit.")){
            return code(version.replace("-headunit.","-preview."));
        }
        int value=code(version);
        return arm32&&value<MODERN?-1:value;
    }

    public static String tag(boolean arm32,String version){
        return (arm32&&version.contains("-headunit.")?"headunit-v":"v")+version;
    }

    public static boolean validAsset(boolean arm32,String version,String url){
        int value=catalogCode(arm32,version);
        if(value<0||url==null)return false;
        String prefix=DOWNLOAD+tag(arm32,version)+"/";
        if(!url.startsWith(prefix))return false;
        String file=url.substring(prefix.length());
        if(value>=MODERN){
            return file.equals("OpenSAAB-"+version+"-android-"+(arm32?"arm32":"arm64")+".apk");
        }
        String oldPrefix=arm32?"OpenSAAB-T2-headunit-":"OpenSAAB-T2-";
        String abi=arm32?"armeabi-v7a":"arm64-v8a";
        return file.equals(oldPrefix+abi+".apk")||file.equals(oldPrefix+version+"-"+abi+".apk")
            ||file.matches("OpenSAAB_"+(arm32?"32":"64")+"_[0-9]{2}[A-Z]{3}[0-9]{2}_v"+Pattern.quote(version)+"\\.apk");
    }
    private ReleaseVersion(){}
}
