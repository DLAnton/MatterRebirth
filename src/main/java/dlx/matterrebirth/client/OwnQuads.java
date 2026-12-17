package dlx.matterrebirth.client;

import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

/**
 * 5н-Т (17.12): грани «место + цвет» (16 байт на вершину, как DefaultVertexFormats.POSITION_COLOR) без буфера игры.
 * v() пишет вершину либо в буфер игры (buf != null — прежний путь, он же образец для сверки), либо готовыми числами в
 * запас; draw() отдаёт запас в свой буфер видеокарты одним копированием и рисует одним вызовом. С шейдерпаком буфер игры
 * стоил копии Actinium и его обхода каждой вершины (~7,5 нс на вершину); без текстуры у своего буфера Actinium ничего не
 * достраивает (так же рисуются поле, светодиоды печати и плотные частицы). Только поток отрисовки.
 */
final class OwnQuads {
    static final boolean LE = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
    private static int[] w = new int[16384];
    private static int wn;
    private static int vbo;
    private static ByteBuffer up;
    private static IntBuffer upi;
    private static boolean bad;

    private OwnQuads() {
    }

    /** Годится ли свой путь (порядок байт обычный, сбоев не было). */
    static boolean on() {
        return LE && !bad;
    }

    static String status() {
        return bad ? "own buffer of glow quads is OFF after a failure" : "own buffer of glow quads ok";
    }

    static void begin() {
        wn = 0;
    }

    /** Чисел в запасе (4 на вершину). */
    static int size() {
        return wn;
    }

    static int at(int i) {
        return w[i];
    }

    /** Вершина: в буфер игры или в запас. Цвет — как BufferBuilder.color(float…): (int) (c · 255) на канал, значения 0..1. */
    static void v(BufferBuilder buf, float x, float y, float z, float r, float g, float b, float a) {
        if (buf != null) {
            buf.pos(x, y, z).color(r, g, b, a).endVertex();
            return;
        }
        int n = wn;
        if (n + 4 > w.length) {
            w = java.util.Arrays.copyOf(w, w.length * 2);
        }
        int[] q = w;
        q[n] = Float.floatToRawIntBits(x);
        q[n + 1] = Float.floatToRawIntBits(y);
        q[n + 2] = Float.floatToRawIntBits(z);
        q[n + 3] = ((int) (a * 255.0F) & 255) << 24 | ((int) (b * 255.0F) & 255) << 16 | ((int) (g * 255.0F) & 255) << 8 | ((int) (r * 255.0F) & 255);
        wn = n + 4;
    }

    /** Готовые вершины (4 числа на вершину: место и цвет, как пишет v) — в запас; n — чисел. */
    static void add(int[] q, int n) {
        int at = wn;
        if (at + n > w.length) {
            w = java.util.Arrays.copyOf(w, Math.max(w.length * 2, at + n));
        }
        System.arraycopy(q, 0, w, at, n);
        wn = at + n;
    }

