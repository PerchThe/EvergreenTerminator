package ever.green.terminator;

import com.google.inject.Inject;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.event.PostOrder;
import com.velocitypowered.api.event.ResultedEvent;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.LoginEvent;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.player.KickedFromServerEvent;
import com.velocitypowered.api.event.player.PlayerClientBrandEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.slf4j.Logger;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@Plugin(
        id = "evergreenterminator",
        name = "EvergreenTerminator",
        version = "1.0.0",
        description = "Zero-false-positive repeat zero-activity bot terminator for Evergreen",
        authors = {"Evergreen"}
)
public final class EvergreenTerminatorPlugin {

    public static final MinecraftChannelIdentifier SIGNAL_CHANNEL =
            MinecraftChannelIdentifier.from("evergreenterminator:signal");

    private static final byte SIGNAL_UNVERIFIED = 0;
    private static final byte SIGNAL_VERIFIED = 1;

    private static final long SESSION_STRIKE_WINDOW_MS = 60_000L;
    private static final int THROTTLE_STRIKE_THRESHOLD = 3;
    private static final long[] COOLDOWN_HOURS = {1L, 6L, 24L};

    private static final Component THROTTLED_MESSAGE =
            Component.text("Connection throttled! Please wait before reconnecting.", NamedTextColor.RED);

    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDir;
    private final Path verifiedFile;
    private final Path throttledFile;

    private final Set<UUID> verified = ConcurrentHashMap.newKeySet();
    private final Map<UUID, ThrottleRecord> throttled = new ConcurrentHashMap<>();
    private final Map<UUID, Session> activeSessions = new ConcurrentHashMap<>();

    private final AtomicInteger totalStrikes = new AtomicInteger();
    private final AtomicInteger totalBlocked = new AtomicInteger();
    private final Object fileLock = new Object();

    static final class ThrottleRecord {
        volatile String lastName;
        volatile int strikes;
        volatile long expiresAtMs;

        ThrottleRecord(String lastName, int strikes, long expiresAtMs) {
            this.lastName = lastName;
            this.strikes = strikes;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static final class Session {
        final long joinTimeMs;
        final String username;
        final String virtualHost;
        volatile String clientBrand;
        volatile boolean paperReportedUnverified;
        volatile boolean kickedOrTimedOut;

        Session(long joinTimeMs, String username, String virtualHost) {
            this.joinTimeMs = joinTimeMs;
            this.username = username;
            this.virtualHost = virtualHost;
        }
    }

    @Inject
    public EvergreenTerminatorPlugin(ProxyServer proxy, Logger logger, @DataDirectory Path dataDir) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDir = dataDir;
        this.verifiedFile = dataDir.resolve("verified.txt");
        this.throttledFile = dataDir.resolve("throttled.txt");
    }

    @Subscribe
    public void onProxyInitialize(ProxyInitializeEvent event) {
        try {
            Files.createDirectories(dataDir);
        } catch (IOException e) {
            logger.error("Failed to create data directory {}", dataDir, e);
        }

        loadVerified();
        loadThrottled();

        proxy.getChannelRegistrar().register(SIGNAL_CHANNEL);

        CommandMeta meta = proxy.getCommandManager().metaBuilder("terminator")
                .aliases("egterminator")
                .plugin(this)
                .build();
        proxy.getCommandManager().register(meta, new TerminatorCommand(this));

        logger.info("EvergreenTerminator enabled (verified={}, trackedRecords={}).",
                verified.size(), throttled.size());
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        saveThrottled();
    }

