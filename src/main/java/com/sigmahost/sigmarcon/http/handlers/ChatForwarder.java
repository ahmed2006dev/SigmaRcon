package com.sigmahost.sigmarcon.http.handlers;

import com.sigmahost.sigmarcon.util.JsonUtil;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerChatEvent;

import java.util.Map;
import java.util.UUID;

/**
 * Pushes player chat into the SSE stream as a structured event so the
 * dashboard can render it like a real chat box:
 *   data: {"type":"chat","player":"Steve","uid":"...","message":"hi","world":"world"}
 *
 * MONITOR + ignoreCancelled so we only forward messages that actually made
 * it through every other chat plugin. AsyncPlayerChatEvent is off the main
 * thread but only reads player data and fans out to streams — safe.
 */
public final class ChatForwarder implements Listener {

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerChat(AsyncPlayerChatEvent event) {
        String name = event.getPlayer().getName();
        UUID uid = event.getPlayer().getUniqueId();
        String world = event.getPlayer().getWorld().getName();
        String message = event.getMessage();

        String json = JsonUtil.toJson(Map.of(
                "type", "chat",
                "player", name,
                "uid", String.valueOf(uid),
                "message", message,
                "world", world
        ));
        ConsoleBroadcaster.broadcast(json);
    }
}