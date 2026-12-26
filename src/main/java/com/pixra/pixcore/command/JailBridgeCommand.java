package com.pixra.pixcore.command;

import com.pixra.pixcore.feature.punishment.JailBridgeManager;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;

public final class JailBridgeCommand implements CommandExecutor {

    private final JailBridgeManager manager;

    public JailBridgeCommand(JailBridgeManager manager) {
        this.manager = manager;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("pixcore.jailbridge.admin")) {
            sender.sendMessage(ChatColor.RED + "You do not have permission.");
            return true;
        }
        if (args.length == 0 || "status".equalsIgnoreCase(args[0])) {
            sender.sendMessage(ChatColor.GOLD + "Practice Jail Bridge");
            sender.sendMessage(ChatColor.GRAY + "Status: " + (manager.isEnabled() ? ChatColor.GREEN + "enabled" : ChatColor.RED + "disabled"));
            sender.sendMessage(ChatColor.GRAY + "Target: " + ChatColor.WHITE + manager.getTargetServer());
            sender.sendMessage(ChatColor.GRAY + "Pending messages: " + ChatColor.WHITE + manager.getPendingCount());
            return true;
        }
        if (args.length == 1 && "flush".equalsIgnoreCase(args[0])) {
            manager.flushPendingMessages();
            sender.sendMessage(ChatColor.GREEN + "Pending jail-bridge messages flush attempted.");
            return true;
        }
        sender.sendMessage(ChatColor.YELLOW + "Usage: /jailbridge <status|flush>");
        return true;
    }
}
