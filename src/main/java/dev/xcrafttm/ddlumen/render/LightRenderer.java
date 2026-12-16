package dev.xcrafttm.ddlumen.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
//#if MC >= 26.4
import com.mojang.blaze3d.pipeline.RenderPipeline;
//#elif MC >= 26.3
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
//#elif MC >= 1.21.11
import com.mojang.blaze3d.pipeline.RenderPipeline;
//#endif
import dev.xcrafttm.ddlumen.LumenConfig;
import dev.xcrafttm.ddlumen.compat.IrisCompat;
import dev.xcrafttm.ddlumen.light.LitSurface;
import dev.xcrafttm.ddlumen.light.ScreenLight;
import dev.xcrafttm.ddlumen.light.ScreenLights;
//#if MC >= 1.21.11
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
//#else
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
//#endif
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.world.phys.Vec3;

/**
 * Draws the light of the displays: the lit block faces again, with their own texture times the light that reaches
 * them, added on top of the frame. That is how a surface looks when one more light shines on it.
 */
public final class LightRenderer {
    /** Vertex colors carry light up to this much (alpha scales it), see screen_light.fsh. */
    private static final float HEADROOM = 4f;
    /** Light below this is not drawn; it is subtracted from all light, so nothing jumps at the cut. */
    private static final float MIN_LIGHT = 1f / 16384f;
    private static final float MIN_SHOWN = (float) Math.sqrt(MIN_LIGHT);
    /** Most a face is moved toward the camera for the depth test after shader packs (blocks). */
    private static final float MAX_PULL = 1.5f;

    //#if MC >= 1.21.11
    public static final RenderPipeline PIPELINE = Pipelines.additive("pipeline/screen_light", Pipelines.REVERSED_Z);

    //#if MC >= 26.4
    private static final RenderType RENDER_TYPE = RenderType.create("ddlumen_screen_light",
            RenderSetup.builder(Pipelines.oitProvider("ddlumen_screen_light", PIPELINE))
                    .withTexture("Sampler0", TextureAtlas.LOCATION_BLOCKS)
                    .createRenderSetup());
    //#else
    private static final RenderType RENDER_TYPE = RenderType.create("ddlumen_screen_light",
            RenderSetup.builder(PIPELINE)
                    .withTexture("Sampler0", TextureAtlas.LOCATION_BLOCKS)
                    //#if MC >= 26.3
                    .setOitPipelines(Pipelines.oit("ddlumen_screen_light"))
                    //#endif
                    .createRenderSetup());
    //#endif

    static {
        IrisCompat.assignPipeline(PIPELINE);
    }
    //#else
    /**
     * Before render pipelines: the game's own position-texture-color shader (texture times vertex color), added to
     * the frame. It has no headroom above the texture's own color, so the light goes into the color alone.
     */
    private static final RenderType RENDER_TYPE = LegacyRenderType.screenLight();
    //#endif

    /** Faces drawn and displays submitted in the last frame (for /ddlumen status and tests). */
    public static volatile int lastFaces, lastSubmits;
    private static int frameFaces;

    /** Render-thread scratch arrays reused across emit calls. */
    private static final float[] SCRATCH_RGB = new float[12];
    private static final float[] SCRATCH_POS = new float[12];
    //#if MC >= 1.21.11
    private static final org.joml.Vector3f SCRATCH_TRANS = new org.joml.Vector3f();
    private static final float[] SCRATCH_ORIGIN = new float[3];
    //#endif

    private LightRenderer() {
    }

    private interface LitDraw {
        void draw(LitSurface surface, float[] radiance, boolean shaders);
    }

    /** Moves the lights along, then calls [draw] for each lit display with its light at the mode's strength. */
    private static void eachLit(LitDraw draw) {
        boolean shaders = IrisCompat.isShaderPackInUse();
        if (shaders && IrisCompat.isRenderingShadowPass()) return;
        ScreenLights.frame();
        lastFaces = frameFaces;
        frameFaces = 0;
        lastSubmits = 0;
        //#if MC >= 1.21.11
        PostShaderLight.beginFrame();
        //#endif
        LumenConfig cfg = LumenConfig.get();
        if (!cfg.enabled || !cfg.coloredLight) return;
        //#if MC >= 1.21.11
        if (shaders && !cfg.coloredLightWithShaders) return;
        //#else
        // before 1.21.11 there is no post-shader pass
        if (shaders) return;
        //#endif
        float intensity = shaders ? cfg.intensityWithShaders : cfg.intensity;

        for (ScreenLight light : ScreenLights.all()) {
            LitSurface surface = light.surface();
            if (!light.isLit() || surface.quads == 0) continue;
            float[] zones = light.radiance();
            float[] radiance = new float[zones.length];
            for (int i = 0; i < zones.length; i++) radiance[i] = zones[i] * intensity;
            lastSubmits++;
            draw.draw(surface, radiance, shaders);
        }
    }

