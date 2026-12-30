package ai.resourcepack.dialogs.core.drawn;

import ai.resourcepack.dialogs.core.text.Messages;
import ai.resourcepack.dialogruntime.DialogFeatures;
import ai.resourcepack.dialogruntime.DialogBars;
import ai.resourcepack.dialogruntime.DialogConditions;
import ai.resourcepack.dialogruntime.DialogItems;
import ai.resourcepack.dialogruntime.DialogPlaceholders;
import ai.resourcepack.dialogruntime.DialogRows;
import ai.resourcepack.dialogruntime.DialogSlots;
import ai.resourcepack.dialogruntime.DialogSorts;
import ai.resourcepack.dialogruntime.DialogStamps;
import ai.resourcepack.dialogruntime.DialogVariables;
import ai.resourcepack.dialogruntime.Placeholders;
import ai.resourcepack.common.scheduler.Tasks;
import ai.resourcepack.common.quick.StandIn;
import ai.resourcepack.dialogs.api.event.DialogClickEvent;
import ai.resourcepack.dialogs.api.event.DialogCloseEvent;
import ai.resourcepack.dialogs.api.event.DialogControlEvent;
import ai.resourcepack.dialogs.api.event.DialogPageChangeEvent;
import ai.resourcepack.dialogs.api.event.DialogSettingChangeEvent;
import ai.resourcepack.dialogs.api.event.DialogSlotMoveEvent;
import ai.resourcepack.dialogs.core.Engine;
import ai.resourcepack.dialogs.core.Session;
import ai.resourcepack.dialogs.core.click.ClickCtx;
import ai.resourcepack.dialogs.core.command.OpenCommands;
import ai.resourcepack.dialogs.core.placeholder.Papi;
import ai.resourcepack.dialogs.core.placeholder.Scope;
import ai.resourcepack.dialogs.core.placeholder.Text;
import ai.resourcepack.dialogs.core.platform.Platform;
import ai.resourcepack.dialogs.core.yaml.Defs.DialogDef;
import ai.resourcepack.dialogs.core.yaml.Defs;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Drawn dialogs: dialogs made in Studio's dialog editor ({@code /de edit}),
 * kept in {@code drawn/<namespace>/<name>/} and drawn by a resource pack
 * ({@link DrawnPack}).
 *
 * <p>They are run by RP Engine's own dialog code, compiled into this plugin
 * (copied into this package by the build): the same placeholder and choice
 * pass, the same list rows, bars, heads and packet route. What is this
 * plugin's is where they are kept and the clicks they make. A drawn dialog's
 * page turns and bound controls click {@code /rp page} and {@code /rp var}, which are RP Engine's
 * commands; they are rewritten to {@code /dialogclick} as each dialog loads,
 * and that command honours a click only when the dialog the player was last
 * shown holds exactly it, as RP Engine's does.
 *
 * <p>Every OTHER click a drawn dialog makes is a Dialog Engine action list,
 * exactly as a YAML button's {@code actions:}: the command Studio wrote is
 * taken out of the dialog as it loads, kept here, and replaced by
 * {@code /dialogclick act <n>}, sent with a nonce drawn for each showing and
 * good for one click, so typing one into chat does nothing. Only a command
 * the dialog's {@code dialog.yml} has is kept: Studio drew {@code dialogs.json},
 * and it does not get to add one. So {@code [console]}, {@code [open]},
 * {@code [message]} and the rest work on a drawn dialog, placeholders are
 * filled when it is clicked rather than baked into what the player holds, and
 * a drawn dialog is a session like any other ({@code [back]}, the API's events).
 * Several actions in one command are written {@code [a] ...; [b] ...}.
 *
 * <p><b>A click's actions are filled from what the picture was filled from.</b>
 * The picture reads a name from RP Engine's built-ins and from PlaceholderAPI by
 * its bare name ({@code {vault_eco_balance}}); an action's own scope knows
 * neither, so a list whose rows PlaceholderAPI fills printed each player's name
 * on its row and ran {@code party invite {player_list_1}} as written. The click
 * now asks those too ({@link ClickCtx#alsoFrom}), and a list row's numbered name
 * is answered with what that row SHOWED ({@link Shown#rows}), kept as the page
 * was drawn: a list that moved between the drawing and the click must not
 * invite, or punish, whoever is on the row now. That is every list, whoever
 * fills it: PlaceholderAPI, a plugin, or whoever opened the dialog
 * ({@code warps=Spawn,Shop}), whose rows stay their words ({@link Rows#typed}).
 */
public final class DrawnDialogs {

    /** The command every drawn dialog's clicks run, as the player. */
    static final String CLICK = "dialogclick";

    private static final Gson GSON = new Gson();
    static final Pattern ENGINE_CLICK = Pattern.compile("^(/?)(?:rp|rpe|rpengine) (page|var|slot) (.*)$");
    /** A "Run as console" click, as Studio writes it: {@code rp click <key>}, the command kept beside the dialog. */
    static final Pattern CONSOLE_CLICK = Pattern.compile("^/?(?:rp|rpe|rpengine) click ([0-9a-f]{8})$");
    /** A "Run command" click with several commands, as Studio writes it: {@code rp run <key>}, the commands kept beside the dialog. */
    static final Pattern RUN_CLICK = Pattern.compile("^/?(?:rp|rpe|rpengine) run ([0-9a-f]{8})$");

    /**
     * The actions a click naming {@code key} runs: each of dialog.yml's
     * commands by that key, one per line, as {@code tag} ({@code console} or
     * {@code player}); none for a key it does not have.
     */
    static List<String> keyed(Map<String, String> consoles, String key, String tag) {
        String run = consoles.get(key);
        if (run == null) return List.of();
        List<String> out = new ArrayList<>();
        for (String line : run.split("\n")) if (!line.isBlank()) out.add("[" + tag + "] " + line);
        return List.copyOf(out);
    }
    private static final Pattern NEXT_ACTION = Pattern.compile(";\\s*(?=\\[)");
    /** An action click's number in a page as stored. */
    private static final Pattern ACT_INDEX = Pattern.compile("\"command\":\"/?" + CLICK + " act (\\d+)\"");
    /** A placeholder in an action as {@code Text} reads one: {@code {name}}, {@code {name|filter}}, {@code {name?a:b|c}}. */
    private static final Pattern ACTION_NAME = Pattern.compile("\\{([A-Za-z0-9_.:-]{1,64})(?:[|?][^{}]*)?}");
    /** A list row's numbered name, as Studio draws one (RP Engine's DialogRows): {@code warps_3}, {@code warps_3_note}. */
    private static final Pattern ROW_NAME = Pattern.compile("^([A-Za-z0-9_]+?)_(\\d{1,3})(?:_([A-Za-z0-9_]+))?$");
    /** An action click as it is kept, which {@link #showPage} gives the drawing's nonce. */
    private static final Pattern ACT_CLICK = Pattern.compile("(\"command\":\"/?" + CLICK + " act \\d+)\"");
    private static final SecureRandom RANDOM = new SecureRandom();

    /**
     * One drawn dialog: its pages by Studio's id for each, the first first, the
     * action lists its clicks run, which pages stay up when clicked
     * ({@code after_action: none}), which wait for the server to answer
     * ({@code after_action: wait_for_response}), and which stay up until the
     * engine answers and are closed by it when nothing else does (Studio's
     * {@code closeAfterClick}: seamless).
     */
    public record Drawn(String id, File dir, String first, Map<String, String> pages, Map<String, Set<String>> vars,
                 String command, String permission, List<List<String>> actions, Set<String> staysUp, Set<String> waits,
                 Set<String> seamless, DialogDef def, Map<String, PageSounds> sounds, Map<String, Integer> itemIcons,
                 Map<String, Set<String>> rowNames, Map<String, String> defaults) {

        /** What a click on this page waits for: what has to answer it. */
        Defs.After answering(String page) {
            if (seamless.contains(page)) return Defs.After.SEAMLESS;
            if (waits.contains(page)) return Defs.After.WAIT_FOR_RESPONSE;
            return staysUp.contains(page) ? Defs.After.NONE : Defs.After.CLOSE;
        }
    }

    /** A click sound Studio sent (its {@code lib/dialogs/click-sound.ts}): an empty key is silence. */
    public record ClickSound(String key, float volume, float pitch) {}

    /**
     * What a click on one page's picture sounds like: its pieces' own sounds,
     * by the command as {@link #rewrite} sends it, else the dialog's ({@code
     * dialog}, null for the config's {@code click-sound}).
     */
    public record PageSounds(ClickSound dialog, Map<String, ClickSound> clicks) {}

    /**
     * The drawing a player was last shown. {@code nonce} is what its action
     * clicks carry, good for one of them (null once used); {@code permitted}
     * says the player held the dialog's permission when it was drawn, so losing
     * it since stops the clicks; {@code live} is false once the dialog has gone
     * from their screen, when it is kept only to reopen on the same page.
     * {@code rows} is what each list row its clicks name showed, by the row's
     * numbered name ({@link #rowValues}): what an action on that row acts on.
     */
    private record Shown(String drawn, String page, Session session, String nonce, boolean permitted, long at, boolean live, String json,
                         Rows rows, Set<String> reach) {
        Shown used() {
            return new Shown(drawn, page, session, null, permitted, at, live, json, rows, reach);
        }

        Shown retired() {
            return new Shown(drawn, page, session, null, permitted, at, false, json, rows, reach);
        }

        /** The player's client turned to {@code other} by itself: its registry copy is what they see. */
        Shown turnedTo(String other, String copy) {
            return new Shown(drawn, other, session, nonce, permitted, at, live, copy, Rows.NONE, reach);
        }
    }

    private final Engine engine;
    private DialogVariables variables;
    /**
     * Every drawn dialog by id. Replaced whole by {@link #load}, never changed in
     * place: on Folia a reload runs on the global region while clicks and opens
     * read this from players' regions, and a map being cleared and refilled
     * under them could answer "no such dialog" halfway through.
     */
    private volatile Map<String, Drawn> dialogs = Map.of();
    private final Map<UUID, Shown> lastShown = new ConcurrentHashMap<>();
    /** Each player's own copies on the Quick Actions key, by drawn dialog: what {@link #adopt} reads their clicks against. */
    private final Map<UUID, Map<String, Copy>> quickCopies = new ConcurrentHashMap<>();
    private final List<Command> commands = new ArrayList<>();
    public final List<String> problems = new ArrayList<>();
    /** Drawn dialogs whose dialog.yml was edited since they were drawn. */
    private final Map<String, File> stale = new LinkedHashMap<>();
    private final Set<String> redrawing = ConcurrentHashMap.newKeySet();
    /** Who asked for the reload that found them, told when they are redrawn. */
    private CommandSender notify;

    /**
     * A copy of a dialog's first page drawn for a player as they joined, for the
     * Quick Actions key: the page as stored when it was drawn ({@code source}),
     * and as sent, with its own nonce.
     */
    private record Copy(String page, String source, Session session, String nonce, String json, Rows rows) {}

    /**
     * What the list rows a drawing's clicks name showed, by each row's numbered
     * name ({@link #rowValues}). {@code typed} names the ones whose list was
     * given whole by whoever opened the dialog ({@code warps=Spawn,Shop}): those
     * are a player's words, and the click hands them to its actions as such.
     */
    record Rows(Map<String, String> values, Set<String> typed) {
        static final Rows NONE = new Rows(Map.of(), Set.of());
    }

    public DrawnDialogs(Engine engine) {
        this.engine = engine;
    }

    /**
     * The player's items in a drawn dialog's live slots, and moving them: RP
     * Engine's own code, compiled in (DialogSlots, DialogItems). Made on first
     * use, once the engine has its plugin.
     */
    private DialogSlots<String> slots;

    private synchronized DialogSlots<String> slots() {
        // Synchronized: two regions asking at once must share one, or each
        // keeps its own idea of what a player has picked up.
        if (slots == null) {
            slots = new DialogSlots<>(engine.plugin());
            // Every move is asked of DialogSlotMoveEvent first. The runtime keys a drawing's slots by its id.
            slots.gate((player, dialog, from, to, moving, onto) -> {
                if (DialogSlotMoveEvent.getHandlerList().getRegisteredListeners().length == 0) return true;
                DialogSlotMoveEvent event = new DialogSlotMoveEvent(player, dialog, from, to,
                        moving == null ? null : moving.clone(), onto == null ? null : onto.clone());
                Bukkit.getPluginManager().callEvent(event);
                return !event.isCancelled();
            });
        }
        return slots;
    }

    /** A drawn dialog's id as RP Engine's slot code keys it. */
    /** The key a drawing's slots are kept under in the runtime: its id, as RP Engine's ContentId would read it. */
    private static String slotKey(String id) {
        return id.toLowerCase(Locale.ROOT);
    }

    /** Players' settings, kept on the player; made on first use, once the engine has its plugin. */
    private synchronized DialogVariables variables() {
        if (variables == null) variables = new DialogVariables(engine.plugin());
        return variables;
    }

    /** A player's setting, as the API hands it out. */
    public Optional<String> setting(Player player, String name) {
        return variables().get(player, name);
    }

    /** Sets a player's setting for the API, or clears it with a null value. */
    public boolean setSetting(Player player, String name, String value) {
        if (player == null || name == null) return false;
        if (value == null) {
            variables().clear(player, name);
            return true;
        }
        return variables().set(player, name, value);
    }

    /**
     * A plugin's container for the slots a drawing shows under
     * {@code api.<name>}, or null to take it away. The API's type, handed to
     * the runtime as its own.
     */
    public boolean container(String name, ai.resourcepack.dialogs.api.DialogContainer container) {
        return slots().register(name, container == null ? null : new ai.resourcepack.dialogruntime.SlotContainer() {
            @Override
            public org.bukkit.inventory.Inventory inventory(Player viewer) {
                return container.inventory(viewer);
            }

            @Override
            public boolean mayTake(Player viewer, int slot, org.bukkit.inventory.ItemStack stack) {
                return container.mayTake(viewer, slot, stack);
            }

            @Override
            public boolean mayPlace(Player viewer, int slot, org.bukkit.inventory.ItemStack stack) {
                return container.mayPlace(viewer, slot, stack);
            }

            @Override
            public void changed(Player viewer) {
                container.changed(viewer);
            }
        });
    }

    /**
     * What a player's setting reads as: their own value, or, when they have
     * never set it, the default a loaded dialog shows for it (the first that
     * names one). Empty when neither exists, which for a dialog drawn before
     * Studio sent defaults (2026-11-14) is until the player clicks.
     */
    public Optional<String> settingOrDefault(Player player, String name) {
        Optional<String> own = setting(player, name);
        return own.isPresent() ? own : defaultOf(name);
    }

    /**
     * Drawn dialog {@code id}'s settings as the player has them, by name: their
     * own value, else the dialog's default, else another dialog's. What
     * {@code DialogClickEvent} and {@code DialogCloseEvent} hand a plugin as
     * the player's changes. Empty for a dialog that is not drawn or binds none.
     */
    public Map<String, String> settings(Player player, String id) {
        Drawn d = id == null ? null : dialogs.get(id.toLowerCase(Locale.ROOT));
        if (d == null || d.vars().isEmpty()) return Map.of();
        Map<String, String> out = new LinkedHashMap<>();
        for (String name : d.vars().keySet()) {
            Optional<String> value = setting(player, name);
            if (value.isEmpty()) value = Optional.ofNullable(d.defaults().get(name));
            if (value.isEmpty()) value = defaultOf(name);
            value.ifPresent(v -> out.put(name, v));
        }
        return Collections.unmodifiableMap(out);
    }

    /** The default a loaded dialog shows for a setting, if one names it. */
    public Optional<String> defaultOf(String name) {
        String key = name.toLowerCase(Locale.ROOT);
        for (Drawn d : dialogs.values()) {
            String value = d.defaults().get(key);
            if (value != null) return Optional.of(value);
        }
        return Optional.empty();
    }

    /** Every setting a loaded drawn dialog declares, with every value one of them offers for it. */
    public Map<String, Set<String>> declaredSettings() {
        Map<String, Set<String>> out = new java.util.TreeMap<>();
        for (Drawn d : dialogs.values()) {
            d.vars().forEach((name, values) -> out.computeIfAbsent(name, k -> new java.util.TreeSet<>()).addAll(values));
        }
        return out;
    }

    /** Whether any loaded dialog declares this setting. */
    public boolean declares(String name) {
        String key = name.toLowerCase(Locale.ROOT);
        for (Drawn d : dialogs.values()) {
            if (d.vars().containsKey(key)) return true;
        }
        return false;
    }

    public File folder() {
        return new File(engine.plugin().getDataFolder(), "drawn");
    }

    // ------------------------------------------------------------------ loading

    public void load() {
        Map<String, Drawn> next = new LinkedHashMap<>();
        problems.clear();
        stale.clear();
        Map<String, Map<Integer, Integer>> moves = DrawnGlyphs.moves(folder());
        File[] namespaces = folder().listFiles(File::isDirectory);
        if (namespaces != null) {
            for (File ns : namespaces) {
                File[] names = ns.listFiles(File::isDirectory);
                if (names == null) continue;
                for (File dir : names) {
                    String id = ns.getName().toLowerCase(Locale.ROOT) + ":" + dir.getName().toLowerCase(Locale.ROOT);
                    try {
                        DrawnFiles.read(dir.toPath());
                        if (DrawnFiles.stale(dir.toPath())) stale.put(id, dir);
                        // Drawn before Studio gave a picture its own font (2026-10-14):
                        // its characters are in minecraft:default, where emoji and HUD
                        // plugins put theirs too. Redrawn like an edited one, unless a
                        // plugin's jar brings it (that plugin's next version redraws it).
                        // An unedited sample was brought up to date from our own jar
                        // before this, so only an edited one is still here to redraw.
                        else if (!DrawnInstall.shipped(ns.toPath()) && DrawnFiles.inDefaultFont(dir.toPath())) stale.put(id, dir);
                        Drawn d = read(id, dir, moves.get(ns.getName() + "/" + dir.getName()));
                        if (d != null) next.put(id, d);
                    } catch (Exception e) {
                        problems.add(Messages.line("problems.drawn-not-read", "folder", ns.getName() + "/" + dir.getName(), "error", e.getMessage()));
                    }
                }
            }
        }
        dialogs = java.util.Collections.unmodifiableMap(next);
        unknownOpens();
        registerCommands();
        // The pages the client can turn to by itself after the next restart (DrawnRegistry).
        Map<String, Map<String, String>> pages = new LinkedHashMap<>();
        for (Drawn d : next.values()) pages.put(d.id, d.pages);
        registry().write(pages);
    }

    /** The drawn pages' datapack, made on the first load: what was on disk then is what the registry holds. */
    private synchronized DrawnRegistry registry() {
        if (registry == null) registry = new DrawnRegistry(engine.plugin().getLogger());
        return registry;
    }

    private DrawnRegistry registry;

    /** {@code [open] <id>} or {@code [dialog] <id>}, the id first. */
    private static final Pattern OPEN_ACTION = Pattern.compile("^\\[(?:open|dialog)]\\s+(\\S+).*$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /**
     * A click that opens a dialog this plugin has none called, said as the
     * dialogs load rather than to the first player who presses it. Only once
     * every drawn dialog is in, so one may open another drawn after it. An id
     * holding a placeholder is somebody's words, not a typo, and is passed over.
     */
    private void unknownOpens() {
        for (Drawn d : dialogs.values()) {
            Set<String> said = new LinkedHashSet<>();
            for (List<String> list : d.actions) {
                for (String action : list) {
                    Matcher m = OPEN_ACTION.matcher(action.trim());
                    if (!m.matches()) continue;
                    String target = m.group(1);
                    if (target.contains("{") || target.contains("%") || target.contains("$(")) continue;
                    if (engine.has(engine.resolve(target, d.def.namespace())) || !said.add(target)) continue;
                    problems.add(Messages.line("problems.drawn-opens-unknown", "dialog", d.id.replace(':', '/'), "target", target));
                }
            }
        }
    }

    /**
     * {@code quickAction:} (or {@code quick-action:}) in dialog.yml: true, a
     * mode ({@code direct} or {@code launcher}), or a map with {@code mode},
     * {@code launcher: true} (Studio's own spelling) and {@code label}. Direct
     * is the default, as for a YAML dialog: the picture's glyphs are in the
     * drawn pack, which every player is sent as they join while a drawn dialog
     * is on the key ({@link DrawnPack#onKey}).
     */
    static Defs.QuickAction quickAction(Map<String, Object> spec, String id) {
        if (spec == null) return null;
        Object q = spec.containsKey("quickAction") ? spec.get("quickAction") : spec.get("quick-action");
        if (q == null || Boolean.FALSE.equals(q) || "false".equals(q)) return null;
        boolean launcher = "launcher".equals(q)
                || q instanceof Map<?, ?> m && (Boolean.TRUE.equals(m.get("launcher")) || "launcher".equals(m.get("mode")));
        String label = q instanceof Map<?, ?> m && m.get("label") instanceof String l ? l
                : spec.get("title") instanceof String t ? t : null;
        return new Defs.QuickAction(launcher, label);
    }

    /**
     * What a drawing may need that this engine does (the handshake, Studio's
     * lib/dialogs/requires.ts): everything the dialog runtime draws, and this
     * engine's own pages, console and run clicks, settings, closing and Quick
     * Actions key. Not RP Engine's server icons by id ({@code rp:icon:}),
     * which this engine leaves blank.
     */
    static final Set<String> FEATURES;

    static {
        Set<String> features = new HashSet<>(DialogFeatures.DRAWING);
        features.addAll(List.of(DialogFeatures.PAGES, DialogFeatures.CONSOLE, DialogFeatures.RUN, DialogFeatures.SETTINGS,
                DialogFeatures.CLOSE_AFTER_CLICK, DialogFeatures.QUICK_ACTION));
        FEATURES = Set.copyOf(features);
    }

    /** {@code move}: the characters this dialog's picture was moved to ({@link DrawnGlyphs}), or null. */
    private Drawn read(String id, File dir, Map<Integer, Integer> move) throws Exception {
        File built = new File(dir, "dialogs.json");
        if (!built.isFile()) return null;
        JsonArray list = JsonParser.parseString(Files.readString(built.toPath(), StandardCharsets.UTF_8)).getAsJsonArray();
        Map<String, Object> spec = DrawnFiles.read(dir.toPath());
        // Only a command dialog.yml itself has may run: dialogs.json is Studio's
        // answer, and an answer that came over the network does not get to add one.
        Set<String> allowed = DrawnFiles.commands(spec);
        Map<String, String> consoles = DrawnFiles.consoleCommands(spec);
        Map<String, String> pages = new LinkedHashMap<>();
        Map<String, Set<String>> vars = new LinkedHashMap<>();
        // What a player who has never set each setting is shown: Studio's
        // fallback, the first page's that says one.
        Map<String, String> defaults = new LinkedHashMap<>();
        Set<String> staysUp = new LinkedHashSet<>();
        Set<String> waits = new LinkedHashSet<>();
        Set<String> seamless = new LinkedHashSet<>();
        List<List<String>> actions = new ArrayList<>();
        List<String> refused = new ArrayList<>();
        Map<String, JsonObject> written = new LinkedHashMap<>();
        Map<String, Set<String>> rowNames = new LinkedHashMap<>();
        Map<String, Integer> itemIcons = new HashMap<>();
        String first = null;
        String ns = id.substring(0, id.indexOf(':'));
        Set<String> lacking = new java.util.TreeSet<>();
        for (JsonElement e : list) {
            JsonObject page = e.getAsJsonObject();
            String studioId = "studio:" + page.get("id").getAsString();
            if (first == null) first = studioId;
            // The handshake: what Studio says this page needs, against what this engine does.
            if (page.get("requires") instanceof JsonArray requires) {
                List<String> names = new ArrayList<>();
                for (JsonElement name : requires) if (name.isJsonPrimitive()) names.add(name.getAsString());
                lacking.addAll(DialogFeatures.missing(names, FEATURES));
            }
            JsonElement json = page.get("json");
            if (json instanceof JsonObject o && o.get("after_action") instanceof JsonElement a && a.isJsonPrimitive()) {
                // Sent as none and closed by the engine after a click nothing
                // else answered: Studio says so beside the JSON.
                boolean closes = page.get("closeAfterClick") instanceof JsonElement c && c.isJsonPrimitive() && c.getAsBoolean();
                if ("none".equals(a.getAsString())) (closes ? seamless : staysUp).add(studioId);
                else if ("wait_for_response".equals(a.getAsString())) waits.add(studioId);
            }
            JsonElement rewritten = rewrite(json, actions, allowed, consoles, refused, link -> opensHere(link, ns));
            if (move != null) rewritten = DrawnGlyphs.movePage(rewritten, move);
            pages.put(studioId, GSON.toJson(rewritten));
            rowNames.put(studioId, rowNames(pages.get(studioId), actions));
            written.put(studioId, page);
            // The pack's own items' cells in its item sheet, by model id: what a
            // live slot draws one of the pack's items as (RP Engine's itemIcons).
            if (page.get("itemIcons") instanceof JsonObject icons) {
                for (Map.Entry<String, JsonElement> icon : icons.entrySet()) {
                    if (icon.getValue().isJsonPrimitive() && icon.getValue().getAsJsonPrimitive().isNumber()) {
                        itemIcons.put(icon.getKey(), icon.getValue().getAsInt());
                    }
                }
            }
            if (page.has("vars")) {
                for (JsonElement v : page.getAsJsonArray("vars")) {
                    String name = v.getAsJsonObject().get("name").getAsString();
                    Set<String> values = vars.computeIfAbsent(name, k -> new LinkedHashSet<>());
                    for (JsonElement value : v.getAsJsonObject().getAsJsonArray("values")) values.add(value.getAsString());
                    if (v.getAsJsonObject().get("fallback") instanceof JsonElement f && f.isJsonPrimitive()) {
                        defaults.putIfAbsent(name, f.getAsString());
                    }
                }
            }
        }
        if (first == null) return null;
        if (!lacking.isEmpty()) {
            engine.plugin().getLogger().warning(Messages.console("drawn-needs-update", "dialog", id, "features", String.join(", ", lacking)));
        }
        for (String r : refused) {
            problems.add(Messages.line("problems.drawn-runs-unknown", "dialog", id.replace(':', '/'), "command", r, "file", DrawnFiles.SOURCE));
        }
        String command = null;
        String permission = null;
        if (spec != null) {
            if (spec.get("command") instanceof String c && !c.isBlank()) command = c.replaceFirst("^/", "").toLowerCase(Locale.ROOT);
            if (spec.get("commandPermission") instanceof String c && !c.isBlank()) permission = c;
        }
        DialogDef def = new DialogDef(id, ns, "drawn/" + id.replace(':', '/') + "/" + DrawnFiles.SOURCE, id, null,
                Defs.Type.MULTI_ACTION, 1, true, false, Defs.After.NONE, List.of(), List.of(), List.of(), null,
                Map.of(), command, List.of(), permission, List.of(), null, null, Map.of(), quickAction(spec, id), false);
        // Once every page is rewritten: a sound's command is found among the
        // actions all of them made.
        Map<String, PageSounds> sounds = new LinkedHashMap<>();
        written.forEach((studioId, page) -> {
            PageSounds s = pageSounds(page, actions, consoles);
            if (s != null) sounds.put(studioId, s);
        });
        return new Drawn(id, dir, first, pages, vars, command, permission, List.copyOf(actions), Set.copyOf(staysUp),
                Set.copyOf(waits), Set.copyOf(seamless), def, java.util.Collections.unmodifiableMap(sounds), Map.copyOf(itemIcons),
                Map.copyOf(rowNames), Map.copyOf(defaults));
    }

    /**
     * The list rows a page's action clicks name, by their numbered names: every
     * {@code {warps_3}} in an action one of the page's clicks runs. A row's
     * command says which row it is on by that number and nothing else, so these
     * are the values {@link #rowValues} keeps as the page is drawn.
     */
    static Set<String> rowNames(String page, List<List<String>> actions) {
        Set<String> out = new LinkedHashSet<>();
        Matcher click = ACT_INDEX.matcher(page);
        while (click.find()) {
            int n;
            try {
                n = Integer.parseInt(click.group(1));
            } catch (NumberFormatException e) {
                continue;
            }
            if (n < 0 || n >= actions.size()) continue;
            for (String action : actions.get(n)) {
                Matcher name = ACTION_NAME.matcher(action);
                while (name.find()) if (ROW_NAME.matcher(name.group(1)).matches()) out.add(name.group(1));
            }
        }
        return Set.copyOf(out);
    }

    /**
     * Whether a row's value came out of words a player typed: its list was
     * given whole to whoever opened the dialog ({@code warps=a,b}) under a name
     * that is untrusted. Such a row is answered like any other, but as their
     * words ({@link Rows#typed}): a command takes it only as a name, a number
     * or an id, unless the dialog's author filtered it.
     */
    static boolean fromTyped(String rowName, Set<String> untrusted) {
        Matcher m = ROW_NAME.matcher(rowName);
        if (!m.matches()) return false;
        for (String key : untrusted) if (key.equalsIgnoreCase(m.group(1))) return true;
        return false;
    }

    /** A sound event as a server takes one; Studio's {@code CLICK_SOUND_EVENT} is the same rule. */
    private static final Pattern SOUND_EVENT = Pattern.compile("(?:[a-z0-9_.-]+:)?[a-z0-9_./-]{1,200}");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{[^{}]+}");

    /** One page's click sounds from what Studio sent beside it, or null when it sent none. */
    static PageSounds pageSounds(JsonObject page, List<List<String>> actions) {
        return pageSounds(page, actions, Map.of());
    }

    /** {@link #pageSounds(JsonObject, List)}, a console click's sound found by the command dialog.yml gives its key. */
    static PageSounds pageSounds(JsonObject page, List<List<String>> actions, Map<String, String> consoles) {
        ClickSound dialog = page.get("clickSound") instanceof JsonObject o ? clickSound(o) : null;
        Map<String, ClickSound> clicks = new LinkedHashMap<>();
        if (page.get("clickSounds") instanceof JsonArray list) {
            for (JsonElement e : list) {
                if (!(e instanceof JsonObject o) || !(o.get("command") instanceof JsonPrimitive c) || !c.isString()) continue;
                ClickSound sound = clickSound(o);
                String key = rewritten(c.getAsString(), actions, consoles);
                if (sound != null && key != null) clicks.putIfAbsent(key, sound);
            }
        }
        return dialog == null && clicks.isEmpty() ? null : new PageSounds(dialog, java.util.Collections.unmodifiableMap(clicks));
    }

    /** A click sound, or null when its sound is not an event name: a typo keeps the click as it was. */
    static ClickSound clickSound(JsonObject o) {
        String key = o.get("sound") instanceof JsonPrimitive s && s.isString() ? s.getAsString().trim().toLowerCase(Locale.ROOT) : "";
        if (!key.isEmpty() && !SOUND_EVENT.matcher(key).matches()) return null;
        float volume = o.get("volume") instanceof JsonPrimitive v && v.isNumber() ? v.getAsFloat() : 0.25f;
        float pitch = o.get("pitch") instanceof JsonPrimitive p && p.isNumber() ? p.getAsFloat() : 1f;
        if (!Float.isFinite(volume)) volume = 0.25f;
        if (!Float.isFinite(pitch)) pitch = 1f;
        return new ClickSound(key, Math.max(0f, Math.min(1f, volume)), Math.max(0.5f, Math.min(2f, pitch)));
    }

    /** A Studio click's command as {@link #rewrite} sends it, slash off; null for one it refused. */
    static String rewritten(String command, List<List<String>> actions) {
        return rewritten(command, actions, Map.of());
    }

    static String rewritten(String command, List<List<String>> actions, Map<String, String> consoles) {
        String bare = command.startsWith("/") ? command.substring(1) : command;
        Matcher m = ENGINE_CLICK.matcher(bare);
        if (m.matches()) return CLICK + " " + m.group(2) + " " + m.group(3);
        Matcher console = CONSOLE_CLICK.matcher(bare);
        Matcher run = RUN_CLICK.matcher(bare);
        if (console.matches() || run.matches()) {
            List<String> list = console.matches() ? keyed(consoles, console.group(1), "console") : keyed(consoles, run.group(1), "player");
            int n = list.isEmpty() ? -1 : actions.indexOf(list);
            return n < 0 ? null : CLICK + " act " + n;
        }
        int n = actions.indexOf(actions(bare));
        return n < 0 ? null : CLICK + " act " + n;
    }

    /** Whether {@code command} is the click written {@code held}: a placeholder was filled as it opened. */
    static boolean sameCommand(String held, String command) {
        String bare = command.startsWith("/") ? command.substring(1) : command;
        StringBuilder pattern = new StringBuilder();
        Matcher p = PLACEHOLDER.matcher(held);
        int at = 0;
        while (p.find()) {
            pattern.append(Pattern.quote(held.substring(at, p.start()))).append(".*?");
            at = p.end();
        }
        pattern.append(Pattern.quote(held.substring(at)));
        return Pattern.compile(pattern.toString(), Pattern.DOTALL).matcher(bare).matches();
    }

    /** A dialog id a {@code show_dialog} click may name, to be opened by this plugin: a resource location. */
    private static final Pattern DIALOG_ID = Pattern.compile("(?:[a-z0-9_.-]+:)?[a-z0-9_./-]+");

    /**
     * Whether a {@code show_dialog} click naming {@code link}, in a dialog in
     * {@code namespace}, is one of this plugin's to open: Studio's own ids
     * ({@code studio:<x>}, resolved when clicked by {@link Engine#resolve}), and
     * any id that is one of our dialogs. The drawn ones are asked of the folder,
     * since they are still loading.
     */
    private boolean opensHere(String link, String namespace) {
        if (link.startsWith("studio:")) return true;
        String id = link.contains(":") ? link : namespace + ":" + link;
        if (engine.has(id)) return true;
        int colon = id.indexOf(':');
        return new File(new File(new File(folder(), id.substring(0, colon)), id.substring(colon + 1)), "dialogs.json").isFile();
    }

    static JsonElement rewrite(JsonElement e, List<List<String>> actions, Set<String> allowed, List<String> refused) {
        return rewrite(e, actions, allowed, Map.of(), refused, link -> false);
    }

    static JsonElement rewrite(JsonElement e, List<List<String>> actions, Set<String> allowed, List<String> refused,
                               java.util.function.Predicate<String> ours) {
        return rewrite(e, actions, allowed, Map.of(), refused, ours);
    }

    /**
     * Every command a click runs, as this plugin's: RP Engine's page, var and
     * slot clicks as {@code /dialogclick page|var|slot}, and anything else as
     * {@code /dialogclick act <n>}, its actions kept in {@code actions}. A
     * command not in {@code allowed} (see {@link DrawnFiles#commands}) gets no
     * actions, and is named in {@code refused}.
     *
     * <p>A click that opens another dialog BY ID ({@code show_dialog}, a body
     * click or a footer button) is ours too when {@code ours} says the id is:
     * {@code /dialogclick act <n>} running {@code [open] <id>}. Left to the
     * client, an id is a lookup in the server's dialog registry, which has
     * none of this plugin's dialogs, and the game refuses the WHOLE dialog
     * holding such a click, not just the click. Studio writes one whenever
     * "Open another dialog" names a dialog that was not drawn in the same
     * session, which in a {@code /de edit} is every other one. An id that is
     * not ours is left as written: the registry may well have it.
     *
     * <p>A "Run as console" click ({@code rp click <key>}) is
     * {@code [console] <command>} for each command {@code consoles}
     * (dialog.yml's, {@link DrawnFiles#consoleCommands}) has by that key, in
     * order; a "Run command" with several ({@code rp run <key>}) is the same
     * as {@code [player]}. A key it does not have runs nothing, like any
     * command dialog.yml lacks.
     */
    static JsonElement rewrite(JsonElement e, List<List<String>> actions, Set<String> allowed, Map<String, String> consoles,
                               List<String> refused, java.util.function.Predicate<String> ours) {
        if (e instanceof JsonArray a) {
            for (int i = 0; i < a.size(); i++) a.set(i, rewrite(a.get(i), actions, allowed, consoles, refused, ours));
        } else if (e instanceof JsonObject o) {
            boolean bodyOpens = o.get("action") instanceof JsonPrimitive act && "show_dialog".equals(act.getAsString());
            boolean buttonOpens = o.get("type") instanceof JsonPrimitive type
                    && ("minecraft:show_dialog".equals(type.getAsString()) || "show_dialog".equals(type.getAsString()));
            if ((bodyOpens || buttonOpens) && o.get("dialog") instanceof JsonPrimitive target && target.isString()) {
                String link = target.getAsString().trim().toLowerCase(Locale.ROOT);
                if (DIALOG_ID.matcher(link).matches() && ours.test(link)) {
                    List<String> list = List.of("[open] " + link);
                    int n = actions.indexOf(list);
                    if (n < 0) {
                        n = actions.size();
                        actions.add(list);
                    }
                    // In place, so the keys keep their order: picture() reads
                    // "action":"run_command","command": as written.
                    if (bodyOpens) o.addProperty("action", "run_command");
                    else o.addProperty("type", "minecraft:run_command");
                    o.remove("dialog");
                    o.addProperty("command", CLICK + " act " + n);
                    return e;
                }
            }
            boolean runs = (o.has("action") && o.get("action").isJsonPrimitive() && "run_command".equals(o.get("action").getAsString()))
                    || (o.has("type") && o.get("type").isJsonPrimitive() && "minecraft:run_command".equals(o.get("type").getAsString()));
            if (runs && o.has("command") && o.get("command").isJsonPrimitive()) {
                String command = o.get("command").getAsString();
                Matcher m = ENGINE_CLICK.matcher(command);
                Matcher console = CONSOLE_CLICK.matcher(command);
                Matcher run = RUN_CLICK.matcher(command);
                if (m.matches()) {
                    o.addProperty("command", m.group(1) + CLICK + " " + m.group(2) + " " + m.group(3));
                } else if (console.matches() || run.matches()) {
                    List<String> list = console.matches() ? keyed(consoles, console.group(1), "console") : keyed(consoles, run.group(1), "player");
                    if (list.isEmpty() && !refused.contains(command)) refused.add(command);
                    int n = actions.indexOf(list);
                    if (n < 0) {
                        n = actions.size();
                        actions.add(list);
                    }
                    o.addProperty("command", (command.startsWith("/") ? "/" : "") + CLICK + " act " + n);
                } else {
                    String slash = command.startsWith("/") ? "/" : "";
                    List<String> list = actions(command.substring(slash.length()));
                    if (!allowed.contains(DrawnFiles.commandText(command))) {
                        if (!refused.contains(command)) refused.add(command);
                        list = List.of();
                    }
                    int n = actions.indexOf(list);
                    if (n < 0) {
                        n = actions.size();
                        actions.add(list);
                    }
                    o.addProperty("command", slash + CLICK + " act " + n);
                }
            }
            for (String key : List.copyOf(o.keySet())) o.add(key, rewrite(o.get(key), actions, allowed, consoles, refused, ours));
        }
        return e;
    }

    /** A click's command as actions: {@code [tag] ...; [tag] ...}, or one command the player runs. */
    static List<String> actions(String command) {
        String trimmed = command.trim();
        if (!trimmed.startsWith("[")) return List.of(trimmed);
        List<String> out = new ArrayList<>();
        for (String part : NEXT_ACTION.split(trimmed)) if (!part.isBlank()) out.add(part.trim());
        return List.copyOf(out);
    }

    public boolean has(String id) {
        return dialogs.containsKey(id.toLowerCase(Locale.ROOT));
    }

    public Set<String> ids() {
        return dialogs.keySet();
    }

    public Optional<Drawn> get(String id) {
        return Optional.ofNullable(dialogs.get(id.toLowerCase(Locale.ROOT)));
    }

    /** The drawn dialog whose first page Studio calls {@code studioId} ({@code studio:<x>}), if there is one. */
    public Optional<String> byStudioId(String studioId) {
        for (Drawn d : dialogs.values()) {
            if (d.first.equals(studioId)) return Optional.of(d.id);
        }
        return Optional.empty();
    }

    /** A drawn dialog and one of its pages, as Studio names it ({@code studio:<x>.<page>}); null is its first. */
    public record Target(String id, String page) {}

    /**
     * What an id names: a drawn dialog ({@code shop:main}), one of its pages
     * ({@code shop:main.audio}), or either by Studio's own name for it ({@code
     * studio:shop_main}, {@code studio:shop_main.audio}), which is what RP
     * Engine calls the same pages. Empty when it names none of them.
     */
    public Optional<Target> target(String spec) {
        if (spec == null || spec.isBlank()) return Optional.empty();
        String s = spec.trim().toLowerCase(Locale.ROOT);
        Drawn whole = dialogs.get(s);
        if (whole != null) return Optional.of(new Target(whole.id, null));
        for (Drawn d : dialogs.values()) {
            if (d.pages.containsKey(s)) return Optional.of(new Target(d.id, s.equals(d.first) ? null : s));
        }
        int dot = s.lastIndexOf('.');
        if (dot > s.indexOf(':') && dot < s.length() - 1) {
            Drawn d = dialogs.get(s.substring(0, dot));
            if (d != null) {
                String key = d.first + s.substring(dot);
                if (d.pages.containsKey(key)) return Optional.of(new Target(d.id, key));
            }
        }
        return Optional.empty();
    }

    /**
     * One of a drawn dialog's pages by its own name ({@code audio}) or Studio's
     * ({@code studio:shop_main.audio}). Null or blank is the first page.
     */
    public Optional<String> pageOf(String drawnId, String page) {
        Drawn d = dialogs.get(drawnId.toLowerCase(Locale.ROOT));
        if (d == null) return Optional.empty();
        if (page == null || page.isBlank()) return Optional.of(d.first);
        String p = page.trim().toLowerCase(Locale.ROOT);
        if (d.pages.containsKey(p)) return Optional.of(p);
        String key = d.first + "." + p;
        return d.pages.containsKey(key) ? Optional.of(key) : Optional.empty();
    }

    /** The page of a drawn dialog the player has on screen, as Studio names it, or empty. */
    public Optional<String> page(Player player) {
        return page(player.getUniqueId());
    }

    public Optional<String> page(UUID player) {
        Shown shown = lastShown.get(player);
        return shown == null || !shown.live ? Optional.empty() : Optional.of(shown.page);
    }

    /** The setting whose dropdown one of a drawn dialog's pages is drawn with open, if it is such a page. */
    public Optional<String> openDropdown(String drawnId, String page) {
        Drawn d = dialogs.get(drawnId.toLowerCase(Locale.ROOT));
        return d == null ? Optional.empty() : Optional.ofNullable(DialogStamps.openDropdown(page, d.vars::containsKey));
    }

    /**
     * The pages the client may turn to by itself ({@link DrawnRegistry}): none
     * while a plugin listens for page turns, which it would otherwise not hear.
     */
    private Set<String> instantPages(Drawn d) {
        return DialogPageChangeEvent.getHandlerList().getRegisteredListeners().length > 0 ? Set.of()
                : registry().instantPages(d.id, d.pages);
    }

    /** Whether some of a drawn dialog's pages turn on the client, without the server (DrawnRegistry). */
    public boolean pagesTurnInstantly(String drawnId) {
        Drawn d = dialogs.get(drawnId.toLowerCase(Locale.ROOT));
        return d != null && !instantPages(d).isEmpty();
    }

    /** Every page of a drawn dialog, as Studio names them, first first. */
    public List<String> pages(String drawnId) {
        Drawn d = dialogs.get(drawnId.toLowerCase(Locale.ROOT));
        return d == null ? List.of() : List.copyOf(d.pages.keySet());
    }

    // ------------------------------------------------------------------ showing

    /** Opens one by id, as a session of its own: through the engine, so it is shown the way every dialog is. */
    public boolean open(Player player, String id, Map<String, String> values, Set<String> untrusted) {
        return open(player, id, null, values, untrusted);
    }

    /** {@link #open} on one of its pages ({@link #pageOf}'s names); false when it has no such page. */
    public boolean open(Player player, String id, String page, Map<String, String> values, Set<String> untrusted) {
        Drawn d = dialogs.get(id.toLowerCase(Locale.ROOT));
        if (d == null) return false;
        Optional<String> key = pageOf(d.id, page);
        if (key.isEmpty()) return false;
        Session session = new Session(player.getUniqueId(), d.id, values == null ? Map.of() : values,
                untrusted == null ? Set.of() : untrusted, null);
        return engine.show(player, key.get().equals(d.first) ? session : session.atPage(key.get()), false);
    }

    /**
     * Shows a session's drawn dialog: on the page it was opened on (its first,
     * unless it named one), or (redrawn for the same dialog) on the page the
     * player was looking at.
     */
    public boolean show(Player player, Session session, boolean reopened) {
        Drawn d = dialogs.get(session.dialogId);
        if (d == null) return false;
        Shown before = lastShown.get(player.getUniqueId());
        String start = session.startPage != null && d.pages.containsKey(session.startPage) ? session.startPage : d.first;
        String page = !session.turning && reopened && before != null && before.drawn.equals(d.id) && d.pages.containsKey(before.page) ? before.page : start;
        return showPage(player, d, page, session);
    }

    private boolean showPage(Player player, Drawn d, String page, Session session) {
        String json = d.pages.get(page);
        if (json == null) return false;
        // This drawing's nonce, on every action click: a click typed into chat
        // without it does nothing, and with it works once.
        String nonce = nonce();
        json = ACT_CLICK.matcher(json).replaceAll("$1 " + nonce + "\"");
        Shown before = lastShown.get(player.getUniqueId());
        // One set of answers for the picture and for what its rows' clicks will
        // act on: each name is asked once, so the two cannot disagree.
        Function<String, Optional<String>> lookup = once(lookup(player, d, session.values));
        Filled drawn = filled(player, json, lookup);
        json = drawn.json();
        // The rows' values from the lookup that drew the picture: on a scrolled
        // list, row 3's click acts on the item row 3 shows, not item 3.
        Rows rows = rowValues(d.rowNames.getOrDefault(page, Set.of()), session.untrusted, drawn.lookup());
        json = DialogBars.fill(json);
        // The player's own items into the live slots, after the placeholders and
        // bars, as RP Engine does: a slot reached by a page turn or a move keeps
        // what was picked up.
        if (DialogItems.perPlayer(json)) {
            String cid = slotKey(d.id);
            slots().shown(player, cid, before != null && before.drawn.equals(d.id));
            json = DialogItems.fill(json, slots().reader(player), slots().held(player, cid).orElse(null), d.itemIcons,
                    engine.drawnPack.pictures());
        }
        // Links to pages the client already holds as they are turn there without
        // a round trip, once a restart has read them (DrawnRegistry).
        Set<String> reach = instantPages(d);
        if (!reach.isEmpty()) {
            json = DrawnRegistry.swap(json, p -> reach.contains(p) ? DrawnRegistry.registryId(d.id, p) : null);
        }
        boolean permitted = d.permission == null || player.hasPermission(d.permission);
        lastShown.put(player.getUniqueId(), new Shown(d.id, page, session, nonce, permitted, System.currentTimeMillis(), true, json, rows, reach));
        // Which drawing this is, on the clicks that carry no nonce (DialogStamps): only on what is sent.
        if (Platform.showJson(player, DialogStamps.stamp(json, session.opening.id(), session.opening.revision() + 1),
                engine.plugin().getLogger())) {
            session.opening.drawn(session.values);
            engine.replacedScreen(player);
            return true;
        }
        engine.plugin().getLogger().warning(Messages.console("drawn-not-shown", "dialog", d.id));
        return false;
    }

    private static String nonce() {
        byte[] bytes = new byte[9];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * A joining player's own copy of drawn dialog {@code id} for the Quick
     * Actions key: its first page drawn for {@code standIn}, as {@link
     * #showPage} draws one, but for somebody not in a world yet. Null when it
     * cannot be one, because it shows the player's own items (not known while
     * they join), and the key keeps the launcher for it.
     */
    public String drawQuick(Player standIn, String id) {
        Drawn d = dialogs.get(id.toLowerCase(Locale.ROOT));
        String source = d == null ? null : d.pages.get(d.first);
        if (source == null || DialogItems.perPlayer(source)) return null;
        String nonce = nonce();
        Session session = new Session(standIn.getUniqueId(), d.id, Map.of(), Set.of(), null);
        String json = ACT_CLICK.matcher(source).replaceAll("$1 " + nonce + "\"");
        Function<String, Optional<String>> lookup = once(lookup(standIn, d, session.values));
        Filled drawn = filled(standIn, json, lookup);
        json = DialogBars.fill(drawn.json());
        quickCopies.computeIfAbsent(standIn.getUniqueId(), k -> new ConcurrentHashMap<>())
                .put(d.id, new Copy(d.first, source, session, nonce, json,
                        rowValues(d.rowNames.getOrDefault(d.first, Set.of()), session.untrusted, drawn.lookup())));
        return json;
    }

    /** Forgets a player's quick action copies: they left, or are joining again. */
    public void forgetQuick(UUID player) {
        quickCopies.remove(player);
    }

    /**
     * A click from one of the player's own copies on the Quick Actions key,
     * which the server never saw open (the key is the client's). When the
     * drawing on their screen as far as the server knows does not hold the
     * click and a copy does, the copy is what they were shown, its nonce good
     * again: every press of the key opens it afresh. Not for a copy of a page
     * changed since it was drawn, whose clicks may now mean something else.
     */
    /**
     * Follows a player whose client turned to another page by itself: a click
     * that the page they were sent does not hold, and the registry copy of a
     * page they could have turned to does, says they are on that page now. So
     * the click is checked against it, and a redraw after it draws that page.
     */
    private Shown turned(Player player, Drawn d, Shown sent, String command) {
        if (sent.reach.isEmpty()) return sent;
        String stored = visible(player, d, d.pages.get(sent.page), sent.session.values);
        if (holds(stored, command) || holds(sent.json, command)) return sent;
        for (String page : sent.reach) {
            if (page.equals(sent.page) || !d.pages.containsKey(page)) continue;
            String copy = DrawnRegistry.swap(d.pages.get(page), p -> sent.reach.contains(p) ? DrawnRegistry.registryId(d.id, p) : null);
            if (!holds(copy, command)) continue;
            Shown on = sent.turnedTo(page, copy);
            lastShown.replace(player.getUniqueId(), sent, on);
            return on;
        }
        return sent;
    }

    private Shown adopt(Player player, String[] args, Shown shown) {
        Map<String, Copy> mine = quickCopies.get(player.getUniqueId());
        if (mine == null || mine.isEmpty()) return shown;
        String sent = CLICK + " " + String.join(" ", args);
        if (shown != null && shown.live && holds(shown.json, sent)) return shown;
        for (Map.Entry<String, Copy> e : mine.entrySet()) {
            Copy copy = e.getValue();
            Drawn d = dialogs.get(e.getKey());
            if (d == null || !copy.source.equals(d.pages.get(copy.page)) || !holds(copy.json, sent)) continue;
            // Each press of the key opens it anew, and this click is the first the server hears of it.
            Session opened = copy.session.again();
            opened.opening.drawn(opened.values);
            engine.remember(player, opened);
            Shown adopted = new Shown(d.id, copy.page, opened, copy.nonce, true, System.currentTimeMillis(), true, copy.json, copy.rows, Set.of());
            lastShown.put(player.getUniqueId(), adopted);
            return adopted;
        }
        return shown;
    }

    /**
     * The placeholder pass, after the pieces this player is not to see
     * ("show when") are emptied, so nothing in one is looked up and no marker
     * in one is left for the passes after this.
     */
    private Filled filled(Player player, String json, Function<String, Optional<String>> lookup) {
        // A sorted box's order for this player first: it answers the
        // placeholders its slots' conditions test, as in RP Engine. It also
        // scrolls a list, moving {warps_3} on to the item row 3 now shows, so
        // the lookup it gives back is the one the rows' clicks must act on too.
        if (DialogSorts.any(json)) {
            DialogSorts.Sorted sorted = DialogSorts.apply(json, lookup, player::hasPermission);
            json = sorted.json();
            lookup = sorted.over(lookup);
        }
        boolean conditions = DialogConditions.any(json);
        boolean rows = DialogRows.any(json);
        if (!conditions && !rows && !DialogPlaceholders.any(json)) return new Filled(json, lookup);
        String out = conditions ? DialogConditions.strip(json, lookup, player::hasPermission) : json;
        out = DialogPlaceholders.any(out) ? DialogPlaceholders.fill(out, lookup) : out;
        return new Filled(rows ? DialogRows.strip(out, lookup) : out, lookup);
    }

    /** A page's JSON for one player, and the lookup that drew it: the sorted, scrolled one when it has a sorted box. */
    private record Filled(String json, Function<String, Optional<String>> lookup) {
    }

    /** {@code lookup}, each name asked once: its answer is kept for as long as this drawing is being made. */
    private static Function<String, Optional<String>> once(Function<String, Optional<String>> lookup) {
        Map<String, Optional<String>> asked = new HashMap<>();
        return name -> asked.computeIfAbsent(name, lookup);
    }

    /**
     * What each list row a page's clicks name ({@code names}) shows in this
     * drawing, by the row's numbered name: the answers the picture was just
     * filled with. Kept on the drawing ({@link Shown#rows}) so a click on row 3
     * acts on who row 3 showed, whatever the list holds by then. A row past the
     * end of its list (blank) has no click to answer.
     *
     * <p>A row whose list was typed by whoever opened the dialog
     * ({@link #fromTyped}; {@code untrusted} is the session's) is kept too, and
     * named in {@link Rows#typed}. Until 0.7.1 it was left out, since what a
     * click's actions were handed this way was trusted, and the docs' own way
     * to fill a list ({@code warps=Spawn,Shop,Arena}) ran {@code warp {warps_1}}
     * as written.
     */
    static Rows rowValues(Set<String> names, Set<String> untrusted, Function<String, Optional<String>> lookup) {
        if (names.isEmpty()) return Rows.NONE;
        Map<String, String> values = new HashMap<>();
        Set<String> typed = new HashSet<>();
        for (String name : names) {
            Optional<String> shown = lookup.apply(name).filter(v -> !v.isBlank());
            if (shown.isEmpty()) continue;
            values.put(name, shown.get());
            if (fromTyped(name, untrusted)) typed.add(name);
        }
        return new Rows(Map.copyOf(values), Set.copyOf(typed));
    }

    /**
     * What a click's actions ask when their own scope does not know a name:
     * the row the click is on, as it was shown, then the two places the picture
     * reads that an action's scope does not, RP Engine's built-ins and
     * PlaceholderAPI by the bare name. Null for a name none of them knows,
     * which is then left as written, as before.
     *
     * <p>Not RP Engine's {@code {displayname}}: it is whatever a nickname plugin
     * let the player type, and what this answers is trusted. An action that
     * wants it says {@code {player_display}}, which a command checks. A typed
     * list's row is the one answer here that is a player's words, and the
     * click names it untrusted itself ({@link #click}).
     */
    static Function<String, String> pictureAnswers(Player player, Map<String, String> rows) {
        return name -> {
            String row = rows.get(name);
            if (row != null) return row;
            if (name.equalsIgnoreCase("displayname")) return null;
            Optional<String> builtIn = Placeholders.lookup(player, name, null);
            return builtIn.isPresent() ? builtIn.get() : Papi.lookup(player, name);
        };
    }

    /**
     * A stored page with only the pieces this player may see in it, for checking
     * a click against: a button hidden from them was never theirs to press, and
     * typing its command by hand must not press it. Written back the way the page
     * was stored, so {@link #holds} matches it as it matches the page.
     */
    private String visible(Player player, Drawn d, String json, Map<String, String> values) {
        if (!DialogConditions.any(json)) return json;
        Function<String, Optional<String>> lookup = lookup(player, d, values);
        String sortedJson = json;
        if (DialogSorts.any(json)) {
            DialogSorts.Sorted sorted = DialogSorts.apply(json, lookup, player::hasPermission);
            sortedJson = sorted.json();
            lookup = sorted.over(lookup);
        }
        return GSON.toJson(JsonParser.parseString(DialogConditions.strip(sortedJson, lookup, player::hasPermission)));
    }

    /**
     * What a placeholder or a condition is answered from: what it was opened
     * with, the player's settings, the engine's own values, and last
     * PlaceholderAPI, which a YAML dialog's text has always reached through
     * {@code Text.fill} and a drawn one never did: {@code {vault_eco_balance}}
     * is {@code %vault_eco_balance%} there, as it is in RP Engine.
     */
    private Function<String, Optional<String>> lookup(Player player, Drawn d, Map<String, String> values) {
        Map<String, String> given = new HashMap<>();
        values.forEach((k, v) -> given.put(k.toLowerCase(Locale.ROOT), v));
        Scope scope = new Scope(engine, player, d.id, given, Set.of(), null, null);
        Function<String, Optional<String>> direct = name -> {
            String mine = given.get(name.toLowerCase(Locale.ROOT));
            if (mine != null) return Optional.of(mine);
            // RP Engine's built-ins ({level}, {xp_points}, {health}, ...) and then
            // PlaceholderAPI, in RP Engine's order, so a drawn dialog reads the
            // same on both plugins.
            Optional<String> builtIn = Placeholders.lookup(player, name, null);
            if (builtIn.isPresent()) return builtIn;
            // A player still joining has no settings to read yet: a bound control shows its default.
            Optional<String> stored = player instanceof StandIn ? Optional.empty() : variables().get(player, name);
            if (stored.isPresent()) return stored;
            String own = scope.lookup(name);
            if (own != null) return Optional.of(own);
            // A setting the player has never set reads as what its control shows.
            Optional<String> fallback = defaultOf(name);
            if (fallback.isPresent()) return fallback;
            return Optional.ofNullable(Papi.lookup(player, name));
        };
        return name -> {
            Optional<String> found = direct.apply(name);
            return found.isPresent() ? found : DialogRows.item(name, given, direct);
        };
    }

    // ------------------------------------------------------------------ clicks

    /**
     * {@code /dialogclick page <id|close>}, {@code var <name> <value> [page]} and
     * {@code act <n> <nonce>}. Anybody can type these, so each is honoured only
     * when the drawing on the player's screen holds exactly it, while that
     * drawing is younger than {@code click-lifetime-minutes}, and (when they
     * held it then) while they still hold the dialog's permission. An action
     * click also needs the drawing's nonce, and uses it up.
     */
    public void click(Player player, String[] sentArgs) {
        if (sentArgs.length == 0 || !engine.allowClick(player)) return;
        UUID uuid = player.getUniqueId();
        // Which drawing it came from, taken off before anything reads the click.
        // One made in a dialog that another was opened over while it was on its
        // way is not a click on the new one.
        DialogStamps.Click stamped = DialogStamps.read(CLICK + " " + String.join(" ", sentArgs));
        String[] args = stamped.stamped() ? Arrays.copyOf(sentArgs, sentArgs.length - 1) : sentArgs;
        Shown on = lastShown.get(uuid);
        if (stamped.stamped() && on != null && on.live && on.session.opening.id() != stamped.opening()) return;
        Shown sent = adopt(player, args, lastShown.get(uuid));
        Drawn d = sent == null || !sent.live ? null : dialogs.get(sent.drawn);
        boolean act = args[0].equalsIgnoreCase("act");
        // An action click is held as written, without the nonce it was sent with.
        String command = CLICK + " " + String.join(" ", act && args.length == 3 ? Arrays.copyOf(args, 2) : args);
        // The page the click came from: the one the player was sent, or one
        // their client turned to by itself out of the registry (DrawnRegistry).
        Shown shown = d == null ? sent : turned(player, d, sent, command);
        // A click is checked against the page as stored and as the player saw it:
        // a switch, slider or dropdown's command names its next value through a
        // placeholder, so only the filled drawing holds it. Both without what was
        // hidden from this player.
        String json = d == null ? null : visible(player, d, d.pages.get(shown.page), shown.session.values);
        String seen = d == null ? null : shown.json;
        // A click on a page that waits has put the client on its "Waiting for
        // Server" screen, whatever is made of the click: Engine.closeDialog.
        if (d != null && d.waits.contains(shown.page)) engine.clickedWaiting(player);
        if (args[0].equalsIgnoreCase("page") && args.length >= 2 && args[1].equalsIgnoreCase("close")) {
            if (picture(json, command) || picture(seen, command)) clickSound(player, d, shown, command);
            // Escape runs this too: it is the notice's own button, which Escape presses.
            engine.closeDialog(player, DialogCloseEvent.Reason.EXIT, "exit");
            return;
        }
        if (d == null || !(holds(json, command) || holds(seen, command))) return;
        if (System.currentTimeMillis() - shown.at > engine.clickLifetime().toMillis()) {
            refuse(player, d, shown);
            return;
        }
        if (shown.permitted && d.permission != null && !player.hasPermission(d.permission)) {
            Messages.tell(player, "players.no-permission");
            refuse(player, d, shown);
            return;
        }
        // A page the client can turn to out of the registry may be its copy, which
        // carries no nonce: an action on it is taken without one (DrawnRegistry).
        boolean registryCopy = act && args.length == 2 && shown.reach.contains(shown.page);
        if (act && !registryCopy) {
            if (args.length != 3 || shown.nonce == null
                    || !MessageDigest.isEqual(shown.nonce.getBytes(StandardCharsets.UTF_8), args[2].getBytes(StandardCharsets.UTF_8))
                    || !lastShown.replace(uuid, shown, shown.used())) {
                return;
            }
        }
        if (picture(json, command) || picture(seen, command)) clickSound(player, d, shown, command);
        // Page turns, settings and slots are answered in this tick, as RP Engine
        // answers /rp page: /dialogclick is a command, run on the player's own
        // thread already, and a tick later is a tick of a click doing nothing.
        if (args[0].equalsIgnoreCase("page") && args.length == 2) {
            String page = args[1].toLowerCase(Locale.ROOT);
            Tasks.now(engine.plugin(), player, () -> {
                if (!page.equals(shown.page) && DialogPageChangeEvent.getHandlerList().getRegisteredListeners().length > 0) {
                    DialogPageChangeEvent event = new DialogPageChangeEvent(player, d.id, shown.page, page, shown.session.opening);
                    Bukkit.getPluginManager().callEvent(event);
                    if (event.isCancelled()) {
                        // It stays as it is, unless the client has put its waiting screen over it.
                        if (d.waits.contains(shown.page)) showPage(player, d, shown.page, shown.session);
                        return;
                    }
                }
                showPage(player, d, page, shown.session);
            });
        } else if (args[0].equalsIgnoreCase("var") && args.length >= 3) {
            String name = args[1].toLowerCase(Locale.ROOT);
            String value = args[2];
            if (!d.vars.getOrDefault(name, Set.of()).contains(value)) return;
            String page = args.length >= 4 ? args[3].toLowerCase(Locale.ROOT) : shown.page;
            Tasks.now(engine.plugin(), player, () -> {
                if (DialogControlEvent.getHandlerList().getRegisteredListeners().length > 0) {
                    String previous = lookup(player, d, shown.session.values).apply(name).orElse(null);
                    DialogControlEvent event = new DialogControlEvent(player, shown.session.opening, shown.page, name, previous,
                            value, page, stamped.stamped() && stamped.revision() < shown.session.opening.revision());
                    Bukkit.getPluginManager().callEvent(event);
                    // The plugin's to answer: nothing is kept, turned or drawn.
                    if (event.isHandled()) return;
                }
                Optional<String> was = setting(player, name);
                if (was.isEmpty()) was = Optional.ofNullable(d.defaults().get(name));
                String old = was.orElse(null);
                boolean change = !value.equals(old);
                if (change && DialogSettingChangeEvent.getHandlerList().getRegisteredListeners().length > 0) {
                    DialogSettingChangeEvent event = new DialogSettingChangeEvent(player, d.id, name, old, value);
                    Bukkit.getPluginManager().callEvent(event);
                    change = !event.isCancelled();
                }
                if (change) variables().set(player, name, value);
                // Refused, it is drawn again as it was: the control the client already moved moves back.
                // Turning to another page with it still turns.
                showPage(player, d, page, shown.session);
            });
        } else if (args[0].equalsIgnoreCase("slot") && args.length == 2) {
            // A live slot's click: picks a stack up or puts it down (RP Engine's
            // DialogSlots), then the page again with the items where they now are.
            Optional<DialogSlots.Key> key = DialogSlots.Key.parse(args[1]);
            if (key.isEmpty()) return;
            Tasks.now(engine.plugin(), player, () -> {
                slots().click(player, slotKey(d.id), key.get());
                showPage(player, d, shown.page, shown.session);
            });
        } else if (act) {
            int n;
            try {
                n = Integer.parseInt(args[1]);
            } catch (NumberFormatException e) {
                return;
            }
            if (n < 0 || n >= d.actions.size()) return;
            Tasks.on(engine.plugin(), player, () -> {
                // The player's settings are values too, so an action can say {silent}: lent, not given (Session.lend).
                // A row of a list somebody typed is their words still: named
                // untrusted for this click, so a command takes it only as a name,
                // it is escaped where it is printed, and a value [set] or [open]
                // builds from it stays untrusted in turn.
                Set<String> untrusted = new HashSet<>(shown.session.untrusted);
                untrusted.addAll(shown.rows.typed());
                Session session = shown.session.with(shown.session.values, untrusted);
                for (String var : d.vars.keySet()) variables().get(player, var).ifPresent(v -> session.lend(var, v));
                ClickCtx ctx = new ClickCtx(engine, player, d.def, session, "act_" + n, Map.of(), null, null);
                // A name the picture printed is the same name in the command: the
                // row as it was shown, RP Engine's built-ins, PlaceholderAPI.
                ctx.alsoFrom(pictureAnswers(player, shown.rows.values()));
                // A page that waits, or is seamless, is answered when its actions
                // end (ClickCtx.finish): by the next dialog, or by a close.
                ctx.answering(d.answering(shown.page));
                // Named by its [event], filled from what the picture was: a list row's id is that row's.
                List<String> list = new ArrayList<>(d.actions.get(n));
                ctx.named(list);
                DialogClickEvent event = new DialogClickEvent(ctx, list, settings(player, d.id), true, shown.session.opening);
                Bukkit.getPluginManager().callEvent(event);
                if (event.isCancelled()) ctx.finish();
                else engine.run(ctx, list);
                if (ctx.responded || !player.isOnline() || lastShown.get(uuid) == null || lastShown.get(uuid).nonce != null) return;
                // The nonce is spent. A page that stays up when clicked is drawn
                // again with a fresh one, so its next click works; any other
                // page closed itself on the click, and its drawing is over.
                if (d.staysUp.contains(shown.page)) {
                    showPage(player, d, shown.page, shown.session);
                } else {
                    retire(player);
                }
            });
        }
    }

    /**
     * A click that cannot go ahead ends the drawing. On a page that waits for
     * the server, or is seamless, it closes it too: the player would be left on
     * the client's waiting screen, or looking at a dialog that does nothing.
     */
    private void refuse(Player player, Drawn d, Shown shown) {
        if (d.answering(shown.page).awaitsAnswer()) engine.closeDialog(player);
        else retire(player);
    }

    /**
     * Whether the click was on the picture: a run of the body's text, which the
     * game does not click for. A footer button is the game's own and does.
     */
    private static boolean picture(String json, String command) {
        if (json == null) return false;
        return json.contains("\"action\":\"run_command\",\"command\":" + GSON.toJson(command))
                || json.contains("\"action\":\"run_command\",\"command\":" + GSON.toJson("/" + command));
    }

    /**
     * The sound of a click on the picture: the clicked piece's own, else its
     * dialog's, as Studio drew them, else the config's {@code click-sound}.
     */
    private void clickSound(Player player, Drawn d, Shown shown, String command) {
        PageSounds sounds = d == null || shown == null ? null : d.sounds().get(shown.page);
        ClickSound sound = null;
        if (sounds != null) {
            for (Map.Entry<String, ClickSound> click : sounds.clicks().entrySet()) {
                if (sameCommand(click.getKey(), command)) {
                    sound = click.getValue();
                    break;
                }
            }
            if (sound == null) sound = sounds.dialog();
        }
        if (sound == null) {
            clickSound(player);
            return;
        }
        if (sound.key().isEmpty() || sound.volume() <= 0f) return;
        try {
            Platform.sound(player, sound.key(), sound.volume(), sound.pitch());
        } catch (RuntimeException e) {
            // A sound name that is not a key: no sound, rather than no click.
        }
    }

    /** The game's own button click, which a click on the picture does not make by itself. */
    private void clickSound(Player player) {
        String sound = engine.plugin().getConfig().getString("click-sound", "ui.button.click");
        if (sound == null || sound.isBlank()) return;
        try {
            Platform.sound(player, sound.toLowerCase(Locale.ROOT), 0.25f, 1f);
        } catch (RuntimeException e) {
            // A sound name that is not a key: no sound, rather than no click.
        }
    }

    /** Whether a page's JSON holds a click running exactly {@code command}. */
    private static boolean holds(String json, String command) {
        if (json == null) return false;
        String quoted = GSON.toJson(command);
        String slashed = GSON.toJson("/" + command);
        return json.contains("\"command\":" + quoted) || json.contains("\"command\":" + slashed);
    }

    public void forget(Player player) {
        lastShown.remove(player.getUniqueId());
        if (slots != null) slots.forget(player);
    }

    /**
     * The player's drawn dialog has gone from their screen (closed, or replaced
     * by another dialog): none of its clicks work any more. The page they were
     * on is still remembered, for {@code [back]}.
     */
    public void retire(Player player) {
        lastShown.computeIfPresent(player.getUniqueId(), (k, s) -> s.live ? s.retired() : s);
        if (slots != null) slots.forget(player);
    }

    // ------------------------------------------------------------------ commands

    private void registerCommands() {
        var map = Platform.commandMap();
        // Out of the known commands too, or the last load's command (and the
        // permission it was built with) keeps the name until a restart.
        for (Command c : commands) OpenCommands.unregister(map, c);
        commands.clear();
        for (Drawn d : dialogs.values()) {
            if (d.command == null || !d.command.matches("[a-z0-9_\\-]+")) continue;
            Command cmd = new Command(d.command) {
                @Override
                public boolean execute(CommandSender sender, String label, String[] args) {
                    if (!(sender instanceof Player p)) {
                        Messages.tell(sender, "players.players-only", "dialog", d.id);
                        return true;
                    }
                    if (d.permission != null && !p.hasPermission(d.permission)) {
                        Messages.tell(p, "players.no-permission");
                        return true;
                    }
                    // {target} is who the command names, or (named nobody) the player themselves.
                    Map<String, String> values = new LinkedHashMap<>();
                    values.put("target", args.length > 0 ? args[0] : p.getName());
                    open(p, d.id, values, args.length > 0 ? values.keySet() : Set.of());
                    return true;
                }
            };
            map.register("dialogengine", cmd);
            commands.add(cmd);
        }
        for (Player p : Bukkit.getOnlinePlayers()) Tasks.now(engine.plugin(), p, p::updateCommands);
    }

    // ------------------------------------------------------------------ redrawing

    /** How many edited drawn dialogs the last load found. */
    public int staleCount() {
        return stale.size();
    }

    /** Tells {@code sender}, as well as the console, how the next redraw goes. */
    public void notifyNext(CommandSender sender) {
        notify = sender;
    }

    /**
     * Has Studio redraw every drawn dialog whose {@code dialog.yml} was edited
     * by hand, then reloads once they are all back. Until then the old drawing
     * keeps showing.
     */
    public void redrawStale() {
        CommandSender tell = notify != null ? notify : Bukkit.getConsoleSender();
        notify = null;
        Map<String, File> todo = new LinkedHashMap<>(stale);
        todo.keySet().removeIf(redrawing::contains);
        if (todo.isEmpty()) return;
        int[] left = {todo.size()};
        boolean[] any = {false};
        todo.forEach((id, dir) -> {
            redrawing.add(id);
            engine.edits().redraw(id, dir, error -> {
                redrawing.remove(id);
                if (error == null) {
                    any[0] = true;
                    say(tell, "redrew", "dialog", id, "file", DrawnFiles.SOURCE);
                } else {
                    say(tell, "not-redrawn", "dialog", id, "error", error);
                }
                if (--left[0] == 0 && any[0]) {
                    engine.reload();
                    engine.drawnPack.sendAll();
                }
            });
        });
    }

    private void say(CommandSender to, String key, Object... values) {
        // The console always hears it: whoever asked may have gone (an RCON reload has).
        engine.plugin().getLogger().info(Messages.console(key, values));
        if (to instanceof Player p && p.isOnline()) Messages.tell(p, "commands." + key, values);
    }

    public void shutdown() {
        var map = Platform.commandMap();
        for (Command c : commands) OpenCommands.unregister(map, c);
        commands.clear();
    }
}
