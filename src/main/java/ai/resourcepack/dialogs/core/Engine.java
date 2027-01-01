package ai.resourcepack.dialogs.core;

import ai.resourcepack.dialogs.core.text.Messages;
import ai.resourcepack.common.scheduler.Tasks;
import ai.resourcepack.dialogs.api.ActionHandler;
import ai.resourcepack.dialogs.api.DialogContext;
import ai.resourcepack.dialogs.api.DialogEngineAPI;
import ai.resourcepack.dialogs.api.DialogInfo;
import ai.resourcepack.dialogs.api.DialogOpening;
import ai.resourcepack.dialogs.api.ItemProvider;
import ai.resourcepack.dialogs.api.ListProvider;
import ai.resourcepack.dialogs.api.PlaceholderResolver;
import ai.resourcepack.dialogs.api.event.DialogClickEvent;
import ai.resourcepack.dialogs.api.event.DialogCloseEvent;
import ai.resourcepack.dialogs.api.event.DialogEngineReloadEvent;
import ai.resourcepack.dialogs.api.event.DialogInputErrorEvent;
import ai.resourcepack.dialogs.api.event.DialogOpenEvent;
import ai.resourcepack.dialogs.core.click.Actions;
import ai.resourcepack.dialogs.core.click.ClickCtx;
import ai.resourcepack.dialogs.core.click.Clicks;
import ai.resourcepack.dialogs.core.command.OpenCommands;
import ai.resourcepack.dialogs.core.drawn.DrawnDialogs;
import ai.resourcepack.dialogs.core.drawn.DrawnInstall;
import ai.resourcepack.dialogs.core.drawn.DrawnPack;
import ai.resourcepack.dialogs.core.edit.EditSessions;
import ai.resourcepack.dialogs.core.placeholder.BuiltInLists;
import ai.resourcepack.dialogs.core.quick.QuickActions;
import ai.resourcepack.dialogs.core.placeholder.Conditions;
import ai.resourcepack.dialogs.core.placeholder.Papi;
import ai.resourcepack.dialogs.core.placeholder.Scope;
import ai.resourcepack.dialogs.core.placeholder.Text;
import ai.resourcepack.dialogs.core.platform.Platform;
import ai.resourcepack.dialogs.core.yaml.Defs.ButtonDef;
import ai.resourcepack.dialogs.core.yaml.Defs.DialogDef;
import ai.resourcepack.dialogs.core.yaml.Defs.InputDef;
import ai.resourcepack.dialogs.core.yaml.Defs.InputKind;
import ai.resourcepack.dialogs.core.yaml.Defs;
import ai.resourcepack.dialogs.core.yaml.Loader;
import ai.resourcepack.dialogs.core.yaml.Renderer;
import com.google.gson.Gson;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/** The engine: every dialog, every registration, and what each player is looking at. */
public final class Engine implements DialogEngineAPI {

    private record Folder(Plugin owner, String namespace, File folder) {}

    private record CodeDialog(Plugin owner, String id, ConfigurationSection section) {}

    private record Owned<T>(Plugin owner, T value) {}

    private final JavaPlugin plugin;
    private final Renderer renderer = new Renderer(this);
    private final Actions actions = new Actions(this);
    private final Clicks clicks = new Clicks();
    private final OpenCommands commands;

    private final List<Folder> folders = new ArrayList<>();
    private final Map<String, CodeDialog> codeDialogs = new LinkedHashMap<>();
    private final Map<String, Owned<ActionHandler>> customActions = new ConcurrentHashMap<>();
    private final List<Owned<Map.Entry<String, PlaceholderResolver>>> resolvers = new ArrayList<>();
    private final Map<String, Owned<ListProvider>> lists = new ConcurrentHashMap<>();
    /** The items {@code item: api.<name>} shows, by name. */
    private final Map<String, Owned<ItemProvider>> items = new ConcurrentHashMap<>();
    /** Whose each registered slot container is, by its name, so a plugin's go when it disables. */
    private final Map<String, Plugin> containerOwners = new ConcurrentHashMap<>();
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();
    private final Set<String> warned = ConcurrentHashMap.newKeySet();
    private final Map<String, String> jsonCache = new ConcurrentHashMap<>();
    /**
     * Counts every dialog shown to a player, so a delayed close can tell whether
     * one came since. It is also the number of the drawing on their screen: a
     * button only works while the drawing it was bound to is the latest.
     */
    private final Map<UUID, Long> shown = new ConcurrentHashMap<>();
    /**
     * What the YAML dialog on each player's screen was SENT as, which is not
     * always what it says: a "wait" dialog with a link button goes as close
     * ({@link Renderer}).
     */
    private final Map<UUID, Defs.After> shownAfter = new ConcurrentHashMap<>();
    /**
     * Players whose client has swapped the dialog for its own "Waiting for
     * Server" screen: they pressed a button on one sent with
     * {@code wait_for_response}, and nothing has answered yet. See
     * {@link #closeDialog} for why it matters.
     */
    private final Set<UUID> onWaitingScreen = ConcurrentHashMap.newKeySet();
    /**
     * The dialog on each player's screen as far as the engine can tell, for
     * {@link DialogCloseEvent}: set when one is shown or clicked, taken away
     * (and the event fired) when it goes. Not {@link #sessions}, which outlives
     * a close so that {@code [back]} and the API still have the last values.
     */
    private final Map<UUID, Session> onScreen = new ConcurrentHashMap<>();
    /** Each player's clicks this second: {second, count}. */
    private final Map<UUID, long[]> clickRate = new ConcurrentHashMap<>();
    /**
     * The last drawing each player pressed a button on that ends with the press
     * (anything but "none"): one press of it counts. On Folia a click's token
     * is looked up on a network thread before the hop to the player's region,
     * so two copies of one click could both find it before the first forgot it.
     */
    private final Map<UUID, Long> answered = new ConcurrentHashMap<>();
    /**
     * How many clicks (button presses and drawn-dialog clicks) a player gets a
     * second. Each one can redraw a dialog, which is main-thread work (lists,
     * placeholders), so a modified client sending hundreds must not get
     * hundreds. Far above what a hand can do.
     */
    private static final int CLICKS_PER_SECOND = 10;
    private long closeDelay = 10;

    private volatile Map<String, DialogDef> dialogs = Map.of();
    private List<String> problems = List.of();

    private Duration clickLifetime = Duration.ofMinutes(30);
    private Defs.After defaultAfter = Defs.After.SEAMLESS;

    public Engine(JavaPlugin plugin) {
        this.plugin = plugin;
        this.commands = new OpenCommands(this, plugin);
        folders.add(new Folder(plugin, null, new File(plugin.getDataFolder(), "dialogs")));
    }

    // ------------------------------------------------------------------ loading