    /**
     * Запас — в свой буфер и на экран (GL_QUADS). Состояние OpenGL — то, что стояло бы перед tess.draw(). false — не вышло
     * (тогда запас надо отдать буферу игры: toGame).
     */
    static boolean draw() {
        if (wn == 0) {
            return true;
        }
        if (!on()) {
            return false;
        }
        boolean drawn = false;
        try {
            if (up == null || upi.capacity() < wn) {
                up = BufferUtils.createByteBuffer(Math.max(w.length, wn) * 4);
                upi = up.asIntBuffer();
            }
            if (vbo == 0) {
                vbo = OpenGlHelper.glGenBuffers();
            }
            upi.clear();
            upi.put(w, 0, wn);
            up.clear();
            up.limit(wn * 4);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vbo);
            OpenGlHelper.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, up, GL15.GL_STREAM_DRAW);
            GlStateManager.glVertexPointer(3, GL11.GL_FLOAT, 16, 0);
            GlStateManager.glEnableClientState(GL11.GL_VERTEX_ARRAY);
            GlStateManager.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, 16, 12);
            GlStateManager.glEnableClientState(GL11.GL_COLOR_ARRAY);
            GlStateManager.glDrawArrays(GL11.GL_QUADS, 0, wn / 4);
            drawn = true;
        } catch (Throwable e) {
            bad = true;
            RenderDebug.must(null, "glow quads: their own buffer on the video card failed, the game's vertex builder as before from now on: " + e);
        }
        try {
            GlStateManager.glDisableClientState(GL11.GL_COLOR_ARRAY);
            GlStateManager.glDisableClientState(GL11.GL_VERTEX_ARRAY);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            GlStateManager.resetColor(); // отрисовка с цветом вершин сбивает запомненный цвет (как после буфера игры)
        } catch (Throwable ignored) {
        }
        return drawn;
    }

    /** Запас — в буфер игры (уже начатый с POSITION_COLOR): запасной путь, если свой буфер не вышел. */
    static void toGame(BufferBuilder buf) {
        if (wn == 0) {
            return;
        }
        if (buf.getVertexFormat().getIntegerSize() == 4) {
            buf.addVertexData(java.util.Arrays.copyOf(w, wn));
            return;
        }
        for (int i = 0; i < wn; i += 4) {
            int c = w[i + 3];
            buf.pos(Float.intBitsToFloat(w[i]), Float.intBitsToFloat(w[i + 1]), Float.intBitsToFloat(w[i + 2])).color(c & 255, c >> 8 & 255, c >> 16 & 255, c >>> 24).endVertex();
        }
    }

    /** Состояние быстрого пути одного места: 0..OK−1 — идёт сверка с буфером игры, OK — включён, −1 — выключен насовсем. */
    static final int OK = 3;

    /**
     * Один порядок для всех мест (лучи, ореол колец): buf = start(state); грани через v(buf, …); если buf != null и
     * checking(state) — begin(), те же грани через v(null, …), state = check(state, buf, имя); в конце end(buf).
     * start: null — быстрый путь (запас начат), иначе начатый буфер игры (POSITION_COLOR, GL_QUADS).
     */
    static BufferBuilder start(int state) {
        if (state == OK && on()) {
            wn = 0;
            return null;
        }
        BufferBuilder buf = Tessellator.getInstance().getBuffer();
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
        return buf;
    }

    /** Идёт ли ещё сверка этого места с буфером игры. */
    static boolean checking(int state) {
        return state >= 0 && state < OK && on();
    }

    /** Рисует собранное: запас своим буфером (не вышло — буфером игры) либо буфер игры, начатый в start. */
    static void end(BufferBuilder buf) {
        Tessellator tess = Tessellator.getInstance();
        if (buf == null) {
            if (draw()) {
                return;
            }
            buf = tess.getBuffer();
            buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
            toGame(buf);
        }
        tess.draw();
    }

    static String status(int state) {
        return state == OK ? "fast writer ok" : state < 0 ? "fast writer is OFF" : "fast writer is being checked";
    }

    /**
     * Шаг сверки места what: buf — грани, только что собранные буфером игры (ещё не нарисованы), запас — те же грани
     * быстрой записью. Возвращает новое состояние; пустая сборка ничего не меняет.
     */
    static int check(int state, BufferBuilder buf, String what) {
        int next;
        String res;
        try {
            int count = buf.getVertexCount();
            if (count == 0 && wn == 0) {
                return state;
            }
            int d = differs(buf);
            next = d == 0 ? state + 1 : -1;
            res = count + " vertices: " + (d == 0 ? "0 numbers differ" + (next == OK ? ", fast writer is on from now" : "")
                    : (d < 0 ? "the format or the count is different (" + buf.getVertexFormat().getIntegerSize() + " numbers per vertex, " + wn + " written)"
                    : d + " numbers differ") + " - fast writer stays off");
        } catch (Throwable e) {
            next = -1;
            res = "the check failed, fast writer stays off: " + e;
        }
        RenderDebug.must(null, what + ": fast writer against the game's vertex builder, " + res);
        return next;
    }

    /**
     * Сверка: вершины, только что собранные буфером игры (ещё не нарисованы), против запаса тех же граней.
     * Возвращает число разошедшихся чисел; −1 — другой формат или другое число вершин.
     */
    static int differs(BufferBuilder buf) {
        if (buf.getVertexFormat().getIntegerSize() != 4 || wn != buf.getVertexCount() * 4) {
            return -1;
        }
        IntBuffer ib = buf.getByteBuffer().asIntBuffer();
        int diff = 0;
        for (int k = 0; k < wn; k++) {
            if (ib.get(k) != w[k]) {
                diff++;
            }
        }
        return diff;
    }
}
