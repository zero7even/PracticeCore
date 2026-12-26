package com.pixra.pixcore.command;

import com.pixra.pixcore.PixCore;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Forwards Practice-origin ban operations to SMPCore.
 * SMPCore remains the only punishment ledger and jail authority.
 */
public final class PunishmentBridgeCommand implements CommandExecutor {

    private static final String CHANNEL = "zero7even:jail";
    private static final String CREATE_PERMISSION = "pixcore.punishment.create";
    private static final String REMOVE_PERMISSION = "pixcore.punishment.remove";
    private static final Pattern DURATION_TOKEN =
            Pattern.compile("(\\d+)([smhdw])", Pattern.CASE_INSENSITIVE);

    private final PixCore plugin;

    public PunishmentBridgeCommand(PixCore plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String action = command.getName().toLowerCase(Locale.ROOT);
        if ("unban".equals(action)) {
            return handleUnban(sender, args);
        }
        if (!"ban".equals(action) && !"tempban".equals(action)) {
            return false;
        }
        if (!hasPermission(sender, CREATE_PERMISSION)) {
            sender.sendMessage(color("&cYou do not have permission."));
            return true;
        }
        boolean temporary = "tempban".equals(action);
        if (args.length < (temporary ? 2 : 1)) {
            sender.sendMessage(color(temporary
                    ? "&cUsage: /tempban <player> <time> [reason]"
                    : "&cUsage: /ban <player> [reason]"));
            return true;
        }

        Player target = findOnlinePlayer(args[0]);
        if (target == null) {
            sender.sendMessage(color("&cThe target must be online on Practice to receive the jail transfer."));
            return true;
        }

        int reasonIndex = 1;
        long expiresAt = 0L;
        if (temporary) {
            long duration = 0L;
            while (reasonIndex < args.length) {
                long token = parseDuration(args[reasonIndex]);
                if (token <= 0L) break;
                try {
                    duration = Math.addExact(duration, token);
                } catch (ArithmeticException exception) {
                    duration = -1L;
                    break;
                }
                reasonIndex++;
            }
            if (duration <= 0L || duration > Long.MAX_VALUE - System.currentTimeMillis()) {
                sender.sendMessage(color("&cInvalid duration. Examples: 30s, 15m, 2h, 5d, or 5d 15m."));
                return true;
            }
            expiresAt = System.currentTimeMillis() + duration;
        }

        String reason = join(args, reasonIndex, "No reason specified");
        String issuer = sender instanceof Player player ? player.getName() : "Console";
        UUID uuid = target.getUniqueId();
        String externalId = externalId(uuid);

        if (!bridgeEnabled()) {
            sender.sendMessage(color("&cThe Practice punishment bridge is disabled or not configured."));
            return true;
        }
        if (!sendForward(target, "BAN", uuid, externalId, target.getName(), reason, issuer, expiresAt)) {
            sender.sendMessage(color("&cCould not forward the punishment to Velocity."));
            return true;
        }

        target.sendMessage(color(plugin.getConfig().getString(
                "jail-bridge.messages.transfer",
                "&cYour Practice punishment is being processed. Connecting you to SMP..."
        )));
        String targetServer = plugin.getConfig().getString("jail-bridge.target-server", "smp");
        Bukkit.getScheduler().runTaskLater(plugin, () -> connectToServer(target, targetServer), 2L);
        sender.sendMessage(color("&aPunishment forwarded for " + target.getName() + "."));
        return true;
    }

    private boolean handleUnban(CommandSender sender, String[] args) {
        if (!hasPermission(sender, REMOVE_PERMISSION)) {
            sender.sendMessage(color("&cYou do not have permission."));
            return true;
        }
        if (args.length < 1) {
            sender.sendMessage(color("&cUsage: /unban <player> [reason]"));
            return true;
        }

        Player onlineTarget = findOnlinePlayer(args[0]);
        OfflinePlayer cachedTarget = onlineTarget == null ? Bukkit.getOfflinePlayerIfCached(args[0]) : null;
        UUID uuid = onlineTarget != null ? onlineTarget.getUniqueId()
                : cachedTarget != null ? cachedTarget.getUniqueId() : null;
        if (uuid == null) {
            sender.sendMessage(color("&cPlayer is not online and has no cached Practice profile."));
            return true;
        }

        Player carrier = onlineTarget != null ? onlineTarget : Bukkit.getOnlinePlayers().stream().findFirst().orElse(null);
        if (carrier == null) {
            sender.sendMessage(color("&cNo online player is available to forward the unban through Velocity."));
            return true;
        }
        if (!bridgeEnabled()) {
            sender.sendMessage(color("&cThe Practice punishment bridge is disabled or not configured."));
            return true;
        }

        String externalId = externalId(uuid);
        if (!sendForward(carrier, "UNBAN", uuid, externalId, "", "", "", 0L)) {
            sender.sendMessage(color("&cCould not forward the unban to Velocity."));
            return true;
        }
        String reason = join(args, 1, "Removed by Practice staff");
        sender.sendMessage(color("&aUnban request forwarded for " + args[0] + ". &7Reason: " + reason));
        return true;
    }

