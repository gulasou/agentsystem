package cn.songyu.mall;

import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.OffsetDateTime;
import java.util.Locale;

import static android.view.ViewGroup.LayoutParams.*;
import static cn.songyu.mall.Api.json;
import static cn.songyu.mall.MainActivity.*;

final class OrderDetailScreen {
    static void render(MainActivity a) {
        JSONObject order = a.order;
        if (order == null) { a.go(2); return; }
        String state = order.optString("status");
        String number = order.optString("order_no");
        JSONObject as = order.optJSONObject("after_sale");
        String asStatus = Phase2Tokens.afterSaleStatus(order);
        String asNo = as == null ? "" : as.optString("after_sale_no");
        String asType = as == null ? "" : as.optString("type");
        String lpStatus = Phase2Tokens.latePaymentStatus(order);
        long lpCents = Phase2Tokens.latePaymentCents(order);
        boolean hasLate = "CANCELED".equals(state) && !lpStatus.isEmpty();
        boolean windowExpired = Phase2Tokens.isAfterSaleWindowExpired(order, System.currentTimeMillis());

        renderBanner(a, order, state, number, asStatus, asType, lpStatus, lpCents, hasLate, windowExpired);
        duplicatePayment(a, order, null);
        renderContextCards(a, order, state, number, as, asStatus, asNo, lpStatus, lpCents, hasLate);
        renderBodyCards(a, order, state, number);
        renderStickyActions(a, order, state, number, asStatus, asNo, hasLate, windowExpired);
    }

    static void duplicatePayment(MainActivity activity, JSONObject order, LinearLayout listCard) {
        JSONObject duplicate = order.optJSONObject("duplicate_payment");
        if (duplicate == null || "CANCELED".equals(order.optString("status"))) return;
        boolean refunded = "DUPLICATE_PAID_REFUNDED".equals(duplicate.optString("status"));
        if (!refunded && !"DUPLICATE_PAID_PENDING_REFUND".equals(duplicate.optString("status"))) return;
        int background = refunded ? Phase2Tokens.DONE_BG : AMBER;
        int border = refunded ? Phase2Tokens.DONE_BORDER : Phase2Tokens.HOLD_BORDER;
        int color = refunded ? Phase2Tokens.DONE_FG : WARN;
        if (listCard != null) {
            listCard.addView(Phase2Ui.badge(activity, refunded ? "重复扣款已原路退回" : "重复扣款原路退回中",
                    background, border, color), WRAP_CONTENT, WRAP_CONTENT);
            return;
        }
        LinearLayout card = activity.card(), row = activity.box(true, 0);
        activity.outline(card, background, border, 14);
        card.setPadding(activity.dp(14), activity.dp(12), activity.dp(14), activity.dp(12));
        row.addView(activity.label(refunded ? "✓" : "●", refunded ? 14 : 10, color, true));
        activity.gap(row, 6);
        activity.flex(row, activity.label(refunded ? "重复扣款已原路退回" : "检测到重复扣款 · 已安排原路退回", 13, color, true));
        TextView badge = Phase2Ui.badge(activity, "原订单正常有效", refunded ? WHITE : Phase2Tokens.DONE_BG,
                Phase2Tokens.DONE_BORDER, Phase2Tokens.DONE_FG);
        badge.setTextSize(11);
        row.addView(badge);
        card.addView(row);
        String amount = money(duplicate.optLong("paid_cents"));
        String time = Phase2Tokens.str(duplicate, "refunded_at");
        String text = refunded ? "原订单正常有效；多扣款项 " + amount + (time.isEmpty() ? " 已" : " 已于 " + activity.localTime(time))
                + " 原路退回至原支付账户。" : "原订单正常有效，将按计划为您履约，不受影响；重复实扣的 " + amount
                + " 已自动登记并安排原路退回原支付账户，预计 1–3 个工作日到账。";
        TextView description = activity.label(text, 12, refunded ? Phase2Tokens.DONE_SUB : 0xff6b4a1a, false);
        description.setLineSpacing(0, 1.45f);
        card.addView(description);
        if (refunded) activity.pair(card, "退款路径", CashierScreens.refundRoute(duplicate));
        String number = Phase2Tokens.str(duplicate, refunded ? "provider_refund_no" : "provider_trade_no");
        if (number.isEmpty()) number = Phase2Tokens.str(duplicate, refunded ? "refund_id" : "txn_id");
        Phase2Ui.receipt(activity, card, refunded ? "退款流水号" : "重复扣款号", number,
                refunded ? "复制退款号" : "复制单号", refunded);
    }