    /** Reads config.yml and every dialog. Returns the problems found. */
    public List<String> load() {
        Messages.load(plugin);
        plugin.reloadConfig();
        var cfg = plugin.getConfig();
        clickLifetime = Duration.ofMinutes(Math.max(1, cfg.getLong("click-lifetime-minutes", 30)));
        closeDelay = Math.max(0, cfg.getLong("close-delay-ticks", 10));
        Defs.After configured = Defs.After.parse(cfg.getString("default-after", "seamless"));
        defaultAfter = configured == null ? Defs.After.SEAMLESS : configured;
        Papi.reset();
        jsonCache.clear();
        warned.clear();

        Loader loader = new Loader(defaultAfter);
        Map<String, DialogDef> next = new LinkedHashMap<>();
        for (Folder f : List.copyOf(folders)) {
            if (f.namespace() == null) {
                // The engine's own folder: dialogs/<namespace>/..., and files at the top are "server".
                File[] children = f.folder().listFiles();
                if (children == null) continue;
                java.util.Arrays.sort(children);
                Map<String, DialogDef> top = new LinkedHashMap<>();
                File holder = f.folder();
                for (File child : children) {
                    if (child.isDirectory()) {
                        String ns = child.getName().toLowerCase(Locale.ROOT);
                        if (!ns.matches("[a-z0-9_.\\-]+")) {
                            loader.problems.add(Messages.line("problems.bad-folder", "name", child.getName()));
                            continue;
                        }
                        next.putAll(loader.loadFolder(ns, child));
                    }
                }
                top.putAll(loadTopLevel(loader, holder));
                next.putAll(top);
            } else {
                next.putAll(loader.loadFolder(f.namespace(), f.folder()));
            }
        }
        for (CodeDialog c : codeDialogs.values()) {
            String ns = c.id().substring(0, c.id().indexOf(':'));
            DialogDef def = loader.parse(c.id(), ns, c.owner().getName(), c.section(), c.owner().getDataFolder());
            if (def != null) next.put(c.id(), def);
        }
        dialogs = Collections.unmodifiableMap(next);
        problems = List.copyOf(loader.problems);
        for (String p : problems) plugin.getLogger().warning(p);
        commands.sync(dialogs.values());
        drawn.load();
        for (String p : drawn.problems) plugin.getLogger().warning(p);
        drawnPack.build(drawn.folder(), dialogs.values().stream().anyMatch(DialogDef::hideButton));
        drawn.redrawStale();
        List<DialogDef> all = new ArrayList<>(dialogs.values());
        for (String id : drawn.ids()) drawn.get(id).ifPresent(d -> all.add(d.def()));
        quick.load(all);
        return problems;
    }

    /** Drawn dialogs: Studio's, run on RP Engine's dialog code (DrawnDialogs). */
    public final DrawnDialogs drawn = new DrawnDialogs(this);
    /** The pack they are drawn with. */
    public final DrawnPack drawnPack = new DrawnPack(this);
    /** The Quick Actions key (G): which dialogs are on it, and each joining player's copies. */
    public final QuickActions quick = new QuickActions(this);

    /** {@code /dialogclick}: what a drawn dialog's clicks run. */
    public void drawnClick(Player player, String[] args) {
        drawn.click(player, args);
    }

    /**
     * The longest a join waits for another plugin's pack before sending ours
     * anyway: three seconds. Only when ours carries that plugin's text shader
     * merged in, which only works with ours above theirs, or when another
     * plugin here has been seen sending a pack at join ({@link #joinOrder}).
     * A plugin that sends
     * with {@code setResourcePack} (BetterHud) takes every pack off the player
     * first, so ours sent after theirs is one loading screen where ours sent
     * first is ours wiped and sent again.
     */
    private static final long OTHERS_WAIT_TICKS = 60L;

    /** Players whose join waits for another plugin's pack to reach them first. */
    private final java.util.Set<UUID> awaitingOthers = ConcurrentHashMap.newKeySet();
    /** Whether ours goes back above another plugin's pack that has just arrived. */
    private final RaiseRules raises = new RaiseRules();
    /**
     * Players whose game loaded another plugin of ours' pack after ours (MC
     * GUI sends its own again before a page): theirs is on top and replaces
     * the same core shaders, so ours goes on top again before the next drawn
     * dialog ({@link #show}).
     */
    private final Set<UUID> buried = ConcurrentHashMap.newKeySet();
    /** Players ours was sent again to for that, until it has loaded or failed. */
    private final Set<UUID> raising = ConcurrentHashMap.newKeySet();

    /** Sends the drawn dialog pack to a player joining, when there is one they should have. */
    public void sendDrawnPack(Player player) {
        drawnPack.tellOnJoin(player);
        PackClears.watch(player, pack -> DrawnPack.isPack(pack)
                || ai.resourcepack.common.shader.SiblingPacks.fromSibling(plugin, pack), at -> {
            if (plugin.isEnabled()) Tasks.on(plugin, player, () -> packsCleared(player, at));
        });
        if (!drawnPack.onJoin()) return;
        joinedAt.put(player.getUniqueId(), System.currentTimeMillis());
        if (drawnPack.merged() || joinOrder().waits()) {
            awaitingOthers.add(player.getUniqueId());
            Tasks.onLater(plugin, player, () -> {
                // The same session: a rejoin inside the wait has a wait of its own.
                if (plugin.getServer().getPlayer(player.getUniqueId()) == player
                        && awaitingOthers.remove(player.getUniqueId())) {
                    if (joinOrder().waited(false)) {
                        plugin.getLogger().info(Messages.console("pack-no-wait"));
                    }
                    drawnPack.send(player);
                }
            }, OTHERS_WAIT_TICKS);
            return;
        }
        drawnPack.send(player);
    }

    /**
     * How long after a join another plugin's pack still counts as one sent
     * at join, which the next join can wait for. A pack sent later (on a
     * world change, as a menu opens) is not something a join can wait for.
     */
    private static final long JOIN_WINDOW_MILLIS = 20_000L;

    /** When each player's join sent, or began waiting to send, the drawn dialog pack. */
    private final Map<UUID, Long> joinedAt = new ConcurrentHashMap<>();
    /** Whether joins wait for another plugin's pack first: learned from one arriving after ours. */
    private ai.resourcepack.common.host.JoinOrder joinOrder;

    private synchronized ai.resourcepack.common.host.JoinOrder joinOrder() {
        if (joinOrder == null) {
            joinOrder = new ai.resourcepack.common.host.JoinOrder(
                    plugin.getDataFolder().toPath().resolve("cache").resolve("waits-for-other-packs.txt"));
        }
        return joinOrder;
    }

