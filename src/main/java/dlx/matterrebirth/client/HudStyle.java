package dlx.matterrebirth.client;

import dlx.matterrebirth.init.MRConfig;
import net.minecraft.client.renderer.GlStateManager;

/**
 * Пресет облика (шаг 5, Антон 05.12): к релизу два — GLASS (тонированное стекло, скругления) и MINECRAFT. Каждый пресет —
 * свой язык форм, а не перекраска (Антон 05.12): MINECRAFT говорит механизмами самой игры (концепт minecraft-v4.html):
 * броня — ячейки панели быстрого доступа с процентом на месте числа стопки, сводка — табло (scoreboard), уведомления —
 * тосты достижений, полноэкранная «Нейросвязь» — полосы боссов, заголовки разделов — как сообщения серверов в чате, выбор —
 * рамка списка миров; цвета — цвета чата; без свечения и размытия, всё по пикселям. Переключается настройкой
 * MRConfig.CLIENT.hudPreset. Всё рисуется кодом, текстуры игры не берутся. Внешние файлы пресетов — пострелиз
 * (Антон 05.12, задел — stage6d3/step5/preset-format.md): детали здесь — будущие «детали» формата.
 */
public final class HudStyle {

    /** Плашка тоста: контур, кромка, поле (как у тостов достижений игры). */
    static final int PLATE_OUTLINE = 0x000000;
    static final int PLATE_FRAME = 0x555555;
    static final int PLATE_FIELD = 0x212121;
    /** Цвета чата игры. */
    static final int CHAT_GREEN = 0x55FF55;
    static final int CHAT_YELLOW = 0xFFFF55;
    static final int CHAT_RED = 0xFF5555;
    /** «Погиб»: вместо тёмно-красного чата игры (0xAA0000 на тёмном фоне не читается) — насыщеннее «Беды», но светлый. */
    static final int DEAD_RED = 0xE0302A;
    static final int CHAT_GREY = 0xAAAAAA;
    static final int CHAT_DARK_GREY = 0x555555;
    static final int CHAT_GOLD = 0xFFAA00;
    static final int CHAT_AQUA = 0x55FFFF;
    /** Заголовок тоста достижения и текст кнопки под мышью. */
    static final int TOAST_YELLOW = 0xFFFF00;
    /** Цифры опыта. */
    static final int XP_GREEN = 0x80FF20;
    /** Полосы (как у полос боссов): насыщенный цвет заливки, тёмные края считаются от него. */
    static final int BAR_BLUE = 0x00B7EC;
    static final int BAR_RED = 0xEC3500;
    static final int BAR_GREEN = 0x1DEC00;
    static final int BAR_YELLOW = 0xE9EC00;
    static final int BAR_PURPLE = 0x7B00EC;
    static final int BAR_WHITE = 0xECECEC;
    /** Цвета групп — цвета чата: нет связи, стоит, беда, погиб, пауза, растёт, готов (номера мест NeuroPanel). */
    static final int[] GROUP_CHAT = {CHAT_DARK_GREY, CHAT_GOLD, CHAT_RED, DEAD_RED, CHAT_GREY, CHAT_AQUA, CHAT_GREEN};
    /** Полосы клонов: стоит — жёлтая, беда и погиб — красные, растёт — синяя, готов — зелёная, пауза и нет связи — белые. */
    static final int[] GROUP_BAR = {BAR_WHITE, BAR_YELLOW, BAR_RED, BAR_RED, BAR_WHITE, BAR_BLUE, BAR_GREEN};
    /** Порядок строк табло: беда, стоит, нет связи, погиб, пауза, растёт, готов. */
    static final int[] BOARD_ORDER = {2, 1, 0, 3, 4, 5, 6};
    /** Высота полосы и ячейки панели быстрого доступа. */
    static final int BAR_H = 5;
    static final int CELLS_H = 22;
    static final int CELL = 20;

    private HudStyle() {
    }

    static boolean minecraft() {
        return MRConfig.CLIENT.hudPreset == MRConfig.HudPreset.MINECRAFT;
    }

    /**
     * Скругление фигуры в текущем пресете. У MINECRAFT углы прямые: полоски, плашки и рамки — прямоугольники; круги
     * (квадрат со скруглением в половину стороны: ядра, кружки стадий, точки) остаются кругами.
     */
    static float radius(float r, float w, float h) {
        if (r <= 0 || !minecraft()) {
            return r;
        }
        return Math.abs(w - h) < 0.01F && r >= w / 2 - 0.01F ? r : 0;
    }

