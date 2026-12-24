package net.zero7even.banbridge;

import litebans.api.Entry;
import litebans.api.Events;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerKickEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Base64;
import org.bukkit.configuration.file.YamlConfiguration;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

public final class BanBridgePlugin extends JavaPlugin implements Listener {

    private static final String BUNGEE_CHANNEL = "BungeeCord";
    private static final String JAIL_CHANNEL = "zero7even:jail";
    private final AtomicBoolean listenerRegistered = new AtomicBoolean(false);
    private final Set<UUID> recentlyBanned = ConcurrentHashMap.newKeySet();
    private final Set<UUID> transferring = ConcurrentHashMap.newKeySet();
    private final List<String> pendingUnbans = new ArrayList<>();
    private File pendingFile;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        pendingFile = new File(getDataFolder(), "pending-unbans.yml");
        loadPendingUnbans();
        getServer().getMessenger().registerOutgoingPluginChannel(this, BUNGEE_CHANNEL);
        getServer().getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, this::flushPendingUnbans, 100L, 100L);

        if (Bukkit.getPluginManager().getPlugin("LiteBans") == null) {
            getLogger().severe("LiteBans is required. Disabling BanBridge.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        if (getConfig().getString("bridge-secret", "").isBlank()) {
            getLogger().severe("bridge-secret is empty. Set the same secret in BanBridge and SMPCore jail.yml.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        try {
            Events.get().register(new Events.Listener() {
                @Override
                public void entryAdded(Entry entry) {
                    if (entry == null || !"ban".equalsIgnoreCase(entry.getType())) return;
                    String rawUuid = entry.getUuid();
                    if (rawUuid == null || rawUuid.isBlank()) return;
                    UUID uuid;
                    try {
                        uuid = UUID.fromString(rawUuid);
                    } catch (IllegalArgumentException ignored) {
                        getLogger().warning("Ignoring LiteBans ban entry with invalid UUID: " + rawUuid);
                        return;
                    }
                    recentlyBanned.add(uuid);
                    Bukkit.getScheduler().runTask(BanBridgePlugin.this, () -> routeBan(uuid, entry));
                }

                @Override
                public void entryRemoved(Entry entry) {
                    if (entry == null || !"ban".equalsIgnoreCase(entry.getType())) return;
                    String rawUuid = entry.getUuid();
                    if (rawUuid == null || rawUuid.isBlank()) return;
                    UUID uuid;
                    try {
                        uuid = UUID.fromString(rawUuid);
                    } catch (IllegalArgumentException ignored) {
                        return;
                    }
                    Bukkit.getScheduler().runTask(BanBridgePlugin.this, () -> routeUnban(uuid, entry));
                }
            });
            listenerRegistered.set(true);
        } catch (Throwable error) {
            getLogger().severe("Could not register LiteBans API listener: " + error.getMessage());
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        getLogger().info("BanBridge enabled. Practice bans will be mirrored to SMPCore jail and online targets transferred to SMP.");
    }

    @Override
    public void onDisable() {
        savePendingUnbans();
        getServer().getMessenger().unregisterOutgoingPluginChannel(this, BUNGEE_CHANNEL);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onLiteBansKick(PlayerKickEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        if (!recentlyBanned.contains(uuid)) return;
        // LiteBans normally kicks an online banned player. Cancel that kick so
        // the player can be transferred to SMP instead of disconnected.
        event.setCancelled(true);
        getLogger().info("Intercepted LiteBans kick for " + event.getPlayer().getName() + "; routing to SMP jail.");
    }

    private void routeBan(UUID uuid, Entry entry) {
        if (!transferring.add(uuid)) return;
        Player target = Bukkit.getPlayer(uuid);
        if (target == null || !target.isOnline()) {
            transferring.remove(uuid);
            recentlyBanned.remove(uuid);
            getLogger().fine("Banned player " + uuid + " is offline; no immediate transfer.");
            return;
        }

        String server = getConfig().getString("target-server", "smp");
        byte[] payload = createBanPayload(uuid, target.getName(), entry);
        if (!forward(target, server, payload)) {
            transferring.remove(uuid);
            recentlyBanned.remove(uuid);
            target.kickPlayer(color("&cYour Practice ban is active. Contact staff if you believe this is an error."));
            return;
        }

        target.sendMessage(color(getConfig().getString(
                "messages.connecting",
                "&cYour Practice ban is active. Connecting you to SMP jail..."
        )));

        // Forward the authoritative punishment first so SMPCore can persist it
        // before the player completes the backend transfer.
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (target.isOnline()) connect(target, server);
            transferring.remove(uuid);
            recentlyBanned.remove(uuid);
        }, Math.max(1L, getConfig().getLong("transfer-delay-ticks", 10L)));
    }

    private void routeUnban(UUID uuid, Entry entry) {
        Player carrier = Bukkit.getPlayer(uuid);
        if (carrier == null) carrier = Bukkit.getOnlinePlayers().stream().findFirst().orElse(null);
        String server = getConfig().getString("target-server", "smp");
        byte[] payload = createUnbanPayload(uuid, entry);
        if (carrier == null || !forward(carrier, server, payload)) {
            queueUnban(payload);
        }
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Bukkit.getScheduler().runTaskLater(this, this::flushPendingUnbans, 20L);
    }

    private synchronized void queueUnban(byte[] payload) {
        pendingUnbans.add(Base64.getEncoder().encodeToString(payload));
        savePendingUnbans();
        getLogger().warning("Queued a Practice unban for delivery to SMP when a Practice player is online.");
    }

    private synchronized void loadPendingUnbans() {
        if (pendingFile == null || !pendingFile.exists()) return;
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(pendingFile);
        pendingUnbans.clear();
        pendingUnbans.addAll(yaml.getStringList("messages"));
    }

    private synchronized void savePendingUnbans() {
        if (pendingFile == null) return;
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("messages", new ArrayList<>(pendingUnbans));
        try {
            if (!pendingFile.getParentFile().exists()) pendingFile.getParentFile().mkdirs();
            yaml.save(pendingFile);
        } catch (IOException error) {
            getLogger().severe("Could not save pending unban queue: " + error.getMessage());
        }
    }

    private void flushPendingUnbans() {
        Player carrier = Bukkit.getOnlinePlayers().stream().findFirst().orElse(null);
        if (carrier == null) return;
        String server = getConfig().getString("target-server", "smp");
        synchronized (this) {
            var iterator = pendingUnbans.iterator();
            while (iterator.hasNext()) {
                String encoded = iterator.next();
                try {
                    byte[] payload = Base64.getDecoder().decode(encoded);
                    if (forward(carrier, server, payload)) iterator.remove();
                } catch (IllegalArgumentException error) {
                    iterator.remove();
                    getLogger().warning("Discarded invalid queued unban payload.");
                }
            }
            savePendingUnbans();
        }
    }

    private byte[] createBanPayload(UUID uuid, String playerName, Entry entry) {
        String externalId = readString(entry, "getId", "getRandomID");
        if (externalId == null || externalId.isBlank()) externalId = uuid.toString();
        String reason = readString(entry, "getReason");
        String issuer = readString(entry, "getBannedByName", "getExecutor", "getActor");
        long until = readLong(entry, "getUntil", "getExpiresAt");

        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF("BAN");
            out.writeUTF(getConfig().getString("bridge-secret", ""));
            out.writeUTF(uuid.toString());
            out.writeUTF(externalId);
            out.writeUTF(playerName);
            out.writeUTF(reason == null ? "Practice server ban" : reason);
            out.writeUTF(issuer == null ? "Practice staff" : issuer);
            out.writeLong(until > 0L ? until : -1L);
            return bytes.toByteArray();
        } catch (IOException error) {
            throw new IllegalStateException("Could not encode ban payload", error);
        }
    }

    private byte[] createUnbanPayload(UUID uuid, Entry entry) {
        String externalId = readString(entry, "getId", "getRandomID");
        if (externalId == null || externalId.isBlank()) externalId = uuid.toString();
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF("UNBAN");
            out.writeUTF(getConfig().getString("bridge-secret", ""));
            out.writeUTF(uuid.toString());
            out.writeUTF(externalId);
            return bytes.toByteArray();
        } catch (IOException error) {
            throw new IllegalStateException("Could not encode unban payload", error);
        }
    }

    private boolean forward(Player carrier, String targetServer, byte[] payload) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF("Forward");
            out.writeUTF(targetServer);
            out.writeUTF(JAIL_CHANNEL);
            out.writeShort(payload.length);
            out.write(payload);
            carrier.sendPluginMessage(this, BUNGEE_CHANNEL, bytes.toByteArray());
            return true;
        } catch (IOException error) {
            getLogger().severe("Failed to forward jail event to " + targetServer + ": " + error.getMessage());
            return false;
        }
    }

    private void connect(Player player, String targetServer) {
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF("Connect");
            out.writeUTF(targetServer);
            player.sendPluginMessage(this, BUNGEE_CHANNEL, bytes.toByteArray());
            getLogger().info("Requested proxy transfer for banned Practice player " + player.getName()
                    + " (" + player.getUniqueId() + ") to " + targetServer + ".");
        } catch (IOException error) {
            getLogger().severe("Failed to connect " + player.getName() + " to SMP: " + error.getMessage());
        }
    }

    private String readString(Object target, String... methods) {
        for (String method : methods) {
            try {
                Object value = target.getClass().getMethod(method).invoke(target);
                if (value != null) return String.valueOf(value);
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return null;
    }

    private long readLong(Object target, String... methods) {
        for (String method : methods) {
            try {
                Object value = target.getClass().getMethod(method).invoke(target);
                if (value instanceof Number number) return number.longValue();
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return -1L;
    }

    private String color(String input) {
        return ChatColor.translateAlternateColorCodes('&', input == null ? "" : input);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("banbridge.admin")) {
            sender.sendMessage(color("&cYou do not have permission."));
            return true;
        }
        if (args.length == 1 && args[0].equalsIgnoreCase("status")) {
            sender.sendMessage(color("&aBanBridge: enabled"));
            sender.sendMessage(color("&7LiteBans listener: " + (listenerRegistered.get() ? "&a registered" : "&c not registered")));
            sender.sendMessage(color("&7Target server: &f" + getConfig().getString("target-server", "smp")));
            sender.sendMessage(color("&7Bridge secret: " + (getConfig().getString("bridge-secret", "").isBlank() ? "&c missing" : "&a configured")));
            return true;
        }
        sender.sendMessage(color("&cUsage: /banbridge status"));
        return true;
    }
}
