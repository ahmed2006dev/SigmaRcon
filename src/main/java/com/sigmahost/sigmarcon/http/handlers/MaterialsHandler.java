package com.sigmahost.sigmarcon.http.handlers;

import com.sigmahost.sigmarcon.util.JsonUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.bukkit.Material;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * GET /api/materials — every item material the server knows (all
 * {@link Material} names, lowercase). The dashboard uses this list to
 * autocomplete {@code /give &lt;player&gt; &lt;item&gt;} with the full vanilla
 * item set and render each suggestion's icon.
 */
public final class MaterialsHandler implements HttpHandler {

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        if (!exchange.getRequestMethod().equalsIgnoreCase("GET")) {
            byte[] err = "{\"error\":\"use GET\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(405, err.length);
            exchange.getResponseBody().write(err);
            exchange.close();
            return;
        }
        List<String> names = new ArrayList<>();
        for (Material m : Material.values()) {
            if (m == null || !m.isItem()) continue;
            String key = m.name().toLowerCase();
            if (names.indexOf(key) == -1) names.add(key);
        }
        names.sort(Comparator.naturalOrder());
        String json = JsonUtil.toJson(Map.of("materials", names));
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(200, body.length);
        OutputStream os = exchange.getResponseBody();
        os.write(body);
        os.close();
        exchange.close();
    }
}