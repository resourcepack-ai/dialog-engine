package ai.resourcepack.dialogs.core.text;

import ai.resourcepack.common.text.MessagesFile;
import ai.resourcepack.dialogs.core.placeholder.Text;
import ai.resourcepack.dialogs.core.platform.Platform;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.Plugin;

import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * Every word the engine says, out of {@code messages.yml} and nowhere in the
 * code; a line the server's copy does not have is the English one from the jar.
 * {@code players} is what somebody using a dialog is told, {@code commands}
 * what {@code /de} answers, {@code items} what {@code /de item} finds,
 * {@code problems} what can be wrong with a dialog and {@code console} the log.
 *
 * <p>MiniMessage, with {@code {name}} placeholders filled from the pairs each
 * call passes. A value is escaped before it goes in, unless it is
 * {@link #markup}.
 */
public final class Messages {

    /** Where the words were before they had a file of their own. */
    private static final Map<String, String> MOVED = Map.of(
            "messages", "players", "validation-format", "players.validation-format");

    private Messages() {
    }

    /** Reads the server's messages.yml. Before config.yml, which older versions kept the words in. */
    public static void load(Plugin plugin) {
        ai.resourcepack.common.text.Messages.format(UnaryOperator.identity(), Text.MM::escapeTags);
        MessagesFile.load(plugin.getDataFolder().toPath(), MOVED, plugin.getLogger()::warning);
    }

    /** A message as MiniMessage, by its whole key. */
    public static String get(String key, Object... values) {
        return ai.resourcepack.common.text.Messages.get(key, values);
    }

    /** A value that is MiniMessage itself, to go into a message as it is. */
    public static Object markup(String miniMessage) {
        return ai.resourcepack.common.text.Messages.markup(miniMessage);
    }

    /** Sends a message, unless the server has emptied it. */
    public static void tell(CommandSender to, String key, Object... values) {
        String text = get(key, values);
        if (!text.isEmpty()) Platform.send(to, Text.MM.deserialize(text));
    }

    /** One of {@code items} or {@code problems} as plain words, to go into another message as a value. */
    public static String line(String key, Object... values) {
        return Platform.plain(Text.MM.deserialize(get(key, values)));
    }

    /** A line for the console. */
    public static String console(String key, Object... values) {
        return get("console." + key, values);
    }
}
