package io.github.bluecartooncat.mirra;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.IBinder;
import android.os.Handler;

/** Owns the P2P listener independently of the activity lifecycle. */
public class CastingService extends Service {
    static final String ACTION_STATUS = "io.github.bluecartooncat.mirra.CAST_STATUS";
    private static volatile CastingService instance;
    private static volatile boolean sessionActive;
    private static volatile String currentTitle;
    private static volatile String currentDetail;
    private WifiP2pManager manager;
    private WifiP2pManager.Channel channel;
    private RTSPServer server;
    private boolean groupWasFormed;
    private boolean stopping;
    private boolean resetting;
    private boolean leaveGroupAlone;
    private boolean resolvingInterface;
    private final Handler handler = new Handler(android.os.Looper.getMainLooper());
    private final Runnable resetTimeout = () -> stopInternal(getString(R.string.connection_failed), getString(R.string.connection_reset_failed));
    private final Runnable connectionTimeout = () -> stopInternal(getString(R.string.connection_failed), getString(R.string.connection_timeout));
    private final Runnable playbackTimeout = () -> stopInternal(getString(R.string.connection_failed), getString(R.string.connection_playback_timeout));
    private String deviceName;
    private String deviceAddress;
    private boolean captureAudio;
    private boolean externalDisplay;
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { inspectConnection(); }
    };

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        NotificationManager notifications = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        notifications.createNotificationChannel(new NotificationChannel("casting", getString(R.string.notification_cast_channel), NotificationManager.IMPORTANCE_LOW));
        Notification notification = new Notification.Builder(this, "casting")
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentTitle(getString(R.string.notification_cast_title))
                .setContentText(getString(R.string.notification_cast_description))
                .setOngoing(true).build();
        startForeground(2, notification);
        manager = (WifiP2pManager) getSystemService(WIFI_P2P_SERVICE);
        if (manager == null) { Log.e("CastingService", "Wi-Fi Direct unavailable"); stopSelf(); return; }
        channel = manager.initialize(this, getMainLooper(), () -> Log.e("CastingService", "P2P channel disconnected"));
        IntentFilter filter = new IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
        else registerReceiver(receiver, filter);
    }

    private void inspectConnection() {
        if (channel == null || !sessionActive || stopping || resetting) return;
        try {
            manager.requestConnectionInfo(channel, info -> {
                if (!sessionActive || stopping || resetting) return;
                Log.i("CastingService", "groupFormed=" + info.groupFormed + " groupOwner=" + info.isGroupOwner
                        + " ownerAddress=" + info.groupOwnerAddress);
                if (info.groupFormed && server == null) {
                    if (resolvingInterface) return;
                    if (!groupWasFormed) {
                        groupWasFormed = true;
                        handler.removeCallbacks(connectionTimeout);
                        handler.postDelayed(playbackTimeout, 30000);
                    }
                    resolveP2pAddress(info);
                } else if (!info.groupFormed && groupWasFormed) {
                    stopInternal(getString(R.string.casting_ended), getString(R.string.display_disconnected));
                }
            });
        } catch (SecurityException e) {
            Log.w("CastingService", "Wi-Fi Direct permission required; retry after granting it", e);
        }
    }

    private void resolveP2pAddress(WifiP2pInfo info) {
        if (resolvingInterface || !sessionActive || stopping || server != null) return;
        resolvingInterface = true;
        try {
            manager.requestGroupInfo(channel, group -> {
                resolvingInterface = false;
                if (!sessionActive || stopping || server != null) return;
                String interfaceName = group == null ? null : group.getInterface();
                java.net.InetAddress address = null;
                try {
                    java.net.NetworkInterface network = interfaceName == null ? null : java.net.NetworkInterface.getByName(interfaceName);
                    if (network != null) {
                        java.util.Enumeration<java.net.InetAddress> addresses = network.getInetAddresses();
                        while (addresses.hasMoreElements()) {
                            java.net.InetAddress candidate = addresses.nextElement();
                            if (candidate instanceof java.net.Inet4Address && !candidate.isAnyLocalAddress()
                                    && !candidate.isLoopbackAddress()) {
                                address = candidate;
                                break;
                            }
                        }
                    }
                } catch (java.net.SocketException e) {
                    Log.w("CastingService", "Unable to inspect Wi-Fi Direct interface", e);
                }
                if (address == null) {
                    Log.w("CastingService", "Wi-Fi Direct IPv4 address not ready; retrying");
                    handler.postDelayed(this::inspectConnection, 500);
                    return;
                }
                int disabledModes = VideoModePreferences.getDisabled(this);
                boolean forceSinkLevels = VideoModePreferences.forceSinkLevels(this);
                server = new RTSPServer(address, findSinkAddress(info, group), captureAudio, externalDisplay, disabledModes, forceSinkLevels, VideoModePreferences.customMode(this), selection ->
                        handler.post(() -> {
                            if (!sessionActive || stopping) return;
                            handler.removeCallbacks(playbackTimeout);
                            int format = selection.experimental ? R.string.stream_format_experimental : R.string.stream_format;
                            status(getString(R.string.casting), getString(format,
                                    deviceName, selection.width, selection.height, selection.fps), true);
                        }), () -> handler.post(() -> {
                            if (sessionActive && !stopping)
                                stopInternal(getString(R.string.connection_failed), getString(R.string.no_compatible_video));
                        }), () -> handler.post(() -> {
                            if (sessionActive && !stopping)
                                stopInternal(getString(R.string.connection_failed), getString(R.string.connection_bind_failed));
                        }), () -> handler.post(() -> {
                            if (sessionActive && !stopping)
                                stopInternal(getString(R.string.casting_ended), getString(R.string.display_disconnected));
                        }));
                server.start();
                status(getString(R.string.connected), getString(R.string.connected_to, deviceName), true);
            });
        } catch (RuntimeException e) {
            resolvingInterface = false;
            Log.w("CastingService", "Unable to obtain Wi-Fi Direct group", e);
            stopInternal(getString(R.string.connection_failed), getString(R.string.connection_bind_failed));
        }
    }

    /** The display's address is only known in advance when it owns the group. */
    private java.net.InetAddress findSinkAddress(WifiP2pInfo info, android.net.wifi.p2p.WifiP2pGroup group) {
        if (info.isGroupOwner || group.getOwner() == null || deviceAddress == null
                || !deviceAddress.equalsIgnoreCase(group.getOwner().deviceAddress)) return null;
        return info.groupOwnerAddress;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getStringExtra("deviceAddress") == null) { stopSelf(); return START_NOT_STICKY; }
        String address = intent.getStringExtra("deviceAddress");
        deviceAddress = address;
        deviceName = intent.getStringExtra("deviceName");
        captureAudio = intent.getBooleanExtra("captureAudio", false);
        externalDisplay = intent.getBooleanExtra("externalDisplay", false);
        if (deviceName == null) deviceName = getString(R.string.wireless_display);
        sessionActive = true;
        status(getString(R.string.connecting), getString(R.string.connecting_to, deviceName), true);
        if (manager == null || channel == null) {
            stopInternal(getString(R.string.connection_failed), getString(R.string.wifi_direct_unavailable));
            return START_NOT_STICKY;
        }
        android.net.wifi.p2p.WifiP2pConfig config;
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                // The no-argument constructor requests persistent groups by default.
                config = new android.net.wifi.p2p.WifiP2pConfig.Builder()
                        .setDeviceAddress(android.net.MacAddress.fromString(address))
                        .enablePersistentMode(false).build();
            } else {
                // Android 9 has no public API to request a non-persistent group.
                config = new android.net.wifi.p2p.WifiP2pConfig();
                config.deviceAddress = address;
                Log.w("CastingService", "Temporary Wi-Fi Direct groups require Android 10 or newer");
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            Log.w("CastingService", "Invalid Wi-Fi Direct receiver address", e);
            stopInternal(getString(R.string.connection_failed), getString(R.string.display_unavailable_detail));
            return START_NOT_STICKY;
        }
        // Group ownership is independent of Mirra's Miracast source role.
        config.groupOwnerIntent = intent.getIntExtra("groupOwnerIntent", 7) == 15 ? 15 : 7;
        config.wps.setup = android.net.wifi.WpsInfo.PBC;
        Log.i("CastingService", "Preparing Wi-Fi Direct peer=" + address + " group-owner intent="
                + config.groupOwnerIntent + " WPS=PBC external=" + externalDisplay + " audio=" + captureAudio);
        checkExistingGroup(config);
        return START_NOT_STICKY;
    }

    private void checkExistingGroup(android.net.wifi.p2p.WifiP2pConfig config) {
        resetting = true;
        handler.postDelayed(resetTimeout, 8000);
        try {
            manager.requestGroupInfo(channel, group -> {
                if (stopping || !sessionActive || !resetting) return;
                handler.removeCallbacks(resetTimeout);
                resetting = false;
                if (group == null) {
                    connect(config);
                    return;
                }
                boolean matches = group.getOwner() != null && config.deviceAddress.equalsIgnoreCase(group.getOwner().deviceAddress);
                if (!matches) for (android.net.wifi.p2p.WifiP2pDevice client : group.getClientList()) {
                    if (config.deviceAddress.equalsIgnoreCase(client.deviceAddress)) { matches = true; break; }
                }
                if (!matches) {
                    leaveGroupAlone = true;
                    stopInternal(getString(R.string.connection_failed), getString(R.string.connection_other_group));
                    return;
                }
                Log.i("CastingService", "Reusing Wi-Fi Direct group for selected receiver");
                handler.postDelayed(connectionTimeout, 30000);
                inspectConnection();
            });
        } catch (RuntimeException e) {
            Log.w("CastingService", "Unable to check Wi-Fi Direct state", e);
            stopInternal(getString(R.string.connection_failed), getString(R.string.connection_reset_failed));
        }
    }

    private void connect(android.net.wifi.p2p.WifiP2pConfig config) {
        handler.postDelayed(connectionTimeout, 30000);
        try {
            manager.connect(channel, config, new WifiP2pManager.ActionListener() {
                @Override public void onSuccess() { Log.i("CastingService", "P2P connection requested: " + config.deviceAddress); }
                @Override public void onFailure(int reason) {
                    if (stopping || !sessionActive) return;
                    Log.e("CastingService", "P2P connect failed: " + reason);
                    stopInternal(getString(R.string.connection_failed), getString(R.string.connection_failed_reason, reason));
                }
            });
        } catch (RuntimeException e) {
            Log.e("CastingService", "P2P connect error", e);
            stopInternal(getString(R.string.connection_failed), getString(R.string.connection_permissions));
        }
    }

    static boolean isSessionActive() { return sessionActive; }
    static String getCurrentTitle() { return currentTitle; }
    static String getCurrentDetail() { return currentDetail; }

    static void stopSession(Context context) {
        CastingService service = instance;
        if (service != null) service.stopInternal(service.getString(R.string.ready_to_cast), service.getString(R.string.ready_description));
        else context.stopService(new Intent(context, CastingService.class));
    }

    private void status(String title, String detail, boolean active) {
        Log.i("CastingService", "Status: " + title + " — " + detail + " active=" + active);
        currentTitle = title;
        currentDetail = detail;
        sendBroadcast(new Intent(ACTION_STATUS).setPackage(getPackageName())
                .putExtra("title", title).putExtra("detail", detail).putExtra("active", active));
    }

    private void stopInternal(String title, String detail) {
        if (stopping) return;
        stopping = true;
        handler.removeCallbacksAndMessages(null);
        sessionActive = false;
        if (server != null) { server.stop(); server = null; }
        if (manager != null && channel != null && !leaveGroupAlone) {
            try {
                manager.cancelConnect(channel, null);
                manager.removeGroup(channel, null);
            } catch (RuntimeException e) { Log.w("CastingService", "Unable to end P2P group", e); }
        }
        stopService(new Intent(this, ProjectionService.class));
        status(title, detail, false);
        stopSelf();
    }

    @Override public void onDestroy() {
        sessionActive = false;
        instance = null;
        handler.removeCallbacksAndMessages(null);
        if (manager != null) {
            try { unregisterReceiver(receiver); } catch (IllegalArgumentException ignored) { }
        }
        if (server != null) server.stop();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
