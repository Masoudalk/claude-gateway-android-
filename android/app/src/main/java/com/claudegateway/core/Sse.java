package com.claudegateway.core;

import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** Server-Sent Events writer with immediate flushing. */
public final class Sse {
    private final OutputStream out;
    private boolean closed;

    Sse(OutputStream out) {
        this.out = out;
    }

    public synchronized void event(String name, JSONObject data) throws IOException {
        if (closed) throw new IOException("stream closed");
        write("event: " + name + "\ndata: " + data.toString() + "\n\n");
    }

    public synchronized void ping() throws IOException {
        if (closed) throw new IOException("stream closed");
        write("event: ping\ndata: {\"type\":\"ping\"}\n\n");
    }

    public synchronized void raw(String block) throws IOException {
        if (closed) throw new IOException("stream closed");
        write(block);
    }

    public synchronized void rawBytes(byte[] b, int off, int len) throws IOException {
        if (closed) throw new IOException("stream closed");
        out.write(b, off, len);
        out.flush();
    }

    private void write(String s) throws IOException {
        out.write(s.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    public synchronized void end() {
        closed = true;
    }

    public synchronized void close() {
        closed = true;
    }
}
