package com.sigmahost.sigmarcon.http;

import com.sun.net.httpserver.HttpHandler;

/** One API route: a path prefix plus the handler that serves it. */
public final class HttpRoute {

    public final String path;
    public final HttpHandler handler;

    public HttpRoute(String path, HttpHandler handler) {
        this.path = path;
        this.handler = handler;
    }
}