    /**
     * Another plugin's pack reached a player. If ours was waiting for it,
     * ours goes now, on top. If ours went first, it goes again, on top, unless
     * theirs only ever answers ours ({@link RaiseRules}), so two plugins doing
     * the same cannot take turns forever. Another plugin of ours stacks beside it and never takes it
     * off, so ours is not sent again then, only marked {@link #buried}.
     */
    private void otherPack(Player player, UUID pack, String status) {
        if (!status.equals("ACCEPTED") || pack == null) return;
        if (ai.resourcepack.common.shader.SiblingPacks.fromSibling(plugin, pack)) {
            // The pack ours waited for (MC GUI's, whose shaders ours carries): ours goes now, above it.
            // Unless a stranger's pack is expected too: then its arrival, or the end of the wait, sends ours.
            if (awaitingOthers.contains(player.getUniqueId()) && joinOrder().waits()) return;
            if (awaitingOthers.remove(player.getUniqueId())) {
                drawnPack.send(player);
                return;
            }
            // One that draws ours too (RP Engine's, with this pack's shaders merged in) buries nothing,
            // and a pack that replaces no shader has nothing to be buried.
            if (!drawnPack.holdsShaders()) return;
            if (ai.resourcepack.common.shader.SiblingPacks.carriedBy(plugin, pack).orElse(false)) return;
            // Not sent again now, while theirs is in use: only before our next drawn dialog.
            if (drawnPack.sentTo(player)) buried.add(player.getUniqueId());
            return;
        }
        if (!raises.allows(player.getUniqueId(), pack, System.currentTimeMillis())) return;
        if (awaitingOthers.remove(player.getUniqueId())) {
            // The pack this join waited for: ours now, above it, for one loading screen.
            joinOrder().waited(true);
            drawnPack.send(player);
            return;
        }
        if (drawnPack.sentTo(player)) {
            Tasks.on(plugin, player, () -> {
                if (player.isOnline() && drawnPack.resend(player)) {
                    raises.raised(player.getUniqueId(), System.currentTimeMillis());
                    plugin.getLogger().info(Messages.console("pack-sent-again", "player", player.getName()));
                    Long joined = joinedAt.get(player.getUniqueId());
                    if (joined != null && System.currentTimeMillis() - joined < JOIN_WINDOW_MILLIS && joinOrder().sawLate()) {
                        plugin.getLogger().info(Messages.console("pack-waits"));
                    }
                }
            });
        }
    }

    /** The id {@link RaiseRules} knows "every pack taken off" by. */
    private static final UUID EVERY_PACK = new UUID(0, 0);

    /** Another plugin took every pack off a player, this one included, and put none of its own on. */
    private void packsCleared(Player player, long at) {
        UUID id = player.getUniqueId();
        if (player.isOnline() && drawnPack.sentTo(player) && !raises.raisedSince(id, at) && raises.allows(id, EVERY_PACK, System.currentTimeMillis())
                && drawnPack.resend(player)) {
            raises.raised(id, System.currentTimeMillis());
        }
    }

    /** Drawn dialogs waiting for their pack to reach a player. */
    private final Map<UUID, Runnable> waitingForPack = new ConcurrentHashMap<>();

    /**
     * What a player's client made of the drawn dialog pack. A dialog opened
     * before they had it opens once it has loaded; one they declined or could
     * not download says so, and the next one opened offers the pack again.
     */
    public void packStatus(Player player, UUID pack, String status) {
        if (!DrawnPack.isPack(pack)) {
            otherPack(player, pack, status);
            return;
        }
        raises.heard(player.getUniqueId(), System.currentTimeMillis());
        switch (status) {
            case "SUCCESSFULLY_LOADED" -> {
                raising.remove(player.getUniqueId());
                Runnable open = waitingForPack.remove(player.getUniqueId());
                if (open != null) open.run();
            }
            case "ACCEPTED" -> buried.remove(player.getUniqueId());
            case "DOWNLOADED" -> {
                // Still on its way.
            }
            case "DECLINED" -> {
                drawnPack.refused(player);
                if (waitingForPack.remove(player.getUniqueId()) != null) {
                    Messages.tell(player, "players.pack-declined");
                }
            }
            default -> {
                // A raise's replaced copy, ignored once in case a client reports it. 1.21.11 and 26.2 clients report none for
                // a pack sent again under its id (only ACCEPTED, DOWNLOADED, SUCCESSFULLY_LOADED), which clears the mark.
                if (status.equals("DISCARDED") && raising.remove(player.getUniqueId())) return;
                raising.remove(player.getUniqueId());
                drawnPack.refused(player);
                if (waitingForPack.remove(player.getUniqueId()) != null) {
                    Messages.tell(player, "players.pack-failed");
                    if (player.hasPermission("dialogengine.pack.notify")) {
                        Messages.tell(player, "players.pack-failed-staff", "url", drawnPack.url());
                    }
                }
            }
        }
    }

    private Map<String, DialogDef> loadTopLevel(Loader loader, File folder) {
        // Only the .yml files directly in dialogs/, as namespace "server".
        File tmp = folder;
        Map<String, DialogDef> out = new LinkedHashMap<>();
        File[] files = tmp.listFiles(f -> f.isFile() && (f.getName().endsWith(".yml") || f.getName().endsWith(".yaml")));
        if (files == null) return out;
        java.util.Arrays.sort(files);
        for (File file : files) {
            org.bukkit.configuration.file.YamlConfiguration yaml = new org.bukkit.configuration.file.YamlConfiguration();
            try {
                yaml.load(file);
            } catch (Exception e) {
                loader.problems.add(Messages.line("problems.file-not-read", "file", file.getName(), "error", String.valueOf(e.getMessage()).split("\n")[0]));
                continue;
            }
            for (String key : yaml.getKeys(false)) {
                ConfigurationSection s = yaml.getConfigurationSection(key);
                if (s == null) continue;
                DialogDef def = loader.parse("server:" + key.toLowerCase(Locale.ROOT), "server", "dialogs/" + file.getName(), s, folder);
                if (def != null) out.put(def.id(), def);
            }
        }
        return out;
    }

    public List<String> problems() {
        return problems;
    }

    public JavaPlugin plugin() {
        return plugin;
    }

    public Renderer renderer() {
        return renderer;
    }

    public Clicks clicks() {
        return clicks;
    }

    /** Starts listening for button presses. Returns which server's click event it found, or null for none. */
    public String listenForClicks() {
        clicks.onFailure(this::closeDialog);
        return clicks.listen(plugin);
    }

    /** How dialogs reach the screen on this server, for the startup line. */
    public String route() {
        return Platform.describe();
    }

    /** Sends MiniMessage to a player or the console, the way every message of ours goes. */
    public static void tell(org.bukkit.command.CommandSender to, String miniMessage) {
        Platform.send(to, Text.MM.deserialize(miniMessage));
    }

    public Duration clickLifetime() {
        return clickLifetime;
    }

    public String validationFormat() {
        return Messages.get("players.validation-format");
    }

    public void warnOnce(String message) {
        if (warned.add(message)) plugin.getLogger().warning(message);
    }

    public DialogDef def(String id) {
        return dialogs.get(id);
    }

    /** "confirm" inside namespace "myplugin" is "myplugin:confirm". */
    public String qualify(String id, String namespace) {
        String trimmed = id.trim().toLowerCase(Locale.ROOT);
        if (trimmed.contains(":") || namespace == null) return trimmed;
        return namespace + ":" + trimmed;
    }

