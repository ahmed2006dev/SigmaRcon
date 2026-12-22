package com.sigmahost.sigmarcon.http.handlers;

import com.sigmahost.sigmarcon.SigmaRCON;
import com.sigmahost.sigmarcon.util.JsonUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * GET /api/commands — the commands the server can actually execute right
 * now (registered commands + all aliases, including every plugin's commands
 * the moment they register). Lets the dashboard autocomplete against reality
 * instead of a hard-coded list, carry usage strings and descriptions, and
 * notice newly-installed plugin commands without a restart.
 */
public final class CommandsHandler implements HttpHandler {

    private final SigmaRCON plugin;

    public CommandsHandler(SigmaRCON plugin) {
        this.plugin = plugin;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        if (!exchange.getRequestMethod().equalsIgnoreCase("GET")) {
            byte[] body = "{\"error\":\"use GET\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(405, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
            return;
        }

        CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
        Bukkit.getScheduler().runTask(plugin, () -> {
            try {
                future.complete(collectCommands());
            } catch (Exception e) {
                future.completeExceptionally(e);
            }
        });

        try {
            Map<String, Object> data = future.get(3, TimeUnit.SECONDS);
            String json = JsonUtil.toJson(data);
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            OutputStream os = exchange.getResponseBody();
            os.write(body);
            os.close();
            exchange.close();
        } catch (Exception e) {
            byte[] body = ("{\"error\":\"commands failed: " + JsonUtil.escape(e.getMessage()) + "\"}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(500, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        }
    }

    /** {commands:[names...], usage:{cmd:str}, description:{cmd:str}, count:int} */
    private Map<String, Object> collectCommands() {
        Set<String> names = new HashSet<>();
        Map<String, String> usage = new LinkedHashMap<>();
        Map<String, String> description = new LinkedHashMap<>();

        for (Map.Entry<String, Command> e : Bukkit.getCommandMap().getKnownCommands().entrySet()) {
            String key = e.getKey();
            if (key == null) continue;
            String k = key.trim().toLowerCase();
            if (k.isEmpty()) continue;
            names.add(k);
            int colon = k.indexOf(':');
            if (colon >= 0) names.add(k.substring(colon + 1));  // "minecraft:say" -> "say"

            Command cmd = e.getValue();
            if (cmd == null) continue;
            String bare = colon >= 0 ? k.substring(colon + 1) : k;
            if (cmd.getUsage() != null && !cmd.getUsage().isEmpty() && !usage.containsKey(bare)) {
                String u = cmd.getUsage().replace("/", "").trim();
                if (!u.equals(bare)) usage.put(bare, u);
            }
            if (cmd.getDescription() != null && !cmd.getDescription().isEmpty() && !description.containsKey(bare)) {
                description.put(bare, cmd.getDescription().trim());
            }
        }

        List<String> list = new ArrayList<>(names);
        list.sort(Comparator.naturalOrder());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("commands", list);
        out.put("usage", usage);
        out.put("description", description);
        out.put("count", list.size());
        return out;
    }
}