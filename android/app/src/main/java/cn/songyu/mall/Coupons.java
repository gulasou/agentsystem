package cn.songyu.mall;

import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

import static android.view.ViewGroup.LayoutParams.*;
import static cn.songyu.mall.Api.json;
import static cn.songyu.mall.MainActivity.*;
import static cn.songyu.mall.CustomerPages.*;
import static cn.songyu.mall.Phase2Tokens.str;

final class Coupons {
    final MainActivity a;
    final List<JSONObject> offers = new ArrayList<>();
    JSONObject quote, selected;
    FrameLayout overlay;
    private boolean manual;

    Coupons(MainActivity a) { this.a = a; }

    private static String yuan(long cents) {
        return money(cents).substring(1).replaceFirst("[.]00$", "");
    }

    void loadOffers(int current, int page) {
        if (page == 1) offers.clear();
        a.request(a.api.shop + "/coupons?page_size=50&page=" + page, null, result -> {
            if (current != a.navigation) return;
            JSONArray items = result.optJSONArray("items");
            for (int i = 0; i < items.length() && offers.size() < 2; i++) {
                JSONObject row = items.optJSONObject(i);
                if (row.optBoolean("can_claim") && row.optInt("remaining_quota") > 0) offers.add(row);
            }
            if (offers.isEmpty() && result.optBoolean("has_more")) loadOffers(current, page + 1);
            else if (a.sheet == null) a.redraw(true);
        }, e -> {});
    }

    void strip(LinearLayout info) {
        if (offers.isEmpty()) return;
        a.gap(info, 8);
        LinearLayout strip = a.box(true, 0);
        strip.setPadding(a.dp(10), 0, a.dp(10), 0);
        a.outline(strip, 0xfffdf6ea, 0xffefd9b4, 10);
        for (JSONObject row : offers) {
            String label = "满" + yuan(row.optLong("min_spend_cents")) + "减" + yuan(row.optLong("discount_cents"));
            TextView tag = a.chip(label, 11, CLAY, WHITE, 6);
            a.outline(tag, WHITE, 0xffe5b974, 5);
            tag.setMaxWidth(a.dp((a.width() - 120) / offers.size()));
            strip.addView(tag, WRAP_CONTENT, a.dp(20));
            a.gap(strip, 5);
        }
        a.flex(strip, new Space(a));
        strip.addView(a.label("领券 ›", 12, WARN, true));
        strip.setOnClickListener(v -> a.customer.open(CENTER));
        info.addView(strip, MATCH_PARENT, a.dp(34));
    }

    void tabs(JSONObject counts) {
        String[] codes = {"AVAILABLE", "USED", "EXPIRED"}, names = {"可使用", "已使用", "已过期"};
        LinearLayout bar = a.box(true, 0);
        bar.setBackgroundColor(WHITE);
        for (int i = 0; i < codes.length; i++) {
            String code = codes[i];
            boolean on = code.equals(a.customer.filter);
            LinearLayout tab = a.box(false, 0);
            tab.setGravity(Gravity.CENTER);
            TextView text = a.label(names[i] + " (" + counts.optInt(code) + ")", 13, on ? GREEN : MUTED, on);
            text.setGravity(Gravity.CENTER);
            tab.addView(text, MATCH_PARENT, a.dp(39));
            View indicator = new View(a);
            a.round(indicator, on ? GREEN : WHITE, 2);
            tab.addView(indicator, a.dp(22), Math.round(a.dp(5) / 2f));
            tab.setOnClickListener(v -> { a.customer.filter = code; a.customer.load(WALLET, 1); });
            a.flex(bar, tab);
        }
        a.page.addView(bar, MATCH_PARENT, a.dp(42));
        a.divider(a.page, 0xffeceee9);
        a.gap(a.page, 14);
    }

