package com.sigmahost.sigmarcon.http;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.Executors;

/**
 * Dedicated-port HTTP server (server.mode: dedicated). Registers the shared
 * route table from {@link ApiRoutes} on the built-in JDK HTTP server bound to
 * its own port. For hosts that cannot open a second port, use server.mode:
 * shared instead — {@link SharedPortGateway} serves the same routes on the
 * server's own Minecraft port without this class being involved at all.
 */
public final class HttpApiServer {

    private final HttpServer server;

    public HttpApiServer(List<HttpRoute> routes, String bind, int port) throws IOException {
        this.server = HttpServer.create(new InetSocketAddress(bind, port), 0);
        // Cached thread pool — fixed 4 threads could stall requests behind
        // slow endpoints like /api/map (up to 20s) and the SSE stream.
        this.server.setExecutor(Executors.newCachedThreadPool());

        for (HttpRoute r : routes) {
            server.createContext(r.path, r.handler);
        }
    }

    public void start() {
        server.start();
    }

    public void stop() {
        server.stop(0);
    }
}