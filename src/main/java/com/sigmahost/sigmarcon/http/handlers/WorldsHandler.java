package com.sigmahost.sigmarcon.http.handlers;

import com.sigmahost.sigmarcon.SigmaRCON;
import com.sigmahost.sigmarcon.util.JsonUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.bukkit.Bukkit;
import org.bukkit.GameRule;
import org.bukkit.World;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * GET/POST /api/worlds — world time, weather and gamerules.
 *
 *   GET  /api/worlds                            → every world with its state + gamerules
 *   POST /api/worlds/&lt;world&gt;/time       { "time": 6000 | "noon" | "sunset" | ... }
 *   POST /api/worlds/&lt;world&gt;/weather    { "weather": "clear" | "rain" | "thunder" }
 *   POST /api/worlds/&lt;world&gt;/gamerule   { "rule": "doDaylightCycle", "value": true }
 */
public final class WorldsHandler implements HttpHandler {

    private static final int DAY_NIGHT_TICKS = 24000;

    private final SigmaRCON plugin;

    public WorldsHandler(SigmaRCON plugin) {
        this.plugin = plugin;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        String rest = path.startsWith("/api/worlds") ? path.substring("/api/worlds".length()) : "";

        if (rest.isEmpty() || "/".equals(rest)) {
            if ("GET".equalsIgnoreCase(method)) {
                send(exchange, 200, allWorlds());
            } else {
                send(exchange, 405, Map.of("error", "method not allowed"));
            }
            return;
        }

        String[] seg = rest.substring(1).split("/");
        String worldName = URLDecoder.decode(seg[0], StandardCharsets.UTF_8);
        World world = Bukkit.getWorld(worldName);
        if (world == null) {
            send(exchange, 404, Map.of("error", "no such world: " + worldName));
            return;
        }
        if (!"POST".equalsIgnoreCase(method)) {
            send(exchange, 405, Map.of("error", "method not allowed"));
            return;
        }
        if (seg.length < 2 || seg[1].isEmpty()) {
            send(exchange, 400, Map.of("error", "missing action (time | weather | gamerule)"));
            return;
        }

        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        switch (seg[1]) {
            case "time":
                handleTime(exchange, world, body);
                break;
            case "weather":
                handleWeather(exchange, world, body);
                break;
            case "gamerule":
                handleGameRule(exchange, world, body);
                break;
            default:
                send(exchange, 404, Map.of("error", "unknown action: " + seg[1]));
        }
    }

    private void handleTime(HttpExchange exchange, World world, String body) throws IOException {
        String raw = scalarValue(body, "time");
        if (raw == null || raw.isEmpty()) {
            send(exchange, 400, Map.of("error", "missing time"));
            return;
        }
        Integer ticks = presetTicks(raw);
        if (ticks == null) {
            try {
                ticks = Integer.parseInt(raw.trim());
            } catch (NumberFormatException e) {
                send(exchange, 400, Map.of("error", "bad time value: " + raw));
                return;
            }
        }
        final int target = ticks;
        if (!runOnMain(() -> world.setTime(target))) {
            send(exchange, 500, Map.of("error", "failed to set time on server thread"));
            return;
        }
        long now = world.getTime() % DAY_NIGHT_TICKS;
        send(exchange, 200, Map.of(
                "ok", true, "world", world.getName(),
                "time", now,
                "date", dateLabel(now)));
    }

