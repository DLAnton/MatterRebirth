package dlx.matterrebirth.mixin.early;

import dlx.matterrebirth.client.FieldOrder;
import net.minecraft.client.renderer.EntityRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 5н-7, порядок слоёв (client.FieldOrder): точка «конец непрозрачной части кадра» без шейдерпака — сразу после сущностей
 * и блочных сущностей прохода 0, до рамки выделения, частиц, дождя, стекла и воды. Всё, что рисуется после, линза поля
 * согнуть не может. Не нашлась точка (require = 0) — игра не падает, линза рисуется по-старому, в конце кадра.
 */
@Mixin(EntityRenderer.class)
public abstract class FieldOrderWorldMixin {

    @Inject(method = "renderWorldPass", require = 0, at = @At(value = "INVOKE", ordinal = 0, shift = At.Shift.AFTER,
            target = "Lnet/minecraft/client/renderer/RenderGlobal;renderEntities(Lnet/minecraft/entity/Entity;Lnet/minecraft/client/renderer/culling/ICamera;F)V"))
    private void matterrebirth$afterEntities(int pass, float partialTicks, long finishTimeNano, CallbackInfo ci) {
        FieldOrder.stage(FieldOrder.ENTITIES_END);
    }
}
