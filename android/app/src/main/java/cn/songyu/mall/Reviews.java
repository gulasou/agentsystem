package cn.songyu.mall;

import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.text.InputFilter;
import android.text.SpannableString;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.widget.*;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static android.view.ViewGroup.LayoutParams.*;
import static cn.songyu.mall.Api.json;
import static cn.songyu.mall.CustomerPages.*;
import static cn.songyu.mall.MainActivity.*;
import static cn.songyu.mall.Phase2Tokens.str;

final class Reviews {
    static final int PICK = 61, GOLD = 0xffc88a2e, GRAY = 0xffd8ddd8;
    private static final String[] WORDS = {"很不满意", "不太满意", "一般", "比较满意", "非常满意"};
    final MainActivity a;
    final List<JSONObject> photos = new ArrayList<>();
    JSONObject productReviews, item;
    int rating;
    private LinearLayout pictures;

    Reviews(MainActivity a) { this.a = a; }

    void load(int current) {
        a.request(a.api.shop + "/products/" + Uri.encode(a.detail) + "/reviews?page_size=2", null, result -> {
            if (a.navigation != current) return;
            productReviews = result;
            if (a.sheet == null) a.redraw(true);
        }, e -> {
            if (a.navigation == current) a.error(e);
        });
    }

    private LinearLayout summary(JSONObject summary, boolean detail) {
        int count = summary == null ? 0 : summary.optInt("review_count");
        LinearLayout head = a.box(true, 0);
        head.addView(a.label("买家评价 (" + count + ")", 15, INK, true));
        if (count > 0) {
            a.gap(head, 8);
            head.addView(a.label(String.format(Locale.ROOT, "★ %.1f", summary.optDouble("avg_rating")), 13, GOLD, true));
            a.gap(head, 6);
            head.addView(a.chip("好评率 " + summary.optInt("positive_rate") + "%", 11, SUCCESS, MINT, 6), WRAP_CONTENT, a.dp(21));
        }
        if (detail) {
            a.flex(head, new Space(a));
            head.addView(a.label("查看全部 ›", 12, GREEN, true));
            head.setOnClickListener(v -> a.customer.open(REVIEWS));
        }
        return head;
    }

    void preview(LinearLayout content, JSONObject p) {
        a.gap(content, 12);
        LinearLayout card = a.box(false, 14);
        a.round(card, WHITE, 16);
        content.addView(card);
        JSONObject stats = (productReviews == null ? p : productReviews).optJSONObject("review_summary");
        card.addView(summary(stats, true));
        if (stats != null && stats.optInt("review_count") == 0) {
            TextView empty = a.label("暂无买家评价，欢迎收货后分享体验", 13, MUTED, false);
            empty.setGravity(Gravity.CENTER);
            card.addView(empty);
        }
        if (productReviews == null) return;
        JSONArray entries = productReviews.optJSONArray("items");
        for (int i = 0; i < entries.length(); i++) {
            a.gap(card, 10);
            a.divider(card, LINE);
            a.gap(card, 10);
            entry(card, entries.optJSONObject(i));
        }
    }

    void filters(JSONObject stats) {
        LinearLayout box = a.card(), filters = a.box(true, 0);
        box.addView(summary(stats, false));
        a.gap(box, 8);
        for (String filter : new String[]{"", "with_images=true&"}) {
            boolean on = a.customer.filter.equals(filter);
            TextView chip = a.chip(filter.isEmpty() ? "全部" : "有图", 12, on ? WHITE : GREEN, on ? GREEN : LIGHT, 18);
            chip.setOnClickListener(v -> { a.customer.filter = filter; a.customer.load(REVIEWS, 1); });
            filters.addView(chip, WRAP_CONTENT, a.dp(28));
            a.gap(filters, 8);
        }
        box.addView(filters);
    }

