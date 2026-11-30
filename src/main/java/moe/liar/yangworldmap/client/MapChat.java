package moe.liar.yangworldmap.client;

import com.mojang.brigadier.arguments.StringArgumentType;
import moe.liar.yangworldmap.client.ui.MapUi;
import moe.liar.yangworldmap.core.Coordinates;
import moe.liar.yangworldmap.core.Waypoint;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.ChatFormatting;
import net.neoforged.neoforge.client.event.ClientChatReceivedEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;

/** Chat is only annotated. Sharing always opens the player's own chat input. */
public final class MapChat {
    private static final java.util.regex.Pattern X_LABEL = java.util.regex.Pattern.compile("(?i)\\bx\\s*[:=]");
    private static final Map<String,Waypoint> PREVIEWS = new LinkedHashMap<>();
    private MapChat() {}
    public static void registerCommands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("ywm")
            .executes(c -> { MapUi.openMap(); return 1; })
            .then(Commands.literal("preview").then(Commands.argument("coordinates",StringArgumentType.greedyString()).executes(c -> {
                String text = StringArgumentType.getString(c,"coordinates");
                Waypoint point = PREVIEWS.get(text);
                if (point == null) point = parse(text, Component.translatable("yangworldmap.client.chat_waypoint").getString());
                if (point == null) { MapClient.get().notify("yangworldmap.ui.invalid_coordinates","x:120 y:64 z:-350","warning"); return 0; }
                MapUi.preview(point); return 1;
            })))
            .then(Commands.literal("waypoints").executes(c -> { MapUi.openWaypoints(); return 1; }))
            .then(Commands.literal("settings").executes(c -> { MapUi.openSettings(); return 1; }))
            .then(Commands.literal("profiles").executes(c -> { MapUi.openProfiles(); return 1; })));
    }
    public static void received(ClientChatReceivedEvent event) {
        MapClient map = MapClient.get();
        String text = event.getMessage().getString();
        if (text.length() > 4096) return;
        boolean shared = text.contains("[YWM]");
        if (shared && !map.enabled("waypoint.sharing")) return;
        if (!shared && !map.enabled("waypoint.recognizeCoordinates")) return;
        String name = shared ? text.substring(text.indexOf("[YWM]")+5).strip() : senderName(event);
        var label=X_LABEL.matcher(name);
        int start = label.find() ? label.start() : -1;
        if (shared && start >= 0) name = name.substring(0,start).strip();
        String cappedName = name.length() > 80 ? name.substring(0,80) : name;
        Waypoint point = parse(text,cappedName);
        if (point == null) return;
        if (!shared) {
            String full = cappedName+" · "+Math.round(point.x)+(point.y==null?"":" "+Math.round(point.y))+" "+Math.round(point.z);
            point.name = full.length() > 80 ? full.substring(0,80) : full;
        }
        String token = UUID.randomUUID().toString();
        PREVIEWS.put(token,point); while (PREVIEWS.size() > 128) PREVIEWS.remove(PREVIEWS.keySet().iterator().next());
        event.setMessage(event.getMessage().copy().append(Component.translatable(shared ? "yangworldmap.chat.preview" : "yangworldmap.chat.mark")
            .withStyle(style -> style.withColor(ChatFormatting.AQUA).withClickEvent(new ClickEvent.RunCommand("/ywm preview " + token)))));
    }
    private static Waypoint parse(String text, String name) {
        var result = Coordinates.parseChat(text); if (result.isEmpty()) return null;
        var pos = result.get();
        if (Math.abs(pos.x()) > 30_000_000 || Math.abs(pos.z()) > 30_000_000 || pos.y() != null && Math.abs(pos.y()) > 2048) return null;
        Waypoint point = MapClient.get().newWaypoint(pos.x(),pos.y(),pos.z(),pos.dimension() == null ? MapClient.get().dimension() : pos.dimension(),pos.y() == null ? "unknown" : "manual");
        point.name = name == null || name.isBlank() ? Component.translatable("yangworldmap.client.chat_waypoint").getString() : name; return point;
    }
    private static String senderName(ClientChatReceivedEvent event) {
        if (event.getBoundChatType()!=null) return event.getBoundChatType().name().getString();
        var connection=net.minecraft.client.Minecraft.getInstance().getConnection();
        if (connection!=null) {
            var info=connection.getPlayerInfo(event.getSender());
            if(info!=null) return info.getProfile().name();
        }
        return Component.translatable("yangworldmap.ui.shared_location").getString();
    }
    public static void clearPreviews() { PREVIEWS.clear(); }
}
