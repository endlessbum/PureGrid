package tv.puregrid.launcher.remote;

/** Unicode-safe text operations shared by the remote keyboard. Pure Java, unit-testable. */
final class RemoteTextPolicy {
    private RemoteTextPolicy() {}

    /**
     * Removes up to {@code utf16Units} before the end, never leaving half of a surrogate pair.
     * The phone reports how many UTF-16 units it deleted; an emoji is two of them.
     */
    static String removeBeforeEnd(String text, int utf16Units) {
        if (text == null || utf16Units <= 0) return text == null ? "" : text;
        int at = text.length();
        int removed = 0;
        while (at > 0 && removed < utf16Units) {
            char c = text.charAt(at - 1);
            int units = Character.isLowSurrogate(c) && at >= 2
                    && Character.isHighSurrogate(text.charAt(at - 2)) ? 2 : 1;
            at -= units;
            removed += units;
        }
        return text.substring(0, at);
    }
}
