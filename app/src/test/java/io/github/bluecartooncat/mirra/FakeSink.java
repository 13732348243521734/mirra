package io.github.bluecartooncat.mirra;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;

/** A Miracast receiver that talks to the real server over a loopback connection. */
class FakeSink implements Closeable {
    static final String CAPABILITIES = "wfd_video_formats: 00 00 01 01 00000021 00000000 00000000 00 0000 0000 00 none none\r\n"
            + "wfd_audio_codecs: LPCM 00000003 00\r\n"
            + "wfd_client_rtp_ports: RTP/AVP/UDP;unicast 19000 0 mode=play\r\n"
            + "wfd_content_protection: none\r\n";

    private final Socket socket = new Socket();
    private final InputStream in;
    private int cseq = 100;
    String session;

    FakeSink(int port) throws IOException { this(port, "127.0.0.1"); }

    FakeSink(int port, String localAddress) throws IOException {
        socket.bind(new InetSocketAddress(localAddress, 0));
        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 5000);
        socket.setSoTimeout(5000);
        in = new BufferedInputStream(socket.getInputStream());
    }

    void sendRaw(String text) throws IOException {
        socket.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
    }

    RtspMessage read() throws IOException { return RtspMessage.read(in); }

    /** Waits for a request from the server. */
    RtspMessage expect(String method) throws IOException {
        RtspMessage message = read();
        assertNotNull("Server closed the connection instead of sending " + method, message);
        assertEquals(method, message.method);
        return message;
    }

    void reply(RtspMessage request, String body) throws IOException {
        sendRaw("RTSP/1.0 200 OK\r\nCSeq: " + request.headers.get("CSeq") + "\r\n"
                + (body == null ? "" : "Content-Length: " + body.length() + "\r\n") + "\r\n" + (body == null ? "" : body));
    }

    /** Sends a request and returns the server's reply to it. */
    RtspMessage request(String method, String headers, String body) throws IOException {
        int sequence = ++cseq;
        sendRaw(method + " rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: " + sequence + "\r\n"
                + (session == null ? "" : "Session: " + session + "\r\n") + headers
                + (body == null ? "" : "Content-Length: " + body.length() + "\r\n") + "\r\n" + (body == null ? "" : body));
        RtspMessage reply = read();
        assertNotNull("Server closed the connection instead of answering " + method, reply);
        assertTrue(reply.isResponse());
        assertEquals(Integer.toString(sequence), reply.headers.get("CSeq"));
        return reply;
    }

    void exchangeOptions() throws IOException {
        reply(expect("OPTIONS"), null);
        assertEquals(200, request("OPTIONS", "Require: org.wfa.wfd1.0\r\n", null).status);
    }

    /** Runs the WFD capability negotiation up to the server's SETUP trigger. */
    void negotiate() throws IOException {
        exchangeOptions();
        reply(expect("GET_PARAMETER"), CAPABILITIES);
        reply(expect("SET_PARAMETER"), null);
        RtspMessage trigger = expect("SET_PARAMETER");
        assertTrue(trigger.body.contains("wfd_trigger_method: SETUP"));
        reply(trigger, null);
    }

    void setup() throws IOException {
        RtspMessage reply = request("SETUP", "Transport: RTP/AVP/UDP;unicast;client_port=19000\r\n", null);
        assertEquals(200, reply.status);
        session = reply.headers.get("Session").split(";")[0];
    }

    void play() throws IOException { assertEquals(200, request("PLAY", "", null).status); }

    void startPlayback() throws IOException {
        negotiate();
        setup();
        play();
    }

    /** Fails if the server keeps the connection open. */
    void assertClosed() throws IOException {
        try {
            RtspMessage message = read();
            assertFalse("Connection still open", message != null);
        } catch (SocketException expected) { }
    }

    @Override public void close() throws IOException { socket.close(); }
}