    static void renderBanner(MainActivity a, JSONObject order, String state, String number,
                             String asStatus, String asType, String lpStatus, long lpCents,
                             boolean hasLate, boolean windowExpired) {
        int[] colors = Phase2Tokens.statusColors(state, asStatus);
        LinearLayout banner = a.card();
        a.outline(banner, colors[0], colors[1], 16);
        LinearLayout row = a.box(true, 0);
        String title = "AFTER_SALE_OPEN".equals(state) ? Phase2Tokens.afterSaleStatusTitle(asStatus) : a.statusName(state);
        a.flex(row, a.label(title, 18, colors[2], true));
        if ("PENDING_PAYMENT".equals(state)) {
            row.addView(a.tag("已锁库存", WHITE, WARN));
        } else if (hasLate) {
            boolean refunded = "LATE_PAID_REFUNDED".equals(lpStatus);
            row.addView(Phase2Ui.badge(a, refunded ? "迟到支付已退回" : "迟到支付待退回",
                    refunded ? Phase2Tokens.DONE_BG : PINK,
                    refunded ? Phase2Tokens.DONE_BORDER : Phase2Tokens.FAIL_BORDER,
                    refunded ? Phase2Tokens.DONE_FG : RED));
        }
        banner.addView(row);
        if ("PENDING_PAYMENT".equals(state)) {
            a.timer = a.label("", 18, WARN, true);
            a.timer.setFontFeatureSettings("tnum");
            banner.addView(a.timer);
            banner.addView(a.label("已锁定库存，请及时完成支付，超时将自动取消并释放库存", 13, WARN, false));
            long deadline = OffsetDateTime.parse(order.optString("payment_deadline_at")).toInstant().toEpochMilli();
            a.tick = () -> {
                long sec = MainActivity.remainingSeconds(deadline, System.currentTimeMillis());
                a.timer.setText(String.format(Locale.ROOT, "剩余支付时间  %02d:%02d", sec / 60, sec % 60));
                if (sec > 0) a.handler.postDelayed(a.tick, 1000);
                else if (!number.equals(a.expiredNumber) && !a.busy) {
                    a.expiredNumber = number;
                    a.loadOrder(number);
                }
            };
            a.handler.post(a.tick);
        } else {
            banner.addView(a.label(bannerSubtext(order, state, asStatus, asType, lpStatus, lpCents, hasLate, windowExpired),
                    13, colors[2], false));
        }
    }

