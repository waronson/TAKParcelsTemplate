package com.takparcels.plugin.api;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.zip.GZIPInputStream;

/**
 * Shared HTTP utility for the parcel feature service.
 */
public class HttpUtil {

    /**
     * Performs an HTTP GET request with gzip support.
     */
    public static String httpGet(String urlString) throws Exception {
        return httpGet(urlString, null);
    }

    /**
     * Performs an HTTP GET request with gzip support and optional custom headers.
     */
    public static String httpGet(String urlString, java.util.Map<String, String> headers) throws Exception {
        URL url = new URL(urlString);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Accept-Encoding", "gzip");
        conn.setRequestProperty("Accept", "application/json");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(20000);

        if (headers != null) {
            for (java.util.Map.Entry<String, String> entry : headers.entrySet()) {
                conn.setRequestProperty(entry.getKey(), entry.getValue());
            }
        }

        try {
            int responseCode = conn.getResponseCode();
            if (responseCode == 404) {
                throw new java.io.FileNotFoundException("404: " + urlString);
            }
            if (responseCode != 200) {
                throw new Exception("HTTP " + responseCode + " from " + urlString);
            }

            BufferedReader reader;
            String encoding = conn.getContentEncoding();
            if ("gzip".equalsIgnoreCase(encoding)) {
                reader = new BufferedReader(
                        new InputStreamReader(new GZIPInputStream(conn.getInputStream())));
            } else {
                reader = new BufferedReader(new InputStreamReader(conn.getInputStream()));
            }

            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            reader.close();

            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }
}