    @Subscribe(order = PostOrder.EARLY)
    public void onLogin(LoginEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        if (verified.contains(uuid)) {
            return;
        }

        ThrottleRecord rec = throttled.get(uuid);
        if (rec == null) {
            return;
        }

        long now = System.currentTimeMillis();
        if (rec.expiresAtMs > now) {
            long remainingSec = Math.max(1L, (rec.expiresAtMs - now) / 1000L);
            totalBlocked.incrementAndGet();
            event.setResult(ResultedEvent.ComponentResult.denied(THROTTLED_MESSAGE));
            logger.info("Blocked throttled bot {} ({}) - {}m {}s remaining (strikes={}).",
                    player.getUsername(), uuid, remainingSec / 60L, remainingSec % 60L, rec.strikes);
        }
    }

    @Subscribe
    public void onPostLogin(PostLoginEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        if (verified.contains(uuid)) {
            return;
        }
        String vhost = player.getVirtualHost()
                .map(InetSocketAddress::getHostString)
                .orElse("unknown");
        activeSessions.put(uuid, new Session(System.currentTimeMillis(), player.getUsername(), vhost));
    }

    @Subscribe
    public void onClientBrand(PlayerClientBrandEvent event) {
        Session session = activeSessions.get(event.getPlayer().getUniqueId());
        if (session != null) {
            session.clientBrand = event.getBrand();
        }
    }

    @Subscribe
    public void onKickedFromServer(KickedFromServerEvent event) {
        Session session = activeSessions.get(event.getPlayer().getUniqueId());
        if (session != null) {
            session.kickedOrTimedOut = true;
        }
    }

    @Subscribe
    public void onPluginMessage(PluginMessageEvent event) {
        if (!event.getIdentifier().equals(SIGNAL_CHANNEL)) {
            return;
        }
        // Always consume so clients cannot receive or spoof our internal channel
        event.setResult(PluginMessageEvent.ForwardResult.handled());

        if (!(event.getSource() instanceof ServerConnection serverConn)) {
            return;
        }

        byte[] data = event.getData();
        if (data == null || data.length < 1) {
            return;
        }

        Player player = serverConn.getPlayer();
        UUID uuid = player.getUniqueId();
        byte signal = data[0];

        if (signal == SIGNAL_VERIFIED) {
            markVerified(uuid, player.getUsername());
        } else if (signal == SIGNAL_UNVERIFIED) {
            Session session = activeSessions.get(uuid);
            if (session != null) {
                session.paperReportedUnverified = true;
            }
        }
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        Player player = event.getPlayer();
        UUID uuid = player.getUniqueId();
        Session session = activeSessions.remove(uuid);
        if (session == null) {
            return;
        }
        if (verified.contains(uuid)) {
            return;
        }
        if (event.getLoginStatus() != DisconnectEvent.LoginStatus.SUCCESSFUL_LOGIN) {
            return;
        }
        if (!session.paperReportedUnverified) {
            return;
        }
        if (session.kickedOrTimedOut) {
            return;
        }

        long durationMs = System.currentTimeMillis() - session.joinTimeMs;
        if (durationMs >= SESSION_STRIKE_WINDOW_MS) {
            // Stayed >= 60s without triggering a kick/timeout -> treat as human, never strike
            markVerified(uuid, session.username);
            return;
        }

        ThrottleRecord rec = throttled.compute(uuid, (k, existing) -> {
            int nextStrikes = existing == null ? 1 : existing.strikes + 1;
            long expiresAt = existing == null ? 0L : existing.expiresAtMs;
            if (nextStrikes >= THROTTLE_STRIKE_THRESHOLD) {
                int idx = Math.min(nextStrikes - THROTTLE_STRIKE_THRESHOLD, COOLDOWN_HOURS.length - 1);
                long hours = COOLDOWN_HOURS[idx];
                expiresAt = System.currentTimeMillis() + (hours * 3_600_000L);
            }
            return new ThrottleRecord(session.username, nextStrikes, expiresAt);
        });

        totalStrikes.incrementAndGet();
        String brand = session.clientBrand != null ? session.clientBrand : "<none>";
        logger.info("Strike #{} for {} ({}) after {}s | host={} | brand={}",
                rec.strikes, session.username, uuid,
                String.format("%.1f", durationMs / 1000.0),
                session.virtualHost, brand);

        if (rec.strikes >= THROTTLE_STRIKE_THRESHOLD) {
            int idx = Math.min(rec.strikes - THROTTLE_STRIKE_THRESHOLD, COOLDOWN_HOURS.length - 1);
            logger.info("Throttled {} ({}) for {}h (strikes={}).",
                    session.username, uuid, COOLDOWN_HOURS[idx], rec.strikes);
        }
        saveThrottled();
    }

