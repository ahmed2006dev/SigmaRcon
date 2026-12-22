package com.sigmahost.sigmarcon;

import com.sigmahost.sigmarcon.http.ApiRoutes;
import com.sigmahost.sigmarcon.http.HttpApiServer;
import com.sigmahost.sigmarcon.http.HttpRoute;
import com.sigmahost.sigmarcon.http.SharedPortGateway;
import com.sigmahost.sigmarcon.http.handlers.ChatForwarder;
import com.sigmahost.sigmarcon.http.handlers.ConsoleBroadcaster;
import com.sigmahost.sigmarcon.logging.ConsoleLogAppender;
import com.sigmahost.sigmarcon.monitor.ChunkLagMonitor;
import com.sigmahost.sigmarcon.monitor.LastSeenManager;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LoggerContext;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.nio.charset.StandardCharsets;

public final class SigmaRCON extends JavaPlugin {

    private HttpApiServer httpApiServer;
    private SharedPortGateway sharedPortGateway;
    private int scanTaskId = -1;
    private ChunkLagMonitor chunkLagMonitor;
    private LastSeenManager lastSeenManager;
    private com.sigmahost.sigmarcon.automation.AutomationManager automation;
    private com.sigmahost.sigmarcon.stats.StatsManager stats;
    private ConsoleLogAppender log4jAppender;
    private Handler julFallbackHandler;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        String token = getConfig().getString("security.api-token", "");
        if (token == null || token.isBlank() || token.equals("CHANGE_ME_TO_A_LONG_RANDOM_STRING")) {
            getLogger().warning("=================================================");
            getLogger().warning("SigmaRCON: api-token is still the default value.");
            getLogger().warning("Edit plugins/SigmaRCON/config.yml and restart, or");
            getLogger().warning("every request to the API will be rejected with 401.");
            getLogger().warning("=================================================");
        }

        lastSeenManager = new LastSeenManager(this);
        lastSeenManager.load();
        getServer().getPluginManager().registerEvents(lastSeenManager, this);
        lastSeenManager.startAutosave();

        stats = new com.sigmahost.sigmarcon.stats.StatsManager(this);
        stats.start();
        automation = new com.sigmahost.sigmarcon.automation.AutomationManager(this);
        automation.setStats(stats);
        automation.start();
        com.sigmahost.sigmarcon.automation.AutomationCommand autoCmd = new com.sigmahost.sigmarcon.automation.AutomationCommand(automation);
        if (getCommand("sigma") != null) {
            getCommand("sigma").setExecutor(autoCmd);
            getCommand("sigma").setTabCompleter(autoCmd);
        }

        chunkLagMonitor = new ChunkLagMonitor(this);
        chunkLagMonitor.start();

        // Seed the ring buffer with the tail of logs/latest.log so the dashboard
        // shows real history immediately on connect — even before any new lines
        // are broadcast through the streaming bridge.
        seedLatestLog();

        // Capture console output into the SSE stream.
        // Paper/Spigot 1.17+ and vanilla all run on Log4j2, so we attach a
        // dedicated appender to the root logger: this catches the entire
        // server console (core + plugins) in one go. On older, JUL-only
        // servers, fall back to a java.util.logging handler instead.
        try {
            LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
            org.apache.logging.log4j.core.Logger root = ctx.getRootLogger();
            log4jAppender = new ConsoleLogAppender("SigmaRCON-Stream");
            root.addAppender(log4jAppender);
            getLogger().info("SigmaRCON: attached Log4j2 console bridge — live log will stream.");
        } catch (Throwable t) {
            julFallbackHandler = new Handler() {
                @Override
                public void publish(LogRecord record) {
                    String msg = record.getMessage();
                    if (msg != null) ConsoleBroadcaster.broadcast(msg);
                }
                @Override public void flush() {}
                @Override public void close() {}
            };
            Logger.getLogger("").addHandler(julFallbackHandler);
            getLogger().info("SigmaRCON: Log4j2 unavailable, using JUL root handler for console bridge.");
        }

        // Structured player-chat events into the same SSE stream.
        getServer().getPluginManager().registerEvents(new ChatForwarder(), this);

        List<HttpRoute> routes = ApiRoutes.build(this, chunkLagMonitor, lastSeenManager, automation, stats);

