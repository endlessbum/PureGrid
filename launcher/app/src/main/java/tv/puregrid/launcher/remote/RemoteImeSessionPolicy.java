package tv.puregrid.launcher.remote;

/** Pure decisions for the remote keyboard's field sessions and text classification. */
final class RemoteImeSessionPolicy {
    private RemoteImeSessionPolicy() {}

    /** A restart in the same field keeps its session and composing text; a different field does not. */
    static boolean keepSession(boolean restarting, String previousFieldKey, String newFieldKey) {
        return restarting && previousFieldKey != null && previousFieldKey.equals(newFieldKey);
    }

    /** Includes the visible-password variation: its text must never be sent to a phone. */
    static boolean isPassword(int inputType) {
        int variation = inputType & android.text.InputType.TYPE_MASK_VARIATION;
        return variation == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                || variation == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                || variation == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
                || variation == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD;
    }
}