    /**
     * Плашка тоста в пикселях HUD (координаты округляются — линии в пиксель не расплываются): чёрный контур со срезанными
     * ступенькой углами, кромка толщиной t цвета frame, тёмное поле со срезанным на пиксель углом. Части не перекрываются —
     * полупрозрачная плашка (вылет блока) ровная, без тёмных стыков.
     */
    static void plate(float fx, float fy, float fw, float fh, int t, float a, int frame) {
        int x = Math.round(fx), y = Math.round(fy), w = Math.round(fw), h = Math.round(fh);
        if (w < 8 || h < 6 + 2 * t) {
            return;
        }
        GlStateManager.disableTexture2D();
        int[] cols = {argbA(PLATE_OUTLINE, a), argbA(frame, a), argbA(PLATE_FIELD, a)};
        int band = -1;
        int[] prev = null;
        for (int j = 0; j <= h; j++) {
            int[] seg = j < h ? row(j, w, h, t) : null;
            if (prev != null && (seg == null || !java.util.Arrays.equals(seg, prev))) {
                bandRow(x, y + band, j - band, prev, cols);
            }
            if (seg == null || prev == null || !java.util.Arrays.equals(seg, prev)) {
                band = j;
                prev = seg;
            }
        }
    }

    private static int argbA(int rgb, float a) {
        return HudDraw.argb(rgb, a);
    }

    /** Строка j плашки: левые границы слоёв контур/кромка/поле и правые, −1 — слоя в строке нет. */
    private static int[] row(int j, int w, int h, int t) {
        int[] r = new int[6];
        int[][] box = {{0, 0, w, h, 2}, {1, 1, w - 1, h - 1, 1}, {1 + t, 1 + t, w - 1 - t, h - 1 - t, 1}};
        for (int L = 0; L < 3; L++) {
            int top = box[L][1], bottom = box[L][3], step = box[L][4];
            if (j < top || j >= bottom) {
                r[L] = r[3 + L] = -1;
                continue;
            }
            int k = Math.min(j - top, bottom - 1 - j);
            int inset = k < step ? step - k : 0;
            r[L] = box[L][0] + inset;
            r[3 + L] = box[L][2] - inset;
        }
        return r;
    }

    private static void bandRow(int x, int y, int bh, int[] r, int[] cols) {
        for (int L = 0; L < 3; L++) {
            if (r[L] < 0) {
                continue;
            }
            int l = r[L], rr = r[3 + L];
            int il = L < 2 && r[L + 1] >= 0 ? r[L + 1] : rr; // слой внутри закрывает середину
            int ir = L < 2 && r[L + 1] >= 0 ? r[3 + L + 1] : rr;
            if (il > l) {
                HudDraw.fillRounded(x + l, y, il - l, bh, 0, cols[L], cols[L]);
            }
            if (rr > ir && ir >= il) {
                HudDraw.fillRounded(x + ir, y, rr - ir, bh, 0, cols[L], cols[L]);
            }
        }
    }

    /** Заряд в процентах — цвет чата: больше половины зелёный, больше 20 жёлтый, иначе красный. */
    static int chargeColor(int percent) {
        return percent > 50 ? CHAT_GREEN : percent > 20 ? CHAT_YELLOW : CHAT_RED;
    }

    /** Прямоугольник цвета argb ровно по пикселям HUD. */
    static void px(int x, int y, int w, int h, int argb) {
        if (w > 0 && h > 0) {
            HudDraw.fillRounded(x, y, w, h, 0, argb, argb);
        }
    }

    /** Цвет rgb, затемнённый в k раз (0..1), с прозрачностью a. */
    private static int shade(int rgb, float k, float a) {
        int r = Math.round((rgb >> 16 & 255) * k), g = Math.round((rgb >> 8 & 255) * k), b = Math.round((rgb & 255) * k);
        return HudDraw.argb(r << 16 | g << 8 | b, a);
    }