    public boolean markVerified(UUID uuid, String username) {
        activeSessions.remove(uuid);
        boolean cleared = throttled.remove(uuid) != null;
        if (cleared) {
            saveThrottled();
        }
        if (verified.add(uuid)) {
            appendVerified(uuid);
            return true;
        }
        return cleared;
    }

    public boolean pardon(String target) {
        UUID parsed = tryParseUuid(target);
        if (parsed != null) {
            boolean removed = throttled.remove(parsed) != null;
            if (removed) saveThrottled();
            return removed;
        }
        boolean removedAny = false;
        for (Map.Entry<UUID, ThrottleRecord> e : throttled.entrySet()) {
            if (e.getValue().lastName != null && e.getValue().lastName.equalsIgnoreCase(target)) {
                throttled.remove(e.getKey());
                removedAny = true;
            }
        }
        if (removedAny) saveThrottled();
        return removedAny;
    }

    public int getVerifiedCount() {
        return verified.size();
    }

    public int getTotalStrikes() {
        return totalStrikes.get();
    }

    public int getTotalBlocked() {
        return totalBlocked.get();
    }

    public Map<UUID, ThrottleRecord> getThrottledSnapshot() {
        return Map.copyOf(throttled);
    }

    private void loadVerified() {
        if (!Files.exists(verifiedFile)) return;
        try {
            for (String line : Files.readAllLines(verifiedFile, StandardCharsets.UTF_8)) {
                UUID u = tryParseUuid(line.trim());
                if (u != null) verified.add(u);
            }
        } catch (IOException e) {
            logger.error("Failed to load {}", verifiedFile, e);
        }
    }

    private void appendVerified(UUID uuid) {
        synchronized (fileLock) {
            try {
                Files.writeString(verifiedFile, uuid + "\n", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                logger.error("Failed to append verified UUID {}", uuid, e);
            }
        }
    }

    private void loadThrottled() {
        if (!Files.exists(throttledFile)) return;
        long now = System.currentTimeMillis();
        try {
            for (String line : Files.readAllLines(throttledFile, StandardCharsets.UTF_8)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                String[] parts = trimmed.split("\\|", 4);
                if (parts.length < 4) continue;
                UUID u = tryParseUuid(parts[0]);
                if (u == null || verified.contains(u)) continue;
                int strikes = Integer.parseInt(parts[2]);
                long expiresAt = Long.parseLong(parts[3]);
                // Keep records with active throttles or recent strikes
                if (expiresAt > now || strikes > 0) {
                    throttled.put(u, new ThrottleRecord(parts[1], strikes, expiresAt));
                }
            }
        } catch (Exception e) {
            logger.error("Failed to load {}", throttledFile, e);
        }
    }

    private void saveThrottled() {
        synchronized (fileLock) {
            List<String> lines = new ArrayList<>(throttled.size());
            for (Map.Entry<UUID, ThrottleRecord> e : throttled.entrySet()) {
                ThrottleRecord r = e.getValue();
                lines.add(e.getKey() + "|" + (r.lastName == null ? "?" : r.lastName) + "|" + r.strikes + "|" + r.expiresAtMs);
            }
            try {
                Files.write(throttledFile, lines, StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            } catch (IOException e) {
                logger.error("Failed to save {}", throttledFile, e);
            }
        }
    }

    static UUID tryParseUuid(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }
}
