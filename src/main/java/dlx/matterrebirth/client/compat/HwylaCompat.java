package dlx.matterrebirth.client.compat;

import dlx.matterrebirth.client.CloneAlerts;
import mcp.mobius.waila.api.event.WailaRenderEvent;
import mcp.mobius.waila.config.OverlayConfig;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;

/**
 * Подсказка Hwyla («что под прицелом») рисуется после HUD, поверх уведомлений о беде клонов. Запоминаем её место, чтобы
 * стопка уведомлений её обходила. Класс загружается, только если Hwyla установлена (ProxyClient).
 */
public final class HwylaCompat {

    private HwylaCompat() {
    }

    public static void register() {
        MinecraftForge.EVENT_BUS.register(HwylaCompat.class);
    }

    /** Координаты события — в масштабе подсказки Hwyla (OverlayConfig.scale); переводим в координаты интерфейса. */
    @SubscribeEvent
    public static void onTooltipDrawn(WailaRenderEvent.Post event) {
        float s = OverlayConfig.scale;
        CloneAlerts.foreignTooltip(event.getX() * s, event.getY() * s, event.getWidth() * s, event.getHeight() * s);
    }
}
