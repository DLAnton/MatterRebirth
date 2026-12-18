package dlx.matterrebirth.client;

import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GLAllocation;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.renderer.vertex.VertexFormat;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Сетка проявления слоя клона (рост как в раскадровке, Антон 21.11): кусочки граней разложены по ключу 0..255 — доле
 * волны роста, на которой кусочек появляется (или укрывается мышцей). Проявившаяся часть слоя — диапазон ключей, без
 * пересборки геометрии в кадре. Наборов может быть несколько (одинаковые ключи): сам слой, его объём внутри, свечение
 * кромки и т. п. Собирается один раз при первом показе, освобождается при перезагрузке ресурсов (F3+T).
 * <p>
 * Число вызовов (5н-Т, прогон 50: клон — 67 вызовов на машину при росте и 154 при распаде, столько же в проходе теней
 * шейдерпака; вызов списка с Actinium ≈ 1,8 мкс):
 * <ul>
 * <li>Наборы с текстурой (FULL, POS_TEX) — списки отображения: каждый ключ и блоки по 4, 16 и 64 ключа (те же кусочки
 * ещё раз). Диапазон рисуется самыми крупными блоками, какие в него ложатся: не больше ~12 вызовов (до правки блоки
 * были по 4 и 16 — до 21). Из буфера видеокарты их рисовать нельзя, не изменив вида: Actinium при рисовании массивов с
 * текстурой достраивает для шейдерпака касательную и середину текстуры, а у списков даёт им нейтральные значения
 * (разбор его кода 17.12) — картинка с паком могла бы отличаться.</li>
 * <li>Наборы без текстуры (POS: светодиоды печати, свечение кромки) — один буфер вершин на видеокарте на все такие
 * наборы сетки, грани по возрастанию ключа: диапазон ключей — ОДИН вызов glDrawArrays со смещением, а подряд идущие
 * наборы (десятки наборов светодиодов) — без смены буфера и указателей (begin / end). Этому пути Actinium ничего не
 * достраивает; так же рисуется поле удержания (FieldGpu.draw, прогон 50).</li>
 * </ul>
 */
final class RevealMesh {

    static final int KEYS = 256;
    /** Формат набора: с текстурой, затенением и нормалью; только положение (свечение цветом); положение и текстура. */
    static final int FULL = 0, POS = 1, POS_TEX = 2;
    /** Формат каждого набора. */
    private final int[] formats;

    // --- наборы с текстурой: списки отображения ---
    /** Ключей в блоке по уровням, от крупного к мелкому; LEVEL_OFF — номер первого списка уровня среди блоков набора. */
    private static final int[] BLOCK = {64, 16, 4};
    private static final int[] LEVEL_OFF = {0, KEYS / 64, KEYS / 64 + KEYS / 16};
    private static final int BLOCK_LISTS = KEYS / 64 + KEYS / 16 + KEYS / 4;
    /** Первый список ключей набора; −1 — набор пуст или без текстуры. */
    private final int[] keyBase;
    /** start[k] — номер (от keyBase) первого списка с ключом не меньше k; start[KEYS] — число списков ключей. */
    private final int[] start = new int[KEYS + 1];
    /** Первый список блоков набора (все уровни подряд); −1 — блоков нет. */
    private final int[] blockBase;
    /** Есть ли в наборе кусочки: в ключе; в блоке уровня. */
    private final boolean[][] hasKey;
    private final boolean[][][] hasBlock;

    // --- наборы без текстуры: буфер вершин на видеокарте ---
    /** Буфер вершин всех наборов POS (12 байт на вершину, 4 вершины на грань); 0 — таких наборов нет или не загружен. */
    private int vbo;
    /** Граней в буфере; base[s] — номер первой грани набора s; first[s][k] — номер (от base[s]) первой грани с ключом не меньше k. */
    private int total;
    private final int[] base;
    private final int[][] first;
    /**
     * 5н-Т (17.12): слитые наборы для прохода теней. Наборы POS с номера runFrom идут пачками по runLen подряд (ярус
     * светодиодов печати: группы перелива × оттенки — различаются только цветом). В буфере после всех наборов лежит
     * ещё раз каждая пачка одним куском, грани по возрастанию ключа: там, где цвет не нужен (проход теней пишет только
     * глубину), ярус рисуется одним вызовом вместо runLen (drawRun). runBase[r] — первая грань пачки r, runFirst[r][k] —
     * номер (от runBase[r]) первой грани с ключом не меньше k.
     */
    private final int runFrom, runLen;
    private final int[] runBase;
    private final int[][] runFirst;
    /** Сколько граней пишется в буфер за один шаг загрузки (между шагами проверяется время кадра). */
    private static final int UNIT = 512;

