package ai.resourcepack.dialogs.core.drawn;

import ai.resourcepack.dialogruntime.DialogItemIcons;
import ai.resourcepack.dialogruntime.DialogItems;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ItemPicturesTest {

    private static final String FONT = "assets/minecraft/font/dialog_items_0.json";
    private static final String FONT_JSON = """
            {"providers":[{"type":"space","advances":{}},
            {"type":"bitmap","file":"minecraft:font/dialog_items.png","height":16,"ascent":7,"chars":["\\ue000"]}]}""";

    @TempDir
    Path dir;

    private static void put(Map<String, byte[]> files, String path, String text) {
        files.put(path, text.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] png(int w, int h, int argb) throws IOException {
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < h; y++) for (int x = 0; x < w; x++) img.setRGB(x, y, argb);
        var out = new java.io.ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    /** Half a picture: the left half coloured, the right clear. */
    private static byte[] leftHalf(int argb) throws IOException {
        BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 8; x++) img.setRGB(x, y, argb);
        var out = new java.io.ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    /** A Nexo-like pack: a paper whose custom model data picks a layered tool or a 3D block; an item_model ruby. */
    private Path pack() throws IOException {
        Map<String, byte[]> f = new TreeMap<>();
        put(f, "pack.mcmeta", "{\"pack\":{\"pack_format\":46,\"description\":\"\"},\"overlays\":{\"entries\":["
                + "{\"formats\":[22,34],\"directory\":\"old\"},{\"formats\":[46,99],\"directory\":\"new\"}]}}");
        put(f, "assets/minecraft/items/paper.json", """
                {"model":{"type":"minecraft:range_dispatch","property":"minecraft:custom_model_data","entries":[
                  {"threshold":1001,"model":{"type":"minecraft:model","model":"shop:item/tool"}},
                  {"threshold":1002,"model":{"type":"minecraft:model","model":"shop:block/crate"}}],
                 "fallback":{"type":"minecraft:model","model":"minecraft:item/paper"}}}""");
        put(f, "assets/shop/models/item/tool.json", """
                {"parent":"minecraft:item/handheld","textures":{"layer0":"shop:item/handle","layer1":"shop:item/head"}}""");
        put(f, "assets/shop/models/block/crate.json", """
                {"parent":"minecraft:block/cube_all","textures":{"all":"shop:block/crate"}}""");
        f.put("assets/shop/textures/item/handle.png", png(16, 16, 0xFF0000FF));
        f.put("assets/shop/textures/item/head.png", leftHalf(0xFFFF0000));
        // The ruby, defined only in the overlay a new client reads, and differently in an old one.
        put(f, "new/assets/nexo/items/ruby.json", """
                {"model":{"type":"minecraft:select","property":"minecraft:display_context",
                  "cases":[{"when":"gui","model":{"type":"minecraft:model","model":"nexo:item/ruby_icon"}}],
                  "fallback":{"type":"minecraft:model","model":"nexo:item/ruby_3d"}}}""");
        put(f, "old/assets/nexo/items/ruby.json", "{\"model\":{\"type\":\"minecraft:model\",\"model\":\"nexo:item/wrong\"}}");
        put(f, "assets/nexo/models/item/ruby_icon.json", "{\"parent\":\"item/generated\",\"textures\":{\"layer0\":\"nexo:item/ruby\"}}");
        // An animated strip of two frames: the first is green.
        BufferedImage strip = new BufferedImage(16, 32, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 32; y++) for (int x = 0; x < 16; x++) strip.setRGB(x, y, y < 16 ? 0xFF00FF00 : 0xFFFFFFFF);
        var out = new java.io.ByteArrayOutputStream();
        ImageIO.write(strip, "png", out);
        f.put("assets/nexo/textures/item/ruby.png", out.toByteArray());
        Path zip = dir.resolve("Nexo").resolve("pack").resolve("pack.zip");
        Files.createDirectories(zip.getParent());
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(zip))) {
            for (var e : f.entrySet()) {
                z.putNextEntry(new ZipEntry(e.getKey()));
                z.write(e.getValue());
                z.closeEntry();
            }
        }
        return zip;
    }

    private static ItemPictures.Facts paper(float cmd) {
        return new ItemPictures.Facts("minecraft:paper", null, List.of(cmd), List.of(), List.of());
    }

    @Test
    void findsThePacksInOtherPluginsFolders() throws IOException {
        Path zip = pack();
        Files.createDirectories(dir.resolve("Other"));
        Files.writeString(dir.resolve("Other").resolve("notes.zip"), "not a zip");
        List<Path> found = ItemPictures.locate(dir.resolve("DialogEngine"), List.of(dir.resolve("Nexo"), dir.resolve("Other")));
        assertEquals(List.of(zip), found);
    }

    @Test
    void drawsALayeredToolAndAddsItToEveryIconFont() throws IOException {
        Path zip = pack();
        Map<String, byte[]> files = new TreeMap<>();
        put(files, FONT, FONT_JSON);
        ItemPictures pictures = new ItemPictures();
        ItemPictures.Built built = pictures.build(files, List.of(zip), Logger.getAnonymousLogger());

        // The tool and the ruby are drawn; the crate is a pile of cubes, and paper is the game's own.
        assertEquals(2, built.drawn(), built.toString());
        String tool = pictures.glyph(paper(1001));
        assertNotNull(tool);
        assertTrue(tool.charAt(0) >= ItemPictures.FIRST, tool);
        assertNull(pictures.glyph(paper(1002)), "a 3D model has no flat picture");
        // Below every threshold: the game's own paper, which is the vanilla icon.
        assertEquals(String.valueOf(DialogItemIcons.glyph("paper")), pictures.glyph(paper(5)));

        String ruby = pictures.glyph(new ItemPictures.Facts("minecraft:paper", "nexo:ruby", List.of(), List.of(), List.of()));
        assertNotNull(ruby, "the gui case of the new overlay's definition");
        assertFalse(ruby.equals(tool));
        assertNull(pictures.glyph(new ItemPictures.Facts("minecraft:paper", "nexo:missing", List.of(), List.of(), List.of())));

        // The font gained a provider at the sheet's height and ascent, naming both characters.
        JsonObject font = JsonParser.parseString(new String(files.get(FONT), StandardCharsets.UTF_8)).getAsJsonObject();
        JsonObject mine = font.getAsJsonArray("providers").get(2).getAsJsonObject();
        assertEquals(ItemPictures.SHEET_REF, mine.get("file").getAsString());
        assertEquals(7, mine.get("ascent").getAsInt());
        assertEquals(16, mine.get("height").getAsInt());
        String row = mine.getAsJsonArray("chars").get(0).getAsString();
        assertEquals(ItemPictures.COLUMNS, row.length());
        assertTrue(row.indexOf(tool.charAt(0)) >= 0 && row.indexOf(ruby.charAt(0)) >= 0);

        // The sheet: the tool's head (red, left half) over its handle (blue), every cell 16 wide.
        BufferedImage sheet = ImageIO.read(new ByteArrayInputStream(files.get(ItemPictures.SHEET)));
        int t = tool.charAt(0) - ItemPictures.FIRST;
        int ox = (t % ItemPictures.COLUMNS) * 16;
        int oy = (t / ItemPictures.COLUMNS) * 16;
        assertEquals(0xFFFF0000, sheet.getRGB(ox + 2, oy + 8));
        assertEquals(0xFF0000FF, sheet.getRGB(ox + 12, oy + 8));
        int r = ruby.charAt(0) - ItemPictures.FIRST;
        assertEquals(0xFF00FF00, sheet.getRGB((r % ItemPictures.COLUMNS) * 16 + 4, (r / ItemPictures.COLUMNS) * 16 + 12),
                "an animation's first frame");
    }

    @Test
    void addsNothingWithoutAnIconFont() throws IOException {
        Path zip = pack();
        Map<String, byte[]> files = new TreeMap<>();
        ItemPictures pictures = new ItemPictures();
        assertEquals(0, pictures.build(files, List.of(zip), Logger.getAnonymousLogger()).drawn());
        assertTrue(files.isEmpty());
        assertNull(pictures.glyph(paper(1001)));
    }

    @Test
    void readsAPackFolderToo() throws IOException {
        Path root = dir.resolve("Owner").resolve("mypack");
        Files.createDirectories(root.resolve("assets/minecraft/items"));
        Files.createDirectories(root.resolve("assets/minecraft/models/item"));
        Files.createDirectories(root.resolve("assets/minecraft/textures/item"));
        Files.writeString(root.resolve("pack.mcmeta"), "{\"pack\":{\"pack_format\":46,\"description\":\"\"}}");
        Files.writeString(root.resolve("assets/minecraft/items/stick.json"), """
                {"model":{"type":"minecraft:select","property":"minecraft:custom_model_data",
                  "cases":[{"when":"wand","model":{"type":"minecraft:model","model":"item/wand",
                    "tints":[{"type":"minecraft:constant","value":-16711936}]}}],
                  "fallback":{"type":"minecraft:model","model":"item/stick"}}}""");
        Files.writeString(root.resolve("assets/minecraft/models/item/wand.json"), "{\"parent\":\"item/handheld\",\"textures\":{\"layer0\":\"item/wand\"}}");
        try (OutputStream o = Files.newOutputStream(root.resolve("assets/minecraft/textures/item/wand.png"))) {
            o.write(png(32, 32, 0xFFFFFFFF));
        }
        List<Path> found = ItemPictures.locate(dir.resolve("DialogEngine"), List.of(dir.resolve("Owner")));
        assertEquals(List.of(root), found);
        Map<String, byte[]> files = new TreeMap<>();
        put(files, FONT, FONT_JSON);
        ItemPictures pictures = new ItemPictures();
        assertEquals(1, pictures.build(files, found, Logger.getAnonymousLogger()).drawn());
        String wand = pictures.glyph(new ItemPictures.Facts("minecraft:stick", null, List.of(), List.of(), List.of("wand")));
        assertNotNull(wand);
        BufferedImage sheet = ImageIO.read(new ByteArrayInputStream(files.get(ItemPictures.SHEET)));
        assertEquals(0xFF00FF00, sheet.getRGB(5, 5), "a white texture under a constant green tint, fitted from 32 to 16");
        assertEquals(String.valueOf(DialogItemIcons.glyph("stick")),
                pictures.glyph(new ItemPictures.Facts("minecraft:stick", null, List.of(), List.of(), List.of("other"))));
    }

    /** A folder pack whose {@code stick} definition is {@code definition}, with two flat parts, a blade and a gem. */
    private Path partsPack(String name, String definition) throws IOException {
        Path root = dir.resolve(name).resolve("pack");
        Files.createDirectories(root.resolve("assets/minecraft/items"));
        Files.createDirectories(root.resolve("assets/shop/models/item"));
        Files.createDirectories(root.resolve("assets/shop/textures/item"));
        Files.writeString(root.resolve("pack.mcmeta"), "{\"pack\":{\"pack_format\":46,\"description\":\"\"}}");
        Files.writeString(root.resolve("assets/minecraft/items/stick.json"), definition);
        for (String part : List.of("blade", "gem", "hilt")) {
            Files.writeString(root.resolve("assets/shop/models/item/" + part + ".json"),
                    "{\"parent\":\"item/handheld\",\"textures\":{\"layer0\":\"shop:item/" + part + "\"}}");
        }
        Files.write(root.resolve("assets/shop/textures/item/blade.png"), png(16, 16, 0xFF0000FF));
        Files.write(root.resolve("assets/shop/textures/item/gem.png"), leftHalf(0xFFFF0000));
        Files.write(root.resolve("assets/shop/textures/item/hilt.png"), png(16, 16, 0xFF00FF00));
        return root;
    }

    private static ItemPictures.Facts stick(String... strings) {
        return new ItemPictures.Facts("minecraft:stick", null, List.of(), List.of(), List.of(strings));
    }

    @Test
    void drawsEveryPartOfACompositeOverTheOneBefore() throws IOException {
        // RP Engine's item made of parts: a composite of selects on custom model data strings.
        Path root = partsPack("RPEngine", """
                {"model":{"type":"minecraft:composite","models":[
                  {"type":"minecraft:select","property":"minecraft:custom_model_data","index":0,
                    "cases":[{"when":"blade","model":{"type":"minecraft:model","model":"shop:item/blade"}},
                             {"when":"hilt","model":{"type":"minecraft:model","model":"shop:item/hilt"}}],
                    "fallback":{"type":"minecraft:model","model":"shop:item/blade"}},
                  {"type":"minecraft:model","model":"shop:item/gem"}]}}""");
        Map<String, byte[]> files = new TreeMap<>();
        put(files, FONT, FONT_JSON);
        ItemPictures pictures = new ItemPictures();
        assertEquals(3, pictures.build(files, List.of(root), Logger.getAnonymousLogger()).drawn());

        String blade = pictures.glyph(stick("blade"));
        assertNotNull(blade);
        assertEquals(3, blade.length(), "two parts and a step back between them: " + blade);
        assertEquals(DialogItems.BACK, blade.charAt(1));
        assertTrue(blade.charAt(0) >= ItemPictures.FIRST && blade.charAt(2) >= ItemPictures.FIRST);
        assertFalse(blade.charAt(0) == blade.charAt(2));
        String hilt = pictures.glyph(stick("hilt"));
        assertFalse(hilt.charAt(0) == blade.charAt(0), "the string picks the first part");
        assertEquals(blade.charAt(2), hilt.charAt(2), "the gem is the same part on both");
        assertEquals(blade, pictures.glyph(stick()), "no string: the fallback, still with its gem");
    }

    @Test
    void theNewestCopyOfAPackIsReadFirst() throws IOException {
        Path old = partsPack("Old", "{\"model\":{\"type\":\"minecraft:model\",\"model\":\"shop:item/blade\"}}");
        Path fresh = partsPack("New", "{\"model\":{\"type\":\"minecraft:model\",\"model\":\"shop:item/gem\"}}");
        Files.setLastModifiedTime(old.resolve("pack.mcmeta"), java.nio.file.attribute.FileTime.fromMillis(1_000_000L));
        try (var walk = Files.walk(old)) {
            for (Path p : (Iterable<Path>) walk::iterator) Files.setLastModifiedTime(p, java.nio.file.attribute.FileTime.fromMillis(1_000_000L));
        }
        List<Path> found = ItemPictures.locate(dir.resolve("DialogEngine"), List.of(dir.resolve("Old"), dir.resolve("New")));
        assertEquals(List.of(fresh, old), found);
    }

    @Test
    void theServerPropertiesPackComesAfterItemPacksAndBeforeOtherPlugins() throws IOException {
        Path other = pack();
        Path own = dir.resolve("DialogEngine");
        Path chosen = partsPack("DialogEngine/item-packs", "{\"model\":{\"type\":\"minecraft:model\",\"model\":\"shop:item/gem\"}}");
        Path server = ServerPack.file(own);
        Files.createDirectories(server.getParent());
        Files.copy(other, server);
        assertEquals(List.of(chosen, server, other), ItemPictures.locate(own, server, List.of(dir.resolve("Nexo"))));
        // Not downloaded (or switched off): nothing in its place.
        assertEquals(List.of(chosen, other), ItemPictures.locate(own, null, List.of(dir.resolve("Nexo"))));
    }

    // ------------------------------------------------------------------ /de item

    private ItemPictures built(Path... packs) {
        Map<String, byte[]> files = new TreeMap<>();
        put(files, FONT, FONT_JSON);
        ItemPictures pictures = new ItemPictures();
        pictures.build(files, List.of(packs), Logger.getAnonymousLogger(), p -> p.getFileName().toString());
        return pictures;
    }

    private static String all(ItemPictures.Explanation e) {
        return e.verdict() + "\n" + String.join("\n", e.steps());
    }

    @Test
    void explainsADrawnItemAndTheBranchThatPickedIt() throws IOException {
        ItemPictures.Explanation e = built(pack()).explain(paper(1001));
        assertTrue(e.drawn(), all(e));
        assertEquals("Drawn.", e.verdict());
        String text = all(e);
        assertTrue(text.contains("assets/minecraft/items/paper.json from pack.zip"), text);
        assertTrue(text.contains("range_dispatch on custom model data float 0 (1001.0): the entry at 1001.0"), text);
        assertTrue(text.contains("Model shop:item/tool: drawn"), text);
    }

    @Test
    void explainsWhyA3DModelIsAQuestionMark() throws IOException {
        ItemPictures.Explanation e = built(pack()).explain(paper(1002));
        assertFalse(e.drawn());
        assertTrue(e.verdict().startsWith("Question mark: a 3D model"), all(e));
    }

    @Test
    void explainsAnItemNoPackDefines() throws IOException {
        ItemPictures.Explanation e = built(pack()).explain(
                new ItemPictures.Facts("minecraft:diamond_sword", null, List.of(7f), List.of(), List.of()));
        assertFalse(e.drawn());
        assertTrue(e.verdict().contains("no pack read has assets/minecraft/items/diamond_sword.json"), all(e));
    }

    @Test
    void pointsAtOverridesThatNewClientsNoLongerRead() throws IOException {
        Path root = dir.resolve("Legacy").resolve("pack");
        Files.createDirectories(root.resolve("assets/minecraft/models/item"));
        Files.writeString(root.resolve("pack.mcmeta"), "{\"pack\":{\"pack_format\":34,\"description\":\"\"}}");
        Files.writeString(root.resolve("assets/minecraft/models/item/diamond_sword.json"), """
                {"parent":"item/handheld","textures":{"layer0":"item/diamond_sword"},
                 "overrides":[{"predicate":{"custom_model_data":7},"model":"item/ruby_sword"}]}""");
        ItemPictures.Explanation e = built(root).explain(
                new ItemPictures.Facts("minecraft:diamond_sword", null, List.of(7f), List.of(), List.of()));
        assertFalse(e.drawn());
        assertTrue(all(e).contains("\"overrides\""), all(e));
        assertTrue(all(e).contains("1.21.4"), all(e));
    }

    @Test
    void explainsAPlainItemAndAnIdleIndex() throws IOException {
        ItemPictures pictures = new ItemPictures();
        ItemPictures.Explanation plain = pictures.explain(new ItemPictures.Facts("minecraft:stone", null, List.of(), List.of(), List.of()));
        assertTrue(plain.drawn());
        // No drawing with item slots: nothing is read, and it says so.
        pictures.build(new TreeMap<>(), List.of(pack()), Logger.getAnonymousLogger());
        ItemPictures.Explanation idle = pictures.explain(paper(1001));
        assertFalse(idle.drawn());
        assertTrue(idle.verdict().contains("no drawn dialog"), all(idle));
        // An icon font, but no pack anywhere.
        Map<String, byte[]> files = new TreeMap<>();
        put(files, FONT, FONT_JSON);
        pictures.build(files, List.of(), Logger.getAnonymousLogger());
        assertTrue(pictures.explain(paper(1001)).verdict().contains("found no resource pack"));
    }

    @Test
    void explainsACompositeWithAPartMissingItsTexture() throws IOException {
        Path root = partsPack("Parts", """
                {"model":{"type":"minecraft:composite","models":[
                  {"type":"minecraft:model","model":"shop:item/blade"},
                  {"type":"minecraft:model","model":"shop:item/gone"}]}}""");
        Files.writeString(root.resolve("assets/shop/models/item/gone.json"),
                "{\"parent\":\"item/generated\",\"textures\":{\"layer0\":\"shop:item/gone\"}}");
        ItemPictures.Explanation e = built(root).explain(stick("any"));
        assertTrue(e.drawn(), all(e));
        assertTrue(e.verdict().startsWith("Drawn, but 1 of its 2 parts"), all(e));
        assertTrue(all(e).contains("Model shop:item/gone: its texture shop:item/gone (layer0) is in no pack read"), all(e));
    }
}
