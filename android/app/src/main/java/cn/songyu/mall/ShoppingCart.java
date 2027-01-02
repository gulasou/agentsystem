package cn.songyu.mall;

import android.content.SharedPreferences;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.*;

import static android.view.ViewGroup.LayoutParams.*;
import static cn.songyu.mall.MainActivity.*;
import static cn.songyu.mall.Api.json;
import static cn.songyu.mall.Phase2Tokens.str;

final class ShoppingCart {
    private final MainActivity a;
    final Map<String,JSONObject> rows = new TreeMap<>();
    JSONArray invalid = new JSONArray();
    JSONObject direct;
    boolean warning, pending, dismissed;
    FrameLayout modal;

    ShoppingCart(MainActivity a) { this.a = a; }

    static JSONObject item(JSONObject p, JSONObject sku, int qty) {
        String image = str(sku, "image_url");
        String spec = sku == null ? str(p, "unit_spec") : str(sku, "spec_name");
        return json("product_code", p.optString("code"), "product_name", p.optString("name"),
                "sku_id", sku == null ? p.optString("default_sku_id") : sku.optString("sku_id"),
                "sku_name", spec.isEmpty() ? "默认规格" : spec,
                "image_url", image.isEmpty() ? str(p, "primary_image_url") : image,
                "stock_qty", (sku == null ? p : sku).optInt("stock_qty"),
                "unit_price_cents", (sku == null ? p : sku).optLong("price_cents"), "qty", qty, "selected", true);
    }

    private String local() { return a.api.store + ":guest"; }

    private void read(String key) {
        try {
            JSONArray data = new JSONArray(a.prefs.getString(key, "[]"));
            for (int i = 0; i < data.length(); i++) {
                JSONObject row = data.getJSONObject(i);
                rows.put(row.getString("sku_id"), row);
            }
        } catch (JSONException ignored) { rows.clear(); }
    }

    void restore() {
        rows.clear();
        invalid = new JSONArray();
        direct = null;
        modal = null;
        dismissed = warning = pending = false;
        if (a.user == null) read(local());
        // A cold start or store switch may never reach sync if the catalog request fails.
        else if (a.prefs.contains(a.scope() + ":mergeBody") && a.prefs.contains(local()))
            claim(new JSONArray());
    }

    void migrate(JSONArray catalog) {
        String prefix = a.api.store + ":cart:";
        var edit = a.prefs.edit();
        for (int i = 0; i < catalog.length(); i++) {
            JSONObject p = catalog.optJSONObject(i);
            String old = prefix + p.optString("code");
            int qty = a.prefs.getInt(old, 0);
            if (qty <= 0) continue;
            String id = p.optString("default_sku_id");
            if (rows.containsKey(id)) qty += rows.get(id).optInt("qty");
            rows.put(id, item(p, null, Math.min(99, qty)));
            edit.remove(old);
        }
        edit.putString(local(), new JSONArray(rows.values()).toString()).apply();
    }

    int count() {
        int count = 0;
        for (JSONObject row : rows.values()) count += row.optInt("qty");
        for (int i = 0; i < invalid.length(); i++) count += invalid.optJSONObject(i).optInt("qty");
        return count;
    }

    List<JSONObject> selected() {
        if (direct != null) return Collections.singletonList(direct);
        List<JSONObject> items = new ArrayList<>();
        for (JSONObject row : rows.values()) if (row.optBoolean("selected")) items.add(row);
        return items;
    }

    long total() {
        long sum = 0;
        for (JSONObject row : selected()) {
            try { sum = Math.addExact(sum, Math.multiplyExact(row.optLong("unit_price_cents"), row.optLong("qty"))); }
            catch (ArithmeticException e) { return -1; }
        }
        return sum;
    }

