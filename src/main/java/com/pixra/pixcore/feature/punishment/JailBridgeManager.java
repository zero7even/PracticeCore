package com.pixra.pixcore.feature.punishment;

import com.pixra.pixcore.PixCore;
import litebans.api.Entry;
import litebans.api.Events;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.*;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;

/**
 * Mirrors Practice LiteBans ban lifecycle into SMPCore's persistent punishment ledger.
 * All Bukkit API access is scheduled onto the server thread because LiteBans callbacks
 * may be invoked asynchronously.
 */
public final class JailBridgeManager implements Listener {

    public static final String BUNGEE_CHANNEL = "BungeeCord";
    public static final String JAIL_CHANNEL = "zero7even:jail";

    private final PixCore plugin;
    private final Set<UUID> recentlyBanned = ConcurrentHashMap.newKeySet();
    private final Set<UUID> transferring = ConcurrentHashMap.newKeySet();
    private final LinkedHashMap<String, String> pendingMessages = new LinkedHashMap<>();
    private File queueFile;
    private boolean enabled;

    public JailBridgeManager(PixCore plugin) {
        this.plugin = plugin;
    }

    public void enable() {
        if (!plugin.getConfig().getBoolean("jail-bridge.enabled", false)) {
            plugin.getLogger().info("Practice jail bridge is disabled by configuration.");
            return;
        }
        if (Bukkit.getPluginManager().getPlugin("LiteBans") == null) {
            plugin.getLogger().severe("Jail bridge is enabled but LiteBans is missing; bridge will remain disabled.");
            return;
        }
        if (secret().isBlank()) {
            plugin.getLogger().severe("Jail bridge secret is empty; configure jail-bridge.bridge-secret to match SMPCore jail.yml.");
            return;
        }
        String target = targetServer();
        if (target.isBlank()) {
            plugin.getLogger().severe("Jail bridge target-server is empty; bridge will remain disabled.");
            return;
        }

        queueFile = new File(plugin.getDataFolder(), "jail-bridge-queue.yml");
        loadQueue();
        Bukkit.getMessenger().registerOutgoingPluginChannel(plugin, BUNGEE_CHANNEL);
        Bukkit.getPluginManager().registerEvents(this, plugin);

        try {
            Events.get().register(new Events.Listener() {
                @Override
                public void entryAdded(Entry entry) {
                    if (!isBan(entry)) return;
                    if (shouldRouteScope(entry)) {
                        UUID uuid = readUuid(entry);
                        if (uuid != null) recentlyBanned.add(uuid);
                    }
                    Bukkit.getScheduler().runTask(plugin, () -> handleBan(entry));
                }

                @Override
                public void entryRemoved(Entry entry) {
                    if (!isBan(entry)) return;
                    Bukkit.getScheduler().runTask(plugin, () -> handleUnban(entry));
                }
            });
        } catch (Throwable error) {
            Bukkit.getMessenger().unregisterOutgoingPluginChannel(plugin, BUNGEE_CHANNEL);
            plugin.getLogger().log(Level.SEVERE, "Could not register LiteBans API listener; jail bridge disabled.", error);
            return;
        }

        enabled = true;
        Bukkit.getScheduler().runTaskTimer(plugin, this::flushQueue, 100L, 100L);
        plugin.getLogger().info("Practice jail bridge enabled; LiteBans events will be mirrored to " + target + ".");
    }

