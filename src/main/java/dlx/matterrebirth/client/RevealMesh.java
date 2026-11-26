package dlx.matterrebirth.client;

import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GLAllocation;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.renderer.vertex.VertexFormat;
import org.lwjgl.opengl.GL11;

import java.util.ArrayList;
import java.util.List;

/**
 * Сетка проявления слоя клона (рост как в раскадровке, Антон 21.11): кусочки граней разложены по ключу 0..255 — доле
 * волны роста, на которой кусочек появляется (или укрывается мышцей). Каждый непустой ключ — свой список отображения,
 * проявившаяся часть слоя — готовые списки на диапазон ключей, без пересборки
 * геометрии в кадре. Наборов может быть несколько (одинаковые ключи): сам слой, его объём внутри, свечение кромки и т. п.
 * Собирается один раз при первом показе, освобождается при перезагрузке ресурсов (F3+T).
 * <p>
 * Блоки (23.11, просадка с 11 машинами на мышцах): с Actinium каждый список — отдельный вызов отрисовки, а кусочков в
 * ключе единицы, поэтому диапазон рисуется блоками — те же кусочки ещё раз, по 16 и по 4 ключа в одном списке (у
 * светодиодов, которые рисуются полосой в 8 ключей, — только по 4). Готовая часть слоя — не больше ~20 вызовов вместо
 * до 256.
 */
final class RevealMesh {

    static final int KEYS = 256;
    /** Формат набора: с текстурой, затенением и нормалью; только положение (свечение цветом); положение и текстура. */
    static final int FULL = 0, POS = 1, POS_TEX = 2;
    /** Первый список набора; −1 — набор пуст. */
    private final int[] base;
    /** start[k] — номер (от base) первого списка с ключом не меньше k; start[KEYS] — число списков. */
    private final int[] start = new int[KEYS + 1];
    /** Число четырёхугольников в каждом наборе (для отчёта о гранях). */
    final int[] quads;
    /** Ключей в блоке: крупный и мелкий. */
    private static final int BIG = 16, SMALL = 4;
    /** Первый список блоков набора (по BIG и по SMALL ключей); −1 — блоков нет. */
    private final int[] big, small;
    /** Есть ли в наборе кусочки: в ключе, в крупном блоке, в мелком блоке. */
    private final boolean[][] hasKey, hasBig, hasSmall;

    /** Ключ доли волны d (0..1). */
    static int key(float d) {
        return d <= 0 ? 0 : d >= 1 ? KEYS - 1 : Math.min(KEYS - 1, (int) (d * KEYS));
    }

    /** Кусочки (до окончания загрузки списков; потом null). */
    private Builder src;
    /** Загрузка списков по шагам (Антон 25.11: в кадре на старте стадии 11–47 мс уходило на списки OpenGL): набор, этап (ключи, крупные блоки, мелкие), номер. */
    private int cs, cphase, ci;
    /** Сколько шагов загрузки было (кадров) и самый долгий шаг, нс — для журнала. */
    int slices;
    long maxSlice;

    /**
     * Списки выделяются сразу; staged — заполняются потом compileStep, понемногу за кадр, заранее,
     * иначе всё сразу, как раньше.
     */
    private RevealMesh(Builder b, boolean staged) {
        src = b;
        int sets = b.formats.length;
        base = new int[sets];
        quads = new int[sets];
        big = new int[sets];
        small = new int[sets];
        hasKey = new boolean[sets][KEYS];
        hasBig = new boolean[sets][KEYS / BIG];
        hasSmall = new boolean[sets][KEYS / SMALL];
        int n = 0;
        for (int k = 0; k < KEYS; k++) {
            start[k] = n;
            if (b.used[k]) {
                n++;
            }
        }
        start[KEYS] = n;
        for (int s = 0; s < sets; s++) {
            base[s] = n == 0 ? -1 : GLAllocation.generateDisplayLists(n);
            big[s] = small[s] = -1;
            if (n == 0) {
                continue;
            }
            for (int k = 0; k < KEYS; k++) {
                List<float[]> list = b.lists[s][k];
                if (b.used[k] && list != null && !list.isEmpty()) {
                    hasKey[s][k] = hasBig[s][k / BIG] = hasSmall[s][k / SMALL] = true;
                    quads[s] += list.size();
                }
            }
            if (b.formats[s] != POS) {
                big[s] = GLAllocation.generateDisplayLists(KEYS / BIG);
            }
            small[s] = GLAllocation.generateDisplayLists(KEYS / SMALL);
        }
        if (!staged) {
            compileAll();
        }
    }

