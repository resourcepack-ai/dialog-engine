package ai.resourcepack.dialogs.core.drawn;

import ai.resourcepack.dialogruntime.DialogHiddenButton;
import ai.resourcepack.dialogruntime.DialogShaderRevision;
import ai.resourcepack.common.host.PackUploader;
import ai.resourcepack.common.scheduler.Tasks;
import ai.resourcepack.common.shader.ShaderClashes;
import ai.resourcepack.common.shader.ShaderWatch;
import ai.resourcepack.dialogs.core.Engine;
import ai.resourcepack.dialogs.core.placeholder.Text;
import ai.resourcepack.dialogs.core.platform.Platform;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * The resource pack drawn dialogs are drawn with: every drawn dialog's pack
 * files in one zip, put on ResourcePack AI's pack host (the default,
 * {@code pack.host: upload}), served to players by a small built-in web server,
 * or exported for a server that ships its own pack.
 *
 * <p>Sent as an ADDITIONAL pack (1.20.3+), under an id of its own, so it sits
 * beside whatever pack the server already sends rather than replacing it. Only
 * built when there is a drawn dialog at all: a server that never uses
 * {@code /de edit} is never asked to download anything.
 */
public final class DrawnPack {

    /** The namespace the sample drawn dialogs are written into. */
    static final String SAMPLES = "samples";

    private static final UUID PACK_ID = UUID.nameUUIDFromBytes("dialogengine:drawn".getBytes(StandardCharsets.UTF_8));

    private final Engine engine;
    private volatile byte[] zip;
    private volatile String sha1;
    /** Upload: the SHA-1 of the pack the pack host has, so its link can be sent. */
    private volatile String hosted;
    /** Upload: the SHA-1 whose upload failed, which this server serves meanwhile. */
    private volatile String failed;
    /** Upload: players a drawn dialog waits on while the pack is still going up; sent it once it is there. */
    private final java.util.Set<UUID> awaitingUpload = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private java.util.concurrent.ScheduledExecutorService uploads;
    private PackUploader uploader;
    private Served server;
    private int servedPort = -1;
    private String servedBind;
    /** Whether a drawn dialog other than the samples and plugins' ({@link DrawnInstall}) is here, which is what sends the pack on join. */
    private boolean ownDialogs;
    /** Whether a drawn dialog opens straight from the Quick Actions key, which also sends the pack on join. */
    private volatile boolean onKey;
    /** Players sent the pack since they joined, whatever they made of it so far. */
    private final java.util.Set<UUID> offered = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** What our pack's label is, in what the shader merge says. */
    private static final String LABEL = "Dialog Engine's drawn dialog pack";
    /** The oldest pack format this plugin runs on: 1.21.7's. Nothing older is merged for. */
    private static final int MIN_FORMAT = 64;

    /** Other plugins' core shaders, and the text shader merged into this pack. See {@link ShaderWatch}. */
    private ShaderWatch shaders;
    /** Whether the pack as built carries another plugin's text shader merged in, so has to land above theirs. */
    private boolean merged;
    /** The pack's own shaders as last built, before anything was merged in: what a plugin of ours above this one reads. */
    private volatile Map<String, String> ownShaders = Map.of();
    /** Whether, at the last build, a plugin of ours above this one said its pack draws this one's shaders too. */
    private boolean carriedAbove;
    /** Whether the pack as built replaces any core shader. */
    private volatile boolean holdsShaders;
    /** Where the last build read the drawings from, for a rebuild when the other plugins' packs change. */
    private File lastRoot;
    /** Whether the last build was asked for the hidden button's shader, for the same rebuild. */
    private boolean lastHiddenButtons;
    /** Other plugins' item pictures, for a drawing's live item slots. See {@link ItemPictures}. */
    private final ItemPictures pictures = new ItemPictures();
    /** What the packs read for them were when last built, so a change to one builds again. */
    private String picturesFingerprint = "";
    /** Whether this start has asked for the server.properties pack yet. See {@link ServerPack}. */
    private boolean serverPackFetched;

    public DrawnPack(Engine engine) {
        this.engine = engine;
    }

    /** Made on first use: the engine makes this before it has its plugin. */
    private synchronized ShaderWatch shaders() {
        if (shaders != null) return shaders;
        shaders = new ShaderWatch(engine.plugin(), new ShaderWatch.Host() {
            @Override
            public String displayName() {
                return "Dialog Engine";
            }

            @Override
            public String permission() {
                return "dialogengine.shaders";
            }

            @Override
            public boolean mergeEnabled() {
                return engine.plugin().getConfig().getBoolean("shaders.merge", true);
            }

            @Override
            public boolean notifyPlayers() {
                return engine.plugin().getConfig().getBoolean("shaders.notify-players", true);
            }

            @Override
            public void say(Player player, String line) {
                Engine.tell(player, "<#3670f8>Dialog Engine</#3670f8> <dark_gray>»</dark_gray> <gray>"
                        + Text.MM.escapeTags(line));
            }
        });
        return shaders;
    }