    private void appendLegacy(JSONArray items, JSONArray catalog, SharedPreferences.Editor edit) {
        Set<String> active = a.prefs.getStringSet(a.scope() + ":legacyMerging", Collections.emptySet());
        String prefix = a.scope() + ":cart:";
        Map<String, JSONObject> legacy = new HashMap<>();
        for (var entry : a.prefs.getAll().entrySet()) {
            if (!entry.getKey().startsWith(prefix) || !(entry.getValue() instanceof Integer qty) || qty <= 0) continue;
            String code = entry.getKey().substring(prefix.length());
            if (active.contains(code)) continue;
            JSONObject row = json("product_code", code, "qty", Math.min(99, qty), "selected", true, "legacy", true);
            legacy.put(code, row);
            items.put(row);
            edit.remove(entry.getKey());
        }
        if (legacy.isEmpty()) return;
        // On sign-in the catalog can be paged. The server resolves omitted SKU IDs to the default.
        if (catalog == null) catalog = new JSONArray(a.products.values());
        for (int i = 0; i < catalog.length(); i++) {
            JSONObject p = catalog.optJSONObject(i);
            JSONObject row = legacy.get(p.optString("code"));
            if (row != null) put(row, "sku_id", p.optString("default_sku_id", null));
        }
    }

    private JSONArray saved(String key) {
        try { return new JSONArray(a.prefs.getString(key, "[]")); }
        catch (JSONException ignored) { return new JSONArray(); }
    }

    private boolean claim(JSONArray catalog) {
        String key = a.scope() + ":mergeQueue";
        JSONArray queue = saved(key), guest = saved(local());
        int before = queue.length();
        var edit = a.prefs.edit().remove(local());
        for (int i = 0; i < guest.length(); i++) queue.put(guest.optJSONObject(i));
        appendLegacy(queue, catalog, edit);
        if (queue.length() == before && !a.prefs.contains(local())) return true;
        if (queue.length() > 0) edit.putString(key, queue.toString());
        return persist(edit);
    }

    void sync(Runnable done) { sync(null, done); }

    void sync(JSONArray catalog, Runnable done) {
        if (pending) return;
        dismissed = false;
        if (a.prefs.contains(a.scope() + ":mergeBody")) {
            // Claim new rows without changing the key or payload of an unacknowledged write.
            if (!claim(catalog)) done.run();
            else if (a.prefs.getBoolean(a.scope() + ":mergeRejected", false)) retry(done);
            else request("GET", "", null, done);
            return;
        }
        JSONArray queue = saved(local());
        var edit = a.prefs.edit().remove(local());
        appendLegacy(queue, catalog, edit);
        if (queue.length() == 0) request("GET", "", null, done);
        else promote(edit, queue, done);
    }

    private boolean persist(SharedPreferences.Editor edit) {
        if (edit.commit()) return true;
        a.toast("本地购物车保存失败，请稍后重试");
        return false;
    }

    private void promote(SharedPreferences.Editor edit, JSONArray queue, Runnable done) {
        String scope = a.scope();
        JSONArray guest = new JSONArray(), legacy = new JSONArray(), rest = new JSONArray();
        for (int i = 0; i < queue.length(); i++) {
            JSONObject row = queue.optJSONObject(i);
            if (i >= 100) rest.put(row);
            else if (row.optBoolean("legacy")) legacy.put(row);
            else guest.put(row);
        }
        if (rest.length() == 0) edit.remove(scope + ":mergeQueue");
        else edit.putString(scope + ":mergeQueue", rest.toString());
        JSONArray items = new JSONArray();
        for (int i = 0; i < guest.length(); i++) {
            JSONObject row = guest.optJSONObject(i);
            items.put(json("product_code", row.optString("product_code"), "sku_id", row.optString("sku_id"),
                    "qty", row.optInt("qty"), "selected", row.optBoolean("selected")));
        }
        Set<String> codes = new HashSet<>();
        for (int i = 0; i < legacy.length(); i++) {
            JSONObject row = legacy.optJSONObject(i);
            row.remove("legacy");
            String code = row.optString("product_code");
            codes.add(code);
            edit.putInt(scope + ":cart:" + code, row.optInt("qty"));
            items.put(row);
        }
        // Freeze the ordered request with its key before the first additive write.
        JSONObject body = json("items", items, "merge_request_id", UUID.randomUUID().toString());
        edit.putString(scope + ":merging", guest.toString()).putString(scope + ":mergeBody", body.toString());
        if (!codes.isEmpty()) edit.putStringSet(scope + ":legacyMerging", codes);
        if (persist(edit)) request("POST", "/merge", body, done, codes);
        else done.run();
    }