    static String bannerSubtext(JSONObject order, String state, String asStatus, String asType,
                                String lpStatus, long lpCents, boolean hasLate, boolean windowExpired) {
        if ("CANCELED".equals(state)) {
            if (hasLate) {
                String progress = "LATE_PAID_REFUNDED".equals(lpStatus) ? "已退回" : "待退款";
                return "检测到超时后迟到支付 " + MainActivity.money(lpCents) + "，系统已安排原路退回（进度：" + progress + "）";
            }
            String reason = order.optString("canceled_reason");
            if ("LEGACY_DEMO".equals(reason)) return "历史模拟订单 · 原状态 " + order.optString("legacy_status");
            if ("PAYMENT_TIMEOUT".equals(reason)) return "订单已取消（超时未支付，库存已释放）";
            return "订单已取消（顾客取消，库存已释放）";
        }
        if ("PAID".equals(state)) return "商家正在备货打包，请耐心等待发货";
        if ("SHIPPED".equals(state)) {
            String rem = Phase2Tokens.autoConfirmRemaining(Phase2Tokens.str(order, "auto_confirm_deadline_at"), System.currentTimeMillis());
            return "商品已发出，" + rem + "后自动确认收货";
        }
        if ("COMPLETED".equals(state)) {
            return windowExpired ? "交易已完成，已过 7 天售后申请期" : "交易已完成，收货后 7 天内可申请退货退款";
        }
        if ("REFUNDED".equals(state)) {
            long refunded = order.optLong("refunded_amount_cents") > 0
                    ? order.optLong("refunded_amount_cents") : order.optLong("payable_cents");
            return "已原路退回 " + MainActivity.money(refunded) + "，款项将按原支付渠道返回";
        }
        if ("AFTER_SALE_OPEN".equals(state)) {
            String typeName = "REFUND_ONLY".equals(asType) ? "仅退款" : "退货退款";
            return switch (asStatus) {
                case "AWAITING_RETURN_SHIPMENT" -> "商家已同意退货，请寄回商品并填写退货单号";
                case "RETURN_IN_TRANSIT" -> "已提交退货单号，等待商家签收验货";
                case "RETURN_RECEIVED", "REFUNDING" -> "商家已确认，正在为你办理原路退款";
                case "REFUND_FAILED" -> "原路退款暂时失败，已通知商家重试处理";
                default -> typeName + "申请已提交，等待商家审核";
            };
        }
        return "";
    }

    static void renderContextCards(MainActivity a, JSONObject order, String state, String number,
                                   JSONObject as, String asStatus, String asNo,
                                   String lpStatus, long lpCents, boolean hasLate) {
        if (hasLate) {
            boolean refunded = "LATE_PAID_REFUNDED".equals(lpStatus);
            LinearLayout lateCard = a.card();
            a.outline(lateCard, refunded ? Phase2Tokens.DONE_BG : AMBER,
                    refunded ? Phase2Tokens.DONE_BORDER : Phase2Tokens.HOLD_BORDER, 14);
            lateCard.addView(a.label(refunded ? "迟到支付异常挂账已原路退回" : "异常挂账 · 迟到支付原路退回处理中",
                    14, refunded ? Phase2Tokens.DONE_FG : WARN, true));
            lateCard.addView(a.label("订单超时取消后收到迟到支付 " + MainActivity.money(lpCents)
                    + (refunded ? "，原路退款已完成，资金已退回原支付渠道。" : "，系统已记录并安排原路退回，请勿重复下单扣款"),
                    13, refunded ? Phase2Tokens.DONE_SUB : Phase2Tokens.HOLD_SUB, false));
            if (refunded) a.pair(lateCard, "退款路径", CashierScreens.refundRoute(order.optJSONObject("late_payment")));
        }
        if ("SHIPPED".equals(state) || "COMPLETED".equals(state)) {
            LinearLayout logCard = a.card();
            LinearLayout row = a.box(true, 0);
            LinearLayout col = a.box(false, 0);
            String company = Phase2Tokens.str(order, "logistics_company");
            String track = Phase2Tokens.str(order, "logistics_no");
            col.addView(a.label(company.isEmpty() ? "物流进度" : company + " · " + track, 14, Phase2Tokens.SHIPPED_FG, true));
            LogisticsScreen.source(a, col, order, a.p2.orderSyncedAt);
            JSONArray events = order.optJSONArray("events");
            JSONArray evs = order.optJSONArray("logistics_events");
            String latest = (evs != null && evs.length() > 0) ? evs.optString(evs.length() - 1) : "点击查看完整物流轨迹";
            if (events != null && events.length() > 0) latest = Phase2Tokens.str(events.optJSONObject(0), "description");
            col.addView(a.label(latest, 13, MUTED, false));
            a.flex(row, col);
            row.addView(a.label("›", 22, Phase2Tokens.SHIPPED_FG, true));
            logCard.addView(row);
            logCard.setOnClickListener(v -> LogisticsScreen.open(a, number));
            if (LogisticsScreen.fallback(order)) LogisticsScreen.notice(a, () -> a.loadOrder(number));
        }
        if ("AFTER_SALE_OPEN".equals(state) && !asNo.isEmpty()) {
            LinearLayout asCard = a.card();
            a.outline(asCard, Phase2Tokens.AS_BG, Phase2Tokens.AS_BORDER, 14);
            LinearLayout row = a.box(true, 0);
            LinearLayout col = a.box(false, 0);
            col.addView(a.label("售后单 " + asNo, 14, Phase2Tokens.AS_FG, true));
            col.addView(a.label("当前进度：" + Phase2Tokens.afterSaleStatusTitle(asStatus) + " · 点击查看详情", 13, Phase2Tokens.AS_SUB, false));
            a.flex(row, col);
            row.addView(a.label("›", 22, Phase2Tokens.AS_FG, true));
            asCard.addView(row);
            asCard.setOnClickListener(v -> AfterSaleScreens.openDetail(a, asNo, false));
        } else if ("REFUNDED".equals(state) && !asNo.isEmpty()) {
            LinearLayout refCard = a.card();
            a.outline(refCard, Phase2Tokens.DONE_BG, Phase2Tokens.DONE_BORDER, 14);
            LinearLayout row = a.box(true, 0);
            a.flex(row, a.label("已原路退回 " + MainActivity.money(order.optLong("refunded_amount_cents")) + " · 查看退款凭证",
                    14, Phase2Tokens.DONE_FG, true));
            row.addView(a.label("›", 22, Phase2Tokens.DONE_FG, true));
            refCard.addView(row);
            refCard.setOnClickListener(v -> AfterSaleScreens.openDetail(a, asNo, false));
        } else if (as != null && "REJECTED".equals(asStatus)) {
            LinearLayout rejCard = a.card();
            a.outline(rejCard, PINK, Phase2Tokens.FAIL_BORDER, 14);
            String reason = Phase2Tokens.str(as, "merchant_reject_reason");
            rejCard.addView(a.label("售后申请已被驳回", 14, RED, true));
            rejCard.addView(a.label("商家已驳回本次申请，原因：" + (reason.isEmpty() ? "未填写" : reason) + "。如有疑问可联系客服处理。",
                    13, Phase2Tokens.FAIL_SUB, false));
            if (!asNo.isEmpty()) rejCard.setOnClickListener(v -> AfterSaleScreens.openDetail(a, asNo, false));
        }
    }

