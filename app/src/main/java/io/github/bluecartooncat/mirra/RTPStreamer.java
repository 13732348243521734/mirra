package io.github.bluecartooncat.mirra;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/** H.264 surface encoder and minimal MPEG-TS/RTP (MP2T payload type 33) sender. */
public class RTPStreamer {
    private static final String TAG = "RTPStreamer";
    private static final int PID_PAT = 0x0000;
    private static final int PID_PMT = 0x0100;
    private static final int PID_PCR = 0x1000;
    private static final int PID_VIDEO = 0x1011;
    private static final int PID_AUDIO = 0x1100;
    private static final long PAT_PMT_INTERVAL_NANOS = 80_000_000L;
    private final String clientIp;
    private final int clientPort;
    private final int width, height, frameRate;
    private final VideoNegotiator.Selection selection;
    private final boolean audioEnabled;
    private final boolean captureAudio;
    private final boolean externalDisplay;
    private PlaybackAudioCapture audioCapture;
    private long nextAudioUs = -1;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile boolean paused;
    private volatile boolean keyFrameNeeded;
    private volatile boolean keyFrameRequested;
    private final int[] continuity = new int[8192];
    private final int ssrc = new java.security.SecureRandom().nextInt();
    private int sequence;
    private MediaProjection projection;
    private MediaCodec encoder;
    private Surface surface;
    private ProjectionRenderer renderer;
    private ScrcpyVideoDecoder scrcpyDecoder;
    private DatagramSocket socket;
    private DatagramSocket rtcpSocket;
    private long rtpPackets, rtpOctets, lastReportNanos, lastPatPmtNanos;
    private Thread worker;
    private byte[] codecConfig;

    public RTPStreamer(String ip, int port, VideoNegotiator.Selection selection,
                       DatagramSocket rtpSocket, DatagramSocket rtcpSocket, boolean audioEnabled, boolean captureAudio,
                       boolean externalDisplay) {
        clientIp = ip; clientPort = port;
        this.selection = selection;
        this.socket = rtpSocket; this.rtcpSocket = rtcpSocket; this.audioEnabled = audioEnabled;
        this.captureAudio = captureAudio;
        this.externalDisplay = externalDisplay;
        this.width = selection.width; this.height = selection.height; this.frameRate = selection.fps;
    }

