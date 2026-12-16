// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;
public final class ReleaseVersionTest {
    public static void main(String[] args){
        if(ReleaseVersion.code("v0.1.0-preview.1")!=100001)throw new AssertionError("candidate code");
        if(ReleaseVersion.code("v0.1.0")<=ReleaseVersion.code("v0.1.0-preview.99"))throw new AssertionError("stable ordering");
        if(ReleaseVersion.code("v0.1.1-preview.1")<=ReleaseVersion.code("v0.1.0"))throw new AssertionError("patch ordering");
        for(String s:new String[]{null,"","v0.1.0/evil","v1.0.0-preview.0","v1.0.0-preview.100","v1.2","v0.2.30-beta.1","v0.3.0-preview.1","v0.3.0-dev.usbtrace.1","v0.3.0-beta.0","v0.3.0-beta.100"})
            if(ReleaseVersion.code(s)!=-1)throw new AssertionError("invalid tag accepted");
        if(ReleaseVersion.code("v0.2.30-preview.3")!=230003||ReleaseVersion.code("v0.3.0-beta.1")!=300501
            ||ReleaseVersion.code("0.3.0-beta.2")!=300502||ReleaseVersion.code("0.3.0")!=300999)
            throw new AssertionError("Coordinated beta ordering");
        String root="https://github.com/djfremen/OpenSAAB-T2/releases/download/";
        String version="0.3.0-beta.1";
        for(boolean arm32:new boolean[]{false,true}){
            String url=root+"v"+version+"/OpenSAAB-"+version+"-android-"+(arm32?"arm32":"arm64")+".apk";
            if(!ReleaseVersion.validAsset(arm32,version,url)||ReleaseVersion.validAsset(!arm32,version,url)
                ||ReleaseVersion.validAsset(arm32,version,url+"?other")||ReleaseVersion.validAsset(arm32,version,url.replace("github.com","example.org")))
                throw new AssertionError("Modern asset identity");
        }
        if(!ReleaseVersion.validAsset(true,"0.1.0-headunit.17",root+"headunit-v0.1.0-headunit.17/OpenSAAB-T2-headunit-armeabi-v7a.apk")
            ||!ReleaseVersion.validAsset(false,"0.1.0-preview.92",root+"v0.1.0-preview.92/OpenSAAB_64_16OCT26_v0.1.0-preview.92.apk"))
            throw new AssertionError("Historical release compatibility");
        System.out.println("PASS: update version ordering and invalid release tags");
    }
}
