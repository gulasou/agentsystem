package cn.songyu.mall;

import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import static android.view.ViewGroup.LayoutParams.*;
import static cn.songyu.mall.Api.json;
import static cn.songyu.mall.MainActivity.*;

final class AfterSaleScreens {
    static final String AFTER_SALE_APPLY = "申请售后";
    static final String AFTER_SALE_DETAIL = "售后进度";

    static void openApply(MainActivity a, JSONObject order) {
        if (order == null) return;
        String state = order.optString("status");
        if ("COMPLETED".equals(state) && Phase2Tokens.isAfterSaleWindowExpired(order, System.currentTimeMillis())) {
            a.toast(Phase2Tokens.errorMessage("AFTER_SALE_WINDOW_EXPIRED", ""));
            return;
        }
        String lockedType = "PAID".equals(state) ? "REFUND_ONLY" : "RETURN_REFUND";
        a.p2.resetApply(lockedType);
        a.show(AFTER_SALE_APPLY);
    }

    static void openDetail(MainActivity a, String afterSaleNo, boolean focusReturn) {
        if (a.busy || afterSaleNo == null || afterSaleNo.isEmpty()) return;
        a.p2.focusReturnForm = focusReturn;
        int current = a.beginPage(AFTER_SALE_DETAIL, () -> openDetail(a, afterSaleNo, focusReturn),
                afterSaleNo.equals(Phase2Tokens.str(a.p2.afterSale, "after_sale_no")));
        a.request(a.api.shop + "/after-sales/" + android.net.Uri.encode(afterSaleNo), null, data -> {
            if (a.navigation != current) return;
            a.reading = false;
            a.p2.afterSale = data;
            a.render();
        }, e -> { if (a.navigation == current) a.failedPage(e); });
    }

    static void confirmCancel(MainActivity a, String afterSaleNo, String orderNo) {
        Phase2Ui.confirmDialog(a, "确认撤回售后申请？",
                "撤回后订单将恢复原状态，如需帮助可再次在有效期内申请。",
                "再想想", "确认撤回", true, () -> {
            if (a.busy) return;
            a.busy = true;
            a.request(a.api.shop + "/after-sales/" + android.net.Uri.encode(afterSaleNo) + "/cancel",
                    json(), data -> {
                a.busy = false;
                a.p2.afterSale = data;
                a.toast("已撤回售后申请");
                a.loadOrder(orderNo);
            }, e -> {
                a.busy = false;
                a.toast(Phase2Tokens.errorMessage(e));
            });
        });
    }

