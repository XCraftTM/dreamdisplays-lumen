package dev.xcrafttm.ddlumen.light;

import dev.xcrafttm.ddlumen.DdLumen;
import dev.xcrafttm.ddlumen.LumenConfig;
import dev.xcrafttm.ddlumen.capture.FrameCapture;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;

/** The light of one display: its picture's zone colors (smoothed) and the surfaces they reach. */
public final class ScreenLight {
    /** Trailing-edge debounce delay after block edits settle. */
    private static final long REBUILD_DELAY_NS = 250_000_000L;
    /** Maximum time to wait under continuous edits before still rebuilding. */
    private static final long MAX_DIRTY_WAIT_NS = 1_500_000_000L;
    /** Minimum spacing between finished surface builds for the same display. */
    private static final long POST_BUILD_COOLDOWN_NS = 500_000_000L;
    /** Rebuilds that take this long are logged. */
    private static final long SLOW_BUILD_MS = 250;

    public final UUID id;
    private ScreenGeometry geometry;
    private BlockPos regionMin, regionMax;
    private int zonesX, zonesY, range;
    private double[] zoneCenters = new double[0];
    private double[] zoneCorners = new double[0];
    private boolean warnedRangeClamp;

    /** Linear RGB per zone as shown now / as the video wants it. */
    private float[] radiance = new float[0];
    private float[] target = new float[0];
    /** Per-zone luminance for other threads (LambDynamicLights), replaced as a whole (null when dark). */
    private volatile float[] publishedLuminance;
    private boolean lit;

    private volatile LitSurface surface = LitSurface.EMPTY;
    private CompletableFuture<LitSurface.Built> building;
    private int buildGen;
    private int buildingGen;
    private boolean dirty;
    private boolean hasDirtyTime;
    private long firstDirtyNs;
    private long lastDirtyNs;
    private boolean hasBuiltOnce;
    private long lastBuildEndNs;

    /** LambDynamicLights' handle for this display, when it is installed. */
    private volatile Object dynamicLight;

    ScreenLight(UUID id) {
        this.id = id;
    }

    public ScreenGeometry geometry() {
        return geometry;
    }

    public LitSurface surface() {
        return surface;
    }

    public int zonesX() {
        return zonesX;
    }

    public int zonesY() {
        return zonesY;
    }

    public int effectiveRange() {
        return range;
    }

    public double[] zoneCenters() {
        return zoneCenters;
    }

    public double[] zoneCorners() {
        return zoneCorners;
    }

    public BlockPos regionMin() {
        return regionMin;
    }

    public BlockPos regionMax() {
        return regionMax;
    }

    /** Current zone light (linear RGB per zone, brightness applied). Render thread. */
    public float[] radiance() {
        return radiance;
    }

    /** Per-zone luminance safe to read from any thread, or null when dark. */
    public float[] publishedLuminance() {
        return publishedLuminance;
    }

    public boolean isLit() {
        return lit;
    }

    public Object dynamicLight() {
        return dynamicLight;
    }

    public void setDynamicLight(Object handle) {
        dynamicLight = handle;
        if (handle != null) publishLuminance();
    }

    /** Updates where the display is; a change rebuilds the surfaces. */
    void setGeometry(ScreenGeometry next) {
        LumenConfig cfg = LumenConfig.get();
        int effRange = SurfaceBuilder.effectiveRange(next, cfg.range);
        if (effRange < cfg.range && !warnedRangeClamp) {
            warnedRangeClamp = true;
            DdLumen.LOGGER.warn("Display {}: range {} exceeds max volume for {}x{} display, clamping to {}",
                    id, cfg.range, next.width(), next.height(), effRange);
        }
        boolean zonesChanged = cfg.zonesX != zonesX || cfg.zonesY != zonesY;
        if (next.equals(geometry) && !zonesChanged && effRange == range && regionMin != null) return;
        cancel();
        buildGen++;
        geometry = next;
        zonesX = cfg.zonesX;
        zonesY = cfg.zonesY;
        range = effRange;
        zoneCenters = next.zoneCenters(zonesX, zonesY);
        zoneCorners = next.zoneCorners(zonesX, zonesY);
        BlockPos[] region = next.region(effRange);
        regionMin = region[0];
        regionMax = region[1];
        if (zonesChanged) {
            radiance = new float[zonesX * zonesY * 3];
            target = new float[zonesX * zonesY * 3];
            publishedLuminance = null;
        }
        surface = LitSurface.EMPTY;
        hasBuiltOnce = false;
        markDirtyImmediate();
    }