    /**
     * Полоса, как у боссов игры, шириной w и высотой 5 в пикселях HUD: пустая часть — тёмная, заливка доли frac — цветом
     * rgb с бликом сверху и тенью снизу, края на пиксель темнее, углы срезаны; notches > 1 — деления (6 у роста, 20 у
     * здоровья), как накладка «notched» у полос игры. Рисуется кодом.
     */
    static void bossBar(float fx, float fy, int w, int rgb, float frac, int notches, float a) {
        int x = Math.round(fx), y = Math.round(fy);
        if (w < 4 || a < 0.01F) {
            return;
        }
        GlStateManager.disableTexture2D();
        // пустая полоса
        int edge = shade(rgb, 0.16F, a);
        px(x + 1, y, w - 2, 1, edge);
        px(x + 1, y + 4, w - 2, 1, edge);
        px(x, y + 1, 1, 3, edge);
        px(x + w - 1, y + 1, 1, 3, edge);
        px(x + 1, y + 1, w - 2, 1, shade(rgb, 0.33F, a));
        px(x + 1, y + 2, w - 2, 1, shade(rgb, 0.25F, a));
        px(x + 1, y + 3, w - 2, 1, shade(rgb, 0.33F, a));
        // заливка
        int n = Math.round(w * Math.max(0, Math.min(1, frac)));
        if (n > 0) {
            int in = Math.min(n, w - 1) - 1; // внутренняя часть (без краёв)
            px(x, y + 1, 1, 3, shade(rgb, 0.19F, a));
            if (in > 0) {
                px(x + 1, y, in, 1, shade(rgb, 0.3F, a));
                px(x + 1, y + 4, in, 1, shade(rgb, 0.3F, a));
                px(x + 1, y + 1, in, 1, shade(rgb, 1, a));
                px(x + 1, y + 2, in, 1, shade(rgb, 0.78F, a));
                px(x + 1, y + 3, in, 1, shade(rgb, 0.59F, a));
            }
            if (n >= w) {
                px(x + w - 1, y + 1, 1, 3, shade(rgb, 0.19F, a));
            }
        }
        // деления
        if (notches > 1) {
            int dark = HudDraw.argb(0x000000, 0.5F * a), soft = HudDraw.argb(0x000000, 0.25F * a);
            for (int k = 1; k < notches; k++) {
                int nx = x + Math.round(k * (w - 1) / (float) notches);
                px(nx, y + 1, 1, 3, dark);
                px(nx - 1, y + 1, 1, 1, soft);
                px(nx + 1, y + 1, 1, 1, soft);
                px(nx - 1, y + 3, 1, 1, soft);
                px(nx + 1, y + 3, 1, 1, soft);
            }
        }
    }

    /** Текстура панели быстрого доступа самой игры (берётся из игры или набора ресурсов игрока, в мод не кладётся). */
    private static final net.minecraft.util.ResourceLocation WIDGETS =
            new net.minecraft.util.ResourceLocation("textures/gui/widgets.png");

    /**
     * n ячеек — кусок панели быстрого доступа игры (ширина 20·n + 2, высота 22), её же текстурой: первые 20·n столбцов
     * и 2 столбца правого края. Совпадает с панелью игрока пиксель в пиксель, и с набором ресурсов тоже. Значок
     * рисуется в (x + 3 + 20·i, y + 3).
     */
    static void cells(float fx, float fy, int n, float a) {
        int x = Math.round(fx), y = Math.round(fy);
        GlStateManager.enableTexture2D();
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA, GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ZERO);
        GlStateManager.color(1, 1, 1, a);
        net.minecraft.client.Minecraft.getMinecraft().getTextureManager().bindTexture(WIDGETS);
        net.minecraft.client.gui.Gui.drawModalRectWithCustomSizedTexture(x, y, 0, 0, n * CELL, CELLS_H, 256, 256);
        net.minecraft.client.gui.Gui.drawModalRectWithCustomSizedTexture(x + n * CELL, y, 180, 0, 2, CELLS_H, 256, 256);
        GlStateManager.color(1, 1, 1, 1);
        GlStateManager.disableTexture2D();
    }

    /**
     * Одна ячейка панели быстрого доступа, только строки текстуры v0..v0+h: так две ячейки ставятся друг под другом с общей
     * гранью, как соседние ячейки панели (у нижней срезан чёрный контур сверху, у верхней — снизу).
     */
    static void cellRows(float fx, float fy, int v0, int h, float a) {
        int x = Math.round(fx), y = Math.round(fy);
        GlStateManager.enableTexture2D();
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA, GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ZERO);
        GlStateManager.color(1, 1, 1, a);
        net.minecraft.client.Minecraft.getMinecraft().getTextureManager().bindTexture(WIDGETS);
        net.minecraft.client.gui.Gui.drawModalRectWithCustomSizedTexture(x, y + v0, 0, v0, CELL, h, 256, 256);
        net.minecraft.client.gui.Gui.drawModalRectWithCustomSizedTexture(x + CELL, y + v0, 180, v0, 2, h, 256, 256);
        GlStateManager.color(1, 1, 1, 1);
        GlStateManager.disableTexture2D();
    }

    /** Текст, как уровень опыта игры: чёрная обводка в четыре стороны, поверх цвет. */
    static void outlined(net.minecraft.client.gui.FontRenderer fr, String t, int x, int y, int rgb, float a) {
        int k = HudDraw.argb(0x000000, a);
        GlStateManager.enableTexture2D();
        fr.drawString(t, x + 1, y, k, false);
        fr.drawString(t, x - 1, y, k, false);
        fr.drawString(t, x, y + 1, k, false);
        fr.drawString(t, x, y - 1, k, false);
        fr.drawString(t, x, y, HudDraw.argb(rgb, a), false);
    }
}
