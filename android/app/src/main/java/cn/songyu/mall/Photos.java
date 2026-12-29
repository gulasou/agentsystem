package cn.songyu.mall;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.Color;
import android.util.Base64;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.webkit.WebView;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static android.view.ViewGroup.LayoutParams.*;

final class Photos {
    private final MainActivity activity;
    final ExecutorService downloads = Executors.newFixedThreadPool(2);
    private final LruCache<String, byte[]> cache = new LruCache<>(6 * 1024 * 1024) {
        @Override protected int sizeOf(String key, byte[] value) { return value.length; }
    };

    Photos(MainActivity activity) { this.activity = activity; }

    private byte[] fetch(String origin, String path) throws IOException {
        if (!ServiceUrl.valid(origin)) throw new IOException();
        String key = origin + "|" + path;
        byte[] cached = cache.get(key);
        if (cached != null) return cached;
        URL base = new URL(origin);
        URL url = new URL(base, path);
        if (!"https".equals(url.getProtocol()) && (!"http".equals(base.getProtocol()) || !base.getAuthority().equals(url.getAuthority())))
            throw new IOException();
        if (!"https".equals(url.getProtocol()) && !"http".equals(url.getProtocol())) throw new IOException();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(4000);
        conn.setReadTimeout(6000);
        try {
            if (conn.getResponseCode() != 200) throw new IOException();
            try (var stream = conn.getInputStream(); var bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[8192];
                for (int n; (n = stream.read(buffer)) != -1;) {
                    if (bytes.size() + n > 5 * 1024 * 1024) throw new IOException();
                    bytes.write(buffer, 0, n);
                }
                byte[] data = bytes.toByteArray();
                cache.put(key, data);
                return data;
            }
        } finally {
            conn.disconnect();
        }
    }

    FrameLayout view(String path, int size, boolean sold, int radius) {
        FrameLayout frame = new FrameLayout(activity) {
            // Software canvases do not apply View.clipToOutline to child images.
            @Override protected void dispatchDraw(Canvas canvas) {
                if (canvas.isHardwareAccelerated()) { super.dispatchDraw(canvas); return; }
                int r = activity.dp(radius);
                Path clip = new Path();
                clip.addRoundRect(0, 0, getWidth(), getHeight(), r, r, Path.Direction.CW);
                canvas.save();
                canvas.clipPath(clip);
                super.dispatchDraw(canvas);
                canvas.restore();
            }
        };
        activity.round(frame, 0xffe6ece6, radius);
        LinearLayout empty = activity.box(false, 0);
        empty.setGravity(Gravity.CENTER);
        ImageView pine = activity.image(R.drawable.pine);
        int icon = activity.dp(size <= 78 ? 22 : 36);
        empty.addView(pine, icon, icon);
        if (size > 78) {
            TextView caption = activity.label("暂无商品图", 12, MainActivity.MUTED, false);
            caption.setGravity(Gravity.CENTER);
            empty.addView(caption);
        }
        frame.addView(empty, MATCH_PARENT, MATCH_PARENT);
        if (!path.isEmpty()) {
            empty.setVisibility(View.INVISIBLE);
            String origin = activity.api.baseUrl;
            downloads.execute(() -> {
                try {
                    byte[] data = fetch(origin, path);
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(data, 0, data.length, opts);
                    if (opts.outWidth > 0) {
                        opts.inJustDecodeBounds = false;
                        opts.inSampleSize = 1;
                        while (Math.max(opts.outWidth, opts.outHeight) / opts.inSampleSize > 2048)
                            opts.inSampleSize *= 2;
                        Bitmap bitmap = BitmapFactory.decodeByteArray(data, 0, data.length, opts);
                        if (bitmap == null) throw new IOException();
                        activity.handler.post(() -> {
                            if (frame.getWindowToken() == null) return;
                            ImageView photo = new ImageView(activity);
                            photo.setScaleType(ImageView.ScaleType.CENTER_CROP);
                            photo.setImageBitmap(bitmap);
                            frame.addView(photo, 0, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
                        });
                    } else {
                        String start = new String(data, 0, Math.min(512, data.length), StandardCharsets.UTF_8);
                        if (!start.contains("<svg")) throw new IOException();
                        String encoded = Base64.encodeToString(data, Base64.NO_WRAP);
                        activity.handler.post(() -> svg(frame, path, encoded));
                    }
                } catch (IOException e) {
                    activity.handler.post(() -> empty.setVisibility(View.VISIBLE));
                }
            });
        }
        if (sold) {
            empty.setVisibility(View.INVISIBLE);
            LinearLayout scrim = activity.box(false, 0);
            scrim.setGravity(Gravity.CENTER);
            scrim.setBackgroundColor(0x99faf9f5);
            scrim.addView(activity.tag("已售罄", 0xcc182f28, MainActivity.WHITE), WRAP_CONTENT, activity.dp(28));
            frame.addView(scrim, MATCH_PARENT, MATCH_PARENT);
        }
        return frame;
    }

    // Render untrusted SVG only as an isolated image, never as an active document.
    private void svg(FrameLayout frame, String path, String encoded) {
        if (frame.getWindowToken() == null) return;
        if (path.equals("/static/P-01.svg") || path.equals("/static/P-02.svg"))
            frame.addView(activity.image(path.endsWith("01.svg") ? R.drawable.cup : R.drawable.tote),
                    0, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
        WebView web = new WebView(activity) {
            @Override public boolean onTouchEvent(android.view.MotionEvent event) { return false; }
            @Override protected void onDetachedFromWindow() {
                super.onDetachedFromWindow();
                destroy();
            }
        };
        web.setBackgroundColor(Color.TRANSPARENT);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        web.getSettings().setBlockNetworkLoads(true);
        web.setFocusable(false);
        web.loadData("<body style='margin:0'><img style='width:100%;height:100%;object-fit:cover' src='data:image/svg+xml;base64,"
                + encoded + "'></body>", "text/html", "UTF-8");
        frame.addView(web, 1, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
    }
}