    public void disable() {
        if (!enabled) return;
        saveQueue();
        Bukkit.getMessenger().unregisterOutgoingPluginChannel(plugin, BUNGEE_CHANNEL);
        enabled = false;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int getPendingCount() {
        synchronized (pendingMessages) {
            return pendingMessages.size();
        }
    }

    public String getTargetServer() {
        return targetServer();
    }


    private boolean isBan(Entry entry) {
        return entry != null && "ban".equalsIgnoreCase(entry.getType());
    }

    private void handleBan(Entry entry) {
        UUID uuid = readUuid(entry);
        String externalId = readString(entry, "getId", "getRandomID");
        if (uuid == null || externalId == null || externalId.isBlank()) {
            plugin.getLogger().warning("Ignoring LiteBans ban: UUID or stable entry ID is missing.");
            return;
        }
        if (!shouldRouteScope(entry)) return;

        Player target = Bukkit.getPlayer(uuid);
        String playerName = target != null ? target.getName() : readString(entry, "getName", "getPlayerName", "getUsername");
        if (playerName == null || playerName.isBlank()) playerName = uuid.toString();

        byte[] payload = createBanPayload(uuid, externalId, playerName, entry);
        if (target != null && target.isOnline()) recentlyBanned.add(uuid);
        else recentlyBanned.remove(uuid);

        Player carrier = target != null ? target : firstOnlinePlayer();
        boolean forwarded = carrier != null && forward(carrier, payload);
        if (!forwarded) {
            enqueue("BAN:" + externalId, payload);
            plugin.getLogger().warning("Queued Practice ban " + externalId + " because it could not be forwarded yet.");
        } else {
            plugin.getLogger().info("Forwarded Practice ban " + externalId + " for " + playerName + " to " + targetServer() + ".");
        }

        if (forwarded && target != null && target.isOnline()
                && plugin.getConfig().getBoolean("jail-bridge.transfer-online-banned-player", true)) {
            transferToSmp(target);
        }
    }

    private void handleUnban(Entry entry) {
        UUID uuid = readUuid(entry);
        String externalId = readString(entry, "getId", "getRandomID");
        if (uuid == null || externalId == null || externalId.isBlank()) {
            plugin.getLogger().warning("Ignoring LiteBans unban: UUID or stable entry ID is missing.");
            return;
        }

        byte[] payload = createUnbanPayload(uuid, externalId);
        Player carrier = firstOnlinePlayer();
        if (carrier == null || !forward(carrier, payload)) {
            enqueue("UNBAN:" + externalId, payload);
            plugin.getLogger().warning("Queued Practice unban " + externalId + " for delivery when a player is online.");
        } else {
            plugin.getLogger().info("Forwarded Practice unban " + externalId + " to " + targetServer() + ".");
        }
    }

    private boolean shouldRouteScope(Entry entry) {
        String scope = readString(entry, "getServerScope", "getServer");
        if (scope == null || scope.isBlank() || "global".equalsIgnoreCase(scope)) return true;
        if (!plugin.getConfig().getBoolean("jail-bridge.route-server-scoped-bans", true)) return false;
        String practiceScope = plugin.getConfig().getString("jail-bridge.practice-server-scope", "practice");
        return scope.equalsIgnoreCase(practiceScope);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBannedPlayerKick(PlayerKickEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        if (!recentlyBanned.contains(uuid) || !plugin.getConfig().getBoolean("jail-bridge.transfer-online-banned-player", true)) return;
        event.setCancelled(true);
        Bukkit.getScheduler().runTask(plugin, () -> transferToSmp(event.getPlayer()));
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Bukkit.getScheduler().runTaskLater(plugin, this::flushQueue, 20L);
    }

    private void transferToSmp(Player target) {
        UUID uuid = target.getUniqueId();
        if (!target.isOnline() || !transferring.add(uuid)) return;
        long delay = Math.max(1L, plugin.getConfig().getLong("jail-bridge.transfer-delay-ticks", 10L));
        target.sendMessage(color(plugin.getConfig().getString(
                "jail-bridge.messages.connecting",
                "&cYour Practice ban is active. Connecting you to SMP jail..."
        )));
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (target.isOnline()) connect(target);
            transferring.remove(uuid);
            recentlyBanned.remove(uuid);
        }, delay);
    }

