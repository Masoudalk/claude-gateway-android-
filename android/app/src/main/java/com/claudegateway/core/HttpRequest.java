package com.claudegateway.core;

import org.json.JSONObject;

import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class HttpRequest {
    public final String method;
    public final String target;
    public final String version;
    public final String path;
    public final Map<String, String> query;
    public final Map<String, List<String>> headers;
    public final byte[] body;

    HttpRequest(String method, String target, String version, Map<String, List<String>> headers, byte[] body) {
        this.method = method;
        this.target = target;
        this.version = version;
        this.headers = headers;
        this.body = body;
        int q = target.indexOf('?');
        String rawPath = q >= 0 ? target.substring(0, q) : target;
        String rawQuery = q >= 0 ? target.substring(q + 1) : "";
        this.path = rawPath.isEmpty() ? "/" : rawPath;
        Map<String, String> qp = new LinkedHashMap<>();
        if (!rawQuery.isEmpty()) {
            for (String pair : rawQuery.split("&")) {
                if (pair.isEmpty()) continue;
                int eq = pair.indexOf('=');
                String k = eq >= 0 ? pair.substring(0, eq) : pair;
                String v = eq >= 0 ? pair.substring(eq + 1) : "";
                try {
                    qp.put(URLDecoder.decode(k, "UTF-8"), URLDecoder.decode(v, "UTF-8"));
                } catch (Exception e) {
                    qp.put(k, v);
                }
            }
        }
        this.query = Collections.unmodifiableMap(qp);
    }

    public String header(String name) {
        List<String> v = headers.get(name.toLowerCase(Locale.ROOT));
        return v == null || v.isEmpty() ? null : v.get(0);
    }

    public List<String> headerValues(String name) {
        List<String> v = headers.get(name.toLowerCase(Locale.ROOT));
        return v == null ? new ArrayList<String>() : v;
    }

    public String queryParam(String name) {
        return query.get(name);
    }

    public JSONObject json() throws Exception {
        return body.length == 0 ? new JSONObject() : new JSONObject(Util.utf8(body));
    }

    public boolean isGet() {
        return "GET".equals(method);
    }

    public boolean isPost() {
        return "POST".equals(method);
    }

    public boolean isOptions() {
        return "OPTIONS".equals(method);
    }
}
