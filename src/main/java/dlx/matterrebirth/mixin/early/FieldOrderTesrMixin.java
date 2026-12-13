package dlx.matterrebirth.mixin.early;

import dlx.matterrebirth.client.FieldOrder;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraftforge.client.MinecraftForgeClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 5н-7, порядок слоёв (client.FieldOrder): точка для шейдерпака — начало блочных сущностей прохода 1. Проходы deferred
 * пака уже отработали (непрозрачная часть кадра готова), а Actinium рисует проход 1 до воды и стекла. preDrawBatch —
 * метод Forge, поэтому remap = false. Не нашлась точка — линза рисуется по-старому, в конце кадра.
 */
@Mixin(TileEntityRendererDispatcher.class)
public abstract class FieldOrderTesrMixin {

    @Inject(method = "preDrawBatch", require = 0, at = @At("HEAD"), remap = false)
    private void matterrebirth$beforeBatch(CallbackInfo ci) {
        if (MinecraftForgeClient.getRenderPass() == 1) {
            FieldOrder.stage(FieldOrder.TESR1_START);
        }
    }
}
