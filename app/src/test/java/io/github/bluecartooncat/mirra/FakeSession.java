package io.github.bluecartooncat.mirra;

import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Session without sockets or encoder; records what the server asked it to do. */
class FakeSession extends WFDSessionManager {
    final List<String> events = new CopyOnWriteArrayList<>();

    FakeSession() {
        super(InetAddress.getLoopbackAddress(), false, false, 0, false, null, null);
    }

    @Override public VideoNegotiator.Selection selectVideoFormat(String capabilities) {
        return new VideoNegotiator.Selection(1280, 720, 30, 5, 1, 1, 1, 512, "fake");
    }
    @Override public void prepareTransport() { events.add("prepare"); }
    @Override public boolean startStreaming() { events.add("start"); return true; }
    @Override public void pauseStreaming() { events.add("pause"); }
    @Override public void requestKeyFrame() { events.add("keyframe"); }
    @Override public void stopStreaming() { events.add("stop"); }

    int count(String event) {
        int count = 0;
        for (String entry : events) if (entry.equals(event)) count++;
        return count;
    }
}