    static void renderBodyCards(MainActivity a, JSONObject order, String state, String number) {
        LinearLayout address = a.card();
        address.addView(a.label("收货信息", 15, INK, true));
        a.addressInfo(address, order.optJSONObject("address_snapshot"));

        LinearLayout items = a.card();
        items.addView(a.label(a.name, 14, GREEN, true));
        JSONArray lines = order.optJSONArray("items");
        if (lines != null) {
            for (int i = 0; i < lines.length(); i++) {
                JSONObject item = lines.optJSONObject(i);
                LinearLayout row = a.line(items, Phase2Tokens.str(item, "sku_image_snapshot").isEmpty()
                                ? Phase2Tokens.str(item, "product_image_snapshot") : item.optString("sku_image_snapshot"),
                        item.optString("product_name_snapshot"), MainActivity.skuLabel(item, "sku_name_snapshot"),
                        item.optLong("unit_price_cents_snapshot"), item.optInt("qty"), "");
                if ("COMPLETED".equals(state)) a.reviews.action(row, item);
            }
        }
        a.coupons.totals(items, order.optLong("subtotal_cents"), order.optLong("coupon_discount_cents"),
                Phase2Tokens.str(order, "coupon_name_snapshot"), order.optLong("shipping_cents"), order.optLong("payable_cents"));
        if ("REFUNDED".equals(state) && order.optLong("refunded_amount_cents") > 0) {
            a.pair(items, "已退金额", MainActivity.money(order.optLong("refunded_amount_cents")));
        }

        LinearLayout info = a.card();
        a.pair(info, "订单号", number);
        info.addView(Phase2Ui.copyPill(a, "复制", "订单号", number, "已复制订单号"), WRAP_CONTENT, WRAP_CONTENT);
        a.pair(info, "所属店铺", a.name);
        if (!Phase2Tokens.str(order, "created_at").isEmpty()) a.pair(info, "下单时间", a.localTime(Phase2Tokens.str(order, "created_at")));
        if (!Phase2Tokens.str(order, "paid_at").isEmpty()) {
            String channel = number.equals(a.p2.payOrderNo) ? Phase2Tokens.str(a.p2.payResult, "provider") : "";
            a.pair(info, "支付方式", CashierScreens.name(channel));
            a.pair(info, "支付时间", a.localTime(Phase2Tokens.str(order, "paid_at")));
        }
        if (!Phase2Tokens.str(order, "shipped_at").isEmpty()) a.pair(info, "发货时间", a.localTime(Phase2Tokens.str(order, "shipped_at")));
        if (!Phase2Tokens.str(order, "completed_at").isEmpty()) a.pair(info, "完成时间", a.localTime(Phase2Tokens.str(order, "completed_at")));
        if (!Phase2Tokens.str(order, "refunded_at").isEmpty()) a.pair(info, "退款时间", a.localTime(Phase2Tokens.str(order, "refunded_at")));
        a.pair(info, "订单状态", a.statusName(state));
    }

