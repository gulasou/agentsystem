package cn.songyu.mall;

import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.DateTimeException;
import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.UUID;

import static android.view.ViewGroup.LayoutParams.*;
import static cn.songyu.mall.Api.json;
import static cn.songyu.mall.MainActivity.*;
import static cn.songyu.mall.Phase2Tokens.*;

final class CashierScreens {
    static final String CASHIER = "松屿收银台";
    static final String PAY_RESULT = "支付结果";
    static final String WX = "WECHAT_PAY", ALI = "ALIPAY", SANDBOX = "SANDBOX";
    private static final int MAX_RECHECKS = 3;

    private static String path(MainActivity a) {
        return a.api.shop + "/orders/" + Uri.encode(a.p2.payOrderNo);
    }

    static void openCashier(MainActivity a, boolean forceNewKey) {
        if (a.order == null || a.busy) return;
        Phase2State p = a.p2;
        String number = a.order.optString("order_no");
        if (forceNewKey || !number.equals(p.payOrderNo)) {
            p.payOrderNo = number;
            p.provider = p.payRequestId = "";
            p.intent = null;
        }
        p.payError = p.payOutcome = "";
        p.payResult = null;
        p.awaitingReturn = p.syncing = false;
        p.sandboxOutcome = "SUCCEEDED";
        if (expired(a.order, "payment_deadline_at")) { result(a, "CLOSED"); return; }
        int current = a.beginPage(CASHIER, () -> openCashier(a, false), false);
        a.request(path(a) + "/payment", null, data -> {
            if (current != a.navigation) return;
            a.reading = false;
            String status = data.optString("order_status");
            if ("CANCELED".equals(status)) { result(a, "CLOSED"); return; }
            if (!"PENDING_PAYMENT".equals(status)) { a.loadOrder(number); return; }
            channels(p, data.optJSONArray("available_channels"));
            a.render();
        }, e -> { if (a.navigation == current) a.failedPage(e); });
    }

    static void channels(Phase2State p, JSONArray options) {
        p.channels.clear();
        p.recommended = "";
        for (int i = 0; options != null && i < options.length(); i++) {
            JSONObject option = options.optJSONObject(i);
            if (option == null || !option.optBoolean("enabled")) continue;
            String id = option.optString("provider");
            boolean sandbox = SANDBOX.equals(id);
            if (sandbox && !BuildConfig.DEBUG) continue;
            if (!sandbox && (option.optBoolean("is_sandbox") || !(WX.equals(id) || ALI.equals(id)))) continue;
            p.channels.put(id, name(id));
            if (option.optBoolean("recommended") && p.recommended.isEmpty()) p.recommended = id;
        }
        if (!p.channels.containsKey(p.provider)) {
            String first = p.channels.isEmpty() ? "" : p.channels.keySet().iterator().next();
            select(p, p.recommended.isEmpty() ? first : p.recommended);
        }
    }

    private static void select(Phase2State p, String provider) {
        if (provider.equals(p.provider)) return;
        p.provider = provider;
        p.payRequestId = UUID.randomUUID().toString();
        p.intent = null;
        p.sandboxOutcome = "SUCCEEDED";
    }

    static String name(String provider) {
        if (WX.equals(provider)) return "微信支付";
        if (ALI.equals(provider)) return "支付宝";
        return BuildConfig.DEBUG && SANDBOX.equals(provider) ? "沙箱演练支付" : "在线支付";
    }

    static String refundRoute(JSONObject transaction) {
        String provider = str(transaction, "provider");
        if (WX.equals(provider) || ALI.equals(provider) || (BuildConfig.DEBUG && SANDBOX.equals(provider)))
            return "原路退回 · " + name(provider);
        return "原路退回";
    }

    private static long deadline(JSONObject data, String key) {
        try { return OffsetDateTime.parse(str(data, key)).toInstant().toEpochMilli(); }
        catch (DateTimeException e) { return 0; }
    }

