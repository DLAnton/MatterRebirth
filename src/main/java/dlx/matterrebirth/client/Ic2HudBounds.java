package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.init.MRConfig;
import ic2.api.item.HudMode;
import ic2.api.item.IItemHudInfo;
import ic2.api.item.IItemHudProvider;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.util.ITooltipFlag;
import net.minecraft.inventory.EntityEquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;

import java.util.List;

/**
 * Место HUD IC2 в раздельном режиме (Антон 04.12: строка «Нейросвязь» по умолчанию — слева под ним). Положение HUD IC2
 * задано константами в ic2.core.GuiOverlayer (2.8.222): фон 71x69 в углу, в расширенном и продвинутом режимах ниже —
 * предмет в руке и во второй руке с их строками через 14 пикселей. Повторяем ту же раскладку раз в тик (строки
 * описания предмета IC2 берёт так же), отсюда — прямоугольник (x, y, w, h) в координатах интерфейса.
 */
@Mod.EventBusSubscriber(modid = MatterRebirth.MOD_ID, value = Side.CLIENT)
public final class Ic2HudBounds {

    private static final int FONT_H = 9;
    private static float[] rect;

    private Ic2HudBounds() {
    }

    /** HUD IC2 на экране: (0, 0, ширина, низ); null — IC2 его не рисует (объединённый HUD, нет шлема с HUD, режим выкл.). */
    static float[] rect() {
        return rect;
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        rect = mc.player == null || MRConfig.CLIENT.unifiedHud ? null : measure(mc, mc.player);
    }

    private static float[] measure(Minecraft mc, EntityPlayerSP player) {
        ItemStack head = player.getItemStackFromSlot(EntityEquipmentSlot.HEAD);
        if (head.isEmpty() || !(head.getItem() instanceof IItemHudProvider)
                || !((IItemHudProvider) head.getItem()).doesProvideHUD(head)) {
            return null;
        }
        HudMode mode = ((IItemHudProvider) head.getItem()).getHudMode(head);
        if (mode == null || !mode.shouldDisplay()) {
            return null;
        }
        FontRenderer fr = mc.fontRenderer;
        int[] box = {71, 69}; // фон HUD IC2: правый край и низ
        if (mode.hasTooltip()) {
            boolean advanced = mode == HudMode.ADVANCED;
            ItemStack main = player.getHeldItemMainhand();
            ItemStack off = player.getHeldItemOffhand();
            int y = 83;
            if (!main.isEmpty()) {
                grow(box, 5 + 16, 74 + 16);
                grow(box, 30 + fr.getStringWidth(main.getDisplayName()), 78 + FONT_H);
                y = lines(fr, player, main, advanced, y, box) + 8;
            }
            if (!off.isEmpty()) {
                grow(box, 5 + 16, y - 9 + 16);
                grow(box, 30 + fr.getStringWidth(off.getDisplayName()), y - 5 + FONT_H);
                lines(fr, player, off, advanced, y, box);
            }
        }
        return new float[]{0, 0, box[0], box[1]};
    }

    /** Строки предмета, как их пишет IC2 от отметки y (x = 8); возвращает отметку, с которой IC2 продолжает ниже. */
    private static int lines(FontRenderer fr, EntityPlayerSP player, ItemStack s, boolean advanced, int y, int[] box) {
        if (s.getItem() instanceof IItemHudInfo) {
            List<String> info = ((IItemHudInfo) s.getItem()).getHudInfo(s, advanced);
            for (int i = 0; i < info.size(); i++) {
                grow(box, 8 + fr.getStringWidth(info.get(i)), y + (i + 1) * 14 + FONT_H);
            }
            return y + (info.size() + 1) * 14; // так у IC2 и при пустом списке
        }
        List<String> tip = s.getTooltip(player, advanced ? ITooltipFlag.TooltipFlags.ADVANCED : ITooltipFlag.TooltipFlags.NORMAL);
        for (int i = 1; i < tip.size(); i++) { // первая строка — имя, IC2 его уже написал
            grow(box, 8 + fr.getStringWidth(tip.get(i)), y + i * 14 + FONT_H);
        }
        return y + tip.size() * 14;
    }

    private static void grow(int[] box, int right, int bottom) {
        box[0] = Math.max(box[0], right);
        box[1] = Math.max(box[1], bottom);
    }
}
