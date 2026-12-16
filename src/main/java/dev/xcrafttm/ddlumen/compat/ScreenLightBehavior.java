package dev.xcrafttm.ddlumen.compat;

// LambDynamicLights 2.x (before 1.20) has no light behavior API
//#if MC >= 1.20

import dev.lambdaurora.lambdynlights.api.behavior.DynamicLightBehavior;
import dev.xcrafttm.ddlumen.LumenConfig;
import dev.xcrafttm.ddlumen.light.ScreenGeometry;
import dev.xcrafttm.ddlumen.light.ScreenLight;
import dev.xcrafttm.ddlumen.light.SurfaceBuilder;
import net.minecraft.core.BlockPos;

/**
 * A display as a LambDynamicLights light: the block light in front of it follows how bright its picture is, with
 * the same falloff as the colored light (without shadows; block light flows around corners anyway).
 * LambDynamicLights calls this from its own threads, so it only reads the published zone luminance.
 */
final class ScreenLightBehavior implements DynamicLightBehavior {

    private final ScreenLight light;
    private final ScreenGeometry geometry;
    private final int zonesX, zonesY, range;
    private final double[] centers;
    private final double zoneArea;
    private final BoundingBox box;
    private volatile boolean removed;
    private final float[] lastLuminance;
    private boolean hasChangedOnce;
    private long lastChangeNs;

    ScreenLightBehavior(ScreenLight light) {
        this.light = light;
        this.geometry = light.geometry();
        this.zonesX = light.zonesX();
        this.zonesY = light.zonesY();
        this.range = light.effectiveRange();
        this.centers = light.zoneCenters();
        this.zoneArea = geometry.area() / (zonesX * zonesY);
        BlockPos min = light.regionMin(), max = light.regionMax();
        this.box = new BoundingBox(min.getX(), min.getY(), min.getZ(), max.getX(), max.getY(), max.getZ());
        this.lastLuminance = new float[zonesX * zonesY];
    }

    boolean matches(ScreenLight current) {
        return current.geometry() == geometry && current.zonesX() == zonesX
                && current.zonesY() == zonesY && current.effectiveRange() == range;
    }

    void markRemoved() {
        removed = true;
    }

    @Override
    public double lightAtPos(BlockPos pos, double falloffRatio) {
        if (removed) return 0;
        float[] luminance = light.publishedLuminance();
        int zones = zonesX * zonesY;
        if (luminance == null || luminance.length != zones) return 0;
        double px = pos.getX() + 0.5, py = pos.getY() + 0.5, pz = pos.getZ() + 0.5;
        if (!geometry.inFront(px, py, pz)) return 0;
        double fade = SurfaceBuilder.smoothFade(geometry.distanceToPicture(px, py, pz), range);
        if (fade <= 0) return 0;
        double sum = 0;
        for (int z = 0; z < zones; z++) {
            float lum = luminance[z];
            if (lum <= 0f) continue;
            double dx = px - centers[z * 3], dy = py - centers[z * 3 + 1], dz = pz - centers[z * 3 + 2];
            double dist2 = dx * dx + dy * dy + dz * dz;
            if (dist2 < 1e-9) continue;
            double cosEmit = (dx * geometry.nx() + dy * geometry.ny() + dz * geometry.nz()) / Math.sqrt(dist2);
            if (cosEmit <= 0) continue;
            double weight = zoneArea * cosEmit / (Math.PI * (dist2 + zoneArea * 0.25));
            sum += weight * lum;
        }
        sum *= fade;
        LumenConfig cfg = LumenConfig.get();
        return cfg.blockLightMax * (1 - Math.exp(-sum * cfg.blockLightStrength));
    }

    @Override
    public BoundingBox getBoundingBox() {
        return box;
    }

    @Override
    public synchronized boolean hasChanged() {
        float[] luminance = light.publishedLuminance();
        int zones = zonesX * zonesY;
        if (luminance != null && luminance.length != zones) return false;
        long now = System.nanoTime();
        // every change rebuilds the chunk sections around the display: not more often than set
        if (hasChangedOnce && now - lastChangeNs < LumenConfig.get().blockLightIntervalMs * 1_000_000L) return false;
        boolean changed = false;
        for (int z = 0; z < zones; z++) {
            float lum = luminance == null ? 0f : luminance[z];
            float prev = lastLuminance[z];
            if ((lum == 0f) != (prev == 0f) || Math.abs(lum - prev) > 0.02f + prev * 0.08f) {
                changed = true;
                break;
            }
        }
        if (!changed) return false;
        for (int z = 0; z < zones; z++) lastLuminance[z] = luminance == null ? 0f : luminance[z];
        hasChangedOnce = true;
        lastChangeNs = now;
        return true;
    }

    @Override
    public boolean isRemoved() {
        return removed;
    }
}
//#endif
