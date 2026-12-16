// SPDX-License-Identifier: MPL-2.0
package com.opensaab.usb;

import android.app.*;
import android.view.*;
import android.widget.*;

/** Bounded, scrollable overlay: secondary controls never resize the firmware. */
public final class SessionSheet {
    public static Dialog show(Activity activity,String title,View content){
        if(content.getParent() instanceof android.view.ViewGroup)((android.view.ViewGroup)content.getParent()).removeView(content);
        Dialog dialog=new Dialog(activity){
            @Override public boolean dispatchTouchEvent(MotionEvent event){
                Tech2Companion.videoTouch(activity,event);
                return super.dispatchTouchEvent(event);
            }
        };
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout panel=new LinearLayout(activity);panel.setOrientation(LinearLayout.VERTICAL);
        int pad=SessionStyle.dp(activity,12);panel.setPadding(pad,pad,pad,pad);panel.setBackgroundColor(0xff101922);
        LinearLayout heading=new LinearLayout(activity);heading.setGravity(Gravity.CENTER_VERTICAL);
        TextView label=new TextView(activity);label.setText(title);label.setTextSize(18);label.setTextColor(0xffedf4fa);
        heading.addView(label,new LinearLayout.LayoutParams(0,-2,1));
        Button close=new Button(activity);close.setText("Done");SessionStyle.button(close,false);close.setOnClickListener(v->dialog.dismiss());
        heading.addView(close,new LinearLayout.LayoutParams(SessionStyle.dp(activity,80),SessionStyle.dp(activity,48)));
        panel.addView(heading);
        ScrollView scroll=new ScrollView(activity);scroll.setFillViewport(false);scroll.addView(content);
        LinearLayout.LayoutParams sp=new LinearLayout.LayoutParams(-1,0,1);sp.topMargin=pad;panel.addView(scroll,sp);
        dialog.setContentView(panel);dialog.show();
        Window window=dialog.getWindow();window.setBackgroundDrawableResource(android.R.color.transparent);
        android.graphics.Rect bounds=new android.graphics.Rect();activity.getWindow().getDecorView().getWindowVisibleDisplayFrame(bounds);
        int width=bounds.width()>0?bounds.width():activity.getResources().getDisplayMetrics().widthPixels;
        int height=bounds.height()>0?bounds.height():activity.getResources().getDisplayMetrics().heightPixels;
        window.setLayout(Math.min(width,SessionStyle.dp(activity,560)),height*85/100);window.setGravity(Gravity.BOTTOM);
        dialog.setOnDismissListener(d->scroll.removeView(content));return dialog;
    }
    public static final class Menu {
        final Activity activity;final LinearLayout items;Dialog dialog;
        public Menu(Activity a){activity=a;items=new LinearLayout(a);items.setOrientation(LinearLayout.VERTICAL);}
        public Menu add(String title,Runnable action){
            Button b=new Button(activity);b.setText(title);SessionStyle.button(b,false);
            LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,SessionStyle.dp(activity,48));p.topMargin=SessionStyle.dp(activity,8);items.addView(b,p);
            b.setOnClickListener(v->{if(dialog!=null)dialog.dismiss();action.run();});return this;
        }
        public Dialog show(String title){dialog=SessionSheet.show(activity,title,items);return dialog;}
    }
    public static String latestLines(CharSequence text, int limit) {
        if (limit <= 0 || text.length() == 0) return "";
        int from = text.length() - 1;
        if (text.charAt(from) == '\n') from--;
        for (; from >= 0; from--) if (text.charAt(from) == '\n' && --limit == 0) break;
        return text.subSequence(from+1, text.length()).toString();
    }

    /** One presentation for two independent, in-memory console sources. Pause freezes display only. */
    public static final class Console extends LinearLayout {
        private final TextView lines;
        private final Button pause, expand;
        private final java.util.function.IntFunction<String> source;
        private final Runnable clear;
        private boolean paused, expanded;
        public Console(Activity a, String title, java.util.function.IntFunction<String> source, Runnable clear) {
            super(a);
            this.source = source;
            this.clear = clear;
            setOrientation(VERTICAL);
            int pad = SessionStyle.dp(a, 10);
            setPadding(0, pad, 0, pad);
            LinearLayout heading = new LinearLayout(a);
            heading.setGravity(Gravity.CENTER_VERTICAL);
            TextView name = new TextView(a);
            name.setText(title);
            name.setTextColor(0xff8ed9d1);
            name.setTextSize(15);
            heading.addView(name, new LayoutParams(0, -2, 1));
            Button details = new Button(a);
            SessionStyle.button(details, false);
            details.setText("Details");
            heading.addView(details, new LayoutParams(-2, -2));
            addView(heading);
            LinearLayout tools = new LinearLayout(a);
            pause = tool(tools, "Pause");
            expand = tool(tools, "Expand");
            Button empty = tool(tools, "Clear");
            tools.setVisibility(GONE);
            addView(tools);
            lines = new TextView(a);
            lines.setTextSize(12);
            lines.setTextColor(0xffc3e8db);
            lines.setTypeface(android.graphics.Typeface.MONOSPACE);
            lines.setBackgroundColor(0xff071117);
            lines.setPadding(pad, pad, pad, pad);
            lines.setMinLines(3);
            addView(lines, new LayoutParams(-1, -2));
            details.setOnClickListener(v -> {
                boolean show = tools.getVisibility() == GONE;
                tools.setVisibility(show ? VISIBLE : GONE);
                details.setText(show ? "Hide controls" : paused ? "Paused · Details" : "Details");
                if (!show) compact();
            });
            pause.setOnClickListener(v -> {
                paused = !paused;
                pause.setText(paused ? "Resume" : "Pause");
                expand.setEnabled(!paused);
                refresh();
            });
            expand.setOnClickListener(v -> {
                expanded = !expanded;
                expand.setText(expanded ? "Collapse" : "Expand");
                refresh();
            });
            empty.setOnClickListener(v -> clearDisplay());
            refresh();
        }
        private Button tool(LinearLayout row, String title) {
            Button b = new Button(getContext());
            SessionStyle.button(b, false);
            b.setText(title);
            LayoutParams lp = new LayoutParams(0, -2, 1);
            if (row.getChildCount() > 0) lp.leftMargin = SessionStyle.dp(getContext(), 8);
            row.addView(b, lp);
            return b;
        }
        public void refresh() {
            if (!paused) lines.setText(source.apply(expanded ? Integer.MAX_VALUE : 4));
        }
        public void compact() {
            expanded = false;
            expand.setText("Expand");
            refresh();
        }
        public void clearDisplay() {
            clear.run();
            lines.setText("");
        }
    }
    public static void confirmClear(Activity a,Runnable proceed){
        new AlertDialog.Builder(a).setTitle("Clear diagnostic trouble codes?")
            .setMessage("This opens Clear DTC in the firmware. Save or read the fault codes first; clearing them can remove diagnostic information. Follow any confirmation shown by the firmware.")
            .setNegativeButton("Cancel",null).setPositiveButton("Continue",(d,w)->proceed.run()).show();
    }
    public static void confirmResetCounters(Activity a,Runnable proceed){
        new AlertDialog.Builder(a).setTitle("Reset misfire and knock counters?")
            .setMessage("Open the original Reset Misfire and Knock Counters operation. This changes the engine's counters; read or save the existing values first. Nano support currently covers T8 only. Follow the firmware's instructions and confirmation.")
            .setNegativeButton("Cancel",null).setPositiveButton("Continue",(d,w)->proceed.run()).show();
    }
    private SessionSheet(){}
}
