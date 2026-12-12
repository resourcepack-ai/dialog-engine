package ai.resourcepack.dialogs.api.event;

import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;

/**
 * A player clicked to another page of a drawn dialog (one made in Studio), and
 * that page is about to be shown. Pages are named the way Studio and RP Engine
 * name them: {@code studio:<dialog>} for the first, {@code studio:<dialog>.<page>}
 * for the others.
 *
 * <p>Cancel it and the player stays on the page they were on. Opening a dialog
 * on a page ({@code /de open}, {@code DialogEngineAPI.open(player, id, page, values)})
 * fires {@link DialogOpenEvent} instead.
 */
public final class DialogPageChangeEvent extends PlayerEvent implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();

    private final String dialogId;
    private final String fromPage;
    private final String toPage;
    private boolean cancelled;

    public DialogPageChangeEvent(Player player, String dialogId, String fromPage, String toPage) {
        super(player);
        this.dialogId = dialogId;
        this.fromPage = fromPage;
        this.toPage = toPage;
    }

    /** {@code namespace:name} of the drawn dialog. */
    public String getDialogId() {
        return dialogId;
    }

    /** The page they were on. */
    public String getFromPage() {
        return fromPage;
    }

    /** The page they asked for. */
    public String getToPage() {
        return toPage;
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancel) {
        this.cancelled = cancel;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
