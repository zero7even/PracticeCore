package net.zero7even.banbridge;

import litebans.api.Entry;
import litebans.api.Events;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

public final class BanBridgePlugin extends JavaPlugin {

    private static final String BUNGEE_CHANNEL = "BungeeCord";
    private final AtomicBoolean listenerRegistered = new AtomicBoolean(false);

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getServer().getMessenger().registerOutgoingPluginChannel(this, BUNGEE_CHANNEL);

        if (Bukkit.getPluginManager().getPlugin("LiteBans") == null) {
            getLogger().severe("LiteBans is required. Disabling BanBridge.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        try {
            Events.get().register(new Events.Listener() {
                @Override
                public void entryAdded(Entry entry) {
                    if (entry == null || !"ban".equalsIgnoreCase(entry.getType())) {
                        return;
                    }

                    String rawUuid = entry.getUuid();
                    if (rawUuid == null || rawUuid.isBlank()) {
                        return;
                    }

                    final UUID uuid;
                    try {
                        uuid = UUID.fromString(rawUuid);
                    } catch (IllegalArgumentException ignored) {
                        getLogger().warning("Ignoring LiteBans ban entry with invalid UUID: " + rawUuid);
                        return;
                    }

                    // LiteBans callbacks are asynchronous. Resolve and message the player
                    // only on the server thread.
                    Bukkit.getScheduler().runTask(BanBridgePlugin.this, () -> routeBannedPlayer(uuid));
                }
            });
            listenerRegistered.set(true);
        } catch (Throwable error) {
            getLogger().severe("Could not register LiteBans API listener: " + error.getMessage());
            getLogger().severe("Ensure the local compile dependency matches the installed LiteBans version.");
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        getLogger().info("BanBridge enabled. LiteBans ban events will route online players to "
                + getConfig().getString("target-server", "smp") + ".");
    }

    @Override
    public void onDisable() {
        getServer().getMessenger().unregisterOutgoingPluginChannel(this, BUNGEE_CHANNEL);
    }

    private void routeBannedPlayer(UUID uuid) {
        Player player = Bukkit.getPlayer(uuid);
        if (player == null || !player.isOnline()) {
            getLogger().fine("Banned player " + uuid + " is not online on Practice; no server transfer needed.");
            return;
        }

        String target = getConfig().getString("target-server", "smp");
        if (target == null || target.isBlank()) {
            getLogger().severe("target-server is empty; cannot route banned player " + player.getName());
            return;
        }

        player.sendMessage(color(getConfig().getString(
                "messages.connecting",
                "&cYour Practice ban is active. Connecting you to SMP jail..."
        )));

        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF("Connect");
            out.writeUTF(target);
            player.sendPluginMessage(this, BUNGEE_CHANNEL, bytes.toByteArray());
            getLogger().info("Requested proxy transfer for banned Practice player " + player.getName()
                    + " (" + uuid + ") to " + target + ".");
        } catch (IOException error) {
            getLogger().severe("Failed to send proxy transfer for " + player.getName() + ": " + error.getMessage());
        }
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
            return true;
        }
        sender.sendMessage(color("&cUsage: /banbridge status"));
        return true;
    }
}
