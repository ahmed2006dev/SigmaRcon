package com.sigmahost.sigmarcon.http.handlers;

import com.sigmahost.sigmarcon.stats.StatsManager;
import com.sigmahost.sigmarcon.util.JsonUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** GET /api/stats?days=30 — sessions, server uptime intervals and the bot's last visits (the dashboard draws the charts). */
public final class StatsHandler implements HttpHandler {
    private final StatsManager stats;

    public StatsHandler(StatsManager stats) { this.stats = stats; }

    @Override
    public void handle(HttpExchange ex) throws IOException {
        int days = 30;
        Integer olderThan = null;
        String q = ex.getRequestURI().getRawQuery();
        if (q != null) for (String p : q.split("&")) {
            try {
                if (p.startsWith("days=")) days = Integer.parseInt(p.substring(5));
                else if (p.startsWith("olderThanDays=")) olderThan = Integer.parseInt(p.substring(14));
                else if (p.equals("all=1")) olderThan = 0;
            } catch (NumberFormatException ignored) { }
        }
        if (ex.getRequestMethod().equalsIgnoreCase("DELETE")) {
            if (olderThan == null || olderThan < 0) { send(ex, 400, "{\"error\":\"give olderThanDays=N or all=1\"}"); return; }
            int n = stats.prune(olderThan);
            send(ex, 200, "{\"ok\":true,\"deleted\":" + n + "}");
            return;
        }
        send(ex, 200, JsonUtil.toJson(stats.report(days)));
    }

    private static void send(HttpExchange ex, int code, String json) throws IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, body.length);
        ex.getResponseBody().write(body);
        ex.close();
    }
}
