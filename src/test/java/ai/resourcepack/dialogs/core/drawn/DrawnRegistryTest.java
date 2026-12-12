package ai.resourcepack.dialogs.core.drawn;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Drawn pages the client turns to by itself (RP Engine's InstantPagesTest, for
 * Dialog Engine): a link becomes a {@code show_dialog} only when the registry's
 * copy of every page with nothing per-player in it is exactly what was written,
 * and the file and the comparison agree byte for byte.
 */
class DrawnRegistryTest {

    private static final String DRAWN = "server:menu";

    /** A page whose body and footer button both turn to {@code targets[0]}, as DrawnDialogs stores it. */
    private static String page(String text, String... targets) {
        StringBuilder extra = new StringBuilder();
        for (String target : targets) {
            if (extra.length() > 0) extra.append(',');
            extra.append("{\"text\":\"x\",\"click_event\":{\"action\":\"run_command\",\"command\":\"/dialogclick page ")
                    .append(target).append("\"}}");
        }
        return "{\"type\":\"minecraft:notice\",\"title\":\"t\",\"body\":[{\"type\":\"minecraft:plain_message\","
                + "\"contents\":{\"text\":\"" + text + "\",\"extra\":[" + extra + ",{\"text\":\"buy\",\"click_event\":"
                + "{\"action\":\"run_command\",\"command\":\"/dialogclick act 0\"}}]}}],"
                + "\"action\":{\"label\":\"Next\",\"action\":{\"type\":\"minecraft:run_command\",\"command\":\"/dialogclick page "
                + targets[0] + "\"}}}";
    }

    private static final String MENU = page("Pick one", "studio:menu.b");
    private static final String B = page("Plain words", "studio:menu", "studio:menu.c");
    /** Says the player's name, so only the server can draw it. */
    private static final String C = page("Hello {player}", "studio:menu");

    private static Map<String, String> pages() {
        Map<String, String> all = new LinkedHashMap<>();
        all.put("studio:menu", MENU);
        all.put("studio:menu.b", B);
        all.put("studio:menu.c", C);
        return all;
    }

    /** The datapack as a restart would have read it. */
    private static Map<String, String> written(Map<String, String> pages) {
        Map<String, String> out = new LinkedHashMap<>();
        pages.forEach((key, json) -> {
            if (!DrawnRegistry.servedOnly(json)) out.put(DrawnRegistry.registryId(DRAWN, key), DrawnRegistry.fileContent(DRAWN, json, pages));
        });
        return out;
    }

    private static DrawnRegistry registry(Map<String, String> onDisk, boolean held) {
        return new DrawnRegistry(Logger.getAnonymousLogger(), onDisk, id -> held);
    }

    @Test
    void aPageIsNamedUnderOurNamespace() {
        assertEquals("dialogengine:server/menu/menu.b", DrawnRegistry.registryId(DRAWN, "studio:menu.b"));
        assertEquals("dialogengine:server/menu/menu", DrawnRegistry.registryId(DRAWN, "studio:menu"));
        assertNull(DrawnRegistry.registryId(DRAWN, "menu.b"));
    }

    @Test
    void aBodyClickAndAFooterButtonBothBecomeShowDialog() {
        JsonObject swapped = JsonParser.parseString(DrawnRegistry.swap(MENU, p -> DrawnRegistry.registryId(DRAWN, p))).getAsJsonObject();
        JsonObject footer = swapped.getAsJsonObject("action").getAsJsonObject("action");
        assertEquals("minecraft:show_dialog", footer.get("type").getAsString());
        assertEquals("dialogengine:server/menu/menu.b", footer.get("dialog").getAsString());
        JsonObject body = swapped.getAsJsonArray("body").get(0).getAsJsonObject().getAsJsonObject("contents")
                .getAsJsonArray("extra").get(0).getAsJsonObject().getAsJsonObject("click_event");
        assertEquals("show_dialog", body.get("action").getAsString());
        assertFalse(body.has("command"));
        // An action click is left as it is.
        assertTrue(DrawnRegistry.swap(MENU, p -> "dialogengine:x/y/z").contains("/dialogclick act 0"));
    }

    @Test
    void aPageIdIsMatchedWholeNeverAsAPrefix() {
        String swapped = DrawnRegistry.swap(B, p -> p.equals("studio:menu") ? DrawnRegistry.registryId(DRAWN, p) : null);
        assertTrue(swapped.contains("/dialogclick page studio:menu.c"), "studio:menu matched inside studio:menu.c");
    }

    @Test
    void nothingToSwapIsTheSameString() {
        assertSame(MENU, DrawnRegistry.swap(MENU, p -> null));
    }

    @Test
    void aPageWithAPlaceholderIsServedOnlyAndKeepsItsRoundTrip() {
        assertTrue(DrawnRegistry.servedOnly(C));
        assertFalse(DrawnRegistry.servedOnly(B));
        String file = DrawnRegistry.fileContent(DRAWN, B, pages());
        assertTrue(file.contains("dialogengine:server/menu/menu\""));
        assertTrue(file.contains("/dialogclick page studio:menu.c"), "a link to a page only the server can draw stays a click");
    }

    @Test
    void everyPlainPageTurnsInstantlyOnceARestartHasReadThem() {
        DrawnRegistry registry = registry(written(pages()), true);
        assertEquals(Set.of("studio:menu", "studio:menu.b"), registry.instantPages(DRAWN, pages()));
    }

    @Test
    void noRestartSinceMeansNoInstantPages() {
        assertTrue(registry(Map.of(), true).instantPages(DRAWN, pages()).isEmpty());
    }

    @Test
    void oneStalePageMeansNone() {
        Map<String, String> edited = pages();
        edited.put("studio:menu.b", page("Edited words", "studio:menu", "studio:menu.c"));
        // The server started with the old files; the dialog was sent again since.
        assertTrue(registry(written(pages()), true).instantPages(DRAWN, edited).isEmpty());
    }

    @Test
    void aRegistryWithoutThePageMeansNone() {
        // On disk, but the world has the pack disabled.
        assertTrue(registry(written(pages()), false).instantPages(DRAWN, pages()).isEmpty());
    }

    @Test
    void aDialogOfOnePageTurnsToNothing() {
        Map<String, String> one = Map.of("studio:menu", page("Alone", "studio:menu"));
        assertTrue(registry(written(one), true).instantPages(DRAWN, one).isEmpty());
    }
}
