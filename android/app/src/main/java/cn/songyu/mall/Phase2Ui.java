package cn.songyu.mall;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.animation.Animation;
import android.view.animation.RotateAnimation;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import static android.view.ViewGroup.LayoutParams.*;

final class Phase2Ui {
    static ImageView spinner(MainActivity a, int color) {
        ImageView ring = new ImageView(a);
        ring.setImageResource(R.drawable.sync_ring);
        ring.setColorFilter(color);
        RotateAnimation rotation = new RotateAnimation(0, 360, Animation.RELATIVE_TO_SELF, .5f, Animation.RELATIVE_TO_SELF, .5f);
        rotation.setDuration(900);
        rotation.setRepeatCount(Animation.INFINITE);
        rotation.setInterpolator(new android.view.animation.LinearInterpolator());
        ring.startAnimation(rotation);
        return ring;
    }

    static LinearLayout stickyBar(MainActivity a) {
        a.divider(a.root, MainActivity.LINE);
        LinearLayout bar = a.box(true, 0);
        bar.setBackgroundColor(MainActivity.WHITE);
        bar.setPadding(a.dp(16), a.dp(12), a.dp(16), a.dp(12));
        bar.setMinimumHeight(a.dp(68));
        a.root.addView(bar, MATCH_PARENT, WRAP_CONTENT);
        return bar;
    }

    static TextView dangerButton(MainActivity a, String title, Runnable action) {
        TextView v = a.button(title, false, action);
        v.setTextColor(MainActivity.RED);
        a.outline(v, MainActivity.WHITE, Phase2Tokens.DANGER_BORDER, 24);
        return v;
    }

    static TextView ghostButton(MainActivity a, String title, Runnable action) {
        TextView v = a.button(title, false, action);
        v.setTextColor(MainActivity.GREEN);
        a.outline(v, MainActivity.WHITE, Phase2Tokens.GHOST_BORDER, 24);
        return v;
    }

    static TextView softButton(MainActivity a, String title, Runnable action) {
        return a.button(title, false, action);
    }

    static TextView solidButton(MainActivity a, String title, Runnable action, boolean enabled) {
        return a.action(title, action, enabled);
    }

    static void addWeighted(MainActivity a, LinearLayout bar, TextView btn, float weight, boolean threeButtons) {
        boolean narrow = a.getResources().getConfiguration().screenWidthDp < 360;
        btn.setMaxLines(1);
        btn.setEllipsize(TextUtils.TruncateAt.END);
        btn.setMinWidth(0);
        btn.setTextSize(threeButtons ? (narrow ? 12 : 13) : 14);
        int ph = a.dp(threeButtons ? (narrow ? 6 : 8) : 10);
        btn.setPadding(ph, a.dp(6), ph, a.dp(6));
        bar.addView(btn, new LinearLayout.LayoutParams(0, a.dp(44), weight));
    }

    static TextView badge(MainActivity a, String text, int bg, int border, int fg) {
        TextView v = a.label(text, 12, fg, true);
        v.setPadding(a.dp(10), a.dp(3), a.dp(10), a.dp(3));
        v.setMinHeight(a.dp(24));
        v.setGravity(Gravity.CENTER);
        a.outline(v, bg, border, 16);
        return v;
    }

    static TextView sandboxBadge(MainActivity a, String text) {
        TextView v = a.label(text, 11, Phase2Tokens.SANDBOX_FG, true);
        v.setPadding(a.dp(6), a.dp(2), a.dp(6), a.dp(2));
        v.setMinHeight(a.dp(20));
        v.setGravity(Gravity.CENTER);
        a.outline(v, Phase2Tokens.SANDBOX_BG, Phase2Tokens.SANDBOX_BORDER, 6);
        return v;
    }

