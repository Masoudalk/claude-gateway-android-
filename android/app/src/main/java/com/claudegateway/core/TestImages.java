package com.claudegateway.core;

import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/** Deterministic 64x64 PNG images used by the vision capability test. */
public final class TestImages {
    private TestImages() {}

    public static final String RED_PNG = makePng(64, 64, 220, 30, 30);

    /** One image plus the words that count as a correct answer. */
    public static final class ColorImage {
        public final String png;
        public final String expected;

        ColorImage(String png, String expected) {
            this.png = png;
            this.expected = expected;
        }
    }

    /**
     * A random solid color each run, so a model that never looked at the image cannot pass by
     * guessing the single hard-coded color.
     */
    public static ColorImage randomColorImage() {
        int c = new java.util.Random().nextInt(3);
        if (c == 1) return new ColorImage(makePng(64, 64, 30, 200, 60), "green|أخضر|vert|verde");
        if (c == 2) return new ColorImage(makePng(64, 64, 40, 70, 220), "blue|أزرق|bleu|azul");
        return new ColorImage(RED_PNG, "red|أحمر|rouge|rojo");
    }

    private static String makePng(int w, int h, int r, int g, int b) {
        try {
            byte[] raw = new byte[(w * 3 + 1) * h];
            for (int y = 0; y < h; y++) {
                int o = y * (w * 3 + 1);
                raw[o] = 0;
                for (int x = 0; x < w; x++) {
                    raw[o + 1 + x * 3] = (byte) r;
                    raw[o + 2 + x * 3] = (byte) g;
                    raw[o + 3 + x * 3] = (byte) b;
                }
            }
            Deflater def = new Deflater();
            def.setInput(raw);
            def.finish();
            ByteArrayOutputStream z = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            while (!def.finished()) {
                int n = def.deflate(buf);
                z.write(buf, 0, n);
            }
            def.end();

            byte[] ihdr = new byte[13];
            putInt(ihdr, 0, w);
            putInt(ihdr, 4, h);
            ihdr[8] = 8;
            ihdr[9] = 2;
            ihdr[10] = 0;
            ihdr[11] = 0;
            ihdr[12] = 0;

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(new byte[]{(byte) 137, 80, 78, 71, 13, 10, 26, 10});
            writeChunk(out, "IHDR", ihdr);
            writeChunk(out, "IDAT", z.toByteArray());
            writeChunk(out, "IEND", new byte[0]);
            return Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (Exception e) {
            return "";
        }
    }

    private static void putInt(byte[] a, int off, int v) {
        a[off] = (byte) (v >>> 24);
        a[off + 1] = (byte) (v >>> 16);
        a[off + 2] = (byte) (v >>> 8);
        a[off + 3] = (byte) v;
    }

    private static void writeChunk(ByteArrayOutputStream out, String type, byte[] data) throws Exception {
        byte[] len = new byte[4];
        putInt(len, 0, data.length);
        out.write(len);
        byte[] t = type.getBytes("US-ASCII");
        out.write(t);
        out.write(data);
        CRC32 crc = new CRC32();
        crc.update(t);
        crc.update(data);
        byte[] c = new byte[4];
        putInt(c, 0, (int) crc.getValue());
        out.write(c);
    }
}