    private void handleWeather(HttpExchange exchange, World world, String body) throws IOException {
        String w = scalarValue(body, "weather");
        if (w == null) {
            send(exchange, 400, Map.of("error", "missing weather"));
            return;
        }
        switch (w.toLowerCase()) {
            case "clear":
                if (!runOnMain(() -> {
                    world.setStorm(false);
                    world.setThundering(false);
                })) { send(exchange, 500, Map.of("error", "failed to set weather on server thread")); return; }
                break;
            case "rain":
                if (!runOnMain(() -> {
                    world.setStorm(true);
                    world.setThundering(false);
                    world.setWeatherDuration(12000);
                })) { send(exchange, 500, Map.of("error", "failed to set weather on server thread")); return; }
                break;
            case "thunder":
                if (!runOnMain(() -> {
                    world.setStorm(true);
                    world.setThundering(true);
                    world.setWeatherDuration(12000);
                    world.setThunderDuration(6000);
                })) { send(exchange, 500, Map.of("error", "failed to set weather on server thread")); return; }
                break;
            default:
                send(exchange, 400, Map.of("error", "weather must be clear | rain | thunder"));
                return;
        }
        send(exchange, 200, Map.of(
                "ok", true, "world", world.getName(),
                "storm", world.hasStorm(),
                "thundering", world.isThundering()));
    }

    private void handleGameRule(HttpExchange exchange, World world, String body) throws IOException {
        String ruleName = scalarValue(body, "rule");
        String value = scalarValue(body, "value");
        if (ruleName == null || value == null) {
            send(exchange, 400, Map.of("error", "missing rule or value"));
            return;
        }
        GameRule<?> rule = findRule(ruleName);
        if (rule == null) {
            send(exchange, 404, Map.of("error", "unknown gamerule: " + ruleName));
            return;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("world", world.getName());
        out.put("rule", ruleName);
        try {
            if (!runOnMain(() -> setRuleValue(world, rule, value))) {
                send(exchange, 500, Map.of("error", "failed to apply gamerule on server thread"));
                return;
            }
            out.put("value", world.getGameRuleValue(rule));
        } catch (RuntimeException e) {
            send(exchange, 400, Map.of("error", "bad value for " + ruleName + ": " + e.getMessage()));
            return;
        }
        send(exchange, 200, out);
    }

    private void setRuleValue(World world, GameRule<?> rule, String raw) {
        if (rule.getType() == Boolean.class) {
            world.setGameRule(ruleAs(rule), Boolean.parseBoolean(raw));
        } else if (rule.getType() == Integer.class) {
            world.setGameRule(ruleAs(rule), Integer.parseInt(raw.trim()));
        } else {
            throw new IllegalArgumentException("unsupported gamerule type");
        }
    }

    @SuppressWarnings("unchecked")
    private <T> GameRule<T> ruleAs(GameRule<?> rule) {
        return (GameRule<T>) rule;
    }

    private GameRule<?> findRule(String name) {
        String needle = name.toLowerCase();
        for (GameRule<?> r : GameRule.values()) {
            if (r.getName().toLowerCase().equals(needle)) return r;
        }
        return null;
    }

    private Map<String, Object> allWorlds() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Object> worlds = new ArrayList<>();
        if (Bukkit.isPrimaryThread()) {
            for (World w : Bukkit.getWorlds()) worlds.add(buildWorld(w));
        } else {
            CountDownLatch latch = new CountDownLatch(1);
            Bukkit.getScheduler().runTask(plugin, () -> {
                try {
                    for (World w : Bukkit.getWorlds()) worlds.add(buildWorld(w));
                } finally { latch.countDown(); }
            });
            try { latch.await(2, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        out.put("worlds", worlds);
        return out;
    }

    private Map<String, Object> buildWorld(World w) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", w.getName());
        m.put("env", w.getEnvironment().name());
        try {
            long time = w.getTime() % DAY_NIGHT_TICKS;
            m.put("time", time);
            m.put("fullTime", w.getFullTime());
            m.put("date", dateLabel(time));
            m.put("storm", w.hasStorm());
            m.put("thundering", w.isThundering());
            Map<String, Object> gr = new LinkedHashMap<>();
            List<String> grErrors = new ArrayList<>();
            for (GameRule<?> rule : GameRule.values()) {
                try {
                    gr.put(rule.getName().toLowerCase(), w.getGameRuleValue(rule));
                } catch (Throwable t) {
                    grErrors.add(rule.getName() + ": " + t.getClass().getSimpleName()
                            + ": " + (t.getMessage() == null ? "" : t.getMessage()));
                }
            }
            m.put("gamerules", gr);
            if (!grErrors.isEmpty()) m.put("gameruleErrors", grErrors);
        } catch (Throwable t) {
            m.put("error", t.getClass().getName() + ": " + (t.getMessage() == null ? "" : t.getMessage()));
            m.put("time", (w.getTime() % DAY_NIGHT_TICKS));
            m.put("gamerules", new LinkedHashMap<String, Object>());
        }
        return m;
    }

    private Integer presetTicks(String preset) {
        switch (preset.toLowerCase()) {
            case "sunrise": return 0;
            case "day": return 1000;
            case "morning": return 1000;
            case "noon": return 6000;
            case "sunset": return 12000;
            case "night": return 13000;
            case "midnight": return 18000;
            default: return null;
        }
    }

    private String dateLabel(long tick) {
        long ticks = tick % DAY_NIGHT_TICKS;
        long minutes = Math.floorDiv(ticks, 50) % 1200;
        long hours = Math.floorDiv(ticks, 1000);
        return hours + ":" + String.format("%02d", minutes);
    }

    /** Runs on the server main thread (Bukkit world state must not be mutated
     *  from the JDK HTTP thread pool). Falls back to direct execution if the
     *  scheduler is unavailable (e.g. during shutdown). Returns false and logs
     *  the failure when the action throws, so the exception never escapes a
     *  scheduled Bukkit task (which would spam "Task #N generated an
     *  exception" every poll). */
    private boolean runOnMain(Runnable r) {
        if (Bukkit.isPrimaryThread()) { return runQuietly(r); }
        CountDownLatch latch = new CountDownLatch(1);
        final Throwable[] err = new Throwable[1];
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                try { r.run(); } catch (Throwable t) { err[0] = t; } finally { latch.countDown(); }
            });
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (err[0] != null) {
            plugin.getLogger().warning("SigmaRCON: /api/worlds operation failed: "
                    + err[0].getClass().getName() + ": " + err[0].getMessage());
            return false;
        }
        return true;
    }

