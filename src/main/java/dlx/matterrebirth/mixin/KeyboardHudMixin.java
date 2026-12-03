package dlx.matterrebirth.mixin;

import dlx.matterrebirth.hud.HudModes;
import ic2.core.util.Keyboard;
import net.minecraft.entity.player.EntityPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 6д-3, клавиша HUD (Антон 02.12): шлемы IC2 и Advanced Solar Panels переключают режим HUD сами, пока зажаты Alt и
 * клавиша HUD, — каждые полсекунды, поэтому удержание для полноэкранной «Нейросвязи» с ними невозможно. Здесь сервер
 * больше не видит клавишу HUD: режим переключает наш пакет (HudModeMessage) при отпускании короткого нажатия.
 * Отметка HudModes.Masked — для автотеста (миксин применился).
 */
@Mixin(value = Keyboard.class, remap = false)
public abstract class KeyboardHudMixin implements HudModes.Masked {

    @Inject(method = "isHudModeKeyDown", at = @At("HEAD"), cancellable = true)
    private void matterrebirth$hudKey(EntityPlayer player, CallbackInfoReturnable<Boolean> cir) {
        cir.setReturnValue(false);
    }
}
