package cn.songyu.mall;

import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.*;

import static android.view.ViewGroup.LayoutParams.*;
import static cn.songyu.mall.MainActivity.*;

final class SkuSheet {
    final MainActivity a;
    final JSONObject product;
    final List<JSONObject> options = new ArrayList<>();
    final List<String> axes = new ArrayList<>();
    final FrameLayout overlay;
    JSONObject sku;

    SkuSheet(MainActivity a, JSONObject product) {
        this.a = a;
        this.product = product;
        JSONArray list = product.optJSONArray("skus");
        for (int i = 0; i < list.length(); i++) options.add(list.optJSONObject(i));
        options.sort(Comparator.comparingInt(row -> row.optInt("sort_order")));
        sku = a.chosen == null ? options.get(0) : a.chosen;
        if (sku.optInt("stock_qty") == 0)
            for (JSONObject row : options) if (row.optInt("stock_qty") > 0) { sku = row; break; }
        JSONObject attrs = sku.optJSONObject("spec_attrs");
        if (attrs != null && attrs.length() == 2) {
            attrs.keys().forEachRemaining(axes::add);
            Set<List<String>> pairs = new HashSet<>();
            for (JSONObject row : options) {
                String x = value(row, axes.get(0)), y = value(row, axes.get(1));
                if (x.isEmpty() || y.isEmpty() || !pairs.add(Arrays.asList(x,y))) { axes.clear(); break; }
            }
        }
        overlay = overlay(a, this::close);
    }

    static FrameLayout overlay(MainActivity a, Runnable close) {
        FrameLayout overlay = new FrameLayout(a);
        LinearLayout under = a.box(false, 0);
        while (a.root.getChildCount() > 0) {
            View child = a.root.getChildAt(0);
            a.root.removeViewAt(0);
            under.addView(child);
        }
        overlay.addView(under, MATCH_PARENT, MATCH_PARENT);
        View mask = new View(a);
        mask.setBackgroundColor(0x73182f28);
        mask.setOnClickListener(v -> close.run());
        overlay.addView(mask, MATCH_PARENT, MATCH_PARENT);
        a.root.addView(overlay, MATCH_PARENT, MATCH_PARENT);
        return overlay;
    }

    void close() {
        a.sheet = null;
        a.render();
    }

    private static String value(JSONObject row, String axis) {
        return Phase2Tokens.str(row.optJSONObject("spec_attrs"), axis);
    }

