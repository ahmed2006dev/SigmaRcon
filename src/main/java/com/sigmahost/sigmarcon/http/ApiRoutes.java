package com.sigmahost.sigmarcon.http;

import com.sigmahost.sigmarcon.SigmaRCON;
import com.sigmahost.sigmarcon.http.handlers.*;
import com.sigmahost.sigmarcon.monitor.ChunkLagMonitor;
import com.sigmahost.sigmarcon.monitor.LastSeenManager;
import com.sun.net.httpserver.HttpHandler;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Single source of truth for the SigmaRCON HTTP API surface. Both the
 * dedicated-port JDK server (server.mode: dedicated) and the shared-port
 * netty gateway (server.mode: shared) dispatch to exactly the same routes,
 * so behaviour is identical no matter which transport the browser uses.
 */
public final class ApiRoutes {

    private ApiRoutes() {}

    /** Builds the route table. Routes are returned longest-prefix first for dispatch. */
    public static List<HttpRoute> build(SigmaRCON plugin, ChunkLagMonitor chunkLagMonitor, LastSeenManager lastSeenManager,
                                        com.sigmahost.sigmarcon.automation.AutomationManager automation,
                                        com.sigmahost.sigmarcon.stats.StatsManager stats) {
        String apiToken = plugin.getConfig().getString("security.api-token", "");
        List<String> allowedOrigins = plugin.getConfig().getStringList("security.allowed-origins");
        PathSecurity pathSecurity = new PathSecurity(plugin.getConfig().getString("files.root-directory", "."));

        List<HttpRoute> routes = new ArrayList<>();

        routes.add(route("/api/files", new FilesHandler(plugin, pathSecurity), apiToken, allowedOrigins));
        routes.add(route("/api/console", new ConsoleHandler(plugin), apiToken, allowedOrigins));
        routes.add(route("/api/console/stream", new ConsoleStreamHandler(plugin), apiToken, allowedOrigins));
        routes.add(route("/api/log", new LogHandler(), apiToken, allowedOrigins));
        routes.add(route("/api/commands", new CommandsHandler(plugin), apiToken, allowedOrigins));
        routes.add(route("/api/complete", new CompleteHandler(plugin), apiToken, allowedOrigins));
        routes.add(route("/api/players", new PlayersHandler(plugin), apiToken, allowedOrigins));
        routes.add(route("/api/player-stats", new PlayerStatsHandler(plugin), apiToken, allowedOrigins));
        routes.add(route("/api/materials", new MaterialsHandler(), apiToken, allowedOrigins));
        routes.add(route("/api/chunks", new ChunksHandler(chunkLagMonitor), apiToken, allowedOrigins));
        routes.add(route("/api/lastseen", new LastSeenHandler(lastSeenManager), apiToken, allowedOrigins));
        routes.add(route("/api/memory", new MemoryHandler(plugin), apiToken, allowedOrigins));
        routes.add(route("/api/inventory", new InventoryHandler(plugin), apiToken, allowedOrigins));
        routes.add(route("/api/map", new MapHandler(plugin), apiToken, allowedOrigins));
        routes.add(route("/api/moderation", new ModerationHandler(plugin), apiToken, allowedOrigins));
        routes.add(route("/api/stats", new StatsHandler(stats), apiToken, allowedOrigins));
        routes.add(route("/api/automation", new AutomationHandler(plugin, automation), apiToken, allowedOrigins));
        routes.add(route("/api/worlds", new WorldsHandler(plugin), apiToken, allowedOrigins));

        // Unauthenticated health check — must carry CORS headers too, otherwise the
        // browser blocks the cross-origin fetch even though no auth header is sent.
        routes.add(new HttpRoute("/api/health", cors(plugin, apiToken, allowedOrigins, (exchange, origin) -> {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            byte[] body = "{\"status\":\"ok\"}".getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        })));

        // Root verification page.
        routes.add(new HttpRoute("/", cors(plugin, apiToken, allowedOrigins, (exchange, origin) -> {
            if ("OPTIONS".equalsIgnoreCase(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(204, -1);
                exchange.close();
                return;
            }
            String bind = plugin.getConfig().getString("server.bind-address", "0.0.0.0");
            int port = plugin.getConfig().getInt("server.port", 6031);
            String host = exchange.getRequestHeaders().getFirst("Host");
            if (host == null || host.isBlank()) host = bind + ":" + port;

            boolean tokenSet = apiToken != null && !apiToken.isBlank()
                    && !"CHANGE_ME_TO_A_LONG_RANDOM_STRING".equals(apiToken);
            boolean streamOn = plugin.getConfig().getBoolean("console.stream-enabled", true);
            String version = plugin.getDescription().getVersion();

            StringBuilder page = new StringBuilder();
            page.append("<!DOCTYPE html><html lang=\"ar\"><head><meta charset=\"utf-8\">");
            page.append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">");
            page.append("<title>SigmaRCON Plugin API</title><style>");
            page.append("body{font-family:'Segoe UI',Tahoma,Arial,sans-serif;background:#0f172a;color:#e2e8f0;");
            page.append("margin:0;padding:40px 16px;display:flex;justify-content:center}");
            page.append(".card{max-width:660px;width:100%;background:#1e293b;border:1px solid #334155;");
            page.append("border-radius:12px;padding:24px 28px;box-shadow:0 8px 24px rgba(0,0,0,.4)}");
            page.append("h1{font-size:22px;margin:0 0 6px;color:#38bdf8}");
            page.append("p{line-height:1.8;margin:10px 0}");
            page.append("code{background:#0f172a;border:1px solid #334155;border-radius:6px;padding:2px 8px;");
            page.append("color:#fbbf24;word-break:break-all}");
            page.append(".ok{color:#4ade80;font-weight:600} .warn{color:#fbbf24}");
            page.append("ul{margin:8px 0;padding-left:22px} li{margin:6px 0}");
            page.append("hr{border:0;border-top:1px solid #334155;margin:16px 0}");
            page.append(".muted{font-size:13px;color:#94a3b8}</style></head><body>");
            page.append("<div class=\"card\"><h1>SigmaRCON Plugin API</h1>");
            page.append("<p>هذه ليست صفحة ويب! هذا منفذ واجهة البرمجة (API) الخاص ببلجن ");
            page.append("<b>SigmaRCON</b> المثبّت على سيرفر ماينكرافت هذا.</p>");
            page.append("<p>واصلتك عبر المتصفح تعني أن السيرفر شغّال والبلجن يستجيب على المنفذ.</p>");
            page.append("<p>انسخ العنوان التالي في لوحة <b>Sigma Host</b> → إعدادات الاتصال → ");
            page.append("نوع الاتصال <b>\u03A3 plugin</b>:</p>");
            page.append("<p><code>http://").append(host).append("/</code></p>");
            page.append("<ul><li>نوع الاتصال: <b>\u03A3 plugin</b></li>");
            page.append("<li>العنوان Endpoint: <code>http://").append(host).append("</code></li>");
            page.append("<li>المفتاح Token: <code>api-token</code> من ملف <code>plugins/SigmaRCON/config.yml</code></li></ul>");
            page.append("<p><span class=\"").append(tokenSet ? "ok" : "warn").append("\">");
            page.append(tokenSet
                    ? "المفتاح (api-token) مضبوط \u2713"
                    : "تنبيه: api-token ما زال القيمة الافتراضية — غيّره أولاَ في config.yml وإلا سترفض الطلبات برمز 401.");
            page.append("</span></p>");
            page.append("<hr><p class=\"muted\">البلجن v").append(version);
            page.append(" — منفذ الاستماع <code>").append(bind).append(":").append(port).append("</code>");
            page.append(" — بث الكونسول: ").append(streamOn ? "<span class=\"ok\">مفعّل</span>" : "<span class=\"warn\">معطّل</span>");
            page.append(" — فحص الصحة (JSON): <code>/api/health</code></p></div></body></html>");

            byte[] body = page.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        })));

        // Keep most specific routes first so prefix matching resolves correctly.
        routes.sort((a, b) -> Integer.compare(b.path.length(), a.path.length()));
        return routes;
    }

    private static HttpRoute route(String path, HttpHandler handler, String apiToken, List<String> allowedOrigins) {
        return new HttpRoute(path, new SecurityWrapper(handler, apiToken, allowedOrigins));
    }

    /** Wraps a handler with the CORS header logic shared by health and the root page. */
    private static HttpHandler cors(SigmaRCON plugin, String apiToken, List<String> allowedOrigins,
                                    CorsAware exchangeConsumer) {
        return exchange -> {
            String origin = exchange.getRequestHeaders().getFirst("Origin");
            if (origin != null && (allowedOrigins.isEmpty() || allowedOrigins.contains(origin))) {
                exchange.getResponseHeaders().add("Access-Control-Allow-Origin", origin);
            }
            exchange.getResponseHeaders().add("Access-Control-Allow-Headers", "Authorization, Content-Type");
            exchange.getResponseHeaders().add("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, OPTIONS");
            exchangeConsumer.handle(exchange, origin);
        };
    }

    @FunctionalInterface
    private interface CorsAware {
        void handle(com.sun.net.httpserver.HttpExchange exchange, String origin) throws java.io.IOException;
    }
}