package com.sigmahost.sigmarcon.automation;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** /sigma keepalive|freeze|schedule ... */
public final class AutomationCommand implements CommandExecutor, TabCompleter {

    private final AutomationManager auto;

    public AutomationCommand(AutomationManager auto) { this.auto = auto; }

    @Override
    public boolean onCommand(CommandSender who, Command cmd, String label, String[] a) {
        if (!who.hasPermission("sigmarcon.admin")) { who.sendMessage("§cYou do not have permission."); return true; }
        if (a.length == 0) { help(who); return true; }
        switch (a[0].toLowerCase(Locale.ROOT)) {
            case "keepalive", "keep" -> keepalive(who, a);
            case "freeze" -> freeze(who, a);
            case "schedule", "sched" -> schedule(who, a);
            default -> help(who);
        }
        return true;
    }

    private void help(CommandSender w) {
        w.sendMessage("§6/sigma keepalive §7on|off|now|status|set <minutes>|address <host[:port]>|mode <visit|stay|off>");
        w.sendMessage("§6/sigma freeze §7on|off|status");
        w.sendMessage("§6/sigma schedule §7list | add every <10s|5m|1h> <command> | add daily <HH:mm> <command>");
        w.sendMessage("§6/sigma schedule §7run|remove|enable|disable <id>");
    }

