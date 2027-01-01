package cn.songyu.mall;

import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import org.json.JSONException;

import static android.view.ViewGroup.LayoutParams.*;
import static cn.songyu.mall.MainActivity.*;
import static cn.songyu.mall.Phase2Tokens.*;

final class DebugEnvScreen {
    static final String TITLE = "开发者环境";
    private static final String[] LABELS = {"127.0.0.1:8075", "10.0.2.2:8075", "预发 HTTPS", "生产 HTTPS"};
    private static final String[] URLS = {"http://127.0.0.1:8075", "http://10.0.2.2:8075",
            "https://staging.songyu.example", "https://api.songyu.example"};
    private static final String[] PATHS = {"/healthz", "/readyz"};
    private final MainActivity activity;
    private final TextView[] presets = new TextView[4];
    private final LinearLayout[] results = new LinearLayout[2];
    private TextView save, check, hint;
    private EditText input;
    private int pending;

    DebugEnvScreen(MainActivity activity) { this.activity = activity; }

    private static String category(String base) {
        if (URLS[2].equals(base)) return LABELS[2];
        if (URLS[3].equals(base)) return LABELS[3];
        return base.startsWith("https://") ? "自定义 HTTPS" : "本机回环";
    }

    static void entry(MainActivity activity) {
        activity.gap(activity.page, 16);
        LinearLayout card = activity.card(), row = activity.box(true, 0);
        activity.outline(card, SANDBOX_BG, SANDBOX_BORDER, 14);
        row.addView(activity.label("开发者环境（Debug）", 15, SANDBOX_FG, true));
        activity.gap(row, 6);
        row.addView(Phase2Ui.sandboxBadge(activity, "DEBUG"));
        String base = activity.api.baseUrl;
        activity.flex(row, new View(activity));
        View dot = new View(activity);
        activity.round(dot, URLS[2].equals(base) ? WARN : URLS[3].equals(base) ? DONE_FG : SANDBOX_FG, 4);
        row.addView(dot, activity.dp(8), activity.dp(8));
        activity.gap(row, 8);
        row.addView(activity.label(">", 15, SANDBOX_FG, true));
        card.addView(row);
        card.addView(activity.label(category(base) + " · " + base, 12, SANDBOX_FG, false));
        card.setOnClickListener(view -> activity.show(TITLE));
    }

