package dlx.matterrebirth.client;

import dlx.matterrebirth.init.MRConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.renderer.GlStateManager;

import javax.annotation.Nullable;

/**
 * Свой масштаб HUD шлема и уведомлений (шаг 5, Антон 05.12): настройка MRConfig.CLIENT.hudScale. 0 — «Авто», как масштаб
 * интерфейса игры; 1, 2, 3… — столько экранных пикселей на пиксель HUD, независимо от игры, но не крупнее, чем помещается
 * (то же правило, что у масштаба игры, — и шрифт Юникода остаётся чётким). Полноэкранная «Нейросвязь» — на масштабе игры.
 * <p>
 * HUD и уведомления рисуются в своих единицах: матрица растянута в hud/game раз от угла экрана, ширина экрана — своя.
 * Помехи, что рисует игра или другие моды (HUD IC2, эффекты, полосы боссов, панель предметов, подсказка Hwyla), —
 * в единицах игры: их переводит fromGame; строку для полноэкранного экрана — toGame.
 */
public final class HudScale {

    private static int cW = -1, cH, cStep = -1, cGui, cHud;
    private static boolean cUni;
    private static boolean active;
    private static int depth;

    private HudScale() {
    }

    /** Экранных пикселей на пиксель HUD. */
    static int hud(Minecraft mc) {
        int step = Math.max(0, MRConfig.CLIENT.hudScale);
        if (step == 0) {
            return HelmetHud.gameFactor(mc);
        }
        boolean uni = mc.isUnicode();
        if (mc.displayWidth != cW || mc.displayHeight != cH || step != cStep || uni != cUni
                || mc.gameSettings.guiScale != cGui) {
            cW = mc.displayWidth;
            cH = mc.displayHeight;
            cStep = step;
            cUni = uni;
            cGui = mc.gameSettings.guiScale;
            int saved = mc.gameSettings.guiScale;
            mc.gameSettings.guiScale = step; // ступень по правилу игры: сколько влезает, шрифт Юникода — чётко
            try {
                cHud = new ScaledResolution(mc).getScaleFactor();
            } finally {
                mc.gameSettings.guiScale = saved;
            }
        }
        return cHud;
    }

    /** Пиксель HUD в пикселях интерфейса игры. */
    static float k(Minecraft mc) {
        return hud(mc) / (float) HelmetHud.gameFactor(mc);
    }

    /** Ширина экрана в пикселях HUD (как у ScaledResolution — с округлением вверх). */
    static int width(Minecraft mc) {
        return (int) Math.ceil(mc.displayWidth / (double) hud(mc));
    }

    static int height(Minecraft mc) {
        return (int) Math.ceil(mc.displayHeight / (double) hud(mc));
    }

    /** Рисуем HUD: дальше координаты — в пикселях HUD, HelmetHud.guiFactor отдаёт масштаб HUD. Парный вызов — end. */
    static void begin(Minecraft mc) {
        float k = k(mc);
        GlStateManager.pushMatrix();
        if (k != 1) {
            GlStateManager.scale(k, k, 1);
        }
        depth++;
        active = true;
    }

    static void end() {
        GlStateManager.popMatrix();
        depth = Math.max(0, depth - 1);
        active = depth > 0;
    }

    static boolean active() {
        return active;
    }

    /** Прямоугольник (x, y, w, h) из единиц игры в пиксели HUD; null — null. */
    @Nullable
    static float[] fromGame(Minecraft mc, @Nullable float[] r) {
        return mul(r, 1 / k(mc));
    }

    /** Из пикселей HUD в единицы игры (все числа массива). */
    @Nullable
    static float[] toGame(Minecraft mc, @Nullable float[] r) {
        return mul(r, k(mc));
    }

    @Nullable
    private static float[] mul(@Nullable float[] r, float m) {
        if (r == null || m == 1) {
            return r;
        }
        float[] o = new float[r.length];
        for (int i = 0; i < r.length; i++) {
            o[i] = r[i] * m;
        }
        return o;
    }
}