    void entry(LinearLayout card, JSONObject row) {
        String author = str(row, "author_name").replaceAll("(1[3-9]\\d)\\d{4}(\\d{4})", "$1****$2");
        if (row.optBoolean("is_anonymous") || author.isEmpty()) author = "匿名买家";
        LinearLayout head = a.box(true, 0);
        head.addView(a.chip(author.substring(0, author.offsetByCodePoints(0, 1)), 12, GREEN, LIGHT, 0), a.dp(28), a.dp(28));
        a.gap(head, 7);
        TextView name = a.label(author, 13, INK, true);
        name.setSingleLine();
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        a.flex(head, name);
        head.addView(a.label(a.localTime(row.optString("created_at")).substring(0, 10), 11, FAINT, false));
        a.gap(head, 10);
        for (int i = 1; i <= 5; i++) head.addView(a.label("★", 13, i <= row.optInt("rating") ? GOLD : GRAY, false));
        card.addView(head);
        String spec = str(row, "sku_name_snapshot");
        if (!spec.isEmpty()) card.addView(a.label("已购：" + spec, 11, MUTED, false));
        String content = str(row, "content");
        TextView text = a.label(content.isEmpty() ? "该买家未填写文字评价" : content, content.isEmpty() ? 12 : 13,
                content.isEmpty() ? FAINT : INK, false);
        text.setLineSpacing(0, 1.5f);
        card.addView(text);
        JSONArray images = row.optJSONArray("images");
        if (images != null && images.length() > 0) {
            a.gap(card, 8);
            LinearLayout line = a.box(true, 0);
            for (int i = 0; i < Math.min(3, images.length()); i++) {
                line.addView(thumb(images.optJSONObject(i)), a.dp(76), a.dp(76));
                a.gap(line, 8);
            }
            card.addView(line);
        }
        String reply = str(row, "merchant_reply");
        if (!reply.isEmpty()) {
            a.gap(card, 8);
            TextView block = a.label("", 12, 0xff475852, false);
            SpannableString rich = new SpannableString("商家回复：" + reply);
            rich.setSpan(new ForegroundColorSpan(GREEN), 0, 5, 0);
            rich.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, 5, 0);
            block.setText(rich);
            block.setLineSpacing(0, 1.45f);
            block.setPadding(a.dp(11), a.dp(9), a.dp(11), a.dp(9));
            a.outline(block, 0xfff6f7f4, 0xffe6e9e4, 10);
            card.addView(block);
        }
    }

    private FrameLayout thumb(JSONObject image) {
        String url = str(image, "url");
        FrameLayout frame = a.photos.view(url, 76, false, 10);
        frame.setContentDescription("预览晒单图");
        frame.setOnClickListener(v -> {
            FrameLayout photo = a.photos.view(url, a.width(), false, 12);
            new android.app.AlertDialog.Builder(a).setView(photo).setPositiveButton("关闭", null).show();
            photo.getLayoutParams().height = a.dp(a.width());
        });
        return frame;
    }

    void action(LinearLayout row, JSONObject line) {
        if (!str(line, "review_id").isEmpty()) {
            row.addView(a.chip("已评价", 11, MUTED, 0xffecefe9, 8), WRAP_CONTENT, a.dp(26));
        } else if (line.optBoolean("can_review") && line.optInt("order_item_id") > 0) {
            TextView start = a.chip("去评价", 12, GREEN, TINT, 10);
            a.outline(start, TINT, EDGE, 14);
            start.setOnClickListener(v -> {
                item = line;
                photos.clear();
                rating = 5;
                a.show(COMPOSE);
            });
            row.addView(start, WRAP_CONTENT, a.dp(28));
        }
    }

    void compose() {
        LinearLayout snapshot = a.card(), product = a.box(true, 0), info = a.box(false, 0);
        String url = str(item, "sku_image_snapshot");
        if (url.isEmpty()) url = str(item, "product_image_snapshot");
        product.addView(a.photos.view(url, 56, false, 10), a.dp(56), a.dp(56));
        a.gap(product, 12);
        info.addView(a.label(str(item, "product_name_snapshot"), 14, INK, true));
        info.addView(a.label(str(item, "sku_name_snapshot"), 12, MUTED, false));
        a.flex(product, info);
        snapshot.addView(product);
        LinearLayout score = a.card(), stars = a.box(true, 0);
        score.setGravity(Gravity.CENTER);
        score.addView(a.label("为本次购物体验打分", 15, INK, true), WRAP_CONTENT, WRAP_CONTENT);
        score.addView(stars, WRAP_CONTENT, WRAP_CONTENT);
        TextView word = a.label(WORDS[rating - 1], 13, WARN, true);
        score.addView(word, WRAP_CONTENT, WRAP_CONTENT);
        for (int i = 1; i <= 5; i++) {
            int n = i;
            TextView star = a.label("★", 36, i <= rating ? GOLD : GRAY, false);
            star.setGravity(Gravity.CENTER);
            star.setContentDescription(i + "星");
            star.setOnClickListener(v -> {
                rating = n;
                word.setText(WORDS[n - 1]);
                for (int j = 0; j < 5; j++) ((TextView) stars.getChildAt(j)).setTextColor(j < n ? GOLD : GRAY);
            });
            stars.addView(star, a.dp(46), a.dp(56));
        }
        LinearLayout card = a.card(), editor = a.box(false, 12);
        a.outline(editor, 0xfffaf9f5, LINE, 12);
        EditText field = new EditText(a);
        field.setBackground(null);
        field.setGravity(Gravity.TOP);
        field.setTextSize(13);
        field.setTextColor(INK);
        field.setHintTextColor(FAINT);
        field.setContentDescription("评语");
        field.setHint("分享使用感受、材质做工或包装体验（选填）");
        field.setSingleLine(false);
        field.setMinHeight(a.dp(88));
        field.setFilters(new InputFilter[]{(src, start, end, dest, lo, hi) -> {
            int room = 500 - Character.codePointCount(dest, 0, lo) - Character.codePointCount(dest, hi, dest.length());
            if (Character.codePointCount(src, start, end) <= room) return null;
            return src.subSequence(start, Character.offsetByCodePoints(src, start, room));
        }});
        editor.addView(field);
        TextView count = a.label("0/500", 11, MUTED, false);
        count.setGravity(Gravity.END);
        watch(field, value -> count.setText(value.codePointCount(0, value.length()) + "/500"));
        editor.addView(count);
        card.addView(editor);
        a.gap(card, 12);
        pictures = a.box(true, 0);
        card.addView(pictures);
        pictures();
        a.gap(card, 12);
        a.divider(card, 0xffeceee9);
        a.gap(card, 8);
        LinearLayout privacy = a.box(true, 0), caption = a.box(false, 0);
        caption.addView(a.label("匿名评价", 14, INK, true));
        caption.addView(a.label("开启后对外展示为“匿名买家”，隐藏您的昵称", 11, FAINT, false));
        a.flex(privacy, caption);
        Switch anonymous = new Switch(a);
        anonymous.setContentDescription("切换匿名评价");
        anonymous.setThumbTintList(new android.content.res.ColorStateList(
                new int[][]{{android.R.attr.state_checked}, {}}, new int[]{GREEN, FAINT}));
        anonymous.setTrackTintList(android.content.res.ColorStateList.valueOf(EDGE));
        privacy.addView(anonymous);
        card.addView(privacy);
        TextView submit = a.button("提交评价", true, () -> {});
        submit.setOnClickListener(v -> {
            if (a.busy) return;
            a.progress(submit, "提交中…");
            String no = a.order.optString("order_no");
            JSONArray ids = new JSONArray();
            for (JSONObject photo : photos) ids.put(photo.optString("id"));
            JSONObject body = json("rating", rating, "content", field.getText().toString().trim(),
                    "is_anonymous", anonymous.isChecked(), "image_ids", ids);
            a.request(a.api.shop + "/orders/" + Uri.encode(no) + "/items/" + item.optLong("order_item_id") + "/review", body, result -> {
                a.busy = false;
                a.toast("评价发布成功，感谢你的真实反馈");
                a.loadOrder(no);
            }, e -> {
                a.unlock(submit, "提交评价");
                if (e.status == 422) a.toast("请检查评分、评语和晒单图片后重试");
                else a.error(e);
                if (e.code.equals("REVIEW_ALREADY_SUBMITTED") || e.code.equals("REVIEW_WINDOW_EXPIRED")
                        || e.code.equals("ORDER_NOT_REVIEWABLE")) a.loadOrder(no);
            });
        });
        Phase2Ui.stickyBar(a).addView(submit, MATCH_PARENT, a.dp(44));
    }

    private void pictures() {
        pictures.removeAllViews();
        for (JSONObject image : photos) {
            FrameLayout frame = thumb(image);
            TextView remove = a.chip("×", 14, WHITE, 0xb2182f28, 0);
            remove.setContentDescription("删除晒单图");
            remove.setOnClickListener(v -> { photos.remove(image); pictures(); });
            frame.addView(remove, new FrameLayout.LayoutParams(a.dp(18), a.dp(18), Gravity.TOP | Gravity.END));
            pictures.addView(frame, a.dp(76), a.dp(76));
            a.gap(pictures, 8);
        }
        if (photos.size() >= 3) return;
        TextView add = a.label("＋\n添加图片 (" + photos.size() + "/3)", 10, MUTED, false);
        add.setGravity(Gravity.CENTER);
        add.setContentDescription("添加图片");
        a.round(add, 0xfffaf9f5, 10);
        ((GradientDrawable)add.getBackground()).setStroke(Math.round(a.dp(3) / 2f), 0xffc8d4cc, a.dp(4), a.dp(4));
        add.setOnClickListener(v -> {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*");
            intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/jpeg", "image/png", "image/webp"});
            try { a.startActivityForResult(intent, PICK); }
            catch (android.content.ActivityNotFoundException e) { a.toast("无法打开图片选择器"); }
        });
        pictures.addView(add, a.dp(76), a.dp(76));
    }

    void upload(Uri uri) {
        if (a.busy || !COMPOSE.equals(a.screen) || photos.size() >= 3 || uri == null || !"content".equals(uri.getScheme())) return;
        a.busy = true;
        ((TextView)pictures.getChildAt(pictures.getChildCount() - 1)).setText("上传中…");
        a.request("POST", a.api.shop + "/review-images", null, uri, result -> {
            a.busy = false;
            photos.add(result.optJSONObject("image"));
            pictures();
        }, e -> { a.busy = false; pictures(); a.error(e); });
    }
}
