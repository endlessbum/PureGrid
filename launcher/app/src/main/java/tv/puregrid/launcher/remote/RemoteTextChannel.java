package tv.puregrid.launcher.remote;

/**
 * The link between a text field on the TV and the phones: a screen or the remote keyboard says
 * "this field has the focus" and every connected phone shows a text box for it.
 *
 * There is at most one field at a time — the one the viewer is looking at. The launcher's own
 * fields (search) register a {@link Target} directly; for other apps' fields the remote keyboard
 * ({@link RemoteImeService}) is the target and forwards to the app's InputConnection.
 */
public final class RemoteTextChannel {
    private RemoteTextChannel() {}

    /** The field that receives the phone's text. All calls arrive on the main thread. */
    public interface Target {
        /** The phone's text so far: the whole text of the phone's box, not a keystroke. */
        void compose(String value);

        /** Enter: the text is final and the field's own action follows (search, done, …). */
        void commit(String value);

        /** Backspace on an empty phone box: remove {@code count} characters before the cursor. */
        void delete(int count);

        /** The phone closed its keyboard: what was typed stays as it is. */
        void cancel();
    }

    /**
     * A field took the focus: the previous field's session is ended first, so the phone leaves
     * its text mode instead of filling the new field with the old field's draft.
     */
    public static void start(RemoteTextState state, Target target) {
        RemoteCommandController controller = RemoteCommandController.get();
        Target previous = controller.currentTextTarget();
        if (previous != null && previous != target) controller.clearTextTarget(previous);
        controller.setTextTarget(target);
        RemoteControlService.publishTextState(state);
    }

    /** The current field changed its hint or text: TEXT_INPUT_UPDATED, not a new session. */
    public static void update(RemoteTextState state, Target target) {
        if (!RemoteCommandController.get().isTextTarget(target)) return;
        RemoteControlService.publishTextState(state, true);
    }

    /** Kept for callers that have no target handle: still an update, never a new session. */
    public static void update(RemoteTextState state) {
        if (RemoteCommandController.get().currentTextTarget() == null) return;
        RemoteControlService.publishTextState(state, true);
    }

    /** The field lost the focus; another field's target is left alone. */
    public static void end(Target target) {
        if (RemoteCommandController.get().clearTextTarget(target)) {
            RemoteControlService.publishTextState(null);
        }
    }
}
