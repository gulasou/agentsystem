package cn.songyu.mall;

import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import static cn.songyu.mall.Api.json;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

final class Phase2TestSupport {
    static void screenshotP2(View view, String name) throws Exception {
        shadowOf(android.os.Looper.getMainLooper()).idle();
        File dir = new File(System.getProperty("java.io.tmpdir"), "songyu-p2-screenshots");
        if (!dir.exists()) assertTrue(dir.mkdirs());
        int w = 1170, h = 2532;
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, w, h);
        android.graphics.Bitmap bitmap = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(0xfffaf9f5);
        view.draw(new android.graphics.Canvas(bitmap));
        try (FileOutputStream out = new FileOutputStream(new File(dir, name + ".png"))) {
            android.graphics.Bitmap.createScaledBitmap(bitmap, 390, 844, true)
                    .compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
        }
    }

    static boolean containsText(View root, String sub) {
        if (root instanceof TextView t && t.getText() != null && t.getText().toString().contains(sub)) return true;
        if (root instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) if (containsText(g.getChildAt(i), sub)) return true;
        }
        return false;
    }

    static boolean hasEditTextContaining(View root, String sub) {
        if (root instanceof EditText e && e.getText() != null && e.getText().toString().contains(sub)) return true;
        if (root instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) if (hasEditTextContaining(g.getChildAt(i), sub)) return true;
        }
        return false;
    }

    static JSONObject sampleOrder(String orderNo, String status) throws Exception {
        JSONObject addr = json("recipient_name", "林知夏", "recipient_phone", "13800001234",
                "province", "浙江省", "city", "杭州市", "district", "西湖区", "detail_address", "松屿路 12 号");
        JSONArray items = new JSONArray().put(json(
                "product_code", "P-01", "product_name_snapshot", "晨雾保温杯", "product_image_snapshot", "",
                "unit_price_cents_snapshot", 8900, "qty", 1, "line_total_cents", 8900));
        return json("order_no", orderNo, "store_id", "default", "status", status, "currency", "CNY",
                "subtotal_cents", 8900, "shipping_cents", 0, "payable_cents", 8900,
                "paid_amount_cents", "PENDING_PAYMENT".equals(status) || "CANCELED".equals(status) ? 0 : 8900,
                "refunded_amount_cents", "REFUNDED".equals(status) ? 8900 : 0,
                "payment_deadline_at", Instant.now().plusSeconds(1740).toString(),
                "created_at", Instant.now().minusSeconds(120).toString(),
                "address_snapshot", addr, "items", items, "logistics_events", new JSONArray());
    }

    static String baseUrl() {
        return "http://127.0.0.1:" + Integer.parseInt(System.getenv("MALL_PORT"));
    }

    static String adminLogin() throws Exception {
        String pwd = System.getenv("MALL_ADMIN_PASSWORD");
        assertNotNull("MALL_ADMIN_PASSWORD missing", pwd);
        JSONObject res = httpJson("POST", "/auth/login", json("username", "default", "password", pwd), null);
        return res.getString("token");
    }

    static JSONObject adminCall(String method, String path, JSONObject body, String token) throws Exception {
        return httpJson(method, path, body, token);
    }

    static JSONObject httpJson(String method, String path, JSONObject body, String token) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(baseUrl() + path).openConnection();
        conn.setRequestMethod(method);
        if (token != null && !token.isEmpty()) conn.setRequestProperty("Authorization", "Bearer " + token);
        if (body != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            try (OutputStream out = conn.getOutputStream()) {
                out.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
        }
        int status = conn.getResponseCode();
        var stream = status < 300 ? conn.getInputStream() : conn.getErrorStream();
        String text = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        conn.disconnect();
        assertTrue("HTTP " + status + " for " + path + ": " + text, status >= 200 && status < 300);
        return new JSONObject(text);
    }

    static JSONObject sendSignedWebhook(String orderNo, long paidCents) throws Exception {
        String secret = System.getenv("RAG_PAYMENT_WEBHOOK_SECRET");
        assertNotNull("RAG_PAYMENT_WEBHOOK_SECRET missing", secret);
        String stamp = String.valueOf(Instant.now().getEpochSecond());
        String nonce = UUID.randomUUID().toString().replace("-", "");
        JSONObject payload = json("callback_id", "cb_" + UUID.randomUUID().toString().replace("-", ""),
                "provider_trade_no", "tr_" + UUID.randomUUID().toString().replace("-", ""),
                "store_id", "default", "order_no", orderNo, "event_type", "PAYMENT_SUCCEEDED",
                "paid_cents", paidCents, "currency", "CNY", "paid_at", Instant.now().toString());
        byte[] raw = payload.toString().getBytes(StandardCharsets.UTF_8);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        mac.update((stamp + "." + nonce + ".").getBytes(StandardCharsets.UTF_8));
        byte[] digest = mac.doFinal(raw);
        StringBuilder hex = new StringBuilder();
        for (byte b : digest) hex.append(String.format("%02x", b));
        HttpURLConnection conn = (HttpURLConnection) new URL(baseUrl() + "/api/v1/payments/sandbox/webhook").openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("X-Sandbox-Timestamp", stamp);
        conn.setRequestProperty("X-Sandbox-Nonce", nonce);
        conn.setRequestProperty("X-Sandbox-Signature", hex.toString());
        try (OutputStream out = conn.getOutputStream()) { out.write(raw); }
        int status = conn.getResponseCode();
        String text = new String((status < 300 ? conn.getInputStream() : conn.getErrorStream()).readAllBytes(), StandardCharsets.UTF_8);
        conn.disconnect();
        assertEquals("Webhook status: " + text, 200, status);
        return new JSONObject(text);
    }
}