    private Player findOnlinePlayer(String name) {
        Player exact = Bukkit.getPlayerExact(name);
        if (exact != null) return exact;
        for (Player online : Bukkit.getOnlinePlayers()) {
            if (online.getName().equalsIgnoreCase(name)) return online;
        }
        return null;
    }

    private boolean bridgeEnabled() {
        return plugin.getConfig().getBoolean("jail-bridge.enabled", false)
                && !plugin.getConfig().getString("jail-bridge.bridge-secret", "").isBlank()
                && !plugin.getConfig().getString("jail-bridge.target-server", "smp").isBlank();
    }

    private boolean sendForward(Player carrier, String action, UUID uuid, String externalId,
                                String playerName, String reason, String issuer, long expiresAt) {
        try {
            ByteArrayOutputStream payloadBytes = new ByteArrayOutputStream();
            try (DataOutputStream payload = new DataOutputStream(payloadBytes)) {
                payload.writeUTF(action);
                payload.writeUTF(plugin.getConfig().getString("jail-bridge.bridge-secret", ""));
                payload.writeUTF(uuid.toString());
                payload.writeUTF(externalId);
                if ("BAN".equals(action)) {
                    payload.writeUTF(playerName);
                    payload.writeUTF(reason);
                    payload.writeUTF(issuer);
                    payload.writeLong(expiresAt);
                }
            }

            ByteArrayOutputStream packetBytes = new ByteArrayOutputStream();
            try (DataOutputStream packet = new DataOutputStream(packetBytes)) {
                packet.writeUTF("Forward");
                packet.writeUTF(plugin.getConfig().getString("jail-bridge.target-server", "smp"));
                packet.writeUTF(CHANNEL);
                packet.writeShort(payloadBytes.size());
                packet.write(payloadBytes.toByteArray());
            }
            carrier.sendPluginMessage(plugin, "BungeeCord", packetBytes.toByteArray());
            return true;
        } catch (IOException exception) {
            plugin.getLogger().warning("Could not encode " + action + " JailBridge message: " + exception.getMessage());
            return false;
        }
    }

    private void connectToServer(Player player, String server) {
        if (player == null || !player.isOnline()) return;
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream();
             DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeUTF("Connect");
            out.writeUTF(server);
            player.sendPluginMessage(plugin, "BungeeCord", bytes.toByteArray());
        } catch (IOException exception) {
            plugin.getLogger().warning("Could not connect punished player to " + server + ": " + exception.getMessage());
        }
    }

    private long parseDuration(String input) {
        if (input == null || input.isBlank()) return -1L;
        Matcher matcher = DURATION_TOKEN.matcher(input.trim());
        long total = 0L;
        int matched = 0;
        while (matcher.find()) {
            long amount;
            try {
                amount = Long.parseLong(matcher.group(1));
            } catch (NumberFormatException exception) {
                return -1L;
            }
            long multiplier = switch (matcher.group(2).toLowerCase(Locale.ROOT)) {
                case "s" -> 1_000L;
                case "m" -> 60_000L;
                case "h" -> 3_600_000L;
                case "d" -> 86_400_000L;
                case "w" -> 604_800_000L;
                default -> -1L;
            };
            if (multiplier <= 0L) return -1L;
            try {
                total = Math.addExact(total, Math.multiplyExact(amount, multiplier));
            } catch (ArithmeticException exception) {
                return -1L;
            }
            matched += matcher.group().length();
        }
        return matched == input.trim().length() ? total : -1L;
    }

    private String join(String[] args, int start, String fallback) {
        if (start >= args.length) return fallback;
        return String.join(" ", java.util.Arrays.copyOfRange(args, start, args.length));
    }

    private String externalId(UUID uuid) {
        // Stable per-player source key lets /unban revoke the same Practice-origin sentence.
        return "practice-" + uuid;
    }

    private boolean hasPermission(CommandSender sender, String permission) {
        return !(sender instanceof Player) || sender.hasPermission(permission);
    }

    private String color(String message) {
        return ChatColor.translateAlternateColorCodes('&', message == null ? "" : message);
    }
}