    @SuppressWarnings("unchecked")
    private void keepalive(CommandSender w, String[] a) {
        String sub = a.length > 1 ? a[1].toLowerCase(Locale.ROOT) : "status";
        switch (sub) {
            case "on" -> {
                String e = auto.configureKeepAwake(true, null, null, null, null, null, null);
                w.sendMessage(e == null ? "§aKeep-awake bot enabled." : "§c" + e);
            }
            case "off" -> { auto.configureKeepAwake(false, null, null, null, null, null, null); w.sendMessage("§eKeep-awake bot disabled."); }
            case "set" -> {
                if (a.length < 3) { w.sendMessage("§c/sigma keepalive set <minutes>"); return; }
                try {
                    String e = auto.configureKeepAwake(null, null, null, Integer.parseInt(a[2]), null, null, null);
                    w.sendMessage(e == null ? "§aThe bot will join after " + a[2] + " min without players." : "§c" + e);
                } catch (NumberFormatException ex) { w.sendMessage("§cMinutes must be a number."); }
            }
            case "mode" -> {
                if (a.length < 3) { w.sendMessage("§c/sigma keepalive mode <visit|stay|off>  §7(time windows are edited in the dashboard or automation.yml)"); return; }
                String e = auto.configurePlan(a[2], null, null, null);
                w.sendMessage(e == null ? "§aDefault mode: " + a[2].toLowerCase(Locale.ROOT) + " §7(visit = short visits, stay = stays until a player joins, off = nothing)" : "§c" + e);
            }
            case "address" -> {
                if (a.length < 3) { w.sendMessage("§c/sigma keepalive address <host[:port]>"); return; }
                String host = a[2];
                Integer port = null;
                int i = host.lastIndexOf(':');
                if (i > 0 && host.indexOf(':') == i) {
                    try { port = Integer.parseInt(host.substring(i + 1)); host = host.substring(0, i); }
                    catch (NumberFormatException ex) { w.sendMessage("§cBad port."); return; }
                }
                String e = auto.configureKeepAwake(null, host, port, null, null, null, null);
                w.sendMessage(e == null ? "§aAddress saved." : "§c" + e);
            }
            case "now" -> {
                boolean started = auto.runVisit(r -> w.sendMessage(r.ok() ? "§aBot reached stage '" + r.stage + "' in " + r.millis + " ms."
                        : "§cBot failed at '" + r.stage + "': " + (r.error != null ? r.error : r.reply)));
                w.sendMessage(started ? "§7Sending the bot..." : "§eThe bot is already on its way (or the address is not set).");
            }
            default -> {
                Map<String, Object> st = (Map<String, Object>) auto.status().get("keepalive");
                w.sendMessage("§6Keep-awake: §f" + (Boolean.TRUE.equals(st.get("enabled")) ? "ON" : "OFF")
                        + " §7addr=" + st.get("host") + ":" + st.get("port") + " after=" + st.get("minutes") + "min stay=" + st.get("stay") + "s");
                Map<String, Object> ef = (Map<String, Object>) st.get("effective");
                w.sendMessage("§7now: §f" + ef.get("mode") + " §7(" + (Integer.valueOf(-1).equals(ef.get("window")) ? "default" : "time window " + (((Number) ef.get("window")).intValue() + 1))
                        + ")" + (Boolean.TRUE.equals(st.get("holding")) ? " §a· the bot is staying in the game" : ""));
                w.sendMessage("§7next: " + st.get("nextInSeconds") + "s, last: " + st.get("lastResult"));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private void freeze(CommandSender w, String[] a) {
        String sub = a.length > 1 ? a[1].toLowerCase(Locale.ROOT) : "status";
        switch (sub) {
            case "on" -> { auto.configureFreeze(true, null, null); w.sendMessage("§aTime freezes whenever nobody is online."); }
            case "off" -> { auto.configureFreeze(false, null, null); w.sendMessage("§eFreeze-time disabled."); }
            default -> {
                Map<String, Object> st = (Map<String, Object>) auto.status().get("freeze");
                w.sendMessage("§6Freeze-time: §f" + (Boolean.TRUE.equals(st.get("enabled")) ? "ON" : "OFF")
                        + " §7(frozen right now: " + st.get("active") + ")");
            }
        }
    }

    private void schedule(CommandSender w, String[] a) {
        String sub = a.length > 1 ? a[1].toLowerCase(Locale.ROOT) : "list";
        switch (sub) {
            case "list" -> {
                List<Schedule> l = auto.schedules();
                if (l.isEmpty()) { w.sendMessage("§7No schedules yet."); return; }
                for (Schedule s : l) w.sendMessage("§6" + s.id + " §f" + s.type + " §7" + (s.enabled ? "on" : "off")
                        + " §f" + String.join(" ; ", s.commands));
            }
            case "add" -> {
                if (a.length < 5) { w.sendMessage("§c/sigma schedule add every <5m> <command>  or  add daily <HH:mm> <command>"); return; }
                Schedule s = new Schedule();
                String kind = a[2].toLowerCase(Locale.ROOT);
                if (kind.equals("every")) {
                    s.type = "interval";
                    s.everySeconds = Schedule.parseDuration(a[3]);
                    if (s.everySeconds <= 0) { w.sendMessage("§cUse 10s, 5m, 2h or 1d."); return; }
                } else if (kind.equals("daily")) {
                    s.type = "daily";
                    s.at = a[3];
                } else { w.sendMessage("§cUse 'every' or 'daily'."); return; }
                s.commands.add(String.join(" ", Arrays.copyOfRange(a, 4, a.length)));
                s.name = s.commands.get(0);
                String e = auto.upsert(s);
                w.sendMessage(e == null ? "§aAdded schedule §6" + s.id : "§c" + e);
            }
            case "remove", "run", "enable", "disable" -> {
                if (a.length < 3) { w.sendMessage("§cGive the schedule id."); return; }
                Schedule s = auto.find(a[2]);
                if (s == null) { w.sendMessage("§cNo schedule with that id."); return; }
                switch (sub) {
                    case "remove" -> { auto.remove(s.id); w.sendMessage("§eRemoved."); }
                    case "run" -> { auto.execute(s); w.sendMessage("§aRan it."); }
                    default -> { s.enabled = sub.equals("enable"); auto.saveSchedules(); w.sendMessage("§aDone."); }
                }
            }
            default -> help(w);
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String l, String[] a) {
        List<String> out = new ArrayList<>();
        if (a.length == 1) out.addAll(List.of("keepalive", "freeze", "schedule"));
        else if (a.length == 2) {
            switch (a[0].toLowerCase(Locale.ROOT)) {
                case "keepalive" -> out.addAll(List.of("on", "off", "now", "status", "set", "address", "mode"));
                case "freeze" -> out.addAll(List.of("on", "off", "status"));
                case "schedule" -> out.addAll(List.of("list", "add", "run", "remove", "enable", "disable"));
                default -> { }
            }
        } else if (a.length == 3 && a[0].equalsIgnoreCase("keepalive") && a[1].equalsIgnoreCase("mode")) {
            out.addAll(List.of("visit", "stay", "off"));
        } else if (a.length == 3 && a[0].equalsIgnoreCase("schedule")) {
            if (a[1].equalsIgnoreCase("add")) out.addAll(List.of("every", "daily"));
            else for (Schedule x : auto.schedules()) out.add(x.id);
        }
        String p = a[a.length - 1].toLowerCase(Locale.ROOT);
        out.removeIf(x -> !x.toLowerCase(Locale.ROOT).startsWith(p));
        return out;
    }
}