    /** Число четырёхугольников в каждом наборе (для отчёта о гранях). */
    final int[] quads;

    /** Ключ доли волны d (0..1). */
    static int key(float d) {
        return d <= 0 ? 0 : d >= 1 ? KEYS - 1 : Math.min(KEYS - 1, (int) (d * KEYS));
    }

    /** Кусочки (до окончания загрузки; потом null). */
    private Builder src;
    /**
     * Наборы FULL: нормаль последней грани ключа (по 3 числа на ключ) и самый старший непустой ключ не выше данного
     * (−1 — нет). По ним lastNormal говорит, какую нормаль оставит после себя draw(set, 0, hi): последним вызывается
     * список с самым старшим непустым ключом, а грани в списке идут по возрастанию ключа в порядке кусочков.
     */
    private final float[][] lastN;
    private final int[][] lastKey;

    /**
     * Нормаль последней вершины, которую нарисует draw(set, 0, hi), — в out[0..2]; false — этот вызов ничего не нарисует
     * (или набор без нормалей). Нужна тем, кто рисует следом грани без своей нормали не сразу, а позже
     * (CloneRenderer.flushLate): они должны застать ту же текущую нормаль.
     */
    boolean lastNormal(int set, int hi, float[] out) {
        if (lastKey[set] == null || hi < 0) {
            return false;
        }
        int k = lastKey[set][Math.min(hi, KEYS - 1)];
        if (k < 0) {
            return false;
        }
        out[0] = lastN[set][k * 3];
        out[1] = lastN[set][k * 3 + 1];
        out[2] = lastN[set][k * 3 + 2];
        return true;
    }
    /**
     * Загрузка по шагам (Антон 25.11: в кадре на старте стадии 11–47 мс уходило на списки OpenGL): набор, этап (0 —
     * ключи, 1…3 — блоки уровней), номер; после всех наборов с текстурой — буфер наборов POS (fill, ключ ck набора cs).
     */
    private int cs, cphase, ci, ck;
    private boolean lists = true;
    private ByteBuffer fill;
    /** Сколько шагов загрузки было (кадров) и самый долгий шаг, нс — для журнала. */
    int slices;
    long maxSlice;

