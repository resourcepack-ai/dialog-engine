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
    /** Which opening this is a drawing of: every redraw carries it on. */
    public final Opening opening;
    /** Redrawn to turn to {@link #startPage}, rather than on the page the player is on. */
    public final boolean turning;
    /**
     * The player's settings put among {@link #values} for a drawn dialog's
     * click, so its actions can say {@code {silent}}. Taken back out before a
     * drawn dialog is drawn: a value answers before a setting does, so one left
     * in held every control bound to it at what it was, whatever the player
     * clicked, once the click had drawn the dialog again.
     */
    private final Map<String, String> lent = new LinkedHashMap<>();

    public Session(UUID viewer, String dialogId, Map<String, String> values, Set<String> untrusted, Session previous) {
        this(viewer, dialogId, values, untrusted, previous, null, new Opening(viewer, dialogId), false);
    }

    private Session(UUID viewer, String dialogId, Map<String, String> values, Set<String> untrusted, Session previous, String startPage,
                    Opening opening, boolean turning) {
        this.viewer = viewer;
        this.dialogId = dialogId;
        this.values = new LinkedHashMap<>(values);
        this.untrusted = new HashSet<>(untrusted);
        this.previous = trim(previous);
        this.startPage = startPage;
        this.opening = opening;
        this.turning = turning;
    }

    /** This drawing, with {@code from}'s lent settings still known to be lent, where they are still what was lent. */
    private Session lentBy(Session from) {
        from.lent.forEach((setting, value) -> {
            if (value.equals(values.get(setting))) lent.put(setting, value);
        });
        return this;
    }

    /** Puts a player's setting among the values, unless the dialog has a value of that name. */
    public void lend(String setting, String value) {
        if (values.putIfAbsent(setting, value) == null) lent.put(setting, value);
    }

    /** {@code key} is the dialog's own from here on: a plugin or an action has said what it is. */
    public void own(String key) {
        lent.remove(key);
    }

    /** Takes the lent settings back out, except one a plugin or an action has given a value of its own ({@link #own}). */
    void takeBackLent() {
        values.keySet().removeAll(lent.keySet());
        lent.clear();
    }

    /** The same dialog opening on another of its pages (null: its first). */
    public Session atPage(String page) {
        return new Session(viewer, dialogId, values, untrusted, previous, page, opening, false).lentBy(this);
    }

    /** This drawing turned to another of its pages, which a redraw otherwise stays off. */
    Session turnedTo(String page) {
        return new Session(viewer, dialogId, values, untrusted, previous, page, opening, true).lentBy(this);
    }

    /** This drawing as part of {@code opening}: a copy the Quick Actions key opened, which is one session however often. */
    Session in(Opening opening) {
        return new Session(viewer, dialogId, values, untrusted, previous, startPage, opening, false).lentBy(this);
    }

    /** The same dialog and values, opened again: an opening of its own. */
    public Session again() {
        return new Session(viewer, dialogId, values, untrusted, previous, startPage, new Opening(viewer, dialogId), false).lentBy(this);
    }

    /** The same dialog with different values (refresh, page, failed check). */
    public Session with(Map<String, String> newValues, Set<String> newUntrusted) {
        return new Session(viewer, dialogId, newValues, newUntrusted, previous, startPage, opening, false).lentBy(this);
    }

    /** Another dialog opened from this one, carrying its values. */
    Session next(String id, Map<String, String> newValues, Set<String> newUntrusted) {
        return new Session(viewer, id, newValues, newUntrusted, this).lentBy(this);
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
