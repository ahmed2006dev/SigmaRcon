package com.sigmahost.sigmarcon.http.handlers;

import com.sigmahost.sigmarcon.util.JsonUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * GET /api/log?lines=120 — the most recent console lines seen since the
 * plugin started (ring buffer inside ConsoleBroadcaster). The dashboard
 * loads this once on connect so the console gets real history instead of
 * starting empty; live lines keep flowing via /api/console/stream.
 */
public final class LogHandler implements HttpHandler {

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        int lines = 120;
        try {
            String raw = exchange.getRequestURI().getQuery();
            if (raw != null) {
                for (String part : raw.split("&")) {
                    String[] kv = part.split("=", 2);
                    if (kv.length == 2 && "lines".equals(kv[0])) {
                        lines = Math.max(1, Math.min(500, Integer.parseInt(kv[1])));
                    }
                }
            }
        } catch (Exception ignored) {}

        List<String> recent = ConsoleBroadcaster.recent(lines);
        byte[] body = JsonUtil.toJson(Map.of("lines", recent)).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}