        String mode = getConfig().getString("server.mode", "shared").toLowerCase();
        if (mode.equals("shielded") || mode.equals("shared")) {
            startShared(routes);
        } else {
            startDedicated(routes);
        }
    }

    private void startShared(List<HttpRoute> routes) {
        long cap = getConfig().getLong("files.max-upload-size-mb", 50) * 1024L * 1024L;
        sharedPortGateway = new SharedPortGateway(this, routes, cap);
        SharedPortGateway.Scan initial = sharedPortGateway.scan();
        if (!initial.supported) {
            getLogger().warning("server.mode=shared requested but netty injection is not supported on this server.");
            getLogger().warning("Falling back to the dedicated API port. Hosts that forbid extra ports need mode=shared.");
            sharedPortGateway = null;
            startDedicated(routes);
            return;
        }
        int port = Math.max(getServer().getPort(), 0);
        getLogger().info("SigmaRCON API is running ON THE SERVER'S OWN PORT " + port
                + " (server.mode=shared) — works on hosts that allow no extra ports.");
        getLogger().info("In the sigma-host dashboard use: type Σ plugin, endpoint http://<your-server-address>:" + port + "/");
        scanTaskId = getServer().getScheduler().runTaskTimer(this, () -> {
            if (sharedPortGateway != null) sharedPortGateway.scan();
        }, 10L, 10L).getTaskId();
    }

    private void startDedicated(List<HttpRoute> routes) {
        String bind = getConfig().getString("server.bind-address", "0.0.0.0");
        int port = getConfig().getInt("server.port", 6031);
        try {
            httpApiServer = new HttpApiServer(routes, bind, port);
            httpApiServer.start();
            getLogger().info("SigmaRCON API listening on " + bind + ":" + port);
            getLogger().info("Verify from a browser on the host: open http://localhost:" + port + "/ — you should see the SigmaRCON verification page.");
            getLogger().info("In the sigma-host dashboard use: type \u03A3 plugin, endpoint http://" + bind + ":" + port + ", token = your api-token.");
        } catch (IOException e) {
            getLogger().severe("SigmaRCON failed to start HTTP server: " + e.getMessage());
            getLogger().severe("Check that nothing else is already using port " + port + ".");
        }
    }

    @Override
    public void onDisable() {
        if (scanTaskId != -1) {
            try { getServer().getScheduler().cancelTask(scanTaskId); } catch (Throwable ignored) {}
        }
        if (sharedPortGateway != null) sharedPortGateway.shutdown();
        if (httpApiServer != null) httpApiServer.stop();
        if (automation != null) automation.stop();
        if (stats != null) stats.stop();
        if (chunkLagMonitor != null) chunkLagMonitor.stop();
        if (lastSeenManager != null) {
            lastSeenManager.stop();
            lastSeenManager.saveNow();
        }
        if (log4jAppender != null) {
            try {
                LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
                ctx.getRootLogger().removeAppender(log4jAppender);
            } catch (Throwable ignored) {}
        }
        if (julFallbackHandler != null) Logger.getLogger("").removeHandler(julFallbackHandler);
    }

    /** Pushes the last ~200 lines of logs/latest.log into the ring buffer. */
    private void seedLatestLog() {
        File root = getDataFolder().getParentFile().getParentFile();
        File candidates = new File(root, "logs/latest.log");
        if (!candidates.isFile()) candidates = new File(root, "latest.log");
        if (!candidates.isFile()) return;
        try {
            List<String> lines = tail(candidates, 200);
            ConsoleBroadcaster.seed(lines);
        } catch (IOException ignored) {}
    }

    /** Reads up to {@code count} trailing lines from a UTF-8 file, oldest first. */
    private List<String> tail(File file, int count) throws IOException {
        List<String> out = new ArrayList<>();
        byte[] raw;
        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            long total = file.length();
            long budget = 4L * 1024 * 1024;      // read at most the trailing 4 MiB
            long start = Math.max(0, total - budget);
            raf.seek(start);
            raw = new byte[(int) (total - start)];
            raf.readFully(raw);
        }
        String text = new String(raw, StandardCharsets.UTF_8);
        String[] lines = text.split("\r?\n", -1);
        for (int i = lines.length - 1; i >= 0 && out.size() < count; i--) {
            String s = lines[i].trim();
            if (!s.isEmpty()) out.add(0, s);
        }
        return out;
    }
}
