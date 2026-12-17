package tv.puregrid.launcher.remote;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import tv.puregrid.launcher.R;

/**
 * Settings → Phone remote: the pairing QR code, the address for typing, the trusted phones and
 * the prompt that asks the owner to allow a phone. It follows the home screen's language like
 * Launcher settings do (black, the glow, pills that turn white under focus).
 *
 * The screen owns nothing: the server lives in {@link RemoteControlService} and keeps running
 * when this screen closes. The screen only shows its state and answers its questions — pairing
 * is confirmed here, with the remote, by the person in front of the TV, never by the phone.
 */
public final class RemoteSettingsActivity extends Activity implements RemoteControlService.Listener {
    private static final String PREF_ACCENT = "accent_color";
    /** Encoded at a fixed size: the image view scales it down to fit any TV density. */
    private static final int QR_PIXELS = 640;

    private final Handler handler = new Handler(Looper.getMainLooper());
    /** Refreshes the QR code's one-time token before it runs out. */
    private final Runnable rotateToken = this::rotateToken;

    private ScrollView scroll;
    private ImageView qr;
    private TextView qrOff;
    private TextView qrMode;
    private TextView address;
    private TextView hostName;
    private TextView status;
    private LinearLayout deviceRows;
    private TextView noDevices;
    private LinearLayout prompt;
    private TextView promptBody;
    private TextView enabledChoice;
    private TextView imeChoice;
    private TextView imeHint;
    /** The pairing request the prompt shows; null when no prompt is up. */
    private String shownPending;
    /** The phone whose row was pressed once: the second press revokes it. */
    private String armedDevice;
    /** What the device rows were built from, so focus is not moved while nothing changed. */
    private String deviceSignature = "";
    /** The owner may switch the QR to the numeric IP when a phone cannot resolve the name. */
    private boolean qrUseIp;
    private String qrText;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        // A launcher sub-screen: MainActivity released KEEP_SCREEN_ON in its onPause.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_remote);
        scroll = findViewById(R.id.remoteScroll);
        qr = findViewById(R.id.remoteQr);
        qrOff = findViewById(R.id.remoteQrOff);
        qrMode = findViewById(R.id.remoteQrMode);
        qrMode.setOnClickListener(v -> {
            qrUseIp = !qrUseIp;
            qrText = null;
            refresh();
        });
        address = findViewById(R.id.remoteAddress);
        hostName = findViewById(R.id.remoteHostName);
        status = findViewById(R.id.remoteStatus);
        deviceRows = findViewById(R.id.remoteDevices);
        noDevices = findViewById(R.id.remoteNoDevices);
        prompt = findViewById(R.id.remotePrompt);
        promptBody = findViewById(R.id.remotePromptBody);
        enabledChoice = findViewById(R.id.remoteEnabledChoice);
        imeChoice = findViewById(R.id.remoteImeChoice);
        imeHint = findViewById(R.id.remoteImeHint);
        attachSmoothScroll(findViewById(R.id.remoteContent));

        SharedPreferencesHolder holder = new SharedPreferencesHolder(this);
        int accent = holder.accent();
        findViewById(R.id.remoteGlow).setBackground(screenGlow(accent == 0 ? 0xFF6E8BB8 : accent));