    private JSONObject batch() {
        try { return new JSONObject(a.prefs.getString(a.scope() + ":mergeBody", "{}")); }
        catch (JSONException e) { return json(); }
    }

    private void retry(Runnable done) {
        JSONObject body = batch();
        if (pending || !body.has("merge_request_id")) return;
        a.prefs.edit().remove(a.scope() + ":mergeRejected").apply();
        Set<String> legacy = a.prefs.getStringSet(a.scope() + ":legacyMerging", Collections.emptySet());
        request("POST", "/merge", body, done, new HashSet<>(legacy));
    }

    private void request(String method, String path, JSONObject body, Runnable done) {
        request(method, path, body, done, Collections.emptySet());
    }

    private void request(String method, String path, JSONObject body, Runnable done, Set<String> legacy) {
        if (pending) return;
        pending = true;
        a.request(method, a.api.shop + "/cart" + path, body, data -> {
            pending = false;
            SharedPreferences.Editor edit = null;
            if (path.equals("/merge")) {
                edit = a.prefs.edit().remove(a.scope() + ":merging").remove(a.scope() + ":mergeBody")
                        .remove(a.scope() + ":mergeRejected");
                JSONArray warnings = data.optJSONArray("warnings");
                warning |= warnings.length() > 0;
                if (!legacy.isEmpty()) {
                    edit.remove(a.scope() + ":legacyMerging");
                    for (int i = 0; i < warnings.length(); i++) {
                        JSONObject w = warnings.optJSONObject(i);
                        if (w.optInt("final_qty") == 0) legacy.remove(w.optString("product_code"));
                    }
                    if (data.optInt("merged_count", 1) > 0)
                        for (String code : legacy) edit.remove(a.scope() + ":cart:" + code);
                }
            }
            JSONObject cart = data.has("cart") ? data.optJSONObject("cart") : data;
            rows.clear();
            JSONArray valid = cart.optJSONArray("valid_items");
            for (int i = 0; i < valid.length(); i++) {
                JSONObject row = valid.optJSONObject(i);
                rows.put(row.optString("sku_id"), row);
            }
            invalid = cart.optJSONArray("invalid_items");
            if (method.equals("GET") && rows.isEmpty() && invalid.length() == 0)
                read(a.scope() + ":request:retry");
            else if (!method.equals("GET")) a.prefs.edit().remove(a.scope() + ":request:retry").apply();
            if (edit != null) {
                JSONArray queue = saved(a.scope() + ":mergeQueue");
                if (queue.length() > 0) {
                    promote(edit, queue, done);
                    return;
                }
                edit.apply();
            }
            done.run();
        }, e -> {
            pending = false;
            if (path.equals("/merge")) {
                if (e.status >= 400 && e.status < 500) {
                    a.prefs.edit().putBoolean(a.scope() + ":mergeRejected", true).apply();
                    if (e.status == 401) return;
                }
                dismissed = false;
                done.run();
                return;
            }
            if (a.reading && a.screen.equals(LOGIN)) { a.reading = false; a.show(""); }
            if (a.loading) done.run();
            a.error(e);
        });
    }

    private void save() {
        a.prefs.edit().putString(local(), new JSONArray(rows.values()).toString()).apply();
        a.redraw(true);
    }

    void add(JSONObject p, JSONObject sku, int qty) {
        if (a.offline || pending) { a.toast(a.offline ? "请先连接商城服务" : "正在同步购物车，请稍后再试"); return; }
        if (sku == null) {
            if (a.unavailableSpecs(p)) return;
            // The default may be off shelf even when one other SKU is still active.
            JSONArray options = p.optJSONArray("skus");
            if (options == null) {
                pending = true;
                a.requestProduct(p.optString("code"), detail -> {
                    pending = false;
                    add(detail, null, qty);
                }, failure -> { pending = false; a.error(failure); });
                return;
            }
            if (options.length() != 1) { a.toast("规格已变更，请重新选择"); return; }
            sku = options.optJSONObject(0);
        }
        JSONObject row = item(p, sku, qty);
        String id = row.optString("sku_id");
        if (a.user != null) {
            request("PUT", "/items/" + Uri.encode(id), json("delta", qty, "selected", true), () -> {
                a.toast("已加入购物车");
                a.redraw(true);
            });
            return;
        }
        int total = qty + (rows.containsKey(id) ? rows.get(id).optInt("qty") : 0);
        if (total > 99 || total > row.optInt("stock_qty")) { a.toast("已达可购买数量上限"); return; }
        if (rows.size() >= 100 && !rows.containsKey(id)) { a.toast("购物车最多添加 100 款商品"); return; }
        put(row, "qty", total);
        rows.put(id, row);
        save();
        a.toast("已加入购物车");
    }

