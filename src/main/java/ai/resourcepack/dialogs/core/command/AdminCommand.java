package ai.resourcepack.dialogs.core.command;

import ai.resourcepack.common.scheduler.Tasks;
import ai.resourcepack.dialogs.core.Engine;
import ai.resourcepack.dialogs.core.Session;
import ai.resourcepack.dialogs.core.drawn.DrawnDialogs;
import ai.resourcepack.dialogs.core.placeholder.Text;
import ai.resourcepack.dialogs.core.platform.Platform;
import ai.resourcepack.dialogs.core.yaml.Defs.DialogDef;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code /dialogengine} ({@code /de}): list, open, var, info, edit, pack, item, reload.
 *
 * <p>The command itself needs nothing: each subcommand checks its own
 * {@code dialogengine.<subcommand>} (see {@link #permissionFor}), and opening a
 * dialog on somebody else also needs {@code dialogengine.open.others}.
 * {@code dialogengine.admin} is a parent in plugin.yml that grants them all,
 * never a node this class checks.
 */
public final class AdminCommand implements TabExecutor {

    /** Every subcommand, in the order help and tab-completion show them. */
    public static final List<String> SUBCOMMANDS = List.of("list", "open", "var", "info", "edit", "pack", "item", "reload");

    /** What running {@code /de <sub>} needs. */
    public static String permissionFor(String sub) {
        return "dialogengine." + sub;
    }

    /** What opening a dialog on a player other than yourself needs, on top of {@code dialogengine.open}. */
    public static final String OPEN_OTHERS = "dialogengine.open.others";

    /** What changing a player other than yourself's setting needs, on top of {@code dialogengine.var}. */
    public static final String VAR_OTHERS = "dialogengine.var.others";

    /** The subcommands that run on Folia's global region rather than the region of whoever typed them. */
    private static final List<String> GLOBAL = List.of("reload", "edit", "pack");

    private final Engine engine;

    public AdminCommand(Engine engine) {
        this.engine = engine;
    }

    private void say(CommandSender to, String mini) {
        Platform.send(to, Text.MM.deserialize("<#3670f8>Dialog Engine</#3670f8> <dark_gray>»</dark_gray> <gray>" + mini));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        if (SUBCOMMANDS.contains(sub) && !sender.hasPermission(permissionFor(sub))) {
            say(sender, "<red>You need " + permissionFor(sub) + " for that.");
            return true;
        }
        if (GLOBAL.contains(sub) && !Tasks.global()) {
            // Folia, typed by a player (on their region): these read and write
            // the whole server's dialogs, so they run on the global region.
            Tasks.global(engine.plugin(), () -> onCommand(sender, command, label, args));
            return true;
        }
        switch (sub) {
            case "reload" -> {
                engine.drawn.notifyNext(sender);
                engine.reload();
                List<String> problems = engine.problems();
                say(sender, "Loaded <white>" + engine.ids().size() + "</white> dialogs"
                        + (problems.isEmpty() ? "." : ", with <yellow>" + problems.size() + "</yellow> problems:"));
                for (String p : problems) Platform.send(sender, Text.MM.deserialize("<yellow> - </yellow><gray>" + Text.MM.escapeTags(p)));
                int stale = engine.drawn.staleCount();
                if (stale > 0) say(sender, "Redrawing <white>" + stale + "</white> drawn dialog" + (stale == 1 ? "" : "s") + " edited by hand...");
            }
            case "edit" -> {
                if (args.length < 2) {
                    say(sender, "/de edit <namespace:id> <dark_gray>·</dark_gray> opens it in the dialog editor in your browser; a name that is not there yet is made.");
                    return true;
                }
                String id = args[1].toLowerCase(Locale.ROOT);
                if (!id.contains(":")) id = "server:" + id;
                engine.edits().open(sender, id);
            }
            case "pack" -> {
                if (!engine.drawnPack.present()) {
                    say(sender, "There is no drawn dialog yet, so no pack. <white>/de edit server:shop</white> draws one.");
                    return true;
                }
                try {
                    java.io.File out = engine.drawnPack.export();
                    say(sender, "Wrote the drawn dialog pack to <white>plugins/DialogEngine/" + out.getName()
                            + "</white>. Players download it from <white>" + Text.MM.escapeTags(engine.drawnPack.url()) + "</white>.");
                } catch (java.io.IOException e) {
                    say(sender, "<red>Could not write it: " + Text.MM.escapeTags(String.valueOf(e.getMessage())));
                }
            }
            case "item" -> {
                if (!(sender instanceof Player player)) {
                    say(sender, "Hold the item and type it in game: /de item says how a drawn dialog's item slot draws it.");
                    return true;
                }
                // Typed by the player, so on their own region on Folia, which owns their inventory.
                var e = engine.drawnPack.explainItem(player.getInventory().getItemInMainHand());
                say(sender, (e.drawn() ? "<green>" : "<yellow>") + Text.MM.escapeTags(e.verdict()));
                for (String step : e.steps()) {
                    Platform.send(sender, Text.MM.deserialize("<dark_gray> - </dark_gray><gray>" + Text.MM.escapeTags(step)));
                }
                if (!e.drawn() && !e.steps().isEmpty()) {
                    Platform.send(sender, Text.MM.deserialize(
                            "<gray>A pack in <white>plugins/DialogEngine/item-packs/</white> is read before every other: put the one your players get there."));
                }
            }
            case "list" -> {
                Map<String, List<String>> byNamespace = new LinkedHashMap<>();
                for (DialogDef d : engine.all().values()) {
                    byNamespace.computeIfAbsent(d.namespace(), k -> new ArrayList<>()).add(d.id().substring(d.id().indexOf(':') + 1)
                            + (d.command() != null ? " <dark_gray>(/" + d.command() + ")</dark_gray>" : ""));
                }
                for (String id : engine.drawn.ids()) {
                    String cmd = engine.drawn.get(id).map(DrawnDialogs.Drawn::command).orElse(null);
                    byNamespace.computeIfAbsent(id.substring(0, id.indexOf(':')), k -> new ArrayList<>()).add(id.substring(id.indexOf(':') + 1)
                            + " <#3670f8>(drawn)</#3670f8>" + (cmd != null ? " <dark_gray>(/" + cmd + ")</dark_gray>" : ""));
                }
                say(sender, "<white>" + engine.ids().size() + "</white> dialogs:");
                byNamespace.forEach((ns, names) -> Platform.send(sender, Text.MM.deserialize(
                        "<#3670f8>" + ns + "</#3670f8><dark_gray>:</dark_gray> <gray>" + String.join("<dark_gray>,</dark_gray> ", names))));
            }
            case "var" -> {
                if (args.length < 3) {
                    say(sender, "/de var <setting> <value> [player] <dark_gray>·</dark_gray> sets a player's setting, as their own click on a drawn dialog would.");
                    return true;
                }
                String name = args[1].toLowerCase(Locale.ROOT);
                String value = args[2];
                java.util.Set<String> offered = engine.drawn.declaredSettings().get(name);
                if (offered == null) {
                    say(sender, "<red>No drawn dialog has a setting called " + Text.MM.escapeTags(name) + ".");
                    return true;
                }
                if (!offered.contains(value)) {
                    say(sender, "<red>" + Text.MM.escapeTags(name) + " can be " + Text.MM.escapeTags(String.join(", ", offered)) + ".");
                    return true;
                }
                Player target = sender instanceof Player p ? p : null;
                if (args.length >= 4) {
                    target = Bukkit.getPlayerExact(args[3]);
                    if (target == null) {
                        say(sender, "<red>" + Text.MM.escapeTags(args[3]) + " is not online.");
                        return true;
                    }
                }
                if (target == null) {
                    say(sender, "Say which player: /de var " + name + " " + Text.MM.escapeTags(value) + " <player>");
                    return true;
                }
                if (target != sender && !sender.hasPermission(VAR_OTHERS)) {
                    say(sender, "<red>You need " + VAR_OTHERS + " to change somebody else's setting.");
                    return true;
                }
                Player to = target;
                Tasks.now(engine.plugin(), to, () -> {
                    if (!engine.setSetting(to, name, value)) {
                        say(sender, "<red>It could not be kept; the console says why.");
                        return;
                    }
                    // What they have open shows it at once, as their own click would.
                    if (engine.page(to).isPresent()) engine.refresh(to);
                    say(sender, "Set <white>" + name + "</white> to <white>" + Text.MM.escapeTags(value) + "</white> for <white>" + to.getName() + "</white>.");
                });
            }
            case "open" -> {
                if (args.length < 2) {
                    say(sender, "/de open <id>[.<page>] [player] [key=value ...]");
                    return true;
                }
                String id = args[1].toLowerCase(Locale.ROOT);
                Player target = sender instanceof Player p ? p : null;
                Map<String, String> values = new LinkedHashMap<>();
                for (int i = 2; i < args.length; i++) {
                    int eq = args[i].indexOf('=');
                    if (eq > 0) {
                        values.put(args[i].substring(0, eq), args[i].substring(eq + 1));
                    } else {
                        Player p = Bukkit.getPlayerExact(args[i]);
                        if (p == null) {
                            say(sender, "<red>" + Text.MM.escapeTags(args[i]) + " is not online.");
                            return true;
                        }
                        target = p;
                    }
                }
                if (target == null) {
                    say(sender, "Say which player: /de open " + id + " <player>");
                    return true;
                }
                if (target != sender && !sender.hasPermission(OPEN_OTHERS)) {
                    say(sender, "<red>You need " + OPEN_OTHERS + " to open a dialog on somebody else.");
                    return true;
                }
                // A drawn dialog, or one of its pages: shop:main.audio, or Studio's
                // own studio:shop_main.audio, which is what RP Engine opens it by.
                java.util.Optional<DrawnDialogs.Target> drawnTarget = engine.def(id) != null ? java.util.Optional.empty() : engine.drawn.target(id);
                if (engine.def(id) == null && drawnTarget.isEmpty()) {
                    say(sender, "<red>There is no dialog or page called " + Text.MM.escapeTags(id) + ". <gray>/de list");
                    return true;
                }
                Player to = target;
                // Folia: drawn on the target's own region, which the console's
                // (or another player's) is not.
                Tasks.now(engine.plugin(), to, () -> {
                    if (drawnTarget.isPresent()) {
                        DrawnDialogs.Target t = drawnTarget.get();
                        if (!engine.drawn.open(to, t.id(), t.page(), values, values.keySet())) say(sender, "<red>It did not open; the console says why.");
                        return;
                    }
                    // Typed by staff, but still typed: escape it where it is printed.
                    Session s = new Session(to.getUniqueId(), id, values, new HashSet<>(values.keySet()), null);
                    if (!engine.show(to, s, false)) say(sender, "<red>It did not open (an event cancelled it, or it is broken).");
                });
            }
            case "info" -> {
                if (args.length < 2) {
                    say(sender, "/de info <id>");
                    return true;
                }
                String key = args[1].toLowerCase(Locale.ROOT);
                DialogDef d = engine.def(key);
                if (d == null) d = engine.drawn.get(key).map(DrawnDialogs.Drawn::def).orElse(null);
                if (d == null) {
                    say(sender, "<red>No such dialog.");
                    return true;
                }
                say(sender, "<white>" + d.id() + "</white> from <white>" + Text.MM.escapeTags(d.source()) + "</white>");
                Platform.send(sender, Text.MM.deserialize("<gray> type " + d.type().name().toLowerCase(Locale.ROOT)
                        + ", " + d.buttons().size() + " buttons, " + d.inputs().size() + " inputs, " + d.body().size() + " body entries"
                        + (d.command() != null ? ", /" + d.command() : "")
                        + (d.permission() != null ? ", needs " + d.permission() : "")
                        + (d.args().isEmpty() ? "" : ", args " + String.join(" ", d.args()))));
                // A drawn dialog's pages, and whether they turn without the server (DrawnRegistry).
                List<String> pages = engine.drawn.pages(d.id());
                if (pages.size() > 1) {
                    Platform.send(sender, Text.MM.deserialize("<gray> " + pages.size() + " pages; "
                            + (engine.drawn.pagesTurnInstantly(d.id())
                            ? "they turn instantly, without waiting for the server"
                            : "they wait for the server. After a restart the ones with nothing per-player in them turn instantly")));
                }
            }
            default -> {
                List<String> usable = new ArrayList<>();
                for (String s : SUBCOMMANDS) {
                    if (!sender.hasPermission(permissionFor(s))) continue;
                    usable.add("<white>" + switch (s) {
                        case "open" -> sender.hasPermission(OPEN_OTHERS) ? "/de open <id>[.<page>] [player] [key=value]" : "/de open <id>[.<page>] [key=value]";
                        case "var" -> sender.hasPermission(VAR_OTHERS) ? "/de var <setting> <value> [player]" : "/de var <setting> <value>";
                        case "info", "edit" -> "/de " + s + " <id>";
                        default -> "/de " + s;
                    } + "</white>");
                }
                if (usable.isEmpty()) say(sender, "<red>You don't have permission to use Dialog Engine's commands.");
                else say(sender, String.join(" <dark_gray>·</dark_gray> ", usable));
            }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            for (String s : SUBCOMMANDS) {
                if (s.startsWith(args[0].toLowerCase(Locale.ROOT)) && sender.hasPermission(permissionFor(s))) out.add(s);
            }
            return out;
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (!SUBCOMMANDS.contains(sub) || !sender.hasPermission(permissionFor(sub))) return out;
        String typed = args[args.length - 1].toLowerCase(Locale.ROOT);
        if (args.length == 2 && (args[0].equalsIgnoreCase("open") || args[0].equalsIgnoreCase("info") || args[0].equalsIgnoreCase("edit"))) {
            for (String id : engine.ids()) {
                if (id.startsWith(typed)) out.add(id);
                // Its pages too, once the dialog's id is typed out: shop:main.audio.
                if (args[0].equalsIgnoreCase("open") && (typed.equals(id) || typed.startsWith(id + "."))) {
                    List<String> pages = engine.drawn.pages(id);
                    for (String page : pages.subList(Math.min(1, pages.size()), pages.size())) {
                        String name = id + page.substring(pages.get(0).length());
                        if (name.startsWith(typed)) out.add(name);
                    }
                }
            }
        } else if (args.length == 3 && args[0].equalsIgnoreCase("open") && sender.hasPermission(OPEN_OTHERS)) {
            for (Player p : Bukkit.getOnlinePlayers()) if (p.getName().toLowerCase(Locale.ROOT).startsWith(typed)) out.add(p.getName());
        } else if (args[0].equalsIgnoreCase("var")) {
            Map<String, java.util.Set<String>> settings = engine.drawn.declaredSettings();
            if (args.length == 2) {
                for (String name : settings.keySet()) if (name.startsWith(typed)) out.add(name);
            } else if (args.length == 3) {
                for (String value : settings.getOrDefault(args[1].toLowerCase(Locale.ROOT), java.util.Set.of())) if (value.toLowerCase(Locale.ROOT).startsWith(typed)) out.add(value);
            } else if (args.length == 4 && sender.hasPermission(VAR_OTHERS)) {
                for (Player p : Bukkit.getOnlinePlayers()) if (p.getName().toLowerCase(Locale.ROOT).startsWith(typed)) out.add(p.getName());
            }
        }
        return out;
    }
}
