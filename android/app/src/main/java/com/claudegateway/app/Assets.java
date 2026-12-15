package com.claudegateway.app;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Loads the single dashboard asset and injects the per-install admin token. */
public final class Assets {
    private Assets() {}

    public static String dashboard(Context ctx, String token) throws Exception {
        InputStream in = ctx.getAssets().open("dashboard.html");
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            String html = new String(out.toByteArray(), StandardCharsets.UTF_8);
            return html.replace("__GW_TOKEN__", token == null ? "" : token);
        } finally {
            try { in.close(); } catch (Exception ignored) {}
        }
    }
}
