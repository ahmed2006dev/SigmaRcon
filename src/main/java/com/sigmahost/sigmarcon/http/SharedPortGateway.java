package com.sigmahost.sigmarcon.http;

import com.sigmahost.sigmarcon.SigmaRCON;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpHandler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.socket.ServerSocketChannel;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/**
 * server.mode: shared — serves the SigmaRCON HTTP API on the server's own
 * Minecraft port, for hosts that do not allow a separate API port.
 *
 * How it works without touching a single Minecraft packet:
 *  1. The incoming ServerSocketChannel's netty pipeline contains a
 *     ServerBootstrapAcceptor whose {@code childHandler} field is the
 *     initializer that builds every accepted connection's pipeline. We wrap
 *     that initializer (standard netty, reflected like ProtocolLib does) so
 *     every new connection starts with {@link HttpProbe} as its FIRST handler.
 *  2. {@link HttpProbe} sniffs the very first bytes. A browser's request starts
 *     with an ASCII HTTP method (GET/POST/...) — a Minecraft client's first
 *     byte is always 0x00 (handshake packet id) or 0xFE (legacy ping), never
 *     an uppercase letter, so there are no false positives.
 *  3. HTTP bytes get parsed and served by the SAME HttpHandler routes as the
 *     dedicated port, through {@link NettyHttpExchange}. Minecraft bytes pass
 *     through untouched to the normal pipeline.
 */
public final class SharedPortGateway {

    private static final Pattern REQUEST_LINE =
            Pattern.compile("^(GET|POST|PUT|DELETE|HEAD|OPTIONS|PATCH)\\s+\\S+\\s+HTTP/1\\.[01]$");
    private static final int HEADER_LIMIT = 64 * 1024;

