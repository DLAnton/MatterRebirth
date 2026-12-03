package dlx.matterrebirth.mixin;

import dlx.matterrebirth.hud.HudModes;
import dlx.matterrebirth.init.MRConfig;
import ic2.core.GuiOverlayer;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 6д-3, общий HUD шлема (Антон 30.11): при настройке «Объединить с HUD IC2» броню и предмет в руках рисует наш
 * HelmetHud, а HUD IC2 молчит. Настройка выключена — IC2 рисует свой HUD как раньше.
 */
@Mixin(value = GuiOverlayer.class, remap = false)
public abstract class GuiOverlayerMixin implements HudModes.Masked {

    @Inject(method = "onRenderHotBar", at = @At("HEAD"), cancellable = true)
    private void matterrebirth$hide(RenderGameOverlayEvent.Post event, CallbackInfo ci) {
        if (MRConfig.CLIENT.unifiedHud) {
            ci.cancel();
        }
    }
}
