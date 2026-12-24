package com.sigmahost.sigmarcon.http.handlers;

import com.sigmahost.sigmarcon.SigmaRCON;
import com.sigmahost.sigmarcon.automation.AutomationManager;
import com.sigmahost.sigmarcon.automation.MinecraftBot;
import com.sigmahost.sigmarcon.automation.Schedule;
import com.sigmahost.sigmarcon.util.JsonParse;
import com.sigmahost.sigmarcon.util.JsonUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.bukkit.Bukkit;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * /api/automation — keep-awake bot, freeze-time and schedules.
 *
 *   GET    /api/automation                          status of everything + the schedule list
 *   POST   /api/automation/config                   {"keepalive":{...},"freeze":{...}}
 *   POST   /api/automation/schedules                add or replace a job (send "id" to replace)
 *   DELETE /api/automation/schedules?id=            delete a job
 *   POST   /api/automation/schedules/run?id=        run a job now
 *   POST   /api/automation/schedules/enable?id=&value=true|false
 *   POST   /api/automation/keepalive/test           send the bot right now and report what happened
 *
 * keepalive config fields: enabled, host, port, minutes, stay, name, maxInRow, actions{...} and the timetable:
 *   mode "visit"|"stay"|"off"      what applies outside every time window
 *   stayMinutes                    quiet minutes before a staying bot comes in (default 1)
 *   holdMax                        safety limit of one stay, in minutes (default 360)
 *   windows [{days:["mon",..],from:"00:00",to:"08:00",mode:"stay",minutes:0}]   replaces the whole list
 */
public final class AutomationHandler implements HttpHandler {

    private final SigmaRCON plugin;
    private final AutomationManager auto;

    public AutomationHandler(SigmaRCON plugin, AutomationManager auto) {
        this.plugin = plugin;
        this.auto = auto;
    }

    @Override
    public void handle(HttpExchange ex) throws IOException {
        try {
            route(ex);
        } catch (IllegalArgumentException e) {
            send(ex, 400, Map.of("error", "bad request: " + e.getMessage()));
        } catch (Exception e) {
            send(ex, 500, Map.of("error", "failed: " + e.getMessage()));
        }
    }

    private void route(HttpExchange ex) throws Exception {
        String method = ex.getRequestMethod().toUpperCase();
        String path = ex.getRequestURI().getPath();
        String rest = path.length() > "/api/automation".length() ? path.substring("/api/automation".length()) : "";
        if (rest.endsWith("/")) rest = rest.substring(0, rest.length() - 1);
        Map<String, String> q = query(ex.getRequestURI().getRawQuery());

        if (rest.isEmpty()) {
            if (!method.equals("GET")) { send(ex, 405, Map.of("error", "use GET")); return; }
            send(ex, 200, onMain(auto::status));
            return;
        }
        if (!method.equals("POST") && !method.equals("DELETE")) { send(ex, 405, Map.of("error", "method not allowed")); return; }
        String body = method.equals("POST") ? new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8) : "";

