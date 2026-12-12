package ai.resourcepack.dialogs.core;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * One drawing of one dialog for one player: which dialog, the values it was
 * drawn with, and the dialog it was opened from (for {@code [back]}).
 *
 * <p>Every button on a drawn dialog holds the session it was drawn from, so a
 * click always acts on the values that player saw, never on whatever another
 * dialog has done to the player since.
 */
public final class Session {

    private static final int MAX_BACK = 16;

    final UUID viewer;
    public final String dialogId;
    public final LinkedHashMap<String, String> values;
    /** Keys whose values a player typed: escaped where printed, flattened to one line in commands. */
    public final Set<String> untrusted;
    public final Session previous;
    /**
     * The page of a drawn dialog it opens on, as Studio names it ({@code
     * studio:<x>.<page>}), or null for its first: {@code /de open shop:main.audio}
     * and {@code open(player, id, page, values)}.
     */
    public final String startPage;

    public Session(UUID viewer, String dialogId, Map<String, String> values, Set<String> untrusted, Session previous) {
        this(viewer, dialogId, values, untrusted, previous, null);
    }

    private Session(UUID viewer, String dialogId, Map<String, String> values, Set<String> untrusted, Session previous, String startPage) {
        this.viewer = viewer;
        this.dialogId = dialogId;
        this.values = new LinkedHashMap<>(values);
        this.untrusted = new HashSet<>(untrusted);
        this.previous = trim(previous);
        this.startPage = startPage;
    }

    /** The same dialog opening on another of its pages (null: its first). */
    public Session atPage(String page) {
        return new Session(viewer, dialogId, values, untrusted, previous, page);
    }

    /** The same dialog with different values (refresh, page, failed check). */
    public Session with(Map<String, String> newValues, Set<String> newUntrusted) {
        return new Session(viewer, dialogId, newValues, newUntrusted, previous, startPage);
    }

    /** Another dialog opened from this one, carrying its values. */
    Session next(String id, Map<String, String> newValues, Set<String> newUntrusted) {
        return new Session(viewer, id, newValues, newUntrusted, this);
    }

    private static Session trim(Session previous) {
        // Keep the back chain short: a menu clicked round in circles must not grow without end.
        Session s = previous;
        int depth = 0;
        while (s != null) {
            if (++depth >= MAX_BACK) {
                return previous == null ? null
                        : new Session(previous.viewer, previous.dialogId, previous.values, previous.untrusted, null);
            }
            s = s.previous;
        }
        return previous;
    }
}