    //#if MC >= 1.21.11
    /** Collect-submits phase of the level render: queues the light of every lit display (camera-relative pose). */
    public static void submit(SubmitNodeCollector collector, PoseStack poseStack, Vec3 camera) {
        eachLit((surface, radiance, shaders) -> {
            poseStack.pushPose();
            try {
                poseStack.translate(surface.originX - camera.x, surface.originY - camera.y, surface.originZ - camera.z);
                if (shaders && !IrisCompat.programAssigned()) {
                    PostShaderLight.queue(surface, radiance, poseStack.last().copy());
                } else {
                    collector.submitCustomGeometry(poseStack, RENDER_TYPE,
                            (pose, buffer) -> emit(surface, radiance, shaders, pose, buffer, 0f));
                }
            } finally {
                poseStack.popPose();
            }
        });
    }
    //#else
    /**
     * After the translucent terrain: draws the light of every lit display into [consumers], camera-relative. From
     * 1.20.5 the camera's rotation is in the game's model-view matrix; before, it is in the level's [poseStack].
     */
    public static void submit(MultiBufferSource consumers, PoseStack levelPoseStack, Vec3 camera) {
        //#if MC >= 1.20.5
        PoseStack poseStack = new PoseStack();
        //#else
        PoseStack poseStack = levelPoseStack;
        //#endif
        eachLit((surface, radiance, shaders) -> {
            poseStack.pushPose();
            try {
                poseStack.translate(surface.originX - camera.x, surface.originY - camera.y, surface.originZ - camera.z);
                emit(surface, radiance, true, poseStack.last(), consumers.getBuffer(RENDER_TYPE), 0f);
            } finally {
                poseStack.popPose();
            }
        });
        if (consumers instanceof MultiBufferSource.BufferSource source) source.endBatch(RENDER_TYPE);
        lastFaces = frameFaces;
    }
    //#endif

