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
 * Размытие мира под полноэкранной «Нейросвязью» (6д-3, шаг 4г; PLAN: «мир плавно размывается»; в раскадровке — размытие
 * около 14 экранных пикселей при ширине окна 2560). Кадр игры уменьшается вдвое несколько раз с линейной выборкой (каждый шаг — среднее
 * 2×2) и так же по шагам увеличивается обратно; результат кладётся поверх кадра с прозрачностью k. Без шейдеров, поэтому
 * не спорит с шейдерпаком. Нет кадровых буферов — размытия нет, остаётся притемнение.
 */
@SideOnly(Side.CLIENT)
final class WorldBlur {

    private static final int MAX = 4;
    private static final Framebuffer[] FB = new Framebuffer[MAX];
    private static boolean failed;

    private WorldBlur() {
    }

    static boolean available() {
        return !failed && OpenGlHelper.isFramebufferEnabled();
    }

    /** Положить размытый кадр поверх текущего с прозрачностью k (0..1). */
    static void draw(Minecraft mc, float k) {
        if (k <= 0.004F || !available()) {
            return;
        }
        HudPerf.begin(HudPerf.BLUR);
        try {
            blur(mc, k);
        } finally {
            HudPerf.end(HudPerf.BLUR);
        }
    }

    private static void blur(Minecraft mc, float k) {
        Framebuffer main = mc.getFramebuffer();
        // размытие — про мир, не про интерфейс: от размера окна (в раскадровке около 14 пикселей при ширине 2560)
        int steps = main.framebufferWidth >= 1600 ? 3 : 2;
        int w = main.framebufferWidth;
        int h = main.framebufferHeight;
        int filter = main.framebufferFilter;
        try {
            for (int i = 0; i < steps; i++) {
                int fw = Math.max(1, w >> (i + 1));
                int fh = Math.max(1, h >> (i + 1));
                if (FB[i] == null) {
                    FB[i] = new Framebuffer(fw, fh, false);
                    FB[i].setFramebufferColor(0, 0, 0, 0);
                    FB[i].setFramebufferFilter(GL11.GL_LINEAR);
                } else if (FB[i].framebufferWidth != fw || FB[i].framebufferHeight != fh) {
                    FB[i].createBindFramebuffer(fw, fh);
                    FB[i].setFramebufferFilter(GL11.GL_LINEAR);
                }
            }
            GlStateManager.matrixMode(GL11.GL_PROJECTION);
            GlStateManager.pushMatrix();
            GlStateManager.loadIdentity();
            GlStateManager.ortho(0, 1, 1, 0, -1, 1);
            GlStateManager.matrixMode(GL11.GL_MODELVIEW);
            GlStateManager.pushMatrix();
            GlStateManager.loadIdentity();
            GlStateManager.enableTexture2D();
            GlStateManager.disableAlpha();
            GlStateManager.disableBlend();
            GlStateManager.color(1, 1, 1, 1);
            main.setFramebufferFilter(GL11.GL_LINEAR);
            // вниз: кадр → 1/2 → 1/4 (→ 1/8)
            blit(main, FB[0], 1);
            for (int i = 1; i < steps; i++) {
                blit(FB[i - 1], FB[i], 1);
            }
            // вверх по тем же шагам: мягче, чем растянуть самый мелкий сразу
            for (int i = steps - 1; i > 0; i--) {
                blit(FB[i], FB[i - 1], 1);
            }
            main.setFramebufferFilter(filter);
            main.bindFramebuffer(true);
            GlStateManager.enableBlend();
            GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                    GlStateManager.SourceFactor.ZERO, GlStateManager.DestFactor.ONE);
            quad(FB[0], k);
            GlStateManager.matrixMode(GL11.GL_PROJECTION);
            GlStateManager.popMatrix();
            GlStateManager.matrixMode(GL11.GL_MODELVIEW);
            GlStateManager.popMatrix();
        } catch (RuntimeException e) {
            failed = true;
            MatterRebirth.LOG.warn("[MR-hud] fullscreen: no world blur, darkening only", e);
            main.setFramebufferFilter(filter);
            main.bindFramebuffer(true);
        }
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.disableTexture2D();
    }

    /** Текстура src на весь буфер dst (null — экран). */
    private static void blit(Framebuffer src, @Nullable Framebuffer dst, float a) {
        if (dst != null) {
            dst.bindFramebuffer(true);
        }
        quad(src, a);
    }

    private static void quad(Framebuffer src, float a) {
        float u = (float) src.framebufferWidth / src.framebufferTextureWidth;
        float v = (float) src.framebufferHeight / src.framebufferTextureHeight;
        src.bindFramebufferTexture();
        Tessellator t = Tessellator.getInstance();
        BufferBuilder b = t.getBuffer();
        b.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR);
        b.pos(0, 1, 0).tex(0, 0).color(1, 1, 1, a).endVertex();
        b.pos(1, 1, 0).tex(u, 0).color(1, 1, 1, a).endVertex();
        b.pos(1, 0, 0).tex(u, v).color(1, 1, 1, a).endVertex();
        b.pos(0, 0, 0).tex(0, v).color(1, 1, 1, a).endVertex();
        t.draw();
        src.unbindFramebufferTexture();
    }
}