    /** Marks dirty for immediate initial build (no trailing delay). */
    private void markDirtyImmediate() {
        long now = System.nanoTime();
        dirty = true;
        hasDirtyTime = true;
        firstDirtyNs = now - MAX_DIRTY_WAIT_NS;
        lastDirtyNs = now - REBUILD_DELAY_NS;
    }

    void markDirty() {
        long now = System.nanoTime();
        if (!dirty || !hasDirtyTime) {
            firstDirtyNs = now;
            hasDirtyTime = true;
        }
        lastDirtyNs = now;
        dirty = true;
    }

    boolean contains(BlockPos pos) {
        return regionMin != null
                && pos.getX() >= regionMin.getX() - 1 && pos.getX() <= regionMax.getX() + 1
                && pos.getY() >= regionMin.getY() - 1 && pos.getY() <= regionMax.getY() + 1
                && pos.getZ() >= regionMin.getZ() - 1 && pos.getZ() <= regionMax.getZ() + 1;
    }

    /** Tighter check for block updates: inside the lit sphere and not behind the display plane. */
    boolean affectsLighting(BlockPos pos) {
        if (!contains(pos) || geometry == null) return false;
        double x = pos.getX() + 0.5, y = pos.getY() + 0.5, z = pos.getZ() + 0.5;
        return geometry.signedDistance(x, y, z) >= -1.0
                && geometry.distanceToPicture(x, y, z) <= range + 1.5;
    }

    boolean intersectsChunk(int chunkX, int chunkZ) {
        return regionMin != null
                && (chunkX << 4) <= regionMax.getX() + 1 && (chunkX << 4) + 15 >= regionMin.getX() - 1
                && (chunkZ << 4) <= regionMax.getZ() + 1 && (chunkZ << 4) + 15 >= regionMin.getZ() - 1;
    }

    /**
     * Sets what the light should become: the latest frame times [brightness]; while the video loads (or no frame
     * arrived yet) the glow of Dream Displays' loading screen; otherwise dark.
     */
    void setTarget(ScreenLights.Mode mode, float brightness, float saturation, long nowNs) {
        FrameCapture.ZoneFrame frame = mode == ScreenLights.Mode.VIDEO ? FrameCapture.latest(id, nowNs) : null;
        if (frame != null && frame.zonesX() == zonesX && frame.zonesY() == zonesY) {
            float[] rgb = frame.rgb();
            for (int i = 0; i < target.length; i += 3) {
                // push each zone's color away from its own gray (luminance stays the same)
                float r = rgb[i], g = rgb[i + 1], b = rgb[i + 2];
                float y = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                target[i] = Math.max(0f, y + (r - y) * saturation) * brightness;
                target[i + 1] = Math.max(0f, y + (g - y) * saturation) * brightness;
                target[i + 2] = Math.max(0f, y + (b - y) * saturation) * brightness;
            }
        } else if (mode != ScreenLights.Mode.OFF && LumenConfig.get().loadingLight > 0) {
            loadingGlow(brightness * LumenConfig.get().loadingLight);
        } else {
            java.util.Arrays.fill(target, 0f);
        }
    }

    /**
     * Dream Displays' loading screen: a dim warm panel with a blue progress bar along the bottom. A little brighter
     * than the panel itself (linear light), so the room does not go dark while a video starts.
     */
    private void loadingGlow(float strength) {
        for (int j = 0; j < zonesY; j++) {
            boolean bottom = j == zonesY - 1;
            for (int i = 0; i < zonesX; i++) {
                int k = (j * zonesX + i) * 3;
                target[k] = (0.10f + (bottom ? 0.015f : 0f)) * strength;
                target[k + 1] = (0.075f + (bottom ? 0.04f : 0f)) * strength;
                target[k + 2] = (0.065f + (bottom ? 0.07f : 0f)) * strength;
            }
        }
    }