    /**
     * Reads the other plugins' packs again a while after startup, and builds
     * this one again if what they hold changed: a plugin that builds its pack
     * as it enables (after this one) may have changed it since the first read.
     */
    public void watchLater(long delayTicks) {
        shaders().scanLater(delayTicks, changed -> {
            if (lastRoot == null) return;
            if (changed) {
                rebuild();
                return;
            }
            // A plugin that writes its pack after enabling (ItemsAdder's zip) changes the pictures too.
            rebuildIfPacksChanged();
        });
    }

    /**
     * Builds again when the packs item pictures are read from are not what the
     * last build read. Finding them walks every plugin's folder (up to 20,000
     * entries each), so it is done off the global thread, which on a big
     * server it would hold for a second or more. Global thread.
     */
    private void rebuildIfPacksChanged() {
        if (lastRoot == null || !itemPicturesOn()) return;
        Path own = engine.plugin().getDataFolder().toPath();
        Path server = serverPack();
        List<Path> others = otherFolders();
        String before = picturesFingerprint;
        Tasks.async(engine.plugin(), () -> {
            String now = ItemPictures.fingerprint(ItemPictures.locate(own, server, others));
            if (!now.equals(before) && engine.plugin().isEnabled()) {
                Tasks.global(engine.plugin(), () -> {
                    if (lastRoot != null && before.equals(picturesFingerprint)) rebuild();
                });
            }
        });
    }

    /** Whether the server.properties pack is read for item pictures. */
    private boolean serverPackOn() {
        return cfg().getBoolean("item-pictures-server-pack", true);
    }

    /** Where the copy of the server.properties pack is, when it is read at all. */
    private Path serverPack() {
        return serverPackOn() ? ServerPack.file(engine.plugin().getDataFolder().toPath()) : null;
    }

    /**
     * Downloads the pack server.properties sends, once a start, off the
     * server's threads, and builds again if that changed what the pictures
     * are read from. See {@link ServerPack}.
     */
    private void fetchServerPack() {
        if (serverPackFetched || !serverPackOn()) return;
        serverPackFetched = true;
        String url;
        String sha1;
        try {
            url = engine.plugin().getServer().getResourcePack();
            sha1 = engine.plugin().getServer().getResourcePackHash();
        } catch (RuntimeException | LinkageError e) {
            return;
        }
        Path own = engine.plugin().getDataFolder().toPath();
        String agent = "DialogEngine/" + engine.plugin().getDescription().getVersion();
        java.util.logging.Logger log = engine.plugin().getLogger();
        Tasks.async(engine.plugin(), () -> {
            ServerPack.Result result = ServerPack.fetch(url, sha1, own, agent);
            switch (result.outcome()) {
                case DOWNLOADED -> log.info("Downloaded the pack server.properties sends, to draw its items in item slots."
                        + (result.message() != null ? " Note: " + result.message() + "." : ""));
                case FAILED -> log.warning("Could not download the pack server.properties sends, to draw its items in item slots: "
                        + result.message() + ". Put the zip in " + engine.plugin().getDataFolder().getName() + "/item-packs/ instead.");
                default -> {
                    // Nothing new to say.
                }
            }
            if ((result.outcome() == ServerPack.Outcome.DOWNLOADED || result.outcome() == ServerPack.Outcome.REMOVED)
                    && engine.plugin().isEnabled()) {
                Tasks.global(engine.plugin(), this::rebuildIfPacksChanged);
            }
        });
    }

    private void rebuild() {
        String before = sha1;
        build(lastRoot, lastHiddenButtons);
        // Built again and the same pack: nobody is sent it a second time, which is a loading screen for nothing.
        if (!java.util.Objects.equals(before, sha1)) sendAll();
    }

    /** The pack's own core shaders and metadata, path to text, as built: empty with no pack. */
    public Map<String, String> ownShaders() {
        return ownShaders;
    }

    /**
     * Another plugin of ours changed its shaders, or whether it carries ours:
     * the pack is built again when that changes what goes into it.
     */
    public void siblingsChanged() {
        if (lastRoot == null) return;
        boolean changed = shaders().scanNow();
        if (changed || carriedAbove != ai.resourcepack.common.shader.SiblingPacks.carriedAbove(engine.plugin())) rebuild();
    }

    /** Takes what the pack's own shaders are now, and tells our other plugins when that is not what they last read. */
    private void ownShaders(Map<String, String> now) {
        if (now.equals(ownShaders)) return;
        ownShaders = now;
        ai.resourcepack.common.shader.SiblingPacks.changed(engine.plugin());
    }