    /** Whether this plugin has a dialog with exactly this id, YAML or drawn. */
    public boolean has(String id) {
        return dialogs.containsKey(id) || drawn.has(id);
    }

    /**
     * The dialog a click asks to open, from a dialog in {@code namespace}:
     * {@link #qualify}, and for Studio's {@code studio:<x>}, which is what
     * Studio's "Open another dialog" writes, the dialog of ours that is. First
     * the drawn dialog whose first page Studio calls that (a {@code /de edit}
     * of {@code shop:main} is {@code studio:shop_main}), then {@code <x>} beside
     * the one clicked, since a name typed into the editor means a dialog next
     * to it. Anything else is the qualified id as it was.
     */
    public String resolve(String id, String namespace) {
        String qualified = qualify(id, namespace);
        if (has(qualified) || !qualified.startsWith("studio:")) return qualified;
        String rest = qualified.substring("studio:".length());
        Optional<String> drawnId = drawn.byStudioId(qualified);
        if (drawnId.isPresent()) return drawnId.get();
        if (namespace != null && has(namespace + ":" + rest)) return namespace + ":" + rest;
        return qualified;
    }

    private EditSessions edits;

    /** {@code /de edit}'s sessions, made on first use. */
    public synchronized EditSessions edits() {
        if (edits == null) edits = new EditSessions(this);
        return edits;
    }

    public void shutdown() {
        if (edits != null) edits.shutdown();
        quick.shutdown();
        drawn.shutdown();
        drawnPack.stop();
        commands.clear();
        sessions.clear();
        onScreen.clear();
        clicks.clear();
    }

    public void forget(Player player) {
        closed(player, DialogCloseEvent.Reason.QUIT, null);
        drawn.forget(player);
        drawnPack.forget(player);
        awaitingOthers.remove(player.getUniqueId());
        joinedAt.remove(player.getUniqueId());
        raises.forget(player.getUniqueId());
        buried.remove(player.getUniqueId());
        raising.remove(player.getUniqueId());
        waitingForPack.remove(player.getUniqueId());
        sessions.remove(player.getUniqueId());
        shown.remove(player.getUniqueId());
        shownAfter.remove(player.getUniqueId());
        onWaitingScreen.remove(player.getUniqueId());
        clickRate.remove(player.getUniqueId());
        answered.remove(player.getUniqueId());
        onKey.remove(player.getUniqueId());
        clicks.forget(player.getUniqueId());
        quick.forget(player.getUniqueId());
    }

    /** Closes the player's dialog, and with it every button it had: after a button press that nothing else answered. */
    public void closeDialog(Player player) {
        closeDialog(player, DialogCloseEvent.Reason.BUTTON, null);
    }

    /** Closes the player's dialog for {@code reason}, which {@link DialogCloseEvent} reports. */
    public void closeDialog(Player player, DialogCloseEvent.Reason reason, String buttonId) {
        Platform.closeDialog(player);
        // The game's clear_dialog closes a DIALOG and nothing else, and the
        // screen a "wait" button leaves up is not one: the client kept showing
        // "Waiting for Server" until its Back button woke, five seconds after the
        // click. A container close takes away whatever screen the client has.
        if (onWaitingScreen.remove(player.getUniqueId())) Platform.closeScreen(player);
        clicks.forgetScreen(player.getUniqueId());
        drawn.retire(player);
        // Last, once it is shut: a listener that opens another dialog must not have it closed under it.
        closed(player, reason, buttonId);
    }

    /**
     * Whether a click from this player may go ahead: at most
     * {@link #CLICKS_PER_SECOND} a second. The rest are dropped.
     */
    public boolean allowClick(Player player) {
        long second = System.currentTimeMillis() / 1000;
        long[] rate = clickRate.compute(player.getUniqueId(), (k, r) -> {
            if (r == null || r[0] != second) return new long[] {second, 1};
            r[1]++;
            return r;
        });
        return rate[1] <= CLICKS_PER_SECOND;
    }

    /** Closes the player's dialog after close-delay-ticks, unless another dialog reaches them first. */
    public void closeUnlessShown(Player player) {
        closeUnlessShown(player, closeDelay, DialogCloseEvent.Reason.BUTTON, null);
    }

    private void closeUnlessShown(Player player, long delay, DialogCloseEvent.Reason reason, String buttonId) {
        long before = shown.getOrDefault(player.getUniqueId(), 0L);
        Runnable close = () -> {
            if (player.isOnline() && shown.getOrDefault(player.getUniqueId(), 0L) == before) closeDialog(player, reason, buttonId);
        };
        if (delay == 0) close.run();
        else Tasks.onLater(plugin, player, close, delay);
    }

    /**
     * Answers a click that nothing else answered, on a dialog whose client is
     * waiting for one ({@link Defs.After#awaitsAnswer}): closes it, unless
     * another dialog reaches the player first. Under "wait" that is
     * close-delay-ticks away, the time a plugin gets to fetch what its next
     * dialog shows. Under "seamless" the dialog is still on the screen, so
     * holding it that long would read as the button not working: the next tick.
     */
    public void answer(Player player, Defs.After after) {
        answer(player, after, DialogCloseEvent.Reason.BUTTON, null);
    }

    /** {@link #answer}, with the close {@link DialogCloseEvent} reports: which button, and whether it was the exit. */
    public void answer(Player player, Defs.After after, DialogCloseEvent.Reason reason, String buttonId) {
        if (after == Defs.After.WAIT_FOR_RESPONSE) closeUnlessShown(player, closeDelay, reason, buttonId);
        else if (after == Defs.After.SEAMLESS) closeUnlessShown(player, 1, reason, buttonId);
    }

    // ------------------------------------------------------------------ what is on the screen

    /**
     * {@code session}'s dialog is on the player's screen now. The one there
     * before, when it is a different dialog, has closed: replaced by this one.
     * The same dialog again (a refresh, a page, a setting) is not a close.
     */
    public void onScreen(Player player, Session session) {
        session.opening.on(this);
        Session before = onScreen.put(player.getUniqueId(), session);
        if (before != null && !before.dialogId.equals(session.dialogId)) {
            fireClose(player, before, DialogCloseEvent.Reason.REPLACED, null, session.dialogId);
        }
    }

    /** What each player last pressed a button in on the Quick Actions key's copy of a dialog: {@link #pinnedOpening}. */
    private final Map<UUID, Opening> onKey = new ConcurrentHashMap<>();

    /** The opening a click on a pinned copy is in: the one its last click was, while that is still up, else a new one. */
    private Opening pinnedOpening(Player player, Session copy) {
        return onKey.compute(player.getUniqueId(), (k, last) -> {
            if (last != null && last.isCurrent() && last.dialogId().equals(copy.dialogId)) return last;
            Opening opened = new Opening(k, copy.dialogId);
            opened.on(this);
            opened.drawn(copy.values);
            return opened;
        });
    }