    /** Moves the shown light toward the target. */
    void smooth(float dtSeconds) {
        // quick to brighten (flashes come through), calmer to dim
        LumenConfig cfg = LumenConfig.get();
        float rise = follow(dtSeconds, cfg.riseMs), fall = follow(dtSeconds, cfg.smoothingMs);
        boolean any = false;
        for (int i = 0; i < radiance.length; i++) {
            radiance[i] += (target[i] - radiance[i]) * (target[i] > radiance[i] ? rise : fall);
            if (radiance[i] > 1e-4f) any = true;
        }
        lit = any;
        if (dynamicLight != null) publishLuminance();
    }

    private void publishLuminance() {
        if (!lit || radiance.length == 0) {
            publishedLuminance = null;
            return;
        }
        int zones = zonesX * zonesY;
        if (radiance.length != zones * 3) return;
        float[] lum = new float[zones];
        for (int z = 0; z < zones; z++) {
            lum[z] = 0.2126f * radiance[z * 3] + 0.7152f * radiance[z * 3 + 1] + 0.0722f * radiance[z * 3 + 2];
        }
        publishedLuminance = lum;
    }

    private static float follow(float dtSeconds, int ms) {
        return ms <= 0 ? 1f : (float) (1 - Math.exp(-dtSeconds * 1000.0 / ms));
    }

    /** Starts a rebuild of the lit surfaces when the region changed and settled. Client thread. */
    void maybeRebuild(ClientLevel level, Executor worker) {
        long now = System.nanoTime();
        if (building != null) {
            if (!building.isDone()) return;
            CompletableFuture<LitSurface.Built> done = building;
            int doneGen = buildingGen;
            building = null;
            if (!done.isCancelled() && doneGen == buildGen) {
                try {
                    LitSurface.Built built = done.join();
                    if (built != null) {
                        applyTints(built, level);
                        surface = built.surface();
                    }
                    hasBuiltOnce = true;
                    lastBuildEndNs = now;
                } catch (CompletionException e) {
                    DdLumen.LOGGER.error("Display {}: building lit surfaces failed", id, e.getCause());
                    hasBuiltOnce = true;
                    lastBuildEndNs = now;
                }
            }
        }
        if (!dirty || geometry == null || !hasDirtyTime) return;
        if (hasBuiltOnce && now - lastBuildEndNs < POST_BUILD_COOLDOWN_NS) return;
        boolean settled = now - lastDirtyNs >= REBUILD_DELAY_NS;
        boolean waitedLong = now - firstDirtyNs >= MAX_DIRTY_WAIT_NS;
        if (!settled && !waitedLong) return;

        dirty = false;
        hasDirtyTime = false;
        SurfaceBuilder.Snapshot snapshot = SurfaceBuilder.snapshot(level, regionMin, regionMax);
        if (snapshot == null) {
            surface = LitSurface.EMPTY;
            return;
        }
        LumenConfig cfg = LumenConfig.get();
        ScreenGeometry g = geometry;
        double[] centers = zoneCenters;
        double[] corners = zoneCorners;
        int zx = zonesX, zy = zonesY, r = range;
        boolean shadows = cfg.shadows;
        int maxFaces = cfg.maxFaces;
        Object models = ModelQuads.models();
        buildingGen = buildGen;
        building = CompletableFuture.supplyAsync(() -> {
            long start = System.nanoTime();
            LitSurface.Built built = SurfaceBuilder.build(snapshot, g, centers, corners, zx, zy, r, shadows, maxFaces, models);
            long ms = (System.nanoTime() - start) / 1_000_000;
            if (ms >= SLOW_BUILD_MS || Boolean.getBoolean("ddlumen.logBuilds")) {
                DdLumen.LOGGER.info("Display {}: light of {} faces built in {} ms", id, built.surface().quads, ms);
            }
            return built;
        }, worker);
    }

    void cancel() {
        if (building != null) building.cancel(false);
        building = null;
    }

    private static void applyTints(LitSurface.Built built, ClientLevel level) {
        if (!built.needsTints()) return;
        LitSurface s = built.surface();
        int[] tintIndex = built.tintIndex();
        long[] tintPos = built.tintPos();
        var tintState = built.tintState();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int q = 0; q < s.quads; q++) {
            int layer = tintIndex[q];
            if (layer >= 0 && tintState[q] != null) {
                pos.set(tintPos[q]);
                s.tints[q] = ModelQuads.tint(tintState[q], level, pos, layer);
            }
        }
    }
}
