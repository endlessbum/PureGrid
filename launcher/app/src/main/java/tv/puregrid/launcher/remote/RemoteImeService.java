package tv.puregrid.launcher.remote;

import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.Looper;
import tv.puregrid.launcher.R;
import android.text.InputType;
import android.view.View;
import android.view.Gravity;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The remote keyboard: an input method with no keys of its own. While it is the active
 * keyboard, the focused text field of any app is served through it — the phone's text goes to
 * the app through the InputConnection, the same way a keyboard's taps do.
 *
 * It shows one bar instead of a keyboard: "type on your phone". The bar is what makes it plain
 * on the TV that typing is expected from the phone and not from the screen keyboard.
 *
 * Opt-in from Settings → Phone remote (docs/phone-remote.md): Android must list it among the enabled
 * input methods, and while a trusted phone is connected it is made the default keyboard
 * ({@link RemoteIme}); the owner's own keyboard comes back when the phone disconnects. The
 * launcher's own search field does not go through this service: it is bridged directly.
 */
public class RemoteImeService extends InputMethodService implements RemoteTextChannel.Target {
    private InputConnection connection;
    private EditorInfo field;
    /** What the composing region in the app's field holds (the phone's box, mirrored). */
    private String composing = "";
    /** One id per field focus; never reused when the keyboard moves to another field. */
    private String sessionId;
    /** Identity of the currently edited field, used when Android restarts input in that field. */
    private String fieldKey;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Runnable endPending;
    private TextView banner;

    @Override
    public void onCreate() {
        super.onCreate();
    }

    @Override
    public View onCreateInputView() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER);
        bar.setBackgroundColor(0xE6101419);
        banner = new TextView(this);
        banner.setGravity(Gravity.CENTER);
        banner.setTextSize(16);
        banner.setTextColor(0xCCFFFFFF);
        banner.setPadding(dp(24), dp(10), dp(24), dp(12));
        banner.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        bar.addView(banner);
        bar.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        showBanner();
        return bar;
    }

    /** The field that just took the focus (main thread; Android calls this on every focus change). */
    @Override
    public void onStartInput(EditorInfo attribute, boolean restarting) {
        super.onStartInput(attribute, restarting);
        connection = getCurrentInputConnection();
        String key = attribute == null ? null : fieldKey(attribute);
        boolean keep = RemoteImeSessionPolicy.keepSession(restarting, fieldKey, key);
        if (endPending != null) {
            // A restart in the same field arrived before the deferred end: keep its draft.
            main.removeCallbacks(endPending);
            endPending = null;
        }
        if (!keep) {
            composing = "";
            sessionId = tv.puregrid.launcher.remote.RemoteTextState.newSessionId();
        }
        field = attribute;
        fieldKey = key;
        if (attribute == null) return;
        if (getPackageName().equals(attribute.packageName)) {
            // The launcher's own screens bridge their fields directly: two targets for one
            // field would answer the same phone.
            RemoteTextChannel.end(this);
            return;
        }
        RemoteTextChannel.start(stateFor(attribute), this);
    }

    private static String fieldKey(EditorInfo info) {
        return info.packageName + ":" + info.fieldId + ":" + info.fieldName + ":"
                + (info.hintText == null ? "" : info.hintText);
    }

    @Override
    public void onFinishInput() {
        connection = null;
        field = null;
        // Android often calls onStartInput(..., restarting=true) right after onFinishInput for
        // the same editor. Defer the end so that restart keeps the session and composing text.
        endPending = () -> {
            RemoteTextChannel.end(this);
            fieldKey = null;
            sessionId = null;
            composing = "";
            endPending = null;
        };
        main.postDelayed(endPending, 250);
        super.onFinishInput();
    }

    /** What the phones are told about the app's field. Its text is never included. */
    private RemoteTextState stateFor(EditorInfo info) {
        int type = info.inputType;
        boolean password = RemoteImeSessionPolicy.isPassword(type);
        boolean numeric = (type & InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_NUMBER;
        boolean multiline = (type & InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0;
        String hint = info.hintText == null ? "" : info.hintText.toString();
        return new RemoteTextState(hint, password, multiline, numeric,
                RemoteCommandController.phoneAction(info), 0, null, sessionId);
    }

    // ---- Target: the phone's text, always on the main thread --------------------------------------

    @Override
    public void compose(String value) {
        InputConnection ic = connection;
        if (ic == null) return;
        composing = value;
        // The phone's box is the truth: the composing region is set to exactly its text, so a
        // correction typed in the middle of the box arrives as a whole and needs no key replay.
        ic.setComposingText(value, 1);
    }

    @Override
    public void commit(String value) {
        InputConnection ic = connection;
        if (ic == null) return;
        if (!value.isEmpty()) ic.commitText(value, 1);
        composing = "";
        if (field == null) return;
        // Enter means the field's own action (Search, Done, Go, Next, Send). "Unspecified" and
        // "none" are left alone: there, Enter is the app's to interpret or inserts a newline.
        int action = field.imeOptions & EditorInfo.IME_MASK_ACTION;
        if (action != EditorInfo.IME_ACTION_UNSPECIFIED && action != EditorInfo.IME_ACTION_NONE) {
            ic.performEditorAction(action);
        }
    }

    @Override
    public void delete(int count) {
        InputConnection ic = connection;
        if (ic == null) return;
        if (!composing.isEmpty()) {
            // Never split a surrogate pair (emoji) by cutting at a raw UTF-16 offset.
            composing = RemoteTextPolicy.removeBeforeEnd(composing, count);
            ic.setComposingText(composing, 1);
        } else {
            ic.deleteSurroundingText(count, 0);
        }
    }

    @Override
    public void cancel() {
        InputConnection ic = connection;
        if (ic != null && !composing.isEmpty()) ic.finishComposingText();
        composing = "";
    }

    private void showBanner() {
        if (banner == null) return;
        int trusted = RemoteControlService.trustedClients();
        banner.setText(trusted > 0 ? R.string.remote_ime_typing : R.string.remote_ime_waiting);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
