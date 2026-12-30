package cn.songyu.mall;

import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.DateTimeException;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

import static android.view.ViewGroup.LayoutParams.*;
import static cn.songyu.mall.MainActivity.*;
import static cn.songyu.mall.Phase2Tokens.*;

final class LogisticsScreen {
    static final String LOGISTICS = "物流追踪";

    static void open(MainActivity a, String orderNo) {
        if (a.busy || (a.reading && LOGISTICS.equals(a.screen))) return;
        int current = a.beginPage(LOGISTICS, () -> open(a, orderNo), orderNo.equals(str(a.p2.logistics, "order_no")));
        if (a.refreshingPage) {
            TextView refresh = a.root.findViewWithTag(LOGISTICS);
            refresh.setEnabled(false);
            refresh.setText("同步中…");
            LinearLayout top = (LinearLayout) refresh.getParent();
            View spinner = Phase2Ui.spinner(a, GREEN);
            spinner.setTag("logistics-spinner");
            top.addView(spinner, top.indexOfChild(refresh), new LinearLayout.LayoutParams(a.dp(12), a.dp(12)));
        }
        a.request(a.api.shop + "/orders/" + android.net.Uri.encode(orderNo) + "/logistics", null, data -> {
            if (a.navigation != current) return;
            a.reading = false;
            a.p2.logistics = data;
            a.p2.syncedAt = now();
            a.render();
        }, e -> {
            if (a.navigation != current) return;
            if (!a.refreshingPage) { a.failedPage(e); return; }
            a.reading = a.refreshingPage = false;
            TextView refresh = a.root.findViewWithTag(LOGISTICS);
            refresh.setEnabled(true);
            refresh.setText("刷新");
            LinearLayout top = (LinearLayout) refresh.getParent();
            top.removeView(top.findViewWithTag("logistics-spinner"));
            a.toast("暂时无法刷新，已保留上次轨迹，请稍后重试");
        });
    }

    static String now() {
        return LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"));
    }

    static boolean fallback(JSONObject info) {
        return info.optBoolean("degraded") || "LOCAL_FALLBACK".equals(str(info, "track_source"));
    }

    static void source(MainActivity a, LinearLayout card, JSONObject info, String syncedAt) {
        boolean degraded = fallback(info);
        boolean live = !degraded && "THIRD_PARTY".equals(str(info, "track_source"));
        int fg = live ? SHIPPED_FG : degraded ? MUTED : REFUND_FG;
        LinearLayout row = a.box(true, 0), badge = a.box(true, 0);
        a.outline(badge, live ? SHIPPED_BG : CANCEL_BG, live ? SHIPPED_BORDER : REFUND_BORDER, 12);
        badge.setPadding(a.dp(8), 0, a.dp(8), 0);
        View dot = new View(a);
        a.round(dot, fg, 3);
        badge.addView(dot, a.dp(6), a.dp(6));
        a.gap(badge, 4);
        String title = live ? "快递100 · 实时轨迹" : degraded ? "本地节点 · 降级展示" : "商家登记轨迹";
        TextView label = a.label(title, 11, fg, true);
        label.setPadding(0, 0, 0, 0);
        badge.addView(label);
        row.addView(badge, WRAP_CONTENT, a.dp(22));
        a.flex(row, new View(a));
        if (live || degraded) {
            TextView hint = a.label(live ? "最近同步 " + syncedAt : "支持手动刷新", 11, FAINT, false);
            hint.setTypeface(Typeface.MONOSPACE);
            row.addView(hint);
        }
        a.gap(card, 8);
        card.addView(row);
    }

    static void notice(MainActivity a, Runnable reload) {
        LinearLayout bar = a.box(true, 0), text = a.box(false, 0);
        a.outline(bar, AMBER, 0xfff0d5a8, 14);
        bar.setPadding(a.dp(14), a.dp(11), a.dp(14), a.dp(11));
        text.addView(a.label("实时轨迹暂不可用，当前展示本地发货节点", 12, WARN, true));
        text.addView(a.label("包裹正在正常配送中，可稍后点击重试或复制运单号自行核对", 11, 0xff6b4a1a, false));
        a.flex(bar, text);
        a.gap(bar, 8);
        TextView retry = Phase2Ui.badge(a, "重试", WHITE, HOLD_BORDER, WARN);
        retry.setTextSize(11);
        retry.setOnClickListener(v -> { if (!a.reading && !a.busy) reload.run(); });
        bar.addView(retry, WRAP_CONTENT, a.dp(26));
        a.page.addView(bar);
        a.gap(a.page, 12);
    }

    static String statusLabel(String code) {
        if ("DELIVERED".equals(code)) return "已签收";
        if ("IN_TRANSIT".equals(code)) return "运输中";
        return "待揽收";
    }