    void change(String id, int qty) {
        if (a.user == null) {
            if (qty == 0) rows.remove(id);
            else put(rows.get(id), "qty", qty);
            save();
        } else request(qty == 0 ? "DELETE" : "PUT", "/items/" + Uri.encode(id),
                qty == 0 ? null : json("qty", qty), () -> a.redraw(true));
    }

    void select(String id, boolean checked) {
        if (a.user == null) {
            for (String key : rows.keySet()) if (id == null || key.equals(id)) put(rows.get(key), "selected", checked);
            save();
        } else {
            JSONObject body = json("selected", checked);
            if (id != null) put(body, "sku_ids", new JSONArray().put(id));
            request("PATCH", "/selection", body, () -> a.redraw(true));
        }
    }

    void checkout() {
        if (pending) { a.toast("正在同步购物车，请稍后再试"); return; }
        if (a.user == null) a.login(CHECKOUT);
        else a.loadAddresses(CHECKOUT);
    }

    private void check(LinearLayout parent, String id, boolean selected) {
        TextView tick = a.chip(selected ? "✓" : "", 12, WHITE, selected ? GREEN : WHITE, 0);
        if (!selected) a.outline(tick, WHITE, 0xffc8d4cc, 10);
        tick.setContentDescription(id == null ? "切换全选" : "选择 " + rows.get(id).optString("sku_name"));
        tick.setOnClickListener(v -> select(id, !selected));
        parent.addView(tick, a.dp(20), a.dp(20));
    }

    private void recovery() {
        JSONArray active = batch().optJSONArray("items");
        if (active == null) return;
        JSONArray items = saved(a.scope() + ":merging"), queue = saved(a.scope() + ":mergeQueue");
        for (int i = items.length(); i < active.length(); i++) items.put(active.optJSONObject(i));
        for (int i = 0; i < queue.length(); i++) items.put(queue.optJSONObject(i));
        int count = 0;
        for (int i = 0; i < items.length(); i++) count += items.optJSONObject(i).optInt("qty");
        LinearLayout box = a.box(false, 10), head = a.box(true, 0), actions = a.box(true, 0);
        a.outline(box, AMBER, 0xfff0d5a8, 12);
        head.addView(a.chip("i", 11, WHITE, WARN, 0), a.dp(16), a.dp(16));
        a.gap(head, 8);
        a.flex(head, a.label("本地购物车暂未同步（" + count + " 件），可核对明细后重试", 12, WARN, true));
        TextView close = a.chip("×", 16, WARN, 0, 0);
        close.setOnClickListener(v -> { dismissed = true; a.render(); });
        head.addView(close, a.dp(22), a.dp(22));
        box.addView(head);
        a.gap(box, 8);
        a.gap(actions, 24);
        TextView detail = a.chip("查看明细", 12, WARN, WHITE, 12);
        a.outline(detail, WHITE, 0xffe5b974, 13);
        detail.setOnClickListener(v -> { if (!pending) details(items); });
        actions.addView(detail, WRAP_CONTENT, a.dp(26));
        a.gap(actions, 8);
        TextView retry = a.chip("重试同步", 12, WHITE, GREEN, 12);
        retry.setOnClickListener(v -> {
            if (pending) return;
            retry.setEnabled(false);
            retry.setText("同步中…");
            retry(() -> {
                if (!a.prefs.contains(a.scope() + ":mergeBody")) a.toast("本地购物车已安全同步");
                if (a.tab == 1 && a.screen.isEmpty()) a.render();
            });
        });
        actions.addView(retry, WRAP_CONTENT, a.dp(26));
        box.addView(actions);
        a.gap(a.page, 8);
        a.page.addView(box);
        a.gap(a.page, 12);
    }

