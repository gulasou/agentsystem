package cn.songyu.mall;

import android.view.Gravity;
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

final class CashierScreens {
    static final String CASHIER = "松屿收银台";
    static final String PAY_RESULT = "支付结果";

    static void openCashier(MainActivity a, boolean forceNewKey) {
        if (a.order == null) return;
        String orderNo = a.order.optString("order_no");
        if (forceNewKey || !orderNo.equals(a.p2.payOrderNo)) {
            a.p2.payOrderNo = orderNo;
            a.p2.payRequestId = "";
            a.p2.intent = null;
            a.p2.payResult = null;
            a.p2.payOutcome = "";
        }
        a.p2.payError = "";
        a.show(CASHIER);
    }

    static String ensurePayRequestId(MainActivity a, String orderNo) {
        if (!orderNo.equals(a.p2.payOrderNo) || a.p2.payRequestId.isEmpty()) {
            a.p2.payOrderNo = orderNo;
            a.p2.payRequestId = UUID.randomUUID().toString();
        }
        a.p2.lastPayRequestId = a.p2.payRequestId;
        return a.p2.payRequestId;
    }

    static long orderDeadlineMs(JSONObject order) {
        try {
            String d = Phase2Tokens.str(order, "payment_deadline_at");
            return d.isEmpty() ? 0 : OffsetDateTime.parse(d).toInstant().toEpochMilli();
        } catch (DateTimeException e) {
            return 0;
        }
    }

