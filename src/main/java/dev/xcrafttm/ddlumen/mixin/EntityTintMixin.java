package dev.xcrafttm.ddlumen.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.xcrafttm.ddlumen.light.EntityLight;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.world.entity.LivingEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//#if MC >= 1.21.11
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState;
//#if MC >= 26.1
import net.minecraft.client.renderer.state.level.CameraRenderState;
//#else
import net.minecraft.client.renderer.state.CameraRenderState;
//#endif
//#endif

/**
 * Mobs and players in front of a display take on its light's color where they are (see {@link EntityLight}): while
 * one is drawn, its tint is set for everything it draws, its body and its layers alike (armor, cape, elytra), see
 * {@link ModelTintMixin}.
 */
@Mixin(LivingEntityRenderer.class)
public abstract class EntityTintMixin {
    //#if MC >= 1.21.11
    @Inject(method = "extractRenderState(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;F)V",
            at = @At("TAIL"))
    private void ddlumen$rememberTint(LivingEntity entity, LivingEntityRenderState state, float partialTick, CallbackInfo ci) {
        EntityLight.rememberTint(state, entity);
    }

    //#if MC >= 26.1
    @WrapMethod(method = "submit(Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V")
    //#else
    @WrapMethod(method = "submit(Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/CameraRenderState;)V")
    //#endif
    private void ddlumen$wrapTint(LivingEntityRenderState state, PoseStack pose, SubmitNodeCollector collector,
                                  CameraRenderState camera, Operation<Void> original) {
        int prev = EntityLight.beginTint(EntityLight.tintOf(state));
        try {
            original.call(state, pose, collector, camera);
        } finally {
            EntityLight.endTint(prev);
        }
    }
    //#else
    @WrapMethod(method = "render(Lnet/minecraft/world/entity/LivingEntity;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V")
    private void ddlumen$wrapTint(LivingEntity entity, float yaw, float partialTick, com.mojang.blaze3d.vertex.PoseStack pose,
                                  net.minecraft.client.renderer.MultiBufferSource buffers, int light, Operation<Void> original) {
        int prev = EntityLight.beginTint(EntityLight.tint(entity));
        try {
            original.call(entity, yaw, partialTick, pose, buffers, light);
        } finally {
            EntityLight.endTint(prev);
        }
    }
    //#endif
}
