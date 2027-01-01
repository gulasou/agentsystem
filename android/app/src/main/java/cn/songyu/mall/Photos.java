package cn.songyu.mall;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Path;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Comparator;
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
    static final int LIMIT = 30 * 1024 * 1024;
    private static final Object DISK = new Object();
    static volatile int generation;
    private static int diskGeneration;
    final LruCache<String, Bitmap> cache = new LruCache<>((int) (Runtime.getRuntime().maxMemory() / 8)) {
        @Override protected int sizeOf(String key, Bitmap value) { return value.getAllocationByteCount(); }
    };

    Photos(MainActivity activity) { this.activity = activity; }

    private File directory() { return new File(activity.getCacheDir(), "products"); }

    void clear() {
        cache.evictAll();
        generation++;
        downloads.execute(this::clearDisk);
    }

    private void clearDisk() {
        synchronized (DISK) {
            if (diskGeneration == generation) return;
            File[] files = directory().listFiles();
            if (files != null) for (File file : files) file.delete();
            diskGeneration = generation;
        }
    }

    private static String key(String url) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) hex.append(String.format(java.util.Locale.ROOT, "%02x", b));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    static void trim(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        long size = 0;
        for (File file : files) size += file.length();
        if (size <= LIMIT) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        for (File file : files) {
            long bytes = file.length();
            if (file.delete()) size -= bytes;
            if (size <= LIMIT) break;
        }
    }

    private Bitmap decode(File file, int size) throws IOException {
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inJustDecodeBounds = true;
        try (FileInputStream in = new FileInputStream(file)) {
            BitmapFactory.decodeStream(in, null, opts);
        }
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null;
        opts.inJustDecodeBounds = false;
        opts.inSampleSize = 1;
        while (Math.max(opts.outWidth, opts.outHeight) / opts.inSampleSize >= 2 * size)
            opts.inSampleSize *= 2;
        try (FileInputStream in = new FileInputStream(file)) {
            return BitmapFactory.decodeStream(in, null, opts);
        }
    }

    Bitmap fetch(String origin, String path, int size, int epoch) throws IOException {
        URL url = new URL(new URL(origin), path);
        if (!ServiceUrl.valid(origin) || !ServiceUrl.valid(url.getProtocol() + "://" + url.getAuthority()))
            throw new IOException();
        String address = url.toString(), entry = origin + "|" + path + "|" + size;
        Bitmap bitmap = cache.get(entry);
        if (bitmap != null) return bitmap;
        File dir = directory(), file = new File(dir, key(address));
        synchronized (DISK) {
            if (generation != epoch) throw new IOException();
            clearDisk();
            if (file.exists()) {
                bitmap = decode(file, size);
                if (bitmap != null) {
                    file.setLastModified(System.currentTimeMillis());
                    cache.put(entry, bitmap);
                    return bitmap;
                }
                file.delete();
            }
        }
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(4000);
        conn.setReadTimeout(6000);
        File temp = File.createTempFile("image", ".tmp", activity.getCacheDir());
        try {
            if (conn.getResponseCode() != 200) throw new IOException();
            try (var stream = conn.getInputStream(); var out = new FileOutputStream(temp)) {
                byte[] buffer = new byte[8192];
                int bytes = 0;
                for (int n; (n = stream.read(buffer)) != -1;) {
                    if ((bytes += n) > LIMIT) throw new IOException();
                    out.write(buffer, 0, n);
                }
            }
            bitmap = decode(temp, size);
            if (bitmap == null) throw new IOException();
            synchronized (DISK) {
                if (generation != epoch) throw new IOException();
                dir.mkdirs();
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
                trim(dir);
                cache.put(entry, bitmap);
            }
            return bitmap;
        } finally {
            temp.delete();
            conn.disconnect();
        }
    }

    private void display(FrameLayout frame, Bitmap bitmap) {
        ImageView photo = new ImageView(activity);
        photo.setScaleType(ImageView.ScaleType.CENTER_CROP);
        photo.setImageBitmap(bitmap);
        frame.addView(photo, 0, new FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT));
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
        activity.round(frame, path.isEmpty() ? 0xfff2f1ec : 0xffefefe9, radius);
        LinearLayout empty = activity.box(false, 0);
        empty.setGravity(Gravity.CENTER);
        ImageView pine = activity.image(R.drawable.placeholder);
        pine.setBackground(null);
        pine.setColorFilter(0xff9da7a2);
        int icon = activity.dp(size <= 78 ? 22 : 36);
        empty.addView(pine, icon, icon);
        if (size > 78) {
            TextView caption = activity.label("松屿好物", 10, MainActivity.FAINT, false);
            caption.setGravity(Gravity.CENTER);
            empty.addView(caption);
        }
        frame.addView(empty, MATCH_PARENT, MATCH_PARENT);
        if (path.equals("/static/P-01.svg") || path.equals("/static/P-02.svg")) {
            frame.removeAllViews();
            frame.addView(activity.image(path.endsWith("01.svg") ? R.drawable.cup : R.drawable.tote));
        } else if (!path.isEmpty()) {
            empty.setVisibility(View.INVISIBLE);
            String origin = activity.api.baseUrl;
            int epoch = generation;
            Bitmap cached = cache.get(origin + "|" + path + "|" + activity.dp(size));
            if (cached != null) display(frame, cached);
            else downloads.execute(() -> {
                try {
                    Bitmap bitmap = fetch(origin, path, activity.dp(size), epoch);
                    activity.handler.post(() -> {
                        if (epoch != generation || activity.isDestroyed()) return;
                        display(frame, bitmap);
                    });
                } catch (IOException | IllegalArgumentException e) {
                    activity.handler.post(() -> {
                        activity.round(frame, 0xfff2f1ec, radius);
                        empty.setVisibility(View.VISIBLE);
                    });
                }
            });
        }
        if (sold) {
            LinearLayout scrim = activity.box(false, 0);
            scrim.setGravity(Gravity.CENTER);
            scrim.setBackgroundColor(0x99faf9f5);
            scrim.addView(activity.chip("已售罄", 11, MainActivity.WHITE, 0xcc182f28, 10), WRAP_CONTENT, activity.dp(24));
            frame.addView(scrim, MATCH_PARENT, MATCH_PARENT);
        }
        return frame;
    }
}