    /** Загружены ли все списки. */
    boolean compiled() {
        return src == null;
    }

    /** Догрузить всё сейчас (сетка понадобилась раньше, чем загрузилась заранее). */
    void compileAll() {
        while (src != null) {
            compileUnit();
        }
    }

    /** Загружать списки, пока не пройдёт budgetNanos; true — всё загружено. */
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

    /** Один список: ключ набора, затем крупные блоки, затем мелкие; кончились наборы — кусочки больше не нужны. */
    private void compileUnit() {
        Builder b = src;
        int sets = base.length;
        while (cs < sets) {
            if (base[cs] < 0) {
                cs++;
                continue;
            }
            int fmt = b.formats[cs];
            VertexFormat vf = fmt == FULL ? DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL
                    : fmt == POS_TEX ? DefaultVertexFormats.POSITION_TEX : DefaultVertexFormats.POSITION;
            if (cphase == 0) {
                while (ci < KEYS && !b.used[ci]) {
                    ci++;
                }
                if (ci < KEYS) {
                    GlStateManager.glNewList(base[cs] + start[ci], GL11.GL_COMPILE);
                    if (hasKey[cs][ci]) {
                        emitAll(b.lists[cs][ci], fmt, vf);
                    }
                    GlStateManager.glEndList();
                    ci++;
                    return;
                }
                cphase = big[cs] >= 0 ? 1 : 2;
                ci = 0;
            }
            int size = cphase == 1 ? BIG : SMALL;
            int first = cphase == 1 ? big[cs] : small[cs];
            boolean[] has = cphase == 1 ? hasBig[cs] : hasSmall[cs];
            if (ci < has.length) {
                GlStateManager.glNewList(first + ci, GL11.GL_COMPILE);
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
            if (cphase == 1) {
                cphase = 2;
                ci = 0;
                continue;
            }
            cs++;
            cphase = 0;
            ci = 0;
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

    /**
     * Нарисовать набор set для ключей lo..hi включительно: целые крупные блоки, затем целые мелкие, по краям — списки
     * отдельных ключей; пустые не вызываются.
     */
    void draw(int set, int lo, int hi) {
        lo = Math.max(lo, 0);
        hi = Math.min(hi, KEYS - 1);
        if (hi < lo || base[set] < 0) {
            return;
        }
        for (int k = lo; k <= hi; ) {
            if (big[set] >= 0 && k % BIG == 0 && k + BIG - 1 <= hi) {
                if (hasBig[set][k / BIG]) {
                    RenderDebug.list(big[set] + k / BIG);
                }
                k += BIG;
            } else if (k % SMALL == 0 && k + SMALL - 1 <= hi) {
                if (hasSmall[set][k / SMALL]) {
                    RenderDebug.list(small[set] + k / SMALL);
                }
                k += SMALL;
            } else {
                if (hasKey[set][k]) {
                    RenderDebug.list(base[set] + start[k]);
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
        for (int s = 0; s < base.length; s++) {
            if (base[s] >= 0) {
                GLAllocation.deleteDisplayLists(base[s], start[KEYS]);
                base[s] = -1;
            }
            if (big[s] >= 0) {
                GLAllocation.deleteDisplayLists(big[s], KEYS / BIG);
                big[s] = -1;
            }
            if (small[s] >= 0) {
                GLAllocation.deleteDisplayLists(small[s], KEYS / SMALL);
                small[s] = -1;
            }
        }
    }

    /** Сбор кусочков по ключам; компиляция — в потоке отрисовки. */
    static final class Builder {
        private final int[] formats;
        private final List<float[]>[][] lists;
        private final boolean[] used = new boolean[KEYS];

        @SuppressWarnings("unchecked")
        Builder(int... formats) {
            this.formats = formats;
            lists = new List[formats.length][KEYS];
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