    private void claim(JSONObject row) {
        if (a.user == null) { a.login(CENTER); return; }
        if (a.busy) return;
        a.busy = true;
        a.request(a.api.shop + "/coupons/" + row.optString("id") + "/claim", json(), result -> {
            a.busy = false;
            a.toast("领取成功，下单满 ¥" + yuan(row.optLong("min_spend_cents")) + " 立减 ¥" + yuan(row.optLong("discount_cents")));
            a.customer.load(CENTER, 1);
        }, e -> {
            a.busy = false;
            a.error(e);
            if (e.status == 409) a.customer.load(CENTER, 1);
        });
    }

    private String validity(JSONObject row) {
        if (row.optInt("valid_days") > 0) return "领取后 " + row.optInt("valid_days") + " 天内有效";
        String from = a.localTime(row.optString("valid_from")).substring(0, 10);
        String until = a.localTime(row.optString("valid_until")).substring(0, 10);
        return from + " 至 " + (from.startsWith(until.substring(0, 4)) ? until.substring(5) : until);
    }

    void card(LinearLayout parent, JSONObject row, JSONObject choice) {
        boolean center = a.screen.equals(CENTER), sheet = a.screen.equals(CHECKOUT);
        boolean sold = center && row.optInt("remaining_quota") == 0
                && row.optInt("claimed_by_me") < row.optInt("per_user_limit");
        boolean muted = row.has("unusable_reason") || !center && !"AVAILABLE".equals(row.optString("status"));
        LinearLayout card = a.box(true, 0), face = a.box(false, 0), info = a.box(false, 0);
        a.outline(card, muted ? SOFT : WHITE, LINE, 16);
        card.setClipToOutline(true);
        card.setPadding(a.dp(1), a.dp(1), a.dp(1), a.dp(1));
        a.round(face, muted || sold ? SOFT : 0xfffbf4e8, 15);
        float r = a.dp(15);
        ((GradientDrawable)face.getBackground()).setCornerRadii(new float[]{r,r,0,0,0,0,r,r});
        face.setGravity(Gravity.CENTER);
        TextView value = a.label("¥" + yuan(row.optLong("discount_cents")), 26, muted || sold ? FAINT : CLAY, true);
        value.setSingleLine();
        value.setAutoSizeTextTypeUniformWithConfiguration(12, 26, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        value.setGravity(Gravity.CENTER);
        value.setFontFeatureSettings("tnum");
        face.addView(value, MATCH_PARENT, a.dp(42));
        face.addView(a.label("满 ¥" + yuan(row.optLong("min_spend_cents")) + " 可用", 11,
                muted || sold ? FAINT : 0xff7a4b14, false), WRAP_CONTENT, WRAP_CONTENT);
        card.addView(face, a.dp(a.width() < 330 ? 86 : 104), MATCH_PARENT);
        View line = new View(a) {
            final android.graphics.Paint paint = new android.graphics.Paint();
            @Override protected void onDraw(android.graphics.Canvas canvas) {
                paint.setColor(muted || sold ? LINE : 0xffe5c89a);
                for (int y = 0; y < getHeight(); y += a.dp(8))
                    canvas.drawRect(0, y, getWidth(), y + a.dp(4), paint);
            }
        };
        card.addView(line, a.dp(1), MATCH_PARENT);
        a.gap(card, 12);
        TextView title = a.label(center ? str(row, "name") : str(row, "coupon_name"), 14, muted ? FAINT : INK, true);
        title.setSingleLine();
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.addView(title);
        info.addView(a.label(validity(row), 11, muted ? FAINT : MUTED, false));
        a.flex(card, info);
        a.gap(card, 4);
        if (center) {
            info.addView(a.label("剩余 " + row.optInt("remaining_quota") + " 张 · 限领 " + row.optInt("per_user_limit") + " 张", 11, FAINT, false));
            boolean can = !sold && row.optBoolean("can_claim");
            TextView action = a.chip(sold ? "已抢光" : can ? "立即领取" : "已领取", 12,
                    sold ? 0xff55645d : can ? WHITE : SUCCESS, sold ? 0xffe6ece8 : can ? GREEN : TINT, 0);
            if (can) action.setOnClickListener(v -> claim(row));
            else if (!sold) a.outline(action, TINT, EDGE, 14);
            action.setEnabled(can);
            card.addView(action, a.dp(68), a.dp(28));
        } else if (sheet) {
            if (muted) info.addView(a.label(str(row, "unusable_reason"), 11, MUTED, false));
            else {
                if (best(row)) info.addView(a.chip("推荐最优", 11, SUCCESS, MINT, 7), WRAP_CONTENT, a.dp(20));
                radio(card, row == choice, () -> sheet(row));
            }
        } else if (muted) {
            String no = str(row, "used_order_no");
            if (!no.isEmpty()) info.addView(a.label("订单尾号 " + no.substring(Math.max(0, no.length() - 6)), 11, FAINT, false));
            card.addView(a.chip("USED".equals(row.optString("status")) ? "已使用" : "已过期", 12, MUTED, 0xffecefe9, 10),
                    WRAP_CONTENT, a.dp(24));
        } else {
            if (!OffsetDateTime.parse(row.optString("valid_until")).toInstant().isAfter(Instant.now().plusSeconds(259200)))
                info.addView(a.chip("即将过期", 11, WARN, AMBER, 6), WRAP_CONTENT, a.dp(20));
            TextView use = a.chip("去使用", 12, SUCCESS, MINT, 0);
            a.outline(use, MINT, EDGE, 14);
            use.setOnClickListener(v -> a.go(0));
            card.addView(use, a.dp(68), a.dp(28));
        }
        a.gap(card, 12);
        parent.addView(card, MATCH_PARENT, a.dp(96));
        a.gap(parent, 12);
    }

    void reset() {
        quote = selected = null;
        manual = false;
        overlay = null;
    }

    void preview() {
        int current = a.navigation;
        a.reading = true;
        a.problem = null;
        a.render();
        a.request(a.api.shop + "/coupons/preview", json("items", a.checkoutItems()), result -> {
            if (current != a.navigation) return;
            quote = result;
            String id = manual ? str(selected, "id") : str(result, "recommended_user_coupon_id");
            selected = null;
            JSONArray usable = result.optJSONArray("usable_coupons");
            for (int i = 0; i < usable.length(); i++) {
                JSONObject row = usable.optJSONObject(i);
                if (id.equals(str(row, "id"))) selected = row;
            }
            // A lost order acknowledgement may already have consumed the coupon.
            String key = a.scope() + ":request";
            if (retrying()) {
                try { selected = new JSONObject(a.prefs.getString(key + ":coupon", "{}")); }
                catch (org.json.JSONException ignored) { selected = null; }
                if (str(selected, "id").isEmpty()) selected = null;
            }
            a.reading = false;
            a.render();
        }, e -> {
            if (current != a.navigation) return;
            a.retryPage = this::preview;
            a.failedPage(e);
        });
    }

    private boolean retrying() {
        String key = a.scope() + ":request";
        return a.prefs.contains(key + ":retry") && a.quantityDigest().equals(a.prefs.getString(key + ":quantities", ""))
                && a.addressId.equals(a.prefs.getString(key + ":address", ""));
    }

    long subtotal(long amount) {
        return quote == null || retrying() ? amount : quote.optLong("subtotal_cents", amount);
    }

    boolean best(JSONObject row) {
        return row != null && str(row, "id").equals(str(quote, "recommended_user_coupon_id"));
    }

    long discount() { return selected == null ? 0 : selected.optLong("discount_cents"); }

    void entry(LinearLayout card) {
        int count = quote == null ? 0 : quote.optJSONArray("usable_coupons").length();
        LinearLayout row = a.box(true, 0);
        row.addView(a.label("优惠券", 14, INK, true));
        a.gap(row, 8);
        if (best(selected)) row.addView(a.chip("已选最优", 11, SUCCESS, MINT, 7), WRAP_CONTENT, a.dp(20));
        a.flex(row, new Space(a));
        row.addView(a.label(selected != null ? "-" + money(discount()) + " ›" : count > 0 ? count + " 张可用 ›" : "暂无可用券",
                14, selected != null ? CLAY : count > 0 ? GREEN : FAINT, true));
        if (quote != null && !a.placing && !retrying())
            row.setOnClickListener(v -> sheet(selected));
        card.addView(row, MATCH_PARENT, a.dp(40));
        a.divider(card, LINE);
    }

    void totals(LinearLayout card, long subtotal, long discount, String name, long shipping, long payable) {
        a.pair(card, "商品总额", money(subtotal));
        if (discount > 0) {
            LinearLayout row = a.box(true, 0);
            row.addView(a.label("优惠券减免", 13, MUTED, false));
            a.gap(row, 8);
            TextView label = a.label(name, 11, FAINT, false);
            label.setSingleLine();
            label.setEllipsize(android.text.TextUtils.TruncateAt.END);
            a.flex(row, label);
            row.addView(a.label("-" + money(discount), 14, CLAY, true));
            card.addView(row);
        }
        a.pair(card, "运费", shipping == 0 ? "包邮" : money(shipping));
        a.divider(card, LINE);
        LinearLayout row = a.box(true, 0);
        a.flex(row, a.label("实付金额", 14, INK, true));
        row.addView(a.amount(payable, 16, false));
        card.addView(row);
    }

    private void radio(LinearLayout row, boolean on, Runnable action) {
        TextView radio = a.chip(on ? "✓" : "", 13, WHITE, on ? GREEN : WHITE, 0);
        if (!on) a.outline(radio, WHITE, 0xffc8d4cc, 10);
        row.addView(radio, a.dp(20), a.dp(20));
        row.setOnClickListener(v -> action.run());
    }

    void close() { overlay = null; a.render(); }

    private void sheet(JSONObject choice) {
        if (overlay == null) overlay = SkuSheet.overlay(a, this::close);
        else overlay.removeViewAt(2);
        LinearLayout panel = SkuSheet.panel(a, overlay);
        LinearLayout head = a.box(true, 16), title = a.box(false, 0);
        title.addView(a.label("选择优惠券", 17, INK, true));
        title.addView(a.label("已按当前商品总额 " + money(quote.optLong("subtotal_cents")) + " 试算", 12, MUTED, false));
        a.flex(head, title);
        TextView x = a.chip("×", 18, MUTED, SOFT, 0);
        x.setOnClickListener(v -> close());
        head.addView(x, a.dp(28), a.dp(28));
        panel.addView(head);
        ScrollView scroll = new ScrollView(a);
        LinearLayout body = a.box(false, 0);
        body.setPadding(a.dp(16), 0, a.dp(16), a.dp(12));
        scroll.addView(body);
        panel.addView(scroll, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1));
        JSONArray usable = quote.optJSONArray("usable_coupons"), disabled = quote.optJSONArray("unusable_coupons");
        for (int i = 0; i < usable.length(); i++) card(body, usable.optJSONObject(i), choice);
        LinearLayout skip = a.box(true, 12);
        a.outline(skip, WHITE, LINE, 12);
        a.flex(skip, a.label("不使用优惠券", 14, INK, true));
        radio(skip, choice == null, () -> sheet(null));
        body.addView(skip);
        if (disabled.length() > 0) {
            a.gap(body, 10);
            body.addView(a.label("以下优惠券本单不可用", 12, MUTED, true));
            for (int i = 0; i < disabled.length(); i++) card(body, disabled.optJSONObject(i), null);
        }
        a.divider(panel, LINE);
        LinearLayout bar = a.box(true, 16);
        bar.setPadding(a.dp(16), 0, a.dp(16), 0);
        panel.addView(bar, MATCH_PARENT, a.dp(68));
        bar.addView(a.label(choice == null ? "本单不使用优惠券" : "已选 1 张，立减 " + money(choice.optLong("discount_cents")), 13, INK, true));
        a.gap(bar, 14);
        a.flex(bar, a.button("确认使用", true, () -> { manual = true; selected = choice; close(); }));
    }
}
