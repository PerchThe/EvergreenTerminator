package ever.green.terminator;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;

import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class TerminatorCommand implements SimpleCommand {

    private static final TextColor PRIMARY = TextColor.color(0x48ab76);
    private static final TextColor ACCENT = TextColor.color(0x7db597);

    private final EvergreenTerminatorPlugin plugin;

    public TerminatorCommand(EvergreenTerminatorPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean hasPermission(Invocation invocation) {
        return invocation.source().hasPermission("evergreenterminator.admin");
    }

    @Override
    public void execute(Invocation invocation) {
        CommandSource src = invocation.source();
        String[] args = invocation.arguments();

        if (args.length == 0 || args[0].equalsIgnoreCase("status")) {
            long now = System.currentTimeMillis();
            Map<UUID, EvergreenTerminatorPlugin.ThrottleRecord> snap = plugin.getThrottledSnapshot();
            long activeCount = snap.values().stream().filter(r -> r.expiresAtMs > now).count();

            src.sendMessage(Component.text("EvergreenTerminator Status", PRIMARY));
            src.sendMessage(Component.text(" | Verified UUIDs: ", NamedTextColor.GRAY)
                    .append(Component.text(plugin.getVerifiedCount(), ACCENT)));
            src.sendMessage(Component.text(" | Active Throttles: ", NamedTextColor.GRAY)
                    .append(Component.text(activeCount, ACCENT)));
            src.sendMessage(Component.text(" | Session Strikes: ", NamedTextColor.GRAY)
                    .append(Component.text(plugin.getTotalStrikes(), ACCENT)));
            src.sendMessage(Component.text(" | Session Blocked: ", NamedTextColor.GRAY)
                    .append(Component.text(plugin.getTotalBlocked(), ACCENT)));

            for (Map.Entry<UUID, EvergreenTerminatorPlugin.ThrottleRecord> e : snap.entrySet()) {
                EvergreenTerminatorPlugin.ThrottleRecord r = e.getValue();
                if (r.expiresAtMs > now) {
                    long mins = Math.max(1L, (r.expiresAtMs - now) / 60_000L);
                    src.sendMessage(Component.text("   - " + r.lastName + " (" + r.strikes + " strikes, " + mins + "m left)", NamedTextColor.GRAY));
                }
            }
            return;
        }

        if (args[0].equalsIgnoreCase("pardon") && args.length >= 2) {
            boolean ok = plugin.pardon(args[1]);
            src.sendMessage(Component.text(
                    ok ? "Cleared strikes/throttle for " + args[1] + "." : "No record found for " + args[1] + ".",
                    ok ? PRIMARY : NamedTextColor.RED));
            return;
        }

        if (args[0].equalsIgnoreCase("verify") && args.length >= 2) {
            UUID u = EvergreenTerminatorPlugin.tryParseUuid(args[1]);
            if (u == null) {
                src.sendMessage(Component.text("Please provide a valid UUID.", NamedTextColor.RED));
                return;
            }
            plugin.markVerified(u, args[1]);
            src.sendMessage(Component.text("Permanently verified " + u + ".", PRIMARY));
            return;
        }

        src.sendMessage(Component.text("Usage: /terminator <status|pardon <name|uuid>|verify <uuid>>", NamedTextColor.GRAY));
    }

    @Override
    public List<String> suggest(Invocation invocation) {
        String[] args = invocation.arguments();
        if (args.length <= 1) {
            return List.of("status", "pardon", "verify");
        }
        return List.of();
    }
}
