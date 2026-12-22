package com.sigmahost.sigmarcon.http.handlers;

import com.sigmahost.sigmarcon.SigmaRCON;
import com.sigmahost.sigmarcon.util.JsonUtil;
import com.sigmahost.sigmarcon.util.OfflinePlayerStats;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * GET /api/player-stats?name=&lt;name&gt; — health, hunger and gamemode for a
 * single player. Online players are read live from Bukkit; offline players
 * come from their NBT file (world/playerdata/&lt;uuid&gt;.dat), so a click on
 * any player card — online or offline — returns full vitals.
 */
public final class PlayerStatsHandler implements HttpHandler {

    private final SigmaRCON plugin;

    public PlayerStatsHandler(SigmaRCON plugin) {
        this.plugin = plugin;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        if (!exchange.getRequestMethod().equalsIgnoreCase("GET")) {
            send(exchange, 405, Map.of("error", "use GET"));
            return;
        }
        String q = exchange.getRequestURI().getQuery();
        String name = queryValue(q, "name");
        if (name == null || name.isBlank()) {
            send(exchange, 400, Map.of("error", "missing name"));
            return;
        }
        final String needle = name.trim();

        CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
        Bukkit.getScheduler().runTask(plugin, () -> future.complete(resolve(needle)));

        try {
            Map<String, Object> out = future.get(5, TimeUnit.SECONDS);
            send(exchange, 200, out);
        } catch (Exception e) {
            plugin.getLogger().warning("SigmaRCON: /api/player-stats failed: " + e);
            send(exchange, 200, Map.of("ok", false, "error", "player stats lookup failed", "name", needle));
        }
    }

    private Map<String, Object> resolve(String name) {
        // 1) is the player online right now? — live Bukkit data wins.
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getName().equalsIgnoreCase(name)) return online(p);
        }

        // 2) offline (or on a whitelisted world) — read their .dat file.
        UUID uuid = uuidFor(name);
        File dat = findPlayerData(uuid);
        Map<String, Object> stats = dat != null ? OfflinePlayerStats.read(dat) : null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("name", name);
        out.put("uuid", uuid != null ? uuid.toString() : "");
        out.put("online", false);
        if (stats != null) {
            out.put("found", true);
            out.putAll(stats);
        } else {
            out.put("found", false);
            out.put("hint", "No saved player data found — has this player ever joined this server?");
        }
        return out;
    }

    private Map<String, Object> online(Player p) {
        org.bukkit.Location loc = p.getLocation();
        ItemStack held = p.getInventory().getItemInMainHand();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("name", p.getName());
        m.put("uuid", p.getUniqueId().toString());
        m.put("online", true);
        m.put("health", p.getHealth());
        m.put("maxHealth", p.getAttribute(org.bukkit.attribute.Attribute.GENERIC_MAX_HEALTH) != null
                ? p.getAttribute(org.bukkit.attribute.Attribute.GENERIC_MAX_HEALTH).getValue() : 20.0);
        m.put("foodLevel", p.getFoodLevel());
        m.put("saturation", p.getSaturation());
        m.put("gamemode", p.getGameMode().name());
        m.put("dimension", loc.getWorld() != null ? loc.getWorld().getName() : "unknown");
        m.put("world", loc.getWorld() != null ? loc.getWorld().getName() : "unknown");
        m.put("x", loc.getX());
        m.put("y", loc.getY());
        m.put("z", loc.getZ());
        m.put("heldItem", held == null || held.getType().isAir() ? "" : held.getType().name());
        return m;
    }

    private static UUID uuidFor(String name) {
        for (OfflinePlayer op : Bukkit.getOfflinePlayers()) {
            if (op.getName() != null && op.getName().equalsIgnoreCase(name) && op.getUniqueId() != null) {
                return op.getUniqueId();
            }
        }
        try {
            return Bukkit.getOfflinePlayer(name).getUniqueId();
        } catch (Throwable t) {
            return null;
        }
    }

    private static File findPlayerData(UUID uuid) {
        if (uuid == null) return null;
        File best = null;
        for (World w : Bukkit.getWorlds()) {
            if (w == null || w.getWorldFolder() == null) continue;
            File dat = new File(w.getWorldFolder(), "playerdata" + File.separator + uuid + ".dat");
            if (dat.isFile()) {
                // prefer the overworld copy (writes land there for offline players)
                best = dat;
                if ((w.getEnvironment() == World.Environment.NORMAL)) return dat;
            }
        }
        return best;
    }

    private static String queryValue(String query, String key) {
        if (query == null) return null;
        for (String pair : query.split("&")) {
            int i = pair.indexOf('=');
            if (i < 0) continue;
            String k = pair.substring(0, i);
            if (!k.equals(key)) continue;
            try {
                return java.net.URLDecoder.decode(pair.substring(i + 1), StandardCharsets.UTF_8);
            } catch (Exception e) {
                return pair.substring(i + 1);
            }
        }
        return null;
    }

    private void send(HttpExchange exchange, int status, Object payload) throws IOException {
        byte[] body = JsonUtil.toJson(payload).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}