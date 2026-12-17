package tv.puregrid.launcher.remote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.security.SecureRandom;
import java.util.List;

import tv.puregrid.launcher.R;

/**
 * Keeps the remote server alive while the owner has the phone remote on. A foreground service is
 * the standing Android 14 gives a long-lived network listener; START_STICKY is only a best-effort
 * request to recreate the service after the system kills the process, never a guarantee.
 *
 * The service is started while a launcher screen is in the foreground (Settings → Phone remote or
 * MainActivity.onResume), where the foreground-service start is allowed. If a firmware refuses or
 * the notification permission is missing, the server still starts — it simply runs without the
 * extra foreground standing, which is visible in logcat instead of a silent failure.
 *
 * Nothing polls here: the server is a listening socket, its timer only checks dead connections,
 * and a network callback refreshes the mDNS answer when the TV's address changes.
 */
public class RemoteControlService extends Service {
    static final String TAG = "PureGridRemote";
    /** The settings file of the trusted phones; separate from the launcher's own choices. */
    static final String DEVICE_PREFS = "remote_devices";
    private static final String CHANNEL_ID = "puregrid_remote";
    private static final int NOTIFICATION_ID = 2718;

    interface Listener {
        void serverChanged();

        void pairingRequested(RemotePairingManager.Pending pending);

        void pairingResolved(String pendingId, boolean approved);

        void clientsChanged(int trusted);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile RemoteControlServer server;
    private static volatile RemoteDeviceStore devices;
    private static volatile RemotePairingManager pairing;
    private static WeakReference<Listener> listener = new WeakReference<>(null);
    private static volatile int trustedClients;
    private static volatile RemoteMdnsResponder mdns;
    /** Set while the server is being opened, so a second start request waits instead of racing. */
    private static volatile boolean starting;
    /** Why the server could not start; shown on the TV screen instead of a silent fallback. */
    private static volatile String startupError;
    /** Incremented on every stop: an in-flight start from the previous generation is discarded. */
    private static volatile int generation;
    private ConnectivityManager networkManager;
    private ConnectivityManager.NetworkCallback networkCallback;

    /** The running server, or null while the remote is off or still starting. */
    static RemoteControlServer server() {
        return server;
    }

    static RemoteDeviceStore devices() {
        return devices;
    }

    static RemotePairingManager pairing() {
        return pairing;
    }

    static boolean running() {
        return server != null;
    }

    static int trustedClients() {
        return trustedClients;
    }

    /** The current start-up problem ("port 8765 is unavailable …"), or null. */
    static String startupError() {
        return startupError;
    }

    /** True when the TV is currently answering puregrid-xxxx.local queries. */
    static boolean mdnsRunning() {
        RemoteMdnsResponder responder = mdns;
        return responder != null && responder.isRunning();
    }

    static void setListener(Listener l) {
        listener = new WeakReference<>(l);
    }

    /** Starts the service when the owner has the remote on; safe to call from any screen. */
    public static void ensureStarted(Context ctx) {
        if (!RemotePrefs.enabled(ctx) || running() || starting) return;
        try {
            // A foreground service may only be started while the app is in the foreground;
            // MainActivity calls this from onResume, and the settings screen from onCreate.
            ctx.startForegroundService(new Intent(ctx, RemoteControlService.class));
        } catch (RuntimeException e) {
            Log.w(TAG, "service start refused: " + e);
        }
    }

    /** The owner turned the remote on or off. */
    static void setEnabled(Context ctx, boolean enabled) {
        generation++;
        ctx.getSharedPreferences(RemotePrefs.PREFS, MODE_PRIVATE).edit()
                .putBoolean(RemotePrefs.KEY_ENABLED, enabled).apply();
        if (enabled) {
            ensureStarted(ctx);
        } else {
            // Restoring the owner's keyboard does not wait for the service to be destroyed: the
            // switch is off from this instant, even if the system delays onDestroy.
            RemoteIme.restoreDefault(ctx);
            ctx.stopService(new Intent(ctx, RemoteControlService.class));
        }
    }

    /** Forgets one phone: its secret stops working and its connection, if any, is closed. */
    static boolean revoke(Context ctx, String deviceId) {
        RemoteDeviceStore store = devices;
        RemoteControlServer s = server;
        boolean removed = store != null && store.revoke(deviceId);
        if (removed && s != null) s.kick(deviceId);
        return removed;
    }

