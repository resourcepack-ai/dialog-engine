package ai.resourcepack.dialogs.core.drawn;

import ai.resourcepack.common.datapack.DataPackFolder;
import ai.resourcepack.common.datapack.DataPackMeta;
import ai.resourcepack.dialogruntime.DialogBars;
import ai.resourcepack.dialogruntime.DialogConditions;
import ai.resourcepack.dialogruntime.DialogItems;
import ai.resourcepack.dialogruntime.DialogPackets;
import ai.resourcepack.dialogruntime.DialogPlaceholders;
import ai.resourcepack.dialogruntime.DialogRows;
import ai.resourcepack.dialogruntime.DialogSorts;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.World;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Page turns that never reach the server: RP Engine's {@code DialogDatapack},
 * for drawn dialogs.
 *
 * <p>The server sends every player the whole dialog registry as they join, and
 * a {@code show_dialog} by id is opened by the CLIENT out of it, with no round
 * trip. So each page of a drawn dialog with nothing per-player in it is written
 * to a datapack of ours ({@code world/datapacks/dialogengine_pages}), as
 * {@code dialogengine:<namespace>/<name>/<page>}, and once a restart has read
 * it, a page's links to such pages are sent as {@code show_dialog}s instead of
 * {@code /dialogclick page}. Only when the registry's copy of every such page
 * of the dialog is EXACTLY what the player would be sent ({@link #registered},
 * against what the files were when the server started); otherwise every link
 * stays a round trip, which is always right.
 *
 * <p>A registry copy carries no nonce, so an action click on a page the client
 * turned to by itself arrives without one, and is taken without one while that
 * page is one the player could have reached (the owner's call, 2026-12-12, for
 * parity with RP Engine: such a button can be pressed again without a redraw,
 * which RP Engine has always allowed).
 *
 * <p>A file the game cannot read stops the server starting, so a page the
 * server's own codec refuses is never written ({@link DialogPackets#refusal}),
 * a page's file exists before anything names it, and a file is emptied of
 * links before it is deleted.
 */
final class DrawnRegistry {

    /** The datapack's folder name. Ours alone; rewritten on every load. */
    static final String PACK = "dialogengine_pages";

    /** The registry namespace every page is written under. */
    static final String NAMESPACE = "dialogengine";

    /** Set for the life of the JVM once a write changed what is on disk: a plugin reload then cannot trust it. */
    private static final String WRITTEN_THIS_RUN = "ai.resourcepack.dialogs.pagesWritten";

    /** What stands in for a file about to be deleted: names nothing, so nothing dangles. */
    private static final String NEUTRAL = "{\"type\":\"minecraft:notice\",\"title\":\"\"}";

    /** 1.21.6, the first data-pack format with dialogs: "80 and up". */
    private static final int DIALOG_PACK_FORMAT = 80;

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    /** A page link as DrawnDialogs writes it: the whole command, so studio:x never matches inside studio:x.y. */
    private static final Pattern PAGE_LINK = Pattern.compile("/?dialogclick[ ]+page[ ]+(studio:[a-z0-9_.\\-]+)[ ]*");

    private static final Pattern ID = Pattern.compile("[a-z0-9_.\\-]+:[a-z0-9_./\\-]+");

    private final Logger log;
    /** The files the registry was built from: what was on disk as the plugin came up. Empty when unknowable. */
    private final Map<String, String> atStart;
    private final Map<String, Boolean> inRegistry = new ConcurrentHashMap<>();
    private final Predicate<String> held;
    private boolean told;

    DrawnRegistry(Logger log) {
        this(log, Boolean.getBoolean(WRITTEN_THIS_RUN) ? Map.of() : readAtStart(), DrawnRegistry::probe);
    }

    /** A registry built from {@code atStart}, holding what {@code held} says. For tests. */
    DrawnRegistry(Logger log, Map<String, String> atStart, Predicate<String> held) {
        this.log = log;
        this.atStart = Map.copyOf(atStart);
        this.held = held;
    }

    /** Whether any page could turn without the server this run: false until a restart has read the datapack. */
    boolean instantPossible() {
        return !atStart.isEmpty();
    }

    /**
     * Whether a player's client holds {@code content} as {@code id}: it was the
     * file when the server started, and the registry really has the id (a pack
     * the world DISABLED is on disk and not in it, and a {@code show_dialog} to
     * an id the registry lacks stops the dialog holding it from opening).
     */
    boolean registered(String id, String content) {
        String before = id == null ? null : atStart.get(id);
        if (before == null || !before.equals(content)) return false;
        return inRegistry.computeIfAbsent(id, held::test);
    }

    private static boolean probe(String id) {
        try {
            DialogPackets.decode("{\"type\":\"minecraft:notice\",\"title\":\"\",\"action\":{\"label\":\"\","
                    + "\"action\":{\"type\":\"minecraft:show_dialog\",\"dialog\":\"" + id + "\"}}}");
            return true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return false;
        }
    }

    // ------------------------------------------------------------- the rules

    /** The registry id of a drawn dialog's page ({@code studio:<x>[.<p>]}), or null when it would not be a valid one. */
    static String registryId(String drawnId, String pageKey) {
        int colon = drawnId.indexOf(':');
        if (colon <= 0 || !pageKey.startsWith("studio:")) return null;
        String id = NAMESPACE + ":" + drawnId.substring(0, colon) + "/" + drawnId.substring(colon + 1) + "/" + pageKey.substring("studio:".length());
        id = id.toLowerCase(Locale.ROOT);
        return ID.matcher(id).matches() && !id.contains("..") ? id : null;
    }

    /**
     * Whether a page has anything only the server can fill in as it is shown:
     * placeholders, "show when", a sorted box or scrolled list, list rows, live
     * bars, or the player's own items. Such a page is never turned to from the
     * registry. The one rule the files and the turns both go by.
     */
    static boolean servedOnly(String json) {
        return DialogPlaceholders.any(json) || DialogConditions.any(json) || DialogSorts.any(json)
                || DialogRows.any(json) || DialogBars.any(json) || DialogItems.perPlayer(json);
    }

    /**
     * {@code json} with every page link whose page {@code to} names turned into
     * a {@code show_dialog} by that id: a body click's {@code run_command}
     * becomes {@code {"action":"show_dialog","dialog":<id>}}, a footer button's
     * {@code {"type":"minecraft:show_dialog","dialog":<id>}}. The string itself
     * when nothing is swapped, so a dialog with no such link is byte for byte
     * what it was. Deterministic: the file and a player's copy are compared as text.
     */
    static String swap(String json, Function<String, String> to) {
        if (json == null || !json.contains("dialogclick")) return json;
        JsonElement root;
        try {
            root = JsonParser.parseString(json);
        } catch (JsonParseException | IllegalStateException e) {
            return json;
        }
        return swapIn(root, to) ? GSON.toJson(root) : json;
    }

    private static boolean swapIn(JsonElement element, Function<String, String> to) {
        boolean changed = false;
        if (element.isJsonArray()) {
            for (JsonElement child : element.getAsJsonArray()) changed |= swapIn(child, to);
            return changed;
        }
        if (!element.isJsonObject()) return false;
        JsonObject obj = element.getAsJsonObject();
        String target = linkIn(obj);
        String id = target == null ? null : to.apply(target);
        if (id != null) {
            obj.remove("command");
            if (obj.has("action")) obj.addProperty("action", "show_dialog");
            else obj.addProperty("type", "minecraft:show_dialog");
            obj.addProperty("dialog", id);
            return true;
        }
        for (Map.Entry<String, JsonElement> entry : obj.entrySet()) changed |= swapIn(entry.getValue(), to);
        return changed;
    }

    /** The page an object's click turns to, when the object is a page link. */
    private static String linkIn(JsonObject obj) {
        JsonElement command = obj.get("command");
        if (command == null || !command.isJsonPrimitive() || !command.getAsJsonPrimitive().isString()) return null;
        JsonElement kindEl = obj.has("action") ? obj.get("action") : obj.get("type");
        String kind = kindEl != null && kindEl.isJsonPrimitive() ? kindEl.getAsString() : null;
        if (!"run_command".equals(kind) && !"minecraft:run_command".equals(kind)) return null;
        Matcher m = PAGE_LINK.matcher(command.getAsString().trim());
        return m.matches() ? m.group(1).toLowerCase(Locale.ROOT) : null;
    }

    /**
     * A page as its file holds it: its links to the dialog's other pages with
     * nothing per-player in them turned into {@code show_dialog}s. What a
     * player's copy is compared against.
     */
    static String fileContent(String drawnId, String json, Map<String, String> pages) {
        return swap(json, page -> pages.containsKey(page) && !servedOnly(pages.get(page)) ? registryId(drawnId, page) : null);
    }

    /**
     * The pages of a drawn dialog a player's client can turn to by itself: every
     * page with nothing per-player in it, all or nothing — the registry's pages
     * link to each other, so one stale copy would be a page the player should
     * not see. Empty whenever that cannot be shown.
     */
    Set<String> instantPages(String drawnId, Map<String, String> pages) {
        if (!instantPossible()) return Set.of();
        // Fixed for a loaded dialog (its pages, what the server started with and
        // the registry never change), and worked out from every page's JSON: once.
        Known known = instant.get(drawnId);
        if (known != null && known.pages == pages) return known.reach;
        Set<String> reach = work(drawnId, pages);
        instant.put(drawnId, new Known(pages, reach));
        return reach;
    }

    private record Known(Map<String, String> pages, Set<String> reach) {}

    private final Map<String, Known> instant = new ConcurrentHashMap<>();

    private Set<String> work(String drawnId, Map<String, String> pages) {
        Set<String> out = new java.util.LinkedHashSet<>();
        for (Map.Entry<String, String> page : pages.entrySet()) {
            if (servedOnly(page.getValue())) continue;
            String id = registryId(drawnId, page.getKey());
            if (id == null || !registered(id, fileContent(drawnId, page.getValue(), pages))) return Set.of();
            out.add(page.getKey());
        }
        // A page on its own turns to nothing.
        return out.size() < 2 ? Set.of() : Set.copyOf(out);
    }

    // ------------------------------------------------------------- the files

    private static Map<String, String> readAtStart() {
        try {
            List<World> worlds = Bukkit.getWorlds();
            if (worlds.isEmpty()) return Map.of();
            Path data = DataPackFolder.of(worlds.get(0), PACK).resolve("data");
            Path dialogs = data.resolve(NAMESPACE).resolve("dialog");
            if (!Files.isDirectory(dialogs)) return Map.of();
            List<Path> files;
            try (java.util.stream.Stream<Path> found = Files.walk(dialogs)) {
                files = found.filter(Files::isRegularFile).toList();
            }
            Map<String, String> out = new HashMap<>();
            for (Path file : files) {
                String path = dialogs.relativize(file).toString().replace('\\', '/');
                if (!path.endsWith(".json")) continue;
                out.put(NAMESPACE + ":" + path.substring(0, path.length() - 5), new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
            }
            return Map.copyOf(out);
        } catch (IOException | RuntimeException e) {
            return Map.of();
        }
    }

    /**
     * Writes every drawn dialog's pages with nothing per-player in them, by
     * drawn id then page, into the main world's datapack folder. A page the
     * game cannot read is left out (it still opens as itself).
     */
    void write(Map<String, Map<String, String>> drawn) {
        List<World> worlds = Bukkit.getWorlds();
        if (worlds.isEmpty()) return;
        // Nothing is written where the server's codec cannot vet it (Spigot):
        // there a page it would refuse would stop the server starting, and the
        // registry cannot be asked about it either, so no page could turn instantly.
        try {
            DialogPackets.decode(NEUTRAL);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return;
        }
        // Absolute and normalized: DataPackFolder may answer .\world\..., and a file
        // named here must equal the same file found by walking the folder, or the
        // tidy-up below takes every page just written for one that is gone.
        Path root = DataPackFolder.of(worlds.get(0), PACK).toAbsolutePath().normalize();
        Path folder = root.resolve("data").resolve(NAMESPACE).resolve("dialog");
        boolean changed;
        try {
            Map<Path, String> plain = new LinkedHashMap<>();
            Map<Path, String> linked = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, String>> dialog : drawn.entrySet()) {
                // Only the pages the game will read: a link to one left out would stop the server starting.
                Map<String, String> readable = new LinkedHashMap<>();
                for (Map.Entry<String, String> page : dialog.getValue().entrySet()) {
                    if (servedOnly(page.getValue()) || registryId(dialog.getKey(), page.getKey()) == null) continue;
                    String problem = DialogPackets.refusal(page.getValue());
                    if (problem == null) readable.put(page.getKey(), page.getValue());
                    else log.warning("Leaving " + dialog.getKey() + " " + page.getKey() + " out of " + PACK + ": the game will not read it (" + problem + ").");
                }
                for (Map.Entry<String, String> page : readable.entrySet()) {
                    String id = registryId(dialog.getKey(), page.getKey());
                    Path file = folder.resolve(id.substring(NAMESPACE.length() + 1) + ".json").normalize();
                    if (!file.startsWith(folder.normalize())) continue;
                    plain.put(file, page.getValue());
                    linked.put(file, fileContent(dialog.getKey(), page.getValue(), readable));
                }
            }
            if (plain.isEmpty() && !Files.isDirectory(root)) return;
            Files.createDirectories(folder);
            changed = writeIfDifferent(root.resolve("pack.mcmeta"),
                    DataPackMeta.mcmeta("Dialog Engine's drawn dialog pages. Generated: edits are overwritten.", DIALOG_PACK_FORMAT));
            // Every page gets a file, as it is, before anything names it: a write cut short leaves no link dangling.
            for (Map.Entry<Path, String> entry : plain.entrySet()) {
                Files.createDirectories(entry.getKey().getParent());
                if (!Files.isRegularFile(entry.getKey())) {
                    Files.write(entry.getKey(), entry.getValue().getBytes(StandardCharsets.UTF_8));
                    changed = true;
                }
            }
            for (Map.Entry<Path, String> entry : linked.entrySet()) changed |= writeIfDifferent(entry.getKey(), entry.getValue());
            changed |= removeOthers(folder, linked.keySet());
        } catch (IOException | RuntimeException e) {
            log.warning("Could not write " + PACK + ": " + e.getMessage());
            return;
        }
        if (changed) {
            System.setProperty(WRITTEN_THIS_RUN, "true");
            if (!told) {
                told = true;
                log.info("Drawn dialog pages were written to " + root + ". After the next restart their pages turn "
                        + "without waiting for the server.");
            }
        }
    }

    private static boolean writeIfDifferent(Path path, String content) throws IOException {
        if (Files.isRegularFile(path) && new String(Files.readAllBytes(path), StandardCharsets.UTF_8).equals(content)) return false;
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
        return true;
    }

    /** Deletes files for pages that are gone: each first made to name nothing, then all deleted. */
    private static boolean removeOthers(Path folder, Set<Path> keep) throws IOException {
        if (!Files.isDirectory(folder)) return false;
        List<Path> gone = new ArrayList<>();
        try (java.util.stream.Stream<Path> found = Files.walk(folder)) {
            found.filter(Files::isRegularFile).filter(path -> !keep.contains(path)).forEach(gone::add);
        }
        for (Path path : gone) writeIfDifferent(path, NEUTRAL);
        for (Path path : gone) Files.deleteIfExists(path);
        return !gone.isEmpty();
    }
}
