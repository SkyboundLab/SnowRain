package dev.snowrain;

import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.World;
import org.bukkit.block.Biome;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * /snowrain — Paper Brigadier command (BasicCommand).
 * Paper plugins cannot use getCommand()/plugin.yml commands; they must
 * register via JavaPlugin#registerCommand with a BasicCommand.
 * Permission is checked per subcommand inside execute(), so status/debug
 * stay available to everyone while on/off/reload need snowrain.toggle.
 */
public class SnowRainCommand implements BasicCommand {

    private static final List<String> SUBS = List.of("on", "off", "toggle", "status", "reload", "debug");

    private final SnowRainPlugin plugin;

    public SnowRainCommand(SnowRainPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void execute(CommandSourceStack source, String[] args) {
        CommandSender sender = source.getSender();
        String sub = args.length == 0 ? "toggle" : args[0].toLowerCase();
        switch (sub) {
            case "on", "off", "toggle" -> {
                if (!sender.hasPermission("snowrain.toggle")) {
                    sender.sendMessage(Component.text("You don't have permission to toggle SnowRain.", NamedTextColor.RED));
                    return;
                }
                boolean on = sub.equals("on") || (sub.equals("toggle") && !plugin.isEnabledToggle());
                if (sub.equals("on") && plugin.isEnabledToggle()) {
                    sender.sendMessage(Component.text("SnowRain is already ON.", NamedTextColor.YELLOW));
                    return;
                }
                if (sub.equals("off") && !plugin.isEnabledToggle()) {
                    sender.sendMessage(Component.text("SnowRain is already OFF.", NamedTextColor.YELLOW));
                    return;
                }
                plugin.setSnowEnabled(on);
                sender.sendMessage(on
                        ? Component.text("SnowRain ON — rain will fall as snow.", NamedTextColor.AQUA)
                        : Component.text("SnowRain OFF — biomes are being restored, rain is rain again.", NamedTextColor.YELLOW));
            }
            case "status" -> {
                if (!sender.hasPermission("snowrain.status")) {
                    sender.sendMessage(Component.text("You don't have permission to check SnowRain.", NamedTextColor.RED));
                    return;
                }
                sendStatus(sender);
            }
            case "reload" -> {
                if (!sender.hasPermission("snowrain.toggle")) {
                    sender.sendMessage(Component.text("You don't have permission to reload SnowRain.", NamedTextColor.RED));
                    return;
                }
                plugin.reloadSnowRainConfig();
                sender.sendMessage(Component.text("SnowRain config reloaded. Toggle is "
                        + (plugin.isEnabledToggle() ? "ON" : "OFF") + ".", NamedTextColor.GREEN));
            }
            case "debug" -> {
                if (!sender.hasPermission("snowrain.status")) {
                    sender.sendMessage(Component.text("You don't have permission to check SnowRain.", NamedTextColor.RED));
                    return;
                }
                sendDebug(sender, args);
            }
            default -> sender.sendMessage(Component.text("Usage: /snowrain [on|off|toggle|status|reload|debug]", NamedTextColor.YELLOW));
        }
    }

    @Override
    public Collection<String> suggest(CommandSourceStack source, String[] args) {
        if (args.length <= 1) {
            String prefix = args.length == 1 ? args[0].toLowerCase() : "";
            List<String> out = new ArrayList<>();
            for (String s : SUBS) {
                if (s.startsWith(prefix)) out.add(s);
            }
            return out;
        }
        return List.of();
    }

    private void sendStatus(CommandSender sender) {
        BiomeSwapper swapper = plugin.swapper();
        sender.sendMessage(Component.text("SnowRain: " + (plugin.isEnabledToggle() ? "ON" : "OFF")
                + " | snow biome: " + plugin.snowBiome().getKey()
                + " | only-while-raining: " + plugin.onlyWhileRaining(), NamedTextColor.AQUA));
        sender.sendMessage(Component.text("Chunks currently snowy: " + swapper.convertedCount()
                + " | queued to convert: " + swapper.pendingConvert()
                + " | queued to restore: " + swapper.pendingRestore()
                + " | converted total: " + swapper.convertedTotal()
                + " | restored total: " + swapper.restoredTotal(), NamedTextColor.GRAY));
        for (World world : plugin.getServer().getWorlds()) {
            if (!plugin.isTargetWorld(world)) continue;
            sender.sendMessage(Component.text("  " + world.getName() + ": "
                    + (world.hasStorm() ? "raining" : "clear")
                    + (world.isThundering() ? " + thunder" : "")
                    + " | snow active: " + plugin.isSnowActive(world), NamedTextColor.GRAY));
        }
    }

    private void sendDebug(CommandSender sender, String[] args) {
        World world;
        int x;
        int z;
        if (sender instanceof Player player) {
            world = player.getWorld();
            x = player.getLocation().getBlockX();
            z = player.getLocation().getBlockZ();
            if (args.length >= 3) {
                try {
                    x = Integer.parseInt(args[1]);
                    z = Integer.parseInt(args[2]);
                } catch (NumberFormatException ignored) {
                }
            }
        } else {
            if (args.length < 3) {
                sender.sendMessage(Component.text("Console usage: /snowrain debug <x> <z>", NamedTextColor.YELLOW));
                return;
            }
            world = plugin.getServer().getWorlds().get(0);
            try {
                x = Integer.parseInt(args[1]);
                z = Integer.parseInt(args[2]);
            } catch (NumberFormatException e) {
                sender.sendMessage(Component.text("Coordinates must be numbers.", NamedTextColor.RED));
                return;
            }
        }
        int surfaceY = world.getHighestBlockYAt(x, z);
        Biome atSurface = world.getBlockAt(x, surfaceY, z).getBiome();
        Biome at64 = world.getBlockAt(x, 64, z).getBiome();
        Biome atSea = world.getBlockAt(x, world.getSeaLevel(), z).getBiome();
        Biome atDeep = world.getBlockAt(x, -60, z).getBiome();
        Biome atHigh = world.getBlockAt(x, 200, z).getBiome();
        sender.sendMessage(Component.text("Debug " + world.getName() + " (" + x + ", " + z + "):", NamedTextColor.AQUA));
        sender.sendMessage(Component.text("  biome at surface y=" + surfaceY + ": " + atSurface.getKey()
                + " | at y=64: " + at64.getKey()
                + " | at sea level: " + atSea.getKey(), NamedTextColor.GRAY));
        sender.sendMessage(Component.text("  biome at y=-60: " + atDeep.getKey()
                + " | at y=200: " + atHigh.getKey(), NamedTextColor.GRAY));
        sender.sendMessage(Component.text("  top block: " + world.getBlockAt(x, surfaceY, z).getType()
                + " | block above: " + world.getBlockAt(x, surfaceY + 1, z).getType()
                + " | raining: " + world.hasStorm(), NamedTextColor.GRAY));
    }
}