    private boolean runQuietly(Runnable r) {
        try { r.run(); return true; }
        catch (Throwable t) {
            plugin.getLogger().warning("SigmaRCON: /api/worlds operation failed: "
                    + t.getClass().getName() + ": " + t.getMessage());
            return false;
        }
    }

    /** Minimal JSON string-scalar extraction for this plugin's own POST bodies:
        {"key": "value"} with a string, number or boolean value. */
    private static String scalarValue(String json, String key) {
        int i = json.indexOf('"' + key + '"');
        if (i < 0) return null;
        int j = json.indexOf(':', i);
        if (j < 0) return null;
        int k = j + 1;
        while (k < json.length() && (json.charAt(k) == ' ' || json.charAt(k) == '\t' || json.charAt(k) == '\n' || json.charAt(k) == '\r')) k++;
        if (k >= json.length()) return null;
        if (json.charAt(k) == '"') {
            StringBuilder sb = new StringBuilder();
            boolean esc = false;
            for (int c = k + 1; c < json.length(); c++) {
                char ch = json.charAt(c);
                if (esc) {
                    sb.append(ch);
                    esc = false;
                } else if (ch == '\\') {
                    esc = true;
                } else if (ch == '"') {
                    return sb.toString();
                } else {
                    sb.append(ch);
                }
            }
            return null;
        }
        int end = k;
        while (end < json.length()) {
            char c = json.charAt(end);
            if (Character.isLetterOrDigit(c) || c == '-' || c == '.' || c == '_') end++;
            else break;
        }
        if (end == k) return null;
        return json.substring(k, end);
    }

    private void send(HttpExchange exchange, int status, Object payload) throws IOException {
        byte[] body = JsonUtil.toJson(payload).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}