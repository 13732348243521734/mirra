package io.github.bluecartooncat.mirra;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.ProtocolException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;

/** One RTSP request or response. Everything read here comes from the network and is untrusted. */
final class RtspMessage {
    static final int MAX_LINE_BYTES = 8 * 1024;
    static final int MAX_HEADERS = 64;
    static final int MAX_BODY_BYTES = 64 * 1024;

    /** Request method, or null for a response. */
    final String method;
    /** Status code of a response, or 0 for a request. */
    final int status;
    /** Header names are case-insensitive (RFC 2326, section 4.2). */
    final Map<String, String> headers;
    /** Message body, or null when there is none. */
    final String body;

    private RtspMessage(String method, int status, Map<String, String> headers, String body) {
        this.method = method;
        this.status = status;
        this.headers = headers;
        this.body = body;
    }

    boolean isResponse() { return method == null; }

    /**
     * Reads the next message.
     *
     * @return the message, or null if the peer closed the connection between messages
     * @throws ProtocolException if the peer sent something that is not valid RTSP
     */
    static RtspMessage read(InputStream in) throws IOException {
        String startLine;
        int blankLines = 0;
        // RFC 2326, section 4.1: ignore empty lines in front of a message.
        while ((startLine = readLine(in)) != null && startLine.isEmpty()) {
            if (++blankLines > MAX_HEADERS) throw new ProtocolException("Too many empty lines");
        }
        if (startLine == null) return null;

        String method = null;
        int status = 0;
        String[] parts = startLine.trim().split("\\s+");
        if (parts[0].startsWith("RTSP/")) {
            // The reason phrase is optional.
            status = parts.length < 2 ? -1 : parseNumber(parts[1], 999);
            if (status < 100) throw new ProtocolException("Invalid RTSP status line");
        } else {
            if (parts.length != 3 || !parts[2].startsWith("RTSP/"))
                throw new ProtocolException("Invalid RTSP request line");
            method = parts[0];
        }

        Map<String, String> headers = readHeaders(in);
        return new RtspMessage(method, status, headers, readBody(in, headers.get("Content-Length")));
    }

    private static Map<String, String> readHeaders(InputStream in) throws IOException {
        Map<String, String> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        int count = 0;
        while (true) {
            String line = readLine(in);
            if (line == null) throw new EOFException("Incomplete RTSP headers");
            if (line.isEmpty()) return headers;
            if (++count > MAX_HEADERS) throw new ProtocolException("Too many RTSP headers");
            int colon = line.indexOf(':');
            if (colon <= 0) continue;
            String name = line.substring(0, colon).trim();
            String value = line.substring(colon + 1).trim();
            String previous = headers.put(name, value);
            // Two different lengths would leave the end of the body ambiguous.
            if (previous != null && !previous.equals(value) && "Content-Length".equalsIgnoreCase(name))
                throw new ProtocolException("Conflicting Content-Length headers");
        }
    }

    private static String readBody(InputStream in, String contentLength) throws IOException {
        if (contentLength == null) return null;
        int length = parseNumber(contentLength, MAX_BODY_BYTES);
        if (length < 0) throw new ProtocolException("Invalid Content-Length");
        if (length == 0) return null;
        // Content-Length counts bytes, not characters.
        byte[] body = new byte[length];
        int offset = 0;
        while (offset < length) {
            int count = in.read(body, offset, length - offset);
            if (count < 0) throw new EOFException("Incomplete RTSP body");
            offset += count;
        }
        return new String(body, StandardCharsets.UTF_8);
    }

    /** Returns the line without its line ending, or null at the end of the stream. */
    private static String readLine(InputStream in) throws IOException {
        byte[] line = new byte[128];
        int length = 0;
        while (true) {
            int next = in.read();
            if (next < 0) {
                if (length == 0) return null;
                throw new EOFException("Incomplete RTSP line");
            }
            if (next == '\n') break;
            if (length == MAX_LINE_BYTES) throw new ProtocolException("RTSP line too long");
            if (length == line.length) line = java.util.Arrays.copyOf(line, length * 2);
            line[length++] = (byte) next;
        }
        if (length > 0 && line[length - 1] == '\r') length--;
        String text = new String(line, 0, length, StandardCharsets.UTF_8);
        // A stray CR could smuggle an extra header into a reply that echoes this value.
        if (text.indexOf('\r') >= 0) throw new ProtocolException("Stray carriage return");
        return text;
    }

    /** Parses a plain decimal number between 0 and max; returns -1 for anything else. */
    static int parseNumber(String text, int max) {
        if (text == null || text.isEmpty()) return -1;
        long value = 0;
        for (int i = 0; i < text.length(); i++) {
            char digit = text.charAt(i);
            if (digit < '0' || digit > '9') return -1;
            value = value * 10 + (digit - '0');
            if (value > max) return -1;
        }
        return (int) value;
    }
}
