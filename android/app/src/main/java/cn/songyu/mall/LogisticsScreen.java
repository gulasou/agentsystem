package cn.songyu.mall;

import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import static android.view.ViewGroup.LayoutParams.*;
import static cn.songyu.mall.MainActivity.*;

final class LogisticsScreen {
    static final String LOGISTICS = "物流追踪";

    static void open(MainActivity a, String orderNo) {
        if (a.busy) return;
        int current = ++a.navigation;
        a.screen = LOGISTICS;
        a.reading = true;
        a.problem = "";
        a.render();
        a.request(a.api.shop + "/orders/" + android.net.Uri.encode(orderNo) + "/logistics", null, data -> {
            if (a.navigation != current) return;
            a.reading = false;
            a.p2.logistics = data;
            a.render();
        }, e -> { if (a.navigation == current) a.failedPage(e); });
    }

    static String statusLabel(String code) {
        if ("DELIVERED".equals(code)) return "已签收";
        if ("IN_TRANSIT".equals(code)) return "运输中";
        return "待揽收";
    }

    static void render(MainActivity a) {
        JSONObject info = a.p2.logistics;
        if (info == null) { a.page.addView(a.label("暂无物流信息", 15, MUTED, false)); return; }
        String orderNo = Phase2Tokens.str(info, "order_no");
        String orderState = Phase2Tokens.str(info, "status");
        String logState = Phase2Tokens.str(info, "logistics_status");
        String company = Phase2Tokens.str(info, "logistics_company");
        String trackingNo = Phase2Tokens.str(info, "logistics_no");
        boolean delivered = "DELIVERED".equals(logState);

        LinearLayout header = a.card();
        LinearLayout top = a.box(true, 0);
        a.flex(top, a.label(company.isEmpty() ? "物流信息" : company, 16, INK, true));
        int bg = delivered ? Phase2Tokens.DONE_BG : Phase2Tokens.SHIPPED_BG;
        int bd = delivered ? Phase2Tokens.DONE_BORDER : Phase2Tokens.SHIPPED_BORDER;
        int fg = delivered ? Phase2Tokens.DONE_FG : Phase2Tokens.SHIPPED_FG;
        top.addView(Phase2Ui.badge(a, statusLabel(logState), bg, bd, fg));
        header.addView(top);
        a.gap(header, 8);

        LinearLayout trackRow = a.box(true, 10);
        a.round(trackRow, 0xfffaf9f5, 10);
        TextView trackText = a.label("运单号 " + (trackingNo.isEmpty() ? "暂无" : trackingNo), 13, INK, true);
        trackText.setFontFeatureSettings("tnum");
        a.flex(trackRow, trackText);
        if (!trackingNo.isEmpty()) {
            trackRow.addView(Phase2Ui.copyPill(a, "复制单号", "运单号", trackingNo, "运单号已复制"));
        }
        header.addView(trackRow, MATCH_PARENT, WRAP_CONTENT);
        if (!Phase2Tokens.str(info, "shipped_at").isEmpty()) {
            a.gap(header, 6);
            header.addView(a.label("发货时间：" + a.localTime(Phase2Tokens.str(info, "shipped_at")), 12, MUTED, false));
        }
        if ("SHIPPED".equals(orderState) && !Phase2Tokens.str(info, "auto_confirm_deadline_at").isEmpty()) {
            String rem = Phase2Tokens.autoConfirmRemaining(Phase2Tokens.str(info, "auto_confirm_deadline_at"), System.currentTimeMillis());
            header.addView(a.label("预计 " + rem + "后自动确认收货", 12, Phase2Tokens.SHIPPED_SUB, false));
        }
        if (a.order != null && a.order.optJSONObject("address_snapshot") != null) {
            JSONObject addr = a.order.optJSONObject("address_snapshot");
            String full = addr.optString("province") + addr.optString("city") + addr.optString("district") + addr.optString("detail_address");
            if (!full.isEmpty()) header.addView(a.label("收货地址：" + full, 12, MUTED, false));
        }

        if (delivered && "SHIPPED".equals(orderState)) {
            LinearLayout tip = a.card();
            a.outline(tip, Phase2Tokens.DONE_BG, Phase2Tokens.DONE_BORDER, 12);
            tip.addView(a.label("包裹已由本人签收，确认商品无误后可点击下方确认收货", 13, Phase2Tokens.DONE_FG, true));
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
                boolean evDone = "DELIVERED".equals(ev.optString("event_status"));
                int dot = first ? (evDone ? Phase2Tokens.DONE_FG : Phase2Tokens.SHIPPED_FG) : Phase2Tokens.TIMELINE_DOT;
                int halo = first ? (evDone ? 0xffd1ebdc : 0xffd2e5f0) : 0;
                String occurred = Phase2Tokens.str(ev, "occurred_at");
                String time = occurred.isEmpty() ? "" : a.localTime(occurred);
                Phase2Ui.timelineRow(a, timeline, "", Phase2Tokens.str(ev, "description"), time, dot, halo, first, false, last);
            }
        }

        LinearLayout bar = Phase2Ui.stickyBar(a);
        Phase2Ui.addWeighted(a, bar, Phase2Ui.ghostButton(a, "联系客服", () -> a.go(3)), 0.9f, false);
        a.gap(bar, 10);
        if (delivered && "SHIPPED".equals(orderState)) {
            Phase2Ui.addWeighted(a, bar, Phase2Ui.solidButton(a, "确认收货",
                    () -> OrderDetailScreen.confirmReceipt(a, orderNo), true), 1.3f, false);
        } else {
            Phase2Ui.addWeighted(a, bar, Phase2Ui.softButton(a, "刷新物流", () -> open(a, orderNo)), 1.3f, false);
        }
    }
}
