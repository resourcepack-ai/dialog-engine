package ai.resourcepack.dialogs.core.command;

import ai.resourcepack.dialogs.core.text.Messages;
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

    /** A dialog as {@code /de list} names it. */
    private static String listed(String dialog, String command, boolean drawn) {
        if (command == null) return Messages.get(drawn ? "commands.list-drawn" : "commands.list-dialog", "dialog", dialog);
        return Messages.get(drawn ? "commands.list-drawn-command" : "commands.list-dialog-command", "dialog", dialog, "command", command);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        if (SUBCOMMANDS.contains(sub) && !sender.hasPermission(permissionFor(sub))) {
            Messages.tell(sender, "commands.no-permission", "permission", permissionFor(sub));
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
                if (problems.isEmpty()) Messages.tell(sender, "commands.loaded", "count", engine.ids().size());
                else Messages.tell(sender, "commands.loaded-with-problems", "count", engine.ids().size(), "problems", problems.size());
                for (String p : problems) Messages.tell(sender, "commands.problem", "problem", p);
                int stale = engine.drawn.staleCount();
                if (stale > 0) Messages.tell(sender, "commands.redrawing", "count", stale);
            }
            case "edit" -> {
                if (args.length < 2) {
                    Messages.tell(sender, "commands.edit-usage");
                    return true;
                }
                String id = args[1].toLowerCase(Locale.ROOT);
                if (!id.contains(":")) id = "server:" + id;
                engine.edits().open(sender, id);
            }
            case "pack" -> {
                if (!engine.drawnPack.present()) {
                    Messages.tell(sender, "commands.no-pack");
                    return true;
                }
                try {
                    java.io.File out = engine.drawnPack.export();
                    Messages.tell(sender, "commands.pack-written", "file", out.getName(), "url", engine.drawnPack.url());
                } catch (java.io.IOException e) {
                    Messages.tell(sender, "commands.pack-not-written", "error", e.getMessage());
                }
            }
            case "item" -> {
                if (!(sender instanceof Player player)) {
                    Messages.tell(sender, "commands.item-usage");
                    return true;
                }
                // Typed by the player, so on their own region on Folia, which owns their inventory.
                var e = engine.drawnPack.explainItem(player.getInventory().getItemInMainHand());
                Messages.tell(sender, e.drawn() ? "commands.item-drawn" : "commands.item-not-drawn", "verdict", e.verdict());
                for (String step : e.steps()) {
                    Messages.tell(sender, "commands.item-step", "step", step);
                }
                if (!e.drawn() && !e.steps().isEmpty()) {
                    Messages.tell(sender, "commands.item-hint");
                }
            }
            case "list" -> {
                Map<String, List<String>> byNamespace = new LinkedHashMap<>();
                for (DialogDef d : engine.all().values()) {
                    byNamespace.computeIfAbsent(d.namespace(), k -> new ArrayList<>())
                            .add(listed(d.id().substring(d.id().indexOf(':') + 1), d.command(), false));
                }
                for (String id : engine.drawn.ids()) {
                    String cmd = engine.drawn.get(id).map(DrawnDialogs.Drawn::command).orElse(null);
                    byNamespace.computeIfAbsent(id.substring(0, id.indexOf(':')), k -> new ArrayList<>())
                            .add(listed(id.substring(id.indexOf(':') + 1), cmd, true));
                }
                Messages.tell(sender, "commands.list", "count", engine.ids().size());
                byNamespace.forEach((ns, names) -> Messages.tell(sender, "commands.list-line", "namespace", ns,
                        "dialogs", Messages.markup(String.join(Messages.get("commands.list-separator"), names))));
            }
            case "var" -> {
                if (args.length < 3) {
                    Messages.tell(sender, "commands.var-usage");
                    return true;
                }
                String name = args[1].toLowerCase(Locale.ROOT);
                String value = args[2];
                java.util.Set<String> offered = engine.drawn.declaredSettings().get(name);
                if (offered == null) {
                    Messages.tell(sender, "commands.no-such-setting", "setting", name);
                    return true;
                }
                if (!offered.contains(value)) {
                    Messages.tell(sender, "commands.setting-values", "setting", name, "values", String.join(", ", offered));
                    return true;
                }
                Player target = sender instanceof Player p ? p : null;
                if (args.length >= 4) {
                    target = Bukkit.getPlayerExact(args[3]);
                    if (target == null) {
                        Messages.tell(sender, "commands.not-online", "player", args[3]);
                        return true;
                    }
                }
                if (target == null) {
                    Messages.tell(sender, "commands.var-which-player", "setting", name, "value", value);
                    return true;
                }
                if (target != sender && !sender.hasPermission(VAR_OTHERS)) {
                    Messages.tell(sender, "commands.no-permission-var-others", "permission", VAR_OTHERS);
                    return true;
                }
                Player to = target;
                Tasks.now(engine.plugin(), to, () -> {
                    if (!engine.setSetting(to, name, value)) {
                        Messages.tell(sender, "commands.setting-not-kept");
                        return;
                    }
                    // What they have open shows it at once, as their own click would.
                    if (engine.page(to).isPresent()) engine.refresh(to);
                    Messages.tell(sender, "commands.setting-set", "setting", name, "value", value, "player", to.getName());
                });
            }
            case "open" -> {
                if (args.length < 2) {
                    Messages.tell(sender, "commands.open-usage");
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
                            Messages.tell(sender, "commands.not-online", "player", args[i]);
                            return true;
                        }
                        target = p;
                    }
                }
                if (target == null) {
                    Messages.tell(sender, "commands.open-which-player", "dialog", id);
                    return true;
                }
                if (target != sender && !sender.hasPermission(OPEN_OTHERS)) {
                    Messages.tell(sender, "commands.no-permission-open-others", "permission", OPEN_OTHERS);
                    return true;
                }
                // A drawn dialog, or one of its pages: shop:main.audio, or Studio's
                // own studio:shop_main.audio, which is what RP Engine opens it by.
                java.util.Optional<DrawnDialogs.Target> drawnTarget = engine.def(id) != null ? java.util.Optional.empty() : engine.drawn.target(id);
                if (engine.def(id) == null && drawnTarget.isEmpty()) {
                    Messages.tell(sender, "commands.no-such-page", "dialog", id);
                    return true;
                }
                Player to = target;
                // Folia: drawn on the target's own region, which the console's
                // (or another player's) is not.
                Tasks.now(engine.plugin(), to, () -> {
                    if (drawnTarget.isPresent()) {
                        DrawnDialogs.Target t = drawnTarget.get();
                        if (!engine.drawn.open(to, t.id(), t.page(), values, values.keySet())) Messages.tell(sender, "commands.did-not-open");
                        return;
                    }
                    // Typed by staff, but still typed: escape it where it is printed.
                    Session s = new Session(to.getUniqueId(), id, values, new HashSet<>(values.keySet()), null);
                    if (!engine.show(to, s, false)) Messages.tell(sender, "commands.did-not-open-event");
                });
            }
            case "info" -> {
                if (args.length < 2) {
                    Messages.tell(sender, "commands.info-usage");
                    return true;
                }
                String key = args[1].toLowerCase(Locale.ROOT);
                DialogDef d = engine.def(key);
                if (d == null) d = engine.drawn.get(key).map(DrawnDialogs.Drawn::def).orElse(null);
                if (d == null) {
                    Messages.tell(sender, "commands.no-such-dialog");
                    return true;
                }
                Messages.tell(sender, "commands.info", "dialog", d.id(), "source", d.source());
                Messages.tell(sender, "commands.info-contents", "type", d.type().name().toLowerCase(Locale.ROOT),
                        "buttons", d.buttons().size(), "inputs", d.inputs().size(), "body", d.body().size());
                if (d.command() != null) Messages.tell(sender, "commands.info-command", "command", d.command());
                if (d.permission() != null) Messages.tell(sender, "commands.info-permission", "permission", d.permission());
                if (!d.args().isEmpty()) Messages.tell(sender, "commands.info-args", "args", String.join(" ", d.args()));
                // A drawn dialog's pages, and whether they turn without the server (DrawnRegistry).
                List<String> pages = engine.drawn.pages(d.id());
                if (pages.size() > 1) {
                    Messages.tell(sender, engine.drawn.pagesTurnInstantly(d.id()) ? "commands.info-pages-instant" : "commands.info-pages",
                            "count", pages.size());
                }
            }
            default -> {
                List<String> usable = new ArrayList<>();
                for (String s : SUBCOMMANDS) {
                    if (!sender.hasPermission(permissionFor(s))) continue;
                    String help = switch (s) {
                        case "open" -> sender.hasPermission(OPEN_OTHERS) ? "open-others" : "open";
                        case "var" -> sender.hasPermission(VAR_OTHERS) ? "var-others" : "var";
                        default -> s;
                    };
                    usable.add(Messages.get("help." + help));
                }
                if (usable.isEmpty()) Messages.tell(sender, "commands.no-permission-at-all");
                else Messages.tell(sender, "commands.help", "commands", Messages.markup(String.join(Messages.get("commands.help-separator"), usable)));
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
