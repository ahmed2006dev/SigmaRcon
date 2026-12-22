package com.sigmahost.sigmarcon.http;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpPrincipal;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * A com.sun.net.httpserver.HttpExchange implementation backed directly by a
 * netty channel. This is what lets {@link SharedPortGateway} serve the exact
 * same HttpHandler objects running on the standalone JDK server — no plugin
 * handler knows (or cares) whether its request arrived on the dedicated port
 * or on the server's own Minecraft port.
 *
 * Response framing follows the JDK convention used everywhere in this codebase:
 *   sendResponseHeaders(code, -1)  -> no response body
 *   sendResponseHeaders(code, 0)   -> open-ended/streaming body (SSE), chunked
 *   sendResponseHeaders(code, len) -> fixed-length body, Content-Length set
 */
public final class NettyHttpExchange extends HttpExchange {

    private final ChannelHandlerContext ctx;
    private final Headers requestHeaders;
    private final Headers responseHeaders = new Headers();
    private final URI requestUri;
    private final String requestMethod;
    private final byte[] requestBody;
    private final InputStream requestInputStream;
    private final Map<String, Object> attributes = new HashMap<>();

    private int responseCode = -1;
    private boolean sent = false;
    private boolean finished = false;
    private ContentKind kind = ContentKind.NOT_SENT;
    private long declaredLength = 0;
    private long written = 0;

    private OutputStream responseOutputStream = null;

    private enum ContentKind {
        NOT_SENT, NO_BODY, FIXED, OPEN
    }

    public NettyHttpExchange(ChannelHandlerContext ctx, String method, URI uri,
                             Headers requestHeaders, byte[] body) {
        this.ctx = ctx;
        this.requestMethod = method;
        this.requestUri = uri;
        this.requestHeaders = requestHeaders;
        this.requestBody = body;
        this.requestInputStream = new ByteArrayInputStream(body);
    }

    // ------------------------------------------------------------------ in ---

    @Override
    public String getRequestMethod() {
        return requestMethod;
    }

    @Override
    public URI getRequestURI() {
        return requestUri;
    }

    @Override
    public Headers getRequestHeaders() {
        return requestHeaders;
    }

    public Headers getHeaders() {
        return requestHeaders;
    }

    @Override
    public HttpContext getHttpContext() {
        return new MinimalContext();
    }

    @Override
    public HttpPrincipal getPrincipal() {
        return null;
    }

    @Override
    public String getProtocol() {
        return "HTTP/1.1";
    }

    @Override
    public InetSocketAddress getRemoteAddress() {
        return cast(ctx.channel().remoteAddress());
    }

    @Override
    public InetSocketAddress getLocalAddress() {
        return cast(ctx.channel().localAddress());
    }

    private static InetSocketAddress cast(Object addr) {
        if (addr instanceof InetSocketAddress) return (InetSocketAddress) addr;
        return new InetSocketAddress("0.0.0.0", 0);
    }

    @Override
    public InputStream getRequestBody() {
        return requestInputStream;
    }

    // ------------------------------------------------------------------ out ---

    @Override
    public Headers getResponseHeaders() {
        return responseHeaders;
    }

    @Override
    public OutputStream getResponseBody() {
        if (responseOutputStream == null) {
            responseOutputStream = new ResponseStream();
        }
        return responseOutputStream;
    }

