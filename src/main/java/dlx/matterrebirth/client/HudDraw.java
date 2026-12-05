package dlx.matterrebirth.client;

import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.opengl.GL11;

/**
 * Гладкие фигуры для HUD нейросвязи (6д): скруглённые прямоугольники, рамки и круги цветом с прозрачностью, в
 * пикселях интерфейса (дробные координаты допустимы). Состояние GL (текстуры выключены, смешивание, без отсечения по
 * прозрачности) готовит вызывающий. Цвета — ARGB.
 */
@SideOnly(Side.CLIENT)
public final class HudDraw {

    /** Отрезков на четверть скругления. */
    private static final int SEG = 6;

    private HudDraw() {
    }

    /** Скруглённый прямоугольник с вертикальным градиентом от top (сверху) к bottom (снизу). */
    public static void fillRounded(float x, float y, float w, float h, float r, int top, int bottom) {
        if (w <= 0 || h <= 0) {
            return;
        }
        float[] p = path(x, y, w, h, r);
        Tessellator t = Tessellator.getInstance();
        BufferBuilder b = t.getBuffer();
        b.begin(GL11.GL_TRIANGLE_FAN, DefaultVertexFormats.POSITION_COLOR);
        vertex(b, x + w / 2, y + h / 2, lerp(top, bottom, 0.5F));
        for (int i = 0; i <= p.length; i += 2) {
            int k = i % p.length; // замкнуть веер первой точкой
            vertex(b, p[k], p[k + 1], lerp(top, bottom, (p[k + 1] - y) / h));
        }
        t.draw();
    }

    /** Рамка толщиной width по внутреннему краю скруглённого прямоугольника. */
    public static void ring(float x, float y, float w, float h, float r, float width, int color) {
        if (w <= 0 || h <= 0 || width <= 0) {
            return;
        }
        float[] out = path(x, y, w, h, r);
        float[] in = path(x + width, y + width, Math.max(0, w - 2 * width), Math.max(0, h - 2 * width), Math.max(0, r - width));
        Tessellator t = Tessellator.getInstance();
        BufferBuilder b = t.getBuffer();
        b.begin(GL11.GL_TRIANGLE_STRIP, DefaultVertexFormats.POSITION_COLOR);
        for (int i = 0; i <= out.length; i += 2) {
            int k = i % out.length;
            vertex(b, in[k], in[k + 1], color); // внутренняя первой: треугольники того же обхода, что и веер
            vertex(b, out[k], out[k + 1], color);
        }
        t.draw();
    }

    /**
     * Дуга окружности (кольцо прогресса панели «Нейросвязь», 6д-2): центр, радиус по середине линии, толщина; от доли
     * from до доли to полного круга, 0 — верх, по часовой стрелке на экране.
     */
    public static void arc(float cx, float cy, float r, float width, float from, float to, int color) {
        if (to <= from || width <= 0) {
            return;
        }
        int n = Math.max(2, (int) Math.ceil((to - from) * 64));
        float in = Math.max(0, r - width / 2);
        float out = r + width / 2;
        Tessellator t = Tessellator.getInstance();
        BufferBuilder b = t.getBuffer();
        b.begin(GL11.GL_TRIANGLE_STRIP, DefaultVertexFormats.POSITION_COLOR);
        for (int i = 0; i <= n; i++) {
            double a = 2 * Math.PI * (from + (to - from) * i / n) - Math.PI / 2;
            float c = (float) Math.cos(a);
            float s = (float) Math.sin(a);
            vertex(b, cx + c * in, cy + s * in, color);
            vertex(b, cx + c * out, cy + s * out, color);
        }
        t.draw();
    }