    static void renderCashier(MainActivity a) {
        if (a.order == null) { a.go(2); return; }
        String orderNo = a.order.optString("order_no");
        long payable = a.order.optLong("payable_cents");
        long deadline = orderDeadlineMs(a.order);
        boolean expired = deadline > 0 && MainActivity.remainingSeconds(deadline, System.currentTimeMillis()) == 0;
        if (expired) a.p2.payRequestId = "";
        int totalQty = 0;
        JSONArray items = a.order.optJSONArray("items");
        if (items != null) for (int i = 0; i < items.length(); i++) totalQty += items.optJSONObject(i).optInt("qty", 1);

        LinearLayout notice = a.box(true, 12);
        a.outline(notice, Phase2Tokens.SANDBOX_BG, Phase2Tokens.SANDBOX_BORDER, 12);
        notice.addView(Phase2Ui.sandboxBadge(a, "沙箱演示"));
        a.gap(notice, 8);
        a.flex(notice, a.label("沙箱测试环境 · 模拟支付不扣真实资金（仅模拟验签回调）", 12, Phase2Tokens.SANDBOX_FG, false));
        a.page.addView(notice, MATCH_PARENT, WRAP_CONTENT);
        a.gap(a.page, 12);

        LinearLayout amountCard = a.card();
        amountCard.setGravity(Gravity.CENTER_HORIZONTAL);
        amountCard.addView(a.label("订单号 " + orderNo + (totalQty > 0 ? " · 共 " + totalQty + " 件商品" : ""), 12, MUTED, false));
        amountCard.addView(a.amount(payable, 32, false));
        a.gap(amountCard, 6);
        TextView pill = a.label("", 12, expired ? RED : WARN, true);
        pill.setFontFeatureSettings("tnum");
        pill.setPadding(a.dp(12), a.dp(4), a.dp(12), a.dp(4));
        a.outline(pill, expired ? PINK : AMBER, expired ? Phase2Tokens.FAIL_BORDER : 0xfff0d5a8, 16);
        amountCard.addView(pill, WRAP_CONTENT, WRAP_CONTENT);
        a.timer = pill;
        if (expired) {
            pill.setText("支付已超时，订单已自动取消");
        } else if (deadline > 0) {
            a.tick = () -> {
                long sec = MainActivity.remainingSeconds(deadline, System.currentTimeMillis());
                if (sec > 0) {
                    pill.setText(String.format(Locale.ROOT, "请在 %02d:%02d 内完成支付", sec / 60, sec % 60));
                    a.handler.postDelayed(a.tick, 1000);
                } else {
                    pill.setText("支付已超时，订单已自动取消");
                    if (!a.busy && CASHIER.equals(a.screen)) a.render();
                }
            };
            a.handler.post(a.tick);
        }

        LinearLayout methods = a.card();
        methods.addView(a.label("选择支付方式", 14, INK, true));
        a.gap(methods, 8);
        String[][] options = {
                {"松屿沙箱钱包", "沙箱演示", "模拟支付成功（验签回调入账）"},
                {"沙箱模拟失败通道", "沙箱演示", "模拟支付失败，订单仍保留库存可重付"},
                {"沙箱延迟回调通道", "模拟通道", "模拟回调挂起，进入支付确认中状态"}
        };
        for (int i = 0; i < options.length; i++) {
            int idx = i;
            boolean picked = a.p2.payChannel == idx;
            LinearLayout opt = a.box(true, 12);
            opt.setMinimumHeight(a.dp(64));
            a.outline(opt, picked ? TINT : WHITE, picked ? GREEN : LINE, 14);
            if (expired || a.busy) opt.setAlpha(.55f);
            LinearLayout col = a.box(false, 0);
            LinearLayout titleRow = a.box(true, 0);
            titleRow.addView(a.label(options[i][0], 14, INK, true));
            a.gap(titleRow, 6);
            titleRow.addView(Phase2Ui.sandboxBadge(a, options[i][1]));
            col.addView(titleRow);
            col.addView(a.label(options[i][2], 12, MUTED, false));
            a.flex(opt, col);
            TextView radio = a.label(picked ? "✓" : "", 12, WHITE, true);
            radio.setGravity(Gravity.CENTER);
            if (picked) a.round(radio, GREEN, 10);
            else a.outline(radio, WHITE, Phase2Tokens.GHOST_BORDER, 10);
            opt.addView(radio, a.dp(20), a.dp(20));
            opt.setClickable(!expired && !a.busy);
            opt.setOnClickListener(v -> {
                if (!a.busy && !expired) { a.p2.payChannel = idx; a.render(); }
            });
            methods.addView(opt, MATCH_PARENT, WRAP_CONTENT);
            if (i < options.length - 1) a.gap(methods, 10);
        }

        if (!a.p2.payError.isEmpty()) {
            LinearLayout err = a.card();
            a.outline(err, PINK, Phase2Tokens.FAIL_BORDER, 12);
            err.addView(a.label(a.p2.payError, 13, RED, true));
        }

        LinearLayout bar = Phase2Ui.stickyBar(a);
        String btnTitle = expired ? "订单已超时" : "确认支付 " + MainActivity.money(payable);
        TextView submit = Phase2Ui.solidButton(a, btnTitle, () -> {}, !expired);
        bar.addView(submit, MATCH_PARENT, a.dp(44));
        submit.setOnClickListener(v -> {
            if (a.busy || expired || !submit.isEnabled()) return;
            submitPayment(a, submit, btnTitle, orderNo);
        });
    }

