package ai.resourcepack.dialogs.core;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Whether ours go back on top of another plugin's pack that has just arrived.
 *
 * <p>Every time, except when it only arrived because ours did. A plugin may
 * send its pack again whenever it likes, on a world change or as a menu opens,
 * and each time ours are gone or underneath. But one that answers ours with its
 * own would take turns with us for ever, a loading screen each, so it gets the
 * last word once it has done that twice running.
 *
 * <p>Free of Bukkit, like the rest of the bookkeeping here.
 */
final class RaiseRules {

    /** Theirs arriving this soon after ours were sent, or loaded, is an answer to them. */
    static final long ANSWER_MILLIS = 2_000L;
    /** How many answers in a row are put back on top of. */
    static final int ANSWERS = 2;

    private static final class Raised {
        /** When the client last had something of ours happen to it after a raise. */
        long ours;
        /** When ours last went back on. */
        long last;
        final Map<UUID, Integer> answers = new ConcurrentHashMap<>();
    }

    private final Map<UUID, Raised> players = new ConcurrentHashMap<>();

    /** Another plugin's pack reached {@code player}: whether to put ours back on top of it. */
    public boolean allows(UUID player, UUID pack, long now) {
        Raised raised = players.computeIfAbsent(player, k -> new Raised());
        boolean answer = raised.ours != 0 && now - raised.ours <= ANSWER_MILLIS;
        int running = answer ? raised.answers.merge(pack, 1, Integer::sum) : 0;
        if (!answer) {
            raised.answers.remove(pack);
        }
        return running <= ANSWERS;
    }

    /** Ours went back on top, just now. */
    public void raised(UUID player, long now) {
        Raised raised = players.computeIfAbsent(player, k -> new Raised());
        raised.ours = now;
        raised.last = now;
    }

    /** Whether ours have gone back on since {@code then}. */
    public boolean raisedSince(UUID player, long then) {
        Raised raised = players.get(player);
        return raised != null && raised.last >= then;
    }

    /** The client said something about one of ours, which a plugin listening for that may answer. */
    public void heard(UUID player, long now) {
        players.computeIfPresent(player, (id, raised) -> {
            if (raised.ours != 0) {
                raised.ours = now;
            }
            return raised;
        });
    }

    /** Forgets a player who left. */
    public void forget(UUID player) {
        players.remove(player);
    }
}
