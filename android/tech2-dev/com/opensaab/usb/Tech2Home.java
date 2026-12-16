// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.app.Activity;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Private preview landing page. Picking a mode never opens a transport. */
public final class Tech2Home extends FrameLayout {
    private final LinearLayout column;

    public Tech2Home(Activity activity, Runnable emulator, Runnable physical,
                     Runnable diagnostics, Runnable settings) {
        super(activity);
        setTag("mode-home");
        setBackgroundColor(0xff0d1620);
        ScrollView scroll = new ScrollView(activity) {
            @Override protected void onMeasure(int width, int height) {
                int size = Math.min(MeasureSpec.getSize(width), SessionStyle.dp(activity, 568));
                super.onMeasure(MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY), height);
            }
        };
        scroll.setFillViewport(true);
        addView(scroll, new LayoutParams(-1, -1, Gravity.CENTER_HORIZONTAL));
        column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER_VERTICAL);
        int inset = dp(20);
        column.setPadding(inset, inset, inset, inset);
        scroll.addView(column, new ScrollView.LayoutParams(-1, -2));
        add(new BrandHeader(activity, AppBuildProfile.programName(activity)), 0);
        TextView heading = new TextView(activity);
        heading.setText("Choose a mode");
        heading.setTextSize(26);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        heading.setTextColor(0xffedf4fa);
        add(heading, 28);
        add(mode("Tech 2 Emulator", "Connect an adapter or run offline", false, emulator), 16);
        add(mode("Physical Tech 2", "Read status and write Security Access", true, physical), 12);
        LinearLayout options = new LinearLayout(activity);
        options.setBaselineAligned(false);
        addTool(options, "Diagnostics", diagnostics);
        addTool(options, "Settings", settings);
        add(options, 24);
        add(Tech2Video.recordings(activity, null), 8);
    }

    private int dp(int value) { return SessionStyle.dp(getContext(), value); }

    private void add(View view, int top) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(top);
        column.addView(view, lp);
    }

    private void addTool(LinearLayout row, String title, Runnable action) {
        Button button = new Button(getContext());
        SessionStyle.button(button, false);
        button.setText(title);
        button.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        if (row.getChildCount() > 0) lp.leftMargin = dp(8);
        row.addView(button, lp);
    }

    private Button mode(String name, String detail, boolean handheld, Runnable action) {
        Button button = new Button(getContext());
        button.setAllCaps(false);
        button.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        button.setTag(handheld ? "physical-tech2" : "tech2-emulator");
        button.setContentDescription(name + ". " + detail);
        button.setTextColor(0xffedf4fa);
        button.setTextSize(19);
        button.setMinHeight(dp(100));
        button.setPaddingRelative(dp(16), dp(18), dp(16), dp(18));
        button.setLineSpacing(dp(3), 1);
        button.setSingleLine(false);
        SpannableString text = new SpannableString(name + "\n" + detail);
        text.setSpan(new StyleSpan(Typeface.BOLD), 0, name.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new RelativeSizeSpan(.75f), name.length()+1, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.setSpan(new ForegroundColorSpan(0xffb9cbd6), name.length()+1, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        button.setText(text);
        int accent = handheld ? 0xff8ed9d1 : 0xff82ccff;
        GradientDrawable panel = new GradientDrawable();
        panel.setCornerRadius(dp(12));
        panel.setColor(handheld ? 0xff153036 : 0xff152d43);
        panel.setStroke(dp(1), handheld ? 0xff396760 : 0xff375e7a);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x4075c9f2), panel, null));
        Drawable icon = new ModeIcon(handheld, accent);
        icon.setBounds(0, 0, dp(36), dp(36));
        button.setCompoundDrawablesRelative(icon, null, null, null);
        button.setCompoundDrawablePadding(dp(16));
        button.setOnClickListener(v -> action.run());
        return button;
    }

    private static final class ModeIcon extends Drawable {
        private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final boolean handheld;

        ModeIcon(boolean handheld, int color) {
            this.handheld = handheld;
            pen.setColor(color);
            pen.setStyle(Paint.Style.STROKE);
            pen.setStrokeCap(Paint.Cap.ROUND);
            pen.setStrokeWidth(2);
        }

        @Override public void draw(Canvas c) {
            int save = c.save();
            c.translate(getBounds().left, getBounds().top);
            c.scale(getBounds().width()/36f, getBounds().height()/36f);
            if (handheld) {
                c.drawRoundRect(7, 2, 29, 34, 4, 4, pen);
                c.drawRoundRect(11, 7, 25, 17, 1, 1, pen);
                for (int y = 22; y <= 27; y += 5)
                    for (int x = 12; x <= 24; x += 6) c.drawLine(x-1, y, x+1, y, pen);
            } else {
                c.drawRoundRect(2, 5, 34, 26, 3, 3, pen);
                c.drawLine(18, 26, 18, 31, pen);
                c.drawLine(11, 31, 25, 31, pen);
                c.drawLine(8, 12, 23, 12, pen);
                c.drawLine(8, 18, 17, 18, pen);
            }
            c.restoreToCount(save);
        }

        @Override public void setAlpha(int alpha) { pen.setAlpha(alpha); invalidateSelf(); }
        @Override public void setColorFilter(ColorFilter filter) { pen.setColorFilter(filter); invalidateSelf(); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
