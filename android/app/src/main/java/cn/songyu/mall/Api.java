package cn.songyu.mall;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

final class Api {
    static String host = "http://127.0.0.1:8075";
    static final String CUSTOMER = "/api/v1/customer";
    static final String ADDRESSES = CUSTOMER + "/addresses";
    static final String PREVIEW = CUSTOMER + "/device-orders/preview";
    final String bearer, store, shop;

    Api(String bearer, String store) {
        this.bearer = bearer;
        this.store = store;
        shop = "/api/v1/stores/" + (store.isEmpty() ? "default" : store);
    }

    static final class Failure extends IOException {
        final int status;
        final String code;
        final JSONObject details;

        Failure(int status, JSONObject error) {
            super(error.optString("message", "请求失败 " + status));
            this.status = status;
            code = error.optString("code");
            details = error.optJSONObject("details") == null ? json() : error.optJSONObject("details");
        }
    }

    JSONObject call(String method, String path, JSONObject body, String credential) throws IOException, JSONException {
        boolean ticket = path.startsWith("/tickets/");
        boolean chat = path.startsWith("/chat");
        String url = host + path;
        if (!store.isEmpty() && !path.startsWith("/api/"))
            url += (path.contains("?") ? "&" : "?") + "store=" + store;
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod(method);
        conn.setConnectTimeout(4000);
        conn.setReadTimeout(path.equals("/chat") ? 70000 : 10000);
        if (!bearer.isEmpty() && (path.startsWith(CUSTOMER + "/") || path.startsWith(shop + "/orders")
                || path.startsWith(shop + "/after-sales") || path.startsWith("/api/v1/sandbox/payments/")
                || path.equals("/chat") || path.equals("/tickets")))
            conn.setRequestProperty("Authorization", "Bearer " + bearer);
        if (ticket) conn.setRequestProperty("X-Ticket-Token", credential);
        if (path.equals(PREVIEW)) conn.setRequestProperty("X-Device-Id", credential);
        if (chat && !credential.isEmpty()) conn.setRequestProperty("X-Conversation-Token", credential);
        try {
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            int status = conn.getResponseCode();
            if (status == 204) return json();
            var stream = status < 300 ? conn.getInputStream() : conn.getErrorStream();
            if (stream == null) throw new Failure(status, json());
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                StringBuilder text = new StringBuilder();
                for (String line; (line = reader.readLine()) != null;) text.append(line);
                JSONObject result = new JSONObject(text.toString());
                if (status >= 300) {
                    JSONObject error = result.optJSONObject("error");
                    throw new Failure(status, error == null ? json() : error);
                }
                return result;
            }
        } finally {
            conn.disconnect();
        }
    }

    static JSONObject json(Object... fields) {
        JSONObject object = new JSONObject();
        try {
            for (int i = 0; i < fields.length; i += 2) object.put((String) fields[i], fields[i + 1]);
        } catch (JSONException e) {
            throw new IllegalArgumentException(e);
        }
        return object;
    }
}
