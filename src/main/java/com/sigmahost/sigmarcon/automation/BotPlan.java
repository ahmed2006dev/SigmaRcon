package com.sigmahost.sigmarcon.automation;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The keep-awake bot's timetable: which mode applies right now.
 *
 *   visit - the bot joins for a few seconds after N quiet minutes and leaves (the original behaviour)
 *   stay  - the bot joins after N quiet minutes and STAYS until a real player joins
 *   off   - the bot does nothing
 *
 * A window is {days, from, to, mode, minutes}. The first window that matches the current local time wins;
 * outside every window the default mode applies. A window whose "to" is earlier than its "from" runs past
 * midnight (22:00-06:00), and its days are the days it STARTS on. "from" == "to" means the whole day.
 *
 * Plain JDK only, so it can be tested without a server.
 */
public final class BotPlan {

    private BotPlan() { }

    public static final List<String> DAYS = List.of("mon", "tue", "wed", "thu", "fri", "sat", "sun");
    public static final int MAX_WINDOWS = 20;

    /** What applies now: the mode, how many quiet minutes before the bot comes, and which window (-1 = the default). */
    public record Eff(String mode, long minutes, int window) { }

    public static String mode(Object o) {
        String m = o == null ? "" : String.valueOf(o).trim().toLowerCase(Locale.ROOT);
        return m.equals("visit") || m.equals("stay") || m.equals("off") ? m : null;
    }

    /** "HH:MM" (24 h) to minutes since midnight, or -1 when it is not a time. */
    public static int parseTime(Object o) {
        if (o == null) return -1;
        String s = String.valueOf(o).trim();
        if (!s.matches("\\d{1,2}:\\d{2}")) return -1;
        int h = Integer.parseInt(s.substring(0, s.indexOf(':')));
        int m = Integer.parseInt(s.substring(s.indexOf(':') + 1));
        return h > 23 || m > 59 ? -1 : h * 60 + m;
    }

    public static String formatTime(int minutes) {
        return String.format("%02d:%02d", minutes / 60, minutes % 60);
    }

    private static int dayIndex(Object o) {
        if (o instanceof Number n) { int v = n.intValue(); return v >= 1 && v <= 7 ? v : -1; }
        String s = String.valueOf(o).trim().toLowerCase(Locale.ROOT);
        if (s.length() >= 3) s = s.substring(0, 3);
        int i = DAYS.indexOf(s);
        return i < 0 ? -1 : i + 1;       // ISO: Monday = 1
    }

    /**
     * Checks and normalises a list of windows from the API or the YAML. On a problem the returned list is null
     * and {@code err[0]} says what is wrong.
     */
    public static List<Map<String, Object>> clean(List<?> in, String[] err) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (in == null) return out;
        if (in.size() > MAX_WINDOWS) { err[0] = "at most " + MAX_WINDOWS + " time windows"; return null; }
        int n = 0;
        for (Object o : in) {
            n++;
            if (!(o instanceof Map<?, ?> w)) { err[0] = "window " + n + " is not an object"; return null; }
            Set<Integer> days = new LinkedHashSet<>();
            Object d = w.get("days");
            if (d instanceof List<?> dl) {
                for (Object x : dl) {
                    int i = dayIndex(x);
                    if (i < 0) { err[0] = "window " + n + ": unknown day '" + x + "' (use mon..sun)"; return null; }
                    days.add(i);
                }
            } else if (d != null && !String.valueOf(d).isBlank()) {
                err[0] = "window " + n + ": days must be a list"; return null;
            }
            if (days.isEmpty()) for (int i = 1; i <= 7; i++) days.add(i);          // no days given = every day
            int from = parseTime(w.get("from")), to = parseTime(w.get("to"));
            if (from < 0 || to < 0) { err[0] = "window " + n + ": from and to must look like 08:30"; return null; }
            String mode = mode(w.get("mode"));
            if (mode == null) { err[0] = "window " + n + ": mode must be visit, stay or off"; return null; }
            long minutes = 0;
            Object mo = w.get("minutes");
            if (mo != null && !String.valueOf(mo).isBlank()) {
                try { minutes = (long) Double.parseDouble(String.valueOf(mo)); }
                catch (NumberFormatException e) { err[0] = "window " + n + ": minutes must be a number"; return null; }
                if (minutes < 0 || minutes > 1440) { err[0] = "window " + n + ": minutes must be 1-1440"; return null; }
            }
            List<String> names = new ArrayList<>();
            for (int i = 1; i <= 7; i++) if (days.contains(i)) names.add(DAYS.get(i - 1));
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("days", names);
            c.put("from", formatTime(from));
            c.put("to", formatTime(to));
            c.put("mode", mode);
            c.put("minutes", (int) minutes);                                       // 0 = use the normal number for that mode
            out.add(c);
        }
        return out;
    }

    /** The mode that applies at {@code now} (in the server's chosen time zone). */
    public static Eff effective(List<? extends Map<?, ?>> windows, String defaultMode, long visitMinutes, long stayMinutes, ZonedDateTime now) {
        int minuteOfDay = now.getHour() * 60 + now.getMinute();
        int dow = now.getDayOfWeek().getValue();
        int prev = dow == 1 ? 7 : dow - 1;
        if (windows != null) {
            for (int i = 0; i < windows.size(); i++) {
                Map<?, ?> w = windows.get(i);
                String mode = mode(w.get("mode"));
                int from = parseTime(w.get("from")), to = parseTime(w.get("to"));
                if (mode == null || from < 0 || to < 0) continue;                  // a broken window is skipped, never fatal
                Set<Integer> days = new LinkedHashSet<>();
                if (w.get("days") instanceof List<?> dl) for (Object x : dl) { int k = dayIndex(x); if (k > 0) days.add(k); }
                if (days.isEmpty()) for (int k = 1; k <= 7; k++) days.add(k);
                boolean hit;
                if (from == to) hit = days.contains(dow);
                else if (from < to) hit = days.contains(dow) && minuteOfDay >= from && minuteOfDay < to;
                else hit = (days.contains(dow) && minuteOfDay >= from) || (days.contains(prev) && minuteOfDay < to);
                if (hit) {
                    long own = 0;
                    try { own = (long) Double.parseDouble(String.valueOf(w.get("minutes"))); } catch (RuntimeException ignored) { }
                    return new Eff(mode, own > 0 ? own : (mode.equals("stay") ? stayMinutes : visitMinutes), i);
                }
            }
        }
        String m = mode(defaultMode);
        if (m == null) m = "visit";
        return new Eff(m, m.equals("stay") ? stayMinutes : visitMinutes, -1);
    }
}