    void closeModal() { modal = null; a.render(); }

    private void details(JSONArray items) {
        modal = SkuSheet.overlay(a, this::closeModal);
        LinearLayout box = a.box(false, 20);
        a.round(box, WHITE, 20);
        box.setClickable(true);
        box.addView(a.label("待同步商品明细", 17, INK, true));
        ScrollView list = new ScrollView(a);
        LinearLayout lines = a.box(false, 0);
        list.addView(lines);
        box.addView(list, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1));
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            String code = item.optString("product_code");
            String name = str(item, "product_name");
            if (name.isEmpty()) name = str(a.products.get(code), "name");
            String spec = str(item, "sku_name");
            a.gap(lines, 10);
            a.divider(lines, LINE);
            lines.addView(a.label(name.isEmpty() ? code : name, 14, INK, true));
            a.pair(lines, spec.isEmpty() ? "默认规格" : spec, "× " + item.optInt("qty"));
        }
        a.gap(box, 12);
        box.addView(a.label("关闭提示条不会删除本地商品，重试同步时会保留原有数量。", 12, WARN, false));
        a.gap(box, 12);
        box.addView(a.button("我知道了", true, this::closeModal));
        var params = new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER);
        params.setMargins(a.dp(28), a.dp(50), a.dp(28), a.dp(50));
        modal.addView(box, params);
    }

    void render() {
        if (a.user == null) {
            TextView login = a.chip("登录以跨设备同步购物车", 13, GREEN, LIGHT, 12);
            login.setOnClickListener(v -> a.login(""));
            a.page.addView(login, MATCH_PARENT, a.dp(40));
            a.gap(a.page, 12);
        } else if (!dismissed && a.prefs.contains(a.scope() + ":mergeBody")) {
            recovery();
        } else if (warning) {
            LinearLayout banner = a.box(true, 10);
            a.outline(banner, AMBER, 0xfff0d5a8, 12);
            banner.addView(a.chip("i", 11, WHITE, WARN, 0), a.dp(16), a.dp(16));
            a.gap(banner, 8);
            TextView info = a.label("已合并本地购物车，部分商品已按实时库存调整数量或移入失效区", 12, WARN, false);
            info.setLineSpacing(0, 1.45f);
            a.flex(banner, info);
            TextView close = a.chip("×", 16, WARN, 0, 0);
            close.setOnClickListener(v -> { warning = false; a.render(); });
            banner.addView(close, a.dp(24), a.dp(24));
            a.page.addView(banner);
            a.gap(a.page, 12);
        }
        if (count() == 0) { a.empty("购物车还是空的"); return; }
        for (JSONObject row : rows.values()) valid(row);
        if (invalid.length() > 0) invalidSection();
        LinearLayout bar = Phase2Ui.stickyBar(a);
        List<JSONObject> selected = selected();
        boolean all = !rows.isEmpty() && selected.size() == rows.size();
        check(bar, null, all);
        TextView caption = a.label(" 全选", 12, MUTED, false);
        caption.setOnClickListener(v -> select(null, !all));
        bar.addView(caption);
        long sum = total();
        TextView total = a.amount(Math.max(0, sum), 17, false);
        total.setContentDescription("合计  " + money(sum));
        total.setGravity(Gravity.END);
        LinearLayout right = a.box(true, 0);
        right.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        right.addView(a.label("合计", 12, MUTED, false));
        a.gap(right, 5);
        right.addView(total);
        a.flex(bar, right);
        a.gap(bar, 10);
        boolean enabled = sum >= 0 && !a.offline && !selected.isEmpty();
        int qty = 0;
        for (JSONObject row : selected) {
            qty += row.optInt("qty");
            enabled &= row.optInt("qty") <= row.optInt("stock_qty");
        }
        TextView buy = a.action("去结算（" + qty + "）", this::checkout, enabled);
        buy.setContentDescription("去结算");
        if (!enabled) { a.round(buy, 0xffe6ece8, 24); buy.setTextColor(0xff55645d); }
        bar.addView(buy, WRAP_CONTENT, a.dp(44));
    }

    private void valid(JSONObject row) {
        String id = row.optString("sku_id");
        LinearLayout card = a.box(true, 12);
        a.round(card, WHITE, 16);
        check(card, id, row.optBoolean("selected"));
        a.gap(card, 10);
        card.addView(a.photos.view(str(row, "image_url"), 72, false, 12), a.dp(72), a.dp(72));
        a.gap(card, 10);
        LinearLayout info = a.box(false, 0);
        TextView title = a.label(str(row, "product_name"), 14, INK, true);
        title.setMaxLines(2);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.addView(title);
        TextView badge = a.chip(str(row, "sku_name"), 11, MUTED, 0xfff4f5f2, 7);
        a.outline(badge, 0xfff4f5f2, LINE, 6);
        info.addView(badge, WRAP_CONTENT, a.dp(22));
        int stock = row.optInt("stock_qty"), qty = row.optInt("qty");
        if (qty > stock) {
            info.addView(a.label("当前库存仅剩 " + stock + " 件，请调整数量", 11, WARN, true));
            TextView fix = a.chip("调至 " + stock + " 件", 11, WARN, WHITE, 8);
            a.outline(fix, WHITE, 0xffe5b974, 10);
            fix.setOnClickListener(v -> change(id, stock));
            info.addView(fix, WRAP_CONTENT, a.dp(20));
        }
        a.gap(info, 8);
        LinearLayout bottom = a.box(true, 0);
        a.flex(bottom, a.amount(row.optLong("unit_price_cents"), 16, false));
        bottom.addView(a.stepper(qty, Math.min(stock, 99), true, n -> change(id, n)));
        info.addView(bottom);
        a.flex(card, info);
        card.setOnLongClickListener(v -> {
            a.confirm("删除这件商品？", str(row, "product_name"), "删除", () -> change(id, 0));
            return true;
        });
        a.page.addView(card);
        a.gap(a.page, 10);
    }

    private void invalidSection() {
        a.gap(a.page, 6);
        LinearLayout group = a.box(false, 12);
        a.outline(group, 0xfff5f5f1, LINE, 16);
        LinearLayout head = a.box(true, 0);
        a.flex(head, a.label("失效商品（" + invalid.length() + "）", 13, MUTED, true));
        TextView clear = a.chip("一键清理", 11, MUTED, WHITE, 10);
        a.outline(clear, WHITE, LINE, 13);
        clear.setOnClickListener(v -> a.confirm("确认清空全部失效商品？", "清理后无法恢复", "确认清理",
                () -> request("DELETE", "/invalid", null, a::render)));
        head.addView(clear, WRAP_CONTENT, a.dp(26));
        group.addView(head);
        a.gap(group, 8);
        a.divider(group, 0xffe6e8e2);
        for (int i = 0; i < invalid.length(); i++) {
            JSONObject row = invalid.optJSONObject(i);
            LinearLayout line = a.box(true, 0);
            a.gap(group, 10);
            TextView invalidTag = a.chip("失效", 10, FAINT, 0xffe6e9e5, 0);
            a.round(invalidTag, 0xffe6e9e5, 4);
            line.addView(invalidTag, a.dp(28), a.dp(18));
            a.gap(line, 8);
            View thumb = a.photos.view(str(row, "image_url"), 64, false, 10);
            thumb.setAlpha(.55f);
            line.addView(thumb, a.dp(64), a.dp(64));
            a.gap(line, 10);
            LinearLayout info = a.box(false, 0);
            info.addView(a.label(str(row, "product_name"), 13, FAINT, true));
            if (!str(row, "sku_name").isEmpty()) info.addView(a.label(str(row, "sku_name"), 11, FAINT, false));
            String reason = switch (row.optString("invalid_reason")) {
                case "PRODUCT_OFF_SHELF" -> "商品已下架";
                case "SKU_OFF_SHELF" -> "该规格已下架";
                case "OUT_OF_STOCK" -> "暂时缺货";
                default -> "规格已失效";
            };
            info.addView(a.chip(reason, 11, MUTED, 0xffecefe9, 7), WRAP_CONTENT, a.dp(20));
            a.flex(line, info);
            group.addView(line);
        }
        a.page.addView(group);
    }
}
