package net.astrorbits.notenoughbandwidth.mixin.client;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 修复原版 26.2 启动阶段的图集动画竞态。
 *
 * <p>加载界面阶段，{@link net.minecraft.client.renderer.texture.TextureManager#tick()} 会在第一帧渲染之前就推进图集动画；
 * 此时 {@code GlobalSettingsUniform} 还没有初始化，{@link RenderSystem#bindDefaultUniforms} 不会把 {@code Globals}
 * 绑定到渲染通道上。开发环境里渲染管线会做严格校验（{@code GlRenderPass.VALIDATION}），于是抛出
 * {@code IllegalStateException: Missing uniform Globals (should be UNIFORM_BUFFER)}，客户端直接崩溃。
 * 模组越多、启动越慢，动画 tick 越容易抢在首帧之前发生。</p>
 *
 * <p>在全局 uniform 就绪之前跳过关卡动画 tick；就绪后动画照常播放，视觉上没有差别。</p>
 */
@Mixin(TextureAtlas.class)
public class TextureAtlasMixin {
    @Inject(method = "tick()V", at = @At("HEAD"), cancellable = true)
    private void neb$skipAnimationUntilGlobalsReady(CallbackInfo ci) {
        if (RenderSystem.getGlobalSettingsUniform() == null) {
            ci.cancel();
        }
    }
}