    static void submitPayment(MainActivity a, TextView submit, String originalTitle, String orderNo) {
        String reqId = ensurePayRequestId(a, orderNo);
        a.p2.payError = "";
        a.progress(submit, "正在确认支付结果…");
        int current = a.navigation;
        a.request(a.api.shop + "/orders/" + android.net.Uri.encode(orderNo) + "/payment-intents",
                json("client_request_id", reqId), intentData -> {
            if (a.navigation != current) { a.busy = false; return; }
            a.p2.intent = intentData;
            if (a.p2.payChannel == 2) {
                a.busy = false;
                a.p2.payResult = null;
                a.p2.payOutcome = "PENDING";
                a.show(PAY_RESULT);
                return;
            }
            String intentId = intentData.optString("intent_id");
            String outcome = a.p2.payChannel == 1 ? "FAILED" : "SUCCEEDED";
            a.request("/api/v1/sandbox/payments/" + android.net.Uri.encode(intentId) + "/simulate",
                    json("outcome", outcome), simData -> {
                if (a.navigation != current) { a.busy = false; return; }
                a.busy = false;
                a.p2.payResult = simData;
                String status = simData.optString("status");
                if ("SUCCEEDED".equals(status) && "PAID".equals(simData.optString("order_status"))) {
                    a.p2.payRequestId = "";
                    a.p2.payOutcome = "SUCCEEDED";
                    a.show(PAY_RESULT);
                } else if (status.startsWith("LATE_PAID")) {
                    a.p2.payRequestId = "";
                    a.toast("订单已超时取消，系统已安排迟到款原路退回");
                    a.loadOrder(orderNo);
                } else if ("FAILED".equals(status)) {
                    a.p2.payRequestId = "";
                    a.p2.payOutcome = "FAILED";
                    a.p2.payError = "沙箱模拟支付失败，订单库存仍为你保留，可重新发起支付";
                    a.show(PAY_RESULT);
                } else {
                    a.p2.payOutcome = "PENDING";
                    a.show(PAY_RESULT);
                }
            }, e -> handlePayFailure(a, submit, originalTitle, orderNo, e));
        }, e -> handlePayFailure(a, submit, originalTitle, orderNo, e));
    }

    static void handlePayFailure(MainActivity a, TextView submit, String originalTitle, String orderNo, Api.Failure e) {
        a.unlock(submit, originalTitle);
        String msg = Phase2Tokens.errorMessage(e);
        if ("ORDER_PAYMENT_EXPIRED".equals(e.code)) {
            a.p2.payRequestId = "";
            a.toast(msg);
            a.loadOrder(orderNo);
        } else if (NetworkIssue.from(e) != null) {
            a.error(e, submit::performClick);
        } else {
            if (e.status >= 400 && e.status < 500 && !e.code.isEmpty()) a.p2.payRequestId = "";
            a.p2.payError = msg;
            a.toast(msg);
            a.render();
        }
    }

    static void refreshPaymentStatus(MainActivity a, String orderNo) {
        if (a.busy) return;
        a.busy = true;
        a.request(a.api.shop + "/orders/" + android.net.Uri.encode(orderNo) + "/payment", null, data -> {
            a.busy = false;
            String orderStatus = data.optString("order_status");
            JSONArray txns = data.optJSONArray("transactions");
            JSONObject latest = (txns != null && txns.length() > 0) ? txns.optJSONObject(0) : null;
            if ("PAID".equals(orderStatus)) {
                a.p2.payOutcome = "SUCCEEDED";
                if (latest != null) a.p2.payResult = latest;
                a.render();
            } else if (latest != null && "FAILED".equals(latest.optString("status"))) {
                a.p2.payOutcome = "FAILED";
                a.p2.payRequestId = "";
                a.p2.payResult = latest;
                a.render();
            } else if ("CANCELED".equals(orderStatus)) {
                a.loadOrder(orderNo);
            } else {
                a.toast("支付结果仍在确认中，请稍后刷新");
            }
        }, e -> { a.busy = false; a.error(e, () -> refreshPaymentStatus(a, orderNo)); });
    }

