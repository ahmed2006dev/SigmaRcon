package com.sigmahost.sigmarcon.automation;

import com.sigmahost.sigmarcon.SigmaRCON;
import org.bukkit.Bukkit;
import org.bukkit.GameRule;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Everything that keeps a quiet server tidy:
 *  - keep-awake bot: a real player connection a few minutes after the last player left, so hosts that
 *    put empty servers to sleep never do. The timer restarts whenever a real player joins or leaves.
 *  - freeze time: while nobody is online the day/night cycle (and optionally the weather) stops.
 *  - schedules: console commands on an interval, daily, once or at start.
 */
public final class AutomationManager implements Listener {

    private final SigmaRCON plugin;
    private final File schedulesFile;
    private final File stateFile;
    private final File cfgFile;
    private YamlConfiguration acfg;
    private final List<Schedule> schedules = new ArrayList<>();
    private static final Set<String> botNames = ConcurrentHashMap.newKeySet();

    /** True for our own keep-awake bot, so other parts of the plugin (player lists, last-seen) can ignore it. */
    public static boolean isBot(String name) { return name != null && botNames.contains(name); }
    private final AtomicBoolean botRunning = new AtomicBoolean(false);
    private BukkitTask ticker;
    private BukkitTask scheduleTicker;

    private volatile long lastActivity = System.currentTimeMillis();
    private volatile long lastVisit;
    private volatile String lastVisitText = "";
    private volatile int consecutiveVisits;
    private long startedAt;
    private boolean startupDone;
    private long lastSaveAt;
    private boolean dirty;

    // the long stay ("stay" mode): the handle ends it at once, the rest is for the status report
    private volatile MinecraftBot.Handle holdHandle;
    private volatile long holdSince;
    private volatile boolean holdInGame;
    private volatile String holdStopReason = "";
    private volatile long holdBlockedUntil;          // after a failed or flapping stay the bot waits (1, 2, 4 ... 15 min) before trying again
    private int holdFails;

    private boolean frozen;
    private com.sigmahost.sigmarcon.stats.StatsManager stats;

    public void setStats(com.sigmahost.sigmarcon.stats.StatsManager stats) { this.stats = stats; }

    private static final String[] DAYLIGHT_RULES = {"advance_time", "doDaylightCycle", "do_daylight_cycle"};
    private static final String[] WEATHER_RULES = {"advance_weather", "doWeatherCycle", "do_weather_cycle"};

    public AutomationManager(SigmaRCON plugin) {
        this.plugin = plugin;
        this.schedulesFile = new File(plugin.getDataFolder(), "schedules.yml");
        this.stateFile = new File(plugin.getDataFolder(), "automation-state.yml");
        this.cfgFile = new File(plugin.getDataFolder(), "automation.yml");
    }

    // ------------------------------------------------------------------ lifecycle

    public void start() {
        if (!cfgFile.exists()) plugin.saveResource("automation.yml", false);
        acfg = YamlConfiguration.loadConfiguration(cfgFile);
        startedAt = System.currentTimeMillis();
        lastActivity = startedAt;
        botNames.add(botName());
        loadSchedules();
        restoreFrozenState();
        Bukkit.getPluginManager().registerEvents(this, plugin);
        // every 5 seconds: freeze check + keep-awake timer (cheap, main thread)
        ticker = Bukkit.getScheduler().runTaskTimer(plugin, this::tickSlow, 100L, 100L);
        // every second: due schedules
        scheduleTicker = Bukkit.getScheduler().runTaskTimer(plugin, this::tickSchedules, 40L, 20L);
        plugin.getLogger().info("Automation ready: keep-awake bot " + (keepEnabled() ? "ON" : "off")
                + ", freeze-time " + (freezeEnabled() ? "ON" : "off") + ", " + schedules.size() + " schedule(s).");
    }

    public void stop() {
        stopHold("the plugin is stopping");
        if (ticker != null) ticker.cancel();
        if (scheduleTicker != null) scheduleTicker.cancel();
        saveSchedules();
        // leave the worlds as they were: a server that stops while frozen must not stay frozen
        if (frozen) unfreeze();
        botNames.clear();
    }

