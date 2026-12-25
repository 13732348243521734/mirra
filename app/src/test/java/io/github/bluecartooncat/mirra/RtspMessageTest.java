package io.github.bluecartooncat.mirra;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.ProtocolException;
import java.nio.charset.StandardCharsets;
import java.util.Random;

public class RtspMessageTest {
    private static InputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private static RtspMessage read(String text) throws IOException { return RtspMessage.read(stream(text)); }

    private static void assertMalformed(String text) {
        assertThrows(ProtocolException.class, () -> read(text));
    }

    private static String repeat(String text, int count) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < count; i++) result.append(text);
        return result.toString();
    }

    @Test public void readsRequestWithBody() throws IOException {
        RtspMessage message = read("SET_PARAMETER rtsp://x/wfd1.0 RTSP/1.0\r\nCSeq: 3\r\nContent-Length: 5\r\n\r\nhello");
        assertFalse(message.isResponse());
        assertEquals("SET_PARAMETER", message.method);
        assertEquals("3", message.headers.get("CSeq"));
        assertEquals("hello", message.body);
    }

    @Test public void readsResponseWithAndWithoutReason() throws IOException {
        assertTrue(read("RTSP/1.0 200 OK\r\nCSeq: 1\r\n\r\n").isResponse());
        assertEquals(454, read("RTSP/1.0 454 Session Not Found\r\n\r\n").status);
        assertEquals(200, read("RTSP/1.0 200\r\n\r\n").status);
    }

    @Test public void headerNamesIgnoreCase() throws IOException {
        RtspMessage message = read("PLAY rtsp://x RTSP/1.0\r\ncseq: 9\r\nSESSION: 12\r\ncontent-length: 2\r\n\r\nab");
        assertEquals("9", message.headers.get("CSeq"));
        assertEquals("12", message.headers.get("Session"));
        assertEquals("ab", message.body);
    }

    @Test public void contentLengthCountsBytes() throws IOException {
        InputStream in = stream("SET_PARAMETER * RTSP/1.0\r\nContent-Length: 3\r\n\r\n\u00e4bPLAY * RTSP/1.0\r\n\r\n");
        assertEquals("\u00e4b", RtspMessage.read(in).body);
        assertEquals("PLAY", RtspMessage.read(in).method);
    }

    @Test public void readsConsecutiveMessagesThenEnd() throws IOException {
        InputStream in = stream("\r\nOPTIONS * RTSP/1.0\r\n\r\n\r\nPLAY * RTSP/1.0\n\n");
        assertEquals("OPTIONS", RtspMessage.read(in).method);
        assertEquals("PLAY", RtspMessage.read(in).method);
        assertNull(RtspMessage.read(in));
    }

    @Test public void rejectsInvalidContentLength() {
        for (String length : new String[]{"abc", "", "-1", "+5", "0x10", "1.5", "99999999999999999999",
                String.valueOf(RtspMessage.MAX_BODY_BYTES + 1), String.valueOf(Integer.MAX_VALUE)}) {
            assertMalformed("PLAY * RTSP/1.0\r\nContent-Length: " + length + "\r\n\r\n");
        }
        assertMalformed("PLAY * RTSP/1.0\r\nContent-Length: 1\r\ncontent-length: 2\r\n\r\nab");
    }

    @Test public void rejectsInvalidStartLine() {
        for (String line : new String[]{"garbage", "PLAY *", "PLAY * HTTP/1.1", "RTSP/1.0", "RTSP/1.0 abc OK", "RTSP/1.0 7 OK"})
            assertMalformed(line + "\r\n\r\n");
    }

    @Test public void rejectsStrayCarriageReturn() {
        assertMalformed("PLAY * RTSP/1.0\r\nSession: 1\rInjected: yes\r\n\r\n");
    }

    @Test public void limitsLinesAndHeaders() {
        assertMalformed(repeat("a", RtspMessage.MAX_LINE_BYTES + 1));
        assertMalformed("PLAY * RTSP/1.0\r\n" + repeat("a: b\r\n", RtspMessage.MAX_HEADERS + 1) + "\r\n");
        assertMalformed(repeat("\r\n", RtspMessage.MAX_HEADERS + 1));
    }

    @Test public void reportsTruncatedMessages() {
        for (String text : new String[]{"PLAY", "PLAY * RTSP/1.0\r\n", "PLAY * RTSP/1.0\r\nCSeq: 1\r\n",
                "PLAY * RTSP/1.0\r\nContent-Length: 5\r\n\r\nab"})
            assertThrows(EOFException.class, () -> read(text));
    }

    @Test public void parsesOnlyPlainNumbersInRange() {
        assertEquals(0, RtspMessage.parseNumber("0", 10));
        assertEquals(10, RtspMessage.parseNumber("10", 10));
        for (String text : new String[]{null, "", " 1", "11", "-1", "\u0661", "99999999999999999999999"})
            assertEquals(-1, RtspMessage.parseNumber(text, 10));
    }

    /** Random input may be rejected, but only with an IOException the server handles. */
    @Test public void randomInputNeverCrashes() {
        Random random = new Random(7236);
        byte[] valid = "SET_PARAMETER rtsp://x RTSP/1.0\r\nCSeq: 3\r\nContent-Length: 5\r\n\r\nhello"
                .getBytes(StandardCharsets.US_ASCII);
        for (int round = 0; round < 50_000; round++) {
            byte[] input;
            if (round % 2 == 0) {
                input = valid.clone();
                for (int i = 0; i <= random.nextInt(4); i++) input[random.nextInt(input.length)] = (byte) random.nextInt(256);
            } else {
                input = new byte[random.nextInt(200)];
                random.nextBytes(input);
            }
            InputStream in = new ByteArrayInputStream(input);
            try {
                while (RtspMessage.read(in) != null) { }
            } catch (IOException expected) { }
        }
    }
}