    static void confirmReceipt(MainActivity a, String orderNo) {
        Phase2Ui.confirmDialog(a, "确认已收到商品？",
                "确认收货后订单将标记为已完成；如有问题可在收货后 7 天内申请退货退款。",
                "暂不确认", "确认收货", false, () -> {
            if (a.busy) return;
            a.busy = true;
            a.request(a.api.shop + "/orders/" + android.net.Uri.encode(orderNo) + "/confirm-receipt",
                    json(), data -> {
                a.busy = false;
                a.order = data;
                a.toast("已确认收货");
                a.loadOrder(orderNo);
            }, e -> {
                a.busy = false;
                a.toast(Phase2Tokens.errorMessage(e));
                a.loadOrder(orderNo);
            });
        });
    }

    static void renderStickyActions(MainActivity a, JSONObject order, String state, String number,
                                    String asStatus, String asNo, boolean hasLate, boolean windowExpired) {
        LinearLayout bar = Phase2Ui.stickyBar(a);
        switch (state) {
            case "PENDING_PAYMENT" -> {
                TextView cancel = Phase2Ui.dangerButton(a, "取消订单", () -> a.confirm("确认取消订单？",
                        "取消后将释放已锁定库存，订单无法恢复。", "确认取消", () -> a.cancelOrder(number)));
                TextView chat = Phase2Ui.ghostButton(a, "问客服", () -> a.go(3));
                TextView pay = Phase2Ui.solidButton(a, "立即支付", () -> CashierScreens.openCashier(a, false), true);
                Phase2Ui.addWeighted(a, bar, cancel, 0.95f, true);
                a.gap(bar, 8);
                Phase2Ui.addWeighted(a, bar, chat, 0.80f, true);
                a.gap(bar, 8);
                Phase2Ui.addWeighted(a, bar, pay, 1.35f, true);
            }
            case "CANCELED" -> {
                if (hasLate) {
                    bar.addView(Phase2Ui.softButton(a, "联系客服", () -> a.go(3)), MATCH_PARENT, a.dp(44));
                } else {
                    Phase2Ui.addWeighted(a, bar, Phase2Ui.softButton(a, "联系客服", () -> a.go(3)), 1.0f, false);
                    a.gap(bar, 10);
                    Phase2Ui.addWeighted(a, bar, Phase2Ui.ghostButton(a, "重新逛逛", () -> a.go(0)), 1.2f, false);
                }
            }
            case "PAID" -> {
                Phase2Ui.addWeighted(a, bar, Phase2Ui.softButton(a, "联系客服", () -> a.go(3)), 0.90f, false);
                a.gap(bar, 10);
                Phase2Ui.addWeighted(a, bar, Phase2Ui.ghostButton(a, "申请退款",
                        () -> AfterSaleScreens.openApply(a, order)), 1.25f, false);
            }
            case "SHIPPED" -> {
                TextView apply = Phase2Ui.ghostButton(a, "申请退货退款", () -> AfterSaleScreens.openApply(a, order));
                TextView track = Phase2Ui.softButton(a, "查看物流", () -> LogisticsScreen.open(a, number));
                TextView confirm = Phase2Ui.solidButton(a, "确认收货", () -> confirmReceipt(a, number), true);
                Phase2Ui.addWeighted(a, bar, apply, 1.05f, true);
                a.gap(bar, 8);
                Phase2Ui.addWeighted(a, bar, track, 0.90f, true);
                a.gap(bar, 8);
                Phase2Ui.addWeighted(a, bar, confirm, 1.05f, true);
            }
            case "COMPLETED" -> {
                if (windowExpired) {
                    Phase2Ui.addWeighted(a, bar, Phase2Ui.ghostButton(a, "查看物流", () -> LogisticsScreen.open(a, number)), 1.0f, false);
                    a.gap(bar, 10);
                    Phase2Ui.addWeighted(a, bar, Phase2Ui.softButton(a, "联系客服", () -> a.go(3)), 1.1f, false);
                } else {
                    TextView chat = Phase2Ui.ghostButton(a, "联系客服", () -> a.go(3));
                    TextView track = Phase2Ui.ghostButton(a, "查看物流", () -> LogisticsScreen.open(a, number));
                    TextView apply = Phase2Ui.softButton(a, "申请退货退款", () -> AfterSaleScreens.openApply(a, order));
                    Phase2Ui.addWeighted(a, bar, chat, 0.85f, true);
                    a.gap(bar, 8);
                    Phase2Ui.addWeighted(a, bar, track, 0.90f, true);
                    a.gap(bar, 8);
                    Phase2Ui.addWeighted(a, bar, apply, 1.15f, true);
                }
            }
            case "AFTER_SALE_OPEN" -> {
                if ("REQUESTED".equals(asStatus)) {
                    Phase2Ui.addWeighted(a, bar, Phase2Ui.dangerButton(a, "撤回申请",
                            () -> AfterSaleScreens.confirmCancel(a, asNo, number)), 0.95f, false);
                    a.gap(bar, 10);
                    Phase2Ui.addWeighted(a, bar, Phase2Ui.solidButton(a, "查看售后进度",
                            () -> AfterSaleScreens.openDetail(a, asNo, false), true), 1.35f, false);
                } else if ("AWAITING_RETURN_SHIPMENT".equals(asStatus)) {
                    Phase2Ui.addWeighted(a, bar, Phase2Ui.dangerButton(a, "撤回申请",
                            () -> AfterSaleScreens.confirmCancel(a, asNo, number)), 0.95f, false);
                    a.gap(bar, 10);
                    Phase2Ui.addWeighted(a, bar, Phase2Ui.solidButton(a, "填写退货单号",
                            () -> AfterSaleScreens.openDetail(a, asNo, true), true), 1.35f, false);
                } else {
                    Phase2Ui.addWeighted(a, bar, Phase2Ui.softButton(a, "联系客服", () -> a.go(3)), 0.90f, false);
                    a.gap(bar, 10);
                    Phase2Ui.addWeighted(a, bar, Phase2Ui.solidButton(a, "查看售后进度",
                            () -> AfterSaleScreens.openDetail(a, asNo, false), true), 1.35f, false);
                }
            }
            case "REFUNDED" -> {
                Phase2Ui.addWeighted(a, bar, Phase2Ui.ghostButton(a, "联系客服", () -> a.go(3)), 0.90f, false);
                a.gap(bar, 10);
                Phase2Ui.addWeighted(a, bar, Phase2Ui.softButton(a, "查看退款详情", () -> {
                    if (!asNo.isEmpty()) AfterSaleScreens.openDetail(a, asNo, false);
                    else a.toast("已原路退回至原支付渠道");
                }), 1.35f, false);
            }
            default -> bar.addView(Phase2Ui.softButton(a, "联系客服", () -> a.go(3)), MATCH_PARENT, a.dp(44));
        }
    }
}
