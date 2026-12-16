package dev.xcrafttm.ddlumen.light;

import com.dreamdisplays.api.Display;
import com.dreamdisplays.api.DreamDisplays;
import com.dreamdisplays.api.display.model.DisplayInfo;
import com.dreamdisplays.api.display.model.property.DisplayBounds;
import com.dreamdisplays.api.display.model.property.DisplayState;
import dev.xcrafttm.ddlumen.LumenConfig;
import dev.xcrafttm.ddlumen.capture.FrameCapture;
import dev.xcrafttm.ddlumen.compat.LdlCompat;
import dev.xcrafttm.ddlumen.render.PostShaderLight;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.lang.ref.WeakReference;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Keeps a {@link ScreenLight} for every Dream Displays display near the camera. */
public final class ScreenLights {
    private static final Map<UUID, ScreenLight> LIGHTS = new ConcurrentHashMap<>();
    /** What a display shows: nothing, its video, or Dream Displays' loading screen. */
    public enum Mode { OFF, VIDEO, LOADING }

    private static final Map<UUID, Mode> MODE = new ConcurrentHashMap<>();
    private static final Map<UUID, String> STATE = new ConcurrentHashMap<>();
    private static final Map<UUID, Float> BRIGHTNESS = new ConcurrentHashMap<>();
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ddlumen-surfaces");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });
    private static long lastFrameNs;
    private static boolean hasLastFrame;
    private static WeakReference<ClientLevel> lastLevel = new WeakReference<>(null);
    /** Incremented whenever displays are added, removed, or cleared so EntityLight detects new displays immediately. */
    private static int topologyVersion;

    private ScreenLights() {
    }

    public static Collection<ScreenLight> all() {
        return LIGHTS.values();
    }

    static int topologyVersion() {
        return topologyVersion;
    }

    /** Client tick: follows the displays and starts surface rebuilds. */
    public static void tick(Minecraft mc) {
        LumenConfig.saveIfDirty();
        EntityLight.tick();
        ClientLevel level = mc.level;
        if (level != lastLevel.get()) {
            clear();
            lastLevel = new WeakReference<>(level);
        }
        LumenConfig cfg = LumenConfig.get();
        if (level == null || !cfg.enabled || !DreamDisplays.isAvailable()) {
            if (!LIGHTS.isEmpty()) clear();
            return;
        }
        var displays = DreamDisplays.getDisplays();
        //#if MC >= 26.2
        Vec3 camera = mc.gameRenderer.mainCamera().position();
        //#elif MC >= 1.21.11
        Vec3 camera = mc.gameRenderer.getMainCamera().position();
        //#else
        Vec3 camera = mc.gameRenderer.getMainCamera().getPosition();
        //#endif
        double reach = cfg.maxDistance + cfg.range;
        Set<UUID> seen = null;
        for (Display display : displays) {
            DisplayInfo info = display.getInfo();
            if (info == null) continue;
            DisplayBounds b = info.getBounds();
            if (b == null || b.getWidth() <= 0 || b.getHeight() <= 0 || b.getFacing() == null) continue;
            UUID id = display.getId().getUuid();
            ScreenGeometry geometry = ScreenGeometry.of((int) Math.floor(b.getX()), (int) Math.floor(b.getY()),
                    (int) Math.floor(b.getZ()), b.getWidth(), b.getHeight(), b.getFacing());
            double dx = geometry.cx() - camera.x, dy = geometry.cy() - camera.y, dz = geometry.cz() - camera.z;
            if (dx * dx + dy * dy + dz * dz > reach * reach) continue;
            if (seen == null) seen = new HashSet<>();
            seen.add(id);
            ScreenLight light = LIGHTS.get(id);
            if (light == null) {
                light = new ScreenLight(id);
                LIGHTS.put(id, light);
                topologyVersion++;
            }
            light.setGeometry(geometry);
            DisplayState state = info.getState();
            MODE.put(id, state instanceof DisplayState.Playing || state instanceof DisplayState.Paused
                    || state instanceof DisplayState.Buffering ? Mode.VIDEO
                    : state instanceof DisplayState.Preparing ? Mode.LOADING : Mode.OFF);
            STATE.put(id, state.getClass().getSimpleName());
            BRIGHTNESS.put(id, info.getSettings().getBrightness());
            light.maybeRebuild(level, WORKER);
            LdlCompat.update(light);
        }
        Set<UUID> seenFinal = seen;
        boolean removedAny = !LIGHTS.isEmpty() && LIGHTS.entrySet().removeIf(e -> {
            if (seenFinal != null && seenFinal.contains(e.getKey())) return false;
            remove(e.getValue());
            return true;
        });
        if (removedAny) topologyVersion++;
    }