    void render() {
        String base = activity.api.baseUrl;
        LinearLayout current = activity.card(), header = activity.box(true, 0);
        activity.flex(header, activity.label("当前服务地址", 13, MUTED, true));
        header.addView(URLS[2].equals(base) ? Phase2Ui.badge(activity, LABELS[2], AMBER, HOLD_BORDER, WARN)
                : URLS[3].equals(base) ? Phase2Ui.badge(activity, LABELS[3], DONE_BG, DONE_BORDER, DONE_FG)
                : Phase2Ui.sandboxBadge(activity, category(base)));
        current.addView(header);
        activity.gap(current, 8);
        TextView address = activity.label(base, 13, INK, true);
        address.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        activity.round(address, 0xfffaf9f5, 10);
        address.setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8));
        current.addView(address);

        LinearLayout form = activity.card();
        form.addView(activity.label("预设环境", 14, INK, true));
        for (int index = 0; index < presets.length; index += 2) {
            activity.gap(form, 8);
            LinearLayout row = activity.box(true, 0);
            for (int position = index; position < index + 2; position++) {
                String value = URLS[position];
                TextView chip = activity.tag(LABELS[position], WHITE, GREEN);
                chip.setOnClickListener(view -> input.setText(value));
                presets[position] = chip;
                if (position != index) activity.gap(row, 8);
                row.addView(chip, new LinearLayout.LayoutParams(0, activity.dp(32), 1));
            }
            form.addView(row);
        }
        activity.gap(form, 12);
        form.addView(activity.label("自定义服务地址", 14, INK, true));
        LinearLayout field = activity.box(true, 0);
        input = new EditText(activity);
        input.setContentDescription("服务地址");
        input.setSingleLine();
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setTypeface(Typeface.MONOSPACE);
        input.setTextSize(13);
        input.setTextColor(INK);
        input.setBackground(null);
        input.setPadding(activity.dp(10), 0, 0, 0);
        field.addView(input, new LinearLayout.LayoutParams(0, MATCH_PARENT, 1));
        TextView clear = activity.button("×", false, () -> input.setText(""));
        clear.setContentDescription("清空");
        clear.setBackground(null);
        field.addView(clear);
        form.addView(field, MATCH_PARENT, activity.dp(46));
        hint = activity.label("", 12, MUTED, false);
        form.addView(hint);

        LinearLayout probes = activity.card(), row = activity.box(true, 0);
        activity.flex(row, activity.label("连通性自检", 15, INK, true));
        check = activity.button("立即检测", false, this::probe);
        check.setTextSize(12);
        check.setPadding(activity.dp(11), 0, activity.dp(11), 0);
        row.addView(check, WRAP_CONTENT, activity.dp(30));
        probes.addView(row);
        for (int index = 0; index < results.length; index++) {
            activity.gap(probes, 8);
            results[index] = activity.box(false, 10);
            probes.addView(results[index]);
        }
        TextView guidance = activity.label("请先修正上方服务地址，校验通过后方可发起连通性自检", 11, FAINT, false);
        probes.addView(guidance);
        LinearLayout bar = Phase2Ui.stickyBar(activity);
        Phase2Ui.addWeighted(activity, bar, Phase2Ui.ghostButton(activity, "恢复默认", () -> apply(true)), .95f, false);
        activity.gap(bar, 10);
        save = activity.button("保存并生效", true, () -> apply(false));
        Phase2Ui.addWeighted(activity, bar, save, 1.35f, false);
        watch(input, value -> {
            boolean valid = ServiceUrl.valid(value);
            activity.outline(field, WHITE, LINE, 12);
            if (!valid) ((GradientDrawable) field.getBackground()).setStroke(Math.round(activity.dp(3) / 2f), RED);
            hint.setTextColor(valid ? MUTED : RED);
            boolean http = value.startsWith("http://");
            hint.setText(valid ? (http ? "当前为本机回环 HTTP（仅调试构建可用）" : "将使用 HTTPS 安全连接")
                    : http ? "非本机回环地址必须使用 HTTPS，已拦截不安全的明文 HTTP（Release 强制校验）" : "请输入有效的 HTTPS 服务地址");
            for (int index = 0; index < presets.length; index++) {
                boolean picked = URLS[index].equals(value);
                activity.outline(presets[index], picked ? LIGHT : WHITE, picked ? GREEN : LINE, 16);
            }
            enable(save, valid);
            enable(check, valid && pending == 0);
            guidance.setVisibility(valid ? View.GONE : View.VISIBLE);
            for (int index = 0; index < results.length; index++) result(index, "待检测", MUTED, READONLY_BG, LINE);
        });
        input.setText(base);
    }

    private void enable(TextView button, boolean enabled) {
        button.setEnabled(enabled);
        button.setClickable(enabled);
        button.setTextColor(enabled ? (button == save ? WHITE : GREEN) : 0xff55645d);
        if (enabled) activity.round(button, button == save ? GREEN : LIGHT, 24);
        else activity.outline(button, 0xffe6ece8, 0xffd2dbd5, 24);
    }

    private void result(int index, String message, int color, int background, int border) {
        LinearLayout card = results[index], row = activity.box(true, 0);
        card.removeAllViews();
        activity.outline(card, background, border, 12);
        View dot = new View(activity);
        activity.round(dot, color, 4);
        row.addView(dot, activity.dp(8), activity.dp(8));
        activity.gap(row, 8);
        TextView path = activity.label("GET " + PATHS[index], 13, INK, true);
        path.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        activity.flex(row, path);
        TextView status = activity.label(message, 12, color, true);
        status.setTypeface(Typeface.DEFAULT);
        status.setFontFeatureSettings("tnum");
        status.setSingleLine();
        row.addView(status);
        card.addView(row);
        if (color == RED) {
            TextView summary = activity.label(index == 1 && message.contains(" · 503 · ")
                    ? "服务依赖未就绪（数据库或上游通道检查未通过），请核对后端就绪配置后重试"
                    : "服务暂时无法连接，请检查地址与网络后重试", 11, FAIL_SUB, false);
            summary.setPadding(activity.dp(16), activity.dp(6), 0, 0);
            summary.setLineSpacing(0, 1.4f);
            card.addView(summary);
        }
    }

    static String elapsed(long nanos) {
        return " · " + (nanos < 1_000_000 ? "<1" : nanos / 1_000_000) + " ms";
    }

    void complete(int position, String reason, long nanos) {
        if (reason.isEmpty()) result(position, "正常" + elapsed(nanos), DONE_FG, DONE_BG, DONE_BORDER);
        else result(position, "失败 · " + reason + elapsed(nanos), RED, PINK, FAIL_BORDER);
    }

    private void probe() {
        String base = input.getText().toString();
        if (!ServiceUrl.valid(base) || pending != 0) return;
        enable(check, false);
        check.setText("检测中…");
        pending = PATHS.length;
        for (int index = 0; index < PATHS.length; index++) {
            result(index, "检测中…", MUTED, READONLY_BG, LINE);
            int position = index;
            activity.network.execute(() -> {
                long start = System.nanoTime();
                String error = "";
                try {
                    String state = new Api("", "", base).call("GET", PATHS[position], null, "").optString("status");
                    if (!(position == 0 ? "ok" : "ready").equals(state)) error = "服务未就绪";
                } catch (IOException | JSONException exception) {
                    Api.Failure failure = Api.Failure.from(exception);
                    error = failure.status > 0 ? String.valueOf(failure.status) : "连接异常";
                }
                long duration = System.nanoTime() - start;
                String reason = error;
                activity.handler.post(() -> {
                    if (base.contentEquals(input.getText())) complete(position, reason, duration);
                    if (--pending == 0) {
                        check.setText("立即检测");
                        enable(check, ServiceUrl.valid(input.getText().toString()));
                    }
                });
            });
        }
    }

    private void apply(boolean reset) {
        String value = reset ? BuildConfig.API_BASE_URL : input.getText().toString();
        if (!ServiceUrl.SWITCH || !ServiceUrl.valid(value)) return;
        var edit = activity.prefs.edit().clear();
        if (!reset) edit.putString(ServiceUrl.KEY, value);
        edit.apply();
        activity.clearSession();
        activity.resume = "";
        activity.openStore("");
        activity.toast(reset ? "已恢复默认服务环境，请重新登录" : "已切换服务环境，请重新登录");
    }
}
