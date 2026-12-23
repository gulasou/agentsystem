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
    static final String HOST = "http://127.0.0.1:8075";
    final String customer;
    final String store;

    Api(String customer, String store) {
        this.customer = customer;
        this.store = store;
    }

    JSONObject call(String path, JSONObject body, String conversation) throws IOException, JSONException {
        if (!store.isEmpty()) path += (path.contains("?") ? "&" : "?") + "store=" + store;
        HttpURLConnection conn = (HttpURLConnection) new URL(HOST + path).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(4000);
        conn.setReadTimeout(path.equals("/chat") ? 70000 : 10000);
        conn.setRequestProperty("X-Customer-Token", customer);
        if (!conversation.isEmpty()) conn.setRequestProperty("X-Conversation-Token", conversation);
        try {
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = conn.getOutputStream()) {
                    out.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            int status = conn.getResponseCode();
            if (status >= 300 && conn.getErrorStream() == null) throw new IOException("请求失败 " + status);
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    status < 300 ? conn.getInputStream() : conn.getErrorStream(), StandardCharsets.UTF_8))) {
                StringBuilder text = new StringBuilder();
                for (String line; (line = reader.readLine()) != null;) text.append(line);
                JSONObject result = new JSONObject(text.toString());
                if (status >= 300) throw new IOException(result.optString("detail", "请求失败"));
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