    /** Tells the phones which text field has the focus (null: none); no server, nothing to tell. */
    static void publishTextState(RemoteTextState state) {
        publishTextState(state, false);
    }

    /** The same field changed its state or text ({@code TEXT_INPUT_UPDATED} on the wire). */
    static void publishTextState(RemoteTextState state, boolean updated) {
        RemoteControlServer s = server;
        if (s != null) s.publishTextState(state, updated);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        RemoteCommandController.get().init(this);
        registerNetwork();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!RemotePrefs.enabled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!startForegroundSafe()) {
            // Android refused the connectedDevice foreground service: do not pretend the server
            // has the standing of one. Give the owner a clear error and stop.
            startupError = getString(R.string.remote_error_foreground);
            MAIN.post(() -> call(RemoteControlService.Listener::serverChanged));
            stopSelf();
            return START_NOT_STICKY;
        }
        if (server == null && !starting) startServer();
        // Secondary only: a foreground service is what keeps the listener alive; START_STICKY
        // may recreate it after a kill but is not a guarantee on every TV firmware.
        return START_STICKY;
    }

    /** Android 14 requires a type and its permission for a long-lived connected-device service. */
    private boolean startForegroundSafe() {
        try {
            NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null) {
                NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                        getString(R.string.remote_channel_name), NotificationManager.IMPORTANCE_LOW);
                channel.setDescription(getString(R.string.remote_channel_description));
                manager.createNotificationChannel(channel);
            }
            Notification notification = new Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(R.mipmap.ic_launcher)
                    .setContentTitle(getString(R.string.remote_notification_title))
                    .setContentText(getString(R.string.remote_notification_text))
                    .setOngoing(true)
                    .setCategory(Notification.CATEGORY_SERVICE)
                    .setPriority(Notification.PRIORITY_LOW)
                    .build();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            return true;
        } catch (RuntimeException | LinkageError e) {
            Log.w(TAG, "foreground service refused: " + e);
            return false;
        }
    }

    private void startServer() {
        final Context app = getApplicationContext();
        final int myGeneration = generation;
        starting = true;
        new Thread(() -> {
            RemoteControlServer started = null;
            try {
                SharedPreferences prefs = getSharedPreferences(DEVICE_PREFS, MODE_PRIVATE);
                RemoteDeviceStore store = new RemoteDeviceStore(new RemoteDeviceStore.Storage() {
                    @Override
                    public String load() {
                        return prefs.getString("devices", null);
                    }

                    @Override
                    public void save(String json) {
                        prefs.edit().putString("devices", json).apply();
                    }
                }, new SecureRandom());
                RemotePairingManager manager = new RemotePairingManager(new SecureRandom(),
                        System::currentTimeMillis, new RemoteFailureLimiter());
                manager.newToken();
                String host = RemoteNetwork.localHostName(RemoteNetwork.hostId(app)) + ".local";
                started = RemoteControlServer.start(
                        RemoteNetwork.tvName(app), host,
                        path -> loadAsset(app, path),
                        RemoteCommandController.get(),
                        new RemoteControlServer.Events() {
                            @Override
                            public void pairingRequested(RemotePairingManager.Pending pending) {
                                MAIN.post(() -> {
                                    Listener l = listener.get();
                                    if (l != null) l.pairingRequested(pending);
                                    else {
                                        RemoteControlServer s = server;
                                        if (s != null) s.denyPairing(pending.id, "no_screen");
                                    }
                                });
                            }

                            @Override
                            public void pairingResolved(String pendingId, boolean approved) {
                                MAIN.post(() -> call(l -> l.pairingResolved(pendingId, approved)));
                            }

                            @Override
                            public void clientsChanged(int trusted) {
                                trustedClients = trusted;
                                MAIN.post(() -> {
                                    call(l -> l.clientsChanged(trusted));
                                    RemoteIme.sync(app, trusted > 0);
                                });
                            }

                            @Override
                            public void qrChanged() {
                                MAIN.post(() -> call(RemoteControlService.Listener::serverChanged));
                            }

                            @Override
                            public void log(String line) {
                                Log.i(TAG, line);
                            }
                        },
                        store, manager);
                // A stop arrived while the socket was being opened: do not publish a server that
                // the owner already turned off, or one from an older generation.
                if (myGeneration != generation || !RemotePrefs.enabled(app)) {
                    started.stopAll();
                    started = null;
                    return;
                }
                devices = store;
                pairing = manager;
                server = started;
                startupError = null;
                startMdns(app, started.getListeningPort());
                Log.i(TAG, "listening on port " + started.getListeningPort()
                        + " at " + RemoteNetwork.ipv4Addresses(app));
            } catch (Exception | OutOfMemoryError e) {
                Log.e(TAG, "remote server did not start", e);
                startupError = e.getMessage() == null ? "server failed to start" : e.getMessage();
                if (started != null) started.stopAll();
            } finally {
                starting = false;
            }
            MAIN.post(() -> call(RemoteControlService.Listener::serverChanged));
        }, "puregrid-remote-start").start();
    }

    /** The remote page, kept in the APK under assets/remote. */
    private static byte[] loadAsset(Context app, String path) {
        try (InputStream in = app.getAssets().open("remote/" + path)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) > 0 && out.size() < 512 * 1024) out.write(buf, 0, n);
            return out.toByteArray();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Answers puregrid-xxxx.local on the local network, using the current TV address. */
    private void startMdns(Context app, int port) {
        try {
            List<String> addresses = RemoteNetwork.ipv4Addresses(app);
            RemoteMdnsResponder responder = mdns;
            if (addresses.isEmpty()) return;
            if (responder == null || !responder.isRunning()) {
                responder = new RemoteMdnsResponder(
                        RemoteNetwork.localHostName(RemoteNetwork.hostId(app)) + ".local", addresses);
                if (!responder.start(app)) return;
                mdns = responder;
                Log.i(TAG, "answering as " + responder.hostName);
            } else {
                responder.updateAddresses(addresses);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "local network name unavailable: " + e);
        }
    }

    /** The TV moved to another network or got a new DHCP address: refresh the mDNS answer and UI. */
    private void refreshNetwork() {
        RemoteControlServer s = server;
        if (s == null) return;
        List<String> addresses = RemoteNetwork.ipv4Addresses(getApplicationContext());
        RemoteMdnsResponder responder = mdns;
        if (addresses.isEmpty()) {
            // No network at all: drop stale answers instead of advertising an old address.
            if (responder != null) {
                responder.updateAddresses(java.util.Collections.emptyList());
                responder.stop();
                mdns = null;
            }
        } else {
            startMdns(getApplicationContext(), s.getListeningPort());
        }
        MAIN.post(() -> call(RemoteControlService.Listener::serverChanged));
    }

    /** Network changes are events, not a polling loop: no work while nothing changes. */
    private void registerNetwork() {
        networkManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (networkManager == null) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                MAIN.post(RemoteControlService.this::refreshNetwork);
            }

            @Override
            public void onLost(Network network) {
                MAIN.post(RemoteControlService.this::refreshNetwork);
            }

            @Override
            public void onLinkPropertiesChanged(Network network, android.net.LinkProperties properties) {
                MAIN.post(RemoteControlService.this::refreshNetwork);
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                MAIN.post(RemoteControlService.this::refreshNetwork);
            }
        };
        try {
            networkManager.registerDefaultNetworkCallback(networkCallback, MAIN);
        } catch (RuntimeException e) {
            Log.w(TAG, "network callback not registered: " + e);
            networkCallback = null;
        }
    }

    private static void call(java.util.function.Consumer<Listener> what) {
        Listener l = listener.get();
        if (l != null) what.accept(l);
    }

    @Override
    public void onDestroy() {
        generation++;
        if (networkManager != null && networkCallback != null) {
            try {
                networkManager.unregisterNetworkCallback(networkCallback);
            } catch (RuntimeException ignored) {
                // The process is going away; the callback dies with it.
            }
        }
        RemoteMdnsResponder responder = mdns;
        mdns = null;
        if (responder != null) responder.stop();
        starting = false;
        RemoteControlServer s = server;
        server = null;
        devices = null;
        pairing = null;
        trustedClients = 0;
        if (s != null) s.stopAll();
        // The owner's keyboard comes back even if the remote is switched off while a phone is connected.
        RemoteIme.restoreDefault(getApplicationContext());
        startupError = null;
        MAIN.post(() -> call(RemoteControlService.Listener::serverChanged));
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }
}
