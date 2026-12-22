package com.sigmahost.sigmarcon.http.handlers;

import com.sigmahost.sigmarcon.SigmaRCON;
import com.sigmahost.sigmarcon.util.JsonUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** GET /api/players — current online players: position, health, gamemode, held item. */
public final class PlayersHandler implements HttpHandler {

    private final SigmaRCON plugin;

    public PlayersHandler(SigmaRCON plugin) {
        this.plugin = plugin;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        CompletableFuture<List<Map<String, Object>>> future = new CompletableFuture<>();
        Bukkit.getScheduler().runTask(plugin, () -> {
            List<Map<String, Object>> list = new ArrayList<>();
            for (Player p : Bukkit.getOnlinePlayers()) {
                Location loc = p.getLocation();
                ItemStack held = p.getInventory().getItemInMainHand();
                // Use HashMap: Map.of() only supports up to 10 pairs and this is 12.
                Map<String, Object> entry = new HashMap<>();
                entry.put("name", p.getName());
                entry.put("bot", com.sigmahost.sigmarcon.automation.AutomationManager.isBot(p.getName()));
                entry.put("uuid", p.getUniqueId().toString());
                entry.put("world", loc.getWorld() != null ? loc.getWorld().getName() : "unknown");
                entry.put("x", loc.getX());
                entry.put("y", loc.getY());
                entry.put("z", loc.getZ());
                entry.put("yaw", loc.getYaw());
                entry.put("pitch", loc.getPitch());
                entry.put("health", p.getHealth());
                entry.put("maxHealth", p.getAttribute(org.bukkit.attribute.Attribute.GENERIC_MAX_HEALTH) != null
                        ? p.getAttribute(org.bukkit.attribute.Attribute.GENERIC_MAX_HEALTH).getValue() : 20.0);
                entry.put("foodLevel", p.getFoodLevel());
                entry.put("saturation", p.getSaturation());
                entry.put("gamemode", p.getGameMode().name());
                entry.put("heldItem", held == null || held.getType().isAir() ? "" : held.getType().name());
                list.add(entry);
            }
            future.complete(list);
        });

        try {
            List<Map<String, Object>> players = future.get(5, TimeUnit.SECONDS);
            byte[] body = JsonUtil.toJson(Map.of("players", players)).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        } catch (Exception e) {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        }
    }
}
