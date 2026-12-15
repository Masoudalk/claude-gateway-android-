package com.claudegateway.core;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Strict HTTP/1.1 request parser: limits, chunked bodies, case-insensitive headers. */
public final class HttpParser {
    public static final int MAX_LINE = 8192;
    public static final int MAX_HEADER_BYTES = 65536;
    public static final int MAX_HEADERS = 100;
    public static final int MAX_BODY = 32 * 1024 * 1024;

    private HttpParser() {}

    public static HttpRequest parse(InputStream in, OutputStream out, int maxBody) throws IOException, HttpError {
        String requestLine;
        do {
            requestLine = readLine(in, MAX_LINE);
            if (requestLine == null) return null;
        } while (requestLine.trim().isEmpty());

        String[] parts = requestLine.split(" ");
        if (parts.length != 3) throw new HttpError(400, "malformed request line");
        String method = parts[0];
        String target = parts[1];
        String version = parts[2];
        if (!version.equals("HTTP/1.1") && !version.equals("HTTP/1.0")) {
            throw new HttpError(400, "unsupported HTTP version");
        }
        if (!method.matches("[A-Za-z]{1,16}")) throw new HttpError(400, "invalid method");
        if (!target.startsWith("/") && !target.startsWith("http://") && !target.startsWith("https://")) {
            throw new HttpError(400, "invalid request target");
        }

        Map<String, List<String>> headers = new LinkedHashMap<>();
        int headerBytes = 0;
        int headerCount = 0;
        for (;;) {
            String line = readLine(in, MAX_LINE);
            if (line == null) throw new EOFException("connection closed in headers");
            if (line.isEmpty()) break;
            headerBytes += line.length() + 2;
            if (headerBytes > MAX_HEADER_BYTES) throw new HttpError(431, "headers too large");
            if (++headerCount > MAX_HEADERS) throw new HttpError(431, "too many headers");
            if (line.charAt(0) == ' ' || line.charAt(0) == '\t') throw new HttpError(400, "obsolete header folding");
            int colon = line.indexOf(':');
            if (colon <= 0) throw new HttpError(400, "malformed header");
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            if (!name.matches("[!#$%&'*+.^_`|~0-9a-z-]+")) throw new HttpError(400, "invalid header name");
            String value = line.substring(colon + 1).trim();
            List<String> values = headers.get(name);
            if (values == null) {
                values = new ArrayList<>();
                headers.put(name, values);
            }
            values.add(value);
        }

        String host = first(headers, "host");
        if (host == null || host.isEmpty()) {
            if (version.equals("HTTP/1.1")) throw new HttpError(400, "missing Host header");
        }

        String te = first(headers, "transfer-encoding");
        String cl = first(headers, "content-length");
        byte[] body;
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            if (cl != null) throw new HttpError(400, "both Transfer-Encoding and Content-Length");
            String expect = first(headers, "expect");
            if (expect != null && expect.toLowerCase(Locale.ROOT).contains("100-continue")) {
                out.write(Util.utf8("HTTP/1.1 100 Continue\r\n\r\n"));
                out.flush();
            }
            body = readChunked(in, maxBody);
        } else if (cl != null) {
            long len;
            try {
                if (cl.contains(",")) throw new NumberFormatException("multiple lengths");
                len = Long.parseLong(cl.trim());
            } catch (NumberFormatException e) {
                throw new HttpError(400, "invalid Content-Length");
            }
            if (len < 0) throw new HttpError(400, "invalid Content-Length");
            if (len > maxBody) throw new HttpError(413, "request body too large");
            String expect = first(headers, "expect");
            if (expect != null && expect.toLowerCase(Locale.ROOT).contains("100-continue")) {
                out.write(Util.utf8("HTTP/1.1 100 Continue\r\n\r\n"));
                out.flush();
            }
            body = readFixed(in, (int) len);
        } else {
            body = new byte[0];
        }
        return new HttpRequest(method, target, version, headers, body);
    }

    private static String first(Map<String, List<String>> headers, String name) {
        List<String> v = headers.get(name);
        return v == null || v.isEmpty() ? null : v.get(0);
    }

    static String readLine(InputStream in, int max) throws IOException, HttpError {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                byte[] bytes = buf.toByteArray();
                int len = bytes.length;
                if (len > 0 && bytes[len - 1] == '\r') len--;
                return new String(bytes, 0, len, java.nio.charset.StandardCharsets.ISO_8859_1);
            }
            buf.write(b);
            if (buf.size() > max) throw new HttpError(431, "line too long");
        }
        if (buf.size() == 0) return null;
        throw new EOFException("connection closed mid-line");
    }

    private static byte[] readFixed(InputStream in, int len) throws IOException {
        byte[] b = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(b, off, len - off);
            if (n < 0) throw new EOFException("connection closed in body");
            off += n;
        }
        return b;
    }

    private static byte[] readChunked(InputStream in, int maxBody) throws IOException, HttpError {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (;;) {
            String line = readLine(in, MAX_LINE);
            if (line == null) throw new EOFException("connection closed in chunk header");
            String sizeStr = line.trim();
            int semi = sizeStr.indexOf(';');
            if (semi >= 0) sizeStr = sizeStr.substring(0, semi).trim();
            int size;
            try {
                size = Integer.parseInt(sizeStr, 16);
            } catch (NumberFormatException e) {
                throw new HttpError(400, "invalid chunk size");
            }
            if (size < 0) throw new HttpError(400, "invalid chunk size");
            if (size == 0) {
                // Trailers until empty line.
                for (;;) {
                    String t = readLine(in, MAX_LINE);
                    if (t == null) throw new EOFException("connection closed in trailers");
                    if (t.isEmpty()) break;
                }
                return out.toByteArray();
            }
            if (out.size() + (long) size > maxBody) throw new HttpError(413, "request body too large");
            byte[] chunk = readFixed(in, size);
            out.write(chunk);
            String crlf = readLine(in, 4);
            if (crlf == null || !crlf.isEmpty()) throw new HttpError(400, "malformed chunk terminator");
        }
    }
}
