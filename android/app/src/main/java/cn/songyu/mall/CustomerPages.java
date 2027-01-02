package cn.songyu.mall;

import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;

import static android.view.ViewGroup.LayoutParams.*;
import static cn.songyu.mall.MainActivity.*;
import static cn.songyu.mall.Phase2Tokens.str;

final class CustomerPages {
    static final String CENTER = "领券中心", WALLET = "我的优惠券", FAVORITES = "我的收藏",
            REVIEWS = "全部评价", COMPOSE = "发表评价";
    static final int SOFT = 0xfff5f5f1, SUCCESS = 0xff1f6e4a, MINT = 0xffe5f3eb, EDGE = 0xffbfe0cd;
    final MainActivity a;
    final List<JSONObject> rows = new ArrayList<>();
    JSONObject data;
    String origin = "", filter = "";
    boolean paging;

    CustomerPages(MainActivity a) { this.a = a; }

    static boolean owns(String screen) {
        return switch (screen) {
            case CENTER, WALLET, FAVORITES, REVIEWS, COMPOSE -> true;
            default -> false;
        };
    }

    void open(String target) {
        if (!owns(a.screen)) origin = a.screen.equals(LOGIN) ? "" : a.screen;
        if (a.user == null && (target.equals(WALLET) || target.equals(FAVORITES))) {
            a.login(target);
            return;
        }
        filter = target.equals(WALLET) ? "AVAILABLE" : "";
        load(target, 1);
    }

    void load(String target, int page) {
        String path = switch (target) {
            case CENTER -> "/coupons?";
            case WALLET -> "/customer/coupons?status=" + filter + "&";
            case FAVORITES -> "/favorites?";
            default -> "/products/" + Uri.encode(a.detail) + "/reviews?" + filter;
        };
        paging = true;
        int current = page == 1 ? a.beginPage(target, () -> load(target, 1), false) : a.navigation;
        a.request(a.api.shop + path + "page=" + page + "&page_size=10", null, result -> {
            if (a.navigation != current) return;
            paging = a.reading = false;
            if (page == 1) rows.clear();
            data = result;
            JSONArray items = result.optJSONArray("items");
            for (int i = 0; i < items.length(); i++) rows.add(items.optJSONObject(i));
            a.redraw(page > 1);
        }, e -> {
            if (a.navigation != current) return;
            paging = false;
            if (page == 1) a.failedPage(e);
            else { a.redraw(true); a.error(e); }
        });
    }

    void title(LinearLayout top) {
        if (a.reading || a.problem != null) return;
        if (CENTER.equals(a.screen)) top.addView(link("我的券", () -> open(WALLET)), WRAP_CONTENT, a.dp(30));
        if (WALLET.equals(a.screen)) top.addView(link(CENTER, () -> open(CENTER)), WRAP_CONTENT, a.dp(30));
        if (FAVORITES.equals(a.screen) && data.optInt("unavailable_count") > 0) {
            TextView clear = link("清理已下架", () -> a.confirm("确认清理全部已下架收藏商品？", "在售商品会保留在收藏中。",
                    "确认清理", () -> favorite("unavailable", false)));
            a.outline(clear, WHITE, LINE, 15);
            top.addView(clear, WRAP_CONTENT, a.dp(30));
        }
    }

    TextView link(String title, Runnable action) {
        TextView v = a.chip(title, 12, GREEN, LIGHT, 12);
        v.setOnClickListener(view -> action.run());
        return v;
    }

    void render() {
        if (a.screen.equals(WALLET)) a.coupons.tabs(data.optJSONObject("counts"));
        if (a.screen.equals(REVIEWS)) a.reviews.filters(data.optJSONObject("review_summary"));
        if (rows.isEmpty()) {
            boolean fav = a.screen.equals(FAVORITES), mine = a.screen.equals(WALLET);
            a.gap(a.page, 76);
            LinearLayout empty = a.card();
            empty.setGravity(Gravity.CENTER);
            a.gap(empty, 20);
            empty.addView(a.label(fav ? "♡" : "◇", 36, GREEN, false), WRAP_CONTENT, WRAP_CONTENT);
            empty.addView(a.label(fav ? "还没有收藏商品，去商城逛逛" : mine ? "暂无可用优惠券，去领券中心看看"
                    : a.screen.equals(CENTER) ? "暂时没有可领取的优惠券"
                    : filter.isEmpty() ? "暂无买家评价，欢迎收货后分享体验" : "暂时没有带图评价", 14, MUTED, false), WRAP_CONTENT, WRAP_CONTENT);
            a.gap(empty, 12);
            if (mine || fav) empty.addView(a.button(fav ? "去逛逛" : "去领券中心", false,
                    () -> { if (fav) a.go(0); else open(CENTER); }), WRAP_CONTENT, a.dp(40));
            a.gap(empty, 20);
            return;
        }
        for (JSONObject row : rows) {
            switch (a.screen) {
                case FAVORITES -> favoriteCard(row);
                case REVIEWS -> a.reviews.entry(a.card(), row);
                default -> a.coupons.card(a.page, row, null);
            }
        }
        boolean more = data.optBoolean("has_more");
        TextView tail = a.label(more ? "加载更多" : "已展示全部" + (FAVORITES.equals(a.screen) ? "收藏" :
                REVIEWS.equals(a.screen) ? "评价" : "优惠券"), 12, MUTED, false);
        tail.setGravity(Gravity.CENTER);
        a.page.addView(tail);
        if (more) {
            Runnable next = () -> {
                if (paging) return;
                tail.setText("正在加载更多…");
                load(a.screen, data.optInt("page") + 1);
            };
            tail.setOnClickListener(v -> next.run());
            a.scroll.setOnScrollChangeListener((v,x,y,ox,oy) -> {
                if (v == a.scroll && y > oy && !v.canScrollVertically(1)) next.run();
            });
        }
    }

