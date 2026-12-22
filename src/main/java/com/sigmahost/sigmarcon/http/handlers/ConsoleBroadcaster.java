package com.sigmahost.sigmarcon.http.handlers;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Shared fan-out target for the console SSE stream and chunk-lag alerts. */
public final class ConsoleBroadcaster {

    private static final List<OutputStream> subscribers = new CopyOnWriteArrayList<>();
    private static final ConcurrentLinkedDeque<String> recent = new ConcurrentLinkedDeque<>();
    private static final int RECENT_CAP = 200;
    private static final ScheduledExecutorService heartbeat =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sigma-sse-heartbeat");
                t.setDaemon(true);
                return t;
            });

    static {
        // SSE comment lines keep the connection alive through proxies / caches
        // and let the browser detect a dead socket earlier than on next log line.
        heartbeat.scheduleAtFixedRate(() -> {
            if (subscribers.isEmpty()) return;
            byte[] keepalive = ": keep-alive\n\n".getBytes(StandardCharsets.UTF_8);
            for (OutputStream out : subscribers) {
                try {
                    synchronized (out) {
                        out.write(keepalive);
                        out.flush();
                    }
                } catch (IOException e) {
                    subscribers.remove(out);
                }
            }
        }, 15, 15, TimeUnit.SECONDS);
    }

    private ConsoleBroadcaster() {}

    public static void subscribe(OutputStream out) {
        subscribers.add(out);
    }

    public static void broadcast(String line) {
        recent.addLast(line);
        if (recent.size() > RECENT_CAP) recent.removeFirst();
        String payload = "data: " + line.replace("\n", " ") + "\n\n";
        byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
        for (OutputStream out : subscribers) {
            try {
                // Serialized per-stream so messages from the main thread and
                // the heartbeat don't interleave mid-frame.
                synchronized (out) {
                    out.write(bytes);
                    out.flush();
                }
            } catch (IOException e) {
                subscribers.remove(out);
            }
        }
    }

    /** Pre-fills the history ring without re-broadcasting (startup seeding). */
    public static void seed(List<String> lines) {
        for (String line : lines) {
            if (line == null || line.isBlank()) continue;
            recent.addLast(line);
            if (recent.size() > RECENT_CAP) recent.removeFirst();
        }
    }

    /** The last {@code max} console lines, oldest first. */
    public static List<String> recent(int max) {
        List<String> out = new ArrayList<>(recent);
        if (out.size() > max) out = out.subList(out.size() - max, out.size());
        return out;
    }
}