    /** Render thread, once per frame before drawing: moves every light toward its video's colors. */
    public static void frame() {
        EntityLight.nextFrame();
        long now = System.nanoTime();
        float dt = !hasLastFrame ? 0.016f : Math.max(0f, Math.min(0.25f, (now - lastFrameNs) / 1e9f));
        lastFrameNs = now;
        hasLastFrame = true;
        LumenConfig cfg = LumenConfig.get();
        for (ScreenLight light : LIGHTS.values()) {
            float strength = cfg.displayLight(light.id);
            Mode mode = MODE.getOrDefault(light.id, Mode.OFF);
            // Dream Displays can stay "Preparing" while the video already plays (rejoining a world with a playing
            // video): frames that keep arriving mean it plays
            if (mode == Mode.LOADING && FrameCapture.receiving(light.id, now)) mode = Mode.VIDEO;
            // another mod's picture on the display (a Beam cast), also on a display without a video
            if (FrameCapture.external(light.id, now)) mode = Mode.VIDEO;
            light.setTarget(strength > 0 ? mode : Mode.OFF,
                    BRIGHTNESS.getOrDefault(light.id, 1f) * strength, cfg.colorSaturation * cfg.displayColor(light.id), now);
            light.smooth(dt);
        }
    }

    /** Dream Displays' state of the display (for /ddlumen status). */
    public static String stateOf(UUID id) {
        return STATE.getOrDefault(id, "-");
    }

    public static void onBlockChanged(BlockPos pos, BlockState oldState, BlockState newState) {
        if (LIGHTS.isEmpty()) return;
        // skip pure state flips on the same block that change neither render shape nor opacity (e.g. redstone power,
        // leaf distance, liquid level, lit/unlit lamps, note blocks, daylight detectors)
        if (oldState.getBlock() == newState.getBlock()) {
            boolean oldModel = !oldState.isAir() && oldState.getRenderShape() == RenderShape.MODEL;
            boolean newModel = !newState.isAir() && newState.getRenderShape() == RenderShape.MODEL;
            if (!oldModel && !newModel && SurfaceBuilder.solid(oldState) == SurfaceBuilder.solid(newState)) return;
            if (oldModel && newModel && SurfaceBuilder.solid(oldState) == SurfaceBuilder.solid(newState)
                    && SurfaceBuilder.solid(oldState)) {
                // both states are full opaque cubes of the same block (e.g. furnace/redstone lamp/sculk catalyst)
                return;
            }
        }
        for (ScreenLight light : LIGHTS.values()) {
            if (light.affectsLighting(pos)) light.markDirty();
        }
    }

    public static void onChunkChanged(int chunkX, int chunkZ) {
        if (LIGHTS.isEmpty()) return;
        for (ScreenLight light : LIGHTS.values()) {
            if (light.intersectsChunk(chunkX, chunkZ)) light.markDirty();
        }
    }

    /** Rebuilds everything (settings or resource packs changed). */
    public static void reset() {
        clear();
    }

    public static void clear() {
        EntityLight.clear();
        PostShaderLight.reset();
        LIGHTS.values().forEach(ScreenLights::remove);
        LIGHTS.clear();
        MODE.clear();
        STATE.clear();
        BRIGHTNESS.clear();
        FrameCapture.clear();
        hasLastFrame = false;
        topologyVersion++;
    }

    private static void remove(ScreenLight light) {
        light.cancel();
        LdlCompat.remove(light);
        MODE.remove(light.id);
        STATE.remove(light.id);
        BRIGHTNESS.remove(light.id);
        FrameCapture.forget(light.id);
    }
}
