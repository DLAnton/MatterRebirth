package dlx.matterrebirth.mixin;

import dlx.matterrebirth.item.ItemBloodSample;
import dlx.matterrebirth.mind.MRAdvancements;
import dlx.matterrebirth.uu.BloodPatterns;
import ic2.core.block.machine.tileentity.TileEntityScanner;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.UUID;

/**
 * Достижение «Генетический шаблон» (Антон 06.12): игрок нажал «Сохранить» в окне сканера IC2 (событие 1), и шаблон
 * образца его крови записан — в хранилище шаблонов или на кристалл памяти. Сканер после удачной записи очищает
 * шаблон (reset); при ошибке записи шаблон остаётся — тогда не засчитывается.
 */
@Mixin(value = TileEntityScanner.class, remap = false)
public abstract class ScannerMixin {

    @Shadow
    private ItemStack pattern;

    @Unique
    private UUID matterrebirth$owner;

    @Inject(method = "onNetworkEvent", at = @At("HEAD"))
    private void matterrebirth$beforeSave(EntityPlayer player, int event, CallbackInfo ci) {
        matterrebirth$owner = event == 1 && pattern != null && BloodPatterns.isBloodPattern(pattern)
                ? ItemBloodSample.getOwnerId(pattern) : null;
    }

    @Inject(method = "onNetworkEvent", at = @At("RETURN"))
    private void matterrebirth$afterSave(EntityPlayer player, int event, CallbackInfo ci) {
        UUID owner = matterrebirth$owner;
        matterrebirth$owner = null;
        if (owner != null && (pattern == null || pattern.isEmpty()) && owner.equals(player.getUniqueID())) {
            MRAdvancements.grant(player, MRAdvancements.SCAN);
        }
    }
}
