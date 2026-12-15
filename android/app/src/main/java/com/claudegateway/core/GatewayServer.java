package com.claudegateway.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Loopback-only HTTP/1.1 server with a bounded worker pool and graceful shutdown. */
public final class GatewayServer {
    public interface Handler {
        void handle(HttpRequest req, Exchange ex) throws Exception;
    }

    public interface ErrorSink {
        void error(String message);
    }

    private final Handler handler;
    private final ErrorSink errors;
    private final Set<Socket> active = Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
    private final AtomicInteger threads = new AtomicInteger();
    private ServerSocket server;
    private ThreadPoolExecutor pool;
    private Thread acceptThread;
    private volatile boolean running;

    public GatewayServer(Handler handler, ErrorSink errors) {
        this.handler = handler;
        this.errors = errors;
    }

    public synchronized int start(int port) throws IOException {
        if (running) return getPort();
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 64);
        running = true;
        final int boundPort = server.getLocalPort();
        pool = new ThreadPoolExecutor(4, 64, 60, TimeUnit.SECONDS, new SynchronousQueue<Runnable>(),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "gateway-client-" + threads.incrementAndGet());
                        t.setDaemon(true);
                        return t;
                    }
                }, new ThreadPoolExecutor.AbortPolicy());
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "gateway-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return boundPort;
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        try { if (server != null) server.close(); } catch (IOException ignored) {}
        for (Socket s : active) {
            try { s.close(); } catch (IOException ignored) {}
        }
        active.clear();
        if (pool != null) pool.shutdownNow();
        if (acceptThread != null) {
            try { acceptThread.join(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        server = null;
        pool = null;
        acceptThread = null;
    }

    public boolean isRunning() {
        return running;
    }

    public int getPort() {
        ServerSocket s = server;
        return s == null ? -1 : s.getLocalPort();
    }

    private void acceptLoop() {
        while (running) {
            try {
                final Socket socket = server.accept();
                active.add(socket);
                try {
                    pool.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                handleConnection(socket);
                            } finally {
                                active.remove(socket);
                                try { socket.close(); } catch (IOException ignored) {}
                            }
                        }
                    });
                } catch (RejectedExecutionException e) {
                    active.remove(socket);
                    try {
                        OutputStream out = socket.getOutputStream();
                        out.write(Util.utf8("HTTP/1.1 503 Service Unavailable\r\ncontent-type: application/json\r\ncontent-length: 43\r\nconnection: close\r\n\r\n{\"type\":\"error\",\"error\":{\"message\":\"busy\"}}"));
                        out.flush();
                    } catch (IOException ignored) {}
                    try { socket.close(); } catch (IOException ignored) {}
                }
            } catch (IOException e) {
                if (running && errors != null) errors.error("accept: " + e.getMessage());
                if (!running) break;
            }
        }
    }

    private void handleConnection(Socket socket) {
        try {
            socket.setSoTimeout(30000);
            socket.setTcpNoDelay(true);
            InputStream in = new BufferedInputStream(socket.getInputStream(), 16384);
            OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 16384);
            int requests = 0;
            while (running) {
                HttpRequest req;
                try {
                    req = HttpParser.parse(in, out, HttpParser.MAX_BODY);
                } catch (HttpError e) {
                    sendParserError(out, e);
                    return;
                } catch (SocketTimeoutException e) {
                    writeError(out, 408, "request timeout");
                    return;
                }
                if (req == null) return;
                if (++requests > 100) {
                    writeError(out, 400, "too many requests on connection");
                    return;
                }
                boolean clientClose = "close".equalsIgnoreCase(trim(req.header("connection")));
                boolean http10 = "HTTP/1.0".equals(req.version);
                Exchange ex = new Exchange(socket, out, req);
                try {
                    handler.handle(req, ex);
                } catch (Exception e) {
                    if (!ex.responded()) {
                        try {
                            ex.sendJson(500, Util.errObj(Util.redact(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), "api_error"));
                        } catch (IOException ignored) {}
                    }
                    if (errors != null) errors.error("handler: " + Util.redact(String.valueOf(e)));
                }
                if (!ex.responded()) {
                    try {
                        ex.sendJson(500, Util.errObj("handler returned without a response", "api_error"));
                    } catch (IOException ignored) {}
                }
                if (clientClose || http10 || ex.shouldClose()) return;
            }
        } catch (IOException e) {
            // Client vanished; normal for SSE and mobile networks.
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static void sendParserError(OutputStream out, HttpError e) {
        int status = e.status == 431 ? 431 : e.status;
        writeError(out, status, e.getMessage());
    }

    private static void writeError(OutputStream out, int status, String message) {
        try {
            byte[] body = Util.utf8(Util.errObj(message, Util.errorType(status)).toString());
            String head = "HTTP/1.1 " + status + " " + Exchange.reason(status) + "\r\n"
                    + "content-type: application/json; charset=utf-8\r\n"
                    + "content-length: " + body.length + "\r\nconnection: close\r\n\r\n";
            out.write(Util.utf8(head));
            out.write(body);
            out.flush();
        } catch (IOException ignored) {}
    }
}
