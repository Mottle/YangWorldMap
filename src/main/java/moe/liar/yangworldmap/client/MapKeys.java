package moe.liar.yangworldmap.client;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.resources.Identifier;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import org.lwjgl.glfw.GLFW;

/** Every shortcut, including canvas-only actions, is remappable in vanilla controls. */
public final class MapKeys {
    private static final KeyMapping.Category GENERAL = new KeyMapping.Category(Identifier.fromNamespaceAndPath("yangworldmap", "general"));
    private static final KeyMapping.Category CANVAS = new KeyMapping.Category(Identifier.fromNamespaceAndPath("yangworldmap", "canvas"));
    private static final Map<String, KeyMapping> KEYS = new LinkedHashMap<>();
    public static final KeyMapping MAP = game("map", GLFW.GLFW_KEY_M);
    public static final KeyMapping CREATE = game("create", GLFW.GLFW_KEY_B);
    public static final KeyMapping MANAGER = game("manager", GLFW.GLFW_KEY_U);
    public static final KeyMapping ENLARGE = game("enlarge", GLFW.GLFW_KEY_Z);
    public static final KeyMapping RANGE_UP = game("range_up", GLFW.GLFW_KEY_RIGHT_BRACKET);
    public static final KeyMapping RANGE_DOWN = game("range_down", GLFW.GLFW_KEY_LEFT_BRACKET);
    public static final KeyMapping HIDE = game("hide", GLFW.GLFW_KEY_H);
    public static final KeyMapping MODE = game("mode", GLFW.GLFW_KEY_UNKNOWN);
    public static final KeyMapping PRESET = game("preset", GLFW.GLFW_KEY_UNKNOWN);
    public static final KeyMapping INSTANT = game("instant", GLFW.GLFW_KEY_N);
    public static final KeyMapping LAYOUT = game("layout", GLFW.GLFW_KEY_UNKNOWN);
    public static final KeyMapping NAMES = game("names", GLFW.GLFW_KEY_UNKNOWN);
    static {
        canvas("follow", GLFW.GLFW_KEY_F); canvas("help", GLFW.GLFW_KEY_H);
        canvas("jump", GLFW.GLFW_KEY_G); canvas("rotate_left", GLFW.GLFW_KEY_Q);
        canvas("rotate_right", GLFW.GLFW_KEY_E); canvas("layer_up", GLFW.GLFW_KEY_PAGE_UP);
        canvas("layer_down", GLFW.GLFW_KEY_PAGE_DOWN); canvas("zoom_in", GLFW.GLFW_KEY_EQUAL);
        canvas("zoom_out", GLFW.GLFW_KEY_MINUS); canvas("pan_left", GLFW.GLFW_KEY_LEFT);
        canvas("pan_right", GLFW.GLFW_KEY_RIGHT); canvas("pan_up", GLFW.GLFW_KEY_UP);
        canvas("pan_down", GLFW.GLFW_KEY_DOWN);
    }
    private static KeyMapping game(String name, int code) {
        KeyMapping key = new KeyMapping("key.yangworldmap." + name, KeyConflictContext.IN_GAME, InputConstants.Type.KEYSYM, code, GENERAL);
        KEYS.put(name, key); return key;
    }
    private static void canvas(String name, int code) {
        KEYS.put(name, new KeyMapping("key.yangworldmap." + name, KeyConflictContext.GUI, InputConstants.Type.KEYSYM, code, CANVAS));
    }
    public static void register(RegisterKeyMappingsEvent event) {
        event.registerCategory(GENERAL); event.registerCategory(CANVAS);
        KEYS.values().forEach(event::register);
    }
    public static boolean matches(String action, KeyEvent event) {
        KeyMapping key = KEYS.get(action);
        return key != null && key.matches(event) && key.getKeyModifier().isActive(key.getKeyConflictContext());
    }
    /** Allows Control as the default chord when a canvas shortcut has no explicit modifier bound. */
    public static boolean matchesWithControl(String action, KeyEvent event) {
        KeyMapping key = KEYS.get(action);
        if (key == null || !key.matches(event)) return false;
        var mod = key.getKeyModifier();
        return mod == net.neoforged.neoforge.client.settings.KeyModifier.NONE
                ? event.hasControlDown()
                : mod.isActive(key.getKeyConflictContext());
    }
    public static KeyMapping get(String action) { return KEYS.get(action); }
    /** Checks physical key state so held actions (e.g. show names) also work while a GUI screen is open. */
    public static boolean isHeld(String action) {
        KeyMapping key = KEYS.get(action);
        var mc = net.minecraft.client.Minecraft.getInstance();
        if (key == null || key.isUnbound() || mc == null || !key.getKeyModifier().isActive(key.getKeyConflictContext())) return false;
        if (mc.getWindow() != null) {
            if (key.getKey().getType() == InputConstants.Type.KEYSYM) return InputConstants.isKeyDown(mc.getWindow(), key.getKey().getValue());
            if (key.getKey().getType() == InputConstants.Type.MOUSE) return GLFW.glfwGetMouseButton(mc.getWindow().handle(), key.getKey().getValue()) == GLFW.GLFW_PRESS;
        }
        return key.isDown();
    }
    private MapKeys() {}
}