    static void copyToClipboard(MainActivity a, String clipLabel, String value, String toastMsg) {
        a.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText(clipLabel, value));
        a.toast(toastMsg);
    }

    static TextView copyPill(MainActivity a, String text, String clipLabel, String value, String toastMsg) {
        TextView v = a.tag(text, MainActivity.LIGHT, MainActivity.GREEN);
        v.setOnClickListener(ignored -> copyToClipboard(a, clipLabel, value, toastMsg));
        return v;
    }

    static TextView receipt(MainActivity activity, LinearLayout card, String label, String number, String action, boolean refunded) {
        int color = refunded ? Phase2Tokens.DONE_FG : MainActivity.WARN;
        int border = refunded ? Phase2Tokens.DONE_BORDER : Phase2Tokens.HOLD_BORDER;
        activity.gap(card, 8);
        activity.divider(card, border);
        activity.gap(card, 8);
        LinearLayout row = activity.box(true, 0);
        activity.flex(row, activity.label(label, 12, color, true));
        TextView copy = copyPill(activity, action, label, number, label + "已复制");
        activity.outline(copy, MainActivity.WHITE, border, 16);
        copy.setTextColor(color);
        copy.setTextSize(11);
        row.addView(copy, WRAP_CONTENT, activity.dp(24));
        card.addView(row);
        TextView value = activity.label(number, 12, color, false);
        value.setTypeface(android.graphics.Typeface.MONOSPACE);
        card.addView(value);
        if (!refunded) card.addView(activity.label("状态：原路退回处理中", 11, Phase2Tokens.HOLD_SUB, false));
        return value;
    }

    static void timelineRow(MainActivity a, LinearLayout parent, String title, String desc, String time,
                            int dotColor, int haloColor, boolean active, boolean hollow, boolean last) {
        LinearLayout row = a.box(true, 0);
        row.setGravity(Gravity.TOP);
        LinearLayout rail = a.box(false, 0);
        rail.setGravity(Gravity.CENTER_HORIZONTAL);
        FrameLayout nodeWrap = new FrameLayout(a);
        if (active && haloColor != 0) {
            View halo = new View(a);
            a.round(halo, haloColor, 9);
            nodeWrap.addView(halo, new FrameLayout.LayoutParams(a.dp(18), a.dp(18), Gravity.CENTER));
        }
        boolean complete = dotColor == Phase2Tokens.DONE_FG && !active && !hollow;
        TextView dot = a.label(complete ? "✓" : "", 10, MainActivity.WHITE, true);
        dot.setPadding(0, 0, 0, 0);
        dot.setGravity(Gravity.CENTER);
        int dotSize = a.dp(complete ? 14 : active ? 10 : 8);
        if (hollow) a.outline(dot, MainActivity.WHITE, dotColor, 5);
        else a.round(dot, dotColor, 7);
        nodeWrap.addView(dot, new FrameLayout.LayoutParams(dotSize, dotSize, Gravity.CENTER));
        rail.addView(nodeWrap, a.dp(22), a.dp(20));
        if (!last) {
            View line = new View(a) {
                final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                @Override protected void onDraw(android.graphics.Canvas canvas) {
                    paint.setColor(complete ? Phase2Tokens.DONE_BORDER : Phase2Tokens.TIMELINE_LINE);
                    paint.setStrokeWidth(a.dp(3) / 2f);
                    canvas.drawLine(getWidth() / 2f, 0, getWidth() / 2f, getHeight(), paint);
                }
            };
            rail.addView(line, a.dp(22), a.dp(title.isEmpty() ? 42 : 36));
        }
        row.addView(rail, a.dp(22), WRAP_CONTENT);
        a.gap(row, 10);
        LinearLayout content = a.box(false, 0);
        if (!title.isEmpty()) {
            content.addView(a.label(title, active ? 14 : 13,
                    hollow ? Phase2Tokens.TIMELINE_IDLE : complete ? dotColor : active ? MainActivity.INK : MainActivity.MUTED, active || complete));
        }
        if (!desc.isEmpty()) {
            content.addView(a.label(desc, title.isEmpty() ? (active ? 14 : 13) : 12,
                    hollow ? Phase2Tokens.TIMELINE_IDLE : active && !title.isEmpty() ? dotColor : active ? MainActivity.INK : MainActivity.MUTED,
                    active && title.isEmpty()));
        }
        if (!time.isEmpty()) {
            TextView tv = a.label(time, 12, Phase2Tokens.TIMELINE_IDLE, false);
            tv.setFontFeatureSettings("tnum");
            content.addView(tv);
        }
        content.setPadding(0, 0, 0, last ? 0 : a.dp(title.isEmpty() ? 14 : 6));
        a.flex(row, content);
        parent.addView(row, MATCH_PARENT, WRAP_CONTENT);
    }

    static void confirmDialog(MainActivity a, String title, String msg, String neg, String pos, boolean danger, Runnable onYes) {
        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(a)
                .setTitle(title).setMessage(msg)
                .setNegativeButton(neg, null)
                .setPositiveButton(pos, (d, w) -> onYes.run()).show();
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setTextColor(danger ? MainActivity.RED : MainActivity.GREEN);
    }
}
