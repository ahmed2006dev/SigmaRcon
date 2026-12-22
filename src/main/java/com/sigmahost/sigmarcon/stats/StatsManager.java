package com.sigmahost.sigmarcon.stats;

import com.sigmahost.sigmarcon.SigmaRCON;
import com.sigmahost.sigmarcon.automation.AutomationManager;
import com.sigmahost.sigmarcon.util.JsonParse;
import com.sigmahost.sigmarcon.util.JsonUtil;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keeps a small history for the dashboard's reports: who joined and for how long, when the server was up,
 * and what the keep-awake bot's visits looked like. Stored as one JSON object per line in stats.jsonl
 * (90 days are kept). Nothing here touches the main thread for longer than one small file append.
 */
public final class StatsManager implements Listener {

    private static final long KEEP_MS = 90L * 24 * 3600 * 1000;
    private static final int MAX_SESSIONS = 20000;

    private final SigmaRCON plugin;
    private final File file;
    private final File beat;
    private final Map<UUID, long[]> open = new ConcurrentHashMap<>();   // uuid -> {joinedAt}
    private final Map<UUID, String> names = new ConcurrentHashMap<>();
    private final List<Map<String, Object>> sessions = new ArrayList<>();
    private final List<long[]> uptime = new ArrayList<>();               // {from, to} (to = 0 while running)
    private final List<Map<String, Object>> visits = new ArrayList<>();
    private BukkitTask beatTask;

