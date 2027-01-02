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

class Api {
    final String baseUrl;
    static final String CUSTOMER = "/api/v1/customer";
    static final String ADDRESSES = CUSTOMER + "/addresses";
    static final String PREVIEW = CUSTOMER + "/device-orders/preview";
    final String bearer, store, shop;

    Api(String bearer, String store, String override) {
        baseUrl = (ServiceUrl.SWITCH ? override : BuildConfig.API_BASE_URL).replaceFirst("/+$", "");
        this.bearer = bearer;
        this.store = store;
        shop = "/api/v1/stores/" + (store.isEmpty() ? "default" : store);
    }

    static final class Failure extends IOException {
        final int status;
        final String code;
        final JSONObject details;

        Failure(int status, JSONObject error) {
            super(error.optString("message"));
            this.status = status;
            code = error.optString("code");
            details = error.optJSONObject("details") == null ? json() : error.optJSONObject("details");
        }

        static Failure from(Throwable cause) {
            if (cause instanceof Failure failure) return failure;
            for (Throwable current = cause; current != null; current = current.getCause()) {
                if (current instanceof javax.net.ssl.SSLException ||
                        current instanceof java.security.cert.CertPathValidatorException)
                    return new Failure(0, json("code", "TLS_FAILED"));
            }
            return new Failure(0, json());
        }
    }

    JSONObject call(String method, String path, JSONObject body, String credential) throws IOException, JSONException {
        return send(method, path, body, credential, null);
    }

    JSONObject upload(java.io.InputStream image) throws IOException, JSONException {
        return send("POST", shop + "/review-images", null, "", image);
    }

    private JSONObject send(String method, String path, JSONObject body, String credential,
                            java.io.InputStream image) throws IOException, JSONException {
        if (!ServiceUrl.valid(baseUrl)) throw new IOException();
        boolean ticket = path.startsWith("/tickets/");
        boolean chat = path.startsWith("/chat");
        String url = baseUrl + path;
        if (!store.isEmpty() && !path.startsWith("/api/"))
            url += (path.contains("?") ? "&" : "?") + "store=" + store;
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod(method);
        boolean probe = path.equals("/healthz") || path.equals("/readyz");
        conn.setConnectTimeout(probe ? 5000 : 4000);
        conn.setReadTimeout(probe ? 5000 : path.equals("/chat") ? 70000 : 10000);
        if (!bearer.isEmpty() && (path.startsWith(CUSTOMER + "/") || path.startsWith(shop + "/orders")
                || path.startsWith(shop + "/coupons") || path.startsWith(shop + "/customer/coupons")
                || path.startsWith(shop + "/favorites") || path.equals(shop + "/review-images")
                || path.startsWith(shop + "/products/") && !path.contains("/reviews?")
                || path.startsWith(shop + "/cart") || path.startsWith(shop + "/after-sales")
                || (BuildConfig.DEBUG && path.startsWith("/api/v1/sandbox/payments/"))
                || path.equals("/chat") || path.equals("/tickets")))
            conn.setRequestProperty("Authorization", "Bearer " + bearer);
        if (ticket) conn.setRequestProperty("X-Ticket-Token", credential);
        if (path.equals(PREVIEW)) conn.setRequestProperty("X-Device-Id", credential);
        if (chat && !credential.isEmpty()) conn.setRequestProperty("X-Conversation-Token", credential);
        try {
            if (image != null) {
                String boundary = java.util.UUID.randomUUID().toString();
                conn.setDoOutput(true);
                conn.setChunkedStreamingMode(8192);
                conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"review\""
                            + "\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                    byte[] buffer = new byte[8192];
                    for (int n; (n = image.read(buffer)) != -1;) out.write(buffer, 0, n);
                    out.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII));
                }
            } else if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            int status = conn.getResponseCode();
            if (status == 503 || (probe && status != 200)) throw new Failure(status, json());
            if (path.equals(shop + "/cart/merge") && status < 300 && status != 200) throw new Failure(status, json());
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