    /** Where a live item slot finds the picture of another plugin's item. */
    public ItemPictures pictures() {
        return pictures;
    }

    private boolean itemPicturesOn() {
        return cfg().getBoolean("item-pictures", true);
    }

    /**
     * Every resource pack on the server to read items from: {@code item-packs/},
     * the server.properties pack, then every other plugin's folder.
     */
    private List<Path> itemPacks() {
        return ItemPictures.locate(engine.plugin().getDataFolder().toPath(), serverPack(), otherFolders());
    }

    /** A pack as the console and {@code /de item} name it: the server.properties copy, or where it is under plugins/. */
    private String label(Path pack) {
        Path server = serverPack();
        if (server != null && pack.equals(server)) return "the server.properties pack";
        Path plugins = engine.plugin().getDataFolder().toPath().getParent();
        try {
            if (plugins != null && pack.startsWith(plugins)) return plugins.relativize(pack).toString().replace('\\', '/');
        } catch (RuntimeException ignored) {
            // Somewhere else: its whole path.
        }
        return pack.toString();
    }

    /** Up to five packs by name, and how many more: a console line, not a listing. */
    private static String few(List<String> packs) {
        if (packs.size() <= 5) return String.join(", ", packs);
        return String.join(", ", packs.subList(0, 5)) + " and " + (packs.size() - 5) + " more";
    }

    /** Why a live item slot draws this stack as it does: {@code /de item}. */
    public ItemPictures.Explanation explainItem(org.bukkit.inventory.ItemStack stack) {
        ItemPictures.Explanation e = pictures.explain(stack);
        // Off, a build leaves the pictures empty: say so, rather than what an empty index would.
        if (itemPicturesOn() || e.drawn() || e.steps().isEmpty()) return e;
        return new ItemPictures.Explanation(false,
                "Question mark: pack.item-pictures is false in config.yml, so other plugins' items are not drawn.", e.steps().subList(0, 1));
    }

    /** Every other plugin's data folder. */
    private List<Path> otherFolders() {
        List<Path> others = new ArrayList<>();
        for (Plugin other : engine.plugin().getServer().getPluginManager().getPlugins()) {
            if (other != engine.plugin()) others.add(other.getDataFolder().toPath());
        }
        return others;
    }

    /** Draws other plugins' items into the icon fonts, when a drawing shows a player's items. */
    private void addItemPictures(Map<String, byte[]> files) {
        if (!itemPicturesOn() || files.keySet().stream().noneMatch(n -> ItemPictures.ICON_FONT.matcher(n).matches())) {
            pictures.build(Map.of(), List.of(), engine.plugin().getLogger());
            picturesFingerprint = "";
            return;
        }
        // The server.properties pack, once a start: its copy from an earlier start is read now,
        // and a new one builds again when it lands.
        fetchServerPack();
        List<Path> packs = itemPacks();
        picturesFingerprint = ItemPictures.fingerprint(packs);
        try {
            ItemPictures.Built built = pictures.build(files, packs, engine.plugin().getLogger(), this::label);
            if (built.found() > 0) {
                engine.plugin().getLogger().info("Drawn dialogs show " + built.drawn() + " items from other packs in item slots"
                        + (built.drawn() < built.found() ? " (" + (built.found() - built.drawn()) + " more did not fit)" : "")
                        + ", read from " + built.packs().size() + " pack" + (built.packs().size() == 1 ? "" : "s")
                        + ": " + few(built.packs()) + ". /de item, holding an item, says how it is drawn.");
            } else {
                // Said, because the result is otherwise only a question mark in a slot.
                engine.plugin().getLogger().info("Drawn dialogs found no custom item pictures to show in item slots ("
                        + (built.packs().isEmpty() ? "no resource pack in item-packs/, from server.properties or in other plugins' folders"
                                : "read " + few(built.packs()) + ", none with a flat item")
                        + "). Put the pack your players get in " + engine.plugin().getDataFolder().getName()
                        + "/item-packs/ to show its items; /de item, holding one, says why it is a question mark.");
            }
        } catch (RuntimeException | LinkageError e) {
            engine.plugin().getLogger().warning("Could not draw other plugins' items for drawn dialogs: " + e);
        }
    }

    /** Whether the pack carries another plugin's text shader merged in, so must reach a player after theirs. */
    public boolean merged() {
        return merged && zip != null;
    }

    /**
     * Whether this pack leaves {@code plugin}'s drawing: it replaces no shader
     * at all (a plugin of ours above this one has them), or it is above that
     * plugin's (MC GUI's) with its shaders merged in.
     */
    public boolean carries(String plugin) {
        return !holdsShaders || shaders().carries(plugin);
    }