    static LinearLayout panel(MainActivity a, FrameLayout overlay) {
        LinearLayout sheet = new LinearLayout(a) {
            @Override protected void onMeasure(int width, int height) {
                super.onMeasure(width, MeasureSpec.makeMeasureSpec((int)(MeasureSpec.getSize(height) * .78f), MeasureSpec.AT_MOST));
            }
        };
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setClickable(true);
        a.round(sheet, WHITE, 20);
        float r = a.dp(20);
        ((GradientDrawable) sheet.getBackground()).setCornerRadii(new float[]{r,r,r,r,0,0,0,0});
        overlay.addView(sheet, new FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM));
        return sheet;
    }

    void show() {
        a.chosen = sku;
        int stock = sku.optInt("stock_qty"), max = Math.min(99, stock);
        a.units = Math.max(1, Math.min(max, a.units));
        if (overlay.getChildCount() == 3) overlay.removeViewAt(2);
        LinearLayout sheet = panel(a, overlay);
        LinearLayout head = a.box(true, 16);
        String image = Phase2Tokens.str(sku, "image_url");
        if (image.isEmpty()) image = Phase2Tokens.str(product, "primary_image_url");
        FrameLayout thumb = a.photos.view(image, 72, false, 12);
        GradientDrawable border = new GradientDrawable();
        border.setCornerRadius(a.dp(12));
        border.setStroke(a.dp(1), LINE);
        thumb.setForeground(border);
        head.addView(thumb, a.dp(72), a.dp(72));
        a.gap(head, 12);
        LinearLayout summary = a.box(false, 0);
        summary.addView(a.amount(sku.optLong("price_cents"), 22, false));
        boolean low = stock > 0 && stock <= 5;
        summary.addView(a.label(stock == 0 ? "当前规格已售罄" : (low ? "仅剩 " : "库存 ") + stock + " 件",
                12, stock == 0 ? FAINT : low ? WARN : MUTED, low));
        TextView selected = a.label("已选：" + sku.optString("spec_name"), 12, INK, false);
        selected.setSingleLine();
        selected.setEllipsize(android.text.TextUtils.TruncateAt.END);
        summary.addView(selected);
        a.flex(head, summary);
        TextView close = a.chip("×", 18, MUTED, 0xfff2f1ec, 0);
        close.setOnClickListener(v -> close());
        var corner = new LinearLayout.LayoutParams(a.dp(28), a.dp(28));
        corner.gravity = Gravity.TOP;
        head.addView(close, corner);
        sheet.addView(head);
        a.divider(sheet, 0xffeceee9);
        ScrollView scroll = new ScrollView(a);
        LinearLayout body = a.box(false, 16);
        scroll.addView(body);
        sheet.addView(scroll, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1));
        if (axes.isEmpty()) group(body, "规格", options);
        else {
            for (String axis : axes) {
                Set<String> values = new LinkedHashSet<>();
                Map<String,JSONObject> choices = new HashMap<>();
                String other = axes.get(1 - axes.indexOf(axis));
                for (JSONObject row : options) {
                    String key = value(row, axis);
                    values.add(key);
                    JSONObject old = choices.get(key);
                    if (old == null || row.optInt("stock_qty") > 0 &&
                            (old.optInt("stock_qty") == 0 || value(sku, other).equals(value(row, other))))
                        choices.put(key, row);
                }
                List<JSONObject> ordered = new ArrayList<>();
                for (String value : values) ordered.add(choices.get(value));
                group(body, axis, ordered);
            }
        }
        LinearLayout quantity = a.box(true, 0);
        LinearLayout caption = a.box(false, 0);
        caption.addView(a.label("购买数量", 13, INK, true));
        caption.addView(a.label("单次最多 99 件", 11, FAINT, false));
        a.flex(quantity, caption);
        quantity.addView(a.stepper(a.units, max, false, n -> { a.units = n; show(); }));
        body.addView(quantity);
        a.divider(sheet, LINE);
        LinearLayout bar = a.box(true, 0);
        bar.setPadding(a.dp(16), 0, a.dp(16), 0);
        bar.setBackgroundColor(WHITE);
        sheet.addView(bar, MATCH_PARENT, a.dp(68));
        if (stock == 0) {
            TextView disabled = a.action("当前规格已售罄", () -> {}, false);
            a.round(disabled, 0xffe6ece8, 24);
            disabled.setTextColor(0xff55645d);
            bar.addView(disabled, MATCH_PARENT, a.dp(44));
        } else {
            a.flex(bar, a.button("加入购物车", false, () -> { close(); a.cart.add(product, sku, a.units); }));
            a.gap(bar, 10);
            a.flex(bar, a.button("立即购买", true, () -> {
                a.sheet = null;
                a.cart.direct = ShoppingCart.item(product, sku, a.units);
                a.cart.checkout();
            }));
        }
    }

    private void group(LinearLayout body, String axis, Collection<JSONObject> choices) {
        body.addView(a.label(axis, 13, INK, true));
        LinearLayout row = null;
        int used = 0;
        for (JSONObject option : choices) {
            boolean sold = option.optInt("stock_qty") == 0, active = option == sku;
            String name = axes.isEmpty() ? option.optString("spec_name") : value(option, axis);
            TextView chip = a.chip(name, 12, sold ? 0xffaeb7b3 : active ? GREEN : INK, WHITE, 12);
            chip.setMaxWidth(a.dp(a.width()));
            if (sold) {
                var title = new android.text.SpannableString(name + "  缺货");
                int start = title.length() - 2;
                title.setSpan(new android.text.style.BackgroundColorSpan(0xffe6e9e5), start, title.length(), 0);
                title.setSpan(new android.text.style.RelativeSizeSpan(.84f), start, title.length(), 0);
                chip.setText(title);
                chip.setEnabled(false);
            } else chip.setOnClickListener(v -> { sku = option; show(); });
            a.outline(chip, sold ? 0xfff2f1ec : active ? TINT : WHITE, sold ? LINE : active ? GREEN : 0xffdfe3df, 10);
            if (active && !sold) ((GradientDrawable)chip.getBackground()).setStroke(Math.round(a.dp(3)/2f), GREEN);
            else chip.setTypeface(android.graphics.Typeface.DEFAULT);
            chip.measure(0, 0);
            if (row == null || used + chip.getMeasuredWidth() > a.dp(a.width())) {
                used = 0;
                a.gap(body, 8);
                row = a.box(true, 0);
                body.addView(row);
            } else a.gap(row, 8);
            row.addView(chip, WRAP_CONTENT, a.dp(34));
            used += chip.getMeasuredWidth() + a.dp(8);
        }
        a.gap(body, 14);
    }
}