    void toggle(LinearLayout row, JSONObject p) {
        boolean active = p.optBoolean("is_favorited");
        TextView heart = a.chip(active ? "♥ 已收藏" : "♡ 收藏", 12, active ? CLAY : MUTED, WHITE, 10);
        a.outline(heart, active ? 0xfffbf1ee : WHITE, active ? 0xffefc6bf : LINE, 18);
        heart.setContentDescription(active ? "已收藏" : "收藏");
        heart.setOnClickListener(v -> {
            if (a.user == null) a.login(PRODUCT);
            else favorite(p.optString("code"), !active);
        });
        row.addView(heart, WRAP_CONTENT, a.dp(40));
    }

    private void favorite(String code, boolean add) {
        if (a.busy) return;
        a.busy = true;
        a.request(add ? "PUT" : "DELETE", a.api.shop + "/favorites/" + Uri.encode(code), null, result -> {
            a.busy = false;
            JSONObject p = a.products.get(code);
            if (p != null) put(p, "is_favorited", result.optBoolean("is_favorited"));
            if (!code.equals("unavailable")) a.toast(add ? "已加入收藏" : "已取消收藏");
            if (FAVORITES.equals(a.screen)) load(FAVORITES, 1);
            else a.redraw(true);
        }, e -> { a.busy = false; a.error(e); });
    }

    private void favoriteCard(JSONObject row) {
        boolean available = row.optBoolean("is_available"), sold = row.optBoolean("is_sold_out");
        boolean multi = row.optBoolean("has_multi_sku");
        String code = row.optString("product_code");
        LinearLayout card = a.box(true, 12), info = a.box(false, 0), actions = a.box(true, 0);
        a.outline(card, available ? WHITE : SOFT, LINE, 16);
        View photo = a.photos.view(str(row, "primary_image_url"), 84, available && sold, 12);
        if (!available) photo.setAlpha(.55f);
        card.addView(photo, a.dp(84), a.dp(84));
        a.gap(card, 10);
        TextView name = a.label(str(row, "name"), 14, available ? INK : FAINT, true);
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.addView(name);
        info.addView(a.label(str(row, "category") + (multi ? " · 多规格" : ""), 11, MUTED, false));
        if (available) {
            card.setOnClickListener(v -> {
                put(row, "code", code);
                put(row, "price_cents", row.optLong("min_price_cents"));
                put(row, "is_favorited", true);
                a.products.put(code, row);
                a.openProduct(code, false);
            });
            TextView price = a.amount(row.optLong("min_price_cents"), 16, sold);
            if (multi) a.startingPrice(price);
            a.flex(actions, price);
        } else {
            actions.addView(a.chip("商品已下架", 11, MUTED, 0xffecefe9, 8), WRAP_CONTENT, a.dp(24));
            a.flex(actions, new Space(a));
        }
        TextView remove = a.chip("取消收藏", 11, MUTED, WHITE, 7);
        a.outline(remove, WHITE, LINE, 14);
        remove.setOnClickListener(v -> favorite(code, false));
        actions.addView(remove, WRAP_CONTENT, a.dp(28));
        if (available && !sold) {
            a.gap(actions, 5);
            actions.addView(link(multi ? "选规格" : "加购", () -> {
                if (multi) a.openProduct(code, true);
                else a.cart.add(Api.json("code", code), null, 1);
            }), WRAP_CONTENT, a.dp(28));
        }
        info.addView(actions);
        a.flex(card, info);
        a.page.addView(card);
        a.gap(a.page, 10);
    }
}