    /** Whether the pack as built replaces any core shader. */
    public boolean holdsShaders() {
        return holdsShaders;
    }

    /** Whether a plugin of ours that sits above this one (RP Engine) is here. */
    private boolean higherSibling() {
        int mine = ai.resourcepack.common.shader.SiblingPacks.rank(engine.plugin().getName());
        for (Plugin other : engine.plugin().getServer().getPluginManager().getPlugins()) {
            if (other.isEnabled() && ai.resourcepack.common.shader.SiblingPacks.rank(other.getName()) > mine) return true;
        }
        return false;
    }

    /** Tells a player who has just joined what was merged and what clashes, if they may hear it. */
    public void tellOnJoin(Player player) {
        shaders().onJoin(player);
    }

    private org.bukkit.configuration.ConfigurationSection cfg() {
        var c = engine.plugin().getConfig().getConfigurationSection("pack");
        return c != null ? c : engine.plugin().getConfig().createSection("pack");
    }

    /**
     * Builds the zip from every drawn dialog's {@code pack/} folder, and, when
     * {@code hiddenButtons}, the shader that hides a YAML dialog's
     * {@code hide-button} ({@link DialogHiddenButton}). Null when there is nothing to draw.
     */
    public void build(File drawnRoot, boolean hiddenButtons) {
        lastRoot = drawnRoot;
        lastHiddenButtons = hiddenButtons;
        // Before anything is built: another plugin's text shader is merged into
        // this pack, so a player is sent this one pack and nothing after it.
        shaders().scanNow();
        Map<String, byte[]> files = new TreeMap<>();
        JsonArray overlays = new JsonArray();
        int format = 0;
        int min = Integer.MAX_VALUE;
        int max = 0;
        boolean own = false;
        Map<String, Map<Integer, Integer>> moves = DrawnGlyphs.moves(drawnRoot);
        File[] namespaces = drawnRoot.listFiles(File::isDirectory);
        if (namespaces != null) {
            for (File ns : namespaces) {
                File[] dirs = ns.listFiles(File::isDirectory);
                if (dirs == null) continue;
                for (File dir : dirs) {
                    Path pack = dir.toPath().resolve("pack");
                    if (!Files.isDirectory(pack)) continue;
                    if (!ns.getName().equalsIgnoreCase(SAMPLES) && !DrawnInstall.shipped(ns.toPath())) own = true;
                    try (var walk = Files.walk(pack)) {
                        for (Path p : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
                            String name = pack.relativize(p).toString().replace('\\', '/');
                            byte[] bytes = Files.readAllBytes(p);
                            if (name.equals("pack.mcmeta")) {
                                JsonObject meta = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
                                JsonObject packObj = meta.getAsJsonObject("pack");
                                int f = packObj.get("pack_format").getAsInt();
                                format = Math.max(format, f);
                                min = Math.min(min, packObj.has("min_format") ? major(packObj.get("min_format")) : f);
                                max = Math.max(max, packObj.has("max_format") ? major(packObj.get("max_format")) : f);
                                if (meta.has("overlays")) {
                                    for (JsonElement e : meta.getAsJsonObject("overlays").getAsJsonArray("entries")) {
                                        if (!overlays.contains(e)) overlays.add(e);
                                        JsonObject o = e.getAsJsonObject();
                                        if (o.has("min_format")) min = Math.min(min, major(o.get("min_format")));
                                        if (o.has("max_format")) max = Math.max(max, major(o.get("max_format")));
                                    }
                                }
                                continue;
                            }
                            if (name.equals("pack.png")) continue;
                            Map<Integer, Integer> move = moves.get(ns.getName() + "/" + dir.getName());
                            if (move != null && name.equals(DrawnGlyphs.DEFAULT_FONT)) {
                                JsonObject font = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
                                bytes = DrawnGlyphs.moveFont(font, move).toString().getBytes(StandardCharsets.UTF_8);
                            }
                            files.merge(name, bytes, (had, mine) -> combine(name, had, mine));
                        }
                    } catch (IOException | RuntimeException e) {
                        engine.plugin().getLogger().warning("Drawn dialog pack " + ns.getName() + "/" + dir.getName() + " could not be read: " + e.getMessage());
                    }
                }
            }
        }
        if (hiddenButtons) {
            // Studio's own copy, at the paths a drawing's pack carries it, so the
            // newer revision stays whichever came first (combine).
            for (DialogHiddenButton.Overlay overlay : DialogHiddenButton.overlays()) {
                JsonObject entry = new JsonObject();
                JsonObject range = new JsonObject();
                range.addProperty("min_inclusive", overlay.minFormat());
                range.addProperty("max_inclusive", overlay.maxFormat());
                entry.add("formats", range);
                entry.addProperty("min_format", overlay.minFormat());
                entry.addProperty("max_format", overlay.maxFormat());
                entry.addProperty("directory", overlay.directory());
                boolean declared = false;
                for (JsonElement e : overlays) {
                    declared |= e.isJsonObject() && e.getAsJsonObject().has("directory")
                            && overlay.directory().equals(e.getAsJsonObject().get("directory").getAsString());
                }
                if (!declared) overlays.add(entry);
                min = Math.min(min, overlay.minFormat());
                max = Math.max(max, overlay.maxFormat());
            }
            for (var file : DialogHiddenButton.files().entrySet()) {
                files.merge(file.getKey(), file.getValue(), (had, mine) -> combine(file.getKey(), had, mine));
            }
            format = Math.max(format, MIN_FORMAT);
        }
        ownDialogs = own;
        addItemPictures(files);
        if (files.isEmpty()) {
            zip = null;
            sha1 = null;
            holdsShaders = false;
            ownShaders(Map.of());
            return;
        }
        JsonObject packObj = new JsonObject();
        packObj.addProperty("pack_format", format);
        if (min != Integer.MAX_VALUE) {
            JsonObject supported = new JsonObject();
            supported.addProperty("min_inclusive", Math.min(min, format));
            supported.addProperty("max_inclusive", Math.max(max, format));
            packObj.add("supported_formats", supported);
            packObj.addProperty("min_format", Math.min(min, format));
            packObj.addProperty("max_format", Math.max(max, format));
        }
        packObj.addProperty("description", "Dialog Engine: drawn dialogs");
        JsonObject meta = new JsonObject();
        meta.add("pack", packObj);
        if (!overlays.isEmpty()) {
            JsonObject o = new JsonObject();
            o.add("entries", overlays);
            meta.add("overlays", o);
        }
        files.put("pack.mcmeta", meta.toString().getBytes(StandardCharsets.UTF_8));
        // A drawn dialog's live player heads replace the game's text shader,
        // as a HUD plugin's pack (BetterHud's) often does too, and a client
        // keeps one copy. Merged into this pack where it can be, said where not.
        Map<String, byte[]> withMerge = shaders().merge(LABEL, files, MIN_FORMAT).orElse(null);
        // Whether it has to reach a player after another pack: only one it took shaders from.
        Map<String, byte[]> zipped = withMerge != null ? withMerge : files;
        // A plugin of ours above this one (RP Engine) reads these and puts them
        // in its own pack. Once it says it has them all, this pack goes without:
        // then the two replace nothing in common, and neither is ever sent again
        // to get above the other. Until it does, only a stage this pack holds
        // alone comes out (the live head's vertex shader): over RP Engine's pair
        // it does not compile on 26.3, and the client drops the pack.
        ownShaders(ai.resourcepack.common.shader.SiblingPacks.shaderFiles(files));
        carriedAbove = ai.resourcepack.common.shader.SiblingPacks.carriedAbove(engine.plugin());
        if (carriedAbove) {
            zipped = ai.resourcepack.common.shader.MergedShaders.withoutCoreShaders(zipped);
        } else if (higherSibling()) {
            zipped = ai.resourcepack.common.shader.MergedShaders.withoutLoneStages(zipped);
        }
        holdsShaders = ai.resourcepack.common.shader.MergedShaders.hasCoreShaders(zipped);
        // Whether it has to reach a player after another pack: only one it took shaders from.
        merged = withMerge != null && holdsShaders && shaders().aboveOthers();
        shaders().check(Map.of(LABEL, ShaderClashes.inFiles(zipped)));
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream out = new ZipOutputStream(bytes)) {
                for (var entry : zipped.entrySet()) {
                    ZipEntry z = new ZipEntry(entry.getKey());
                    z.setTime(0);
                    out.putNextEntry(z);
                    out.write(entry.getValue());
                    out.closeEntry();
                }
            }
            zip = bytes.toByteArray();
            sha1 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(zip));
        } catch (Exception e) {
            zip = null;
            sha1 = null;
            engine.plugin().getLogger().warning("Could not build the drawn dialog pack: " + e.getMessage());
        }
        if (uploading()) {
            upload();
            return;
        }
        // The samples and plugins' alone are not a reason to open a port: that waits for the first one opened.
        if (ownDialogs || server != null) serve();
    }

    // ------------------------------------------------------------------ the pack host

    /**
     * How it reaches players: {@code pack.host} when the config says, else
     * {@code serve} for a server that set {@code public-host} before there was a
     * choice (it opened a port for this), else {@code upload}.
     */
    private boolean uploading() {
        if (!cfg().getBoolean("send", true) || !cfg().getString("url", "").isBlank()) return false;
        if (cfg().contains("host", true)) return !cfg().getString("host", "upload").equalsIgnoreCase("serve");
        return cfg().getString("public-host", "").isBlank();
    }

    /** Puts the pack as built now on the pack host, off the server thread, then sends it to whoever waits for it. */
    private synchronized void upload() {
        byte[] bytes = zip;
        String sum = sha1;
        if (bytes == null || sum == null || sum.equals(hosted)) return;
        if (uploads == null) {
            uploads = Executors.newSingleThreadScheduledExecutor(daemon("DialogEngine pack upload"));
            uploader = new PackUploader(PackUploader.HOST, "DialogEngine/" + engine.plugin().getDescription().getVersion());
            // Keeps the pack on the host, which forgets one nobody has touched for 30 days, and tries a failed upload again.
            uploads.scheduleWithFixedDelay(() -> {
                String now = sha1;
                byte[] current = zip;
                if (now != null && current != null) ensure(now, current);
            }, PackUploader.TOUCH_HOURS, PackUploader.TOUCH_HOURS, TimeUnit.HOURS);
        }
        uploads.execute(() -> ensure(sum, bytes));
    }

    private void ensure(String sum, byte[] bytes) {
        try {
            uploader.ensure(sum, bytes, "the drawn dialog pack");
            boolean wasFailing = sum.equals(failed);
            hosted = sum;
            if (wasFailing) {
                failed = null;
                engine.plugin().getLogger().info("The drawn dialog pack is on packs.resourcepack.ai now: players are sent it from there.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (java.io.IOException | RuntimeException e) {
            if (sum.equals(hosted)) return; // There for weeks yet; the next touch is soon enough.
            if (!sum.equals(failed)) {
                failed = sum;
                engine.plugin().getLogger().warning("Could not put the drawn dialog pack on packs.resourcepack.ai (" + e.getMessage()
                        + "), so this server serves it on port " + cfg().getInt("port", 8165) + " meanwhile. The upload is tried again every "
                        + PackUploader.TOUCH_HOURS + " hours.");
            }
        }
        if (!sum.equals(sha1)) return;
        for (UUID id : java.util.List.copyOf(awaitingUpload)) {
            Player player = Bukkit.getPlayer(id);
            awaitingUpload.remove(id);
            if (player == null) continue;
            try {
                Tasks.on(engine.plugin(), player, () -> {
                    if (player.isOnline() && !send(player)) refusedBeforeSent(player);
                });
            } catch (IllegalStateException | IllegalArgumentException disabled) {
                return;
            }
        }
    }

    /** A player a drawn dialog waited on, who could not be sent the pack after all: they are shown it as it is. */
    private void refusedBeforeSent(Player player) {
        engine.packStatus(player, PACK_ID, "FAILED_DOWNLOAD");
    }

    /**
     * Two dialogs' copies of one file. Fonts and language files are made of
     * entries, and each dialog's are wanted: a font's providers are put
     * together (the first to define a character keeps it, as in the game), a
     * language file's keys likewise. Anything else is the same file in every
     * drawing (a shader, the button sprites), and the last read is kept.
     */
    private static byte[] combine(String name, byte[] had, byte[] mine) {
        // A dialog's overlay shader: the newest copy, not the last read — an older
        // drawing's copy lacks fixes a newer one has (DialogShaderRevision).
        if (DialogShaderRevision.applies(name)) return DialogShaderRevision.pick(had, mine);
        if (java.util.Arrays.equals(had, mine) || !name.endsWith(".json")) return mine;
        try {
            JsonObject a = JsonParser.parseString(new String(had, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject b = JsonParser.parseString(new String(mine, StandardCharsets.UTF_8)).getAsJsonObject();
            if (name.matches("assets/[^/]+/font/[^/]+\\.json") &&a.has("providers") && b.has("providers")) {
                JsonArray providers = a.getAsJsonArray("providers");
                for (JsonElement p : b.getAsJsonArray("providers")) if (!providers.contains(p)) providers.add(p);
                return a.toString().getBytes(StandardCharsets.UTF_8);
            }
            if (name.matches("assets/[^/]+/lang/[^/]+\\.json")) {
                for (var e : b.entrySet()) if (!a.has(e.getKey())) a.add(e.getKey(), e.getValue());
                return a.toString().getBytes(StandardCharsets.UTF_8);
            }
        } catch (RuntimeException e) {
            // Not JSON after all: kept as the last one read, as before.
        }
        return mine;
    }

    private static int major(JsonElement e) {
        return e.isJsonArray() ? e.getAsJsonArray().get(0).getAsInt() : e.getAsInt();
    }

    public boolean present() {
        return zip != null;
    }

    /** Writes the zip to {@code drawn-pack.zip}, for a server that merges it into its own pack. */
    public File export() throws IOException {
        File out = new File(engine.plugin().getDataFolder(), "drawn-pack.zip");
        Files.write(out.toPath(), zip);
        return out;
    }

    // ------------------------------------------------------------------ serving

    /** Whether this server serves the pack itself: serve, or an upload that failed. */
    private boolean hosting() {
        if (!cfg().getBoolean("send", true) || !cfg().getString("url", "").isBlank()) return false;
        return !uploading() || (sha1 != null && sha1.equals(failed));
    }

    /** Downloads served at once; more wait in a short queue, and past that are turned away. */
    private static final int THREADS = 4;
    private static final int QUEUE = 32;
    /** How long a client gets to send its request, and to take the whole pack. */
    private static final int REQUEST_TIMEOUT_MS = 10_000;
    private static final long DOWNLOAD_TIMEOUT_MS = 120_000;

    /**
     * Serves the zip over plain HTTP: one GET (or HEAD) per connection, then
     * closed. Small and strict on purpose, because anybody on the internet can
     * reach it: a fixed number of downloads at once, a queue that turns the
     * rest away, ten seconds to send a request and two minutes to take the
     * pack, so a slow or idle connection holds one worker for a bounded time
     * and never the server.
     */
    private synchronized void serve() {
        if (zip == null || !hosting()) return;
        int port = cfg().getInt("port", 8165);
        String bind = cfg().getString("bind", "").trim();
        if (server != null && servedPort == port && bind.equals(servedBind)) return;
        stop();
        try {
            ServerSocket socket = new ServerSocket();
            socket.setReuseAddress(true);
            socket.bind(bind.isEmpty() ? new InetSocketAddress(port) : new InetSocketAddress(bind, port), 50);
            ThreadPoolExecutor workers = new ThreadPoolExecutor(THREADS, THREADS, 30, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(QUEUE), daemon("DialogEngine pack"), new ThreadPoolExecutor.AbortPolicy());
            ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(daemon("DialogEngine pack watchdog"));
            Served served = new Served(socket, workers, watchdog);
            server = served;
            Thread acceptor = daemon("DialogEngine pack server").newThread(() -> accept(served));
            acceptor.start();
            servedPort = port;
            servedBind = bind;
            engine.plugin().getLogger().info("Serving the drawn dialog pack on port " + port + " as " + url());
            if (cfg().getString("public-host", "").isBlank() && Bukkit.getIp().isBlank()) {
                engine.plugin().getLogger().warning("pack.public-host is blank, so players are sent 127.0.0.1, which only works for a player on this "
                        + "machine. Set public-host, or set pack.host to upload.");
            }
        } catch (IOException | RuntimeException e) {
            server = null;
            engine.plugin().getLogger().warning("Could not serve the drawn dialog pack on port " + port + ": " + e.getMessage()
                    + ". Set pack.port, or pack.url to a pack you host yourself.");
        }
    }

    private record Served(ServerSocket socket, ThreadPoolExecutor workers, ScheduledExecutorService watchdog) {
        void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // closing anyway
            }
            workers.shutdownNow();
            watchdog.shutdownNow();
        }
    }

    private static ThreadFactory daemon(String name) {
        return r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        };
    }

    private void accept(Served s) {
        while (!s.socket().isClosed()) {
            Socket client;
            try {
                client = s.socket().accept();
            } catch (IOException e) {
                if (s.socket().isClosed()) return;
                continue;
            }
            try {
                s.workers().execute(() -> answer(s, client));
            } catch (RejectedExecutionException full) {
                closeQuietly(client);
            }
        }
    }

    private void answer(Served s, Socket client) {
        // Whatever happens, the connection is closed when its time is up: a
        // write blocked on a client that stopped reading ends with it.
        ScheduledFuture<?> deadline = s.watchdog().schedule(() -> closeQuietly(client), DOWNLOAD_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        try (client) {
            client.setSoTimeout(REQUEST_TIMEOUT_MS);
            String request = readHead(new java.io.BufferedInputStream(client.getInputStream()));
            OutputStream out = client.getOutputStream();
            String[] line = request == null ? new String[0] : request.split(" ");
            boolean head = line.length >= 2 && line[0].equals("HEAD");
            byte[] body = zip;
            if (line.length < 2 || !(head || line[0].equals("GET"))) {
                out.write("HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            } else if (body == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            } else {
                out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/zip\r\nContent-Length: " + body.length
                        + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                if (!head) out.write(body);
            }
            out.flush();
        } catch (IOException ignored) {
            // A client that went away, or ran out of time.
        } finally {
            deadline.cancel(false);
        }
    }

    /** The request line, after reading the headers up to the blank line; null when there is none. At most 8 KB. */
    private static String readHead(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder();
        String first = null;
        int total = 0;
        int c;
        while ((c = in.read()) >= 0) {
            if (++total > 8192) return null;
            if (c == '\n') {
                String l = line.toString().strip();
                if (l.isEmpty()) return first;
                if (first == null) first = l;
                line.setLength(0);
            } else {
                line.append((char) c);
            }
        }
        return first;
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // already closed
        }
    }

    /** Where players download it from. */
    public String url() {
        String configured = cfg().getString("url", "");
        if (!configured.isBlank()) return configured;
        if (uploading() && sha1 != null && sha1.equals(hosted)) return PackUploader.HOST + "/h/" + sha1 + ".zip";
        String host = cfg().getString("public-host", "");
        if (host.isBlank()) host = Bukkit.getIp().isBlank() ? "127.0.0.1" : Bukkit.getIp();
        return "http://" + host + ":" + cfg().getInt("port", 8165) + "/drawn-" + sha1 + ".zip";
    }

    /**
     * Whether a player joining is sent it. Not when the only drawn dialogs are
     * the samples and those plugins ship: a server that has never made one of
     * its own does not ask every player to download a pack, and their pack is
     * sent when one is opened ({@link #needs}). Always when one of them is on
     * the Quick Actions key: the key opens a copy the player already holds, and
     * without the pack it is a screen of missing glyphs.
     */
    public boolean onJoin() {
        return ownDialogs || onKey;
    }

    /** Whether a drawn dialog opens straight from the Quick Actions key ({@link #onJoin}). */
    public void onKey(boolean direct) {
        onKey = direct;
    }

    /** Whether showing a player a drawn dialog has to wait for the pack to reach them first. */
    public boolean needs(Player player) {
        return zip != null && cfg().getBoolean("send", true) && !offered.contains(player.getUniqueId());
    }

    /** The player declined it or could not load it: the next drawn dialog they open offers it again. */
    public void refused(Player player) {
        offered.remove(player.getUniqueId());
    }

    public void forget(Player player) {
        offered.remove(player.getUniqueId());
    }

    public static boolean isPack(UUID id) {
        return PACK_ID.equals(id);
    }

    /**
     * Sends it to a player, beside any pack the server already sends. False
     * when it was not sent: there is none, sending is off, or this server was
     * to serve it and could not (the console has said why).
     */
    public boolean send(Player player) {
        if (zip == null || !cfg().getBoolean("send", true)) return false;
        if (uploading() && !sha1.equals(hosted) && !sha1.equals(failed)) {
            // Still going up: sent the moment it is there (see ensure).
            offered.add(player.getUniqueId());
            awaitingUpload.add(player.getUniqueId());
            upload();
            return true;
        }
        serve();
        if (hosting() && server == null) return false;
        offered.add(player.getUniqueId());
        try {
            // Added beside the server's own pack, never replacing it.
            String prompt = Platform.legacy(Text.MM.deserialize(cfg().getString("prompt", "<gray>This server's menus are drawn with a small resource pack.")));
            player.addResourcePack(PACK_ID, url(), HexFormat.of().parseHex(sha1), prompt, cfg().getBoolean("required", false));
        } catch (RuntimeException e) {
            engine.plugin().getLogger().warning("Could not send the drawn dialog pack to " + player.getName() + ": " + e.getMessage());
            offered.remove(player.getUniqueId());
            return false;
        }
        return true;
    }

    /** Whether this player has been sent it since they joined. */
    public boolean sentTo(Player player) {
        return offered.contains(player.getUniqueId());
    }

    /**
     * Takes it off a player and sends it again, so it lands on top of
     * whatever they hold now. For after another plugin's pack reached them: a
     * plugin that sends with {@code setResourcePack} (BetterHud does) takes
     * every other pack off the player first, and one that stacks lands above.
     * Cached by the client, so a reload rather than a download.
     */
    public boolean resend(Player player) {
        if (zip == null || !offered.contains(player.getUniqueId())) return false;
        try {
            player.removeResourcePack(PACK_ID);
        } catch (RuntimeException e) {
            // Nothing to take off: send it anyway.
        }
        return send(player);
    }

    /** After a rebuild: everybody, or (samples only) whoever has it already. */
    public void sendAll() {
        for (Player p : Bukkit.getOnlinePlayers()) if (ownDialogs || offered.contains(p.getUniqueId())) send(p);
    }

    public synchronized void stop() {
        if (uploads != null) uploads.shutdownNow();
        uploads = null;
        awaitingUpload.clear();
        if (server != null) server.close();
        server = null;
        servedPort = -1;
        servedBind = null;
    }
}
