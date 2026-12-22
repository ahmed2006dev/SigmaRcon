package com.sigmahost.sigmarcon.http.handlers;

import com.sigmahost.sigmarcon.SigmaRCON;
import com.sigmahost.sigmarcon.util.JsonUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.bukkit.Bukkit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * POST /api/complete — live in-game command completion.
 *
 * Delegates to the server's own tab-completion (the exact suggestions a
 * player in the game sees), so typing /title @p ti… returns whatever
 * vanilla offers, including selectors, resource locations and text. Runs on
 * the main thread just like the in-game console does.
 *
 *   POST /api/complete  { "line": "title @p ti" }
 *   → { "ok": true, "suggestions": ["title","subtitle","@a","@p",...] }
 */
public final class CompleteHandler implements HttpHandler {

    private final SigmaRCON plugin;

    public CompleteHandler(SigmaRCON plugin) {
        this.plugin = plugin;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        if (!exchange.getRequestMethod().equalsIgnoreCase("POST")) {
            send(exchange, 405, Map.of("error", "use POST"));
            return;
        }

        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String line = scalarValue(body, "line");
        if (line == null) line = "";
        // IMPORTANT: strip leading slash(es) but KEEP a trailing space.
        // "/lp " means "the command word is done, show its first argument"
        // while "/lp" (no space) means "still completing the command word".
        // A blanket trim() at this point erased that signal, so tabComplete
        // only ever saw "lp" and offered sibling commands instead of args.
        String input = line;
        while (input.startsWith("/")) input = input.substring(1);

        if (input.isBlank()) {
            send(exchange, 200, Map.of("ok", true, "suggestions", java.util.Collections.emptyList()));
            return;
        }
        final String needle = input;

        CompletableFuture<List<String>> future = new CompletableFuture<>();
        Bukkit.getScheduler().runTask(plugin, () -> {
            try {
                future.complete(complete(needle));
            } catch (Throwable t) {
                future.completeExceptionally(t);
            }
        });

        try {
            List<String> suggestions = future.get(3, TimeUnit.SECONDS);
            send(exchange, 200, Map.of("ok", true, "suggestions", suggestions));
        } catch (Exception e) {
            plugin.getLogger().warning("SigmaRCON: /api/complete failed: "
                    + e.getClass().getName() + ": " + e.getMessage());
            send(exchange, 200, Map.of("ok", false, "error", e.getMessage() == null ? "unknown" : e.getMessage()));
        }
    }

    private List<String> complete(String line) {
        List<String> suggestions = new ArrayList<>();
        try {
            List<String> got = Bukkit.getCommandMap().tabComplete(Bukkit.getConsoleSender(), line);
            if (got != null) suggestions.addAll(got);
        } catch (Throwable t) {
            // a command's tabComplete can throw on odd partial input — keep what we have
        }
        Set<String> seen = new HashSet<>();
        List<String> sorted = new ArrayList<>(suggestions);
        sorted.sort(Comparator.comparing((String s) -> s.toLowerCase()));
        List<String> out = new ArrayList<>();
        for (String s : sorted) {
            if (s == null) continue;
            String val = s.trim();
            if (val.isEmpty() || val.indexOf('\n') >= 0) continue;
            if (!seen.add(val)) continue;
            out.add(val);
            if (out.size() >= 80) break;
        }
        return out;
    }

    /** Minimal JSON string-scalar extraction: {"line":"..."} */
    private static String scalarValue(String json, String key) {
        int i = json.indexOf('"' + key + '"');
        if (i < 0) return null;
        int j = json.indexOf(':', i);
        if (j < 0) return null;
        int k = j + 1;
        while (k < json.length() && (json.charAt(k) == ' ' || json.charAt(k) == '\t' || json.charAt(k) == '\n' || json.charAt(k) == '\r')) k++;
        if (k >= json.length()) return null;
        if (json.charAt(k) != '"') return null;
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

    private void send(HttpExchange exchange, int status, Object payload) throws IOException {
        byte[] body = JsonUtil.toJson(payload).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}