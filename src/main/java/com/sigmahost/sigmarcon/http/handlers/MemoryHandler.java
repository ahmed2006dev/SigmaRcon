package com.sigmahost.sigmarcon.http.handlers;

import com.sigmahost.sigmarcon.SigmaRCON;
import com.sigmahost.sigmarcon.util.JsonUtil;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/** GET /api/memory — JVM heap usage in MB plus host CPU usage, feeding the
 *  dashboard's RAM / CPU gauges. Disk is reported only when the admin opts in
 *  via config (gauges.disk-enabled): the JVM sits on the host filesystem, so
 *  total space is the host disk, NOT the server's real storage. */
public final class MemoryHandler implements HttpHandler {

    private final boolean diskEnabled;

    // Cached CPU sampling state, shared across all request threads.
    private static long[] lastTicks = null;      // { total, idle } from /proc/stat
    private static double lastPct = 0;

    public MemoryHandler(SigmaRCON plugin) {
        this.diskEnabled = plugin != null && plugin.getConfig().getBoolean("gauges.disk-enabled", false);
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        Runtime rt = Runtime.getRuntime();
        long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
        long maxMb = rt.maxMemory() / (1024 * 1024);
        long allocatedMb = rt.totalMemory() / (1024 * 1024);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("usedMb", usedMb);
        out.put("allocatedMb", allocatedMb);
        out.put("maxMb", maxMb);
        out.put("cpuPct", sampleCpu());
        out.put("diskEnabled", diskEnabled);
        if (diskEnabled) {
            try {
                File fs = new File(".").getCanonicalFile();
                long used = fs.getTotalSpace() - fs.getUsableSpace();
                out.put("diskUsedMb", used / (1024 * 1024));
                out.put("diskMaxMb", fs.getTotalSpace() / (1024 * 1024));
            } catch (IOException | RuntimeException ignored) {
                out.put("diskUsedMb", 0L);
                out.put("diskMaxMb", 0L);
            }
        }

        byte[] body = JsonUtil.toJson(out).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    /** CPU % averaged across cores. Prefers /proc/stat deltas on Linux, where
     *  OperatingSystemMXBean.getCpuLoad() often reports 0 (the dashboard's old
     *  "always 0" bug); falls back to JMX everywhere else (Windows). */
    private static double sampleCpu() {
        long[] now = readProcStat();
        if (now != null) {
            synchronized (MemoryHandler.class) {
                if (lastTicks != null) {
                    long dTotal = now[0] - lastTicks[0];
                    long dIdle = now[1] - lastTicks[1];
                    lastTicks = now;
                    if (dTotal > 0) {
                        double pct = Math.min(100, Math.max(0, 100.0 * (dTotal - dIdle) / dTotal));
                        lastPct = pct;
                        return pct;
                    }
                    return lastPct;
                }
                lastTicks = now;
                return 0;
            }
        }
        try {
            com.sun.management.OperatingSystemMXBean os =
                    (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
            double load = os.getCpuLoad();
            if (load >= 0 && !Double.isNaN(load)) {
                return Math.min(100, Math.max(0, Math.round(load * 10000.0) / 100.0));
            }
        } catch (Throwable ignored) { }
        return 0;
    }

    /** First line of /proc/stat: "cpu user nice system idle iowait irq softirq
     *  steal guest guest_nice". Returns { total, idle } or null if unavailable. */
    private static long[] readProcStat() {
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/stat"))) {
            String line = br.readLine();
            if (line == null || !line.startsWith("cpu ")) return null;
            String[] p = line.trim().split("\\s+");
            long idle = 0, total = 0;
            for (int i = 1; i < p.length; i++) {
                long v;
                try { v = Long.parseLong(p[i]); } catch (NumberFormatException e) { continue; }
                total += v;
                if (i == 4 || i == 5) idle += v; // idle + iowait
            }
            if (total <= 0) return null;
            return new long[]{ total, idle };
        } catch (Throwable ignored) {
            return null;
        }
    }
}