        findViewById(R.id.doneButton).setOnClickListener(v -> finish());
        findViewById(R.id.remoteAllow).setOnClickListener(v -> answer(true));
        findViewById(R.id.remoteDeny).setOnClickListener(v -> answer(false));
        enabledChoice.setOnClickListener(v -> {
            boolean on = !holder.enabled();
            if (on && Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                // The foreground service runs either way, but its notification is how Android 13+
                // tells the owner that the TV is listening.
                requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 7);
            }
            RemoteControlService.setEnabled(this, on);
            if (!on) {
                shownPending = null;
                prompt.setVisibility(View.GONE);
            }
            refresh();
        });
        imeChoice.setOnClickListener(v -> toggleIme());

        // Opening this screen is how the owner asks for the QR code: the remote starts here.
        if (!holder.enabled()) RemoteControlService.setEnabled(this, true);
        RemoteControlService.ensureStarted(this);
        refresh();
        findViewById(R.id.doneButton).requestFocus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        RemoteCommandController.get().attach(this);
        RemoteControlService.setListener(this);
        // Returning from the TV's keyboard settings may have changed the system IME.
        RemoteIme.sync(this, RemoteControlService.trustedClients() > 0);
        refresh();
        handler.postDelayed(rotateToken, RemotePairingManager.TOKEN_ROTATE_MS);
    }

    @Override
    protected void onPause() {
        RemoteCommandController.get().detach(this);
        RemoteControlService.setListener(null);
        handler.removeCallbacks(rotateToken);
        super.onPause();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            finish();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ---- what the server tells the screen --------------------------------------------------------

    @Override
    public void serverChanged() {
        refresh();
    }

    @Override
    public void pairingRequested(RemotePairingManager.Pending pending) {
        if (isDestroyed() || shownPending != null) return;   // one prompt at a time
        showPrompt(pending);
    }

    @Override
    public void pairingResolved(String pendingId, boolean approved) {
        if (shownPending != null && shownPending.equals(pendingId)) {
            shownPending = null;
            prompt.setVisibility(View.GONE);
            RemoteControlServer server = RemoteControlService.server();
            List<RemotePairingManager.Pending> open = server == null ? null : server.pendingPairings();
            if (open != null && !open.isEmpty()) showPrompt(open.get(0));
            else findViewById(R.id.doneButton).requestFocus();
        }
        // Approval replaces the token behind the QR code: draw the new code.
        qrText = null;
        refresh();
    }

    @Override
    public void clientsChanged(int trusted) {
        if (trusted > 1) {
            Toast.makeText(this, R.string.remote_multiple_phones, Toast.LENGTH_LONG).show();
        }
        refresh();
    }

    private void showPrompt(RemotePairingManager.Pending pending) {
        shownPending = pending.id;
        promptBody.setText(getString(R.string.remote_prompt_body,
                pending.name.isEmpty() ? pending.ip : pending.name));
        prompt.setVisibility(View.VISIBLE);
        findViewById(R.id.remoteAllow).requestFocus();
    }

    /** The owner's answer to the prompt: only the person with the remote can give it. */
    private void answer(boolean allow) {
        String id = shownPending;
        RemoteControlServer server = RemoteControlService.server();
        if (id == null || server == null) return;
        if (allow) server.approvePairing(id);
        else server.denyPairing(id, "denied");
    }

    private void rotateToken() {
        RemotePairingManager pairing = RemoteControlService.pairing();
        if (pairing != null) {
            pairing.newToken();
            qrText = null;
            refresh();
        }
        handler.postDelayed(rotateToken, RemotePairingManager.TOKEN_ROTATE_MS);
    }

    // ---- the screen's state ----------------------------------------------------------------------

    /** Redraws everything from the service's state; cheap, so it is called on every change. */
    private void refresh() {
        if (deviceRows == null) return;
        SharedPreferencesHolder holder = new SharedPreferencesHolder(this);
        boolean on = holder.enabled();
        enabledChoice.setText(getString(R.string.remote_enabled_state,
                getString(on ? R.string.on : R.string.off)));
        enabledChoice.setSelected(on);
        refreshIme();

        RemoteControlServer server = RemoteControlService.server();
        if (!on) {
            showQrMessage(getString(R.string.remote_off_hint));
            qrMode.setText(R.string.remote_qr_mode_name);
            address.setText("");
            hostName.setText("");
        } else if (server == null) {
            String error = RemoteControlService.startupError();
            if (error != null && error.contains(String.valueOf(RemoteControlServer.PREFERRED_PORT))) {
                error = getString(R.string.remote_error_port);
            }
            showQrMessage(error != null ? error : getString(R.string.remote_starting));
            qrMode.setText(R.string.remote_qr_mode_name);
            address.setText("");
            hostName.setText("");
        } else {
            List<String> addresses = RemoteNetwork.ipv4Addresses(this);
            if (addresses.isEmpty()) {
                showQrMessage(getString(R.string.remote_no_network));
                address.setText("");
                hostName.setText("");
            } else {
                int port = server.getListeningPort();
                String token = RemoteControlService.pairing() != null
                        ? RemoteControlService.pairing().token() : null;
                // The stable name is the primary address: the saved home-screen shortcut keeps
                // working after DHCP gives the TV a different numeric address. mDNS may be
                // unavailable on a firmware/router; then the numeric address is the QR's fallback.
                String nameUrl = RemoteNetwork.url(RemoteNetwork.localHostName(holder.hostId())
                        + ".local", port);
                String numericUrl = RemoteNetwork.url(addresses.get(0), port);
                boolean stable = RemoteControlService.mdnsRunning();
                String link = stable && !qrUseIp ? nameUrl : numericUrl;
                qrMode.setText(qrUseIp ? R.string.remote_qr_mode_ip : R.string.remote_qr_mode_name);
                String code = token == null ? null : link + "?pair=" + token;
                if (code == null) {
                    showQrMessage(getString(R.string.remote_starting));
                } else {
                    qr.setVisibility(View.VISIBLE);
                    qrOff.setVisibility(View.GONE);
                    if (!code.equals(qrText)) {
                        qrText = code;
                        qr.setImageBitmap(RemoteQr.encode(code, QR_PIXELS));
                    }
                }
                address.setText(getString(R.string.remote_manual) + "\n" + link
                        + "\n" + getString(stable ? R.string.remote_stable_address
                        : R.string.remote_migration_hint));
                hostName.setText(getString(R.string.remote_numeric_address) + "\n" + numericUrl
                        + "\n" + getString(R.string.remote_migration_info));
            }
        }

        int connected = server == null ? 0 : server.trustedCount();
        status.setText(connected == 0 ? getString(R.string.remote_connected_none)
                : connected == 1 ? getString(R.string.remote_connected_one)
                : getString(R.string.remote_connected_many, connected));
        refreshDevices(server);
    }

    private void showQrMessage(String text) {
        qr.setVisibility(View.GONE);
        qrOff.setText(text);
        qrOff.setVisibility(View.VISIBLE);
    }

    /** One row per trusted phone; pressing it twice revokes its access. */
    private void refreshDevices(RemoteControlServer server) {
        RemoteDeviceStore store = RemoteControlService.devices();
        final List<RemoteDeviceStore.Device> list = store == null
                ? Collections.emptyList() : store.list();
        final Set<String> connected = server == null ? Collections.emptySet() : server.trustedIds();

        StringBuilder signature = new StringBuilder();
        for (RemoteDeviceStore.Device d : list) {
            signature.append(d.id).append(connected.contains(d.id) ? '+' : '-').append(';');
        }
        if (!signature.toString().equals(deviceSignature)) {
            deviceSignature = signature.toString();
            deviceRows.removeAllViews();
            for (final RemoteDeviceStore.Device d : list) {
                TextView row = new TextView(this, null, 0, R.style.SettingsRow);
                row.setTag(d.id);
                row.setOnClickListener(v -> {
                    if (d.id.equals(armedDevice)) {
                        armedDevice = null;
                        if (RemoteControlService.revoke(this, d.id)) {
                            Toast.makeText(this, getString(R.string.remote_revoked,
                                    labelOf(d)), Toast.LENGTH_LONG).show();
                        }
                    } else {
                        armedDevice = d.id;
                    }
                    updateDeviceTexts(list, connected);
                });
                row.setOnFocusChangeListener((v, focusedNow) -> {
                    if (!focusedNow && d.id.equals(armedDevice)) {
                        armedDevice = null;   // leaving the row un-arms it
                        updateDeviceTexts(list, connected);
                    }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (deviceRows.getChildCount() > 0) lp.topMargin = dp(10);
                deviceRows.addView(row, lp);
            }
            noDevices.setVisibility(list.isEmpty() ? View.VISIBLE : View.GONE);
        }
        updateDeviceTexts(list, connected);
    }

    /** Updates the labels in place: rebuilding the rows would yank the focus from the remote. */
    private void updateDeviceTexts(List<RemoteDeviceStore.Device> list, Set<String> connected) {
        DateFormat format = DateFormat.getDateInstance(DateFormat.MEDIUM, Locale.getDefault());
        for (RemoteDeviceStore.Device d : list) {
            TextView row = findRow(d.id);
            if (row == null) continue;
            StringBuilder text = new StringBuilder(labelOf(d));
            text.append(" · ").append(getString(R.string.remote_device_added,
                    format.format(new Date(d.createdAt))));
            if (connected.contains(d.id)) {
                text.append(" · ").append(getString(R.string.remote_device_connected));
            }
            if (d.id.equals(armedDevice)) {
                text.append('\n').append(getString(R.string.remote_revoke));
            }
            if (!TextUtils.equals(row.getText(), text)) row.setText(text);
        }
    }

    private TextView findRow(String id) {
        for (int i = 0; i < deviceRows.getChildCount(); i++) {
            View child = deviceRows.getChildAt(i);
            if (id.equals(child.getTag())) return (TextView) child;
        }
        return null;
    }

    private String labelOf(RemoteDeviceStore.Device device) {
        return device.name.isEmpty() ? device.id.substring(0, 8) : device.name;
    }

    private void refreshIme() {
        boolean wanted = RemotePrefs.imeWanted(this);
        boolean known = RemoteIme.knownToSystem(this);
        imeChoice.setText(getString(R.string.remote_ime_state,
                getString(wanted && known ? R.string.on : R.string.off)));
        imeChoice.setSelected(wanted && known);
        imeHint.setText(wanted && !known
                ? getString(R.string.remote_ime_manual_hint, getString(R.string.remote_ime_label))
                : getString(R.string.remote_ime_hint));
    }

    /** Turns the remote keyboard on: through the system setting when the install script allows
     *  it, otherwise by sending the owner to the TV's own keyboard settings. */
    private void toggleIme() {
        boolean wanted = !RemotePrefs.imeWanted(this);
        RemoteIme.setWanted(this, wanted);
        RemoteIme.sync(this, RemoteControlService.trustedClients() > 0);
        if (wanted && !RemoteIme.knownToSystem(this) && !RemoteIme.setKnownToSystem(this, true)) {
            // The TV keeps its settings to itself: the owner enables the keyboard there.
            try {
                startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS));
            } catch (RuntimeException e) {
                Toast.makeText(this, R.string.not_available, Toast.LENGTH_LONG).show();
            }
        }
        refresh();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        // Whether or not the owner granted notifications, the service state is unchanged; the
        // screen only needs to repaint the status after the system dialog closes.
        refresh();
    }

    /** One soft radial wash in the top-left corner, like the home screen's ambient glow. */
    private GradientDrawable screenGlow(int color) {
        GradientDrawable glow = new GradientDrawable();
        glow.setShape(GradientDrawable.RECTANGLE);
        glow.setGradientType(GradientDrawable.RADIAL_GRADIENT);
        glow.setGradientCenter(0.18f, 0.04f);
        glow.setGradientRadius(getResources().getDisplayMetrics().widthPixels * 0.9f);
        int rgb = color & 0x00FFFFFF;
        glow.setColors(new int[]{rgb | 0x66000000, rgb | 0x1A000000, 0x00000000});
        return glow;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    /** Keeps the focused control in view with a smooth scroll instead of jumping at the page edge. */
    private void attachSmoothScroll(View root) {
        if (root == null) return;
        if (root.isFocusable()) {
            root.setOnFocusChangeListener((v, focused) -> {
                if (focused) {
                    Rect rect = new Rect();
                    v.getDrawingRect(rect);
                    scroll.requestChildRectangleOnScreen(v, rect, false);
                }
            });
        }
        if (root instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) attachSmoothScroll(group.getChildAt(i));
        }
    }

    /** Reads the two settings this screen shows without passing preferences through every method. */
    private static final class SharedPreferencesHolder {
        private final android.content.SharedPreferences prefs;

        SharedPreferencesHolder(Activity activity) {
            prefs = activity.getSharedPreferences(RemotePrefs.PREFS, MODE_PRIVATE);
        }

        boolean enabled() {
            return prefs.getBoolean(RemotePrefs.KEY_ENABLED, false);
        }

        int accent() {
            return prefs.getInt(PREF_ACCENT, 0);
        }

        String hostId() {
            return prefs.getString(RemotePrefs.KEY_HOST_ID, "");
        }
    }
}
