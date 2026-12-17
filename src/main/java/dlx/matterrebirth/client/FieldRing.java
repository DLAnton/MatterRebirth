package dlx.matterrebirth.client;

import net.minecraft.client.renderer.OpenGlHelper;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GL44;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

/**
 * 5н-Т (17.12, прогон 59): общий буфер видеокарты полей с кромкой, отображённый в память насовсем (OpenGL 4.4,
 * glBufferStorage + постоянное отображение). Потоки расчёта пачки (FieldBatch) пишут готовые вершины прямо в него —
 * отдельной передачи нет. Раньше запас пачки уходил в буфер каждой машины через glBufferData: 16 МБ за кадр при 19
 * машинах под деструктором, около 2 мс потока отрисовки (прогон 59: «writing and handing over 2.064 ms»).
 *
 * Буфер поделён на RING отрезков, пачка каждого кадра пишет в следующий. Отрезок читают отрисовка его кадра и повтор в
 * следующем кадре (поле через кадр берёт прошлые вершины); заново в него пишут через RING пачек. Перед записью ждём
 * метку видеокарты, поставленную две пачки назад: она стоит после всех вызовов, читавших этот отрезок. Метка — запрос
 * времени (glQueryCounter GL_TIMESTAMP): его ответ готов, когда видеокарта выполнила всё, что было до него.
 *
 * Нет OpenGL 4.4, отказ или сбой — пачка работает как раньше (запас в памяти и glBufferData в буфер машины).
 * Только поток отрисовки (кроме записи потоков в ints() между begin и концом раздачи).
 */
final class FieldRing {
    private static final int RING = 4;
    /** Отрезок — кратно стольким вершинам (4 МБ); весь буфер — не больше MAX_SEG вершин на отрезок (192 МБ на все). */
    private static final int STEP = 1 << 18, MAX_SEG = (192 << 20) / 16 / RING;
    private static int buf, old;
    private static IntBuffer ints;
    private static int seg, turn;
    private static final int[] FENCE = new int[3];
    private static final boolean[] FENCE_SET = new boolean[3];
    private static boolean bad, absent;
    /** /mrtest load: пачек через этот буфер, ожидание метки видеокарты (нс), пересозданий буфера. */
    static int dbgBatches, dbgMade;
    static long dbgWaitNs;

    private FieldRing() {
    }

    static String status() {
        return bad ? "shared mapped buffer is OFF after a failure, glBufferData per machine as before"
                : absent ? "no OpenGL 4.4 here, glBufferData per machine as before"
                : buf == 0 ? "shared mapped buffer not made yet" : "shared mapped buffer ok, " + (long) seg * 16 * RING / (1 << 20) + " MB";
    }

    /** Буфер видеокарты (для привязки при отрисовке). */
    static int buffer() {
        return buf;
    }

    /** Отображение всего буфера числами (4 на вершину). */
    static IntBuffer ints() {
        return ints;
    }

    /** Вершин в отрезке. */
    static int segment() {
        return seg;
    }

    /**
     * Отрезок для пачки этого кадра на want вершин: номер его первой вершины в буфере; −1 — общего буфера нет (пачка
     * идёт прежним путём). Ждёт, пока видеокарта дочитает отрезок, и ставит метку этого кадра.
     */
    static int begin(int want) {
        if (bad || absent || !OwnQuads.LE) {
            return -1;
        }
        try {
            if (old != 0) { // прошлый буфер после пересоздания: его повторы отрисованы в прошлом кадре
                OpenGlHelper.glDeleteBuffers(old);
                old = 0;
            }
            if (buf == 0 || seg < want) {
                if (!org.lwjgl.opengl.GLContext.getCapabilities().OpenGL44) {
                    absent = true;
                    return -1;
                }
                if (want > MAX_SEG) {
                    return -1; // столько не держим: эта пачка — прежним путём
                }
                // растёт не меньше чем вдвое: пересоздание — редкость, а не каждый кадр, пока машин с кромкой прибывает
                int s = Math.min(MAX_SEG, Math.max((want + STEP - 1) / STEP * STEP, seg * 2));
                long bytes = (long) s * 16 * RING;
                int flags = GL30.GL_MAP_WRITE_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
                int made = OpenGlHelper.glGenBuffers();
                ByteBuffer map;
                try {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, made);
                    GL44.glBufferStorage(GL15.GL_ARRAY_BUFFER, bytes, flags);
                    map = GL30.glMapBufferRange(GL15.GL_ARRAY_BUFFER, 0L, bytes, flags, null);
                } finally {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                }
                if (map == null || map.capacity() < bytes) {
                    OpenGlHelper.glDeleteBuffers(made);
                    throw new IllegalStateException("the buffer was not mapped");
                }
                old = buf; // повторы этого кадра ещё читают прежний буфер: он уйдёт в следующей пачке
                buf = made;
                ints = map.order(ByteOrder.nativeOrder()).asIntBuffer();
                seg = s;
                turn = 0;
                for (int i = 0; i < FENCE_SET.length; i++) {
                    FENCE_SET[i] = false; // новый буфер никто не читал
                }
                dbgMade++;
            }
            int n = turn++;
            int w = (n + 1) % FENCE.length; // метка двухпачечной давности (их три: n−2 лежит там же, куда ляжет n+1)
            if (FENCE_SET[w]) {
                long t0 = System.nanoTime();
                GL33.glGetQueryObjectui64(FENCE[w], GL15.GL_QUERY_RESULT); // ждёт, пока ответ будет готов
                dbgWaitNs += System.nanoTime() - t0;
                FENCE_SET[w] = false;
            }
            int c = n % FENCE.length;
            if (FENCE[c] == 0) {
                FENCE[c] = GL15.glGenQueries();
            }
            GL33.glQueryCounter(FENCE[c], GL33.GL_TIMESTAMP);
            FENCE_SET[c] = true;
            dbgBatches++;
            return n % RING * seg;
        } catch (Throwable e) {
            fail(e);
            return -1;
        }
    }

    static void fail(Throwable e) {
        if (!bad) {
            bad = true;
            RenderDebug.must(null, "holding field: the shared mapped buffer on the video card failed, glBufferData per machine as before from now on: " + e);
        }
    }
}
