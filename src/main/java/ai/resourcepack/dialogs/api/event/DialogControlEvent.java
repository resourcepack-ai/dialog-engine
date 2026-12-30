package ai.resourcepack.dialogs.api.event;

import ai.resourcepack.dialogs.api.DialogOpening;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;

/**
 * A player used a control on a drawn dialog: a switch, a slider, a stepper, a
 * dropdown. Fired for every click on one, before the engine does anything
 * about it, the option already picked included. A YAML dialog's inputs are the
 * client's until a button sends them: {@link DialogClickEvent#getInputs()}.
 *
 * <p>Left alone, the engine keeps the value as the player's own setting (after
 * {@link DialogSettingChangeEvent}, when it changes), turns the page if the
 * click turns one, and draws the dialog again. {@link #setHandled} stops all
 * three: nothing is kept, no page turns and nothing is drawn, and the dialog
 * stays on the screen as it is until your plugin answers.
 *
 * <p>A control shows the value the dialog was opened with before the player's
 * setting, so a plugin that keeps the state itself opens the dialog with it and
 * draws it again with the new one:
 *
 * <pre>
 * dialogs.open(player, "shop:list", Map.of("sort", "price"));
 *
 * public void onControl(DialogControlEvent event) {
 *     if (!event.getName().equals("sort")) return;
 *     event.setHandled(true);
 *     event.getOpening().turnTo(event.getNextPage(), Map.of("sort", event.getSelected()));
 * }
 * </pre>
 */
public final class DialogControlEvent extends PlayerEvent {

    private static final HandlerList HANDLERS = new HandlerList();

    private final DialogOpening opening;
    private final String page;
    private final String name;
    private final String previous;
    private final String selected;
    private final String nextPage;
    private final boolean outdated;
    private boolean handled;

    public DialogControlEvent(Player player, DialogOpening opening, String page, String name, String previous,
                              String selected, String nextPage, boolean outdated) {
        super(player);
        this.opening = opening;
        this.page = page;
        this.name = name;
        this.previous = previous;
        this.selected = selected;
        this.nextPage = nextPage;
        this.outdated = outdated;
    }

    /** The opening it was clicked in: what to refresh, replace or close in answer. */
    public DialogOpening getOpening() {
        return opening;
    }

    /** {@code namespace:name} of the dialog it was clicked on. */
    public String getDialogId() {
        return opening.dialogId();
    }

    /** The page it was clicked on, as Studio names it. */
    public String getPage() {
        return page;
    }

    /** Which control: the setting it is bound to in Studio. */
    public String getName() {
        return name;
    }

    /**
     * What the dialog had it at: the value it was opened with, else the
     * player's setting, else the control's default. Null when nothing says.
     */
    public String getPrevious() {
        return previous;
    }

    /** What the player picked: always a value the dialog offers. */
    public String getSelected() {
        return selected;
    }

    /** Whether it is what the control was already at. */
    public boolean isRepeated() {
        return selected.equals(previous);
    }

    /**
     * The page on the screen after the click: {@link #getPage}, unless this was
     * a pick from a dropdown's open list, which goes back to the page the list
     * hangs over. What to pass {@link DialogOpening#turnTo} when you answer it.
     */
    public String getNextPage() {
        return nextPage;
    }

    /** Whether the click goes to another page as well. */
    public boolean turnsPage() {
        return !nextPage.equals(page);
    }

    /**
     * Whether the click was made on an earlier drawing of this opening than the
     * one last sent: the second of two quick clicks, or one that crossed a
     * refresh on its way. A click from an earlier opening never gets this far.
     */
    public boolean isOutdated() {
        return outdated;
    }

    public boolean isHandled() {
        return handled;
    }

    /** Whether your plugin answers this click, and the engine is to do nothing about it. */
    public void setHandled(boolean handled) {
        this.handled = handled;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
