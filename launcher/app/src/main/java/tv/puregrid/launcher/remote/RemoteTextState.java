package tv.puregrid.launcher.remote;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * What the TV tells the phones about the text field that has the focus: enough for the phone to
 * show the right keyboard and button labels. The field's own text is included only for the
 * launcher's own fields (never for a password, never for another app's field).
 */
public final class RemoteTextState {
    /** Enter-key actions, in the order the phone UI knows them. */
    public static final int ACTION_NONE = 0, ACTION_SEARCH = 1, ACTION_GO = 2, ACTION_DONE = 3,
            ACTION_NEXT = 4, ACTION_SEND = 5;

    /** Identifies one focus of one field: drafts belong to this session and no other. */
    final String sessionId;
    final String hint;
    final boolean password;
    final boolean multiline;
    final boolean numeric;
    final int action;
    final int maxLength;
    /** The field's current text when it may be shown on the phone, else null. */
    final String value;

    /** A new id for each focus of a field, so switching fields cannot revive an old draft. */
    public static String newSessionId() {
        return java.util.UUID.randomUUID().toString();
    }

    public RemoteTextState(String hint, boolean password, boolean multiline, boolean numeric,
                    int action, int maxLength, String value) {
        this(hint, password, multiline, numeric, action, maxLength, value, "");
    }

    public RemoteTextState(String hint, boolean password, boolean multiline, boolean numeric,
                    int action, int maxLength, String value, String sessionId) {
        this.sessionId = sessionId == null ? "" : sessionId;
        this.hint = hint == null ? "" : hint;
        this.password = password;
        this.multiline = multiline;
        this.numeric = numeric;
        this.action = action;
        this.maxLength = maxLength;
        this.value = value;
    }

    JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("state", "started");
            o.put("sessionId", sessionId);
            o.put("hint", hint);
            o.put("password", password);
            o.put("multiline", multiline);
            o.put("numeric", numeric);
            o.put("action", action);
            o.put("maxLength", maxLength);
            if (!password && value != null) o.put("value", value);
        } catch (JSONException ignored) {
            // Plain values only: JSONObject.put does not throw for them.
        }
        return o;
    }
}