    // ------------------------------------------------------------------ config helpers

    private ConfigurationSection cfg(String path) {
        ConfigurationSection s = acfg.getConfigurationSection(path);
        return s != null ? s : acfg.createSection(path);
    }

    private void saveCfg() {
        try { acfg.save(cfgFile); } catch (IOException e) { plugin.getLogger().warning("could not save automation.yml: " + e.getMessage()); }
    }

    public boolean keepEnabled() { return cfg("keepalive").getBoolean("enabled", false); }
    public boolean freezeEnabled() { return cfg("freeze-time").getBoolean("enabled", false); }

    public ZoneId zone() {
        try {
            String z = acfg.getString("timezone", "");
            return z == null || z.isBlank() ? ZoneId.systemDefault() : ZoneId.of(z.trim());
        } catch (RuntimeException e) {
            return ZoneId.systemDefault();
        }
    }

    /** Players online right now, not counting our own keep-awake bot. */
    public int realPlayers() {
        int n = 0;
        for (Player p : Bukkit.getOnlinePlayers()) if (!botNames.contains(p.getName())) n++;
        return n;
    }

    // ------------------------------------------------------------------ events

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        if (botNames.contains(e.getPlayer().getName())) { runBotActions(e.getPlayer()); return; }
        stopHold("a player joined");                      // a staying bot leaves the moment someone real arrives
        lastActivity = System.currentTimeMillis();       // a real player resets the keep-awake timer
        consecutiveVisits = 0;
        Bukkit.getScheduler().runTask(plugin, this::tickSlow);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        if (botNames.contains(e.getPlayer().getName())) return;
        lastActivity = System.currentTimeMillis();       // the countdown to the next visit starts when the last player leaves
        // the quitting player is still in getOnlinePlayers() during this event: look again a moment later
        Bukkit.getScheduler().runTaskLater(plugin, this::tickSlow, 5L);
    }

    // ------------------------------------------------------------------ the 5-second tick

    private void tickSlow() {
        try {
            applyFreeze();
            keepAwakeTick();
        } catch (Throwable t) {
            plugin.getLogger().warning("automation tick failed: " + t);
        }
    }

    // ------------------------------------------------------------------ keep-awake bot

    /** Which mode applies right now (the time windows first, then the default mode). */
    private BotPlan.Eff plan() {
        ConfigurationSection k = cfg("keepalive");
        long visitMin = Math.max(1, k.getLong("minutes-after-last-activity", 8));
        long stayMin = Math.max(1, k.getLong("stay-minutes-after-last-activity", 1));
        return BotPlan.effective(k.getMapList("windows"), k.getString("mode", "visit"), visitMin, stayMin, java.time.ZonedDateTime.now(zone()));
    }

    private void keepAwakeTick() {
        if (!keepEnabled()) { stopHold("keep-awake was turned off"); return; }
        BotPlan.Eff eff = plan();
        if (holdHandle != null) {                                   // the bot is staying right now
            if (realPlayers() > 0) stopHold("a player joined");
            else if (!eff.mode().equals("stay")) stopHold("the stay window ended");
            return;
        }
        if (botRunning.get()) return;
        if (realPlayers() > 0 || eff.mode().equals("off")) return;
        ConfigurationSection k = cfg("keepalive");
        long now = System.currentTimeMillis();
        if (now - lastActivity < eff.minutes() * 60_000L) return;
        if (eff.mode().equals("stay")) {
            if (now >= holdBlockedUntil) runHold();
            return;
        }
        int max = k.getInt("max-visits-in-a-row", 0);
        if (max > 0 && consecutiveVisits >= max) return;
        runVisit(null);
    }

    private record Target(String host, int port) { }

    /** Where the bot connects: the configured public address, or this machine. */
    private Target resolveTarget() {
        ConfigurationSection k = cfg("keepalive");
        String host = k.getString("host", "").trim();
        int port = k.getInt("port", 0);
        if (host.isEmpty()) {
            // the server may listen on one specific address only (server-ip), so "localhost" is not always right
            String ip = Bukkit.getIp();
            host = (ip == null || ip.isBlank() || ip.equals("0.0.0.0")) ? "127.0.0.1" : ip.trim();
        }
        boolean local = host.equals("127.0.0.1") || host.equalsIgnoreCase("localhost") || host.equals(Bukkit.getIp());
        // a public address is reached from outside, so the server's internal port is wrong there: 0 = default / SRV
        if (port <= 0) port = local ? (Bukkit.getPort() > 0 ? Bukkit.getPort() : 25565) : 0;
        return new Target(host, port);
    }

    /** Ends a long stay right now (the bot's socket is closed, so it leaves the game immediately). */
    public void stopHold(String why) {
        MinecraftBot.Handle h = holdHandle;
        if (h != null && !h.isStopped()) { holdStopReason = why; h.stop(); }
    }

    /** Sends the bot in to STAY until a real player joins (or the safety limit / the stay window ends). */
    private boolean runHold() {
        if (!botRunning.compareAndSet(false, true)) return false;
        final Target t = resolveTarget();
        final String name = botName();
        botNames.add(name);
        final long maxMs = Math.max(1, cfg("keepalive").getLong("hold-max-minutes", 360)) * 60_000L;
        final MinecraftBot.Handle handle = new MinecraftBot.Handle();
        holdHandle = handle;                                         // set before the async task so stopHold() works while it is still connecting
        holdSince = System.currentTimeMillis();
        holdInGame = false;
        holdStopReason = "";
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            MinecraftBot.Result r = MinecraftBot.hold(t.host(), t.port(), name, maxMs, 0, x -> holdInGame = true, handle);
            long end = System.currentTimeMillis();
            String why = r.stopped ? holdStopReason
                    : !r.ok() ? (r.error.isEmpty() ? "failed" : r.error)
                    : r.millis >= maxMs - 3000 ? "the safety time limit was reached"
                    : "the server closed the connection" + (r.reply.isEmpty() ? "" : " (" + r.reply + ")");
            boolean good = r.stopped || (r.ok() && r.millis >= 60_000);   // dropped within a minute = something is wrong: back off
            if (good) { holdFails = 0; holdBlockedUntil = 0; }
            else { holdFails = Math.min(holdFails + 1, 6); holdBlockedUntil = end + Math.min(15, 1L << holdFails) * 60_000L; }
            long mins = Math.max(0, r.millis / 60_000L);
            lastVisit = end;
            lastActivity = end;                                      // the host saw a player until now: count the quiet time from here
            boolean connected = r.connected && r.error.isEmpty();
            lastVisitText = connected
                    ? "stayed " + (r.millis >= 60_000 ? mins + " min" : (r.millis / 1000) + " s") + " \u00b7 left because " + why
                    : "failed \u00b7 " + why;
            if (stats != null) stats.visit(connected, r.stage, "stayed " + (r.millis / 1000) + " s \u00b7 " + why, r.millis, name);
            plugin.getLogger().info("Keep-awake bot (stay) at " + t.host() + ":" + t.port() + " as " + name + " \u2014 " + lastVisitText);
            holdHandle = null;
            holdInGame = false;
            botRunning.set(false);
        });
        return true;
    }

    /** Sends the bot now. {@code done} (may be null) receives the result on the async thread. */
    public boolean runVisit(java.util.function.Consumer<MinecraftBot.Result> done) { return runVisit(done, null); }

    /** {@code joined} fires as soon as the bot is inside the game; {@code done} when it has left again. */
    public boolean runVisit(java.util.function.Consumer<MinecraftBot.Result> done, java.util.function.Consumer<MinecraftBot.Result> joined) {
        if (!botRunning.compareAndSet(false, true)) return false;
        ConfigurationSection k = cfg("keepalive");
        final Target target = resolveTarget();
        final String h = target.host();
        final int p = target.port();
        final int stay = Math.max(1, k.getInt("stay-seconds", 8)) * 1000;
        final String name = botName();
        botNames.add(name);                              // stays registered: the bot is never a "real" player
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            MinecraftBot.Result r = MinecraftBot.visit(h, p, name, stay, 0, joined);
            lastVisit = System.currentTimeMillis();
            lastActivity = lastVisit;                       // restart the countdown
            consecutiveVisits++;
            lastVisitText = r.ok() ? ("ok · reached " + r.stage + (r.reply.isEmpty() ? "" : " · " + r.reply) + (r.stage.equals("play") || r.trail.isEmpty() ? "" : " · saw: " + r.trail))
                    : ("failed · " + (r.error.isEmpty() ? r.stage : r.error));
            if (stats != null) stats.visit(r.ok(), r.stage, r.ok() ? (r.reply.isEmpty() && !r.stage.equals("play") ? "saw: " + r.trail : r.reply) : (r.error.isEmpty() ? r.reply : r.error), r.millis, name);
            plugin.getLogger().info("Keep-awake bot visited " + h + ":" + p + " as " + name + " — " + lastVisitText);
            botRunning.set(false);
            if (done != null) done.accept(r);
        });
        return true;
    }

    /** The bot's player name: "Sigma_Bot" unless changed, so everybody can tell it is a bot. */
    public String botName() {
        String n = cfg("keepalive").getString("bot-name", "Sigma_Bot");
        n = n == null ? "" : n.replaceAll("[^A-Za-z0-9_]", "");
        if (n.length() > 16) n = n.substring(0, 16);
        return n.length() < 3 ? "Sigma_Bot" : n;
    }

    /** What the bot does shortly after joining, before it leaves: say a word, run commands, break one block. */
    private void runBotActions(Player bot) {
        ConfigurationSection a = cfg("keepalive").getConfigurationSection("actions");
        if (a == null) return;
        long delay = Math.max(0, Math.min(a.getInt("delay-seconds", 1), 15)) * 20L;
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (!bot.isOnline()) return;
            try {
                String say = a.getString("say", "").trim();
                if (!say.isEmpty()) bot.chat(say);
                for (String c : a.getStringList("commands")) {
                    String cmd = c.trim().replaceFirst("^/+", "").replace("%bot%", bot.getName());
                    if (!cmd.isEmpty()) Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);
                }
                ConfigurationSection b = a.getConfigurationSection("break-block");
                if (b != null && b.getBoolean("enabled", false)) {
                    World w = Bukkit.getWorld(b.getString("world", ""));
                    if (w == null && !Bukkit.getWorlds().isEmpty()) w = Bukkit.getWorlds().get(0);
                    if (w != null) {
                        org.bukkit.block.Block bl = w.getBlockAt(b.getInt("x"), b.getInt("y"), b.getInt("z"));
                        if (!bl.getType().isAir()) bl.breakNaturally();
                    }
                }
            } catch (Throwable t) {
                plugin.getLogger().warning("bot action failed: " + t);
            }
        }, delay);
    }

    /** Saves what the bot does before leaving. Null fields stay as they are. */
    public String configureBotActions(String say, List<String> commands, Boolean breakOn, String world, Integer x, Integer y, Integer z, Integer delay) {
        ConfigurationSection a = cfg("keepalive").getConfigurationSection("actions");
        if (a == null) a = cfg("keepalive").createSection("actions");
        if (say != null) a.set("say", say.length() > 200 ? say.substring(0, 200) : say);
        if (commands != null) {
            List<String> clean = new ArrayList<>();
            for (String c : commands) { String t = c == null ? "" : c.trim(); if (!t.isEmpty() && clean.size() < 10) clean.add(t.length() > 256 ? t.substring(0, 256) : t); }
            a.set("commands", clean);
        }
        if (delay != null) { if (delay < 0 || delay > 15) return "delay must be 0-15 seconds"; a.set("delay-seconds", delay); }
        ConfigurationSection b = a.getConfigurationSection("break-block");
        if (b == null) b = a.createSection("break-block");
        if (breakOn != null) b.set("enabled", breakOn);
        if (world != null) b.set("world", world.trim());
        if (x != null) b.set("x", x);
        if (y != null) b.set("y", y);
        if (z != null) b.set("z", z);
        saveCfg();
        return null;
    }

    // ------------------------------------------------------------------ freeze time

    public boolean isFrozen() { return frozen; }

    private void applyFreeze() {
        boolean want = freezeEnabled() && realPlayers() == 0;
        if (want && !frozen) freeze();
        else if (!want && frozen) unfreeze();
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private GameRule<Boolean> rule(String[] names) {
        for (GameRule<?> r : GameRule.values()) {
            for (String n : names) {
                if (r.getName().equalsIgnoreCase(n) && r.getType() == Boolean.class) return (GameRule<Boolean>) (GameRule) r;
            }
        }
        return null;
    }

    private List<World> targetWorlds() {
        List<String> only = cfg("freeze-time").getStringList("worlds");
        List<World> out = new ArrayList<>();
        for (World w : Bukkit.getWorlds()) {
            if (only.isEmpty() || only.contains(w.getName())) out.add(w);
        }
        return out;
    }

    private void freeze() {
        boolean weather = cfg("freeze-time").getBoolean("freeze-weather", true);
        GameRule<Boolean> day = rule(DAYLIGHT_RULES), rain = rule(WEATHER_RULES);
        YamlConfiguration st = new YamlConfiguration();
        st.set("frozen", true);
        for (World w : targetWorlds()) {
            if (day != null) {
                Boolean prev = w.getGameRuleValue(day);
                st.set("worlds." + w.getName() + ".time", prev == null ? Boolean.TRUE : prev);
                w.setGameRule(day, false);
            }
            if (weather && rain != null) {
                Boolean prev = w.getGameRuleValue(rain);
                st.set("worlds." + w.getName() + ".weather", prev == null ? Boolean.TRUE : prev);
                w.setGameRule(rain, false);
            }
        }
        frozen = true;
        saveState(st);
        plugin.getLogger().info("No players online: time" + (weather ? " and weather" : "") + " frozen.");
    }

    private void unfreeze() {
        YamlConfiguration st = loadState();
        GameRule<Boolean> day = rule(DAYLIGHT_RULES), rain = rule(WEATHER_RULES);
        ConfigurationSection ws = st.getConfigurationSection("worlds");
        if (ws != null) {
            for (String name : ws.getKeys(false)) {
                World w = Bukkit.getWorld(name);
                if (w == null) continue;
                if (day != null && ws.contains(name + ".time")) w.setGameRule(day, ws.getBoolean(name + ".time", true));
                if (rain != null && ws.contains(name + ".weather")) w.setGameRule(rain, ws.getBoolean(name + ".weather", true));
            }
        }
        frozen = false;
        saveState(new YamlConfiguration());
        plugin.getLogger().info("Time and weather are running again.");
    }

    /** After a crash or restart while frozen the rules are still off on disk: put them back right away. */
    private void restoreFrozenState() {
        YamlConfiguration st = loadState();
        if (st.getBoolean("frozen", false)) {
            frozen = true;
            if (!freezeEnabled() || realPlayers() > 0) unfreeze();
        }
    }

    private YamlConfiguration loadState() {
        return stateFile.exists() ? YamlConfiguration.loadConfiguration(stateFile) : new YamlConfiguration();
    }

    private void saveState(YamlConfiguration st) {
        try { st.save(stateFile); } catch (IOException e) { plugin.getLogger().warning("could not save automation-state.yml: " + e.getMessage()); }
    }

    // ------------------------------------------------------------------ schedules

    public synchronized List<Schedule> schedules() { return new ArrayList<>(schedules); }

    public synchronized Schedule find(String id) {
        for (Schedule s : schedules) if (s.id.equalsIgnoreCase(id)) return s;
        return null;
    }

    /** Adds or replaces a job; returns an error text or null. */
    public synchronized String upsert(Schedule in) {
        String err = in.validate(zone());
        if (err != null) return err;
        if (in.id == null || in.id.isBlank()) in.id = newId();
        in.id = in.id.trim();
        Schedule old = find(in.id);
        if (old == null && schedules.size() >= 50) return "too many schedules (max 50)";
        if (old != null) {
            in.lastRun = old.lastRun;
            in.runs = old.runs;
            in.baseline = old.baseline;
            schedules.set(schedules.indexOf(old), in);
        } else {
            in.baseline = System.currentTimeMillis();
            schedules.add(in);
        }
        saveSchedules();
        return null;
    }

    public synchronized boolean remove(String id) {
        Schedule s = find(id);
        if (s == null) return false;
        schedules.remove(s);
        saveSchedules();
        return true;
    }

    private String newId() {
        String id;
        do { id = UUID.randomUUID().toString().substring(0, 6); } while (find(id) != null);
        return id;
    }

    /** Runs a job's commands right now on the main thread (called from the main thread or via the scheduler). */
    public void execute(Schedule s) {
        final List<String> cmds = new ArrayList<>(s.commands);
        s.lastRun = System.currentTimeMillis();
        s.runs++;
        if (s.type.equals("once")) s.enabled = false;
        dirty = true;
        Runnable job = () -> {
            for (String c : cmds) {
                String cmd = c.trim().replaceFirst("^/+", "");
                if (cmd.isEmpty()) continue;
                try { Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd); }
                catch (Throwable t) { plugin.getLogger().warning("schedule '" + s.name + "': command failed: " + cmd + " (" + t + ")"); }
            }
        };
        if (Bukkit.isPrimaryThread()) job.run(); else Bukkit.getScheduler().runTask(plugin, job);
    }

    private void tickSchedules() {
        long now = System.currentTimeMillis();
        int players = realPlayers();
        ZoneId z = zone();
        List<Schedule> copy = schedules();
        if (!startupDone && now - startedAt > 5000) {
            startupDone = true;
            for (Schedule s : copy) {
                if (s.enabled && s.type.equals("startup") && !s.commands.isEmpty()) execute(s);
            }
        }
        for (Schedule s : copy) {
            if (s.due(z, now, players)) execute(s);
        }
        if (dirty && now - lastSaveAt > 30_000) { saveSchedules(); }
    }

    private synchronized void loadSchedules() {
        schedules.clear();
        if (!schedulesFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(schedulesFile);
        ConfigurationSection root = y.getConfigurationSection("schedules");
        if (root == null) return;
        long now = System.currentTimeMillis();
        for (String id : root.getKeys(false)) {
            ConfigurationSection c = root.getConfigurationSection(id);
            if (c == null) continue;
            Schedule s = new Schedule();
            s.id = id;
            s.name = c.getString("name", "");
            s.type = c.getString("type", "interval");
            s.everySeconds = c.getLong("every", 3600);
            s.at = c.getString("at", "");
            s.date = c.getString("date", "");
            s.commands = new ArrayList<>(c.getStringList("commands"));
            s.condition = c.getString("condition", "always");
            s.enabled = c.getBoolean("enabled", true);
            s.lastRun = c.getLong("last-run", 0);
            s.runs = c.getLong("runs", 0);
            s.baseline = now;                        // interval jobs count from this start
            schedules.add(s);
        }
    }

    public synchronized void saveSchedules() {
        YamlConfiguration y = new YamlConfiguration();
        for (Schedule s : schedules) {
            String p = "schedules." + s.id + ".";
            y.set(p + "name", s.name);
            y.set(p + "type", s.type);
            y.set(p + "every", s.everySeconds);
            y.set(p + "at", s.at);
            y.set(p + "date", s.date);
            y.set(p + "commands", s.commands);
            y.set(p + "condition", s.condition);
            y.set(p + "enabled", s.enabled);
            y.set(p + "last-run", s.lastRun);
            y.set(p + "runs", s.runs);
        }
        try { y.save(schedulesFile); dirty = false; lastSaveAt = System.currentTimeMillis(); }
        catch (IOException e) { plugin.getLogger().warning("could not save schedules.yml: " + e.getMessage()); }
    }

    // ------------------------------------------------------------------ settings + status (used by the API and /sigma)

    /** Applies the keep-awake settings; null values are left alone. Returns an error text or null. */
    public String configureKeepAwake(Boolean enabled, String host, Integer port, Integer minutes, Integer stay, String prefix, Integer maxInRow) {
        ConfigurationSection k = cfg("keepalive");
        if (host != null) {
            String h = host.trim();
            if (!h.isEmpty() && !h.matches("[A-Za-z0-9.\\-:\\[\\]]{1,253}")) return "that is not a valid host";
            k.set("host", h);
        }
        if (port != null) { if (port < 0 || port > 65535) return "port must be 0-65535"; k.set("port", port); }
        if (minutes != null) { if (minutes < 1 || minutes > 1440) return "minutes must be 1-1440"; k.set("minutes-after-last-activity", minutes); }
        if (stay != null) { if (stay < 1 || stay > 20) return "stay must be 1-20 seconds"; k.set("stay-seconds", stay); }
        if (prefix != null) { String n = prefix.replaceAll("[^A-Za-z0-9_]", ""); if (n.length() > 16) n = n.substring(0, 16); k.set("bot-name", n.length() < 3 ? "Sigma_Bot" : n); }
        if (maxInRow != null) k.set("max-visits-in-a-row", Math.max(0, maxInRow));
        if (enabled != null) {
            k.set("enabled", enabled);
            if (enabled) { lastActivity = System.currentTimeMillis(); consecutiveVisits = 0; }
        }
        saveCfg();
        return null;
    }

    /**
     * The bot's modes and timetable; null values are left alone. {@code windows} replaces the whole list.
     * Returns an error text or null.
     */
    public String configurePlan(String mode, Integer stayMinutes, Integer holdMaxMinutes, List<?> windows) {
        ConfigurationSection k = cfg("keepalive");
        String m = null;
        if (mode != null) { m = BotPlan.mode(mode); if (m == null) return "mode must be visit, stay or off"; }
        if (stayMinutes != null && (stayMinutes < 1 || stayMinutes > 1440)) return "stay minutes must be 1-1440";
        if (holdMaxMinutes != null && (holdMaxMinutes < 1 || holdMaxMinutes > 1440)) return "the stay limit must be 1-1440 minutes";
        List<Map<String, Object>> clean = null;
        if (windows != null) {
            String[] err = new String[1];
            clean = BotPlan.clean(windows, err);
            if (clean == null) return err[0];
        }
        if (m != null) k.set("mode", m);
        if (stayMinutes != null) k.set("stay-minutes-after-last-activity", stayMinutes);
        if (holdMaxMinutes != null) k.set("hold-max-minutes", holdMaxMinutes);
        if (clean != null) k.set("windows", clean);
        saveCfg();
        holdBlockedUntil = 0;                                    // a new plan deserves a fresh try
        Bukkit.getScheduler().runTask(plugin, this::tickSlow);
        return null;
    }

    public boolean isHolding() { return holdHandle != null; }

    public void configureFreeze(Boolean enabled, Boolean weather, List<String> worlds) {
        ConfigurationSection f = cfg("freeze-time");
        if (weather != null) f.set("freeze-weather", weather);
        if (worlds != null) f.set("worlds", worlds);
        if (enabled != null) f.set("enabled", enabled);
        saveCfg();
        Bukkit.getScheduler().runTask(plugin, () -> { if (frozen) unfreeze(); tickSlow(); });
    }

    public Map<String, Object> status() {
        long now = System.currentTimeMillis();
        ConfigurationSection k = cfg("keepalive");
        long minutes = Math.max(1, k.getLong("minutes-after-last-activity", 8));
        Map<String, Object> ka = new LinkedHashMap<>();
        ka.put("enabled", keepEnabled());
        ka.put("host", k.getString("host", ""));
        ka.put("port", k.getInt("port", 0));
        ka.put("minutes", minutes);
        ka.put("stay", k.getInt("stay-seconds", 8));
        ka.put("name", botName());
        ConfigurationSection act = k.getConfigurationSection("actions");
        Map<String, Object> am = new LinkedHashMap<>();
        am.put("say", act == null ? "" : act.getString("say", ""));
        am.put("commands", act == null ? new ArrayList<String>() : act.getStringList("commands"));
        am.put("delay", act == null ? 1 : act.getInt("delay-seconds", 1));
        ConfigurationSection bb = act == null ? null : act.getConfigurationSection("break-block");
        am.put("breakEnabled", bb != null && bb.getBoolean("enabled", false));
        am.put("breakWorld", bb == null ? "" : bb.getString("world", ""));
        am.put("breakX", bb == null ? 0 : bb.getInt("x"));
        am.put("breakY", bb == null ? 64 : bb.getInt("y"));
        am.put("breakZ", bb == null ? 0 : bb.getInt("z"));
        ka.put("actions", am);
        ka.put("maxInRow", k.getInt("max-visits-in-a-row", 0));
        BotPlan.Eff eff = plan();
        ka.put("mode", BotPlan.mode(k.getString("mode", "visit")) == null ? "visit" : BotPlan.mode(k.getString("mode", "visit")));
        ka.put("stayMinutes", Math.max(1, k.getLong("stay-minutes-after-last-activity", 1)));
        ka.put("holdMax", Math.max(1, k.getLong("hold-max-minutes", 360)));
        List<Object> wl = new ArrayList<>();
        for (Map<?, ?> w : k.getMapList("windows")) {
            Map<String, Object> o = new LinkedHashMap<>();
            for (String key : new String[]{"days", "from", "to", "mode", "minutes"}) o.put(key, w.get(key));
            wl.add(o);
        }
        ka.put("windows", wl);
        Map<String, Object> ef = new LinkedHashMap<>();
        ef.put("mode", eff.mode());
        ef.put("minutes", eff.minutes());
        ef.put("window", eff.window());                          // index into "windows", -1 = the default mode applies
        ka.put("effective", ef);
        boolean holding = holdHandle != null;
        ka.put("holding", holding);
        ka.put("inGame", holding && holdInGame);
        ka.put("holdingSince", holding ? holdSince : 0);
        ka.put("holdBlockedSeconds", Math.max(0, (holdBlockedUntil - now) / 1000));
        ka.put("running", botRunning.get());
        ka.put("lastVisit", lastVisit);
        ka.put("lastResult", lastVisitText);
        long left = keepEnabled() && realPlayers() == 0 && !eff.mode().equals("off") && !holding
                ? Math.max(0, Math.max(lastActivity + eff.minutes() * 60_000L, eff.mode().equals("stay") ? holdBlockedUntil : 0) - now) / 1000 : -1;
        ka.put("nextInSeconds", left);
        ConfigurationSection f = cfg("freeze-time");
        Map<String, Object> fr = new LinkedHashMap<>();
        fr.put("enabled", freezeEnabled());
        fr.put("active", frozen);
        fr.put("weather", f.getBoolean("freeze-weather", true));
        fr.put("worlds", f.getStringList("worlds"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("keepalive", ka);
        out.put("freeze", fr);
        List<Object> list = new ArrayList<>();
        ZoneId z = zone();
        for (Schedule s : schedules()) list.add(s.toMap(z, now));
        out.put("schedules", list);
        out.put("players", realPlayers());
        out.put("timezone", z.getId());
        out.put("serverTime", java.time.ZonedDateTime.now(z).toString());
        return out;
    }

    public static String describe(Collection<String> names) { return String.join(", ", names); }

    @SuppressWarnings("unused")
    private static String lower(String s) { return s == null ? "" : s.toLowerCase(Locale.ROOT); }
}
