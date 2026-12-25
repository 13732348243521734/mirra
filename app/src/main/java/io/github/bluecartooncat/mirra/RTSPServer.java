package io.github.bluecartooncat.mirra;


import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class RTSPServer {
    private static final String TAG = "RTSPServer";
    private static final int RTSP_PORT = 7236;
    private static final java.util.regex.Pattern IDR_REQUEST =
            java.util.regex.Pattern.compile("(?im)^[ \\t]*wfd_idr_request\\b");
    
    private ServerSocket serverSocket;
    private ExecutorService executorService;
    private volatile boolean isRunning = false;
    private WFDSessionManager sessionManager;
    private static final int SESSION_TIMEOUT_SECONDS = 30;
    /** Three missed keepalives use up the session timeout announced in SETUP. */
    private static final int MISSED_KEEPALIVES = 3;
    private final long keepaliveIntervalMs;
    /** Runs when a display vanishes during playback without ending the session. */
    private final Runnable onConnectionLost;
    /** How long a reconnecting display may wait for its previous connection to shut down. */
    private static final long REPLACE_TIMEOUT_MS = 5000;
    private final Object clientLock = new Object();
    /** The one connection that controls the session; guarded by clientLock. */
    private RTSPClientHandler activeClient;
    /** Address of the selected display, or null if it is not known. */
    private final InetAddress sinkAddress;
    private final InetAddress bindAddress;
    private final Runnable onBindFailed;
    
    public RTSPServer(InetAddress bindAddress, InetAddress sinkAddress, boolean captureAudio, boolean externalDisplay, int disabledModes, boolean forceSinkLevels, VideoModePreferences.CustomMode customMode,
                      java.util.function.Consumer<VideoNegotiator.Selection> onPlaybackStarted,
                      Runnable onNoCompatibleVideo, Runnable onBindFailed, Runnable onConnectionLost) {
        this(requireP2pAddress(bindAddress), sinkAddress, RTSP_PORT,
                new WFDSessionManager(bindAddress, captureAudio, externalDisplay, disabledModes, forceSinkLevels, customMode, onPlaybackStarted),
                onNoCompatibleVideo, onBindFailed, onConnectionLost, SESSION_TIMEOUT_SECONDS * 1000L / MISSED_KEEPALIVES);
    }

    /** Lets tests supply the port, the keepalive interval and a session that needs no encoder. */
    RTSPServer(InetAddress bindAddress, InetAddress sinkAddress, int port, WFDSessionManager sessionManager,
               Runnable onNoCompatibleVideo, Runnable onBindFailed, Runnable onConnectionLost, long keepaliveIntervalMs) {
        this.bindAddress = bindAddress;
        this.sinkAddress = sinkAddress;
        this.port = port;
        this.sessionManager = sessionManager;
        this.onNoCompatibleVideo = onNoCompatibleVideo;
        this.onBindFailed = onBindFailed;
        this.onConnectionLost = onConnectionLost;
        this.keepaliveIntervalMs = keepaliveIntervalMs;
        executorService = Executors.newCachedThreadPool();
    }

    private static InetAddress requireP2pAddress(InetAddress address) {
        if (address == null || address.isAnyLocalAddress() || address.isLoopbackAddress())
            throw new IllegalArgumentException("A specific Wi-Fi Direct address is required");
        return address;
    }

    /** Port the server listens on, or -1 while it is not listening. */
    synchronized int getLocalPort() { return serverSocket == null ? -1 : serverSocket.getLocalPort(); }

    private final int port;
    private final Runnable onNoCompatibleVideo;
    
    public synchronized void start() {
        if (isRunning) return;
        isRunning = true;
        
        executorService.execute(() -> {
            try {
                ServerSocket listeningSocket = new ServerSocket(port, 50, bindAddress);
                synchronized (this) {
                    if (!isRunning) {
                        listeningSocket.close();
                        return;
                    }
                    serverSocket = listeningSocket;
                }
                Log.i(TAG, "RTSP Server started on " + bindAddress.getHostAddress() + ":" + listeningSocket.getLocalPort());
                
                while (isRunning && !Thread.currentThread().isInterrupted()) {
                    try {
                        Socket clientSocket = serverSocket.accept();
                        Log.i(TAG, "Client connected: " + clientSocket.getInetAddress());
                        handleClient(clientSocket);
                    } catch (IOException e) {
                        if (isRunning) {
                            Log.e(TAG, "Error accepting client", e);
                        }
                    }
                }
            } catch (IOException e) {
                boolean notify = isRunning;
                if (notify) Log.e(TAG, "Failed to start RTSP server", e);
                isRunning = false;
                if (notify && onBindFailed != null) onBindFailed.run();
            }
        });
    }
    
    /** Only one connection, from the selected display, may control the screen. */
    private void handleClient(Socket socket) {
        RTSPClientHandler client = new RTSPClientHandler(socket, sessionManager, onNoCompatibleVideo, keepaliveIntervalMs);
        if (!claimSession(client)) {
            Log.w(TAG, "Rejected an additional RTSP connection");
            closeQuietly(socket);
            return;
        }
        try {
            executorService.execute(() -> {
                try { client.run(); }
                finally { releaseSession(client); }
                if (client.playing && !client.tornDown && isRunning) {
                    Log.w(TAG, "Display disappeared during playback");
                    if (onConnectionLost != null) onConnectionLost.run();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // stop() ran in between.
            closeQuietly(socket);
            releaseSession(client);
        }
    }

    private boolean claimSession(RTSPClientHandler client) {
        InetAddress address = client.socket.getInetAddress();
        if (sinkAddress != null && !sinkAddress.equals(address)) return false;
        synchronized (clientLock) {
            // A display that lost its connection during negotiation may start over.
            // Once playback has started, the single-use screen capture is already spent.
            if (activeClient != null) {
                boolean sameDisplay = address.equals(activeClient.socket.getInetAddress());
                if (!activeClient.tornDown && (activeClient.playing || !sameDisplay)) return false;
                closeQuietly(activeClient.socket);
                long deadline = System.nanoTime() + REPLACE_TIMEOUT_MS * 1_000_000;
                while (activeClient != null) {
                    long remaining = (deadline - System.nanoTime()) / 1_000_000;
                    if (remaining <= 0) return false;
                    try {
                        clientLock.wait(remaining);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
            }
            if (!isRunning) return false;
            activeClient = client;
            return true;
        }
    }

    private void releaseSession(RTSPClientHandler client) {
        synchronized (clientLock) {
            if (activeClient == client) activeClient = null;
            clientLock.notifyAll();
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException e) {
            Log.w(TAG, "Error closing RTSP connection", e);
        }
    }
    
    public synchronized void stop() {
        isRunning = false;
        try {
            if (serverSocket != null && !serverSocket.isClosed()) {
                serverSocket.close();
            }
        } catch (IOException e) {
            Log.e(TAG, "Error closing server socket", e);
        }
        synchronized (clientLock) {
            if (activeClient != null) closeQuietly(activeClient.socket);
        }
        sessionManager.stopStreaming();
        executorService.shutdown();
    }
    
    private static class RTSPClientHandler implements Runnable {
        private final Socket socket;
        private final WFDSessionManager sessionManager;
        private final Runnable onNoCompatibleVideo;
        private InputStream reader;
        private DataOutputStream writer;
        private int cseq = 0;
        private int pendingCseq;
        private String pendingMethod;
        private boolean optionsResponse;
        private boolean sinkOptions;
        private boolean capabilitiesRequested;
        private int sinkRtpPort;
        private String sessionId;
        private String selectedCea = "00000001";
        private String selectedLevel = "01";
        private String selectedProfile = "01";
        private String selectedAudio = "none";
        private final Object writeLock = new Object();
        private final Set<String> keepaliveRequests = java.util.concurrent.ConcurrentHashMap.newKeySet();
        private java.util.concurrent.ScheduledExecutorService keepalive;
        private volatile boolean tornDown;
        private volatile boolean playing;
        private final long keepaliveIntervalMs;
        private volatile long lastReceivedNanos;
        private volatile boolean answersKeepalives;
        
        public RTSPClientHandler(Socket socket, WFDSessionManager sessionManager, Runnable onNoCompatibleVideo, long keepaliveIntervalMs) {
            this.socket = socket;
            this.sessionManager = sessionManager;
            this.onNoCompatibleVideo = onNoCompatibleVideo;
            this.keepaliveIntervalMs = keepaliveIntervalMs;
        }
        
        @Override
        public void run() {
            try {
                reader = new BufferedInputStream(socket.getInputStream());
                writer = new DataOutputStream(socket.getOutputStream());
                sessionManager.setClientAddress(socket.getInetAddress().getHostAddress());
                sessionManager.setAudioEnabled(false);
                
                // Send initial OPTIONS request to establish WFD support
                sendInitialOptions();
                
                while (!Thread.currentThread().isInterrupted()) {
                    RtspMessage message;
                    try {
                        message = RtspMessage.read(reader);
                    } catch (ProtocolException e) {
                        // The next message boundary is unknown, so the connection cannot continue.
                        sendResponse("400 Bad Request", null, null);
                        throw e;
                    }
                    if (message == null) break;
                    lastReceivedNanos = System.nanoTime();
                    
                    if (message.isResponse()) {
                        Log.i(TAG, "Received RTSP response: " + message.status);
                        handleResponse(message);
                    } else {
                        Log.i(TAG, "RTSP " + message.method);
                        handleRequest(message);
                        if (tornDown) break;
                    }
                }
            } catch (IOException e) {
                Log.e(TAG, "Client handler error", e);
            } finally {
                stopKeepalive();
                sessionManager.stopStreaming();
                try {
                    socket.close();
                } catch (IOException e) {
                    Log.e(TAG, "Error closing client socket", e);
                }
            }
        }
        
        private void sendInitialOptions() throws IOException {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            
            String request = "OPTIONS * RTSP/1.0\r\n" +
                    "CSeq: " + (++cseq) + "\r\n" +
                    "Require: org.wfa.wfd1.0\r\n" +
                    "\r\n";
            
            writer.write(request.getBytes());
            writer.flush();
            pendingCseq = cseq;
            pendingMethod = "OPTIONS";
            Log.d(TAG, "Sent initial OPTIONS request");
        }
        
        private void handleRequest(RtspMessage request) throws IOException {
            String method = request.method;
            String cseqStr = request.headers.get("CSeq");
            
            if ("OPTIONS".equals(method)) {
                handleOptions(request, cseqStr);
            } else if ("GET_PARAMETER".equals(method)) {
                handleGetParameter(request, cseqStr);
            } else if ("SET_PARAMETER".equals(method)) {
                handleSetParameter(request, cseqStr);
            } else if ("SETUP".equals(method)) {
                handleSetup(request, cseqStr);
            } else if ("PLAY".equals(method)) {
                handlePlay(request, cseqStr);
            } else if ("PAUSE".equals(method)) {
                handlePause(request, cseqStr);
            } else if ("TEARDOWN".equals(method)) {
                handleTeardown(request, cseqStr);
            } else {
                sendResponse("501 Not Implemented", cseqStr, null);
            }
        }
        
        private void handleOptions(RtspMessage request, String cseq) throws IOException {
            String publicMethods = "org.wfa.wfd1.0, OPTIONS, GET_PARAMETER, SET_PARAMETER, SETUP, PLAY, PAUSE, TEARDOWN";
            Map<String, String> headers = new HashMap<>();
            headers.put("Public", publicMethods);
            sendResponse("200 OK", cseq, headers);
            sinkOptions = true;
            maybeRequestCapabilities();
        }

        private void maybeRequestCapabilities() throws IOException {
            if (!optionsResponse || !sinkOptions || capabilitiesRequested) return;
            capabilitiesRequested = true;
            sendParameterRequest("GET_PARAMETER", "wfd_video_formats\r\nwfd_audio_codecs\r\n"
                    + "wfd_client_rtp_ports\r\nwfd_content_protection\r\n");
        }

        private void sendParameterRequest(String method, String body) throws IOException {
            synchronized (writeLock) {
            pendingCseq = ++cseq;
            pendingMethod = method;
            String wireMethod = "TRIGGER_SETUP".equals(method) ? "SET_PARAMETER" : method;
            String request = wireMethod + " rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: " + cseq
                    + "\r\nContent-Type: text/parameters\r\nContent-Length: "
                    + body.getBytes(java.nio.charset.StandardCharsets.US_ASCII).length + "\r\n\r\n" + body;
            writer.write(request.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            writer.flush();
            Log.i(TAG, "Sent " + method + " CSeq=" + cseq);
            }
        }

        private void handleResponse(RtspMessage response) throws IOException {
            String responseCseq = response.headers.get("CSeq");
            if (responseCseq != null && keepaliveRequests.remove(responseCseq)) {
                answersKeepalives = true;
                if (response.status != 200) Log.w(TAG, "RTSP keepalive rejected: " + response.status);
                return;
            }
            if (pendingMethod == null || !Integer.toString(pendingCseq).equals(responseCseq)) {
                Log.w(TAG, "Ignoring unexpected response CSeq=" + responseCseq);
                return;
            }
            if (response.status != 200) throw new IOException("Sink rejected " + pendingMethod + ": " + response.status);
            String method = pendingMethod;
            pendingMethod = null;
            if ("OPTIONS".equals(method)) {
                optionsResponse = true;
                maybeRequestCapabilities();
            } else if ("GET_PARAMETER".equals(method)) {
                if (response.body == null) throw new IOException("Sink did not provide capabilities");
                sessionManager.setParameters(response.body);
                java.util.regex.Matcher audio = java.util.regex.Pattern.compile("(?im)^wfd_audio_codecs:[ \\t]*([^\\r\\n]+)").matcher(response.body);
                if (audio.find()) {
                    Log.i(TAG, "Receiver audio capabilities: " + audio.group(1));
                    java.util.regex.Matcher lpcm = java.util.regex.Pattern.compile("(?i)\\bLPCM\\s+([0-9a-f]{1,8})\\b").matcher(audio.group(1));
                    if (lpcm.find() && (Long.parseLong(lpcm.group(1), 16) & 2) != 0) {
                        selectedAudio = "LPCM 00000002 00";
                        sessionManager.setAudioEnabled(true);
                        Log.i(TAG, "Selected 48 kHz stereo LPCM for playback audio");
                    }
                }
                java.util.regex.Matcher ports = java.util.regex.Pattern.compile("(?im)^wfd_client_rtp_ports:\\s*\\S+\\s+(\\d+)").matcher(response.body);
                if (!ports.find()) throw new IOException("Sink did not provide RTP port");
                sinkRtpPort = RtspMessage.parseNumber(ports.group(1), 65534);
                if (sinkRtpPort < 1) throw new IOException("Invalid sink RTP port " + ports.group(1));
                java.util.regex.Matcher video = java.util.regex.Pattern.compile("(?im)^wfd_video_formats:[ \\t]*([^\\r\\n]+)").matcher(response.body);
                if (!video.find()) throw new IOException("Sink did not provide video formats");
                Log.i(TAG, "Receiver video capabilities: " + video.group(1) + "; RTP port=" + sinkRtpPort);
                VideoNegotiator.Selection selection;
                try {
                    selection = sessionManager.selectVideoFormat(video.group(1));
                } catch (IOException e) {
                    if (onNoCompatibleVideo != null) onNoCompatibleVideo.run();
                    throw e;
                }
                selectedCea = VideoNegotiator.hex(1 << selection.ceaBit, 8);
                selectedLevel = VideoNegotiator.hex(selection.wfdLevel, 2);
                selectedProfile = VideoNegotiator.hex(selection.wfdProfile, 2);
                sendSetParameter();
            } else if ("SET_PARAMETER".equals(method)) {
                sendTriggerSetup();
            }
        }
        
        private void handleGetParameter(RtspMessage request, String cseq) throws IOException {
            if (request.body != null) {
                String responseBody = sessionManager.getParameters(request.body);
                Map<String, String> headers = new HashMap<>();
                headers.put("Content-Type", "text/parameters");
                sendResponse("200 OK", cseq, headers, responseBody);
            } else {
                sendResponse("200 OK", cseq, null);
            }
        }
        
        private void sendSetParameter() throws IOException {
            String localIp = socket.getLocalAddress().getHostAddress();
            String presentationUrl = "rtsp://" + localIp + ":" + RTSP_PORT + "/wfd1.0/streamid=0";
            
            String body = "wfd_video_formats: 00 00 " + selectedProfile + " " + selectedLevel + " " + selectedCea + " 00000000 00000000 00 0000 0000 00 none none\r\n" +
                    "wfd_audio_codecs: " + selectedAudio + "\r\n" +
                    "wfd_presentation_URL: " + presentationUrl + " none\r\n" +
                    "wfd_client_rtp_ports: RTP/AVP/UDP;unicast " + sinkRtpPort + " 0 mode=play\r\n";
            
            sendParameterRequest("SET_PARAMETER", body);
        }
        
        private void handleSetParameter(RtspMessage request, String cseq) throws IOException {
            if (request.body != null) {
                sessionManager.setParameters(request.body);
                if (IDR_REQUEST.matcher(request.body).find()) {
                    Log.i(TAG, "Receiver requested a key frame");
                    sessionManager.requestKeyFrame();
                }
            }
            sendResponse("200 OK", cseq, null);
        }
        
        private void sendTriggerSetup() throws IOException {
            String body = "wfd_trigger_method: SETUP\r\n";
            
            sendParameterRequest("TRIGGER_SETUP", body);
            Log.d(TAG, "Sent TRIGGER SETUP request");
        }
        
        private void handleSetup(RtspMessage request, String cseq) throws IOException {
            String transport = request.headers.get("Transport");
            java.util.regex.Matcher match = java.util.regex.Pattern.compile("client_port=(\\d+)(?:-(\\d+))?", java.util.regex.Pattern.CASE_INSENSITIVE)
                    .matcher(transport == null ? "" : transport);
            if (!match.find() || RtspMessage.parseNumber(match.group(1), 65534) != sinkRtpPort) {
                sendResponse("461 Unsupported Transport", cseq, null);
                return;
            }
            try {
                sessionManager.prepareTransport();
            } catch (IOException e) {
                Log.e(TAG, "Cannot bind RTP transport", e);
                sendResponse("453 Not Enough Bandwidth", cseq, null);
                return;
            }
            sessionId = Long.toString(new java.security.SecureRandom().nextInt(Integer.MAX_VALUE - 1) + 1L);
            Map<String, String> headers = new HashMap<>();
            headers.put("Session", sessionId + ";timeout=" + SESSION_TIMEOUT_SECONDS);
            String clientPorts = match.group(1) + (match.group(2) == null ? "" : "-" + match.group(2));
            headers.put("Transport", "RTP/AVP/UDP;unicast;client_port=" + clientPorts + ";server_port=5000-5001");
            sendResponse("200 OK", cseq, headers);
        }
        
        private void handlePlay(RtspMessage request, String cseq) throws IOException {
            String requestedSession = request.headers.get("Session");
            Map<String, String> headers = new HashMap<>();
            if (requestedSession != null) {
                headers.put("Session", requestedSession);
            }
            if (sessionId == null || !sessionId.equals(sessionIdOnly(requestedSession))) {
                sendResponse("454 Session Not Found", cseq, null);
            } else if (!sessionManager.startStreaming()) {
                sendResponse("503 Service Unavailable", cseq, null);
            } else {
                playing = true;
                sendResponse("200 OK", cseq, headers);
                sessionManager.notifyPlaybackStarted();
                startKeepalive();
            }
        }

        private void startKeepalive() {
            if (keepalive != null) return;
            keepalive = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
            keepalive.scheduleAtFixedRate(() -> {
                long silentMs = (System.nanoTime() - lastReceivedNanos) / 1_000_000;
                // Tolerate displays that never answer keepalives at all.
                if (answersKeepalives && silentMs >= MISSED_KEEPALIVES * keepaliveIntervalMs) {
                    Log.w(TAG, "No answer from the display for " + silentMs + " ms");
                    closeQuietly(socket);
                    return;
                }
                try {
                    synchronized (writeLock) {
                        int sequence = ++cseq;
                        keepaliveRequests.add(Integer.toString(sequence));
                        String request = "GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: "
                                + sequence + "\r\nSession: " + sessionId + "\r\nContent-Length: 0\r\n\r\n";
                        writer.write(request.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                        writer.flush();
                    }
                } catch (IOException e) {
                    Log.w(TAG, "RTSP keepalive failed", e);
                    try { socket.close(); } catch (IOException ignored) { }
                }
            }, keepaliveIntervalMs, keepaliveIntervalMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        }

        private void stopKeepalive() {
            if (keepalive != null) { keepalive.shutdownNow(); keepalive = null; }
            keepaliveRequests.clear();
        }

        private String sessionIdOnly(String value) { return value == null ? null : value.split(";", 2)[0].trim(); }
        
        private void handlePause(RtspMessage request, String cseq) throws IOException {
            // The session stays alive while paused, so the keepalive keeps running.
            String sessionId = request.headers.get("Session");
            Map<String, String> headers = new HashMap<>();
            if (sessionId != null) {
                headers.put("Session", sessionId);
            }
            sendResponse("200 OK", cseq, headers);
            
            sessionManager.pauseStreaming();
        }
        
        private void handleTeardown(RtspMessage request, String cseq) throws IOException {
            tornDown = true;
            stopKeepalive();
            sendResponse("200 OK", cseq, null);
            sessionManager.stopStreaming();
        }
        
        private void sendResponse(String status, String cseq, Map<String, String> headers) throws IOException {
            sendResponse(status, cseq, headers, null);
        }
        
        private void sendResponse(String status, String cseq, Map<String, String> headers, String body) throws IOException {
            StringBuilder response = new StringBuilder();
            response.append("RTSP/1.0 ").append(status).append("\r\n");
            if (cseq != null) response.append("CSeq: ").append(cseq).append("\r\n");
            
            if (headers != null) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    response.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
                }
            }
            
            if (body != null) {
                response.append("Content-Length: ").append(body.length()).append("\r\n");
                response.append("\r\n");
                response.append(body);
            } else {
                response.append("\r\n");
            }
            
            synchronized (writeLock) {
                writer.write(response.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                writer.flush();
            }
            Log.d(TAG, "Sent response: " + status);
        }
    }
}
