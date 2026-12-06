package me.spotifypanel.mixin;

import me.spotifypanel.EasterEggRenderer;
import net.minecraft.client.render.SkyRendering;
import net.minecraft.client.util.math.MatrixStack;
import net.minecraft.world.MoonPhase;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SkyRendering.class)
public abstract class SkyRenderingMixin {
    @Inject(
            method = "renderMoon(Lnet/minecraft/world/MoonPhase;FLnet/minecraft/client/util/math/MatrixStack;)V",
            at = @At("HEAD"),
            cancellable = true)
    private void spotifyPanel$renderAnimatedMoon(
            MoonPhase moonPhase,
            float alpha,
            MatrixStack matrices,
            CallbackInfo callbackInfo) {
        if (EasterEggRenderer.renderMoon(matrices, alpha)) {
            callbackInfo.cancel();
        }
    }
}
