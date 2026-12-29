package cn.songyu.mall;

import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import static android.view.ViewGroup.LayoutParams.*;
import static cn.songyu.mall.MainActivity.*;
import static cn.songyu.mall.Phase2Tokens.*;

enum NetworkIssue {
    TLS("安全连接校验未通过", "当前网络环境证书异常或设备时间不准确，为保障您的账号与资金安全已暂停访问。请切换可信网络或核对系统时间后重试。",
            "重新检测连接", "联系客服指引", R.drawable.shield, PINK, FAIL_BORDER, RED),
    OFFLINE("网络连接不太顺畅", "当前未接入网络或请求超时，您的订单与购物车数据不受影响。请检查网络状态后点击重试。",
            "点击重试", "", R.drawable.offline, CANCEL_BG, REFUND_BORDER, REFUND_FG),
    MAINTENANCE("松屿服务正在维护升级", "系统正在进行例行维护以提升稳定性，预计很快恢复。您已支付的订单与资金安全无忧，请稍后再试。",
            "稍后重试", "查看公告 / 联系客服", R.drawable.maintenance, AMBER, 0xfff0d5a8, WARN);

    final String title, body, retry, contact;
    final int icon, background, border, color;

    NetworkIssue(String title, String body, String retry, String contact, int icon, int background, int border, int color) {
        this.title = title;
        this.body = body;
        this.retry = retry;
        this.contact = contact;
        this.icon = icon;
        this.background = background;
        this.border = border;
        this.color = color;
    }

    static NetworkIssue from(Api.Failure failure) {
        if (failure == null) return null;
        if (failure.status == 503 || "SERVICE_UNAVAILABLE".equals(failure.code)) return MAINTENANCE;
        if ("TLS_FAILED".equals(failure.code)) return TLS;
        return failure.status <= 0 || failure.status == 408 || failure.status == 504 ? OFFLINE : null;
    }

    void page(MainActivity activity, Runnable reload) {
        LinearLayout card = activity.card();
        activity.outline(card, WHITE, LINE, 16);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        int horizontal = activity.dp(20), vertical = activity.dp(24);
        card.setPadding(horizontal, vertical, horizontal, vertical);
        ImageView symbol = new ImageView(activity);
        symbol.setImageResource(icon);
        symbol.setScaleType(ImageView.ScaleType.CENTER);
        activity.outline(symbol, background, border, 26);
        card.addView(symbol, activity.dp(52), activity.dp(52));
        activity.gap(card, 12);
        TextView heading = activity.label(title, 17, INK, true);
        heading.setGravity(Gravity.CENTER);
        card.addView(heading);
        TextView description = activity.label(body, 13, MUTED, false);
        description.setLineSpacing(0, 1.5f);
        description.setGravity(Gravity.CENTER);
        card.addView(description);
        activity.gap(card, 16);
        card.addView(activity.button(retry, true, reload));
        if (!contact.isEmpty()) {
            activity.gap(card, 10);
            Runnable support = () -> activity.go(3);
            card.addView(this == TLS ? Phase2Ui.ghostButton(activity, contact, support) : activity.button(contact, false, support));
        }
    }

    void banner(MainActivity activity, Runnable reload) {
        if (activity.warning != null) activity.root.removeView(activity.warning);
        LinearLayout row = activity.box(true, 10);
        activity.warning = row;
        activity.outline(row, background, border, 12);
        boolean payment = activity.screen.equals(CHECKOUT) || activity.screen.equals(CashierScreens.CASHIER);
        activity.flex(row, activity.label(title + (payment ? "，请勿重复下单" : ""), 13, color, true));
        TextView button = Phase2Ui.badge(activity, "重试", WHITE, border, color);
        button.setOnClickListener(view -> {
            if (activity.busy || activity.reading) return;
            activity.root.removeView(row);
            reload.run();
        });
        row.addView(button, WRAP_CONTENT, activity.dp(26));
        var params = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        params.setMargins(activity.dp(16), 0, activity.dp(16), activity.dp(12));
        activity.root.addView(row, 1, params);
    }
}