    /** The session on a player's screen, or null. */
    Session screenOf(UUID player) {
        return onScreen.get(player);
    }

    /** A dialog the engine does not keep as open (raw JSON) took the screen: the one there before went. */
    private void replacedBy(Player player, String next) {
        Session before = onScreen.remove(player.getUniqueId());
        if (before != null && !before.dialogId.equals(next)) fireClose(player, before, DialogCloseEvent.Reason.REPLACED, null, next);
    }

    /** The player's dialog has gone from their screen, for {@code reason}. Nothing when the engine knew of none. */
    public void closed(Player player, DialogCloseEvent.Reason reason, String buttonId) {
        Session gone = onScreen.remove(player.getUniqueId());
        if (gone != null) fireClose(player, gone, reason, buttonId, null);
    }

    /**
     * A container, the death screen or another world's loading screen has
     * taken the player's screen, and whatever dialog was on it went with it:
     * the game puts each of those up in place of the screen it had.
     */
    public void otherScreen(Player player) {
        // Its buttons went with it: none of them can be pressed by a real client now.
        clicks.forgetScreen(player.getUniqueId());
        drawn.retire(player);
        closed(player, DialogCloseEvent.Reason.SCREEN, null);
    }

    private void fireClose(Player player, Session gone, DialogCloseEvent.Reason reason, String buttonId, String next) {
        if (DialogCloseEvent.getHandlerList().getRegisteredListeners().length == 0) return;
        Map<String, String> values = Collections.unmodifiableMap(new LinkedHashMap<>(gone.values));
        Runnable fire = () -> Bukkit.getPluginManager().callEvent(new DialogCloseEvent(player, gone.dialogId, values,
                settings(player, gone.dialogId), reason, buttonId, next, gone.opening));
        // A close can come from a network thread (a failed click) or another region: the event is the player's.
        if (Tasks.owns(player)) fire.run();
        else Tasks.on(plugin, player, fire);
    }

    /** A drawn dialog's settings as the player has them, by name, defaults filled in; empty for a YAML one. */
    public Map<String, String> settings(Player player, String dialogId) {
        return drawn.settings(player, dialogId);
    }

    /**
     * Something new is on the player's screen in place of what was there: a
     * drawn page, which {@link DrawnDialogs} shows without coming through
     * {@link #show}. Counted like any other showing, so a close waiting to
     * happen does not take it away.
     */
    public void replacedScreen(Player player) {
        shown.merge(player.getUniqueId(), 1L, Long::sum);
        onWaitingScreen.remove(player.getUniqueId());
    }

    /** A button on a dialog sent with wait_for_response was pressed: the client is on its waiting screen. */
    public void clickedWaiting(Player player) {
        onWaitingScreen.add(player.getUniqueId());
    }

    // ------------------------------------------------------------------ showing