    private final SigmaRCON plugin;
    private final List<HttpRoute> routes;
    private final long maxBodyBytes;
    private final ExecutorService worker = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "sigma-http-worker");
        t.setDaemon(true);
        return t;
    });

    private final Map<Channel, Boolean> wrappedChannels = new IdentityHashMap<>();
    private final Map<Channel, Map<ChannelHandler, ChannelInitializer<?>>> originals = new IdentityHashMap<>();
    private volatile boolean active = true;

    public SharedPortGateway(SigmaRCON plugin, List<HttpRoute> routes, long maxBodyBytes) {
        this.plugin = plugin;
        this.routes = routes;
        this.maxBodyBytes = maxBodyBytes;
    }

    public ExecutorService worker() {
        return worker;
    }

    public List<HttpRoute> routes() {
        return routes;
    }

    public long maxBodyBytes() {
        return maxBodyBytes;
    }

    public SigmaRCON plugin() {
        return plugin;
    }

    // ------------------------------------------------------------------ scan ---

    /** Result of one injection scan over the server's listening sockets. */
    public static final class Scan {
        public final boolean supported;
        public final int channels;
        public final int wrappedAdded;
        Scan(boolean supported, int channels, int wrappedAdded) {
            this.supported = supported;
            this.channels = channels;
            this.wrappedAdded = wrappedAdded;
        }
    }

    /**
     * Reflects into the Minecraft server's accept pipeline and wraps any
     * newly bound listening channel's child initializer. Safe to call
     * repeatedly (it is a no-op for channels already armed).
     */
    public Scan scan() {
        try {
            Object server = BukkitCraft.server();
            if (server == null) return new Scan(false, 0, 0);
            Object conn = BukkitCraft.connection(server);
            if (conn == null) return new Scan(false, 0, 0);
            List<Channel> listening = BukkitCraft.listeningChannels(conn);
            int added = 0;
            for (Channel ch : listening) {
                if (wrappedChannels.containsKey(ch)) continue;
                if (arm(ch)) added++;
            }
            if (listening.isEmpty()) {
                log("shared-port: listening channel not visible yet — will retry.");
            }
            return new Scan(true, listening.size(), added);
        } catch (Throwable t) {
            log("shared-port injection failed: " + t);
            return new Scan(false, 0, 0);
        }
    }

    /**
     * Arms one listening server socket: finds the netty
     * ServerBootstrapAcceptor in its pipeline (the standard accept driver) and
     * swaps its child initializer so every new connection starts a
     * {@link HttpProbe}. Returns true when the acceptor was found and wrapped.
     */
    public boolean arm(Channel ch) {
        if (!(ch instanceof ServerSocketChannel) || wrappedChannels.containsKey(ch)) return true;
        Map<ChannelHandler, ChannelInitializer<?>> wrapped = new IdentityHashMap<>();
        boolean found = false;
        for (Map.Entry<String, ChannelHandler> e : ch.pipeline().toMap().entrySet()) {
            ChannelHandler handler = e.getValue();
            if (isAcceptor(handler)) {
                try {
                    ChannelInitializer<?> original = wrapAcceptor(ch, handler);
                    if (original != null) {
                        wrapped.put(handler, original);
                        found = true;
                    }
                } catch (Throwable t) {
                    log("shared-port: could not wrap acceptor: " + t);
                }
            }
        }
        if (found) {
            wrappedChannels.put(ch, Boolean.TRUE);
            originals.put(ch, wrapped);
            log("shared-port: HTTP probe armed on the Minecraft listening channel — every new connection is sniffed.");
        } else {
            log("shared-port: listening channel found but no netty ServerBootstrapAcceptor yet — retrying.");
        }
        return found;
    }

    private static boolean isAcceptor(ChannelHandler handler) {
        Class<?> c = handler.getClass();
        return c.getName().contains("ServerBootstrap$ServerBootstrapAcceptor")
                && c.getSimpleName().equals("ServerBootstrapAcceptor");
    }

    private ChannelInitializer<?> wrapAcceptor(Channel ch, ChannelHandler acceptor) throws Exception {
        Field childField = acceptor.getClass().getDeclaredField("childHandler");
        childField.setAccessible(true);
        ChannelInitializer<?> original = (ChannelInitializer<?>) childField.get(acceptor);
        if (original == null) return null;

        ChannelInitializer<?> wrapper = new ChannelInitializer<>() {
            @Override
            protected void initChannel(Channel c) throws Exception {
                // Add our HTTP probe before the Minecraft pipeline handlers.
                if (!c.pipeline().names().contains("sigma-http")) {
                    c.pipeline().addFirst("sigma-http", new HttpProbe(SharedPortGateway.this));
                }
                // Let the original initializer build the real Minecraft pipeline.
                BukkitCraft.invokeInitChannel(original, c);
            }
        };
        childField.set(acceptor, wrapper);
        return original;
    }

    /** Best-effort restore of the original initializers (on plugin disable). */
    public void shutdown() {
        active = false;
        worker.shutdownNow();
        for (Map.Entry<Channel, Map<ChannelHandler, ChannelInitializer<?>>> e : originals.entrySet()) {
            try {
                for (Map.Entry<ChannelHandler, ChannelInitializer<?>> a : e.getValue().entrySet()) {
                    Field f = a.getKey().getClass().getDeclaredField("childHandler");
                    f.setAccessible(true);
                    f.set(a.getKey(), a.getValue());
                }
            } catch (Throwable ignored) {}
        }
        originals.clear();
        wrappedChannels.clear();
    }

    boolean active() {
        return active;
    }

    private void log(String msg) {
        if (plugin != null) plugin.getLogger().info(msg);
        else System.out.println("[SigmaRCON-shared-port] " + msg);
    }

    // ------------------------------------------------------------- probe ---

    /**
     * First handler on every accepted connection while the gateway is active.
     * Decides very early whether the bytes look like HTTP (serve them) or like
     * Minecraft (pass through untouched).
     */
    public static final class HttpProbe extends ChannelInboundHandlerAdapter {

        private final SharedPortGateway gateway;
        private ByteBuf pending;
        private boolean passthrough;
        private boolean http;
        private NettyHttpExchange exchange;

        public HttpProbe(SharedPortGateway gateway) {
            this.gateway = gateway;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (!gateway.active()) {
                passthrough = true;
                pending = null;
                ctx.fireChannelRead(msg);
                return;
            }
            if (passthrough) {
                ctx.fireChannelRead(msg);
                return;
            }
            if (!(msg instanceof ByteBuf)) {
                // IdleStateEvent, half-close messages, etc. — let them flow so the
                // server's own TimeoutHandler keeps working for real clients.
                ctx.fireChannelRead(msg);
                return;
            }
            ByteBuf in = (ByteBuf) msg;

            if (exchange != null) {
                // Already committed as HTTP: anything extra arriving now is a
                // second keep-alive request — ignored (we always close after one).
                exchange.feed(in);
                return;
            }

            if (pending == null) pending = ctx.alloc().buffer(Math.max(256, in.readableBytes()));
            pending.writeBytes(in);
            in.release();

            decide(ctx);
        }

        private void decide(ChannelHandlerContext ctx) {
            if (pending.readableBytes() == 0) return;

            // THE core discriminator: every HTTP request starts with an ASCII
            // uppercase letter (the method). A Minecraft client's first byte is
            // always 0x00 (handshake packet id VarInt) or 0xFE (legacy ping) —
            // never in [A-Z]. No false positives, no stalls.
            byte first = pending.getByte(pending.readerIndex());
            if (first < 'A' || first > 'Z') {
                commitPassthrough(ctx);
                return;
            }

            // First byte is an uppercase letter => HTTP traffic. Read the request line.
            int lineEnd = indexOfLine(pending);
            if (lineEnd < 0) {
                if (pending.readableBytes() > HEADER_LIMIT) replyError(ctx, 431, "Request Header Fields Too Large");
                return;
            }
            String firstLine = readFirstLine(pending, lineEnd);
            if (firstLine == null || !REQUEST_LINE.matcher(firstLine).matches()) {
                replyError(ctx, 400, "Bad Request");
                return;
            }

            http = true;

            // Wait for the header terminator.
            int headerEnd = indexOfHeaderEnd(pending);
            if (headerEnd < 0) {
                if (pending.readableBytes() > HEADER_LIMIT) replyError(ctx, 431, "Request Header Fields Too Large");
                return;
            }

            try {
                ParsedRequest req = ParsedRequest.parse(pending, headerEnd, firstLine);
                long bodyLen = req.contentLength;
                if (bodyLen > gateway.maxBodyBytes()) {
                    replyError(ctx, 413, "Payload Too Large");
                    return;
                }
                int bodyStart = headerEnd;
                if ((long) (pending.readableBytes() - bodyStart) < bodyLen) return; // wait for body
                byte[] body = new byte[(int) bodyLen];
                pending.getBytes(pending.readerIndex() + bodyStart, body);
                pending.release();
                pending = null;
                exchange = new NettyHttpExchange(ctx, req.method, req.uri, req.headers, body);
                dispatch();
            } catch (Exception e) {
                replyError(ctx, 400, "Bad Request");
            }
        }

        private void dispatch() {
            NettyHttpExchange hx = this.exchange;
            gateway.worker().execute(() -> {
                try {
                    HttpHandler handler = match(hx.getRequestURI().getPath());
                    if (handler == null) {
                        byte[] b = "{\"error\":\"not found\"}".getBytes();
                        hx.getResponseHeaders().add("Content-Type", "application/json");
                        hx.sendResponseHeaders(404, b.length);
                        hx.getResponseBody().write(b);
                        hx.close();
                        return;
                    }
                    handler.handle(hx);
                    if (!hx.isOpenEnded()) {
                        hx.close();
                    }
                } catch (Throwable t) {
                    try {
                        if (gateway.plugin() != null) gateway.plugin().getLogger().warning("shared-port error: " + t);
                        else t.printStackTrace();
                        if (!hx.isOpenEnded()) {
                            byte[] b = "{\"error\":\"internal error\"}".getBytes();
                            hx.getResponseHeaders().add("Content-Type", "application/json");
                            hx.sendResponseHeaders(500, b.length);
                            hx.getResponseBody().write(b);
                        }
                    } catch (Exception ignored) {}
                    hx.close();
                }
            });
        }

        private HttpHandler match(String path) {
            // routes arrive longest-prefix first from ApiRoutes
            for (HttpRoute r : gateway.routes()) {
                if (path.startsWith(r.path)) return r.handler;
            }
            return null;
        }

        private void commitPassthrough(ChannelHandlerContext ctx) {
            passthrough = true;
            if (pending != null) {
                ByteBuf dump = pending;
                pending = null;
                ctx.fireChannelRead(dump);
            }
        }

        private void replyError(ChannelHandlerContext ctx, int code, String reason) {
            http = true;
            String bodyText = "{\"error\":\"" + reason + "\"}";
            byte[] body = bodyText.getBytes(StandardCharsets.UTF_8);
            ByteBuf out = ctx.alloc().buffer();
            out.writeBytes(("HTTP/1.1 " + code + " " + reason + "\r\nContent-Type: application/json\r\nContent-Length: "
                    + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.writeBytes(body);
            ctx.writeAndFlush(out).addListener(f -> ctx.close());
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            if (exchange != null) exchange.abort();
            if (pending != null) {
                pending.release();
                pending = null;
            }
            ctx.fireChannelInactive();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            if (exchange != null) exchange.abort();
            ctx.close();
        }

        private static int indexOfLine(ByteBuf b) {
            int matched = 0;
            for (int i = 0; i < b.readableBytes(); i++) {
                if (b.getByte(b.readerIndex() + i) == '\n') {
                    if (i > 0 && b.getByte(b.readerIndex() + i - 1) == '\r') return i - 1;
                    return i;
                }
            }
            return -1;
        }

        private static String readFirstLine(ByteBuf b, int lineEnd) {
            if (lineEnd < 0 || lineEnd > b.readableBytes()) return null;
            byte[] buf = new byte[lineEnd];
            b.getBytes(b.readerIndex(), buf);
            return new String(buf, StandardCharsets.ISO_8859_1);
        }

        private static int indexOfHeaderEnd(ByteBuf b) {
            byte[] hay = new byte[b.readableBytes()];
            b.getBytes(b.readerIndex(), hay);
            outer:
            for (int i = 0; i < hay.length - 3; i++) {
                if (hay[i] == '\r' && hay[i + 1] == '\n' && hay[i + 2] == '\r' && hay[i + 3] == '\n') return i + 4;
            }
            return -1;
        }
    }

    // ----------------------------------------------------------- parsing ---

    private static final class ParsedRequest {
        final String method;
        final URI uri;
        final Headers headers;
        final long contentLength;

        ParsedRequest(String method, URI uri, Headers headers, long contentLength) {
            this.method = method;
            this.uri = uri;
            this.headers = headers;
            this.contentLength = contentLength;
        }

        static ParsedRequest parse(ByteBuf pending, int headerEnd, String firstLine) throws Exception {
            String[] lineParts = firstLine.split("\\s+", 3);
            String method = lineParts[0].toUpperCase(java.util.Locale.ROOT);
            String rawTarget = lineParts[1];
            URI uri = URI.create(rawTarget);

            Headers headers = new Headers();
            long contentLength = 0;
            int p = firstLine.length() + 2; // past first line + CRLF
            int endMinusHeader = headerEnd;
            String headerBlock = utf8(pending, p, endMinusHeader - 2 - p);
            for (String rawLine : headerBlock.split("\r\n")) {
                int colon = rawLine.indexOf(':');
                if (colon <= 0) continue;
                String name = rawLine.substring(0, colon).trim();
                String value = rawLine.substring(colon + 1).trim();
                headers.add(name, value);
                if (name.equalsIgnoreCase("Content-Length")) {
                    contentLength = Long.parseLong(value);
                }
            }
            return new ParsedRequest(method, uri, headers, contentLength);
        }

        private static String utf8(ByteBuf b, int offset, int len) {
            if (len <= 0) return "";
            byte[] buf = new byte[len];
            b.getBytes(b.readerIndex() + offset, buf);
            return new String(buf, StandardCharsets.ISO_8859_1);
        }
    }

    // ------------------------------------------------------- live mixing ---

    static final class BukkitCraft {
        static Object server() {
            try {
                Object bukkit = org.bukkit.Bukkit.getServer();
                return bukkit.getClass().getMethod("getServer").invoke(bukkit);
            } catch (Throwable t) {
                return null;
            }
        }

        static Object connection(Object minecraftServer) {
            // 1) Mojmap getter: getServerConnection() (1.20.5+)
            try { return minecraftServer.getClass().getMethod("getServerConnection").invoke(minecraftServer); } catch (Throwable ignored) {}
            // 2) Older reobf getter: getConnection()
            try { return minecraftServer.getClass().getMethod("getConnection").invoke(minecraftServer); } catch (Throwable ignored) {}
            // 3) Field scan by TYPE — immune to any mojmap/reobf naming drift.
            try {
                Class<?> scl = Class.forName("net.minecraft.server.network.ServerConnectionListener");
                for (Class<?> c = minecraftServer.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                    for (Field f : c.getDeclaredFields()) {
                        try {
                            f.setAccessible(true);
                            Object v = f.get(minecraftServer);
                            if (v != null && scl.isInstance(v)) return v;
                        } catch (Throwable ignored2) {}
                    }
                }
            } catch (Throwable ignored1) {}
            // 4) Literal field name fallback.
            try { return fields(minecraftServer).get("connection"); } catch (Throwable t) { return null; }
        }

        /**
         * Collects every netty {@link ServerSocketChannel} reachable from the
         * ServerConnectionListener. Modern MC stores its bind futures as
         * {@link ChannelFuture} entries (never bare Channels), which is why the
         * original name-only list scan silently saw nothing on 1.21.x.
         */
        static List<Channel> listeningChannels(Object conn) {
            List<Channel> out = new ArrayList<>();
            for (Class<?> c = conn.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    try {
                        f.setAccessible(true);
                        collect(f.get(conn), out);
                    } catch (Throwable ignored) {}
                }
            }
            return out;
        }

        private static void collect(Object v, List<Channel> out) {
            if (v == null) return;
            if (v instanceof Iterable) {
                for (Object o : (Iterable<?>) v) collectOne(o, out);
                return;
            }
            if (v.getClass().isArray()) {
                int n = java.lang.reflect.Array.getLength(v);
                for (int i = 0; i < n; i++) collectOne(java.lang.reflect.Array.get(v, i), out);
                return;
            }
            collectOne(v, out);
        }

        private static void collectOne(Object o, List<Channel> out) {
            if (o == null) return;
            if (o instanceof ServerSocketChannel) {
                out.add((Channel) o);
                return;
            }
            if (o instanceof ChannelFuture) {
                Channel ch = ((ChannelFuture) o).channel();
                if (ch instanceof ServerSocketChannel) out.add(ch);
            }
        }

        static Map<String, Object> fields(Object target) throws IllegalAccessException {
            Map<String, Object> out = new LinkedHashMap<>();
            Class<?> c = target.getClass();
            while (c != null && c != Object.class) {
                for (Field f : c.getDeclaredFields()) {
                    f.setAccessible(true);
                    out.put(f.getName(), f.get(target));
                }
                c = c.getSuperclass();
            }
            return out;
        }

        static void invokeInitChannel(ChannelInitializer<?> original, Channel channel) {
            for (Method m : original.getClass().getDeclaredMethods()) {
                if (m.getName().equals("initChannel") && m.getParameterCount() == 1
                        && m.getParameterTypes()[0].isInstance(channel)) {
                    try {
                        m.setAccessible(true);
                        m.invoke(original, channel);
                        return;
                    } catch (Throwable ignored) {}
                }
            }
            // Fallback: erased signature initChannel(Channel)
            try {
                Method m = ChannelInitializer.class.getDeclaredMethod("initChannel", Channel.class);
                m.setAccessible(true);
                m.invoke(original, channel);
            } catch (Throwable t) {
                throw new RuntimeException("could not invoke original child initializer", t);
            }
        }
    }

    // ------------------------------------------------------------------ util ---

    static List<HttpRoute> sortLongestFirst(List<HttpRoute> routes) {
        List<HttpRoute> out = new ArrayList<>(routes);
        out.sort((a, b) -> Integer.compare(b.path.length(), a.path.length()));
        return out;
    }
}