    public synchronized boolean start() {
        if (running.get()) {
            if (paused) {
                keyFrameNeeded = true;
                paused = false;
                Log.i(TAG, "Streaming resumed");
            }
            return true;
        }
        projection = externalDisplay ? null : ProjectionService.takeProjection();
        if (!externalDisplay && projection == null) {
            Log.e(TAG, "No screen capture permission: tap Allow screen capture before connecting");
            return false;
        }
        try {
            if (socket == null || rtcpSocket == null || socket.isClosed() || rtcpSocket.isClosed())
                throw new IllegalStateException("RTP transport not prepared");
            MediaFormat format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            int bitRate = width >= 7680 ? 60000000 : width >= 3840 ? 30000000
                    : width >= 2560 ? 20000000 : width >= 1920 ? 12000000
                    : width >= 1280 ? 8000000 : 3000000;
            encoder = MediaCodec.createByCodecName(selection.codecName);
            bitRate = encoder.getCodecInfo().getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    .getVideoCapabilities().getBitrateRange().clamp(bitRate);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, frameRate);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            format.setInteger(MediaFormat.KEY_PROFILE, selection.codecProfile);
            format.setInteger(MediaFormat.KEY_LEVEL, selection.codecLevel);
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = encoder.createInputSurface();
            encoder.start();
            if (audioEnabled && captureAudio && !externalDisplay) {
                audioCapture = new PlaybackAudioCapture(projection);
                if (!audioCapture.start()) audioCapture = null;
            }
            // Render continuously, including when projection has no new frame.
            renderer = new ProjectionRenderer(projection, surface, width, height, frameRate,
                    ProjectionService.getDisplayDensity(), externalDisplay);
            renderer.start();
            if (externalDisplay) {
                scrcpyDecoder = new ScrcpyVideoDecoder(renderer.getInputSurface());
                scrcpyDecoder.start();
            }
            running.set(true);
            worker = new Thread(this::drain, "MiracastEncoder");
            worker.start();
            String localAddr = socket.getLocalAddress() != null ? socket.getLocalAddress().getHostAddress() : "?";
            Log.i(TAG, "Streaming " + width + "x" + height + "p" + frameRate + " H.264 MPEG-TS/RTP from "
                    + localAddr + ":" + socket.getLocalPort() + " to " + clientIp + ":" + clientPort);
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Unable to start screen streaming", e);
            cleanup();
            return false;
        }
    }

    private void drain() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long lastFrameNanos = System.nanoTime();
        long lastStallLog = lastFrameNanos;
        try {
            InetAddress destination = InetAddress.getByName(clientIp);
            boolean waitingForKey = false;
            while (running.get()) {
                // Set while still paused, so no delta frame slips out on resume.
                if (paused) waitingForKey = true;
                if (keyFrameNeeded || keyFrameRequested) {
                    // After a pause, hold back frames until the key frame arrives.
                    if (keyFrameNeeded) waitingForKey = true;
                    keyFrameNeeded = false;
                    keyFrameRequested = false;
                    android.os.Bundle request = new android.os.Bundle();
                    request.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                    encoder.setParameters(request);
                }
                int index = encoder.dequeueOutputBuffer(info, 10000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat f = encoder.getOutputFormat();
                    ByteArrayOutputStream config = new ByteArrayOutputStream();
                    for (String key : new String[]{"csd-0", "csd-1"}) {
                        ByteBuffer b = f.getByteBuffer(key);
                        if (b != null) { byte[] data = new byte[b.remaining()]; b.get(data); config.write(data); }
                    }
                    codecConfig = config.toByteArray();
                    Log.i(TAG, "Encoder format: " + f);
                } else if (index >= 0) {
                    lastFrameNanos = System.nanoTime();
                    ByteBuffer b = encoder.getOutputBuffer(index);
                    if (b != null && info.size > 0) {
                        b.position(info.offset); b.limit(info.offset + info.size);
                        byte[] data = new byte[info.size]; b.get(data);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) codecConfig = data;
                        else {
                            boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                            // Keep encoding while paused, but resume sending on a key frame.
                            if (!paused && (key || !waitingForKey)) {
                                waitingForKey = false;
                                ByteArrayOutputStream accessUnit = new ByteArrayOutputStream();
                                accessUnit.write(new byte[]{0, 0, 0, 1, 9, (byte) 0xf0});
                                if (key && codecConfig != null) accessUnit.write(codecConfig);
                                accessUnit.write(data);
                                sendAccessUnit(destination, accessUnit.toByteArray(), info.presentationTimeUs, key);
                            }
                        }
                    }
                    encoder.releaseOutputBuffer(index, false);
                } else if (index == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    long now = System.nanoTime();
                    if (now - lastFrameNanos > 3_000_000_000L && now - lastStallLog > 5_000_000_000L) {
                        Log.w(TAG, "Encoder has produced no frames for " + ((now - lastFrameNanos) / 1_000_000_000L) + " seconds");
                        lastStallLog = now;
                    }
                }
            }
        } catch (Exception e) {
            if (running.get()) Log.e(TAG, "Streaming failed", e);
        } finally { running.set(false); cleanup(); }
    }

    private void sendAccessUnit(InetAddress dest, byte[] data, long us, boolean key) throws Exception {
        long pts = (us * 90 / 1000) & 0x1ffffffffL;
        long now = System.nanoTime();
        ByteArrayOutputStream packets = new ByteArrayOutputStream();
        if (key || lastPatPmtNanos == 0 || now - lastPatPmtNanos >= PAT_PMT_INTERVAL_NANOS) {
            emitPat(packets);
            emitPmt(packets);
            lastPatPmtNanos = now;
        }
        emitPcr(packets, pts);
        ByteArrayOutputStream pes = new ByteArrayOutputStream();
        pes.write(new byte[]{0, 0, 1, (byte) 0xe0, 0, 0, (byte) 0x80, (byte) 0x80, 5,
                (byte) (0x21 | ((pts >> 29) & 0x0e)), (byte) (pts >> 22),
                (byte) (1 | ((pts >> 14) & 0xfe)), (byte) (pts >> 7), (byte) (1 | ((pts << 1) & 0xfe))});
        pes.write(data);
        packetize(packets, PID_VIDEO, pes.toByteArray(), false, pts);
        if (audioEnabled) {
            if (nextAudioUs < 0) {
                nextAudioUs = us;
                if (audioCapture != null) audioCapture.clearBufferedAudio();
                ScrcpySession source = externalDisplay ? ScrcpySession.active() : null;
                if (source != null) source.clearAudioBlocks();
            } else if (us - nextAudioUs > 100_000) {
                nextAudioUs = us;
                if (audioCapture != null) audioCapture.clearBufferedAudio();
                ScrcpySession source = externalDisplay ? ScrcpySession.active() : null;
                if (source != null) source.clearAudioBlocks();
            }
            while (nextAudioUs <= us) {
                long audioPts = (nextAudioUs * 90 / 1000) & 0x1ffffffffL;
                ByteArrayOutputStream audio = new ByteArrayOutputStream();
                ScrcpySession source = externalDisplay && captureAudio ? ScrcpySession.active() : null;
                byte[] pcm = source != null ? source.nextAudioBlock()
                        : audioCapture == null ? new byte[PlaybackAudioCapture.BLOCK_BYTES] : audioCapture.nextBlock();
                int pcmBytes = pcm.length;
                int numAUs = pcmBytes / 320; // WFD 1.0 LPCM: 80 stereo 16-bit frames (320 bytes) per AU
                int pesLength = 8 + 4 + pcmBytes;
                audio.write(new byte[]{0, 0, 1, (byte) 0xbd, (byte) (pesLength >> 8), (byte) pesLength,
                        (byte) 0x80, (byte) 0x80, 5, (byte) (0x21 | ((audioPts >> 29) & 0x0e)),
                        (byte) (audioPts >> 22), (byte) (1 | ((audioPts >> 14) & 0xfe)),
                        (byte) (audioPts >> 7), (byte) (1 | ((audioPts << 1) & 0xfe)),
                        (byte) 0xa0, (byte) numAUs, 0x00, 0x11});
                audio.write(pcm);
                packetize(packets, PID_AUDIO, audio.toByteArray(), false, audioPts);
                nextAudioUs += 10_000;
            }
        }
        byte[] ts = packets.toByteArray();
        for (int offset = 0; offset < ts.length; offset += 7 * 188) {
            int len = Math.min(7 * 188, ts.length - offset);
            byte[] rtp = new byte[12 + len];
            rtp[0] = (byte) 0x80; rtp[1] = 33;
            rtp[2] = (byte) (sequence >> 8); rtp[3] = (byte) sequence++;
            for (int i = 0; i < 4; i++) { rtp[4 + i] = (byte) (pts >> (24 - 8 * i)); rtp[8 + i] = (byte) (ssrc >> (24 - 8 * i)); }
            System.arraycopy(ts, offset, rtp, 12, len);
            socket.send(new DatagramPacket(rtp, rtp.length, dest, clientPort));
            rtpPackets++;
            rtpOctets += len;
        }
        if (now - lastReportNanos >= 5_000_000_000L) {
            sendSenderReport(dest, pts);
            lastReportNanos = now;
        }
    }

    private void emitPat(ByteArrayOutputStream out) {
        byte[] pat = new byte[]{
                0x00, (byte) 0xb0, 0x0d, 0x00, 0x01, (byte) 0xc1, 0x00, 0x00,
                0x00, 0x01, (byte) (0xe0 | (PID_PMT >> 8)), (byte) PID_PMT
        };
        section(out, PID_PAT, pat);
    }

    private void emitPmt(ByteArrayOutputStream out) {
        byte[] sps = extractSpsProfileLevel();
        ByteArrayOutputStream pmt = new ByteArrayOutputStream();
        pmt.write(0x02);
        pmt.write(0x00); // section_length high placeholder
        pmt.write(0x00); // section_length low placeholder
        pmt.write(0x00); pmt.write(0x01); // program_number = 1
        pmt.write(0xc1); // version = 0, current_next = 1
        pmt.write(0x00); pmt.write(0x00); // section_number, last_section_number
        pmt.write(0xe0 | (PID_PCR >> 8)); pmt.write(PID_PCR & 0xff); // PCR_PID = 0x1000
        pmt.write(0xf0); pmt.write(0x00); // program_info_length = 0
        // Video ES: H.264/AVC on WFD PID 0x1011 with AVC video (40) + AVC timing/HRD (42) descriptors
        pmt.write(0x1b);
        pmt.write(0xe0 | (PID_VIDEO >> 8)); pmt.write(PID_VIDEO & 0xff);
        pmt.write(0xf0); pmt.write(0x0a); // ES_info_length = 10
        pmt.write(40); pmt.write(4); pmt.write(sps[0]); pmt.write(sps[1]); pmt.write(sps[2]); pmt.write(0x3f);
        pmt.write(42); pmt.write(2); pmt.write(0x7e); pmt.write(0x1f);
        if (audioEnabled) {
            // Audio ES: WFD LPCM on PID 0x1100 with WFD LPCM descriptor (0x83): 48 kHz stereo
            pmt.write(0x83);
            pmt.write(0xe0 | (PID_AUDIO >> 8)); pmt.write(PID_AUDIO & 0xff);
            pmt.write(0xf0); pmt.write(0x04); // ES_info_length = 4
            pmt.write(0x83); pmt.write(2); pmt.write(0x46); pmt.write(0x2f);
        }
        byte[] bytes = pmt.toByteArray();
        int sectionLength = (bytes.length - 3) + 4; // includes 4-byte CRC32
        bytes[1] = (byte) (0xb0 | ((sectionLength >> 8) & 0x0f));
        bytes[2] = (byte) (sectionLength & 0xff);
        section(out, PID_PMT, bytes);
    }

    private byte[] extractSpsProfileLevel() {
        byte[] csd = codecConfig;
        if (csd != null) {
            for (int i = 0; i + 7 < csd.length; i++) {
                if (csd[i] == 0 && csd[i + 1] == 0 && csd[i + 2] == 0 && csd[i + 3] == 1
                        && (csd[i + 4] & 0x1f) == 7) {
                    return new byte[]{csd[i + 5], csd[i + 6], csd[i + 7]};
                }
            }
        }
        return new byte[]{0x42, (byte) 0xc0, 0x2a}; // Constrained Baseline Level 4.2 fallback
    }

    private void emitPcr(ByteArrayOutputStream out, long pts) {
        byte[] ts = new byte[188];
        Arrays.fill(ts, (byte) 0xff);
        ts[0] = 0x47;
        ts[1] = (byte) (PID_PCR >> 8);
        ts[2] = (byte) (PID_PCR & 0xff);
        ts[3] = 0x20; // adaptation field only, continuity counter does not increment
        ts[4] = (byte) 183;
        ts[5] = 0x10; // PCR_flag = 1
        ts[6] = (byte) (pts >> 25);
        ts[7] = (byte) (pts >> 17);
        ts[8] = (byte) (pts >> 9);
        ts[9] = (byte) (pts >> 1);
        ts[10] = (byte) (((pts & 1) << 7) | 0x7e);
        ts[11] = 0;
        out.write(ts, 0, ts.length);
    }

    private void sendSenderReport(InetAddress dest, long rtpTimestamp) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        java.io.DataOutputStream out = new java.io.DataOutputStream(bytes);
        // Compound RTCP packet: sender report followed by an SDES CNAME.
        long millis = System.currentTimeMillis();
        long ntpSeconds = millis / 1000L + 2208988800L;
        long ntpFraction = ((millis % 1000L) << 32) / 1000L;
        out.writeByte(0x80); out.writeByte(200); out.writeShort(6);
        out.writeInt(ssrc); out.writeInt((int) ntpSeconds); out.writeInt((int) ntpFraction);
        out.writeInt((int) rtpTimestamp); out.writeInt((int) rtpPackets); out.writeInt((int) rtpOctets);
        byte[] cname = "mirra".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        int chunkLength = (4 + 2 + cname.length + 1 + 3) & ~3;
        out.writeByte(0x81); out.writeByte(202); out.writeShort(chunkLength / 4);
        out.writeInt(ssrc); out.writeByte(1); out.writeByte(cname.length); out.write(cname); out.writeByte(0);
        for (int i = 4 + 2 + cname.length + 1; i < chunkLength; i++) out.writeByte(0);
        byte[] packet = bytes.toByteArray();
        rtcpSocket.send(new DatagramPacket(packet, packet.length, dest, clientPort + 1));
    }

    private void section(ByteArrayOutputStream out, int pid, byte[] section) {
        int crc = 0xffffffff;
        for (byte b : section) {
            crc ^= (b & 255) << 24;
            for (int i = 0; i < 8; i++) crc = (crc << 1) ^ ((crc & 0x80000000) != 0 ? 0x04c11db7 : 0);
        }
        // Standard ISO 13818-1 PSI TS packet: payload-only (0x10), pointer_field=0, trailing 0xff stuffing.
        byte[] ts = new byte[188];
        Arrays.fill(ts, (byte) 0xff);
        ts[0] = 0x47;
        ts[1] = (byte) (0x40 | (pid >> 8));
        ts[2] = (byte) (pid & 0xff);
        ts[3] = (byte) (0x10 | (continuity[pid]++ & 15));
        ts[4] = 0x00; // pointer_field
        System.arraycopy(section, 0, ts, 5, section.length);
        int crcOffset = 5 + section.length;
        for (int i = 0; i < 4; i++) ts[crcOffset + i] = (byte) (crc >> (24 - 8 * i));
        out.write(ts, 0, ts.length);
    }

    private void packetize(ByteArrayOutputStream out, int pid, byte[] payload, boolean pcr, long pts) {
        int pos = 0;
        while (pos < payload.length) {
            boolean first = pos == 0;
            int minAdapt = first && pcr ? 8 : 0;
            int n = Math.min(184 - minAdapt, payload.length - pos);
            int adapt = 184 - n;
            byte[] ts = new byte[188]; Arrays.fill(ts, (byte) 0xff);
            ts[0] = 0x47; ts[1] = (byte) ((first ? 0x40 : 0) | (pid >> 8)); ts[2] = (byte) pid;
            ts[3] = (byte) ((adapt > 0 ? 0x30 : 0x10) | (continuity[pid]++ & 15));
            if (adapt > 0) {
                ts[4] = (byte) (adapt - 1);
                if (adapt > 1) ts[5] = (byte) (first && pcr ? 0x10 : 0);
                if (first && pcr) {
                    ts[6] = (byte) (pts >> 25); ts[7] = (byte) (pts >> 17); ts[8] = (byte) (pts >> 9);
                    ts[9] = (byte) (pts >> 1); ts[10] = (byte) (((pts & 1) << 7) | 0x7e); ts[11] = 0;
                }
            }
            System.arraycopy(payload, pos, ts, 4 + adapt, n); pos += n;
            out.write(ts, 0, ts.length);
        }
    }

    /** Asks the encoder for a key frame while the stream keeps running. */
    public void requestKeyFrame() { keyFrameRequested = true; }

    /** Stops sending without ending the single-use screen capture; start() resumes. */
    public void pause() {
        if (running.get() && !paused) {
            paused = true;
            Log.i(TAG, "Streaming paused by receiver");
        }
    }

    public void stop() {
        running.set(false);
        if (socket != null) socket.close();
        if (rtcpSocket != null) rtcpSocket.close();
        if (worker != null && worker != Thread.currentThread()) {
            try { worker.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    private synchronized void cleanup() {
        if (audioCapture != null) { audioCapture.stop(); audioCapture = null; }
        if (scrcpyDecoder != null) { scrcpyDecoder.stop(); scrcpyDecoder = null; }
        if (renderer != null) { renderer.stop(); renderer = null; }
        if (encoder != null) { try { encoder.stop(); } catch (Exception ignored) {} encoder.release(); encoder = null; }
        if (surface != null) { surface.release(); surface = null; }
        if (socket != null) { socket.close(); socket = null; }
        if (rtcpSocket != null) { rtcpSocket.close(); rtcpSocket = null; }
        if (projection != null) { projection.stop(); projection = null; }
    }
}