    private boolean forward(Player carrier, byte[] payload) {
        if (carrier == null || !carrier.isOnline()) return false;
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeUTF("Forward");
            out.writeUTF(targetServer());
            out.writeUTF(JAIL_CHANNEL);
            out.writeShort(payload.length);
            out.write(payload);
            carrier.sendPluginMessage(plugin, BUNGEE_CHANNEL, bytes.toByteArray());
            return true;
        } catch (IOException error) {
            plugin.getLogger().log(Level.WARNING, "Could not forward jail event to Velocity.", error);
            return false;
        }
    }

    private void connect(Player player) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeUTF("Connect");
            out.writeUTF(targetServer());
            player.sendPluginMessage(plugin, BUNGEE_CHANNEL, bytes.toByteArray());
        } catch (IOException error) {
            plugin.getLogger().log(Level.WARNING, "Could not request SMP transfer for " + player.getUniqueId(), error);
        }
    }

    private byte[] createBanPayload(UUID uuid, String externalId, String playerName, Entry entry) {
        String reason = readString(entry, "getReason");
        String issuer = readString(entry, "getBannedByName", "getExecutor", "getActor");
        long expiry = readLong(entry, "getUntil", "getExpiresAt");
        return encode("BAN", uuid, externalId, playerName,
                reason == null || reason.isBlank() ? "Practice server ban" : reason,
                issuer == null || issuer.isBlank() ? "Practice staff" : issuer,
                expiry > 0L ? expiry : -1L);
    }

    private byte[] createUnbanPayload(UUID uuid, String externalId) {
        return encode("UNBAN", uuid, externalId, null, null, null, -1L);
    }

    private byte[] encode(String action, UUID uuid, String externalId, String playerName,
                          String reason, String issuer, long expiry) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeUTF(action);
            out.writeUTF(secret());
            out.writeUTF(uuid.toString());
            out.writeUTF(externalId);
            if ("BAN".equals(action)) {
                out.writeUTF(playerName);
                out.writeUTF(reason);
                out.writeUTF(issuer);
                out.writeLong(expiry);
            }
            return bytes.toByteArray();
        } catch (IOException error) {
            throw new IllegalStateException("Could not encode Practice punishment payload.", error);
        }
    }

    private void enqueue(String key, byte[] payload) {
        synchronized (pendingMessages) {
            pendingMessages.put(key, Base64.getEncoder().encodeToString(payload));
            saveQueue();
        }
    }

    public void flushPendingMessages() { flushQueue(); }

    private void flushQueue() {
        Player carrier = firstOnlinePlayer();
        if (carrier == null) return;
        synchronized (pendingMessages) {
            Iterator<Map.Entry<String, String>> iterator = pendingMessages.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<String, String> queued = iterator.next();
                try {
                    byte[] payload = Base64.getDecoder().decode(queued.getValue());
                    if (forward(carrier, payload)) {
                        String key = queued.getKey();
                        iterator.remove();
                        if (key.startsWith("BAN:") && plugin.getConfig().getBoolean("jail-bridge.transfer-online-banned-player", true)) {
                            UUID targetId = payloadTargetUuid(payload);
                            Player target = targetId == null ? null : Bukkit.getPlayer(targetId);
                            if (target != null && target.isOnline()) transferToSmp(target);
                        }
                    }
                } catch (IllegalArgumentException error) {
                    plugin.getLogger().warning("Discarding malformed queued jail-bridge payload " + queued.getKey() + ".");
                    iterator.remove();
                }
            }
            saveQueue();
        }
    }

    private UUID payloadTargetUuid(byte[] payload) {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload));
            in.readUTF();
            in.readUTF();
            return UUID.fromString(in.readUTF());
        } catch (IOException | IllegalArgumentException error) {
            plugin.getLogger().log(Level.WARNING, "Could not read queued jail-bridge target UUID.", error);
            return null;
        }
    }

    private void loadQueue() {
        if (queueFile == null || !queueFile.isFile()) return;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(queueFile);
        synchronized (pendingMessages) {
            pendingMessages.clear();
            for (String item : yaml.getStringList("messages")) {
                int separator = item.indexOf('|');
                if (separator > 0) pendingMessages.put(item.substring(0, separator), item.substring(separator + 1));
            }
        }
    }

    private void saveQueue() {
        if (queueFile == null) return;
        YamlConfiguration yaml = new YamlConfiguration();
        synchronized (pendingMessages) {
            List<String> values = new ArrayList<>();
            pendingMessages.forEach((key, value) -> values.add(key + "|" + value));
            yaml.set("messages", values);
        }
        try {
            File parent = queueFile.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                plugin.getLogger().warning("Could not create jail bridge data directory.");
            }
            yaml.save(queueFile);
        } catch (IOException error) {
            plugin.getLogger().log(Level.SEVERE, "Could not persist jail bridge queue.", error);
        }
    }

    private Player firstOnlinePlayer() {
        return Bukkit.getOnlinePlayers().stream().findFirst().orElse(null);
    }

    private UUID readUuid(Entry entry) {
        String raw = readString(entry, "getUuid");
        if (raw == null || raw.isBlank()) return null;
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private String readString(Object target, String... names) {
        for (String name : names) {
            try {
                Method method = target.getClass().getMethod(name);
                Object value = method.invoke(target);
                if (value != null) return String.valueOf(value);
            } catch (ReflectiveOperationException ignored) {
                // LiteBans API versions expose slightly different optional accessors.
            }
        }
        return null;
    }

    private long readLong(Object target, String... names) {
        for (String name : names) {
            try {
                Object value = target.getClass().getMethod(name).invoke(target);
                if (value instanceof Number number) return number.longValue();
            } catch (ReflectiveOperationException ignored) {
                // Try the next accessor.
            }
        }
        return -1L;
    }

    private String secret() {
        return plugin.getConfig().getString("jail-bridge.bridge-secret", "").trim();
    }

    private String targetServer() {
        return plugin.getConfig().getString("jail-bridge.target-server", "smp").trim();
    }

    private String color(String input) {
        return org.bukkit.ChatColor.translateAlternateColorCodes('&', input == null ? "" : input);
    }
}
