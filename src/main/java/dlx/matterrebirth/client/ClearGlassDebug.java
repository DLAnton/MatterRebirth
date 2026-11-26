package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.init.MRConfig;
import net.minecraft.client.Minecraft;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

/**
 * TODO(релиз): ОТЛАДКА — убрать перед выпуском вместе с настройкой debugClearGlass (просьба Антона 21.11).
 * Стекло и UU камеры — в модели блока (ReplicatorBakedModel), поэтому после смены настройки чанки собираются заново.
 * Пересборка — в конце тика клиента, как у F3+A, а не посреди кадра: из отрисовщика машины она роняла игру
 * (Actinium с шейдерами Iris: «Tried to access device from unmanaged context» в проходе теней, проверка Антона 21.11).
 */
@SideOnly(Side.CLIENT)
@Mod.EventBusSubscriber(modid = MatterRebirth.MOD_ID, value = Side.CLIENT)
public final class ClearGlassDebug {

    /** Значение настройки, с которым собраны чанки. */
    private static boolean shown = MRConfig.CLIENT.debugClearGlass;

    private ClearGlassDebug() {
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || MRConfig.CLIENT.debugClearGlass == shown) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.world == null || mc.renderGlobal == null) {
            return; // в меню: мир при входе и так соберётся с новым значением
        }
        shown = MRConfig.CLIENT.debugClearGlass;
        mc.renderGlobal.loadRenderers();
    }
}