    /**
     * Списки выделяются сразу; staged — списки и буфер заполняются потом compileStep, понемногу за кадр, заранее,
     * иначе всё сразу.
     */
    private RevealMesh(Builder b, boolean staged) {
        src = b;
        int sets = b.formats.length;
        formats = b.formats;
        keyBase = new int[sets];
        blockBase = new int[sets];
        quads = new int[sets];
        base = new int[sets];
        first = new int[sets][];
        hasKey = new boolean[sets][KEYS];
        hasBlock = new boolean[sets][BLOCK.length][];
        lastN = new float[sets][];
        lastKey = new int[sets][];
        int n = 0;
        for (int k = 0; k < KEYS; k++) {
            start[k] = n;
            if (b.used[k]) {
                n++;
            }
        }
        start[KEYS] = n;
        for (int s = 0; s < sets; s++) {
            keyBase[s] = blockBase[s] = -1;
            for (int l = 0; l < BLOCK.length; l++) {
                hasBlock[s][l] = new boolean[KEYS / BLOCK[l]];
            }
            boolean pos = formats[s] == POS;
            if (pos) {
                first[s] = new int[KEYS + 1];
                base[s] = total;
            }
            boolean full = formats[s] == FULL;
            if (full) {
                lastN[s] = new float[KEYS * 3];
                lastKey[s] = new int[KEYS];
            }
            int top = -1;
            for (int k = 0; k < KEYS; k++) {
                if (pos) {
                    first[s][k] = quads[s];
                }
                List<float[]> list = b.lists[s][k];
                if (b.used[k] && list != null && !list.isEmpty()) {
                    hasKey[s][k] = true;
                    for (int l = 0; l < BLOCK.length; l++) {
                        hasBlock[s][l][k / BLOCK[l]] = true;
                    }
                    quads[s] += list.size();
                    if (full) {
                        float[] q = list.get(list.size() - 1);
                        lastN[s][k * 3] = q[21];
                        lastN[s][k * 3 + 1] = q[22];
                        lastN[s][k * 3 + 2] = q[23];
                        top = k;
                    }
                }
                if (full) {
                    lastKey[s][k] = top;
                }
            }
            if (pos) {
                first[s][KEYS] = quads[s];
                total += quads[s];
            } else if (n > 0) {
                keyBase[s] = GLAllocation.generateDisplayLists(n);
                blockBase[s] = GLAllocation.generateDisplayLists(BLOCK_LISTS);
            }
        }
        // слитые пачки наборов POS — после всех наборов
        int runs = b.runLen > 0 && b.runFrom >= 0 ? Math.max(0, (sets - b.runFrom) / b.runLen) : 0;
        for (int r = 0; r < runs; r++) {
            for (int s = b.runFrom + r * b.runLen; s < b.runFrom + (r + 1) * b.runLen; s++) {
                if (formats[s] != POS) {
                    runs = 0; // пачки заявлены не по наборам POS: без слитых наборов
                }
            }
        }
        runFrom = b.runFrom;
        runLen = runs > 0 ? b.runLen : 0;
        runBase = new int[runs];
        runFirst = new int[runs][KEYS + 1];
        for (int r = 0; r < runs; r++) {
            runBase[r] = total;
            int n2 = 0;
            for (int k = 0; k < KEYS; k++) {
                runFirst[r][k] = n2;
                for (int s = runFrom + r * runLen; s < runFrom + (r + 1) * runLen; s++) {
                    List<float[]> list = b.lists[s][k];
                    if (list != null) {
                        n2 += list.size();
                    }
                }
            }
            runFirst[r][KEYS] = n2;
            total += n2;
        }
        if (!staged) {
            compileAll();
        }
    }

    /** Загружено ли всё. */
    boolean compiled() {
        return src == null;
    }

    /** Догрузить всё сейчас (сетка понадобилась раньше, чем загрузилась заранее). */
    void compileAll() {
        while (src != null) {
            compileUnit();
        }
    }

    /** Загружать, пока не пройдёт budgetNanos; true — всё загружено. */
    boolean compileStep(long budgetNanos) {
        if (src == null) {
            return true;
        }
        long t0 = System.nanoTime();
        do {
            compileUnit();
        } while (src != null && System.nanoTime() - t0 < budgetNanos);
        slices++;
        maxSlice = Math.max(maxSlice, System.nanoTime() - t0);
        return src == null;
    }