    private static boolean expired(JSONObject data, String key) {
        long time = deadline(data, key);
        return time > 0 && time <= System.currentTimeMillis();
    }

    static void renderCashier(MainActivity a) {
        if (a.order == null) { a.go(2); return; }
        Phase2State p = a.p2;
        long payable = a.order.optLong("payable_cents");
        if (BuildConfig.DEBUG && p.channels.containsKey(SANDBOX)) {
            LinearLayout notice = a.box(true, 10);
            a.outline(notice, SANDBOX_BG, SANDBOX_BORDER, 12);
            notice.addView(Phase2Ui.sandboxBadge(a, "DEBUG"));
            a.gap(notice, 8);
            a.flex(notice, a.label("当前为调试环境，已开放沙箱演练通道。正式版仅展示真实支付渠道。", 12, SANDBOX_FG, false));
            a.page.addView(notice);
            a.gap(a.page, 12);
        }
        LinearLayout amount = a.card();
        amount.setGravity(Gravity.CENTER_HORIZONTAL);
        int qty = 0;
        JSONArray items = a.order.optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++) qty += items.optJSONObject(i).optInt("qty", 1);
        amount.addView(a.label("订单号 " + p.payOrderNo + (qty > 0 ? " · 共 " + qty + " 件商品" : ""), 12, MUTED, false), WRAP_CONTENT, WRAP_CONTENT);
        amount.addView(a.amount(payable, 32, false), WRAP_CONTENT, WRAP_CONTENT);
        long end = deadline(a.order, "payment_deadline_at");
        if (end > 0) {
            a.gap(amount, 10);
            TextView timer = a.tag("", AMBER, WARN);
            timer.setFontFeatureSettings("tnum");
            amount.addView(timer, WRAP_CONTENT, a.dp(26));
            a.tick = () -> {
                long seconds = remainingSeconds(end, System.currentTimeMillis());
                if (seconds == 0 && !a.busy) { result(a, "CLOSED"); return; }
                timer.setText(String.format(Locale.ROOT, "请在 %02d:%02d 内完成支付", seconds / 60, seconds % 60));
                a.handler.postDelayed(a.tick, 1000);
            };
            a.handler.post(a.tick);
        }
        LinearLayout methods = a.card();
        methods.setTag("channels");
        methods.addView(a.label("选择支付方式", 14, INK, true));
        for (String id : p.channels.keySet()) {
            boolean picked = id.equals(p.provider);
            a.gap(methods, 10);
            LinearLayout option = a.box(true, 12);
            option.setMinimumHeight(a.dp(64));
            a.outline(option, picked ? TINT : WHITE, picked ? GREEN : LINE, 14);
            if (picked) ((GradientDrawable) option.getBackground()).setStroke(Math.round(a.dp(3) / 2f), GREEN);
            icon(a, option, id, 32);
            LinearLayout col = a.box(false, 0), title = a.box(true, 0);
            title.addView(a.label(p.channels.get(id), 14, INK, true));
            a.gap(title, 6);
            if (BuildConfig.DEBUG && SANDBOX.equals(id)) title.addView(Phase2Ui.sandboxBadge(a, "仅非生产"));
            else if (p.recommended.equals(id)) {
                TextView badge = Phase2Ui.badge(a, "推荐", LIGHT, PAID_BORDER, GREEN);
                badge.setTextSize(10);
                badge.setPadding(a.dp(6), 0, a.dp(6), 0);
                title.addView(badge, WRAP_CONTENT, a.dp(18));
            }
            col.addView(title);
            String hint = WX.equals(id) ? "支持微信零钱及绑定银行卡快捷支付" : ALI.equals(id)
                    ? "安全快捷支付，支持余额、花呗及银行卡" : BuildConfig.DEBUG ? "仅用于调试联调，不会产生真实扣款" : "";
            col.addView(a.label(hint, 12, MUTED, false));
            a.flex(option, col);
            TextView radio = a.label(picked ? "✓" : "", 12, WHITE, true);
            radio.setPadding(0, 0, 0, 0);
            radio.setGravity(Gravity.CENTER);
            if (picked) a.round(radio, GREEN, 10);
            else a.outline(radio, WHITE, GHOST_BORDER, 10);
            option.addView(radio, a.dp(20), a.dp(20));
            option.setTag("channel");
            option.setSelected(picked);
            if (a.busy) { option.setEnabled(false); option.setAlpha(.6f); }
            else option.setOnClickListener(v -> { if (!a.busy) { select(p, id); a.render(); } });
            methods.addView(option);
        }
        if (BuildConfig.DEBUG && SANDBOX.equals(p.provider)) {
            a.gap(methods, 8);
            LinearLayout modes = a.box(true, 0);
            for (String mode : new String[]{"SUCCEEDED", "FAILED", "PENDING"}) {
                String label = mode.equals("FAILED") ? "模拟失败" : mode.equals("PENDING") ? "延迟回调" : "模拟成功";
                TextView chip = a.tag(label, p.sandboxOutcome.equals(mode) ? LIGHT : WHITE, GREEN);
                if (!a.busy) chip.setOnClickListener(v -> { p.sandboxOutcome = mode; a.render(); });
                a.flex(modes, chip);
            }
            methods.addView(modes);
        }
        LinearLayout bar = Phase2Ui.stickyBar(a);
        if (p.channels.isEmpty()) {
            methods.addView(a.label("暂时没有可用的支付方式，请稍后刷新。", 13, MUTED, false));
            bar.addView(a.button("刷新支付方式", true, () -> openCashier(a, false)));
            return;
        }
        String label = ALI.equals(p.provider) ? "支付宝支付" : name(p.provider);
        bar.setTag("payAction");
        if (a.busy) {
            launching(a, bar);
        } else bar.addView(a.button(label + " " + money(payable), true, () -> submit(a)), MATCH_PARENT, a.dp(44));
    }

    private static void icon(MainActivity a, LinearLayout row, String id, int size) {
        boolean wx = WX.equals(id), ali = ALI.equals(id);
        TextView mark = a.label(ali ? "支" : wx ? "" : "测", size / 2, wx || ali ? WHITE : SANDBOX_FG, true);
        mark.setPadding(0, 0, 0, 0);
        mark.setGravity(Gravity.CENTER);
        if (wx) mark.setForeground(a.getDrawable(R.drawable.pay_chat));
        a.round(mark, wx ? 0xff07c160 : ali ? 0xff1677ff : SANDBOX_BG, size == 32 ? 9 : 5);
        row.addView(mark, a.dp(size), a.dp(size));
        a.gap(row, size == 32 ? 10 : 6);
    }

    private static void launching(MainActivity a, LinearLayout bar) {
        bar.removeAllViews();
        LinearLayout loading = a.box(true, 0);
        loading.setGravity(Gravity.CENTER);
        a.round(loading, GREEN, 24);
        loading.addView(Phase2Ui.spinner(a, WHITE), a.dp(15), a.dp(15));
        a.gap(loading, 8);
        loading.addView(a.label("正在拉起" + name(a.p2.provider) + "…", 14, WHITE, true));
        bar.addView(loading, MATCH_PARENT, a.dp(44));
    }

    private static void submit(MainActivity a) {
        Phase2State p = a.p2;
        if (a.busy || !p.channels.containsKey(p.provider)) return;
        if (expired(a.order, "payment_deadline_at")) { result(a, "CLOSED"); return; }
        if (p.payRequestId.isEmpty()) p.payRequestId = UUID.randomUUID().toString();
        p.lastPayRequestId = p.payRequestId;
        a.busy = true;
        a.root.findViewWithTag("back").setEnabled(false);
        LinearLayout methods = a.root.findViewWithTag("channels");
        for (int i = 0; i < methods.getChildCount(); i++) {
            android.view.View option = methods.getChildAt(i);
            if (!"channel".equals(option.getTag())) continue;
            option.setAlpha(.6f);
            option.setEnabled(false);
            option.setClickable(false);
        }
        launching(a, a.root.findViewWithTag("payAction"));
        int current = a.navigation;
        a.request(path(a) + "/payment-intents", json("client_request_id", p.payRequestId, "provider", p.provider), intent -> {
            if (current != a.navigation) return;
            p.intent = intent;
            if (!p.provider.equals(str(intent, "provider"))) { result(a, "FAILED"); return; }
            if (BuildConfig.DEBUG && SANDBOX.equals(p.provider) && intent.optBoolean("sandbox_enabled")) {
                if ("PENDING".equals(p.sandboxOutcome)) { result(a, "MANUAL"); return; }
                a.request("/api/v1/sandbox/payments/" + Uri.encode(intent.optString("intent_id")) + "/simulate",
                        json("outcome", p.sandboxOutcome), data -> {
                    if (current != a.navigation) return;
                    p.payResult = data;
                    result(a, "CANCELED".equals(str(data, "order_status")) ? "CLOSED" : str(data, "status"));
                }, e -> failure(a, current, e));
                return;
            }
            JSONObject params = intent.optJSONObject("client_pay_params");
            if (!p.provider.equals(str(params, "channel")) || str(params, "out_trade_no").isEmpty()
                    || deadline(params, "expires_at") == 0 || str(params, "scheme_url").isEmpty()
                    || (ALI.equals(p.provider) ? str(params, "order_string").isEmpty() : str(params, "prepay_id").isEmpty())) {
                result(a, "FAILED");
                return;
            }
            if (expired(params, "expires_at")) { result(a, "CLOSED"); return; }
            PaymentChannelLauncher.Result launched = a.launcher.launch(a, p.provider, params);
            if (launched == PaymentChannelLauncher.Result.LAUNCHED) p.awaitingReturn = true;
            else result(a, launched.name());
        }, e -> failure(a, current, e));
    }

    private static void failure(MainActivity a, int current, Api.Failure e) {
        if (current != a.navigation) return;
        if ("ORDER_PAYMENT_EXPIRED".equals(e.code)) { result(a, "CLOSED"); return; }
        a.busy = false;
        a.render();
        if (NetworkIssue.from(e) != null) a.error(e, () -> submit(a));
        else {
            if (e.status >= 400 && e.status < 500) a.p2.payRequestId = "";
            a.toast(errorMessage(e));
        }
    }

    static void returned(MainActivity a) {
        a.p2.awaitingReturn = false;
        a.p2.rechecks = 0;
        a.busy = false;
        sync(a, true);
    }

    private static void sync(MainActivity a, boolean automatic) {
        Phase2State p = a.p2;
        if (p.syncing) return;
        p.syncing = true;
        p.payError = "";
        p.payOutcome = "PENDING";
        a.show(PAY_RESULT);
        int current = a.navigation;
        a.request(path(a) + "/payment/sync", json(), data -> {
            if (current != a.navigation) return;
            p.syncing = false;
            p.payResult = data;
            String status = str(data, "payment_status");
            if ("CANCELED".equals(str(data, "order_status")) || "CLOSED".equals(status)) result(a, "CLOSED");
            else if ("SUCCEEDED".equals(status)) {
                result(a, "SUCCEEDED");
                int receipt = a.navigation;
                // Sync confirms settlement but only the matching transaction carries its timestamp.
                String trade = str(data, "provider_trade_no");
                if (!trade.isEmpty() && str(data, "paid_at").isEmpty()) {
                    a.request(path(a) + "/payment", null, payment -> {
                        if (receipt != a.navigation) return;
                        JSONArray rows = payment.optJSONArray("transactions");
                        for (int i = 0; rows != null && i < rows.length(); i++) {
                            JSONObject row = rows.optJSONObject(i);
                            if (trade.equals(str(row, "provider_trade_no"))) {
                                put(data, "paid_at", str(row, "paid_at"));
                                a.render();
                                break;
                            }
                        }
                    }, ignored -> {});
                }
                a.handler.postDelayed(() -> {
                    if (receipt == a.navigation) a.loadOrder(p.payOrderNo);
                }, 5000);
            } else if ("FAILED".equals(status)) result(a, "FAILED");
            else if (automatic && "PENDING".equals(status) && p.rechecks < MAX_RECHECKS) {
                a.render();
                a.handler.postDelayed(() -> {
                    if (current != a.navigation) return;
                    p.rechecks++;
                    sync(a, true);
                }, 2000);
            } else result(a, "MANUAL");
        }, e -> {
            if (current != a.navigation) return;
            p.syncing = false;
            p.payError = "暂时无法核对支付结果，请稍后刷新。如已扣款，请勿重复支付。";
            result(a, "MANUAL");
        });
    }

    private static void result(MainActivity a, String outcome) {
        a.busy = false;
        a.p2.payOutcome = outcome;
        if ("CLOSED".equals(outcome) || "SUCCEEDED".equals(outcome) || "FAILED".equals(outcome))
            a.p2.payRequestId = "";
        a.show(PAY_RESULT);
    }

    static void renderPayResult(MainActivity a) {
        Phase2State p = a.p2;
        String outcome = p.payOutcome, number = p.payOrderNo;
        boolean success = "SUCCEEDED".equals(outcome), closed = "CLOSED".equals(outcome);
        boolean pending = "PENDING".equals(outcome), manual = "MANUAL".equals(outcome);
        boolean missing = "NO_APP".equals(outcome), canceled = "CANCELED".equals(outcome);
        boolean warm = missing || pending || manual;
        String alternate = WX.equals(p.provider) ? ALI : WX;
        String provider = str(p.payResult, "provider");
        if (provider.isEmpty()) provider = p.provider;
        LinearLayout hero = a.card();
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        hero.setPadding(a.dp(20), a.dp(28), a.dp(20), a.dp(28));
        int color = success ? DONE_FG : closed ? RED : warm ? WARN : REFUND_FG;
        int bg = success ? DONE_BG : closed ? PINK : warm ? AMBER : CANCEL_BG;
        int border = success ? DONE_BORDER : closed ? FAIL_BORDER : warm ? HOLD_BORDER : REFUND_BORDER;
        if (pending) {
            ImageView spinner = Phase2Ui.spinner(a, WARN);
            spinner.setPadding(a.dp(12), a.dp(12), a.dp(12), a.dp(12));
            a.outline(spinner, bg, border, 28);
            hero.addView(spinner, a.dp(56), a.dp(56));
        } else if (closed) {
            ImageView clock = new ImageView(a);
            clock.setImageResource(R.drawable.timeout_clock);
            clock.setContentDescription("支付超时");
            clock.setPadding(a.dp(17), a.dp(17), a.dp(17), a.dp(17));
            a.outline(clock, bg, border, 28);
            hero.addView(clock, a.dp(56), a.dp(56));
        } else {
            TextView circle = a.label(success ? "✓" : warm ? "i" : "×", 26, color, true);
            circle.setGravity(Gravity.CENTER);
            a.outline(circle, bg, border, 28);
            hero.addView(circle, a.dp(56), a.dp(56));
        }
        a.gap(hero, 12);
        String title, note;
        String left = "返回订单", right = "继续支付";
        Runnable back = () -> a.loadOrder(number), action = () -> openCashier(a, false);
        if (success) {
            title = "支付成功";
            note = "款项已到账，可在订单详情中查看履约进度。";
            left = "返回商城";
            back = () -> a.go(0);
            right = "查看订单详情";
            action = () -> a.loadOrder(number);
        } else if (closed) {
            title = "订单支付已超时";
            note = p.payResult != null && p.payResult.optJSONObject("late_payment") != null
                    ? "订单已关闭，系统已记录迟到扣款并安排原路退回，请勿重复支付。"
                    : "支付已超时，订单已自动取消并释放库存。若您刚完成扣款，系统将自动核对并原路退回，请放心。";
            left = "返回商城";
            back = () -> a.go(0);
            right = "查看订单详情";
            action = () -> a.loadOrder(number);
        } else if (missing) {
            String app = WX.equals(p.provider) ? "微信" : "支付宝";
            title = "未检测到" + app + "客户端";
            note = "请安装" + app + "后重试，或选择其他可用方式付款。订单库存仍为您保留。";
            if (p.channels.containsKey(alternate)) {
                left = "切换" + name(alternate) + (ALI.equals(alternate) ? "支付" : "");
                back = () -> { select(p, alternate); a.show(CASHIER); };
            }
            right = "重新拉起";
            action = () -> { a.show(CASHIER); submit(a); };
        } else if (pending || manual) {
            title = pending ? "正在核对支付结果" : "支付结果待确认";
            note = pending ? "已返回松屿商城，正在向支付渠道查询到账状态，请稍候，勿重复支付。"
                    : p.payError.isEmpty() ? "核对耗时较长，请稍后手动刷新。如已扣款，请勿重复支付。" : p.payError;
            right = p.syncing ? "正在核对…" : "立即刷新状态";
            action = () -> sync(a, false);
        } else {
            title = canceled ? "您已取消本次支付" : "支付未完成";
            note = "订单将保留至倒计时结束，您可继续支付或更换方式。如已扣款，请先核对订单。";
            if (!canceled) right = "重新支付";
        }
        hero.addView(a.label(title, 19, INK, true), WRAP_CONTENT, WRAP_CONTENT);
        if (success) hero.addView(a.amount(a.order.optLong("payable_cents"), 28, false), WRAP_CONTENT, WRAP_CONTENT);
        TextView detail = a.label(note, 13, MUTED, false);
        detail.setGravity(Gravity.CENTER);
        detail.setLineSpacing(0, 1.4f);
        hero.addView(detail);
        if (pending) {
            a.gap(hero, 12);
            hero.addView(a.tag("主动查单中 · 第 " + Math.max(1, p.rechecks) + "/3 次核对", AMBER, WARN), WRAP_CONTENT, WRAP_CONTENT);
        }
        if (manual) {
            a.gap(hero, 12);
            hero.addView(Phase2Ui.ghostButton(a, "我已取消支付", () -> result(a, "CANCELED")));
        }
        LinearLayout receipt = a.card();
        a.pair(receipt, "订单号", number);
        if (!provider.isEmpty()) {
            LinearLayout row = a.box(true, 0);
            a.flex(row, a.label("支付方式", 13, MUTED, false));
            if (WX.equals(provider) || ALI.equals(provider)) icon(a, row, provider, 18);
            row.addView(a.label(name(provider), 14, INK, true));
            receipt.addView(row);
        }
        if (success) {
            String trade = str(p.payResult, "provider_trade_no");
            if (trade.isEmpty()) trade = str(p.payResult, "txn_id");
            if (!trade.isEmpty()) {
                Phase2Ui.receipt(a, receipt, "交易号", trade, "复制单号", true).setSingleLine();
            }
            String paid = str(p.payResult, "paid_at");
            if (!paid.isEmpty()) a.pair(receipt, "支付时间", a.localTime(paid));
            a.pair(receipt, "订单状态", a.statusName(str(p.payResult, "order_status")));
            if (p.payResult.optBoolean("synced_from_provider")) receipt.addView(a.label("支付渠道已核实到账", 12, DONE_FG, false));
            OrderDetailScreen.duplicatePayment(a, p.payResult, null);
        } else a.pair(receipt, "应付金额", money(a.order.optLong("payable_cents")));
        LinearLayout bar = Phase2Ui.stickyBar(a);
        Phase2Ui.addWeighted(a, bar, missing || success ? Phase2Ui.softButton(a, left, back)
                : Phase2Ui.ghostButton(a, left, back), missing ? 1.15f : .95f, false);
        a.gap(bar, 10);
        Phase2Ui.addWeighted(a, bar, Phase2Ui.solidButton(a, right, action, !p.syncing), missing ? 1.05f : 1.25f, false);
    }
}
