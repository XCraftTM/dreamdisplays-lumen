package dev.xcrafttm.ddlumen.compat;

//#if MC >= 26.4
import com.mojang.blaze3d.pipeline.RenderPipeline;
//#elif MC >= 26.3
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
//#elif MC >= 1.21.11
import com.mojang.blaze3d.pipeline.RenderPipeline;
//#endif
import dev.xcrafttm.ddlumen.DdLumen;
import dev.xcrafttm.ddlumen.LumenConfig;
import net.fabricmc.loader.api.FabricLoader;
import net.irisshaders.iris.api.v0.IrisApi;
//#if MC >= 1.21.11
import net.irisshaders.iris.api.v0.IrisProgram;
//#endif

/** Iris, when installed. Only the nested class touches Iris' classes. */
public final class IrisCompat {
    private static final boolean LOADED = FabricLoader.getInstance().isModLoaded("iris");
    private static volatile boolean assigned;

    private IrisCompat() {
    }

    public static boolean isShaderPackInUse() {
        return LOADED && Iris.shaderPackInUse();
    }

    public static boolean isRenderingShadowPass() {
        return LOADED && Iris.shadowPass();
    }

    /** Whether depth is reversed while the pack renders (Minecraft reverses it; Iris may not). */
    public static boolean isReverseZ() {
        return !LOADED || !Iris.shaderPackInUse() || Iris.reverseZ();
    }

    /** True when a shader-pack program is actively assigned to draw the light (not our own post-shader pass). */
    public static boolean programAssigned() {
        return LOADED && assigned && !"NONE".equals(LumenConfig.get().irisProgram);
    }

    /** Tells Iris which shader-pack program draws [pipeline] (Iris swaps the program out while a pack is active). */
    //#if MC >= 1.21.11
    public static void assignPipeline(RenderPipeline pipeline) {
        if (!LOADED) return;
        String programName = LumenConfig.get().irisProgram;
        if ("NONE".equals(programName)) {
            assigned = false;
            return;
        }
        Iris.assign(pipeline, programName);
        assigned = true;
    }
    //#endif

    private static final class Iris {
        static boolean shaderPackInUse() {
            return IrisApi.getInstance().isShaderPackInUse();
        }

        static boolean reverseZ() {
            //#if MC >= 26.2
            return IrisApi.getInstance().isReverseZDuringShaders();
            //#else
            return false;
            //#endif
        }

        static boolean shadowPass() {
            return IrisApi.getInstance().isRenderingShadowPass();
        }

        //#if MC >= 1.21.11
        static void assign(RenderPipeline pipeline, String programName) {
            IrisProgram program;
            try {
                program = IrisProgram.valueOf(programName);
            } catch (IllegalArgumentException e) {
                DdLumen.LOGGER.warn("Unknown Iris program {}, using TEXTURED", programName);
                program = IrisProgram.TEXTURED;
            }
            IrisApi.getInstance().assignPipeline(pipeline, program);
        }
        //#endif
    }
}
