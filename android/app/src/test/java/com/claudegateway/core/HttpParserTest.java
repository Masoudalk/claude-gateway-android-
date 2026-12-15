package com.claudegateway.core;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class HttpParserTest {
    private static final byte[] EMPTY = new byte[0];

    private HttpRequest parse(String raw) throws Exception {
        return HttpParser.parse(new ByteArrayInputStream(raw.getBytes(StandardCharsets.ISO_8859_1)),
                new ByteArrayOutputStream(), HttpParser.MAX_BODY);
    }

    @Test
    public void parsesGetWithQueryAndHeaders() throws Exception {
        HttpRequest r = parse("GET /v1/models?limit=2&x=a%20b HTTP/1.1\r\n"
                + "Host: 127.0.0.1:4000\r\nX-Test: one\r\nx-test: two\r\n\r\n");
        assertNotNull(r);
        assertEquals("GET", r.method);
        assertEquals("/v1/models", r.path);
        assertEquals("2", r.queryParam("limit"));
        assertEquals("a b", r.queryParam("x"));
        assertEquals("one", r.header("X-Test"));
        assertEquals(2, r.headerValues("x-test").size());
        assertEquals(0, r.body.length);
    }

    @Test
    public void parsesContentLengthBody() throws Exception {
        String body = "{\"ok\":true}";
        HttpRequest r = parse("POST /v1/messages HTTP/1.1\r\nHost: x\r\nContent-Length: " + body.length()
                + "\r\n\r\n" + body);
        assertEquals(body, Util.utf8(r.body));
    }

    @Test
    public void parsesChunkedBody() throws Exception {
        String raw = "POST /v1/messages HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n"
                + "5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n";
        assertEquals("hello world", Util.utf8(parse(raw).body));
    }

    @Test
    public void rejectsAmbiguousLength() throws Exception {
        try {
            parse("POST / HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\nContent-Length: 2\r\n\r\n0\r\n\r\n");
            fail("expected HttpError");
        } catch (HttpError e) {
            assertEquals(400, e.status);
        }
    }

    @Test
    public void rejectsOversizedBodyBeforeReading() throws Exception {
        try {
            parse("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 999999999\r\n\r\n");
            fail("expected HttpError");
        } catch (HttpError e) {
            assertEquals(413, e.status);
        }
    }

    @Test
    public void rejectsMalformedHeader() throws Exception {
        try {
            parse("GET / HTTP/1.1\r\nHost: x\r\nBroken\r\n\r\n");
            fail("expected HttpError");
        } catch (HttpError e) {
            assertEquals(400, e.status);
        }
    }

    @Test
    public void rejectsGetWithoutHost() throws Exception {
        try {
            parse("GET / HTTP/1.1\r\n\r\n");
            fail("expected HttpError");
        } catch (HttpError e) {
            assertEquals(400, e.status);
        }
    }

    @Test
    public void eofReturnsNull() throws Exception {
        assertNull(parse(""));
    }

    @Test
    public void acceptsEmptyBodyWithZeroLength() throws Exception {
        HttpRequest r = parse("POST / HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\n\r\n");
        assertEquals(0, r.body.length);
        assertTrue(r.isPost());
        assertEquals(EMPTY.length, r.body.length);
    }
}