    /**
     * Круглое свечение (6д-3, вспышка уведомления): до радиуса inner цвет in, дальше плавно до out к радиусу outer —
     * как радиальный градиент концепта.
     */
    public static void radial(float cx, float cy, float inner, float outer, int in, int out) {
        if (outer <= 0) {
            return;
        }
        int n = 48;
        Tessellator t = Tessellator.getInstance();
        BufferBuilder b = t.getBuffer();
        if (inner > 0) {
            b.begin(GL11.GL_TRIANGLE_FAN, DefaultVertexFormats.POSITION_COLOR);
            vertex(b, cx, cy, in);
            for (int i = n; i >= 0; i--) { // против часовой на экране, как fillRounded
                double a = 2 * Math.PI * i / n;
                vertex(b, cx + (float) Math.cos(a) * inner, cy + (float) Math.sin(a) * inner, in);
            }
            t.draw();
        }
        b.begin(GL11.GL_TRIANGLE_STRIP, DefaultVertexFormats.POSITION_COLOR);
        for (int i = n; i >= 0; i--) {
            double a = 2 * Math.PI * i / n;
            float c = (float) Math.cos(a);
            float s = (float) Math.sin(a);
            vertex(b, cx + c * inner, cy + s * inner, in);
            vertex(b, cx + c * outer, cy + s * outer, out);
        }
        t.draw();
    }

