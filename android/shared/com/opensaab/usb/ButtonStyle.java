// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.*;
import android.view.*;
import android.widget.*;

/** Shared by the full app and standalone recorder previews. */
final class ButtonStyle {
    public static int dp(Context c,int n){return Math.round(n*c.getResources().getDisplayMetrics().density);}
    public static void button(Button b,boolean primary){
        Context c=b.getContext();b.setAllCaps(false);b.setTextSize(14);b.setGravity(Gravity.CENTER);
        b.setMinWidth(0);b.setMinimumWidth(0);b.setMinHeight(dp(c,48));b.setMinimumHeight(dp(c,48));
        b.setPadding(dp(c,8),dp(c,4),dp(c,8),dp(c,4));b.setMaxLines(2);
        b.setTextColor(new ColorStateList(new int[][]{new int[]{-android.R.attr.state_enabled},new int[]{}},new int[]{0xff7f8b99,0xffedf4fa}));
        GradientDrawable shape=new GradientDrawable();shape.setColor(primary?0xff205c83:0xff1b2b3b);
        shape.setCornerRadius(dp(c,8));shape.setStroke(dp(c,1),primary?0xff4382aa:0xff3b4c5e);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x557cbbe4),shape,null));
        b.setStateListAnimator(null);
    }
}