    public StatsManager(SigmaRCON plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "stats.jsonl");
        this.beat = new File(plugin.getDataFolder(), "heartbeat.txt");
    }

    // ------------------------------------------------------------------ lifecycle

    public void start() {
        plugin.getDataFolder().mkdirs();
        load();
        long now = System.currentTimeMillis();
        // a crash leaves "up" without "down": close it at the last heartbeat
        if (!uptime.isEmpty() && uptime.get(uptime.size() - 1)[1] == 0) {
            long last = readBeat();
            long to = last > uptime.get(uptime.size() - 1)[0] ? last : uptime.get(uptime.size() - 1)[0];
            uptime.get(uptime.size() - 1)[1] = to;
            append(line("t", "down", "at", to));
        }
        uptime.add(new long[]{now, 0});
        append(line("t", "up", "at", now));
        writeBeat(now);
        for (Player p : Bukkit.getOnlinePlayers()) { open.put(p.getUniqueId(), new long[]{now}); names.put(p.getUniqueId(), p.getName()); }
        Bukkit.getPluginManager().registerEvents(this, plugin);
        beatTask = Bukkit.getScheduler().runTaskTimerAsynchronously(plugin, () -> writeBeat(System.currentTimeMillis()), 1200L, 1200L);
    }

    public void stop() {
        if (beatTask != null) beatTask.cancel();
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, long[]> e : open.entrySet()) closeSession(e.getKey(), e.getValue()[0], now);
        open.clear();
        synchronized (this) {
            if (!uptime.isEmpty() && uptime.get(uptime.size() - 1)[1] == 0) uptime.get(uptime.size() - 1)[1] = now;
        }
        append(line("t", "down", "at", now));
        try { Files.deleteIfExists(beat.toPath()); } catch (IOException ignored) { }
    }

    // ------------------------------------------------------------------ events

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        open.put(p.getUniqueId(), new long[]{System.currentTimeMillis()});
        names.put(p.getUniqueId(), p.getName());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent e) {
        long[] j = open.remove(e.getPlayer().getUniqueId());
        if (j != null) closeSession(e.getPlayer().getUniqueId(), j[0], System.currentTimeMillis());
    }

    private void closeSession(UUID id, long in, long out) {
        String n = names.getOrDefault(id, "?");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("t", "s"); m.put("n", n); m.put("u", id.toString()); m.put("in", in); m.put("out", out);
        m.put("b", AutomationManager.isBot(n) ? 1 : 0);
        synchronized (this) { sessions.add(m); }
        append(JsonUtil.toJson(m));
    }

    /** Called by the keep-awake bot after each visit. */
    public void visit(boolean ok, String stage, String message, long ms, String bot) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("t", "v"); m.put("at", System.currentTimeMillis()); m.put("ok", ok ? 1 : 0);
        m.put("stage", stage == null ? "" : stage);
        m.put("msg", message == null ? "" : (message.length() > 200 ? message.substring(0, 200) : message));
        m.put("ms", ms); m.put("bot", bot == null ? "" : bot);
        synchronized (this) { visits.add(m); while (visits.size() > 20) visits.remove(0); }
        append(JsonUtil.toJson(m));
    }

    // ------------------------------------------------------------------ data for the dashboard

    public synchronized Map<String, Object> report(int days) {
        long now = System.currentTimeMillis();
        long cut = now - Math.max(1, Math.min(days, 90)) * 24L * 3600 * 1000;
        List<Object> ss = new ArrayList<>();
        for (int i = sessions.size() - 1; i >= 0 && ss.size() < MAX_SESSIONS; i--) {
            Map<String, Object> s = sessions.get(i);
            if (((Number) s.get("out")).longValue() < cut) continue;
            ss.add(compact(s));
        }
        for (Map.Entry<UUID, long[]> e : open.entrySet()) {
            String n = names.getOrDefault(e.getKey(), "?");
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("n", n); m.put("u", e.getKey().toString()); m.put("in", e.getValue()[0]); m.put("out", now);
            m.put("b", AutomationManager.isBot(n) ? 1 : 0); m.put("live", 1);
            ss.add(m);
        }
        List<Object> up = new ArrayList<>();
        for (long[] u : uptime) {
            long to = u[1] == 0 ? now : u[1];
            if (to < cut) continue;
            up.add(List.of(u[0], to));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("now", now); out.put("from", cut);
        out.put("sessions", ss); out.put("uptime", up);
        List<Object> vs = new ArrayList<>(visits);
        java.util.Collections.reverse(vs);
        out.put("visits", vs);
        return out;
    }

    private static Map<String, Object> compact(Map<String, Object> s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("n", s.get("n")); m.put("u", s.get("u")); m.put("in", s.get("in")); m.put("out", s.get("out")); m.put("b", s.get("b"));
        return m;
    }

    /** Deletes history older than {@code days} days (0 = everything except what is happening right now). Returns how many records went. */
    public synchronized int prune(int days) {
        long now = System.currentTimeMillis();
        long cut = days <= 0 ? now : now - days * 24L * 3600 * 1000;
        int gone = 0;
        List<String> keep = new ArrayList<>();
        for (java.util.Iterator<Map<String, Object>> it = sessions.iterator(); it.hasNext(); ) {
            Map<String, Object> m = it.next();
            if (((Number) m.get("out")).longValue() < cut) { it.remove(); gone++; } else keep.add(JsonUtil.toJson(withType(m, "s")));
        }
        for (java.util.Iterator<long[]> it = uptime.iterator(); it.hasNext(); ) {
            long[] u = it.next();
            boolean running = u[1] == 0;
            if (!running && u[1] < cut) { it.remove(); gone++; continue; }
            keep.add(line("t", "up", "at", running || days > 0 ? u[0] : Math.max(u[0], cut)));
            if (!running) keep.add(line("t", "down", "at", u[1]));
        }
        for (java.util.Iterator<Map<String, Object>> it = visits.iterator(); it.hasNext(); ) {
            Map<String, Object> m = it.next();
            if (((Number) m.get("at")).longValue() < cut) { it.remove(); gone++; } else keep.add(JsonUtil.toJson(withType(m, "v")));
        }
        try {
            Files.write(file.toPath(), (String.join("\n", keep) + (keep.isEmpty() ? "" : "\n")).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            plugin.getLogger().warning("could not rewrite stats.jsonl: " + e.getMessage());
        }
        return gone;
    }

    private static Map<String, Object> withType(Map<String, Object> m, String t) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("t", t); o.putAll(m); o.put("t", t);
        return o;
    }

    // ------------------------------------------------------------------ storage

    private static String line(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return JsonUtil.toJson(m);
    }

    private synchronized void append(String json) {
        try {
            Files.writeString(file.toPath(), json + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            plugin.getLogger().warning("could not write stats.jsonl: " + e.getMessage());
        }
    }

    private void writeBeat(long t) {
        try { Files.writeString(beat.toPath(), String.valueOf(t), StandardCharsets.UTF_8); } catch (IOException ignored) { }
    }

    private long readBeat() {
        try { return Long.parseLong(Files.readString(beat.toPath()).trim()); } catch (Exception e) { return 0; }
    }

    private synchronized void load() {
        sessions.clear(); uptime.clear(); visits.clear();
        if (!file.exists()) return;
        long cut = System.currentTimeMillis() - KEEP_MS;
        List<String> keep = new ArrayList<>();
        try {
            for (String ln : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                if (ln.isBlank()) continue;
                Map<String, Object> m;
                try { m = JsonParse.object(ln); } catch (Exception bad) { continue; }
                String t = JsonParse.str(m, "t", "");
                switch (t) {
                    case "s" -> {
                        if (JsonParse.lng(m, "out", 0) < cut) continue;
                        Map<String, Object> s = new LinkedHashMap<>();
                        s.put("n", JsonParse.str(m, "n", "?")); s.put("u", JsonParse.str(m, "u", ""));
                        s.put("in", JsonParse.lng(m, "in", 0)); s.put("out", JsonParse.lng(m, "out", 0)); s.put("b", JsonParse.lng(m, "b", 0));
                        sessions.add(s);
                    }
                    case "up" -> { if (JsonParse.lng(m, "at", 0) < cut - 86_400_000L) continue; uptime.add(new long[]{JsonParse.lng(m, "at", 0), 0}); }
                    case "down" -> { if (!uptime.isEmpty() && uptime.get(uptime.size() - 1)[1] == 0) uptime.get(uptime.size() - 1)[1] = JsonParse.lng(m, "at", 0); }
                    case "v" -> {
                        if (JsonParse.lng(m, "at", 0) < cut) continue;
                        Map<String, Object> v = new LinkedHashMap<>(m);
                        visits.add(v); while (visits.size() > 20) visits.remove(0);
                    }
                    default -> { continue; }
                }
                keep.add(ln);
            }
            // rewrite without anything older than 90 days
            Files.write(file.toPath(), (String.join("\n", keep) + (keep.isEmpty() ? "" : "\n")).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            plugin.getLogger().warning("could not read stats.jsonl: " + e.getMessage());
        }
    }
}