    static void renderPayResult(MainActivity a) {
        String orderNo = a.order != null ? a.order.optString("order_no") : a.p2.payOrderNo;
        long paidCents = a.p2.payResult != null && a.p2.payResult.optLong("paid_cents") > 0
                ? a.p2.payResult.optLong("paid_cents")
                : (a.order != null ? a.order.optLong("payable_cents") : 0);
        String outcome = a.p2.payOutcome;
        LinearLayout hero = a.card();
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView circle = a.label("SUCCEEDED".equals(outcome) ? "✓" : "FAILED".equals(outcome) ? "✕" : "…",
                24, "SUCCEEDED".equals(outcome) ? Phase2Tokens.DONE_FG
                        : "FAILED".equals(outcome) ? RED : WARN, true);
        circle.setGravity(Gravity.CENTER);
        a.round(circle, "SUCCEEDED".equals(outcome) ? Phase2Tokens.DONE_BG
                : "FAILED".equals(outcome) ? PINK : AMBER, 28);
        hero.addView(circle, a.dp(56), a.dp(56));
        a.gap(hero, 10);

        if ("SUCCEEDED".equals(outcome)) {
            hero.addView(a.label("支付成功", 20, INK, true));
            hero.addView(a.amount(paidCents, 26, false));
            hero.addView(a.label("已收到你的款项 " + MainActivity.money(paidCents) + "，商家将尽快为你安排发货", 13, MUTED, false));
            LinearLayout receipt = a.card();
            a.pair(receipt, "支付方式", "松屿沙箱钱包（沙箱演示）");
            a.pair(receipt, "订单号", orderNo);
            String txnId = Phase2Tokens.str(a.p2.payResult, "txn_id");
            if (!txnId.isEmpty()) {
                a.pair(receipt, "沙箱交易流水号", txnId);
                receipt.addView(Phase2Ui.copyPill(a, "复制流水号", "交易流水号", txnId, "交易流水号已复制"), WRAP_CONTENT, WRAP_CONTENT);
            }
            a.pair(receipt, "订单状态", "待发货");
            LinearLayout bar = Phase2Ui.stickyBar(a);
            Phase2Ui.addWeighted(a, bar, Phase2Ui.softButton(a, "返回商城", () -> a.go(0)), 1f, false);
            a.gap(bar, 10);
            Phase2Ui.addWeighted(a, bar, Phase2Ui.solidButton(a, "查看订单详情", () -> a.loadOrder(orderNo), true), 1.3f, false);
        } else if ("FAILED".equals(outcome)) {
            hero.addView(a.label("支付未完成", 20, RED, true));
            hero.addView(a.label("本次模拟支付失败，订单仍为你保留库存，可重新发起支付", 13, MUTED, false));
            LinearLayout tip = a.card();
            a.outline(tip, PINK, Phase2Tokens.FAIL_BORDER, 12);
            tip.addView(a.label(a.p2.payError.isEmpty() ? "沙箱模拟支付未通过，请重新发起支付（将使用新请求单号）" : a.p2.payError, 13, RED, false));
            LinearLayout bar = Phase2Ui.stickyBar(a);
            Phase2Ui.addWeighted(a, bar, Phase2Ui.ghostButton(a, "返回订单", () -> a.loadOrder(orderNo)), 1f, false);
            a.gap(bar, 10);
            Phase2Ui.addWeighted(a, bar, Phase2Ui.solidButton(a, "重新支付", () -> {
                a.p2.payChannel = 0;
                openCashier(a, true);
            }, true), 1.3f, false);
        } else {
            a.outline(hero, AMBER, Phase2Tokens.HOLD_BORDER, 16);
            hero.addView(a.label("支付结果确认中", 19, WARN, true));
            hero.addView(a.label("已收到沙箱支付提交回执，正在等待服务端验签对账，请勿重复支付", 13, Phase2Tokens.HOLD_SUB, false));
            LinearLayout info = a.card();
            a.pair(info, "订单号", orderNo);
            if (a.p2.intent != null) a.pair(info, "支付意向号", a.p2.intent.optString("intent_id"));
            a.pair(info, "应付金额", MainActivity.money(paidCents));
            LinearLayout bar = Phase2Ui.stickyBar(a);
            Phase2Ui.addWeighted(a, bar, Phase2Ui.ghostButton(a, "返回订单", () -> a.loadOrder(orderNo)), 1f, false);
            a.gap(bar, 10);
            Phase2Ui.addWeighted(a, bar, Phase2Ui.solidButton(a, "刷新支付结果", () -> refreshPaymentStatus(a, orderNo), true), 1.3f, false);
        }
    }
}
