package ai.resourcepack.dialogs.api;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * One time a dialog was opened for one player: what to hold on to while your
 * plugin fetches something, so the answer goes on the screen that asked for it
 * and on no other.
 *
 * <p>Opening a dialog makes a new one of these, the same dialog again
 * included: an item's details opened for a sword and then for an axe are two
 * openings of one dialog. Drawing it again is not a new opening. A refresh, a
 * failed check, a page turned, a dropdown opened, a setting changed and an item
 * moved all stay in it, and each adds one to {@link #revision}.
 *
 * <pre>
 * dialogs.open(player, "shop:item", Map.of("item", id));
 * DialogOpening opening = dialogs.opening(player).orElseThrow();
 * prices.fetch(id).thenAccept(price -&gt;
 *         opening.refresh(Map.of("price", price)));   // nothing, if they have moved on
 * </pre>
 *
 * <p><b>Any thread.</b> Called off the player's own thread, the methods that
 * change the screen do their work on it a moment later, checking again there
 * that this is still current, and answer whether it was when you asked.
 *
 * <p><b>What the server cannot know.</b> It hears that a dialog closed when a
 * button closed it, or when Escape pressed its exit button, which every drawn
 * dialog has. A YAML dialog with buttons and no {@code exit:} goes without a
 * word, and its opening stays current until something else happens on the
 * player's screen. A dialog given as raw {@code json:} has no opening.
 */
public interface DialogOpening {

    /** A number no other opening has while the server runs. */
    long id();

    /** Who it was opened for. */
    UUID playerId();

    /** {@code namespace:name}. */
    String dialogId();

    /** Whether this is still what the player has open. Never true again once it is false. */
    boolean isCurrent();

    /** How many times it has been drawn: 1 as it opens, one more each time it is drawn again. */
    long revision();

    /**
     * The page of a drawn dialog on the player's screen, as Studio names it
     * ({@code studio:<dialog>} the first, {@code studio:<dialog>.<page>}
     * another). Empty for a YAML dialog, and once this is not current.
     *
     * <p>After a restart the client can turn some pages by itself, and the
     * server learns of it with the next click. While a plugin listens to
     * {@link ai.resourcepack.dialogs.api.event.DialogPageChangeEvent} every
     * turn goes through the server, and this is always right.
     */
    Optional<String> page();

    /** The setting whose dropdown has its list open on the screen, or empty when none has. */
    Optional<String> openDropdown();

    /** The values it was last drawn with. Read-only. */
    Map<String, String> values();

    /** Draws it again on the page it is on, every placeholder read afresh. False when it is not current. */
    default boolean refresh() {
        return refresh(Map.of());
    }

    /**
     * Draws it again with some of its values changed; the rest stay as they
     * were. A null value takes one away. They are read as MiniMessage, like
     * those passed to {@link DialogEngineAPI#open}.
     *
     * @return false, with nothing changed, when it is not current
     */
    boolean refresh(Map<String, String> changes);

    /**
     * {@link #refresh(Map)}, on another of a drawn dialog's pages, by its own
     * name or Studio's: the same opening, moved on.
     *
     * @return false, with nothing changed, when it is not current or there is no such page
     */
    boolean turnTo(String page, Map<String, String> changes);

    /**
     * Opens another dialog in its place, or the same one about something else.
     * That is a new opening, which {@link DialogEngineAPI#opening} then answers.
     *
     * @return false, with nothing opened, when this is not current
     */
    boolean replace(String dialogId, Map<String, String> values);

    /** Closes it. False when it is not current, and whatever the player has open stays. */
    boolean close();
}
