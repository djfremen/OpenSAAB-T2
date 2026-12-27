// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

/** Classifies the existing MX+ gate outcome; never grants or transmits a request. */
public final class MxSessionOutcome {
    private MxSessionOutcome(){}
    public static boolean rejectedLine(String line){
        return programmingPaused(line)||line!=null&&line.contains("Native adapter stopped: STN original-firmware session policy rejected request");
    }
    public static boolean programmingPaused(String line){
        PolicyBlock block=line!=null&&line.contains("Native adapter stopped: ")?PolicyBlock.fromLine(line):null;
        return block!=null&&block.programming;
    }
    public static boolean unsupported(boolean mxSession,boolean rejected,boolean forced,boolean launchFailed){
        return mxSession&&rejected&&!forced&&!launchFailed;
    }
    public static String readSummary(){return "MX+ read-only session · Clear Codes asks for write access";}
    public static String unavailableMessage(){return "Operation unavailable in this MX+ session. The blocked request was not sent to the vehicle. This operation is outside the selected session mode.";}
}
