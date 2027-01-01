package moe.liar.yangworldmap.client;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.resources.Identifier;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.settings.KeyConflictContext;
import org.lwjgl.sdl.SDLMouse;

/** Every shortcut, including canvas-only actions, is remappable in vanilla controls. */
public final class MapKeys {
    private static final KeyMapping.Category GENERAL = new KeyMapping.Category(Identifier.fromNamespaceAndPath("yangworldmap", "general"));
    private static final KeyMapping.Category CANVAS = new KeyMapping.Category(Identifier.fromNamespaceAndPath("yangworldmap", "canvas"));
    private static final Map<String, KeyMapping> KEYS = new LinkedHashMap<>();
    public static final KeyMapping MAP = game("map", InputConstants.KEY_M);
    public static final KeyMapping CREATE = game("create", InputConstants.KEY_B);
    public static final KeyMapping MANAGER = game("manager", InputConstants.KEY_U);
    public static final KeyMapping ENLARGE = game("enlarge", InputConstants.KEY_Z);
    public static final KeyMapping RANGE_UP = game("range_up", InputConstants.KEY_RBRACKET);
    public static final KeyMapping RANGE_DOWN = game("range_down", InputConstants.KEY_LBRACKET);
    public static final KeyMapping HIDE = game("hide", InputConstants.KEY_H);
    public static final KeyMapping MODE = game("mode", InputConstants.UNKNOWN.getValue());
    public static final KeyMapping PRESET = game("preset", InputConstants.UNKNOWN.getValue());
    public static final KeyMapping INSTANT = game("instant", InputConstants.KEY_N);
    public static final KeyMapping LAYOUT = game("layout", InputConstants.UNKNOWN.getValue());
    public static final KeyMapping NAMES = game("names", InputConstants.UNKNOWN.getValue());
    static {
        canvas("follow", InputConstants.KEY_F); canvas("help", InputConstants.KEY_H);
        canvas("jump", InputConstants.KEY_G); canvas("rotate_left", InputConstants.KEY_Q);
        canvas("rotate_right", InputConstants.KEY_E); canvas("layer_up", InputConstants.KEY_PAGEUP);
        canvas("layer_down", InputConstants.KEY_PAGEDOWN); canvas("zoom_in", InputConstants.KEY_EQUALS);
        canvas("zoom_out", InputConstants.KEY_MINUS); canvas("pan_left", InputConstants.KEY_LEFT);
        canvas("pan_right", InputConstants.KEY_RIGHT); canvas("pan_up", InputConstants.KEY_UP);
        canvas("pan_down", InputConstants.KEY_DOWN);
    }
    private static KeyMapping game(String name, int code) {
        KeyMapping key = new KeyMapping("key.yangworldmap." + name, KeyConflictContext.IN_GAME, InputConstants.Type.KEYBOARD, code, GENERAL);
        KEYS.put(name, key); return key;
    }
    private static void canvas(String name, int code) {
        KEYS.put(name, new KeyMapping("key.yangworldmap." + name, KeyConflictContext.GUI, InputConstants.Type.KEYBOARD, code, CANVAS));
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
        var mc = Minecraft.getInstance();
        if (key == null || key.isUnbound() || mc == null || !mc.isWindowActive() || !key.getKeyModifier().isActive(key.getKeyConflictContext())) return false;
        if (mc.getWindow() != null) {
            if (key.getKey().getType() == InputConstants.Type.KEYBOARD) return InputConstants.isKeyDown(key.getKey().getValue());
            if (key.getKey().getType() == InputConstants.Type.MOUSE) {
                int button = key.getKey().getValue();
                return button >= InputConstants.MOUSE_BUTTON_LEFT && button <= InputConstants.MOUSE_BUTTON_8
                        && (SDLMouse.SDL_GetMouseState(null, null) & (1 << (button - 1))) != 0;
            }
        }
        return key.isDown();
    }
    /** Checks physical key state only while in-game with no GUI screen (such as chat or menus) open. */
    public static boolean isHeldInGame(String action) {
        var mc = Minecraft.getInstance();
        return mc != null && mc.gui != null && mc.gui.screen() == null && isHeld(action);
    }
    private MapKeys() {}
}