        switch (rest) {
            case "/config" -> {
                Map<String, Object> b = JsonParse.object(body);
                Map<String, Object> k = JsonParse.map(b, "keepalive");
                Map<String, Object> f = JsonParse.map(b, "freeze");
                String[] err = new String[1];
                onMain(() -> {
                    if (k != null) {
                        err[0] = auto.configureKeepAwake(
                                k.containsKey("enabled") ? JsonParse.bool(k, "enabled", false) : null,
                                k.containsKey("host") ? JsonParse.str(k, "host", "") : null,
                                k.containsKey("port") ? (int) JsonParse.lng(k, "port", 0) : null,
                                k.containsKey("minutes") ? (int) JsonParse.lng(k, "minutes", 8) : null,
                                k.containsKey("stay") ? (int) JsonParse.lng(k, "stay", 8) : null,
                                k.containsKey("name") ? JsonParse.str(k, "name", "Sigma_Bot") : (k.containsKey("prefix") ? JsonParse.str(k, "prefix", "Sigma_Bot") : null),
                                k.containsKey("maxInRow") ? (int) JsonParse.lng(k, "maxInRow", 0) : null);
                    }
                    if (err[0] == null && k != null && (k.containsKey("mode") || k.containsKey("stayMinutes") || k.containsKey("holdMax") || k.containsKey("windows"))) {
                        err[0] = auto.configurePlan(
                                k.containsKey("mode") ? JsonParse.str(k, "mode", "visit") : null,
                                k.containsKey("stayMinutes") ? (Integer) (int) JsonParse.lng(k, "stayMinutes", 1) : null,
                                k.containsKey("holdMax") ? (Integer) (int) JsonParse.lng(k, "holdMax", 360) : null,
                                k.get("windows") instanceof List<?> wl ? wl : null);
                    }
                    if (err[0] == null && k != null && JsonParse.map(k, "actions") != null) {
                        Map<String, Object> ac = JsonParse.map(k, "actions");
                        List<String> cl = null;
                        if (ac.get("commands") instanceof List<?> l) { cl = new ArrayList<>(); for (Object o : l) cl.add(String.valueOf(o)); }
                        err[0] = auto.configureBotActions(
                                ac.containsKey("say") ? JsonParse.str(ac, "say", "") : null, cl,
                                ac.containsKey("breakEnabled") ? JsonParse.bool(ac, "breakEnabled", false) : null,
                                ac.containsKey("breakWorld") ? JsonParse.str(ac, "breakWorld", "") : null,
                                ac.containsKey("breakX") ? (Integer) (int) JsonParse.lng(ac, "breakX", 0) : null,
                                ac.containsKey("breakY") ? (Integer) (int) JsonParse.lng(ac, "breakY", 0) : null,
                                ac.containsKey("breakZ") ? (Integer) (int) JsonParse.lng(ac, "breakZ", 0) : null,
                                ac.containsKey("delay") ? (Integer) (int) JsonParse.lng(ac, "delay", 1) : null);
                    }
                    if (err[0] == null && f != null) {
                        List<String> worlds = null;
                        if (f.get("worlds") instanceof List<?> l) {
                            worlds = new ArrayList<>();
                            for (Object o : l) worlds.add(String.valueOf(o));
                        }
                        auto.configureFreeze(
                                f.containsKey("enabled") ? JsonParse.bool(f, "enabled", false) : null,
                                f.containsKey("weather") ? JsonParse.bool(f, "weather", true) : null,
                                worlds);
                    }
                    return null;
                });
                if (err[0] != null) { send(ex, 400, Map.of("error", err[0])); return; }
                send(ex, 200, onMain(auto::status));
            }
            case "/schedules" -> {
                if (method.equals("DELETE")) {
                    String id = q.get("id");
                    if (id == null) { send(ex, 400, Map.of("error", "missing id")); return; }
                    boolean ok = auto.remove(id);
                    send(ex, ok ? 200 : 404, Map.of("ok", ok));
                    return;
                }
                Map<String, Object> b = JsonParse.object(body);
                Schedule s = new Schedule();
                s.id = JsonParse.str(b, "id", null);
                s.name = cut(JsonParse.str(b, "name", ""), 60);
                s.type = JsonParse.str(b, "type", "interval").toLowerCase();
                s.everySeconds = JsonParse.lng(b, "every", 3600);
                s.at = JsonParse.str(b, "at", "");
                s.date = JsonParse.str(b, "date", "");
                s.condition = JsonParse.str(b, "condition", "always").toLowerCase();
                s.enabled = JsonParse.bool(b, "enabled", true);
                if (b.get("commands") instanceof List<?> l) {
                    for (Object o : l) {
                        String c = cut(String.valueOf(o).trim(), 256);
                        if (!c.isEmpty()) s.commands.add(c);
                    }
                }
                String err = auto.upsert(s);
                if (err != null) { send(ex, 400, Map.of("error", err)); return; }
                send(ex, 200, Map.of("ok", true, "id", s.id));
            }
            case "/schedules/run" -> {
                Schedule s = auto.find(String.valueOf(q.get("id")));
                if (s == null) { send(ex, 404, Map.of("error", "no such schedule")); return; }
                onMain(() -> { auto.execute(s); return null; });
                send(ex, 200, Map.of("ok", true));
            }
            case "/schedules/enable" -> {
                Schedule s = auto.find(String.valueOf(q.get("id")));
                if (s == null) { send(ex, 404, Map.of("error", "no such schedule")); return; }
                s.enabled = !"false".equalsIgnoreCase(q.get("value"));
                if (s.enabled && s.type.equals("once")) s.runs = 0;
                auto.saveSchedules();
                send(ex, 200, Map.of("ok", true, "enabled", s.enabled));
            }
            case "/keepalive/test" -> {
                // answer as soon as the bot is in the game (or has failed): there is no need to wait for it to leave again
                CompletableFuture<Map<String, Object>> first = new CompletableFuture<>();
                boolean started = onMain(() -> auto.runVisit(
                        r -> first.complete(describe(r, false)),
                        r -> first.complete(describe(r, true))));
                if (!started) { send(ex, 409, Map.of("error", auto.isHolding() ? "the bot is already staying in the game" : "the bot is already on its way")); return; }
                try {
                    send(ex, 200, first.get(40, TimeUnit.SECONDS));
                } catch (java.util.concurrent.TimeoutException te) {
                    send(ex, 202, Map.of("ok", true, "note", "the bot is still connecting"));
                }
            }
            default -> send(ex, 404, Map.of("error", "unknown automation endpoint"));
        }
    }

    private static Map<String, Object> describe(MinecraftBot.Result r, boolean joined) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", r.ok());
        out.put("joined", joined);
        out.put("stage", r.stage);
        out.put("reply", r.reply);
        out.put("bot", r.botName);
        out.put("protocol", r.protocol);
        out.put("ms", r.millis);
        out.put("error", r.error);
        out.put("trail", r.trail);
        return out;
    }

    private static String cut(String s, int max) { return s.length() > max ? s.substring(0, max) : s; }

    private static Map<String, String> query(String raw) {
        Map<String, String> m = new LinkedHashMap<>();
        if (raw == null) return m;
        for (String p : raw.split("&")) {
            int i = p.indexOf('=');
            String k = i < 0 ? p : p.substring(0, i);
            String v = i < 0 ? "" : p.substring(i + 1);
            m.put(URLDecoder.decode(k, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8));
        }
        return m;
    }

    /** Runs {@code job} on the server thread and waits for it. */
    private <T> T onMain(Supplier<T> job) throws Exception {
        if (Bukkit.isPrimaryThread()) return job.get();
        CompletableFuture<T> f = new CompletableFuture<>();
        Bukkit.getScheduler().runTask(plugin, () -> {
            try { f.complete(job.get()); } catch (Throwable t) { f.completeExceptionally(t); }
        });
        return f.get(8, TimeUnit.SECONDS);
    }

    private void send(HttpExchange ex, int status, Object payload) throws IOException {
        byte[] body = JsonUtil.toJson(payload).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }
}