    static void renderApply(MainActivity a) {
        JSONObject order = a.order;
        if (order == null) { a.go(2); return; }
        String state = order.optString("status");
        String orderNo = order.optString("order_no");
        boolean refundOnlyLocked = "PAID".equals(state);
        String lockedType = refundOnlyLocked ? "REFUND_ONLY" : "RETURN_REFUND";
        a.p2.applyType = lockedType;
        long payable = order.optLong("payable_cents");
        boolean eligible = ("PAID".equals(state) || "SHIPPED".equals(state)
                || ("COMPLETED".equals(state) && !Phase2Tokens.isAfterSaleWindowExpired(order, System.currentTimeMillis())))
                && payable > 0;

        LinearLayout summary = a.card();
        summary.addView(a.label("关联订单 " + orderNo, 12, MUTED, false));
        JSONArray lines = order.optJSONArray("items");
        if (lines != null && lines.length() > 0) {
            JSONObject first = lines.optJSONObject(0);
            a.line(summary, first.optString("product_image_snapshot"), first.optString("product_name_snapshot"),
                    lines.length() > 1 ? "等共 " + lines.length() + " 件商品" : "",
                    first.optLong("unit_price_cents_snapshot"), first.optInt("qty"), first.optLong("line_total_cents"), "");
        }

        LinearLayout typeCard = a.card();
        typeCard.addView(a.label(refundOnlyLocked ? "申请仅退款（已锁定）" : "申请退货退款（已锁定）", 14, INK, true));
        a.gap(typeCard, 8);
        LinearLayout pair = a.box(true, 0);
        pair.addView(typeOption(a, "仅退款", refundOnlyLocked ? "未发货整单原路退款" : "已发货需选择退货退款",
                refundOnlyLocked, refundOnlyLocked), new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        a.gap(pair, 10);
        pair.addView(typeOption(a, "退货退款", refundOnlyLocked ? "未发货仅支持仅退款" : "寄回商品确认签收后退款",
                !refundOnlyLocked, !refundOnlyLocked), new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1));
        typeCard.addView(pair);

        LinearLayout amountCard = a.card();
        a.outline(amountCard, Phase2Tokens.READONLY_BG, Phase2Tokens.READONLY_BORDER, 14);
        LinearLayout amtRow = a.box(true, 0);
        LinearLayout amtLeft = a.box(false, 0);
        amtLeft.addView(a.label("退款金额", 14, INK, true));
        amtLeft.addView(Phase2Ui.badge(a, "系统核算 · 不可修改", Phase2Tokens.REFUND_BG, Phase2Tokens.REFUND_BORDER, Phase2Tokens.REFUND_FG),
                WRAP_CONTENT, WRAP_CONTENT);
        a.flex(amtRow, amtLeft);
        amtRow.addView(a.amount(payable, 20, false));
        amountCard.addView(amtRow);
        amountCard.addView(a.label("按订单实付金额原路退回至原支付账户，系统自动核算不可手动修改", 12, MUTED, false));

        LinearLayout reasonCard = a.card();
        reasonCard.addView(a.label("申请原因 *", 14, INK, true));
        a.gap(reasonCard, 8);
        for (int i = 0; i < Phase2Tokens.REASON_CODES.length; i += 2) {
            LinearLayout row = a.box(true, 0);
            for (int j = i; j < Math.min(i + 2, Phase2Tokens.REASON_CODES.length); j++) {
                String code = Phase2Tokens.REASON_CODES[j];
                String title = Phase2Tokens.REASON_LABELS[j];
                boolean picked = code.equals(a.p2.applyReasonCode);
                TextView chip = a.label(title, 13, picked ? GREEN : MUTED, picked);
                chip.setGravity(Gravity.CENTER);
                chip.setPadding(a.dp(10), a.dp(8), a.dp(10), a.dp(8));
                a.outline(chip, picked ? LIGHT : WHITE, picked ? GREEN : 0xffdfe3df, 18);
                chip.setOnClickListener(v -> { if (!a.busy) { a.p2.applyReasonCode = code; a.p2.applyError = ""; a.render(); } });
                if (j > i) a.gap(row, 8);
                a.flex(row, chip);
            }
            reasonCard.addView(row);
            a.gap(reasonCard, 8);
        }
        EditText desc = new EditText(a);
        desc.setContentDescription("补充说明");
        desc.setHint("补充说明（选填，最多 200 字）");
        desc.setText(a.p2.applyReasonText);
        desc.setTextSize(14);
        desc.setTextColor(INK);
        desc.setHintTextColor(FAINT);
        desc.setGravity(Gravity.TOP);
        desc.setFilters(new InputFilter[]{new InputFilter.LengthFilter(200)});
        desc.setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(24));
        a.outline(desc, WHITE, LINE, 12);
        FrameLayout description = new FrameLayout(a);
        description.addView(desc, MATCH_PARENT, MATCH_PARENT);
        reasonCard.addView(description, MATCH_PARENT, a.dp(84));
        TextView count = a.label(desc.length() + "/200", 12, MUTED, false);
        count.setGravity(Gravity.END);
        count.setPadding(0, 0, a.dp(12), a.dp(6));
        description.addView(count, new FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.END | Gravity.BOTTOM));
        watch(desc, value -> {
            a.p2.applyReasonText = value;
            count.setText(value.length() + "/200");
        });

        if (!refundOnlyLocked) {
            a.gap(reasonCard, 10);
            reasonCard.addView(a.label("凭证图片链接（选填，换行分隔，最多 5 条）", 12, MUTED, false));
            EditText evidence = new EditText(a);
            evidence.setContentDescription("凭证链接");
            evidence.setHint("支持相对路径或 HTTPS 图片链接");
            evidence.setText(a.p2.applyEvidence);
            watch(evidence, value -> a.p2.applyEvidence = value);
            evidence.setTextSize(13);
            evidence.setTextColor(INK);
            evidence.setHintTextColor(FAINT);
            evidence.setPadding(a.dp(12), a.dp(8), a.dp(12), a.dp(8));
            a.outline(evidence, WHITE, LINE, 12);
            reasonCard.addView(evidence, MATCH_PARENT, a.dp(60));
        }

        if (!a.p2.applyError.isEmpty()) {
            LinearLayout err = a.card();
            a.outline(err, PINK, Phase2Tokens.FAIL_BORDER, 12);
            err.addView(a.label(a.p2.applyError, 13, RED, true));
        }

        LinearLayout bar = Phase2Ui.stickyBar(a);
        TextView submit = Phase2Ui.solidButton(a, "提交售后申请", () -> {}, eligible);
        bar.addView(submit, MATCH_PARENT, a.dp(44));
        submit.setOnClickListener(v -> {
            if (a.busy || !eligible) return;
            if (a.p2.applyReasonCode.isEmpty()) {
                a.p2.applyError = "请先选择申请原因";
                a.render();
                return;
            }
            JSONArray urls = new JSONArray();
            if (!a.p2.applyEvidence.isEmpty()) {
                for (String raw : a.p2.applyEvidence.split("[\\n,]")) {
                    String u = raw.trim();
                    if (!u.isEmpty() && urls.length() < 5) urls.put(u);
                }
            }
            a.p2.applyError = "";
            a.progress(submit, "提交中…");
            a.request(a.api.shop + "/orders/" + android.net.Uri.encode(orderNo) + "/after-sales",
                    json("type", lockedType, "reason_code", a.p2.applyReasonCode,
                            "reason_text", a.p2.applyReasonText.trim(), "evidence_urls", urls), data -> {
                a.busy = false;
                a.p2.afterSale = data;
                a.toast("售后申请已提交");
                a.show(AFTER_SALE_DETAIL);
            }, e -> {
                a.unlock(submit, "提交售后申请");
                if (NetworkIssue.from(e) != null) { a.error(e, submit::performClick); return; }
                a.p2.applyError = Phase2Tokens.errorMessage(e);
                a.toast(a.p2.applyError);
                a.render();
            });
        });
    }

    static LinearLayout typeOption(MainActivity a, String title, String sub, boolean selected, boolean enabled) {
        LinearLayout box = a.box(false, 12);
        box.setMinimumHeight(a.dp(74));
        int bg = !enabled ? Phase2Tokens.CANCEL_BG : selected ? TINT : WHITE;
        int bd = !enabled ? LINE : selected ? GREEN : LINE;
        a.outline(box, bg, bd, 14);
        box.addView(a.label(selected ? title + " ✓" : title, 14, enabled ? (selected ? GREEN : INK) : FAINT, true));
        box.addView(a.label(sub, 11, enabled ? MUTED : FAINT, false));
        box.setEnabled(enabled);
        return box;
    }

    static void renderDetail(MainActivity a) {
        JSONObject sale = a.p2.afterSale;
        if (sale == null) { a.page.addView(a.label("暂无售后信息", 15, MUTED, false)); return; }
        String asNo = sale.optString("after_sale_no");
        String orderNo = sale.optString("order_no");
        String type = sale.optString("type");
        String status = sale.optString("status");
        long refundCents = sale.optLong("refund_cents");
        boolean refundOnly = "REFUND_ONLY".equals(type);

        LinearLayout banner = a.card();
        int bg = Phase2Tokens.AS_BG, bd = Phase2Tokens.AS_BORDER, fg = Phase2Tokens.AS_FG;
        if ("REFUNDED".equals(status)) { bg = Phase2Tokens.DONE_BG; bd = Phase2Tokens.DONE_BORDER; fg = Phase2Tokens.DONE_FG; }
        else if ("REJECTED".equals(status) || "REFUND_FAILED".equals(status)) { bg = PINK; bd = Phase2Tokens.FAIL_BORDER; fg = RED; }
        else if ("AWAITING_RETURN_SHIPMENT".equals(status)) { bg = AMBER; bd = 0xfff0d5a8; fg = WARN; }
        else if ("CANCELED".equals(status)) { bg = Phase2Tokens.CANCEL_BG; bd = Phase2Tokens.CANCEL_BORDER; fg = MUTED; }
        a.outline(banner, bg, bd, 16);
        LinearLayout top = a.box(true, 0);
        a.flex(top, a.label(detailHeadline(status), 17, fg, true));
        top.addView(Phase2Ui.badge(a, refundOnly ? "仅退款" : "退货退款", WHITE, bd, fg));
        banner.addView(top);
        banner.addView(a.label("售后单号 " + asNo, 12, fg, false));

        if ("REJECTED".equals(status)) {
            LinearLayout rej = a.card();
            a.outline(rej, PINK, Phase2Tokens.FAIL_BORDER, 14);
            String reason = Phase2Tokens.str(sale, "merchant_reject_reason");
            rej.addView(a.label("驳回说明", 14, RED, true));
            rej.addView(a.label("商家已驳回本次申请，原因：" + (reason.isEmpty() ? "未填写" : reason) + "。如有疑问可联系客服处理。",
                    13, Phase2Tokens.FAIL_SUB, false));
        }

        if ("AWAITING_RETURN_SHIPMENT".equals(status)) {
            renderReturnShipmentCard(a, sale, asNo);
        } else if (!Phase2Tokens.str(sale, "return_logistics_no").isEmpty()) {
            LinearLayout ret = a.card();
            ret.addView(a.label("退货物流信息", 15, INK, true));
            a.pair(ret, "退货快递公司", Phase2Tokens.str(sale, "return_logistics_company"));
            String retNo = Phase2Tokens.str(sale, "return_logistics_no");
            a.pair(ret, "退货快递单号", retNo);
            ret.addView(Phase2Ui.copyPill(a, "复制退货单号", "退货单号", retNo, "退货单号已复制"), WRAP_CONTENT, WRAP_CONTENT);
            if (!Phase2Tokens.str(sale, "return_shipped_at").isEmpty()) {
                a.pair(ret, "寄回时间", a.localTime(Phase2Tokens.str(sale, "return_shipped_at")));
            }
        }

        JSONObject refund = sale.optJSONObject("refund");
        if ("REFUNDED".equals(status)) {
            LinearLayout rc = a.card();
            a.outline(rc, Phase2Tokens.DONE_BG, Phase2Tokens.DONE_BORDER, 14);
            rc.addView(a.label("原路退款凭证", 15, Phase2Tokens.DONE_FG, true));
            rc.addView(a.amount(refundCents, 24, false));
            String refNo = !Phase2Tokens.str(refund, "provider_refund_no").isEmpty()
                    ? Phase2Tokens.str(refund, "provider_refund_no")
                    : Phase2Tokens.str(refund, "refund_id");
            rc.addView(a.label("款项已按原支付路径退回，可凭下方退款流水号核对到账", 13, Phase2Tokens.DONE_SUB, false));
            a.pair(rc, "退款路径", CashierScreens.refundRoute(refund));
            if (!refNo.isEmpty()) {
                Phase2Ui.receipt(a, rc, "退款流水号", refNo, "复制退款单号", true);
            }
            String refAt = !Phase2Tokens.str(sale, "refunded_at").isEmpty() ? Phase2Tokens.str(sale, "refunded_at")
                    : Phase2Tokens.str(refund, "refunded_at");
            if (!refAt.isEmpty()) a.pair(rc, "退款到账时间", a.localTime(refAt));
        } else if ("REFUND_FAILED".equals(status)) {
            LinearLayout fc = a.card();
            a.outline(fc, PINK, Phase2Tokens.FAIL_BORDER, 14);
            fc.addView(a.label("原路退款暂未成功，已通知商家重新发起，你的资金安全不受影响", 13, RED, true));
        }

        renderTimeline(a, sale, status, refundOnly);
        renderDetailSummaryAndBar(a, sale, asNo, orderNo, status, refundOnly, refundCents);
    }

    static String detailHeadline(String status) {
        return switch (status) {
            case "REQUESTED" -> "售后申请已提交 · 等待商家审核";
            case "AWAITING_RETURN_SHIPMENT" -> "商家已同意退货 · 请填写退货单号";
            case "RETURN_IN_TRANSIT" -> "退货寄回中 · 等待商家签收";
            case "RETURN_RECEIVED", "REFUNDING" -> "退款处理中 · 正在原路退回";
            case "REFUND_FAILED" -> "原路退款暂未成功 · 等待商家重试";
            case "REFUNDED" -> "退款成功 · 已原路退回";
            case "REJECTED" -> "商家已驳回售后申请";
            case "CANCELED" -> "售后申请已撤回";
            default -> "售后处理中";
        };
    }

    static void renderReturnShipmentCard(MainActivity a, JSONObject sale, String asNo) {
        LinearLayout card = a.card();
        card.addView(a.label("退货寄回地址与单号", 15, INK, true));
        JSONObject addr = sale.optJSONObject("return_address");
        if (addr != null) {
            String rec = addr.optString("recipient_name");
            String phone = addr.optString("recipient_phone");
            String detail = addr.optString("detail_address");
            String full = rec + " " + phone + " " + detail;
            LinearLayout box = a.box(false, 8);
            a.outline(box, Phase2Tokens.READONLY_BG, Phase2Tokens.READONLY_BORDER, 12);
            LinearLayout top = a.box(true, 0);
            a.flex(top, a.label("退货收件人：" + rec + "  " + phone, 13, INK, true));
            top.addView(Phase2Ui.copyPill(a, "复制地址", "退货地址", full, "退货地址已复制"));
            box.addView(top);
            box.addView(a.label("退货地址：" + detail, 13, MUTED, false));
            card.addView(box, MATCH_PARENT, WRAP_CONTENT);
            a.gap(card, 8);
        }
        EditText company = a.field(card, "退货快递公司", "请输入快递公司（如顺丰速运）", "", InputType.TYPE_CLASS_TEXT);
        EditText tracking = a.field(card, "退货快递单号", "请输入退货快递单号", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        if (a.p2.focusReturnForm) {
            a.p2.focusReturnForm = false;
            company.requestFocus();
        }
        TextView submit = Phase2Ui.solidButton(a, "提交退货单号", () -> {}, true);
        card.addView(submit, MATCH_PARENT, a.dp(44));
        submit.setOnClickListener(v -> {
            if (a.busy) return;
            String comp = company.getText().toString().trim();
            String no = tracking.getText().toString().trim();
            boolean bad = a.invalid(company, comp.length() >= 2 && comp.length() <= 40 ? null : "请填写 2–40 字的快递公司名称");
            bad |= a.invalid(tracking, no.matches("[A-Za-z0-9-]{6,40}") ? null : "运单号需为 6–40 位字母、数字或连字符");
            if (bad) return;
            a.progress(submit, "提交中…");
            company.setEnabled(false);
            tracking.setEnabled(false);
            a.request(a.api.shop + "/after-sales/" + android.net.Uri.encode(asNo) + "/return-shipment",
                    json("return_logistics_company", comp, "return_logistics_no", no), data -> {
                a.busy = false;
                a.p2.afterSale = data;
                a.toast("退货单号已提交，等待商家签收");
                a.render();
            }, e -> {
                a.unlock(submit, "提交退货单号");
                company.setEnabled(true);
                tracking.setEnabled(true);
                a.error(e, submit::performClick);
            });
        });
    }

    static void renderTimeline(MainActivity a, JSONObject sale, String status, boolean refundOnly) {
        LinearLayout card = a.card();
        card.addView(a.label("售后处理进度", 15, INK, true));
        a.gap(card, 6);
        int stage = switch (status) {
            case "REQUESTED" -> 0;
            case "AWAITING_RETURN_SHIPMENT", "RETURN_IN_TRANSIT" -> 2;
            case "RETURN_RECEIVED", "REFUNDING", "REFUND_FAILED" -> 3;
            case "REFUNDED" -> 4;
            case "REJECTED", "CANCELED" -> 1;
            default -> 0;
        };
        boolean awaiting = "AWAITING_RETURN_SHIPMENT".equals(status);
        boolean rejected = "REJECTED".equals(status);
        boolean canceled = "CANCELED".equals(status);
        String[][] steps = {
                {"已提交售后申请", Phase2Tokens.reasonLabel(sale.optString("reason_code"))},
                {rejected ? "商家已驳回" : canceled ? "顾客已撤回申请" : awaiting ? "商家审核 · 已同意退货" : "商家审核",
                        rejected ? sale.optString("merchant_reject_reason") : canceled ? "订单已恢复原状态" : awaiting ? "商家已提供退货地址" : "商家审核售后申请"},
                {"填写退货单号并寄回", refundOnly ? "仅退款 · 无需寄回" : awaiting ? "请按上方仓库地址寄回商品并提交运单号" : "按退货地址寄回并提交快递单号"},
                {"商家确认签收", refundOnly ? "仅退款 · 无需签收" : "商家验货签收并触发原路退款"},
                {"原路退款成功", "REFUNDED".equals(status) ? "款项已原路退回" : "原路退回至原支付渠道"}
        };
        for (int i = 0; i < steps.length; i++) {
            boolean last = i == steps.length - 1;
            boolean done = i < stage || ("REFUNDED".equals(status) && i == 4);
            boolean current = i == stage && !"REFUNDED".equals(status);
            boolean hollow = i > stage || (refundOnly && (i == 2 || i == 3) && stage < 4);
            int dot = (current && (rejected || "REFUND_FAILED".equals(status))) ? RED
                    : done ? Phase2Tokens.DONE_FG
                    : current ? Phase2Tokens.AS_FG : Phase2Tokens.TIMELINE_DOT;
            int halo = current ? ((rejected || "REFUND_FAILED".equals(status)) ? 0xfff6d5cf : awaiting ? 0xffeae0ee : 0xffe8d9ec)
                    : ("REFUNDED".equals(status) && last ? 0xffd1ebdc : 0);
            Phase2Ui.timelineRow(a, card, steps[i][0], steps[i][1], "", dot, halo, current || ("REFUNDED".equals(status) && last), hollow, last);
        }
    }

    static void renderDetailSummaryAndBar(MainActivity a, JSONObject sale, String asNo, String orderNo,
                                          String status, boolean refundOnly, long refundCents) {
        LinearLayout info = a.card();
        info.addView(a.label("售后明细", 15, INK, true));
        a.pair(info, "售后单号", asNo);
        info.addView(Phase2Ui.copyPill(a, "复制售后单号", "售后单号", asNo, "售后单号已复制"), WRAP_CONTENT, WRAP_CONTENT);
        a.pair(info, "关联订单", orderNo);
        a.pair(info, "售后类型", refundOnly ? "仅退款" : "退货退款");
        a.pair(info, "申请原因", Phase2Tokens.reasonLabel(sale.optString("reason_code")));
        if (!Phase2Tokens.str(sale, "reason_text").isEmpty()) a.pair(info, "补充说明", Phase2Tokens.str(sale, "reason_text"));
        a.pair(info, "退款金额", MainActivity.money(refundCents));

        LinearLayout bar = Phase2Ui.stickyBar(a);
        if ("REQUESTED".equals(status) || "AWAITING_RETURN_SHIPMENT".equals(status)) {
            Phase2Ui.addWeighted(a, bar, Phase2Ui.dangerButton(a, "撤回申请",
                    () -> confirmCancel(a, asNo, orderNo)), 1.0f, false);
            a.gap(bar, 10);
            Phase2Ui.addWeighted(a, bar, Phase2Ui.softButton(a, "联系客服", () -> a.go(3)), 1.0f, false);
        } else if ("REJECTED".equals(status)) {
            Phase2Ui.addWeighted(a, bar, Phase2Ui.ghostButton(a, "联系客服", () -> a.go(3)), 0.9f, false);
            a.gap(bar, 10);
            Phase2Ui.addWeighted(a, bar, Phase2Ui.solidButton(a, "重新发起售后", () -> a.loadOrder(orderNo), true), 1.3f, false);
        } else {
            Phase2Ui.addWeighted(a, bar, Phase2Ui.ghostButton(a, "查看原订单", () -> a.loadOrder(orderNo)), 1.0f, false);
            a.gap(bar, 10);
            Phase2Ui.addWeighted(a, bar, Phase2Ui.softButton(a, "联系客服", () -> a.go(3)), 1.0f, false);
        }
    }
}
