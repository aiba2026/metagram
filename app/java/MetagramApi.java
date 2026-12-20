package org.telegram.messenger;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Tiny blocking HTTP/JSON client for the Metagram Cloudflare server. Call from a background thread only. */
public class MetagramApi {

    public static class ApiException extends Exception {
        public final int httpCode;
        public final String code;
        public ApiException(int httpCode, String code) {
            super(code);
            this.httpCode = httpCode;
            this.code = code;
        }
    }

    public static String endpoint() {
        String u = MetagramConfig.SERVER_URL;
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u + "/api";
    }

    public static JSONObject call(JSONObject body, int readTimeoutMs) throws Exception {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(endpoint()).openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(15000);
            c.setReadTimeout(readTimeoutMs);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] data = body.toString().getBytes("UTF-8");
            OutputStream os = c.getOutputStream();
            os.write(data);
            os.flush();
            os.close();
            int code = c.getResponseCode();
            InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            if (is != null) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                is.close();
            }
            String text = bos.toString("UTF-8");
            JSONObject o;
            try {
                o = new JSONObject(text);
            } catch (Exception e) {
                throw new ApiException(code, "BAD_RESPONSE");
            }
            if (code >= 400 || !o.optBoolean("ok", false)) {
                throw new ApiException(code, o.optString("error", "HTTP_" + code));
            }
            return o;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    public static JSONObject call(JSONObject body) throws Exception {
        return call(body, 20000);
    }
}