    @Override
    public void sendResponseHeaders(int rCode, long responseLength) throws IOException {
        synchronized (this) {
            if (sent) throw new IOException("response headers already sent");
            this.responseCode = rCode;
            this.sent = true;

            if (responseLength < 0) {
                kind = ContentKind.NO_BODY;
            } else if (responseLength == 0) {
                kind = ContentKind.OPEN;
            } else {
                kind = ContentKind.FIXED;
                declaredLength = responseLength;
            }

            StringBuilder sb = new StringBuilder(256);
            sb.append("HTTP/1.1 ").append(rCode).append(' ').append(reason(rCode)).append("\r\n");
            if (kind == ContentKind.OPEN) {
                responseHeaders.set("Transfer-Encoding", "chunked");
            } else if (kind == ContentKind.FIXED) {
                responseHeaders.set("Content-Length", Long.toString(responseLength));
            }
            for (Map.Entry<String, java.util.List<String>> e : responseHeaders.entrySet()) {
                for (String v : e.getValue()) {
                    if (v == null) continue;
                    sb.append(e.getKey()).append(": ").append(v).append("\r\n");
                }
            }
            sb.append("\r\n");
            writeRaw(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        }
    }

    @Override
    public int getResponseCode() {
        return responseCode;
    }

    @Override
    public void close() {
        synchronized (this) {
            if (finished) return;
            finished = true;
            if (kind == ContentKind.NOT_SENT) {
                try {
                    sendResponseHeaders(200, -1);
                } catch (IOException ignored) {}
            }
            if (kind == ContentKind.OPEN) {
                // terminal chunk ends an open-ended (SSE) body
                writeRaw("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            }
            flushAndCloseChannel();
        }
    }

    /** True while the response is an open-ended stream (SSE) and still live. */
    public boolean isOpenEnded() {
        synchronized (this) {
            return kind == ContentKind.OPEN && !finished;
        }
    }

    /** Marks the exchange dead (channel closed underneath); future writes no-op. */
    public void abort() {
        synchronized (this) {
            finished = true;
        }
    }

    /** Absorbs any leftover bytes after dispatch (keep-alive requests) and frees them. */
    public void feed(io.netty.buffer.ByteBuf extra) {
        synchronized (this) {
            // Not supported here (probe closes after one request); just release.
        }
        extra.release();
    }

    // ------------------------------------------------------------------ misc ---

    @Override
    public Object getAttribute(String s) {
        return attributes.get(s);
    }

    @Override
    public void setAttribute(String s, Object o) {
        attributes.put(s, o);
    }

    @Override
    public void setStreams(InputStream i, OutputStream o) {
        // The request stream is fully buffered, so swapping is only meaningful
        // for the output side. Subststream swaps are not used by any handler.
    }

    private void writeRaw(byte[] bytes) {
        if (bytes.length == 0) return;
        ctx.writeAndFlush(Unpooled.wrappedBuffer(bytes));
    }

    private void flushAndCloseChannel() {
        ctx.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(future -> ctx.close());
    }

    private static String reason(int code) {
        switch (code) {
            case 200: return "OK";
            case 204: return "No Content";
            case 302: return "Found";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 409: return "Conflict";
            case 413: return "Payload Too Large";
            case 500: return "Internal Server Error";
            case 503: return "Service Unavailable";
            default: return "Response";
        }
    }

    /** Minimal HttpContext — handlers don't touch it, it just has to exist. */
    private static final class MinimalContext extends HttpContext {
        @Override public HttpServer getServer() { return null; }
        @Override public String getPath() { return "/"; }
        @Override public HttpHandler getHandler() { return exchange -> {}; }
        @Override public void setHandler(HttpHandler httpHandler) {}
        @Override public java.util.Map<String, Object> getAttributes() { return java.util.Collections.emptyMap(); }
        @Override public java.util.List<com.sun.net.httpserver.Filter> getFilters() { return java.util.Collections.emptyList(); }
        @Override public com.sun.net.httpserver.Authenticator getAuthenticator() { return null; }
        @Override public com.sun.net.httpserver.Authenticator setAuthenticator(com.sun.net.httpserver.Authenticator authenticator) { return null; }
    }

    private final class ResponseStream extends OutputStream {
        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (len <= 0) return;
            synchronized (NettyHttpExchange.this) {
                if (finished) return;
                if (!sent) {
                    try {
                        sendResponseHeaders(200, kindForCurrentStream());
                    } catch (IOException e) {
                        throw e;
                    }
                }
                if (kind == ContentKind.FIXED) {
                    long room = declaredLength - written;
                    if (len > room) len = (int) Math.max(room, 0);
                    if (len <= 0) return;
                    byte[] actual = (len == b.length && off == 0) ? b : java.util.Arrays.copyOfRange(b, off, off + len);
                    writeRaw(actual);
                    written += len;
                    if (written >= declaredLength && !finished) {
                        finished = true;
                        flushAndCloseChannel();
                    }
                } else if (kind == ContentKind.OPEN) {
                    if (len == 0) return;
                    byte[] chunk = new byte[len + 16];
                    byte[] hex = Integer.toHexString(len).getBytes(StandardCharsets.US_ASCII);
                    int p = 0;
                    for (byte h : hex) chunk[p++] = h;
                    chunk[p++] = '\r'; chunk[p++] = '\n';
                    System.arraycopy(b, off, chunk, p, len);
                    p += len;
                    chunk[p++] = '\r'; chunk[p++] = '\n';
                    writeRaw(java.util.Arrays.copyOf(chunk, p));
                    written += len;
                }
                // NO_BODY: silently drop body bytes (matches JDK allowing writes that do nothing)
            }
        }

        @Override
        public void flush() {
            // chunk framing flushed with each write; nothing buffered locally
        }

        @Override
        public void close() throws IOException {
            NettyHttpExchange.this.close();
        }

        private long kindForCurrentStream() {
            return 0; // open-ended, matching JDK write-then-body semantics
        }
    }
}