    /**
     * Мягкое свечение со сложением цветов (6д-3, 4г: ядра при заливке надписи и в полёте, кончик растущей черты): от
     * центра alpha до 0,4 доли на 55 % радиуса и плавно до нуля к краю — как радиальный градиент раскадровки. Только
     * на экране игры, не в слое FadeLayer: здесь выключается отсечение по прозрачности (иначе край градиента обрубался бы
     * на 0,1), а в кадровом буфере это портит прозрачность слоя. Смешивание после — обычное.
     */
    public static void glow(float cx, float cy, float r, int rgb, float alpha) {
        if (r <= 0 || alpha <= 0.004F) {
            return;
        }
        GlStateManager.disableTexture2D();
        GlStateManager.disableAlpha();
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE);
        int n = 40;
        float rm = r * 0.55F;
        int c0 = argb(rgb, alpha);
        int c1 = argb(rgb, alpha * 0.42F);
        int c2 = argb(rgb, 0);
        Tessellator t = Tessellator.getInstance();
        BufferBuilder b = t.getBuffer();
        b.begin(GL11.GL_TRIANGLE_FAN, DefaultVertexFormats.POSITION_COLOR);
        vertex(b, cx, cy, c0);
        for (int i = n; i >= 0; i--) {
            double a = 2 * Math.PI * i / n;
            vertex(b, cx + (float) Math.cos(a) * rm, cy + (float) Math.sin(a) * rm, c1);
        }
        t.draw();
        b.begin(GL11.GL_TRIANGLE_STRIP, DefaultVertexFormats.POSITION_COLOR);
        for (int i = n; i >= 0; i--) {
            double a = 2 * Math.PI * i / n;
            float c = (float) Math.cos(a);
            float sn = (float) Math.sin(a);
            vertex(b, cx + c * rm, cy + sn * rm, c1);
            vertex(b, cx + c * r, cy + sn * r, c2);
        }
        t.draw();
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
    }

    /** Отрезок толщиной width (черта подписи, стрелка свернуть в полноэкранной «Нейросвязи»). */
    public static void line(float x0, float y0, float x1, float y1, float width, int color) {
        float dx = x1 - x0;
        float dy = y1 - y0;
        float len = (float) Math.sqrt(dx * dx + dy * dy);
        if (len <= 0 || width <= 0) {
            return;
        }
        float nx = -dy / len * width / 2;
        float ny = dx / len * width / 2;
        Tessellator t = Tessellator.getInstance();
        BufferBuilder b = t.getBuffer();
        b.begin(GL11.GL_TRIANGLE_STRIP, DefaultVertexFormats.POSITION_COLOR);
        vertex(b, x0 + nx, y0 + ny, color);
        vertex(b, x0 - nx, y0 - ny, color);
        vertex(b, x1 + nx, y1 + ny, color);
        vertex(b, x1 - nx, y1 - ny, color);
        t.draw();
    }

    /**
     * Ломаная толщиной width одной полосой (нить выбора в полноэкранной «Нейросвязи», 6д-3, 4в): стыки — по
     * биссектрисе, без наложения, поэтому полупрозрачный ореол на изгибах не ярче, чем на прямых. Точки — x и y подряд.
     */
    public static void polyline(float[] p, float width, int color) {
        int n = p == null ? 0 : p.length / 2;
        if (n < 2 || width <= 0) {
            return;
        }
        float h = width / 2;
        Tessellator t = Tessellator.getInstance();
        BufferBuilder b = t.getBuffer();
        b.begin(GL11.GL_TRIANGLE_STRIP, DefaultVertexFormats.POSITION_COLOR);
        for (int i = 0; i < n; i++) {
            float[] a = normal(p, Math.max(0, i - 1), Math.max(1, i));
            float[] c = normal(p, Math.min(n - 2, i), Math.min(n - 1, i + 1));
            float nx = a[0] + c[0];
            float ny = a[1] + c[1];
            float len = (float) Math.sqrt(nx * nx + ny * ny);
            if (len < 1e-4F) {
                nx = c[0];
                ny = c[1];
            } else {
                nx /= len;
                ny /= len;
            }
            float cos = Math.max(0.5F, nx * c[0] + ny * c[1]); // острый угол — не дальше двойной толщины
            float x = p[2 * i];
            float y = p[2 * i + 1];
            vertex(b, x + nx * h / cos, y + ny * h / cos, color);
            vertex(b, x - nx * h / cos, y - ny * h / cos, color);
        }
        t.draw();
    }

    /** Единичная нормаль к отрезку от точки i до точки j ломаной (нулевой отрезок — нормаль вверх). */
    private static float[] normal(float[] p, int i, int j) {
        float dx = p[2 * j] - p[2 * i];
        float dy = p[2 * j + 1] - p[2 * i + 1];
        float len = (float) Math.sqrt(dx * dx + dy * dy);
        return len < 1e-6F ? new float[]{0, -1} : new float[]{-dy / len, dx / len};
    }

    /** Точки контура против часовой стрелки на экране (как у прямоугольников игры), x и y подряд. */
    private static float[] path(float x, float y, float w, float h, float r) {
        r = Math.max(0, Math.min(r, Math.min(w, h) / 2));
        float[] cx = {x + w - r, x + r, x + r, x + w - r};
        float[] cy = {y + r, y + r, y + h - r, y + h - r};
        float[] start = {0, 270, 180, 90}; // градусы; на экране y вниз, поэтому убывание угла — против часовой
        float[] p = new float[4 * (SEG + 1) * 2];
        int n = 0;
        for (int c = 0; c < 4; c++) {
            for (int s = 0; s <= SEG; s++) {
                double a = Math.toRadians(start[c] - 90.0 * s / SEG);
                p[n++] = (float) (cx[c] + Math.cos(a) * r);
                p[n++] = (float) (cy[c] + Math.sin(a) * r);
            }
        }
        return p;
    }

    private static void vertex(BufferBuilder b, float x, float y, int argb) {
        b.pos(x, y, 0).color(argb >> 16 & 255, argb >> 8 & 255, argb & 255, argb >>> 24).endVertex();
    }

    /** ARGB между a и b по t (0..1). */
    public static int lerp(int a, int b, float t) {
        t = Math.max(0, Math.min(1, t));
        int out = 0;
        for (int shift = 0; shift < 32; shift += 8) {
            int ca = a >>> shift & 255;
            int cb = b >>> shift & 255;
            out |= Math.round(ca + (cb - ca) * t) << shift;
        }
        return out;
    }

    /** Цвет RGB с прозрачностью alpha (0..1). */
    public static int argb(int rgb, float alpha) {
        int a = Math.round(Math.max(0, Math.min(1, alpha)) * 255);
        return a << 24 | rgb & 0xFFFFFF;
    }
}
