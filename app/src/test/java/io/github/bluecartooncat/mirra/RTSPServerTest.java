package io.github.bluecartooncat.mirra;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

public class RTSPServerTest {
    private final FakeSession session = new FakeSession();
    private final List<Throwable> crashes = new CopyOnWriteArrayList<>();
    private Thread.UncaughtExceptionHandler previousHandler;
    private final AtomicInteger lost = new AtomicInteger();
    private RTSPServer server;

    @Before public void startServer() throws Exception {
        // An uncaught exception on any thread would crash the Android app.
        previousHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> crashes.add(error));
        startServer(null);
    }

    private void startServer(InetAddress sinkAddress) throws Exception { startServer(sinkAddress, 60_000); }

    private void startServer(InetAddress sinkAddress, long keepaliveIntervalMs) throws Exception {
        server = new RTSPServer(InetAddress.getLoopbackAddress(), sinkAddress, 0, session, null, null, lost::incrementAndGet, keepaliveIntervalMs);
        server.start();
        await("server is listening", () -> server.getLocalPort() > 0);
    }

    @After public void stopServer() {
        server.stop();
        Thread.setDefaultUncaughtExceptionHandler(previousHandler);
        assertEquals(List.of(), crashes);
    }

    private static void await(String what, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertTrue("Timed out waiting until " + what, System.nanoTime() < deadline);
            Thread.sleep(10);
        }
    }

    private FakeSink connect() throws Exception { return new FakeSink(server.getLocalPort()); }

    @Test public void playPausePlayTeardown() throws Exception {
        try (FakeSink sink = connect()) {
            sink.startPlayback();
            assertEquals(200, sink.request("PAUSE", "", null).status);
            sink.play();
            assertEquals(200, sink.request("TEARDOWN", "", null).status);
            sink.assertClosed();
        }
        await("streaming stopped", () -> session.count("stop") > 0);
        assertEquals(List.of("prepare", "start", "pause", "start", "stop"), session.events.subList(0, 5));
    }

    @Test public void acceptsLowerCaseHeaders() throws Exception {
        try (FakeSink sink = connect()) {
            RtspMessage options = sink.expect("OPTIONS");
            sink.sendRaw("RTSP/1.0 200 OK\r\ncseq: " + options.headers.get("CSeq") + "\r\n\r\n");
            sink.sendRaw("OPTIONS * RTSP/1.0\r\ncseq: 7\r\n\r\n");
            assertEquals("7", sink.read().headers.get("CSeq"));
            sink.expect("GET_PARAMETER");
        }
    }

    @Test public void answersMalformedRequestAndCloses() throws Exception {
        for (String length : new String[]{"abc", "-1", "99999999999", "2147483647"}) {
            try (FakeSink sink = connect()) {
                sink.expect("OPTIONS");
                sink.sendRaw("OPTIONS * RTSP/1.0\r\nCSeq: 1\r\nContent-Length: " + length + "\r\n\r\n");
                assertEquals(400, sink.read().status);
                sink.assertClosed();
            }
        }
    }

    @Test public void survivesInvalidCapabilities() throws Exception {
        String[] invalid = {
                FakeSink.CAPABILITIES.replace("19000", "99999999999"),
                FakeSink.CAPABILITIES.replace("19000", "70000"),
                FakeSink.CAPABILITIES.replace("19000", "0"),
                "nonsense\r\n"};
        for (String capabilities : invalid) {
            try (FakeSink sink = connect()) {
                sink.exchangeOptions();
                sink.reply(sink.expect("GET_PARAMETER"), capabilities);
                sink.assertClosed();
            }
        }
    }

    @Test public void ignoresOversizedAudioModes() throws Exception {
        try (FakeSink sink = connect()) {
            sink.exchangeOptions();
            sink.reply(sink.expect("GET_PARAMETER"),
                    FakeSink.CAPABILITIES.replace("LPCM 00000003", "LPCM ffffffffffffffffffff"));
            assertTrue(sink.expect("SET_PARAMETER").body.contains("wfd_audio_codecs: none"));
        }
    }

    @Test public void rejectsInvalidSetupPort() throws Exception {
        try (FakeSink sink = connect()) {
            sink.negotiate();
            for (String port : new String[]{"99999999999", "19001"})
                assertEquals(461, sink.request("SETUP", "Transport: RTP/AVP/UDP;unicast;client_port=" + port + "\r\n", null).status);
            assertEquals(0, session.count("prepare"));
        }
    }

    @Test public void secondDeviceCannotDisturbPlayback() throws Exception {
        try (FakeSink sink = connect()) {
            sink.startPlayback();
            try (FakeSink intruder = new FakeSink(server.getLocalPort(), "127.0.0.2")) { intruder.assertClosed(); }
            try (FakeSink again = connect()) { again.assertClosed(); }
            assertEquals(200, sink.request("GET_PARAMETER", "", null).status);
            assertEquals(0, session.count("stop"));
        }
    }

    @Test public void secondDeviceCannotTakeOverNegotiation() throws Exception {
        try (FakeSink sink = connect()) {
            sink.exchangeOptions();
            try (FakeSink intruder = new FakeSink(server.getLocalPort(), "127.0.0.2")) { intruder.assertClosed(); }
            sink.reply(sink.expect("GET_PARAMETER"), FakeSink.CAPABILITIES);
            sink.expect("SET_PARAMETER");
        }
    }

    @Test public void onlySelectedDisplayMayConnect() throws Exception {
        server.stop();
        startServer(InetAddress.getByName("127.0.0.3"));
        try (FakeSink intruder = connect()) { intruder.assertClosed(); }
        try (FakeSink sink = new FakeSink(server.getLocalPort(), "127.0.0.3")) { sink.startPlayback(); }
    }

    @Test public void displayCanStartOverDuringNegotiation() throws Exception {
        try (FakeSink first = connect()) {
            first.negotiate();
            try (FakeSink second = connect()) {
                second.startPlayback();
                first.assertClosed();
            }
        }
        assertEquals(1, session.count("start"));
    }

    @Test public void nextDisplayCanConnectAfterTeardown() throws Exception {
        try (FakeSink sink = connect()) {
            sink.startPlayback();
            assertEquals(200, sink.request("TEARDOWN", "", null).status);
            sink.assertClosed();
        }
        try (FakeSink sink = new FakeSink(server.getLocalPort(), "127.0.0.2")) { sink.startPlayback(); }
    }

    @Test public void forwardsKeyFrameRequests() throws Exception {
        try (FakeSink sink = connect()) {
            sink.startPlayback();
            assertEquals(200, sink.request("SET_PARAMETER", "", "wfd_idr_request\r\n").status);
            assertEquals(1, session.count("keyframe"));
            assertEquals(200, sink.request("SET_PARAMETER", "", "wfd_other: wfd_idr_request\r\n").status);
            assertEquals(1, session.count("keyframe"));
        }
    }

    @Test public void reportsDisplayThatStopsAnswering() throws Exception {
        server.stop();
        startServer(null, 200);
        try (FakeSink sink = connect()) {
            sink.startPlayback();
            for (int i = 0; i < 6; i++) sink.reply(sink.expect("GET_PARAMETER"), null);
            assertEquals(0, lost.get());
            // The socket stays open, as if the display had left the radio range.
            await("loss is reported", () -> lost.get() == 1);
            assertTrue(session.count("stop") > 0);
        }
    }

    @Test public void keepsDisplayThatNeverAnswersKeepalives() throws Exception {
        server.stop();
        startServer(null, 50);
        try (FakeSink sink = connect()) {
            sink.startPlayback();
            for (int i = 0; i < 12; i++) sink.expect("GET_PARAMETER");
            assertEquals(0, lost.get());
        }
    }

    @Test public void keepaliveContinuesWhilePaused() throws Exception {
        server.stop();
        startServer(null, 200);
        try (FakeSink sink = connect()) {
            sink.startPlayback();
            assertEquals(200, sink.request("PAUSE", "", null).status);
            for (int i = 0; i < 5; i++) sink.reply(sink.expect("GET_PARAMETER"), null);
            sink.play();
            assertEquals(0, lost.get());
        }
    }

    @Test public void reportsDroppedConnectionButNotRegularEnd() throws Exception {
        try (FakeSink sink = connect()) {
            sink.startPlayback();
            assertEquals(200, sink.request("TEARDOWN", "", null).status);
            sink.assertClosed();
        }
        try (FakeSink sink = connect()) { sink.startPlayback(); }
        await("loss is reported", () -> lost.get() > 0);
        try (FakeSink sink = connect()) {
            sink.startPlayback();
            server.stop();
            sink.assertClosed();
        }
        Thread.sleep(200);
        assertEquals(1, lost.get());
    }

    @Test public void rejectsPlayForUnknownSession() throws Exception {
        try (FakeSink sink = connect()) {
            sink.negotiate();
            sink.setup();
            sink.session = "1x";
            assertEquals(454, sink.request("PLAY", "", null).status);
            assertEquals(0, session.count("start"));
        }
    }
}