    /**
     * Один шаг. Наборы с текстурой: один список — ключ набора, затем блоки по уровням. Потом наборы POS: около UNIT
     * граней в буфер в памяти (наборы по порядку, в наборе — по возрастанию ключа), последним шагом буфер уходит на
     * видеокарту. Кончилось всё — кусочки больше не нужны.
     */
    private void compileUnit() {
        Builder b = src;
        int sets = formats.length;
        while (lists && cs < sets) {
            if (keyBase[cs] < 0) {
                cs++;
                cphase = ci = 0;
                continue;
            }
            int fmt = formats[cs];
            VertexFormat vf = fmt == FULL ? DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL : DefaultVertexFormats.POSITION_TEX;
            if (cphase == 0) {
                while (ci < KEYS && !b.used[ci]) {
                    ci++;
                }
                if (ci < KEYS) {
                    GlStateManager.glNewList(keyBase[cs] + start[ci], GL11.GL_COMPILE);
                    if (hasKey[cs][ci]) {
                        emitAll(b.lists[cs][ci], fmt, vf);
                    }
                    GlStateManager.glEndList();
                    ci++;
                    return;
                }
                cphase = 1;
                ci = 0;
            }
            int l = cphase - 1, size = BLOCK[l];
            boolean[] has = hasBlock[cs][l];
            if (ci < has.length) {
                GlStateManager.glNewList(blockBase[cs] + LEVEL_OFF[l] + ci, GL11.GL_COMPILE);
                if (has[ci]) {
                    Tessellator tess = Tessellator.getInstance();
                    BufferBuilder buf = tess.getBuffer();
                    buf.begin(GL11.GL_QUADS, vf);
                    for (int k = ci * size; k < (ci + 1) * size; k++) {
                        List<float[]> list = b.lists[cs][k];
                        if (list != null) {
                            for (float[] q : list) {
                                emit(buf, fmt, q);
                            }
                        }
                    }
                    tess.draw();
                }
                GlStateManager.glEndList();
                ci++;
                return;
            }
            if (cphase < BLOCK.length) {
                cphase++;
            } else {
                cs++;
                cphase = 0;
            }
            ci = 0;
        }
        if (lists) {
            lists = false;
            cs = ck = 0;
        }
        if (total > 0 && vbo == 0) {
            if (fill == null) {
                fill = BufferUtils.createByteBuffer(total * 48);
            }
            int done = 0;
            // cs: наборы по порядку, за ними слитые пачки (sets + номер пачки) — в том же порядке, что base и runBase
            int all = sets + runBase.length;
            while (cs < all && done < UNIT) {
                if (cs < sets && formats[cs] != POS || ck >= KEYS) {
                    cs++;
                    ck = 0;
                    continue;
                }
                int s0 = cs < sets ? cs : runFrom + (cs - sets) * runLen, s1 = cs < sets ? cs : s0 + runLen - 1;
                for (int st = s0; st <= s1; st++) {
                    List<float[]> list = b.lists[st][ck];
                    if (list != null) {
                        for (float[] q : list) {
                            for (int i = 0; i < 20; i += 5) {
                                fill.putFloat(q[i]).putFloat(q[i + 1]).putFloat(q[i + 2]);
                            }
                        }
                        done += list.size();
                    }
                }
                ck++;
            }
            if (cs < all) {
                return;
            }
            fill.flip();
            int id = OpenGlHelper.glGenBuffers();
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, id);
            OpenGlHelper.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, fill, OpenGlHelper.GL_STATIC_DRAW);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            vbo = id;
            fill = null;
            return;
        }
        src = null;
    }

    private static void emitAll(List<float[]> list, int fmt, VertexFormat vf) {
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_QUADS, vf);
        for (float[] q : list) {
            emit(buf, fmt, q);
        }
        tess.draw();
    }

    /** q: 4 вершины × (x, y, z, u, v), затем затенение и нормаль (для FULL). */
    private static void emit(BufferBuilder buf, int fmt, float[] q) {
        for (int i = 0; i < 4; i++) {
            int o = i * 5;
            buf.pos(q[o], q[o + 1], q[o + 2]);
            if (fmt != POS) {
                buf.tex(q[o + 3], q[o + 4]);
            }
            if (fmt == FULL) {
                buf.color(q[20], q[20], q[20], 1F).normal(q[21], q[22], q[23]);
            }
            buf.endVertex();
        }
    }

    /** Буфер наборов POS, который сейчас привязан с включённым массивом вершин (0 — нет). */
    private static int bound;
    /** Идёт пачка вызовов (begin … end): привязка между вызовами не снимается. */
    private static boolean batch;

    /**
     * Начало пачки: несколько draw наборов POS подряд БЕЗ другой отрисовки между ними (цикл светодиодов, свечение
     * кромки) — буфер и указатель ставятся один раз. Между begin и end нельзя рисовать ничем другим (tess.draw ждёт
     * выключенной привязки буфера). Обязательно парой с end в finally.
     */
    static void begin() {
        batch = true;
    }

    static void end() {
        batch = false;
        unbind();
    }

    /**
     * Посреди пачки нужно нарисовать чем-то другим (список отображения, tess.draw): снять привязку буфера; следующий
     * draw набора POS поставит её снова. Вне пачки ничего не делает.
     */
    static void pause() {
        unbind();
    }

    private static void unbind() {
        if (bound == 0) {
            return;
        }
        GlStateManager.glDisableClientState(GL11.GL_VERTEX_ARRAY);
        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        bound = 0;
    }

    /** Грани буфера наборов POS с номера from, n штук — одним вызовом. */
    private void range(int from, int n) {
        if (bound != vbo) {
            unbind();
            // те же вызовы, что у неба Minecraft из буфера видеокарты: указатель со смещением в привязанном буфере.
            // Цвет, нормаль и координаты карты освещения берутся текущие — как у списков отображения этих наборов
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vbo);
            GlStateManager.glVertexPointer(3, GL11.GL_FLOAT, 12, 0);
            GlStateManager.glEnableClientState(GL11.GL_VERTEX_ARRAY);
            bound = vbo;
        }
        GlStateManager.glDrawArrays(GL11.GL_QUADS, from * 4, n * 4);
        RenderDebug.drewRange();
        if (!batch) {
            unbind();
        }
    }

    /**
     * Все наборы пачки, начинающейся с набора fromSet (см. runFrom), для ключей lo..hi — одним вызовом, текущим цветом:
     * те же грани, что дали бы draw по каждому набору пачки, но в порядке ключей. Только там, где цвет не важен (проход
     * теней). false — такой пачки нет (рисовать наборы по одному).
     */
    boolean drawRun(int fromSet, int lo, int hi) {
        if (runLen <= 0 || fromSet < runFrom || (fromSet - runFrom) % runLen != 0) {
            return false;
        }
        int r = (fromSet - runFrom) / runLen;
        if (r >= runBase.length) {
            return false;
        }
        lo = Math.max(lo, 0);
        hi = Math.min(hi, KEYS - 1);
        if (hi < lo) {
            return true;
        }
        int a = runFirst[r][lo], n = runFirst[r][hi + 1] - a;
        if (n > 0 && vbo != 0) {
            range(runBase[r] + a, n);
        }
        return true;
    }

    /**
     * Нарисовать набор set для ключей lo..hi включительно. Набор с текстурой — списками: самыми крупными блоками, какие
     * ложатся в диапазон, по краям — списки отдельных ключей; пустые не вызываются. Набор POS — одним вызовом из буфера.
     */
    void draw(int set, int lo, int hi) {
        lo = Math.max(lo, 0);
        hi = Math.min(hi, KEYS - 1);
        if (hi < lo) {
            return;
        }
        if (formats[set] == POS) {
            int a = first[set][lo], n = first[set][hi + 1] - a;
            if (n <= 0 || vbo == 0) {
                return;
            }
            range(base[set] + a, n);
            return;
        }
        if (keyBase[set] < 0) {
            return;
        }
        if (bound != 0) {
            unbind(); // список посреди пачки POS: привязку снять, иначе запись массивов списка пойдёт не туда
        }
        boolean[] keys = hasKey[set];
        for (int k = lo; k <= hi; ) {
            int l = 0;
            while (l < BLOCK.length && (k % BLOCK[l] != 0 || k + BLOCK[l] - 1 > hi)) {
                l++;
            }
            if (l < BLOCK.length) {
                if (hasBlock[set][l][k / BLOCK[l]]) {
                    RenderDebug.list(blockBase[set] + LEVEL_OFF[l] + k / BLOCK[l]);
                }
                k += BLOCK[l];
            } else {
                if (keys[k]) {
                    RenderDebug.list(keyBase[set] + start[k]);
                }
                k++;
            }
        }
    }

    /** Есть ли что рисовать в ключах lo..hi. */
    boolean any(int lo, int hi) {
        lo = Math.max(lo, 0);
        hi = Math.min(hi, KEYS - 1);
        return hi >= lo && start[hi + 1] > start[lo];
    }

    void delete() {
        for (int s = 0; s < keyBase.length; s++) {
            if (keyBase[s] >= 0) {
                GLAllocation.deleteDisplayLists(keyBase[s], start[KEYS]);
                keyBase[s] = -1;
            }
            if (blockBase[s] >= 0) {
                GLAllocation.deleteDisplayLists(blockBase[s], BLOCK_LISTS);
                blockBase[s] = -1;
            }
        }
        if (vbo != 0) {
            if (bound == vbo) {
                unbind();
            }
            OpenGlHelper.glDeleteBuffers(vbo);
            vbo = 0;
        }
        fill = null;
    }

    /** Сбор кусочков по ключам; компиляция — в потоке отрисовки. */
    /** Кусочки одного набора по ключам и их порядок внутри ключа (Builder.keep). */
    static final class Kept {
        final float[][][] q = new float[KEYS][][];
        final float[][] o = new float[KEYS][];
    }

    /**
     * Нарисовать сразу, без списков, кусочки ключа key с порядком от lo (не включая) до hi (включая): ключ на фронте
     * разборки рисуется по одному кусочку — иначе при медленном распаде ключ живёт секунды и тело уходит порциями.
     */
    static void drawKept(Kept k, int key, int fmt, float lo, float hi) {
        if (k == null || key < 0 || key >= KEYS || k.q[key] == null) {
            return;
        }
        float[][] q = k.q[key];
        float[] o = k.o[key];
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_QUADS, fmt == FULL ? DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL
                : fmt == POS_TEX ? DefaultVertexFormats.POSITION_TEX : DefaultVertexFormats.POSITION);
        for (int i = 0; i < q.length; i++) {
            if (o[i] > lo && o[i] <= hi) {
                emit(buf, fmt, q[i]);
            }
        }
        tess.draw();
        RenderDebug.drew();
    }

    static final class Builder {
        private final int[] formats;
        private final List<float[]>[][] lists;
        private final boolean[] used = new boolean[KEYS];

        @SuppressWarnings("unchecked")
        Builder(int... formats) {
            this.formats = formats;
            lists = new List[formats.length][KEYS];
        }

        /** Наборы POS с номера from идут пачками по len: каждую пачку можно рисовать и одним вызовом (drawRun). */
        private int runFrom = -1, runLen;

        Builder runs(int from, int len) {
            runFrom = from;
            runLen = len;
            return this;
        }

        /** Четырёхугольник набора set с ключом key (см. emit). */
        void add(int set, int key, float[] q) {
            List<float[]> l = lists[set][key];
            if (l == null) {
                l = lists[set][key] = new ArrayList<>();
            }
            l.add(q);
            used[key] = true;
        }

        /** Порядок кусочка внутри своего ключа (addOrdered): по нему фронт снимает кусочки по одному, а не ключом разом. */
        private java.util.IdentityHashMap<float[], Float> orders;

        /** Как add, но с порядком 0..1 (ключ = key(order)): см. keep и drawKept. */
        void addOrdered(int set, int key, float[] q, float order) {
            add(set, key, q);
            if (orders == null) {
                orders = new java.util.IdentityHashMap<>();
            }
            orders.put(q, order);
        }

        /**
         * Кусочки набора set по ключам с порядком внутри ключа — оставить в памяти (звать до загрузки списков). У
         * кусочков без своего порядка он раскладывается по ключу равномерно (по месту кусочка).
         */
        Kept keep(int set) {
            Kept k = new Kept();
            for (int key = 0; key < KEYS; key++) {
                List<float[]> l = lists[set][key];
                if (l == null || l.isEmpty()) {
                    continue;
                }
                int n = l.size();
                k.q[key] = l.toArray(new float[n][]);
                k.o[key] = new float[n];
                for (int i = 0; i < n; i++) {
                    float[] q = k.q[key][i];
                    Float f = orders == null ? null : orders.get(q);
                    if (f != null) {
                        k.o[key][i] = f;
                    } else {
                        int h = Float.floatToIntBits(q[0] + q[10]) * 73856093 ^ Float.floatToIntBits(q[1] + q[11]) * 19349663
                                ^ Float.floatToIntBits(q[2] + q[12]) * 83492791;
                        h ^= h >>> 15;
                        k.o[key][i] = (key + (h & 0xFFFF) / 65536F) / KEYS;
                    }
                }
            }
            return k;
        }

        /** Сетка, загружаемая заранее (staged), — ей отдаст build; null — нет. */
        private RevealMesh staged;
        /** build уже отдал сетку: её освободит владелец. */
        private boolean taken;

        /** Сетка для показа: загружаемая заранее догружается сейчас, иначе собирается вся сразу. */
        RevealMesh build() {
            taken = true;
            if (staged != null) {
                staged.compileAll();
                return staged;
            }
            return new RevealMesh(this, false);
        }

        /** Загрузить часть списков заранее (budgetNanos); true — всё загружено. */
        boolean stage(long budgetNanos) {
            if (staged == null) {
                staged = new RevealMesh(this, true);
            }
            return staged.compileStep(budgetNanos);
        }

        /** Загружаемая заранее сетка (журнал), или null. */
        RevealMesh staged() {
            return staged;
        }

        /** Сетка не понадобилась (F3+T, уже есть): освободить загруженное заранее. */
        void discard() {
            if (staged != null && !taken) {
                staged.delete();
                staged = null;
            }
        }
    }
}
