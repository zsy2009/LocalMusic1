package org.musiccloud.android;

import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.util.Collections;

import javax.net.ssl.HttpsURLConnection;

final class PublicIpLookup {
    private static final String ENDPOINT = "https://uapis.cn/api/v1/network/myip";

    static WebResourceResponse response() {
        try {
            // Android's normal HTTPS connection uses the phone's network outside the WebView's MusicCloud tunnel.
            HttpsURLConnection connection = (HttpsURLConnection) new URL(ENDPOINT).openConnection();
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setUseCaches(false);
                connection.setConnectTimeout(3500);
                connection.setReadTimeout(3500);
                connection.setRequestProperty("Accept", "application/json");
                connection.setRequestProperty("Cache-Control", "no-cache");
                connection.setRequestProperty("Connection", "close");
                if (connection.getResponseCode() == HttpsURLConnection.HTTP_OK) {
                    try (InputStream stream = connection.getInputStream()) {
                        byte[] body = new byte[8192];
                        int length = 0;
                        while (length < body.length) {
                            int read = stream.read(body, length, body.length - length);
                            if (read == -1) return json(200, "OK", new ByteArrayInputStream(body, 0, length));
                            length += read;
                        }
                    }
                }
            } finally {
                connection.disconnect();
            }
        } catch (IOException ignored) { }
        return json(502, "Bad Gateway", new ByteArrayInputStream(new byte[0]));
    }

    private static WebResourceResponse json(int status, String reason, InputStream body) {
        return new WebResourceResponse("application/json", "UTF-8", status, reason,
                Collections.singletonMap("Cache-Control", "no-store"), body);
    }
}