    /**
     * Writes the lit faces of [s]. [depthSlack] (radians, 0 for none) moves every corner toward the camera along its
     * view ray, as far as the surface's depth changes over that angle: the faces stay on the same pixels but still
     * pass the depth test when the scene was drawn slightly shifted (shader packs jitter their geometry for TAA).
     * Only for a [pose] without rotation (camera-relative translation).
     */
    static void emit(LitSurface s, float[] radiance, boolean plainColor, PoseStack.Pose pose, VertexConsumer buffer,
                     float depthSlack) {
        int zones = s.zones;
        if (radiance.length != zones * 3) return;
        float[] p = s.positions, uv = s.uvs, w = s.weights;
        float[] rgb = SCRATCH_RGB;
        float[] pos = SCRATCH_POS;
        // the post-shader pass only exists from 1.21.11 (JOML poses)
        //#if MC >= 1.21.11
        float[] origin = null;
        if (depthSlack > 0) {
            pose.pose().getTranslation(SCRATCH_TRANS);
            SCRATCH_ORIGIN[0] = SCRATCH_TRANS.x;
            SCRATCH_ORIGIN[1] = SCRATCH_TRANS.y;
            SCRATCH_ORIGIN[2] = SCRATCH_TRANS.z;
            origin = SCRATCH_ORIGIN;
        }
        //#else
        float[] origin = null;
        //#endif
        int drawn = 0;
        for (int q = 0; q < s.quads; q++) {
            float max = 0;
            for (int v = 0; v < 4; v++) {
                int wi = (q * 4 + v) * zones;
                float r = 0, g = 0, b = 0;
                for (int z = 0; z < zones; z++) {
                    float k = w[wi + z];
                    if (k == 0f) continue;
                    r += k * radiance[z * 3];
                    g += k * radiance[z * 3 + 1];
                    b += k * radiance[z * 3 + 2];
                }
                rgb[v * 3] = r;
                rgb[v * 3 + 1] = g;
                rgb[v * 3 + 2] = b;
                max = Math.max(max, Math.max(r, Math.max(g, b)));
            }
            if (max <= MIN_LIGHT) continue;

            int tint = s.tints[q];
            float tr = ((tint >> 16) & 0xFF) / 255f, tg = ((tint >> 8) & 0xFF) / 255f, tb = (tint & 0xFF) / 255f;
            // Compute post-tint shown RGB for all 4 vertices first so we can use one constant headroom alpha
            // across the quad (eliminates quadratic rgb*a interpolation blowup and dark-tail cutoff).
            float quadMax = 0f;
            for (int v = 0; v < 4; v++) {
                float r = rgb[v * 3] * tr, g = rgb[v * 3 + 1] * tg, b = rgb[v * 3 + 2] * tb;
                float peak = Math.max(r, Math.max(g, b));
                float shownScale = peak > MIN_LIGHT ? shown(peak) / peak : 0f;
                r *= shownScale;
                g *= shownScale;
                b *= shownScale;
                rgb[v * 3] = r;
                rgb[v * 3 + 1] = g;
                rgb[v * 3 + 2] = b;
                quadMax = Math.max(quadMax, Math.max(r, Math.max(g, b)));
            }
            if (quadMax <= 0f) continue;
            drawn++;

            System.arraycopy(p, q * 12, pos, 0, 12);
            if (origin != null) pullTowardCamera(pos, origin, depthSlack);

            float a = 1f, scale = 1f;
            if (!plainColor) {
                // Floor at 64/255 (= 1/HEADROOM) so quadMax <= 1.0 gets full 8-bit RGB precision
                int aByte = Math.max(64, Math.min(255, (int) Math.ceil(quadMax / HEADROOM * 255f)));
                a = aByte / 255f;
                scale = 1f / (a * HEADROOM);
            }
            for (int v = 0; v < 4; v++) {
                int ui = (q * 4 + v) * 2;
                vertex(buffer, pose, pos[v * 3], pos[v * 3 + 1], pos[v * 3 + 2], uv[ui], uv[ui + 1],
                        Math.min(1f, rgb[v * 3] * scale), Math.min(1f, rgb[v * 3 + 1] * scale),
                        Math.min(1f, rgb[v * 3 + 2] * scale), a);
            }
        }
        frameFaces += drawn;
        lastFaces = frameFaces;
    }

    /** Moves the four corners of a quad (local coordinates, [origin] = local origin relative to the camera). */
    private static void pullTowardCamera(float[] pos, float[] origin, float slack) {
        // the face's normal from its diagonals (handles degenerate triangular quads cleanly)
        float ax = pos[6] - pos[0], ay = pos[7] - pos[1], az = pos[8] - pos[2];
        float bx = pos[9] - pos[3], by = pos[10] - pos[4], bz = pos[11] - pos[5];
        float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
        float nl = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (nl < 1e-6f) return;
        for (int v = 0; v < 4; v++) {
            float cx = pos[v * 3] + origin[0], cy = pos[v * 3 + 1] + origin[1], cz = pos[v * 3 + 2] + origin[2];
            float d = (float) Math.sqrt(cx * cx + cy * cy + cz * cz);
            if (d < 1e-3f) continue;
            // along the ray, a shift by [slack] across a surface seen at angle a changes the depth by d * slack * tan(a)
            float cos = Math.min(1f, Math.max(0.05f, Math.abs(nx * cx + ny * cy + nz * cz) / (nl * d)));
            float tan = (float) Math.sqrt(Math.max(0f, 1f - cos * cos)) / cos;
            float pull = Math.min(d * slack * tan + d * 0.0005f, Math.min(0.5f * d, MAX_PULL));
            float k = pull / d;
            pos[v * 3] -= cx * k;
            pos[v * 3 + 1] -= cy * k;
            pos[v * 3 + 2] -= cz * k;
        }
    }

    private static void vertex(VertexConsumer buffer, PoseStack.Pose pose, float x, float y, float z, float u, float v,
                               float r, float g, float b, float a) {
        //#if MC >= 1.21
        buffer.addVertex(pose, x, y, z).setUv(u, v).setColor(r, g, b, a);
        //#else
        buffer.vertex(pose.pose(), x, y, z).uv(u, v).color(r, g, b, a).endVertex();
        //#endif
    }

    /** How bright [light] (linear) looks added to a dark surface. */
    public static float shown(float light) {
        return light <= MIN_LIGHT ? 0f : Math.max(0f, (float) Math.sqrt(light) - MIN_SHOWN);
    }
}