    static void render(MainActivity a) {
        JSONObject info = a.p2.logistics;
        if (info == null) { a.page.addView(a.label("暂无物流信息", 15, MUTED, false)); return; }
        String orderNo = str(info, "order_no");
        String orderState = str(info, "status");
        String logState = str(info, "logistics_status");
        String company = str(info, "logistics_company");
        String trackingNo = str(info, "logistics_no");
        boolean delivered = "DELIVERED".equals(logState);

        LinearLayout header = a.card();
        LinearLayout top = a.box(true, 0);
        TextView mark = a.label("运", 16, SHIPPED_FG, true);
        mark.setGravity(Gravity.CENTER);
        a.round(mark, SHIPPED_BG, 18);
        top.addView(mark, a.dp(36), a.dp(36));
        a.gap(top, 8);
        a.flex(top, a.label(company.isEmpty() ? "物流信息" : company, 16, INK, true));
        int bg = delivered ? DONE_BG : SHIPPED_BG;
        int bd = delivered ? DONE_BORDER : SHIPPED_BORDER;
        int fg = delivered ? DONE_FG : SHIPPED_FG;
        top.addView(Phase2Ui.badge(a, statusLabel(logState), bg, bd, fg));
        header.addView(top);
        source(a, header, info, a.p2.syncedAt);
        a.gap(header, 10);

        LinearLayout trackRow = a.box(true, 10);
        a.outline(trackRow, 0xfffaf9f5, 0xffeceee9, 10);
        TextView trackText = a.label("运单号 " + (trackingNo.isEmpty() ? "暂无" : trackingNo), 13, INK, true);
        trackText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        trackText.setSingleLine();
        a.flex(trackRow, trackText);
        if (!trackingNo.isEmpty()) {
            TextView copy = Phase2Ui.copyPill(a, "复制单号", "运单号", trackingNo, "已复制运单号");
            a.outline(copy, WHITE, DONE_BORDER, 14);
            copy.setTextColor(DONE_FG);
            copy.setTextSize(11);
            trackRow.addView(copy, WRAP_CONTENT, a.dp(24));
        }
        header.addView(trackRow, MATCH_PARENT, WRAP_CONTENT);
        if (!str(info, "shipped_at").isEmpty()) {
            a.gap(header, 6);
            header.addView(a.label("发货时间：" + a.localTime(str(info, "shipped_at")), 12, MUTED, false));
        }
        if ("SHIPPED".equals(orderState) && !str(info, "auto_confirm_deadline_at").isEmpty()) {
            String rem = autoConfirmRemaining(str(info, "auto_confirm_deadline_at"), System.currentTimeMillis());
            header.addView(a.label("预计 " + rem + "后自动确认收货", 12, SHIPPED_SUB, false));
        }
        if (a.order != null && a.order.optJSONObject("address_snapshot") != null) {
            JSONObject addr = a.order.optJSONObject("address_snapshot");
            String full = addr.optString("province") + addr.optString("city") + addr.optString("district");
            if (!full.isEmpty()) header.addView(a.label("收货地址：" + full + " ****", 12, MUTED, false));
        }

        if (fallback(info)) notice(a, () -> open(a, orderNo));
        if (delivered && "SHIPPED".equals(orderState)) {
            LinearLayout tip = a.card();
            a.outline(tip, DONE_BG, DONE_BORDER, 12);
            tip.addView(a.label("包裹已由本人签收，确认商品无误后可点击下方确认收货", 13, DONE_FG, true));
        }

        LinearLayout timeline = a.card();
        timeline.addView(a.label("物流轨迹", 15, INK, true));
        a.gap(timeline, 10);
        JSONArray events = info.optJSONArray("events");
        if (events == null || events.length() == 0) {
            timeline.addView(a.label("商家已发货，等待快递公司揽收更新", 14, MUTED, false));
            a.gap(timeline, 10);
            timeline.addView(Phase2Ui.softButton(a, "刷新轨迹", () -> open(a, orderNo)));
        } else {
            for (int i = 0; i < events.length(); i++) {
                JSONObject ev = events.optJSONObject(i);
                boolean first = i == 0;
                boolean last = i == events.length() - 1;
                String state = ev.optString("event_status", ev.optString("status"));
                boolean evDone = "DELIVERED".equals(state) || "签收".equals(state);
                boolean live = !fallback(info) && "THIRD_PARTY".equals(str(info, "track_source"));
                int dot = first ? (evDone ? DONE_FG : live ? SHIPPED_FG : GREEN) : TIMELINE_DOT;
                int halo = first ? (evDone ? 0xffd1ebdc : live ? 0xffd2e5f0 : LIGHT) : 0;
                String occurred = str(ev, "occurred_at");
                String time = str(ev, "time");
                if (!occurred.isEmpty()) {
                    try { time = a.localTime(occurred); }
                    catch (DateTimeException ignored) { time = occurred; }
                }
                Phase2Ui.timelineRow(a, timeline, "", str(ev, "description"), time, dot, halo, first, false, last);
            }
        }

        if (fallback(info)) timeline.addView(a.label("恢复实时同步后将自动补全沿途轨迹", 11, FAINT, false));
        LinearLayout bar = Phase2Ui.stickyBar(a);
        Phase2Ui.addWeighted(a, bar, Phase2Ui.ghostButton(a, "联系客服", () -> a.go(3)), 0.9f, false);
        a.gap(bar, 10);
        if ("SHIPPED".equals(orderState)) {
            Phase2Ui.addWeighted(a, bar, Phase2Ui.solidButton(a, "确认收货",
                    () -> OrderDetailScreen.confirmReceipt(a, orderNo), true), 1.3f, false);
        } else if ("COMPLETED".equals(orderState) && a.order != null
                && !isAfterSaleWindowExpired(a.order, System.currentTimeMillis())) {
            Phase2Ui.addWeighted(a, bar, Phase2Ui.solidButton(a, "申请退货退款",
                    () -> AfterSaleScreens.openApply(a, a.order), true), 1.3f, false);
        } else {
            Phase2Ui.addWeighted(a, bar, Phase2Ui.softButton(a, "刷新物流", () -> open(a, orderNo)), 1.3f, false);
        }
    }
}
