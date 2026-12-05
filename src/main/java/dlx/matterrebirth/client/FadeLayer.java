package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.shader.Framebuffer;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.opengl.GL11;

import javax.annotation.Nullable;

/**
 * Слой с растворением краёв (6д-3, шаг 4в; Антон 04.12: «края списка мягко растворяются, если там есть ещё»). Список и
 * разделы панели рисуются в прозрачный кадровый буфер размером с окно, затем кладутся на экран с прозрачностью,
 * плавно уходящей в ноль у верхнего и нижнего края. В буфере цвет уже умножен на прозрачность (смешивание SRC_ALPHA
 * поверх прозрачного), поэтому на экран — ONE, ONE_MINUS_SRC_ALPHA, и множитель прозрачности одинаков для всех
 * каналов. Нет кадровых буферов (выключены в настройках видео) — рисуется прямо на экран, края не растворяются.
 */
@SideOnly(Side.CLIENT)
final class FadeLayer {

    @Nullable
    private static Framebuffer fb;
    private static boolean failed;
    /** Сейчас рисуем в слой (begin без end). */
    private static boolean active;

    private FadeLayer() {
    }

    /** Есть ли растворение в этом окне (для автотеста). */
    static boolean available() {
        return !failed && OpenGlHelper.isFramebufferEnabled();
    }

    /** Начать рисовать в слой; false — слоя нет, рисовать прямо на экран. */
    static boolean begin(Minecraft mc) {
        if (!available() || active) {
            return false;
        }
        try {
            int w = mc.displayWidth;
            int h = mc.displayHeight;
            if (fb == null) {
                fb = new Framebuffer(w, h, false);
                fb.setFramebufferColor(0, 0, 0, 0);
                fb.setFramebufferFilter(GL11.GL_NEAREST);
            } else if (fb.framebufferWidth != w || fb.framebufferHeight != h) {
                fb.createBindFramebuffer(w, h);
                fb.setFramebufferFilter(GL11.GL_NEAREST);
            }
            fb.framebufferClear(); // привязывает, очищает и отвязывает
            fb.bindFramebuffer(true);
            active = true;
            return true;
        } catch (RuntimeException e) {
            failed = true;
            MatterRebirth.LOG.warn("[MR-hud] fullscreen: no layer for edge fade, drawing without it", e);
            mc.getFramebuffer().bindFramebuffer(true);
            return false;
        }
    }

    /**
     * Закончить слой и положить на экран прямоугольник x, y, w, h (пиксели интерфейса). Полоса fade у верхнего края,
     * начиная с fadeTop, растворяется с силой topA (0 — не растворять, 1 — край прозрачный), у нижнего — botA.
     */
    static void end(Minecraft mc, int scale, float x, float y, float w, float h, float fadeTop, float fade, float topA, float botA) {
        if (!active || fb == null) {
            return;
        }
        active = false;
        mc.getFramebuffer().bindFramebuffer(true);
        if (w <= 0 || h <= 0) {
            return;
        }
        float y1 = y + h;
        float ft = Math.max(y, Math.min(y1, fadeTop));
        float fb0 = Math.min(y1, ft + fade);
        float fb1 = Math.max(fb0, y1 - fade);
        float[] ys = {y, ft, fb0, fb1, y1};
        float[] as = {1 - topA, 1 - topA, 1, 1, 1 - botA};
        GlStateManager.enableTexture2D();
        GlStateManager.enableBlend();
        GlStateManager.disableAlpha();
        GlStateManager.shadeModel(GL11.GL_SMOOTH);
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.color(1, 1, 1, 1);
        fb.bindFramebufferTexture();
        float tw = fb.framebufferTextureWidth;
        float th = fb.framebufferTextureHeight;
        float hgt = fb.framebufferHeight;
        float u0 = x * scale / tw;
        float u1 = (x + w) * scale / tw;
        Tessellator t = Tessellator.getInstance();
        BufferBuilder b = t.getBuffer();
        b.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR);
        for (int i = 0; i + 1 < ys.length; i++) {
            if (ys[i + 1] - ys[i] <= 0) {
                continue;
            }
            float va = (hgt - ys[i] * scale) / th; // в буфере строки снизу вверх
            float vb = (hgt - ys[i + 1] * scale) / th;
            float aa = as[i];
            float ab = as[i + 1];
            b.pos(x, ys[i + 1], 0).tex(u0, vb).color(ab, ab, ab, ab).endVertex();
            b.pos(x + w, ys[i + 1], 0).tex(u1, vb).color(ab, ab, ab, ab).endVertex();
            b.pos(x + w, ys[i], 0).tex(u1, va).color(aa, aa, aa, aa).endVertex();
            b.pos(x, ys[i], 0).tex(u0, va).color(aa, aa, aa, aa).endVertex();
        }
        t.draw();
        fb.unbindFramebufferTexture();
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.disableTexture2D();
    }
}
