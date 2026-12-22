package com.sigmahost.sigmarcon.automation;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One scheduled job: runs console commands on an interval, daily at a time, once, or at server start. */
public final class Schedule {

    public static final int MAX_COMMANDS = 20;

    public String id;
    public String name = "";
    /** interval | daily | once | startup */
    public String type = "interval";
    public long everySeconds = 3600;
    /** daily: "HH:mm" in the server's time zone */
    public String at = "";
    /** once: "yyyy-MM-ddTHH:mm" in the server's time zone */
    public String date = "";
    public List<String> commands = new ArrayList<>();
    /** always | empty (only with no players online) | players (only while someone is online) */
    public String condition = "always";
    public boolean enabled = true;
    public long lastRun;
    public long runs;
    /** when the job started counting (set by the manager); interval jobs count from here until the first run */
    public long baseline;

    public Map<String, Object> toMap(ZoneId zone, long now) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("type", type);
        m.put("every", everySeconds);
        m.put("at", at);
        m.put("date", date);
        m.put("commands", commands);
        m.put("condition", condition);
        m.put("enabled", enabled);
        m.put("lastRun", lastRun);
        m.put("runs", runs);
        long next = nextRun(zone, now);
        m.put("nextRun", next);
        return m;
    }

    /** Epoch millis of the next planned run, or 0 when it will not run again (disabled / finished one-off / startup). */
    public long nextRun(ZoneId zone, long now) {
        if (!enabled) return 0;
        switch (type) {
            case "interval":
                return (lastRun > 0 ? lastRun : (baseline > 0 ? baseline : now)) + Math.max(5, everySeconds) * 1000L;
            case "daily": {
                LocalTime t = parseTime(at);
                if (t == null) return 0;
                ZonedDateTime today = ZonedDateTime.of(LocalDate.now(zone), t, zone);
                long todayMs = today.toInstant().toEpochMilli();
                return (todayMs > lastRun && todayMs > now - 60_000) ? todayMs : today.plusDays(1).toInstant().toEpochMilli();
            }
            case "once": {
                if (runs > 0) return 0;
                Long ms = parseDateTime(date, zone);
                return ms == null ? 0 : ms;
            }
            default:
                return 0;
        }
    }

    /** True when this job should fire right now. {@code onlinePlayers} excludes the keep-awake bot. */
    public boolean due(ZoneId zone, long now, int onlinePlayers) {
        if (!enabled || commands.isEmpty()) return false;
        if (condition.equals("empty") && onlinePlayers > 0) return false;
        if (condition.equals("players") && onlinePlayers == 0) return false;
        switch (type) {
            case "interval":
                return now >= nextRun(zone, now) && nextRun(zone, now) > 0;
            case "daily": {
                LocalTime t = parseTime(at);
                if (t == null) return false;
                long todayMs = ZonedDateTime.of(LocalDate.now(zone), t, zone).toInstant().toEpochMilli();
                // fire within 10 minutes after the planned minute, once per day
                return now >= todayMs && now < todayMs + 600_000 && lastRun < todayMs;
            }
            case "once": {
                Long ms = parseDateTime(date, zone);
                return ms != null && runs == 0 && now >= ms && now < ms + 3_600_000L;
            }
            default:
                return false;       // "startup" is fired by the manager once the server is up
        }
    }

    public static LocalTime parseTime(String s) {
        try {
            if (s == null) return null;
            String[] p = s.trim().split(":");
            if (p.length != 2) return null;
            return LocalTime.of(Integer.parseInt(p[0]), Integer.parseInt(p[1]));
        } catch (RuntimeException e) {
            return null;
        }
    }

    public static Long parseDateTime(String s, ZoneId zone) {
        try {
            if (s == null || s.isBlank()) return null;
            return LocalDateTime.parse(s.trim().replace(' ', 'T')).atZone(zone).toInstant().toEpochMilli();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** "10s" "5m" "2h" "1d" (or a bare number of seconds) -> seconds; -1 when invalid. */
    public static long parseDuration(String s) {
        if (s == null) return -1;
        String t = s.trim().toLowerCase();
        if (t.isEmpty()) return -1;
        try {
            char u = t.charAt(t.length() - 1);
            if (Character.isDigit(u)) return Long.parseLong(t);
            long n = Long.parseLong(t.substring(0, t.length() - 1));
            return switch (u) {
                case 's' -> n;
                case 'm' -> n * 60;
                case 'h' -> n * 3600;
                case 'd' -> n * 86400;
                default -> -1;
            };
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** Validates the fields; returns an error text or null when the job is fine. */
    public String validate(ZoneId zone) {
        if (!(type.equals("interval") || type.equals("daily") || type.equals("once") || type.equals("startup"))) return "unknown type: " + type;
        if (!(condition.equals("always") || condition.equals("empty") || condition.equals("players"))) return "unknown condition: " + condition;
        if (commands.isEmpty()) return "add at least one command";
        if (commands.size() > MAX_COMMANDS) return "at most " + MAX_COMMANDS + " commands per job";
        if (type.equals("interval") && everySeconds < 10) return "an interval needs at least 10 seconds";
        if (type.equals("daily") && parseTime(at) == null) return "daily jobs need a time like 04:30";
        if (type.equals("once") && parseDateTime(date, zone) == null) return "one-off jobs need a date like 2026-12-31T23:59";
        return null;
    }
}
