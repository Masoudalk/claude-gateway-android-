package com.claudegateway.core;

import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** One HTTP response on one socket. All writes happen off the Android main thread. */
public final class Exchange {
    private final Socket socket;
    private final OutputStream rawOut;
    private final HttpRequest request;
    private boolean responded;
    private boolean stream;
    private boolean closeAfter;
    private Sse sse;

    Exchange(Socket socket, OutputStream out, HttpRequest request) {
        this.socket = socket;
        this.rawOut = out;
        this.request = request;
    }

    public HttpRequest request() {
        return request;
    }

    public boolean responded() {
        return responded;
    }

    public boolean shouldClose() {
        return closeAfter || stream;
    }

    public synchronized void sendJson(int status, JSONObject body) throws IOException {
        sendJson(status, body, null);
    }

    public synchronized void sendJson(int status, JSONObject body, Map<String, String> headers) throws IOException {
        sendBytes(status, "application/json; charset=utf-8", Util.utf8(body.toString()), headers);
    }

    public synchronized void sendText(int status, String contentType, String body, Map<String, String> headers) throws IOException {
        sendBytes(status, contentType, Util.utf8(body), headers);
    }

    public synchronized void sendBytes(int status, String contentType, byte[] body, Map<String, String> headers) throws IOException {
        if (responded) return;
        responded = true;
        Map<String, String> h = new LinkedHashMap<>();
        h.put("content-type", contentType);
        h.put("content-length", String.valueOf(body.length));
        h.put("x-content-type-options", "nosniff");
        h.put("referrer-policy", "no-referrer");
        if (headers != null) h.putAll(headers);
        writeHead(status, h, false);
        if (!"HEAD".equals(request.method)) rawOut.write(body);
        rawOut.flush();
    }

    public synchronized void sendEmpty(int status, Map<String, String> headers) throws IOException {
        if (responded) return;
        responded = true;
        Map<String, String> h = headers == null ? new LinkedHashMap<String, String>() : new LinkedHashMap<>(headers);
        h.put("content-length", "0");
        writeHead(status, h, false);
        rawOut.flush();
    }

    public synchronized Sse sse(Map<String, String> headers) throws IOException {
        if (responded) throw new IOException("response already started");
        responded = true;
        stream = true;
        closeAfter = true;
        Map<String, String> h = new LinkedHashMap<>();
        h.put("content-type", "text/event-stream; charset=utf-8");
        h.put("cache-control", "no-cache, no-transform");
        h.put("x-accel-buffering", "no");
        if (headers != null) h.putAll(headers);
        writeHead(200, h, true);
        sse = new Sse(rawOut);
        return sse;
    }

    private void writeHead(int status, Map<String, String> headers, boolean noLength) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
        sb.append("date: ").append(new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).format(new Date())).append("\r\n");
        sb.append("server: ClaudeGateway/").append(Util.VERSION).append("\r\n");
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() == null || e.getValue() == null) continue;
            sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        }
        boolean keep = !closeAfter && !"close".equalsIgnoreCase(header("connection")) && !"HTTP/1.0".equals(request.version);
        if (!noLength) {
            if (headers.containsKey("content-length")) sb.append("connection: ").append(keep ? "keep-alive" : "close").append("\r\n");
        } else {
            sb.append("connection: close\r\n");
        }
        sb.append("\r\n");
        rawOut.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        rawOut.flush();
    }

    private String header(String name) {
        String v = request.header(name);
        return v == null ? "" : v.trim();
    }

    public static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 402: return "Payment Required";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 408: return "Request Timeout";
            case 413: return "Payload Too Large";
            case 414: return "URI Too Long";
            case 415: return "Unsupported Media Type";
            case 422: return "Unprocessable Entity";
            case 429: return "Too Many Requests";
            case 431: return "Request Header Fields Too Large";
            case 500: return "Internal Server Error";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            case 504: return "Gateway Timeout";
            case 529: return "Site Overloaded";
            default: return status >= 500 ? "Server Error" : "Error";
        }
    }

    public synchronized void close() {
        try { socket.close(); } catch (IOException ignored) {}
    }
}
