package ai.resourcepack.dialogs.core;

import ai.resourcepack.common.scheduler.Tasks;
import ai.resourcepack.dialogs.api.DialogOpening;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * One opening of a dialog: the API's {@link DialogOpening}. Every
 * {@link Session} a redraw makes from the last one carries it on, and a session
 * opened afresh has its own; it is current while the session on the player's
 * screen ({@link Engine#onScreen}) is one of its.
 */
public final class Opening implements DialogOpening {

    private static final AtomicLong IDS = new AtomicLong();

    private final long id = IDS.incrementAndGet();
    private final UUID viewer;
    private final String dialogId;
    /** Set as it is first shown; until then it is current nowhere. */
    private volatile Engine engine;
    private volatile long revision;
    private volatile Map<String, String> values = Map.of();

    Opening(UUID viewer, String dialogId) {
        this.viewer = viewer;
        this.dialogId = dialogId;
    }

    void on(Engine engine) {
        this.engine = engine;
    }

    /** It has just been drawn, with these values. */
    public void drawn(Map<String, String> with) {
        values = Collections.unmodifiableMap(new LinkedHashMap<>(with));
        revision++;
    }

    private Session session() {
        Engine on = engine;
        Session s = on == null ? null : on.screenOf(viewer);
        return s != null && s.opening == this ? s : null;
    }

    @Override
    public long id() {
        return id;
    }

    @Override
    public UUID playerId() {
        return viewer;
    }

    @Override
    public String dialogId() {
        return dialogId;
    }

    @Override
    public boolean isCurrent() {
        return session() != null;
    }

    @Override
    public long revision() {
        return revision;
    }

    @Override
    public Optional<String> page() {
        return session() == null ? Optional.empty() : engine.drawn.page(viewer);
    }

    @Override
    public Optional<String> openDropdown() {
        return page().flatMap(page -> engine.drawn.openDropdown(dialogId, page));
    }

    @Override
    public Map<String, String> values() {
        return values;
    }

    @Override
    public boolean refresh(Map<String, String> changes) {
        return onThread(player -> redraw(player, null, changes));
    }

    @Override
    public boolean turnTo(String page, Map<String, String> changes) {
        if (!isCurrent()) return false;
        Optional<String> key = page == null ? Optional.empty() : engine.drawn.pageOf(dialogId, page);
        return key.isPresent() && onThread(player -> redraw(player, key.get(), changes));
    }

    private boolean redraw(Player player, String page, Map<String, String> changes) {
        Session now = session();
        if (now == null) return false;
        Map<String, String> next = new LinkedHashMap<>(now.values);
        Set<String> untrusted = new HashSet<>(now.untrusted);
        if (changes != null) {
            changes.forEach((key, value) -> {
                if (value == null) next.remove(key);
                else next.put(key, value);
                // A plugin's value, like one passed to open.
                untrusted.remove(key);
            });
        }
        Session session = now.with(next, untrusted);
        if (changes != null) changes.keySet().forEach(session::own);
        return engine.show(player, page == null ? session : session.turnedTo(page), true);
    }

    @Override
    public boolean replace(String next, Map<String, String> with) {
        return onThread(player -> engine.open(player, next, with));
    }

    @Override
    public boolean close() {
        return onThread(player -> {
            engine.close(player);
            return true;
        });
    }

    /** Runs {@code work} while this is current: here on the player's own thread, else there a moment later. */
    private boolean onThread(Predicate<Player> work) {
        if (!isCurrent()) return false;
        Player player = Bukkit.getPlayer(viewer);
        if (player == null) return false;
        if (Tasks.owns(player)) return work.test(player);
        Tasks.on(engine.plugin(), player, () -> {
            if (isCurrent()) work.test(player);
        });
        return true;
    }
}