    /** Draws a session's dialog. The one place a dialog reaches a player. */
    public boolean show(Player player, Session session, boolean reopened) {
        // A session is one player's: drawn for anybody else, its values would be theirs to act on.
        if (!player.getUniqueId().equals(session.viewer)) return false;
        if (drawn.has(session.dialogId)) {
            if (!player.isOnline()) return false;
            session.takeBackLent();
            if (awaitPack(player, session, reopened)) return true;
            DialogOpenEvent event = new DialogOpenEvent(player, session.dialogId, session.values, reopened, session.opening);
            Bukkit.getPluginManager().callEvent(event);
            if (event.isCancelled() || !drawn.show(player, session, reopened)) return false;
            sessions.put(player.getUniqueId(), session);
            onScreen(player, session);
            shown.merge(player.getUniqueId(), 1L, Long::sum);
            shownAfter.remove(player.getUniqueId());
            onWaitingScreen.remove(player.getUniqueId());
            // The YAML dialog it replaced is gone from the screen, and its buttons with it.
            clicks.forgetScreen(player.getUniqueId());
            return true;
        }
        DialogDef def = dialogs.get(session.dialogId);
        if (def == null || !player.isOnline()) return false;
        // Its button is hidden by the drawn pack's sprite shader: without the pack it shows as a sliver.
        if (def.hideButton() && awaitPack(player, session, reopened)) return true;
        def.defaults().forEach(session.values::putIfAbsent);
        DialogOpenEvent event = new DialogOpenEvent(player, def.id(), session.values, reopened, session.opening);
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled()) return false;
        try {
            long drawing = shown.getOrDefault(player.getUniqueId(), 0L) + 1;
            Defs.After sentAs;
            if (def.json() != null) {
                showJson(player, def, session);
                // Whatever the author's JSON says, nothing of it calls back here.
                sentAs = Defs.After.CLOSE;
            } else {
                Renderer.Drawn drawn = renderer.draw(def, session, player, drawing);
                if (!Platform.showOwn(player, drawn.dialog())) throw new IllegalStateException("no route to the screen");
                sentAs = drawn.after();
            }
            sessions.put(player.getUniqueId(), session);
            shown.put(player.getUniqueId(), drawing);
            shownAfter.put(player.getUniqueId(), sentAs);
            // A raw JSON dialog never calls back, so nothing would ever say it closed: it is not kept as open.
            session.opening.drawn(session.values);
            if (def.json() == null) onScreen(player, session);
            else replacedBy(player, def.id());
            onWaitingScreen.remove(player.getUniqueId());
            // Only the screen the player now has can be pressed: the one before is gone.
            clicks.retire(player.getUniqueId(), drawing);
            drawn.retire(player);
            return true;
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.WARNING, Messages.console("dialog-not-shown", "dialog", def.id(), "player", player.getName(), "error", e.getMessage()), e);
            Messages.tell(player, "players.broken");
            return false;
        }
    }

    /**
     * Sends the drawn pack first when the player needs it for this dialog, and
     * shows it once it has loaded; true when it is waiting for that. Shown at
     * once (false) when the pack could not be sent: the console says why, and
     * its buttons still work.
     */
    private boolean awaitPack(Player player, Session session, boolean reopened) {
        // Ours is under another plugin of ours' pack (see buried): sent again first, so the dialog draws with our shaders.
        // Sent again under the same id, not taken off first: the client puts it on top in one reload (taking it off
        // first was two, the first without it).
        boolean raise = !drawnPack.needs(player) && buried.remove(player.getUniqueId());
        if (!raise && !drawnPack.needs(player)) return false;
        // Drawn before the pack reaches them, it would be a box of missing glyphs: send it, and open this once it has loaded.
        waitingForPack.put(player.getUniqueId(), () -> {
            if (player.isOnline()) show(player, session, reopened);
        });
        if (raise) raising.add(player.getUniqueId());
        if (drawnPack.send(player)) {
            Messages.tell(player, "players.pack-loading");
            return true;
        }
        raising.remove(player.getUniqueId());
        waitingForPack.remove(player.getUniqueId());
        return false;
    }

    private void showJson(Player player, DialogDef def, Session session) {
        String raw = jsonCache.computeIfAbsent(def.json(), path -> {
            try {
                return Files.readString(new File(path).toPath(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException("cannot read " + path, e);
            }
        });
        Scope scope = new Scope(this, player, def.id(), session.values, session.untrusted, null, null);
        String filled = Text.fill(raw, scope, Text.Mode.JSON);
        // Minified, so the inline argument is one line. The game's SNBT reads JSON objects.
        String json = new Gson().toJson(JsonParser.parseString(filled));
        Platform.showJson(player, json, null);
    }

    /** Opens a dialog the way a player asked for it: with the permission check, and with their words untrusted. */
    public boolean openAsPlayer(Player player, String id, Map<String, String> values, Set<String> untrusted, Session previous) {
        DialogDef def = dialogs.get(id);
        if (def == null && drawn.has(id)) def = drawn.get(id).map(DrawnDialogs.Drawn::def).orElse(null);
        if (def == null) {
            Messages.tell(player, "players.unknown-dialog", "id", id);
            return false;
        }
        if (def.permission() != null && !player.hasPermission(def.permission())) {
            Messages.tell(player, "players.no-permission");
            return false;
        }
        Session s = previous == null
                ? new Session(player.getUniqueId(), id, values, untrusted, null)
                : previous.next(id, values, untrusted);
        return show(player, s, false);
    }

    // ------------------------------------------------------------------ clicks

    /**
     * A button press. {@code drawing} is the drawing the button was bound to,
     * and the press only counts while that is still the one on the player's
     * screen. Whatever hid the button when it was drawn ({@code permission:},
     * {@code if:}) is asked again, because a button can be pressed up to
     * {@code click-lifetime-minutes} later and the answer may have changed.
     */
    public void onClick(Player player, long drawing, DialogDef def, ButtonDef button, Session bound, String alias, Map<String, String> row,
                 List<InputDef> inputs, Map<String, Map<String, String>> optionLabels, Clicks.Payload view) {
        if (!Tasks.owns(player)) {
            Tasks.on(plugin, player, () -> onClick(player, drawing, def, button, bound, alias, row, inputs, optionLabels, view));
            return;
        }
        // A copy on the Quick Actions key is one session however often the key
        // is pressed: a press after it closed is an opening of its own.
        Session session = drawing < 0 ? bound.in(pinnedOpening(player, bound)) : bound;
        if (!player.isOnline() || !player.getUniqueId().equals(session.viewer)) return;
        // An old screen (a newer one has been sent, so the player is about to see
        // it, and closing would close that), or too many clicks: nothing happens.
        // A pinned drawing (below zero) is the player's own copy of a quick
        // action, which the key opens without telling us: never an old screen.
        if ((drawing >= 0 && shown.getOrDefault(player.getUniqueId(), 0L) != drawing) || !allowClick(player)) return;
        Defs.After sentAs = drawing < 0 ? quick.sentAs(player.getUniqueId(), drawing, def.after())
                : shownAfter.getOrDefault(player.getUniqueId(), def.after());
        if (sentAs == Defs.After.WAIT_FOR_RESPONSE) clickedWaiting(player);
        // A seamless dialog stays on the screen, clickable, until the engine
        // answers. Its other buttons are over: this click decides what comes next.
        // So are those of a dialog the click closed (close) or covered with the
        // waiting screen (wait), which no real client can press again: their
        // tokens used to live until click-lifetime-minutes, so a modified client
        // could replay a close button (a reward's [console] give) for half an hour.
        // Only "none" (stay open) keeps its buttons.
        if (sentAs != Defs.After.NONE) {
            if (drawing >= 0 && Long.valueOf(drawing).equals(answered.put(player.getUniqueId(), drawing))) return;
            clicks.forgetScreen(player.getUniqueId());
        }
        Scope drawnScope = new Scope(this, player, def.id(), session.values, session.untrusted, null, null);
        if (alias != null && !row.isEmpty()) drawnScope = drawnScope.withRow(alias, row);
        if ((button.permission() != null && !player.hasPermission(button.permission())) || !Conditions.test(button.condition(), drawnScope)) {
            Messages.tell(player, "players.no-permission");
            answer(player, sentAs, DialogCloseEvent.Reason.BUTTON, button.id());
            return;
        }

        Map<String, String> typed = new LinkedHashMap<>();
        Set<String> untrusted = new HashSet<>(session.untrusted);
        Map<String, String> values = new LinkedHashMap<>(session.values);
        for (InputDef in : inputs) {
            String key = in.key();
            String v = null;
            if (view != null) {
                switch (in.kind()) {
                    case TEXT -> {
                        // The client enforces max-length, so a modified one need not:
                        // clip here, before validation, actions or a pattern see it.
                        v = view.text(key);
                        if (v != null && v.length() > in.maxLength()) v = v.substring(0, in.maxLength());
                    }
                    case OPTIONS -> {
                        v = view.text(key);
                        Map<String, String> labels = optionLabels.getOrDefault(key, Map.of());
                        // A modified client can send anything: only an option we drew counts.
                        if (v != null && !labels.containsKey(v)) v = null;
                        if (v != null) values.put(key + ".label", labels.get(v));
                    }
                    case TOGGLE -> {
                        Boolean b = view.bool(key);
                        if (b != null) {
                            v = b.toString();
                            String text = b ? in.onTrue() : in.onFalse();
                            if (text != null) values.put(key + ".text", text);
                        }
                    }
                    case SLIDER -> {
                        Float f = view.number(key);
                        if (f != null && !f.isNaN()) {
                            // The client only offers the slider's steps; a modified one need not.
                            if (in.step() != null && in.step() > 0) f = in.min() + Math.round((f - in.min()) / in.step()) * in.step();
                            v = Text.number(Math.max(in.min(), Math.min(in.max(), f)));
                        }
                    }
                }
            }
            if (v == null) continue;
            typed.put(key, v);
            values.put(key, v);
            if (in.kind() == InputKind.TEXT) untrusted.add(key);
            else untrusted.remove(key);
        }
        values.remove("error");

        if (button.validate()) {
            for (InputDef in : inputs) {
                String failure = validate(in, typed.get(in.key()), player, values, untrusted, def);
                if (failure == null) continue;
                DialogInputErrorEvent event = new DialogInputErrorEvent(player, def.id(), in.key(), Map.copyOf(typed), failure);
                Bukkit.getPluginManager().callEvent(event);
                values.put("error", event.getMessage());
                untrusted.remove("error");
                show(player, session.with(values, untrusted), true);
                return;
            }
        }

        List<String> list = new ArrayList<>(button.actions());
        ClickCtx ctx = new ClickCtx(this, player, def, session.with(values, untrusted), button.id(), typed, alias, row);
        ctx.answering(sentAs);
        ctx.named(list);
        // The buttons Escape presses: the exit button, and a confirmation's cancel.
        ctx.exit(button == def.exit() || (def.type() == Defs.Type.CONFIRMATION && def.buttons().size() > 1 && button == def.buttons().get(1)));
        DialogClickEvent event = new DialogClickEvent(ctx, list, Map.of(), false, session.opening);
        Bukkit.getPluginManager().callEvent(event);
        if (event.isCancelled()) {
            ctx.finish();
            return;
        }
        actions.run(ctx, list, 0);
    }

    private String validate(InputDef in, String value, Player player, Map<String, String> values, Set<String> untrusted, DialogDef def) {
        if (in.kind() != InputKind.TEXT) return null;
        String v = value == null ? "" : value;
        Scope scope = new Scope(this, player, def.id(), values, untrusted, null, null);
        String label = Text.plain(in.label(), scope);
        if (label.isBlank()) label = in.key();
        String custom = in.error();
        if (in.required() && v.isBlank()) {
            return custom != null ? custom : Messages.get("players.required", "label", Messages.markup(label));
        }
        if (!v.isBlank() && in.minLength() > 0 && v.length() < in.minLength()) {
            return custom != null ? custom : Messages.get("players.too-short", "label", Messages.markup(label), "min", in.minLength());
        }
        if (!v.isBlank() && in.pattern() != null) {
            try {
                if (!Pattern.compile(in.pattern()).matcher(v).matches()) {
                    return custom != null ? custom : Messages.get("players.invalid", "label", Messages.markup(label));
                }
            } catch (PatternSyntaxException e) {
                warnOnce(Messages.console("bad-pattern", "dialog", def.id(), "input", in.key(), "error", e.getDescription()));
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ lookups used while drawing

    public String resolvePlaceholder(Player viewer, DialogContext context, String key) {
        List<Owned<Map.Entry<String, PlaceholderResolver>>> snapshot;
        synchronized (resolvers) {
            snapshot = List.copyOf(resolvers);
        }
        for (Owned<Map.Entry<String, PlaceholderResolver>> r : snapshot) {
            String prefix = r.value().getKey();
            if (key.length() > prefix.length() && key.regionMatches(true, 0, prefix, 0, prefix.length())) {
                try {
                    String v = r.value().getValue().resolve(viewer, context, key.substring(prefix.length()));
                    if (v != null) return v;
                } catch (RuntimeException e) {
                    warnOnce(Messages.console("placeholder-threw", "name", key, "plugin", r.owner().getName(), "error", e));
                }
            }
        }
        return null;
    }

    public List<Map<String, String>> rows(String list, Scope scope) {
        DialogDef def = dialogs.get(scope.dialogId);
        if (def != null && def.lists().containsKey(list)) return def.lists().get(list);
        Owned<ListProvider> provider = lists.get(list.toLowerCase(Locale.ROOT));
        if (provider != null) {
            try {
                List<Map<String, String>> rows = provider.value().rows(scope.viewer, scope);
                return rows == null ? List.of() : rows;
            } catch (RuntimeException e) {
                warnOnce(Messages.console("list-threw", "list", list, "plugin", provider.owner().getName(), "error", e));
                return List.of();
            }
        }
        List<Map<String, String>> builtIn = BuiltInLists.rows(list, scope);
        if (builtIn != null) return builtIn;
        warnOnce(Messages.console("no-such-list", "dialog", scope.dialogId, "list", list));
        return List.of();
    }

    /** Whether a plugin has registered an item under this name. */
    public boolean hasItem(String name) {
        return items.containsKey(name);
    }

    /**
     * The item a plugin hands over for {@code item: api.<name>}, or null to
     * leave the entry out: when the provider answers null, or throws.
     */
    public org.bukkit.inventory.ItemStack providedItem(String name, String argument, Scope scope) {
        Owned<ItemProvider> provider = items.get(name);
        if (provider == null) return null;
        try {
            org.bukkit.inventory.ItemStack stack = provider.value().item(scope.viewer, scope, argument);
            return stack == null || stack.getType().isAir() ? null : stack.clone();
        } catch (RuntimeException e) {
            warnOnce(Messages.console("item-threw", "name", name, "plugin", provider.owner().getName(), "error", e));
            return null;
        }
    }

    public ActionHandler customAction(String tag) {
        Owned<ActionHandler> h = customActions.get(tag);
        return h == null ? null : h.value();
    }

    /** Runs an action list, as a button's. */
    public void run(ClickCtx ctx, List<String> list) {
        actions.run(ctx, list, 0);
    }

    public void remember(Player player, Session session) {
        sessions.put(player.getUniqueId(), session);
        // A click is proof the dialog is on the screen, even one the server never sent (the Quick Actions key's).
        onScreen(player, session);
    }

    Session session(Player player) {
        return sessions.get(player.getUniqueId());
    }

    // ------------------------------------------------------------------ API

    @Override
    public boolean open(Player player, String dialogId, Map<String, String> values) {
        return open(player, dialogId, null, values);
    }

    @Override
    public boolean open(Player player, String dialogId, String page, Map<String, String> values) {
        if (player == null || !player.isOnline() || dialogId == null) return false;
        String id = dialogId.toLowerCase(Locale.ROOT);
        // A drawn dialog or one of its pages, by our id or Studio's (DrawnDialogs.target).
        Optional<DrawnDialogs.Target> target = dialogs.containsKey(id) ? Optional.empty() : drawn.target(id);
        String start = target.map(DrawnDialogs.Target::page).orElse(null);
        if (page != null && !page.isBlank()) {
            if (target.isEmpty()) return false;
            start = drawn.pageOf(target.get().id(), page).orElse(null);
            if (start == null) return false;
        }
        if (Tasks.folia() && !Tasks.owns(player)) {
            // Folia: drawn on the player's own region. Shown a tick later, so
            // the answer is a guess; a dialog that does not exist is still no.
            if (target.isEmpty() && !dialogs.containsKey(id)) return false;
            Tasks.on(plugin, player, () -> open(player, dialogId, page, values));
            return true;
        }
        if (target.isPresent()) return drawn.open(player, target.get().id(), start, values, Set.of());
        if (!dialogs.containsKey(id)) return false;
        return show(player, new Session(player.getUniqueId(), id, values == null ? Map.of() : values, Set.of(), null), false);
    }

    @Override
    public Optional<String> page(Player player) {
        Session s = player == null ? null : sessions.get(player.getUniqueId());
        if (s == null || !drawn.has(s.dialogId)) return Optional.empty();
        return drawn.page(player);
    }

    @Override
    public List<String> pages(String dialogId) {
        return dialogId == null ? List.of() : drawn.target(dialogId).map(t -> drawn.pages(t.id())).orElse(List.of());
    }

    @Override
    public void close(Player player) {
        sessions.remove(player.getUniqueId());
        closeDialog(player, DialogCloseEvent.Reason.PLUGIN, null);
    }

    @Override
    public boolean refresh(Player player) {
        Session s = sessions.get(player.getUniqueId());
        if (s == null) return false;
        return show(player, s.with(s.values, s.untrusted), true);
    }

    @Override
    public Optional<DialogOpening> opening(Player player) {
        Session s = player == null ? null : onScreen.get(player.getUniqueId());
        return s == null ? Optional.empty() : Optional.of(s.opening);
    }

    @Override
    public Optional<String> current(Player player) {
        Session s = sessions.get(player.getUniqueId());
        return s == null ? Optional.empty() : Optional.of(s.dialogId);
    }

    @Override
    public Map<String, String> values(Player player) {
        Session s = sessions.get(player.getUniqueId());
        return s == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(s.values));
    }

    @Override
    public Set<String> ids() {
        if (drawn.ids().isEmpty()) return Collections.unmodifiableSet(dialogs.keySet());
        Set<String> all = new java.util.LinkedHashSet<>(dialogs.keySet());
        all.addAll(drawn.ids());
        return Collections.unmodifiableSet(all);
    }

    @Override
    public Optional<DialogInfo> info(String dialogId) {
        DialogDef d = dialogs.get(dialogId.toLowerCase(Locale.ROOT));
        if (d == null) return Optional.empty();
        return Optional.of(new DialogInfo(d.id(), d.source(), Optional.ofNullable(d.command()), Optional.ofNullable(d.permission()),
                d.args(), d.inputs().stream().map(InputDef::key).toList()));
    }

    @Override
    public boolean canOpen(Player player, String dialogId) {
        if (drawn.has(dialogId)) return drawn.get(dialogId).map(d -> d.permission() == null || player.hasPermission(d.permission())).orElse(false);
        DialogDef d = dialogs.get(dialogId.toLowerCase(Locale.ROOT));
        return d != null && (d.permission() == null || player.hasPermission(d.permission()));
    }

    @Override
    public void registerFolder(Plugin owner, String namespace, File folder) {
        String ns = namespace.toLowerCase(Locale.ROOT);
        if (!ns.matches("[a-z0-9_.\\-]+")) throw new IllegalArgumentException("namespace must be a-z, 0-9, _ . -");
        folders.removeIf(f -> ns.equals(f.namespace()));
        folders.add(new Folder(owner, ns, folder));
        load();
    }

    @Override
    public boolean installDrawn(Plugin owner, String namespace) {
        String ns = namespace.toLowerCase(Locale.ROOT);
        if (!ns.matches("[a-z0-9_.\\-]+") || ns.equals("samples")) throw new IllegalArgumentException("namespace must be a-z, 0-9, _ . - and not samples");
        boolean changed;
        try {
            changed = DrawnInstall.install(owner, ns, new File(drawn.folder(), ns).toPath());
        } catch (java.io.IOException e) {
            plugin.getLogger().warning(Messages.console("plugin-dialogs-failed", "plugin", owner.getName(), "error", e.getMessage()));
            return false;
        }
        if (changed) {
            plugin.getLogger().info(Messages.console("plugin-dialogs-installed", "plugin", owner.getName(), "version", owner.getDescription().getVersion(), "namespace", ns));
            reload();
        }
        return changed;
    }

    @Override
    public Optional<String> setting(Player player, String name) {
        return drawn.setting(player, name);
    }

    @Override
    public boolean setSetting(Player player, String name, String value) {
        return drawn.setSetting(player, name, value);
    }

    @Override
    public boolean registerContainer(Plugin owner, String name, ai.resourcepack.dialogs.api.DialogContainer container) {
        if (owner == null || name == null || container == null) return false;
        if (!drawn.container(name, container)) return false;
        containerOwners.put(name, owner);
        return true;
    }

    @Override
    public boolean registerItem(Plugin owner, String name, ItemProvider provider) {
        if (owner == null || provider == null || !Renderer.isItemName(name)) return false;
        items.put(name, new Owned<>(owner, provider));
        return true;
    }

    @Override
    public boolean set(Player player, String key, String value) {
        Session s = player == null || key == null ? null : sessions.get(player.getUniqueId());
        if (s == null) return false;
        if (value == null) {
            s.values.remove(key);
        } else {
            s.values.put(key, value);
        }
        // A plugin's value, read as MiniMessage like one passed to open.
        s.untrusted.remove(key);
        s.own(key);
        return true;
    }

    @Override
    public void registerDialog(Plugin owner, String dialogId, ConfigurationSection definition) {
        String id = dialogId.toLowerCase(Locale.ROOT);
        if (!id.contains(":")) throw new IllegalArgumentException("a dialog id is namespace:name");
        codeDialogs.put(id, new CodeDialog(owner, id, definition));
        load();
    }

    @Override
    public void registerAction(Plugin owner, String tag, ActionHandler handler) {
        customActions.put(tag.toLowerCase(Locale.ROOT).replace("[", "").replace("]", ""), new Owned<>(owner, handler));
    }

    @Override
    public void registerPlaceholders(Plugin owner, String prefix, PlaceholderResolver resolver) {
        synchronized (resolvers) {
            resolvers.removeIf(r -> r.value().getKey().equalsIgnoreCase(prefix));
            resolvers.add(new Owned<>(owner, Map.entry(prefix, resolver)));
            // Longest prefix first, so "shop_vip_" beats "shop_".
            resolvers.sort((a, b) -> b.value().getKey().length() - a.value().getKey().length());
        }
    }

    @Override
    public void registerList(Plugin owner, String name, ListProvider provider) {
        lists.put(name.toLowerCase(Locale.ROOT), new Owned<>(owner, provider));
    }

    @Override
    public void unregister(Plugin owner) {
        boolean dialogsChanged = folders.removeIf(f -> f.owner() == owner && f.namespace() != null)
                | codeDialogs.values().removeIf(c -> c.owner() == owner);
        customActions.values().removeIf(o -> o.owner() == owner);
        lists.values().removeIf(o -> o.owner() == owner);
        items.values().removeIf(o -> o.owner() == owner);
        containerOwners.entrySet().removeIf(owned -> {
            if (owned.getValue() != owner) return false;
            drawn.container(owned.getKey(), null);
            return true;
        });
        synchronized (resolvers) {
            resolvers.removeIf(o -> o.owner() == owner);
        }
        if (dialogsChanged && plugin.isEnabled()) load();
    }

    @Override
    public String escape(String untrusted) {
        return untrusted == null ? "" : Text.MM.escapeTags(untrusted);
    }

    @Override
    public String textJson(Player viewer, String miniMessage, Map<String, String> values) {
        Scope scope = new Scope(this, viewer, "", new LinkedHashMap<>(values == null ? Map.of() : values), Set.of(), null, null);
        return Text.json(miniMessage, scope).toString();
    }

    @Override
    public void reload() {
        load();
        Bukkit.getPluginManager().callEvent(new DialogEngineReloadEvent(dialogs.size()));
    }

    OpenCommands commands() {
        return commands;
    }

    public Map<String, DialogDef> all() {
        return dialogs;
    }
}
