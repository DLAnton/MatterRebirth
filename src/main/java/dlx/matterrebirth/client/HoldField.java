package dlx.matterrebirth.client;

import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.client.renderer.GlStateManager;
import org.lwjgl.BufferUtils;
import net.minecraft.client.renderer.OpenGlHelper;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;

/**
 * 5н-5, 5н-13: поле удержания вокруг тела (раскадровка v7, сквозной режим; лор Антона 06.12–07.12: поле = удержание
 * 16 EU/t, держит напечатанное, пока клон не собран). Одна цельная оболочка (FieldShell), цвет по вершинам — на
 * процессоре, сложением со светом; рисуется после клона, до стекла, в координатах модели машины.
 *
 * Состояния (как TH.field раскадровки): формируется от излучателей к поясу (быстро в начале, медленнее к концу, 1,6 с),
 * держится, срывается «рваным фронтом» от пояса к излучателям (2,2 с), затягивается (питание вернулось посреди
 * срыва), мягко отпускает готового клона (2,4 с), собирается обратно. Любой переход продолжается с текущего покрытия.
 * Пока состояние выводится на клиенте из облика машины (кольца, откат); в пакет машины оно уйдёт вместе с 5н-8.
 */
final class HoldField {

    private HoldField() {
    }

    /** Рябь: ударов разом (раскадровка: 72, из них лучи до 48), лучи бьют раз в HIT_DT с. */
    private static final int MAX_HITS = 72, MAX_BEAM_HITS = 48;
    private static final float HIT_DT = 0.15F;
    private static final float[] BEAMS = new float[8 * 6], PART = new float[24 * 3], ENTRY = new float[3];
    static long dbgRippleNs;
    static int dbgHitSum, dbgRipVerts;

    /** Расстояние до оболочки поля в её координатах (минус — внутри); оболочки ещё нет — снаружи. */
    static float dist(float x, float y, float z) {
        Mesh m = MESH[1] != null ? MESH[1] : MESH[0];
        return m == null ? 1 : m.shell.sdf(x, y, z);
    }

    /** Внутри ли поля точка: то же, что dist(x, y, z) < 0, но без лишнего счёта (частицы материи спрашивают это каждый кадр). */
    static boolean inside(float x, float y, float z) {
        Mesh m = MESH[1] != null ? MESH[1] : MESH[0];
        return m != null && m.shell.inside(x, y, z);
    }

    /** Рябь: убрать отжившие удары, добавить новые от лучей (раз в HIT_DT) и вошедших частиц, посчитать силу в вершинах. */
    private static float[] ripples(TileReplicator te, Field f, FieldShell s, double now, float feet) {
        long t0 = System.nanoTime();
        int n = hits(te, f, s, now, feet);
        float[] out = null;
        if (n > 0) {
            if (f.rip == null || f.rip.length < s.nv) {
                f.ripAny = false;
            }
            f.ripOdd = !f.ripOdd;
            if (f.ripOdd || !f.ripAny) {
                ripCpu(f, s, (float) (now % 3600));
            }
            out = f.rip;
        } else {
            f.ripAny = false;
        }
        dbgRippleNs += System.nanoTime() - t0;
        return out;
    }

    /**
     * Удары по полю в этом кадре: отжившие убираются, новые (лучи проекторов раз в HIT_DT, частицы материи) дописываются
     * в f.hits. Возвращает число живых ударов. Счёт силы ряби в вершинах — отдельно: процессором (ripCpu) или
     * видеокартой (FieldGpu).
     */
    private static int hits(TileReplicator te, Field f, FieldShell s, double now, float feet) {
        float[] h = f.hits;
        int n = 0, beams = 0;
        float tn = (float) (now % 3600);
        for (int i = 0; i < f.hitN; i++) {
            float a = tn - h[i * FieldShell.HIT + 3];
            boolean part = h[i * FieldShell.HIT + 4] > 0.5F;
            if (a >= 0 && a < (part ? FieldShell.PART_LIFE : FieldShell.BEAM_LIFE)) {
                if (n != i) {
                    System.arraycopy(h, i * FieldShell.HIT, h, n * FieldShell.HIT, FieldShell.HIT);
                }
                n++;
                if (!part) {
                    beams++;
                }
            }
        }
        if (f.st == ON || f.st == FORM || f.st == HEAL) {
            if (now - f.beamT >= HIT_DT || now < f.beamT) {
                f.beamT = now;
                int nb = LaserProjectors.beams(te, BEAMS);
                for (int i = 0; i < nb && n < MAX_HITS && beams < MAX_BEAM_HITS; i++) {
                    // px машины -> координаты оболочки: начало в ступнях на оси клона, поворот на 180°
                    if (s.entry(CloneRenderer.CENTER_X - BEAMS[i * 6], BEAMS[i * 6 + 1] - feet, CloneRenderer.CENTER_Z - BEAMS[i * 6 + 2],
                            CloneRenderer.CENTER_X - BEAMS[i * 6 + 3], BEAMS[i * 6 + 4] - feet, CloneRenderer.CENTER_Z - BEAMS[i * 6 + 5], ENTRY)) {
                        int o = n++ * FieldShell.HIT;
                        h[o] = ENTRY[0];
                        h[o + 1] = ENTRY[1];
                        h[o + 2] = ENTRY[2];
                        h[o + 3] = tn;
                        h[o + 4] = 0;
                        beams++;
                    }
                }
            }
            int np = CloneDissolve.fieldHits(te, PART);
            for (int i = 0; i < np && n < MAX_HITS && n - beams < MAX_HITS - MAX_BEAM_HITS; i++) {
                int o = n++ * FieldShell.HIT;
                h[o] = PART[i * 3];
                h[o + 1] = PART[i * 3 + 1];
                h[o + 2] = PART[i * 3 + 2];
                h[o + 3] = tn;
                h[o + 4] = 1;
            }
        } else {
            CloneDissolve.fieldHits(te, PART); // поле рвётся или отпускает: новые удары не считаются
        }
        f.hitN = n;
        dbgHitSum += n;
        return n;
    }

    /** Сила ряби в вершинах f.rip от ударов f.hits в момент tn — процессором. */
    private static void ripCpu(Field f, FieldShell s, float tn) {
        if (f.rip == null || f.rip.length < s.nv) {
            f.rip = new float[s.nv];
        }
        // по слоям клеток на нескольких ядрах (FieldPar): слои друг от друга не зависят, сумма та же до бита
        Calc j = CALC;
        j.rs = s;
        j.rOut = f.rip;
        j.rLayers = s.rippleLayers();
        j.phase = 3;
        s.rippleBegin(f.hits, f.hitN, tn, f.rip);
        FieldPar.run(j, CHUNKS, FieldShell.warmDone);
        for (int c = 0; c < CHUNKS; c++) {
            dbgRipVerts += j.seen[c];
        }
        j.rs = null;
        j.rOut = null;
        f.ripAny = true;
    }

    static final float FORM_T = 1.6F, COLLAPSE_T = 2.2F, RELEASE_T = 2.4F, CQ_T = COLLAPSE_T - 0.15F;
    static final int OFF = 0, FORM = 1, ON = 2, COLLAPSE = 3, HEAL = 4, RELEASE = 5, UNREL = 6;
    private static final String[] NAMES = {"off", "forming", "holding", "collapsing", "healing", "releasing", "gathering back"};
    /** На паузе (кольца белые) поле бледнее, как была голограмма. */
    private static final float IDLE_DIM = 0.6F;
    private static final int GROW_RGB = 0x5FD8DC;

    /** Поле одной машины: состояние, начало (секунды мира), покрытие на момент перехода. */
    static final class Field {
        int st = OFF;
        double t0;
        float fq = 1, cq0, rq0;
        boolean fresh = true, seen;
        /** 5н-9: поле-деструктор идёт волнами от излучателей; band — поля удержания не было, видна только полоса перед фронтом. */
        boolean destroy, band, alt;
        /**
         * Деструктор: lastPr — докуда дошли волны в этом кадре (доля пути от излучателей к поясу, 0..1). Срыв деструктора
         * без питания: cut — докуда они дошли (та же доля; −1 — не деструктор) и шли ли они полосой (cutBand). Доли, а не
         * пиксели оболочки: состояние одно на оба вида поля («Объёмное» и «Голограмма»).
         */
        float cut = -1, lastPr;
        boolean cutBand;
        /** Рябь: удары лучей и частиц по полю (FieldShell.HIT чисел на удар), время прошлого удара лучей. */
        final float[] hits = new float[MAX_HITS * FieldShell.HIT];
        int hitN;
        double beamT = -1e9;
        /** Сила ряби в вершинах: считается через кадр (кольцо за кадр уходит на 0,05 px — глазу не видно). */
        float[] rip;
        boolean ripOdd, ripAny;
        /** 5н-7, порядок слоёв: в каком кадре поле преломляло, его оболочка, камера в её координатах, высота ступней. */
        long lensFrame = -1;
        FieldShell lensShell;
        float lcx, lcy, lcz, lFeet;
        /**
         * 5н-Т, план поля на кадр (plan): числа вида поля look (свои у каждой машины: между планом и отрисовкой идут
         * планы других машин), оболочка, возмущено ли поле, время мира; pDraw — поле в этом кадре рисуется; pGpu — буфер
         * видеокарты с местами и цветами вершин (FieldGpu) или −1 — считает процессор; pNs — время плана.
         */
        final FieldShell.Look look = new FieldShell.Look();
        boolean planned, pDraw, pWave;
        long planFrame = -1;
        Mesh pMesh;
        double pNow;
        int pGpu = -1;
        long pNs;
        /**
         * Расчёт пачкой (batch): камера в координатах оболочки на момент плана; bFrame — кадр, в котором пачка решила это
         * поле (bKind: B_MADE — посчитано в свой буфер, B_REUSE — повтор прошлого кадра из буфера).
         */
        float bcx, bcy, bcz;
        long bFrame = -1, bListed = -1;
        int bKind;
        /** Свой буфер видеокарты с гранями и полосой кромки этой машины (поле считает процессор) или null. */
        Own own;
    }

    /** Поле, по которому сейчас делят свечения на «перед оболочкой» и «за ней» (см. lensSplit). */
    private static Field cur;
    /** Дальше стольких px модели от точки оболочку не ищем: камера за этим пределом её уже не заслонит. */
    private static final float SPLIT_REACH = 72;

    /** Есть ли у машины поле (в любом состоянии, кроме «нет»): линзы излучателей показывают кольцо поля. */
    static boolean shown(TileReplicator te) {
        Field f = FIELDS.get(te);
        return f != null && f.st != OFF;
    }

    /**
     * 5н-7, порядок слоёв. Преломляет ли поле машины в этом кадре (HoldField.render этого кадра уже прошёл и отдал
     * запись линзе). true — свечения без записи глубины, у которых часть лежит перед оболочкой (лучи проекторов), надо
     * делить: что за оболочкой — рисовать до линзы, что перед ней — после (inFront, enters считают по этому полю).
     */
    static boolean lensSplit(TileReplicator te) {
        Field f = FIELDS.get(te);
        cur = f != null && f.lensShell != null && f.lensFrame == FieldOrder.frame() ? f : null;
        return cur != null;
    }

    /**
     * Точка (px модели машины) видна из камеры НЕ сквозь оболочку поля: она снаружи, и отрезок от неё до камеры оболочку
     * не задевает. Такое линза гнуть не должна. Шаг по отрезку — расстояние до оболочки (оно же запас до неё).
     */
    static boolean inFront(float mx, float my, float mz) {
        Field f = cur;
        FieldShell s = f.lensShell;
        float px = CloneRenderer.CENTER_X - mx, py = my - f.lFeet, pz = CloneRenderer.CENTER_Z - mz; // поворот оболочки на 180° вокруг вертикали
        if (s.dist(px, py, pz) < 0) {
            return false;
        }
        float dx = f.lcx - px, dy = f.lcy - py, dz = f.lcz - pz;
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1e-3F) {
            return true;
        }
        dx /= len;
        dy /= len;
        dz /= len;
        float max = Math.min(len, SPLIT_REACH);
        float t = 0.2F;
        for (int i = 0; i < 32 && t < max; i++) {
            float d = s.dist(px + dx * t, py + dy * t, pz + dz * t);
            if (d < 0.02F) {
                return false;
            }
            t += Math.max(d, 0.2F);
        }
        return t >= max;
    }

    /** Доля пути от a к b (px модели машины), на которой отрезок входит в оболочку поля; 1 — не входит. */
    static float enters(float ax, float ay, float az, float bx, float by, float bz) {
        Field f = cur;
        FieldShell s = f.lensShell;
        float px = CloneRenderer.CENTER_X - ax, py = ay - f.lFeet, pz = CloneRenderer.CENTER_Z - az;
        float dx = ax - bx, dy = by - ay, dz = az - bz; // x и z оболочки смотрят в обратную сторону
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 1e-3F) {
            return 1;
        }
        dx /= len;
        dy /= len;
        dz /= len;
        float t = 0;
        for (int i = 0; i < 48 && t < len; i++) {
            float d = s.dist(px + dx * t, py + dy * t, pz + dz * t);
            if (d < 0.02F) {
                return t / len;
            }
            t += Math.max(d, 0.2F);
        }
        return 1;
    }

    private static final Map<TileReplicator, Field> FIELDS = new WeakHashMap<>();
    /** Покрытие: доля формирования, срыва, отпускания. */
    private static final float[] Z = new float[3];

    private static float sat(float v) {
        return v < 0 ? 0 : v > 1 ? 1 : v;
    }

    /** Формирование неравномерно: быстро в начале, медленнее к концу (Антон 07.12). */
    static float ez(float q) {
        q = sat(q);
        return q * (1.6F - 0.6F * q);
    }

    static float ezInv(float y) {
        y = sat(y);
        return (1.6F - (float) Math.sqrt(Math.max(0, 2.56F - 2.4F * y))) / 1.2F;
    }

    private static float cqOf(float a) {
        return sat((a - 0.15F) / CQ_T);
    }

    /** Покрытие поля f через a секунд после начала его состояния: {формирование, срыв, отпускание} — общий массив, читать сразу. */
    static float[] snapOf(Field f, float a) {
        snap(f, a);
        return Z;
    }

    private static void snap(Field f, float a) {
        Z[0] = 1;
        Z[1] = Z[2] = 0;
        switch (f.st) {
            case FORM:
                Z[0] = ez(a / FORM_T);
                break;
            case COLLAPSE:
                Z[0] = f.fq;
                Z[1] = cqOf(a);
                break;
            case HEAL:
                Z[0] = f.fq;
                Z[1] = Math.max(0, f.cq0 - a / CQ_T);
                break;
            case RELEASE:
                Z[2] = sat(a / RELEASE_T);
                break;
            case UNREL:
                Z[2] = Math.max(0, f.rq0 - 2 * a / RELEASE_T);
                break;
            case OFF:
                Z[0] = 0;
                Z[1] = 1;
                break;
            default:
        }
    }

    private static void formAt(Field f, float fq, double now) {
        if (fq < 1) {
            f.st = FORM;
            f.t0 = now - ezInv(fq) * FORM_T;
        } else {
            f.st = ON;
            f.t0 = now;
        }
        f.fq = 1;
    }

    /** Переход к цели (FORM, COLLAPSE или RELEASE) с текущего покрытия. */
    private static void to(Field f, int want, double now) {
        snap(f, (float) (now - f.t0));
        float fq = Z[0], cq = Z[1], rq = Z[2];
        if (want == COLLAPSE) {
            if (f.st == OFF || f.st == COLLAPSE || f.st == RELEASE) {
                return; // отпускаемое и так уходит
            }
            if (f.st == UNREL) { // собиралось после отпускания, питания нет — отпускает дальше
                f.st = RELEASE;
                f.t0 = now - rq * RELEASE_T;
                return;
            }
            f.fresh = cq <= 0;
            f.st = COLLAPSE;
            f.t0 = f.fresh ? now : now - (0.15F + cq * CQ_T);
            f.fq = fq;
        } else if (want == FORM) {
            if (f.st == ON || f.st == FORM || f.st == HEAL || f.st == UNREL) {
                return;
            }
            if (f.st == COLLAPSE) {
                if (cq <= 0) {
                    formAt(f, fq, now);
                } else { // питание вернулось посреди срыва: дыры затягиваются, формирование идёт дальше
                    f.st = HEAL;
                    f.t0 = now;
                    f.cq0 = cq;
                    f.fq = fq;
                }
            } else if (f.st == RELEASE) {
                f.st = UNREL;
                f.t0 = now;
                f.rq0 = rq;
            } else {
                f.st = FORM;
                f.t0 = now;
                f.fq = 1;
            }
        } else if (want == RELEASE) {
            if (f.st == ON || f.st == UNREL) {
                boolean back = f.st == UNREL; // собиралось обратно — отпускает дальше с того же места
                f.st = RELEASE;
                f.t0 = back ? now - rq * RELEASE_T : now;
            } else if (f.st != OFF && f.st != RELEASE) {
                to(f, COLLAPSE, now); // держать нечего, а поле ещё не встало целиком: рушится то, что есть
            }
        }
    }

    private static void step(Field f, double now) {
        float a = (float) (now - f.t0);
        if (f.st == FORM && a >= FORM_T) {
            f.st = ON;
        } else if (f.st == COLLAPSE && a >= COLLAPSE_T || f.st == RELEASE && a >= RELEASE_T) {
            f.st = OFF;
        } else if (f.st == HEAL || f.st == UNREL) {
            snap(f, a);
            if (f.st == HEAL && Z[1] <= 0) {
                formAt(f, Z[0], now);
            } else if (f.st == UNREL && Z[2] <= 0) {
                f.st = ON;
                f.t0 = now;
            }
        }
    }

    /** Чего хочет машина: FORM — держать (тело растёт или ждёт, энергия есть), COLLAPSE — питания нет / откат, RELEASE — держать нечего. */
    private static int want(TileReplicator te, BlockReplicator.Light light) {
        boolean body = te.getStage() < TileReplicator.STAGES && !te.isDead() && !te.isDecaying()
                && (te.getLookCurrent() || te.getStage() > 0 || te.getShownGrowth(1) > 0.001F);
        if (!body) {
            return RELEASE;
        }
        return te.getLookRollback() || light == BlockReplicator.Light.ROLLBACK || light == BlockReplicator.Light.OFF ? COLLAPSE : FORM;
    }

    // --- оболочка: расчёт в фоне, буферы ---

    private static final class Mesh {
        FieldShell shell;
        ByteBuffer pos, col;
        IntBuffer colInts;
        int[] vcol, qcol;
        int quads;
        /** Расстояние вершины до кромки формирования/срыва, цвет её свечения и грани у кромки, разрезанные ступенями (на кадр). */
        float[] sd, ep;
        int[] vglow, ec;
        ByteBuffer epos, ecol;
        FloatBuffer eposF;
        IntBuffer ecolI;
        int edgeN;
        boolean edge;
        /** Чьи цвета лежат в буферах (одна оболочка на все машины) и сколько вершин было видно. */
        Object owner;
        int seen;
        /** Преломление (5н-7): расстояния до кромок, рябь и смещение в вершинах для FieldLens; lensOk — посчитаны для owner. */
        float[] lens;
        boolean lensOk;
        /**
         * Возмущение двигает модель (FieldShell.Look.disp): смещение вершин этого кадра disp и то, что уже лежит в буфере
         * (had), места сдвинутых вершин at (по ним же режется полоса кромки) и места вершин по граням st — копия буфера pos.
         * slot0/slots — где вершина лежит в st (она входит в несколько граней). moved — в буфере есть сдвинутые вершины.
         */
        float[] disp, had, at, st;
        int[] slot0, slots;
        FloatBuffer posF;
        boolean moved;
        /** Буфер мест pos отстал от st: модель двигали для своего буфера видеокарты (moveNoted), а pos не переписывали. */
        boolean posStale;

        /**
         * Буфер мест вершин приводится к смещениям этого кадра (wave) или к спокойной модели. Пишутся только вершины,
         * у которых смещение изменилось; возвращает их число (0 — буфер не трогали).
         */
        int move(boolean wave) {
            if (!wave && !moved) {
                return 0;
            }
            return moveDone(moveRange(wave, 0, shell.nv));
        }

        /** В ответе moveRange: на участке есть сдвинутые вершины (остальные биты — сколько вершин переписано). */
        static final int ANY = 1 << 30;

        /**
         * То же для вершин с i0 по i1 (не включая) — участки считаются разными потоками (FieldPar): вершина пишет только
         * свои ячейки. Буфер после всех участков отдаёт moveDone (ему — сумма ответов по «или» для ANY и по числу).
         */
        int moveRange(boolean wave, int i0, int i1) {
            float[] p = shell.pos, nr = shell.nor;
            int n = 0;
            boolean any = false;
            for (int i = i0; i < i1; i++) {
                float h = wave ? disp[i] : 0;
                any |= h != 0;
                if (h == had[i]) {
                    continue;
                }
                had[i] = h;
                int o = i * 3;
                float x = at[o] = p[o] + nr[o] * h, y = at[o + 1] = p[o + 1] + nr[o + 1] * h, z = at[o + 2] = p[o + 2] + nr[o + 2] * h;
                for (int j = slot0[i], e = slot0[i + 1]; j < e; j++) {
                    int q = slots[j] * 3;
                    st[q] = x;
                    st[q + 1] = y;
                    st[q + 2] = z;
                }
                n++;
            }
            return n | (any ? ANY : 0);
        }

        int moveDone(int r) {
            int n = r & (ANY - 1);
            moved = (r & ANY) != 0;
            if (n > 0 || posStale) {
                posF.clear();
                posF.put(st);
                posStale = false;
            }
            return n;
        }

        /** То же без записи в буфер мест: свой буфер видеокарты берёт места прямо из at. Буфер мест отстаёт (posStale). */
        int moveNoted(int r) {
            int n = r & (ANY - 1);
            moved = (r & ANY) != 0;
            posStale |= n > 0;
            return n;
        }
    }

    /**
     * 5н-Т: расчёт по вершинам одной машины участками на нескольких ядрах (FieldPar). Заход 0 — цвета вершин
     * (FieldShell.shade) и следом сдвиг тех же вершин в модели; заход 1 — цвета вершин по граням. Объект один: работу
     * раздаёт только поток отрисовки, следующую — когда прошлая сделана целиком.
     */
    private static final class Calc implements FieldPar.Job {
        Mesh m;
        FieldShell.Look k;
        float camX, camY, camZ;
        boolean edge, wave, doMove;
        int phase;
        final int[] seen = new int[CHUNKS], mv = new int[CHUNKS];
        /** Заход 3 — рябь по слоям клеток оболочки rs в массив rOut (FieldShell.rippleRange). */
        FieldShell rs;
        float[] rOut;
        int rLayers;
        /** Заход 2 — полоса кромки (FieldShell.bandsRange): числа вызова, конец вершин кромки по участкам, запас на грань. */
        float bw, bStripe, bBand;
        int bPasses;
        final int[] ends = new int[CHUNKS];
        final float[][][] scratch = new float[CHUNKS][3][FieldShell.BAND_SCRATCH];
        /**
         * Свой буфер видеокарты (own): заход 2 заодно считает видимые грани участка (lit); заход 4 пишет участок в up —
         * грани с вершины bodyAt, полосу кромки (edgeLen вершин с места edgeFrom запаса) с вершины edgeAt.
         */
        boolean own;
        IntBuffer up;
        final int[] lit = new int[CHUNKS], bodyAt = new int[CHUNKS], edgeFrom = new int[CHUNKS], edgeLen = new int[CHUNKS], edgeAt = new int[CHUNKS];

        @Override
        public void run(int c, int n) {
            if (phase == 3) {
                seen[c] = rs.rippleRange(rOut, (int) ((long) rLayers * c / n), (int) ((long) rLayers * (c + 1) / n));
                return;
            }
            FieldShell s = m.shell;
            if (phase == 4) {
                int q0 = (int) ((long) m.quads * c / n), q1 = (int) ((long) m.quads * (c + 1) / n);
                if (edge) {
                    s.packBody(m.at, m.qcol, q0, q1, up, bodyAt[c]);
                    FieldShell.packEdge(m.ep, m.ec, edgeFrom[c], edgeLen[c], up, edgeAt[c]);
                } else {
                    s.packAll(m.at, m.vcol, q0, q1, up);
                }
                return;
            }
            if (phase == 2) {
                int nq = m.quads, q0 = (int) ((long) nq * c / n), q1 = (int) ((long) nq * (c + 1) / n);
                ends[c] = s.bandsRange(m.at, m.sd, m.vcol, m.vglow, m.qcol, m.ep, m.ec, bw, bStripe, bBand, bPasses, q0, q1,
                        EDGE_SLICE * c, EDGE_SLICE * (c + 1), scratch[c][0], scratch[c][1], scratch[c][2]);
                if (own) {
                    lit[c] = FieldShell.litQuads(m.qcol, q0, q1);
                }
                return;
            }
            if (phase == 1) {
                int[] quads = s.quads, vc = m.vcol, qc = m.qcol;
                for (int i = (int) ((long) qc.length * c / n), e = (int) ((long) qc.length * (c + 1) / n); i < e; i++) {
                    qc[i] = vc[quads[i]];
                }
                return;
            }
            int i0 = (int) ((long) s.nv * c / n), i1 = (int) ((long) s.nv * (c + 1) / n);
            seen[c] = edge ? s.shade(k, camX, camY, camZ, m.vcol, m.sd, m.vglow, i0, i1) : s.shade(k, camX, camY, camZ, m.vcol, null, null, i0, i1);
            mv[c] = doMove ? m.moveRange(wave, i0, i1) : 0;
        }
    }

    /** На столько участков делится работа по вершинам одной машины (участок — около 600 вершин, ~10 мкс). */
    private static final int CHUNKS = 24;
    private static final Calc CALC = new Calc();

    /**
     * Прогрев кода поля (FieldShell.warm) идёт один раз за запуск игры в своём фоновом потоке; пока он не кончился, поле
     * считается одним потоком, как до FieldPar (dbgWarmCalls — сколько таких расчётов). Запускает prepare() — отрисовщик
     * машины зовёт его в каждом кадре, задолго до первого поля.
     */
    private static boolean warmStarted;
    static int dbgWarmCalls;

    static void prepare() {
        if (warmStarted) {
            return;
        }
        warmStarted = true;
        Thread t = new Thread(() -> {
            FieldShell.warm(CloneRenderer.MUSCLE_BOXES, CloneRenderer.SCALE);
            dlx.matterrebirth.MatterRebirth.LOG.info("holding field: code warm-up in the background {}", FieldShell.warmNote);
        }, "Matter Rebirth field warm-up");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        t.start();
    }

    private static boolean warmed() {
        if (FieldShell.warmDone) {
            return true;
        }
        dbgWarmCalls++;
        return false;
    }

    /**
     * Полоса кромки участками: каждый участок граней пишет вершины кромки в свой отрезок запаса (EDGE_SLICE вершин), потом
     * отрезки сдвигаются вплотную — порядок вершин тот же, что на одном потоке. Если какому-то участку отрезка не хватило
     * (в проверке вне игры занято не больше 55 %), полоса этого кадра считается заново одним потоком во весь запас.
     */
    private static int bandsPar(Mesh m, FieldShell.Look k, boolean par) {
        FieldShell s = m.shell;
        float w = 0.12F + k.soft * 0.5F;
        int passes = edgePasses(k);
        if (!par || !FieldPar.on()) {
            return s.bands(m.at, m.sd, m.vcol, m.vglow, m.qcol, m.ep, m.ec, w, k.stripe, k.time, k.band, passes);
        }
        Calc j = CALC;
        j.bw = w;
        j.bStripe = k.stripe;
        j.bBand = k.band;
        j.bPasses = passes;
        j.phase = 2;
        s.bandsBegin(w, k.stripe, k.time, k.band, passes);
        FieldPar.run(j, CHUNKS);
        int n = 0;
        for (int c = 0; c < CHUNKS; c++) {
            if (j.ends[c] < 0) {
                dbgEdgeRedo++;
                return s.bands(m.at, m.sd, m.vcol, m.vglow, m.qcol, m.ep, m.ec, w, k.stripe, k.time, k.band, passes);
            }
            int from = EDGE_SLICE * c, len = j.ends[c] - from;
            if (c > 0 && len > 0) {
                System.arraycopy(m.ep, from * 3, m.ep, n * 3, len * 3);
                System.arraycopy(m.ec, from, m.ec, n, len);
            }
            n += len;
        }
        return n;
    }

    /**
     * Полоса кромки для своего буфера видеокарты: как bandsPar, но отрезки участков остаются на местах (edgeFrom, edgeLen) —
     * вплотную их поставит запись в буфер (ownFill). Заодно считаются видимые грани участков (lit). Возвращает число
     * вершин полосы.
     */
    private static int bandsOwn(Mesh m, FieldShell.Look k, boolean par, int passes) {
        FieldShell s = m.shell;
        float w = 0.12F + k.soft * 0.5F;
        Calc j = CALC;
        boolean whole = !par || !FieldPar.on();
        if (!whole) {
            j.bw = w;
            j.bStripe = k.stripe;
            j.bBand = k.band;
            j.bPasses = passes;
            j.phase = 2;
            j.own = true;
            s.bandsBegin(w, k.stripe, k.time, k.band, passes);
            try {
                FieldPar.run(j, CHUNKS);
            } finally {
                j.own = false;
            }
            for (int c = 0; c < CHUNKS; c++) {
                if (j.ends[c] < 0) { // отрезка запаса не хватило: полоса этого кадра — заново одним потоком во весь запас
                    dbgEdgeRedo++;
                    whole = true;
                    break;
                }
            }
        }
        int n = 0;
        if (whole) {
            n = s.bands(m.at, m.sd, m.vcol, m.vglow, m.qcol, m.ep, m.ec, w, k.stripe, k.time, k.band, passes);
            for (int c = 0; c < CHUNKS; c++) {
                j.edgeFrom[c] = 0;
                j.edgeLen[c] = c == 0 ? n : 0;
                j.lit[c] = FieldShell.litQuads(m.qcol, (int) ((long) m.quads * c / CHUNKS), (int) ((long) m.quads * (c + 1) / CHUNKS));
            }
        } else {
            for (int c = 0; c < CHUNKS; c++) {
                j.edgeFrom[c] = EDGE_SLICE * c;
                j.edgeLen[c] = j.ends[c] - EDGE_SLICE * c;
                n += j.edgeLen[c];
            }
        }
        return n;
    }

    // --- поля с кромкой всех машин кадра одной пачкой (FieldBatch) ---

    static final int B_MADE = 1, B_REUSE = 2;
    private static final FieldBatch BATCH = new FieldBatch();
    private static ByteBuffer stage;
    private static IntBuffer stageInts;
    private static Field[] bF = new Field[64];
    private static TileReplicator[] bTe = new TileReplicator[64];
    private static boolean[] bEdge = new boolean[64];
    private static int bN;
    private static long bListFrame = -1;
    private static boolean batchBad;
    /** Выключатель для замера (/mrtest load): false — каждая машина считается по очереди, как до оптимизации 11. */
    static boolean batchEnabled = true;
    /**
     * /mrtest load, проход без шейдеров: кадры по два идут тремя способами (abMode) — время расчёта полей копится в
     * TestRun по способам. Вне замера — всегда способ AB_DEFAULT.
     */
    static boolean dbgAb;
    private static final int AB_DEFAULT = 2;
    private static long abFrame = -1;
    private static int abMode = AB_DEFAULT;
    /** Замер: кадров с пачкой, машин в пачках, не поместившихся машин, время пачки и её расчёта на потоках. */
    static int dbgBatchFrames, dbgBatchTasks, dbgBatchMiss;
    static long dbgBatchNs, dbgBatchCalcNs;
    /** /mrtest load: столько ближайших машин пачки сверить с расчётом по одной машине (строка в журнал на каждую). */
    static int dbgBatchCheck;

    /**
     * Способ пачки этого кадра: 0 — на прежнем числе потоков, запас в памяти и glBufferData в буфер каждой машины (как в
     * прогоне 59); 1 — на прежнем числе потоков, вершины прямо в общий отображённый буфер (FieldRing); 2 — то же на всех
     * помощниках FieldPar. Прогон 59 (без шейдеров, расчёт полей за кадр): пачка на всех помощниках быстрее пачки на 8
     * потоках на 11–14 % во всех окнах (4,50 против 5,05 мс у деструктора) — способ 2 и есть обычный.
     */
    private static int abMode() {
        long fr = FieldOrder.frame();
        if (fr != abFrame) {
            abFrame = fr;
            abMode = dbgAb ? (int) ((fr >> 1) % 3) : AB_DEFAULT;
        }
        return abMode;
    }

    /** Способ расчёта кадра, который сейчас идёт (для счёта времени по способам в /mrtest load). */
    static int dbgAbMode() {
        return abMode();
    }

    /** Запас пачки, вершин: растёт, когда машине не хватило места. */
    private static int bWant;
    /** Общий отображённый буфер пачки (FieldRing) разрешён; /mrtest load выключает его в части кадров для сравнения. */
    static boolean ringEnabled = true;
    /** /mrtest load: машин пачки, чьи вершины ушли через общий отображённый буфер. */
    static int dbgRingTasks;

    static String batchStatus() {
        return batchBad ? "batch is OFF after a failure, one machine at a time as before" : "batch ok";
    }

    private static boolean batchOn() {
        return batchReady();
    }

    /** Может ли расчёт пачкой работать вообще (FieldOrder: планы всех машин кадра нужны до отрисовки). */
    static boolean batchReady() {
        return batchEnabled && !batchBad && !ownBad && !arraysBad && FieldShell.warmDone && FieldPar.on();
    }

    /** Поле кадра, которое считает процессор, — в список пачки; камера в координатах оболочки стоит в CAM (view). */
    private static void batchAdd(TileReplicator te, Field f, boolean edge) {
        long fr = FieldOrder.frame();
        if (bListFrame != fr) {
            bListFrame = fr;
            bN = 0;
        }
        if (f.bListed == fr) {
            return; // поле в кадре планируют второй раз (мир рисуют ещё раз, чужая камера): второй раз считает draw
        }
        f.bListed = fr;
        if (bN == bF.length) {
            bF = java.util.Arrays.copyOf(bF, bN * 2);
            bTe = java.util.Arrays.copyOf(bTe, bN * 2);
            bEdge = java.util.Arrays.copyOf(bEdge, bN * 2);
        }
        f.bcx = CAM[0];
        f.bcy = CAM[1];
        f.bcz = CAM[2];
        bF[bN] = f;
        bTe[bN] = te;
        bEdge[bN++] = edge;
    }

    /**
     * Все поля с кромкой этого кадра — одной раздачей потокам: поток берёт машину целиком (FieldBatch) и пишет её вершины
     * в общий запас, потом запас по машинам уходит в их буферы видеокарты. Зовёт FieldOrder после планов всех машин и
     * перед их отрисовкой; draw находит готовый буфер (Field.bFrame) и только рисует.
     *
     * В пачку не идут: машины, которым в этом кадре достаётся линза (им нужны числа линзы этого кадра — прежний путь; их
     * не больше FieldLens.MAX, счёт мест идёт в порядке отрисовки, как и раньше), поля без кромки, машины без своего
     * буфера. Повтор кадра деструктора (через кадр) решается здесь тем же правилом, что в draw.
     */
    static void batch() {
        long fr = FieldOrder.frame();
        int n = bListFrame == fr ? bN : 0;
        bN = 0;
        if (n == 0 || !batchOn()) {
            return;
        }
        long t0 = System.nanoTime();
        boolean lensOn = FieldLens.wanted();
        int rooms = lensOn ? FieldLens.roomLeft() : 0, nt = 0;
        packRefresh();
        FieldBatch b = BATCH;
        for (int i = 0; i < n; i++) {
            Field f = bF[i];
            TileReplicator te = bTe[i];
            bF[i] = null;
            bTe[i] = null;
            if (lensOn && (f.pWave || FieldLens.debugMode != 0) && rooms > 0) {
                rooms--; // этой машине достанется линза: считает draw, с числами линзы
                continue;
            }
            if (!bEdge[i] || f.pMesh == null) {
                continue;
            }
            Own o = own(f);
            if (o == null) {
                continue;
            }
            boolean turn = (fr + (te.getPos().hashCode() & 0x7FFF) & 1) != 0;
            if (f.destroy && turn && o.made == fr - 1) {
                f.bFrame = fr;
                f.bKind = B_REUSE;
                continue;
            }
            FieldBatch.Task t = b.task(nt++);
            t.shell = f.pMesh.shell;
            t.k = f.look;
            t.camX = f.bcx;
            t.camY = f.bcy;
            t.camZ = f.bcz;
            t.wave = f.pWave;
            t.passes = edgePasses(f.look);
            t.of = f;
            t.to = o;
            t.tag = te;
        }
        if (nt == 0) {
            return;
        }
        long tc = 0, tu = 0;
        try {
            // запас: по 64 тыс. вершин на машину (в замерах в среднем 44 тыс.); кому не хватило — считает draw, запас растёт
            int want = Math.max(nt * 64000, bWant);
            // общий буфер видеокарты, отображённый в память: потоки пишут вершины прямо в него, передачи нет (FieldRing)
            int mode = abMode();
            int ringAt = ringEnabled && mode != 0 ? FieldRing.begin(want) : -1;
            boolean ring = ringAt >= 0;
            if (ring) {
                b.stage = FieldRing.ints();
                b.cap = ringAt + FieldRing.segment();
            } else {
                if (stage == null || stage.capacity() < want * 16) {
                    stage = null;
                    stageInts = null;
                    b.stage = null;
                    stage = BufferUtils.createByteBuffer(want * 16);
                    stageInts = stage.asIntBuffer();
                }
                stage.clear();
                b.stage = stageInts;
                b.cap = stage.capacity() / 16;
            }
            int first = ring ? ringAt : 0;
            b.next.set(first);
            tc = System.nanoTime();
            // машина целиком на поток: чем больше потоков, тем меньше машин ждёт своей очереди — здесь все помощники
            FieldPar.limit = mode == 2 ? FieldPar.HELPERS : FieldPar.LIMIT_DEFAULT;
            try {
                FieldPar.run(b, nt, true);
            } finally {
                FieldPar.limit = FieldPar.LIMIT_DEFAULT;
            }
            tu = System.nanoTime();
            dbgBatchCalcNs += tu - tc;
            int miss = 0, noRoom = 0;
            for (int i = 0; i < nt; i++) {
                FieldBatch.Task t = b.tasks[i];
                Field f = (Field) t.of;
                Own o = (Own) t.to;
                TileReplicator te = (TileReplicator) t.tag;
                t.of = t.to = t.tag = null;
                t.k = null;
                if (t.error != null) {
                    batchBad = true;
                    RenderDebug.must(null, "holding field: computing the machines of a frame in a batch failed, one machine at a time as before from now on: " + t.error);
                    t.error = null;
                    continue;
                }
                if (!t.ok) { // не поместилась (в запас или полоса кромки в массивы потока): её в этом кадре считает draw
                    miss++;
                    if (t.noRoom) {
                        noRoom++;
                    }
                    continue;
                }
                int total = t.body + t.edge;
                if (ring) {
                    o.src = FieldRing.buffer();
                    o.off = t.base * 16;
                } else {
                    o.src = o.off = 0;
                    if (total > 0) {
                        stage.clear();
                        stage.limit((t.base + total) * 16);
                        stage.position(t.base * 16);
                        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, o.buf);
                        OpenGlHelper.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, stage, GL15.GL_STREAM_DRAW);
                    }
                }
                o.body = t.body;
                o.edge = t.edge;
                o.passes = t.passes;
                o.seen = t.seen;
                o.made = fr;
                f.bFrame = fr;
                f.bKind = B_MADE;
                dbgOwnVerts += total;
                dbgOwnFrames++;
                dbgEdgeFrames++;
                dbgEdgeSum += t.edge;
                dbgMoved += t.moved;
                if (dbgBatchCheck > 0) {
                    dbgBatchCheck--;
                    batchCheck(te, f, t, ring);
                }
            }
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            if (!ring) {
                stage.clear();
            }
            b.stage = null;
            dbgBatchMiss += miss;
            if (noRoom > 0) { // запаса не хватило: со следующего кадра он больше
                bWant = Math.max(bWant, Math.min(64 * 130000, Math.max(b.next.get() - first, nt * 64000) / 2 * 3));
            }
            if (ring) {
                dbgRingTasks += nt - miss;
            }
            dbgBatchFrames++;
            dbgBatchTasks += nt;
        } catch (Throwable e) {
            // буфер видеокарты или потоки подвели: поля этого кадра досчитает draw по одной машине, пачки больше нет
            batchBad = true;
            try {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            } catch (Throwable ignored) {
            }
            BATCH.stage = null;
            RenderDebug.must(null, "holding field: the batch of a frame failed, one machine at a time as before from now on: " + e);
        }
        long t1 = System.nanoTime();
        dbgOwnNs += tu == 0 ? 0 : t1 - tu;
        dbgBatchNs += t1 - t0;
        dbgShadeNs += t1 - t0;
        dbgSumNs += t1 - t0;
    }

    /**
     * Сверка машины пачки с расчётом по одной машине (только /mrtest load): то же поле считается прежним порядком в общие
     * массивы оболочки (цвета вершин, сдвиг модели, полоса кромки одним потоком) и сравнивается с её отрезком запаса —
     * видимые грани, за ними полоса, число в число.
     */
    private static void batchCheck(TileReplicator te, Field f, FieldBatch.Task t, boolean ring) {
        try {
            Mesh m = f.pMesh;
            FieldShell s = m.shell;
            FieldShell.Look k = f.look;
            float[] kLens = k.lens;
            k.lens = null;
            int seen;
            try {
                seen = s.shade(k, t.camX, t.camY, t.camZ, m.vcol, m.sd, m.vglow, 0, s.nv);
            } finally {
                k.lens = kLens;
            }
            if (f.pWave || m.moved) {
                m.moveNoted(m.moveRange(f.pWave, 0, s.nv));
            }
            int edgeN = s.bands(m.at, m.sd, m.vcol, m.vglow, m.qcol, m.ep, m.ec, 0.12F + k.soft * 0.5F, k.stripe, k.time, k.band, t.passes);
            m.owner = null; // в общих массивах теперь числа сверки: повторять их кадром никому нельзя
            m.lensOk = false;
            // общий отображённый буфер читается обратно с видеокарты (само отображение — только для записи)
            IntBuffer st = BATCH.stage;
            int at0 = t.base * 4;
            if (ring) {
                int n = Math.max(1, t.body + t.edge) * 16;
                ByteBuffer back = BufferUtils.createByteBuffer(n);
                if (t.body + t.edge > 0) {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, FieldRing.buffer());
                    GL15.glGetBufferSubData(GL15.GL_ARRAY_BUFFER, (long) t.base * 16, back);
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                }
                st = back.asIntBuffer();
                at0 = 0;
            }
            int at = at0, diff = 0, body = 0;
            int[] quads = s.quads, qc = m.qcol;
            for (int q = 0; q < qc.length; q += 4) {
                if ((qc[q] | qc[q + 1] | qc[q + 2] | qc[q + 3]) == 0) {
                    continue;
                }
                for (int j = 0; j < 4; j++, at += 4, body++) {
                    if (body >= t.body) {
                        diff += 4;
                        continue;
                    }
                    int v = quads[q + j] * 3;
                    diff += (st.get(at) != Float.floatToRawIntBits(m.at[v]) ? 1 : 0) + (st.get(at + 1) != Float.floatToRawIntBits(m.at[v + 1]) ? 1 : 0)
                            + (st.get(at + 2) != Float.floatToRawIntBits(m.at[v + 2]) ? 1 : 0) + (st.get(at + 3) != qc[q + j] ? 1 : 0);
                }
            }
            at = at0 + t.body * 4;
            for (int i = 0; i < edgeN && i < t.edge; i++, at += 4) {
                diff += (st.get(at) != Float.floatToRawIntBits(m.ep[i * 3]) ? 1 : 0) + (st.get(at + 1) != Float.floatToRawIntBits(m.ep[i * 3 + 1]) ? 1 : 0)
                        + (st.get(at + 2) != Float.floatToRawIntBits(m.ep[i * 3 + 2]) ? 1 : 0) + (st.get(at + 3) != m.ec[i] ? 1 : 0);
            }
            String card = ring ? " (read back from the shared mapped buffer on the video card)" : "";
            RenderDebug.must(te, String.format(java.util.Locale.ROOT, "holding field computed in a batch, check against the one-machine path: "
                            + "%d vertices of faces (one-machine path %d), %d of the edge strip (%d), seen %d (%d): %d numbers differ%s",
                    t.body, body, t.edge, edgeN, t.seen, seen, diff + (body != t.body ? 1 : 0) + (edgeN != t.edge ? 1 : 0) + (seen != t.seen ? 1 : 0), card));
        } catch (Throwable e) {
            RenderDebug.must(te, "holding field computed in a batch: check failed: " + e);
        }
    }

    // --- свой буфер видеокарты на машину ---

    /**
     * 5н-Т, оптимизация 7. Поле, которое считает процессор (кромки формирования, срыва, отпускания, волны деструктора),
     * раньше шло в кадр массивами вершин из памяти: все 58 тыс. вершин оболочки и полоса кромки копировались каждый кадр по
     * несколько раз (в буферы Java, потом игрой в буфер видеокарты; полоса с шейдерпаком — трижды, по разу на слой). Это
     * и было главной ценой поля деструктора при десятках машин (прогон 54: 9,6 мс из 19,9).
     *
     * Теперь у каждой такой машины свой буфер видеокарты: потоки расчёта пишут в общий запас UP сразу готовые вершины по
     * 16 байт — только видимые грани и полосу кромки, — запас уходит в буфер одним вызовом, полоса рисуется из него
     * столько раз, сколько слоёв. В кадр идут те же числа в том же порядке; скрытые грани (все четыре вершины с цветом 0
     * и альфой 0) не идут вовсе — при сложении по альфе они ничего не добавляли. Буфер хранит кадр машины, поэтому повтор
     * кадра деструктора (расчёт через кадр) работает при любом числе машин.
     *
     * Буферов OWN_MAX; машине, которой не хватило, и после любого сбоя — прежний путь массивами.
     */
    static final class Own {
        int buf;
        Field of;
        /** Кадр, когда буфер рисовали в последний раз, и кадр, для которого он посчитан (−1 — пуст). */
        long frame = -1, made = -1;
        /** Вершин граней и полосы кромки в буфере, слоёв полосы, видимых вершин оболочки (для замера). */
        int body, edge, passes, seen;
        /**
         * Где лежат вершины этого кадра машины: src = 0 — в её буфере buf с начала; иначе src — общий отображённый буфер
         * пачки (FieldRing), off — место первой вершины в нём, байт.
         */
        int src, off;
    }

    private static final int OWN_MAX = 128, OWN_IDLE = 200;
    private static final Own[] OWN = new Own[OWN_MAX];
    private static ByteBuffer UP;
    private static IntBuffer UPI;
    private static boolean ownBad;
    /** /mrtest load: столько ближайших своих буферов сверить с массивами прежнего пути (строка в журнале на каждый). */
    static int dbgOwnCheck;
    /** Замер: расчётов в свой буфер, повторов из него, вершин, отданных видеокарте, время записи и передачи (нс). */
    static int dbgOwnFrames, dbgOwnReuse;
    static long dbgOwnVerts, dbgOwnNs;

    /** Свой буфер машины; нет — берётся свободный или давно не показанный (OWN_IDLE кадров); null — нет и взять негде. */
    private static Own own(Field f) {
        if (ownBad) {
            return null;
        }
        Own o = f.own;
        if (o != null && o.of == f) {
            return o;
        }
        long fr = FieldOrder.frame();
        Own pick = null;
        for (int i = 0; i < OWN.length; i++) {
            Own c = OWN[i];
            if (c == null) {
                pick = OWN[i] = new Own();
                break;
            }
            if (fr - c.frame > OWN_IDLE && (pick == null || c.frame < pick.frame)) {
                pick = c;
            }
        }
        if (pick == null) {
            f.own = null;
            return null;
        }
        try {
            if (pick.buf == 0) {
                pick.buf = OpenGlHelper.glGenBuffers();
            }
        } catch (Throwable e) {
            ownFail(e);
            return null;
        }
        pick.of = f;
        pick.frame = fr;
        pick.made = -1;
        pick.body = pick.edge = 0;
        pick.src = pick.off = 0;
        f.own = pick;
        return pick;
    }

    static String ownStatus() {
        return ownBad ? "own buffers are OFF after a failure, vertex arrays as before" : "own buffers ok";
    }

    private static void ownFail(Throwable e) {
        ownBad = true;
        RenderDebug.must(null, "holding field: its own buffer on the video card failed, vertex arrays as before from now on: " + e);
    }

    /**
     * Кадр машины — в её буфер: участки граней пишут вершины в общий запас UP (заход 4 на потоках), запас уходит в буфер
     * одним вызовом. edge — у поля есть кромка: в буфер идут видимые грани (lit по участкам из bandsOwn) и edgeN вершин
     * полосы; без кромки — все грани.
     */
    private static void ownFill(Mesh m, Own o, boolean edge, int edgeN, boolean par) {
        Calc j = CALC;
        int body = 0;
        o.src = o.off = 0; // вершины этого расчёта — в буфере машины
        if (edge) {
            for (int c = 0; c < CHUNKS; c++) {
                j.bodyAt[c] = body;
                body += j.lit[c] * 4;
            }
            int e = body;
            for (int c = 0; c < CHUNKS; c++) {
                j.edgeAt[c] = e;
                e += j.edgeLen[c];
            }
        } else {
            body = m.quads * 4;
            edgeN = 0;
        }
        int total = body + edgeN;
        if (UP == null || UP.capacity() < total * 16) {
            UP = BufferUtils.createByteBuffer(Math.max(total, m.quads * 4 + EDGE_VERTS) * 16);
            UPI = UP.asIntBuffer();
        }
        if (total > 0) {
            j.m = m;
            j.edge = edge;
            j.up = UPI;
            j.phase = 4;
            try {
                FieldPar.run(j, CHUNKS, par);
            } finally {
                j.up = null;
            }
            UP.clear();
            UP.limit(total * 16);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, o.buf);
            OpenGlHelper.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, UP, GL15.GL_STREAM_DRAW);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            UP.clear();
        }
        o.body = body;
        o.edge = edgeN;
        dbgOwnVerts += total;
    }

    /**
     * Сверка своего буфера с прежним путём (только /mrtest load): буфер читается с видеокарты и сравнивается с тем, что
     * ушло бы в кадр массивами вершин — места граней st и их цвета, полоса кромки по участкам подряд. Скрытые грани
     * (цвет 0 у всех четырёх вершин) в буфере быть не должны, остальные — в том же порядке, число в число.
     */
    private static void ownCheck(TileReplicator te, Mesh m, Own o, boolean edge) {
        try {
            FieldShell s = m.shell;
            Calc j = CALC;
            int total = o.body + o.edge;
            ByteBuffer back = BufferUtils.createByteBuffer(Math.max(16, total * 16));
            if (total > 0) {
                back.limit(total * 16);
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, o.buf);
                GL15.glGetBufferSubData(GL15.GL_ARRAY_BUFFER, 0L, back);
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            }
            IntBuffer b = back.asIntBuffer();
            int at = 0, differ = 0, hidden = 0;
            boolean order = true;
            for (int q = 0; q < m.quads && order; q++) {
                int i = q * 4;
                if (edge && (m.qcol[i] | m.qcol[i + 1] | m.qcol[i + 2] | m.qcol[i + 3]) == 0) {
                    hidden++;
                    continue;
                }
                if (at + 4 > o.body) {
                    order = false;
                    break;
                }
                for (int v = i; v < i + 4; v++, at++) {
                    int col = edge ? m.qcol[v] : m.vcol[s.quads[v]];
                    if (b.get(at * 4) != Float.floatToRawIntBits(m.st[v * 3])) {
                        differ++;
                    }
                    if (b.get(at * 4 + 1) != Float.floatToRawIntBits(m.st[v * 3 + 1])) {
                        differ++;
                    }
                    if (b.get(at * 4 + 2) != Float.floatToRawIntBits(m.st[v * 3 + 2])) {
                        differ++;
                    }
                    if (b.get(at * 4 + 3) != col) {
                        differ++;
                    }
                }
            }
            order &= at == o.body;
            int en = 0;
            for (int c = 0; c < CHUNKS && edge && order; c++) {
                for (int i = j.edgeFrom[c], e = i + j.edgeLen[c]; i < e; i++, at++, en++) {
                    if (at >= total) {
                        order = false;
                        break;
                    }
                    if (b.get(at * 4) != Float.floatToRawIntBits(m.ep[i * 3])) {
                        differ++;
                    }
                    if (b.get(at * 4 + 1) != Float.floatToRawIntBits(m.ep[i * 3 + 1])) {
                        differ++;
                    }
                    if (b.get(at * 4 + 2) != Float.floatToRawIntBits(m.ep[i * 3 + 2])) {
                        differ++;
                    }
                    if (b.get(at * 4 + 3) != m.ec[i]) {
                        differ++;
                    }
                }
            }
            order &= at == total && en == o.edge;
            RenderDebug.always(te, String.format(java.util.Locale.ROOT, "holding field from its own buffer, check against the vertex arrays of the old path: "
                            + "%d of %d faces in the buffer (%d hidden or given to the edge strip are left out), %d edge vertices drawn in %d layer(s): %s, %d numbers differ",
                    o.body / 4, m.quads, hidden, o.edge, o.edge > 0 ? o.passes : 0, order ? "the order is the same" : "THE ORDER OR THE COUNT DIFFERS", differ));
        } catch (Throwable e) {
            RenderDebug.always(te, "holding field from its own buffer: check failed: " + e);
        }
    }

    /** Включён ли шейдерпак — спрашивается раз в 120 расчётов полосы. */
    private static void packRefresh() {
        if (packTick-- <= 0) {
            packTick = 120;
            pack = RenderReplicator.shaderPackInUse();
        }
    }

    /** Запас вершин на грани у кромки, разрезанные ступенями свечения (FieldShell.bands). */
    private static final int EDGE_VERTS = 200000;
    private static final int EDGE_SLICE = EDGE_VERTS / CHUNKS / 4 * 4; // отрезок запаса на участок, кратен грани
    static int dbgEdgeFrames, dbgEdgeSum, dbgEdgeRedo;
    /** Сколько раз кладётся полоса свечения кромки при включённом шейдерпаке. */
    private static final int SHADER_EDGE_PASSES = 3, SHADER_TEAR_PASSES = 2;
    private static boolean pack;
    private static int packTick;

    /** Сколько раз кладётся полоса кромки: с шейдерпаком срыв — в два слоя, остальное — в три; без него — один. */
    private static int edgePasses(FieldShell.Look k) {
        return !pack ? 1 : k.tearMode ? SHADER_TEAR_PASSES : SHADER_EDGE_PASSES;
    }

    private static final Mesh[] MESH = new Mesh[4];
    @SuppressWarnings("unchecked")
    private static final Future<FieldShell>[] JOB = new Future[4];
    private static final boolean[] meshFailed = new boolean[4];

    private static final class Build implements Callable<FieldShell> {
        private final boolean slim;
        /** Поза погибшего по частям (матрицы читает поток отрисовки) или null — прямая стойка. */
        private final float[][] pose;

        Build(boolean slim, float[][] pose) {
            this.slim = slim;
            this.pose = pose;
        }

        @Override
        public FieldShell call() {
            return FieldShell.build(slim ? CloneRenderer.MUSCLE_BOXES_SLIM : CloneRenderer.MUSCLE_BOXES, CloneRenderer.SCALE, pose, CloneRenderer.DEAD_SHIFT);
        }
    }

    /** Оболочка, готовая к показу, или null — считается в фоне (первый показ: ~70 мс вне потока отрисовки). */
    private static Mesh mesh(boolean slim, boolean dead) {
        int v = (slim ? 1 : 0) + (dead ? 2 : 0); // погибший обмяк: своя оболочка по его позе (Антон 12.12)
        if (MESH[v] != null) {
            return MESH[v];
        }
        if (meshFailed[v]) {
            return null;
        }
        if (JOB[v] == null) {
            float[][] pose = null;
            if (dead) {
                pose = new float[CloneRenderer.MUSCLE_BOXES.length][];
                for (int i = 0; i < pose.length; i++) {
                    pose[i] = CloneDissolve.slumpMatrix(i).clone();
                }
            }
            JOB[v] = CloneRenderer.PRE.submit(new Build(slim, pose));
            return null;
        }
        if (!JOB[v].isDone()) {
            return null;
        }
        FieldShell s;
        try {
            s = JOB[v].get();
        } catch (Exception e) {
            meshFailed[v] = true; // повтора нет: поле не рисуется, строка в журнале одна
            dlx.matterrebirth.MatterRebirth.LOG.warn("holding field shell failed: {}", e.toString());
            return null;
        }
        Mesh m = new Mesh();
        m.shell = s;
        m.quads = s.quads.length / 4;
        m.pos = BufferUtils.createByteBuffer(m.quads * 4 * 12);
        m.posF = m.pos.asFloatBuffer();
        m.st = new float[m.quads * 12];
        m.slot0 = new int[s.nv + 1];
        for (int q : s.quads) {
            m.slot0[q + 1]++;
        }
        for (int i = 0; i < s.nv; i++) {
            m.slot0[i + 1] += m.slot0[i];
        }
        m.slots = new int[m.quads * 4];
        int[] fill = m.slot0.clone();
        for (int i = 0; i < s.quads.length; i++) {
            int q = s.quads[i];
            m.slots[fill[q]++] = i;
            m.st[i * 3] = s.pos[q * 3];
            m.st[i * 3 + 1] = s.pos[q * 3 + 1];
            m.st[i * 3 + 2] = s.pos[q * 3 + 2];
        }
        m.posF.put(m.st);
        m.at = s.pos.clone();
        m.disp = new float[s.nv];
        m.had = new float[s.nv];
        m.col = BufferUtils.createByteBuffer(m.quads * 4 * 4);
        m.colInts = m.col.asIntBuffer();
        m.vcol = new int[s.nv];
        m.qcol = new int[m.quads * 4];
        m.sd = new float[s.nv];
        m.vglow = new int[s.nv];
        m.ec = new int[EDGE_VERTS];
        m.ep = new float[EDGE_VERTS * 3];
        m.epos = BufferUtils.createByteBuffer(EDGE_VERTS * 12);
        m.eposF = m.epos.asFloatBuffer();
        m.ecol = BufferUtils.createByteBuffer(EDGE_VERTS * 4);
        m.ecolI = m.ecol.asIntBuffer();
        MESH[v] = m;
        RenderDebug.always(null, String.format(java.util.Locale.ROOT, "built holding field shell%s: %d vertices, %d quads, background cpu %.1f ms, "
                + "path from emitters up to %.2f px", slim ? " slim" : "", s.nv, m.quads, s.cpuNs / 1e6, s.emMax));
        return m;
    }

    // --- замеры для /mrtest (по правилу Антона 12.12: мс процессора и видеокарты на свой код, не FPS) ---

    static long dbgSumNs, dbgWorstNs, dbgShadeNs, dbgGpuNs, dbgMoveNs, dbgMoved;
    /** Время процессора на сами вызовы отрисовки оболочки и полосы кромки (состояние OpenGL, массивы вершин), нс с начала игры. */
    static long dbgDrawNs;
    /** Время каждого кадра с прошлого dbgReset (нс): поле целиком и его расчёт (цвета вершин, модель, полоса кромки). */
    private static final int[] DBG_DT = new int[4096], DBG_SHADE = new int[4096];

    /**
     * Срединное время кадра, мс: поля целиком (shade = false) или его расчёта. Среднее в первых шагах прогона завышают
     * отдельные медленные кадры, пока Java собирает новые пути кода (прогоны 36–37: шаги с шейдерпаком идут первыми,
     * худший кадр в них 5–10 мс при срединном 0,4–0,9); срединное от них не зависит.
     */
    private static final int[] DBG_GPU = new int[4096];

    /**
     * Срединное и худшее время видеокарты на свечение поля с прошлого dbgReset: среднее один выпавший замер сдвигает
     * вдвое (прогон 38: срыв с шейдерпаком 0,203 мс против 0,085 по 74 замерам).
     */
    static String dbgGpuSpread() {
        int n = Math.min(dbgGpuN, DBG_GPU.length);
        if (n == 0) {
            return "no samples";
        }
        int[] a = java.util.Arrays.copyOf(DBG_GPU, n);
        java.util.Arrays.sort(a);
        return String.format(java.util.Locale.ROOT, "median %.3f, worst %.3f ms", a[n / 2] / 1e6, a[n - 1] / 1e6);
    }

    static double dbgMedianMs(boolean shade) {
        int n = Math.min(dbgFrames, DBG_DT.length);
        if (n == 0) {
            return 0;
        }
        int[] a = java.util.Arrays.copyOf(shade ? DBG_SHADE : DBG_DT, n);
        java.util.Arrays.sort(a);
        return a[n / 2] / 1e6;
    }
    static int dbgFrames, dbgGpuN, dbgSeenSum;
    static boolean dbgGpuOn;
    private static int[] gpuQ;
    private static int gpuHead, gpuTail;
    private static boolean gpuOpen, gpuBad, arraysBad;

    static void dbgReset() {
        dbgSumNs = dbgWorstNs = dbgShadeNs = dbgGpuNs = 0;
        dbgFrames = dbgGpuN = dbgSeenSum = dbgEdgeFrames = dbgEdgeSum = dbgHitSum = dbgRipVerts = 0;
        dbgRippleNs = dbgMoveNs = dbgMoved = 0;
    }

    private static void gpuBegin() {
        if (!dbgGpuOn || gpuBad) {
            return;
        }
        try {
            if (gpuQ == null) {
                if (!org.lwjgl.opengl.GLContext.getCapabilities().OpenGL33) {
                    gpuBad = true;
                    return;
                }
                gpuQ = new int[8];
                for (int i = 0; i < gpuQ.length; i++) {
                    gpuQ[i] = org.lwjgl.opengl.GL15.glGenQueries();
                }
            }
            while (gpuTail < gpuHead && org.lwjgl.opengl.GL15.glGetQueryObjecti(gpuQ[gpuTail % gpuQ.length], org.lwjgl.opengl.GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
                long ns = org.lwjgl.opengl.GL33.glGetQueryObjectui64(gpuQ[gpuTail % gpuQ.length], org.lwjgl.opengl.GL15.GL_QUERY_RESULT);
                if (dbgGpuN < DBG_GPU.length) {
                    DBG_GPU[dbgGpuN] = (int) Math.min(ns, Integer.MAX_VALUE);
                }
                dbgGpuNs += ns;
                dbgGpuN++;
                gpuTail++;
            }
            if (gpuHead - gpuTail < gpuQ.length) {
                org.lwjgl.opengl.GL15.glBeginQuery(org.lwjgl.opengl.GL33.GL_TIME_ELAPSED, gpuQ[gpuHead % gpuQ.length]);
                gpuOpen = true;
            }
        } catch (Throwable e) {
            gpuBad = true;
            RenderDebug.always(null, "holding field GPU timer unavailable: " + e);
        }
    }

    private static void gpuEnd() {
        if (!gpuOpen) {
            return;
        }
        gpuOpen = false;
        try {
            org.lwjgl.opengl.GL15.glEndQuery(org.lwjgl.opengl.GL33.GL_TIME_ELAPSED);
            gpuHead++;
        } catch (Throwable e) {
            gpuBad = true;
        }
    }

    /** Состояние поля машины для журнала и теста: «holding», «collapsing 40%»… */
    /** Для /mrtest: поле этой машины формируется заново с нуля (снимки формирования, когда поле уже стояло). */
    static void debugForm(TileReplicator te) {
        Field f = FIELDS.get(te);
        if (f != null && te != null && te.getWorld() != null) {
            f.st = FORM;
            f.t0 = te.getWorld().getTotalWorldTime() / 20.0;
            f.fq = 1;
            f.cq0 = f.rq0 = 0;
            f.fresh = false;
        }
    }

    static String debugState(TileReplicator te) {
        Field f = FIELDS.get(te);
        return f == null ? "none" : f.destroy ? (f.band ? "destroying (band)" : "destroying") : NAMES[f.st];
    }

    // --- отрисовка ---

    private static final FloatBuffer VIEW_FB = BufferUtils.createFloatBuffer(16);
    private static final float[] VIEW_M = new float[16];

    /**
     * Состояние поля машины на этот кадр (формирование, удержание, срыв, затягивание, отпускание, деструктор) и цвет
     * поля по кольцам. Одно на оба вида поля: «Объёмное» (render) и «Голограмма» (BirthEffects.hologram) — вид меняет
     * только то, чем поле нарисовано. now — секунды мира. Поля не видно — st == OFF.
     */
    static Field advance(TileReplicator te, float partialTicks, BlockReplicator.Light light, int ringRgb, boolean far, double now) {
        Field f = FIELDS.get(te);
        int want = want(te, light);
        if (f == null) {
            FIELDS.put(te, f = new Field());
        }
        boolean first = !f.seen;
        if (first) { // первая встреча (вход в мир, подгрузка чанка): сразу установившееся, без формирования на глазах
            f.seen = true;
            f.st = want == FORM ? ON : OFF;
            f.t0 = now;
        } else if (now < f.t0 - 1) {
            f.t0 = now; // время мира перевели назад
        }
        boolean destr = te.isDestroying();
        if (destr) {
            if (!f.destroy) { // корзина или самоочистка: поле удержания мгновенно становится деструктором; не было поля — волны идут сразу
                f.destroy = true;
                // первая встреча посреди разборки (вход в мир): контур был, если тело разбирают посреди роста
                f.band = first ? te.isDead() || te.getBodyStage() >= TileReplicator.STAGES : f.st == OFF || f.st == COLLAPSE || f.st == RELEASE;
                f.cut = -1;
                f.st = ON;
                f.t0 = now;
                f.hitN = 0;
            }
            // волны от излучателей к поясу: доля разобранного тела
            f.lastPr = 1 - Math.max(0, Math.min(1, te.getDecayLeft(partialTicks) / Math.max(1e-6F, te.getDecayFrom())));
        } else {
            if (f.destroy) { // деструктор погас (нет энергии) или тело разобрано
                f.destroy = false;
                f.t0 = now;
                if (te.isDecaying()) { // питание пропало: поле срывается тем же рваным срывом, что поле удержания; пройденное волнами открыто
                    f.st = COLLAPSE;
                    f.fq = 1;
                    f.fresh = true;
                    f.cut = f.lastPr;
                    f.cutBand = f.band;
                } else {
                    f.st = OFF;
                }
            }
            to(f, want, now);
            step(f, now);
            if (f.st != COLLAPSE) {
                f.cut = -1;
            }
        }
        boolean shown = f.st != OFF;
        if (light != BlockReplicator.Light.OFF) {
            te.holoColor(ringRgb, light == BlockReplicator.Light.IDLE ? IDLE_DIM : 1, !shown);
        } else if (!te.holoColorSet()) {
            te.holoColor(GROW_RGB, 1, true);
        }
        if (RenderDebug.on()) {
            RenderDebug.state(te, "holding field", (f.destroy ? f.band ? "destructor waves (band)" : "destructor waves" : NAMES[f.st]) + (shown && far ? " (not drawn beyond detail distance)" : "")
                    + (shown && light != BlockReplicator.Light.OFF ? ", color " + light.getName() : ""));
        }
        return f;
    }

    /**
     * Поле машины в этом кадре. Вызывает отрисовщик машины после клона и пыли, в координатах модели (1/16 блока), без
     * текстуры и освещения, свет 240, отбор граней выключен; в проход теней не вызывается. far — дальше «Дальности
     * подробной отрисовки»: состояние идёт, поле не рисуется.
     *
     * 5н-Т: кадр поля — это план (plan: состояние, числа вида, и если поле спокойно — задание видеокарте FieldGpu) и
     * отрисовка (здесь). В точке линзы FieldOrder сначала строит планы всех машин кадра, видеокарта считает их одной
     * пачкой, потом идёт отрисовка; без точки линзы план строится тут же.
     */
    static void render(TileReplicator te, float partialTicks, BlockReplicator.Light light, int ringRgb, boolean far) {
        Field f = FIELDS.get(te);
        if (f == null || !f.planned || f.planFrame != FieldOrder.frame()) {
            plan(te, partialTicks, light, ringRgb, far);
            f = FIELDS.get(te);
        }
        f.planned = false;
        if (f.pDraw) {
            draw(te, f, partialTicks);
        }
    }

    /** Камера в координатах оболочки (матрица вида стоит на оболочке): в CAM, сама матрица — в VIEW_M. */
    private static final float[] CAM = new float[3];

    private static void view() {
        VIEW_FB.clear();
        GlStateManager.getFloat(GL11.GL_MODELVIEW_MATRIX, VIEW_FB);
        VIEW_FB.get(VIEW_M);
        float[] mv = VIEW_M;
        float s2 = Math.max(1e-9F, mv[0] * mv[0] + mv[1] * mv[1] + mv[2] * mv[2]);
        CAM[0] = -(mv[0] * mv[12] + mv[1] * mv[13] + mv[2] * mv[14]) / s2;
        CAM[1] = -(mv[4] * mv[12] + mv[5] * mv[13] + mv[6] * mv[14]) / s2;
        CAM[2] = -(mv[8] * mv[12] + mv[9] * mv[13] + mv[10] * mv[14]) / s2;
    }

    private static final float[] HIT_RP = new float[FieldShell.HIT_MAX * FieldShell.HIT_PARAMS];
    /** /mrtest load: столько ближайших расчётов видеокарты сверить с процессором (строка в журнале на каждый). */
    static int dbgGpuCheck;

    /**
     * План поля машины на кадр: состояние, числа вида (f.look), удары ряби. Спокойное поле (без кромок формирования,
     * срыва, отпускания и волн деструктора) отдаётся видеокарте (FieldGpu.add) — расчёт пройдёт в FieldGpu.flush; числа
     * для линзы такому полю считает процессор здесь же. Матрица вида стоит на модели машины, как для render.
     */
    static void plan(TileReplicator te, float partialTicks, BlockReplicator.Light light, int ringRgb, boolean far) {
        long t0 = System.nanoTime();
        double now = (te.getWorld().getTotalWorldTime() + (double) partialTicks) / 20;
        Field f = advance(te, partialTicks, light, ringRgb, far, now);
        f.planned = true;
        f.planFrame = FieldOrder.frame();
        f.pDraw = false;
        f.pGpu = -1;
        f.pNs = 0;
        boolean shown = f.st != OFF;
        if (!shown || far) {
            return;
        }
        Mesh m = mesh(CloneRenderer.slim(te), te.isDecaying() && te.isDead());
        if (m == null || arraysBad) {
            return;
        }
        FieldShell s = m.shell;
        float a = (float) (now - f.t0), r = s.emMax + 0.6F;
        snap(f, a);
        float fq = Z[0], cq = Z[1], rq = Z[2];
        float[] c = te.getHoloColor();
        FieldShell.Look k = f.look;
        k.r = c[0];
        k.g = c[1];
        k.b = c[2];
        k.time = (float) (now % 3600);
        k.form = k.diss = -1;
        k.fglow = 1;
        k.soft = 0;
        k.tearMode = false;
        k.band = 0;
        k.stripe = 0;
        k.gain = -1;
        k.waveMode = false;
        k.cut = -1;
        k.lens = null;
        float op = 1, trem = 0;
        if (f.destroy) {
            // волны от излучателей к поясу (раскадровка: d2 = pr · EMAX · 1,04; вспышка, когда сошлись на поясе)
            float pr = f.lastPr;
            k.diss = pr * s.emMax * 1.04F;
            // фронт поля — путь по оболочке от излучателей (em), как в раскадровке v8 (Антон 18.12: «такое поведение поля
            // деструктора перенести в мод» — лёгкая неравномерность, остатки поля по бокам под конец); срез тела по-прежнему
            // ровный по высоте (CloneRenderer.destroyOrder)
            k.waveMode = false;
            k.soft = 0.36F;
            k.band = f.band ? 2.5F : 0;
            k.gain = 0.5F / 0.9F; // раскадровка: фронт волны (…·0,5 + 0,1)·exp(−d2²/0,3)
            k.stripe = 0.7F / 0.5F; // полосы (…·0,7 + 0,1) красятся цветом свечения кромки
            op = 1.25F + 1.4F * (float) Math.exp(-Math.pow((pr - 1) / 0.05F, 2));
        } else if (f.st == FORM) {
            float q = a / FORM_T;
            k.form = ez(q) * r;
            op = 1 + 0.8F * (float) Math.exp(-Math.pow((q - 0.15F) / 0.2F, 2));
        } else if (f.st == COLLAPSE || f.st == HEAL) {
            if (f.cut >= 0) {
                k.cut = f.cut * s.emMax * 1.04F;
                k.fglow = 1 - cq;
                k.band = f.cutBand ? 2.5F : 0;
            } else if (fq < 1) {
                k.form = fq * r;
                k.fglow = f.st == COLLAPSE ? 1 - cq : 0.4F;
            }
            k.diss = cq <= 0 ? -1 : cq * s.emMax * 1.02F;
            k.tearMode = true;
            if (f.st == COLLAPSE && f.fresh) { // срыв: вспышка поля
                op = 1 + 1.6F * (float) Math.exp(-Math.pow((a - 0.15F) / 0.14F, 2));
                trem = 1.1F * (float) Math.exp(-Math.pow((a - 0.15F) / 0.13F, 2)); // и дрожь преломления (раскадровка: trem)
            }
        } else if (f.st == RELEASE || f.st == UNREL) {
            k.diss = rq <= 0 ? -1 : rq * r;
            k.soft = 1;
        }
        k.op = Math.min(3, op) * c[3];
        boolean edge = k.diss >= 0 || k.form >= 0 || k.cut >= 0;
        // спокойное поле считает видеокарта; с кромкой, дрожью срыва и у деструктора — процессор (полосу кромки режет он)
        boolean gpu = !edge && !f.destroy && trem == 0 && FieldGpu.on();
        boolean ripOn = MRConfig.PERFORMANCE.fieldRipple && !f.destroy;
        float feet = CloneRenderer.feetPx(te, partialTicks);
        int hitN = 0;
        if (gpu) {
            k.rip = null;
            if (ripOn) {
                long tr = System.nanoTime();
                hitN = hits(te, f, s, now, feet);
                dbgRippleNs += System.nanoTime() - tr;
            }
        } else {
            k.rip = ripOn ? ripples(te, f, s, now, feet) : null;
        }
        // возмущение поля: одни числа и для смещения вершин модели (FieldShell.shade), и для сдвига линзы (FieldLens.queue).
        // Раскадровка: amp = (деструктор ? 1,8 : 1,3) · (1 − soft · 0,4); soft = 1 только у отпускания готового клона
        float lsoft = f.st == RELEASE || f.st == UNREL ? 1 : 0, amp = (f.destroy ? 1.8F : 1.3F) * (1 - lsoft * 0.4F);
        k.sDiss = k.diss < 0 ? 0 : f.destroy ? amp * 0.5F : amp * (1 - lsoft * 0.5F);
        k.sWInv = 1 / (0.3F + lsoft * 0.6F);
        k.sForm = k.form >= 0 || k.cut >= 0 ? amp * k.fglow : 0;
        k.trem = trem;
        k.wav = f.destroy ? 1.4F : 0;
        k.bandCut = k.cut >= 0;
        // поле возмущено — его модель движется (и без преломления в настройках: это свойство самого поля)
        boolean wave = edge || trem > 0.01F || k.rip != null || hitN > 0;
        k.disp = wave && !gpu ? m.disp : null;
        f.pMesh = m;
        f.pWave = wave;
        f.pNow = now;
        f.pDraw = true;
        f.bFrame = -1;
        if (!gpu && batchOn()) {
            // поле считает процессор: камера — сейчас, расчёт — пачкой со всеми такими машинами кадра (batch)
            GlStateManager.pushMatrix();
            GlStateManager.translate(CloneRenderer.CENTER_X, feet, CloneRenderer.CENTER_Z);
            GlStateManager.rotate(180, 0, 1, 0);
            view();
            GlStateManager.popMatrix();
            batchAdd(te, f, edge);
        }
        if (gpu) {
            GlStateManager.pushMatrix();
            GlStateManager.translate(CloneRenderer.CENTER_X, feet, CloneRenderer.CENTER_Z);
            GlStateManager.rotate(180, 0, 1, 0);
            view();
            GlStateManager.popMatrix();
            int hp = hitN > 0 ? FieldShell.hitParams(f.hits, hitN, k.time, HIT_RP) : 0;
            f.pGpu = FieldGpu.add(s, CAM[0], CAM[1], CAM[2], k, HIT_RP, hp, wave);
            if (f.pGpu < 0) { // видеокарта не взяла (отказ, нет места): этот кадр и дальше считает процессор
                if (batchOn()) {
                    batchAdd(te, f, false); // без кромки в пачку не идёт, но место линзы в порядке машин занимает
                }
                if (hitN > 0) {
                    ripCpu(f, s, k.time);
                    k.rip = f.rip;
                } else {
                    f.ripAny = false;
                }
                k.disp = wave ? m.disp : null;
            } else {
                boolean lens = FieldLens.wanted() && (wave || FieldLens.debugMode != 0), check = dbgGpuCheck > 0;
                boolean cpuRip = hitN > 0 && (lens && FieldLens.room() || check);
                if (cpuRip) { // рябь этого же кадра процессором: числа линзы и модель свечения — из одних ударов
                    long tr = System.nanoTime();
                    ripCpu(f, s, k.time);
                    dbgRippleNs += System.nanoTime() - tr;
                } else {
                    f.ripAny = false;
                }
                if (lens) {
                    if (FieldLens.room()) { // линз на кадр не больше FieldLens.MAX: остальным полям числа линзы не нужны
                        if (m.lens == null) {
                            m.lens = new float[s.nv * 4];
                        }
                        s.lensCalm(cpuRip ? f.rip : null, m.lens);
                        FieldLens.queue(s, m.lens, VIEW_M, k, now);
                    }
                    f.lensFrame = FieldOrder.frame();
                    f.lensShell = s;
                    f.lcx = CAM[0];
                    f.lcy = CAM[1];
                    f.lcz = CAM[2];
                    f.lFeet = feet;
                }
                if (check) {
                    dbgGpuCheck--;
                    gpuCheck(te, f, m, cpuRip);
                }
            }
        }
        f.pNs = System.nanoTime() - t0;
    }

    /**
     * Сверка расчёта видеокарты с процессором для этой машины (только /mrtest load): видеокарта считает сразу, процессор
     * считает то же в свои массивы (shade с рябью и сдвигом), FieldGpu.check сравнивает по вершинам.
     */
    private static void gpuCheck(TileReplicator te, Field f, Mesh m, boolean rip) {
        FieldShell s = m.shell;
        FieldShell.Look k = f.look;
        if (!FieldGpu.flush()) {
            RenderDebug.always(te, "holding field on the video card: check skipped, " + FieldGpu.status());
            return;
        }
        int[] col = new int[s.nv];
        float[] at = s.pos.clone(), disp = new float[s.nv];
        float[] wasRip = k.rip, wasDisp = k.disp;
        k.rip = rip ? f.rip : null;
        k.disp = f.pWave ? disp : null;
        s.shade(k, CAM[0], CAM[1], CAM[2], col, null, null, 0, s.nv);
        k.rip = wasRip;
        k.disp = wasDisp;
        for (int i = 0; i < s.nv * 3; i++) {
            at[i] += s.nor[i] * disp[i / 3];
        }
        RenderDebug.always(te, "holding field on the video card, check against the processor (" + f.hitN + " ripple hits): " + FieldGpu.check(s, f.pGpu, at, col));
    }

    private static void draw(TileReplicator te, Field f, float partialTicks) {
        long t0 = System.nanoTime();
        Mesh m = f.pMesh;
        FieldShell s = m.shell;
        FieldShell.Look k = f.look;
        double now = f.pNow;
        boolean wave = f.pWave, gpu = f.pGpu >= 0;
        if (gpu && FieldGpu.pending() && !FieldGpu.flush() || gpu && !FieldGpu.on()) {
            return; // расчёт видеокарты не прошёл: в этом кадре поля нет, со следующего считает процессор
        }
        GlStateManager.pushMatrix();
        GlStateManager.translate(CloneRenderer.CENTER_X, CloneRenderer.feetPx(te, partialTicks), CloneRenderer.CENTER_Z);
        GlStateManager.rotate(180, 0, 1, 0);
        long ts = System.nanoTime();
        int seen;
        long shadeNs = 0;
        Own o = null;
        if (gpu) {
            seen = s.nv;
        } else {
            view();
            float camX = CAM[0], camY = CAM[1], camZ = CAM[2];
            int[] qc = m.qcol;
            long fr = FieldOrder.frame();
            boolean lens = FieldLens.wanted() && (wave || FieldLens.debugMode != 0);
            o = own(f);
            // деструктор: цвета и полосы пересчитываются через кадр (полосы бегут 2,2 в секунду — на глаз то же, цена вдвое меньше)
            f.alt = !f.alt;
            // пачка (batch) уже посчитала это поле в его буфер или решила повторить прошлый кадр
            int bk = o != null && f.bFrame == fr && (f.bKind == B_MADE ? o.made == fr : o.made == fr - 1) ? f.bKind : 0;
            boolean reuse;
            if (bk != 0) {
                reuse = bk == B_REUSE;
            } else if (o != null) {
                // свой буфер хранит кадр машины, поэтому повтор работает при любом числе машин (с общими массивами оболочки
                // он срывался, как только машин становилось две). Половина машин пересчитывается в чётные кадры, половина —
                // в нечётные: цена кадров ровная. Машине, которой в этом кадре достаётся линза, нужны числа линзы этого
                // кадра: она повторяет кадр, только если они ещё лежат в оболочке (последней на ней считалась она)
                // Повтор — при любой длине кадра (Антон 17.12, прогон 55: волны через кадр и каждый кадр рядом на экране при
                // 43 к/с — разницы не видно)
                boolean turn = (fr + (te.getPos().hashCode() & 0x7FFF) & 1) != 0;
                reuse = f.destroy && turn && o.made == fr - 1 && (!lens || !FieldLens.room() || m.owner == f && m.lensOk);
            } else {
                reuse = f.destroy && f.alt && m.owner == f && (!lens || m.lensOk);
            }
            if (!reuse && bk == 0) {
                m.owner = f;
                if (lens) { // преломление: shade заодно отдаёт расстояния до кромок и рябь по вершинам
                    if (m.lens == null) {
                        m.lens = new float[s.nv * 4];
                    }
                    k.lens = m.lens;
                }
                m.lensOk = lens;
            }
            long moveNs = 0;
            if (reuse) {
                seen = o != null ? o.seen : m.seen;
                if (o != null) {
                    dbgOwnReuse++;
                }
            } else if (bk == B_MADE) {
                seen = o.seen;
            } else {
                // цвета вершин и сдвиг модели — участками на нескольких ядрах (FieldPar); сдвиг — до полосы кромки: она
                // режется по сдвинутой модели
                boolean edge = k.diss >= 0 || k.form >= 0 || k.cut >= 0;
                Calc j = CALC;
                j.m = m;
                j.k = k;
                j.camX = camX;
                j.camY = camY;
                j.camZ = camZ;
                j.edge = edge;
                j.wave = wave;
                j.doMove = wave || m.moved;
                j.phase = 0;
                boolean par = warmed();
                FieldPar.run(j, CHUNKS, par);
                seen = 0;
                int mvN = 0, mvAny = 0;
                for (int i = 0; i < CHUNKS; i++) {
                    seen += j.seen[i];
                    mvN += j.mv[i] & (Mesh.ANY - 1);
                    mvAny |= j.mv[i] & Mesh.ANY;
                }
                if (j.doMove) {
                    if (o != null) {
                        dbgMoved += m.moveNoted(mvN | mvAny);
                    } else {
                        moveNs = System.nanoTime();
                        dbgMoved += m.moveDone(mvN | mvAny);
                        moveNs = System.nanoTime() - moveNs;
                    }
                }
                int edgeN = 0;
                if (edge) {
                    if (o != null) {
                        packRefresh();
                        o.passes = edgePasses(k);
                        edgeN = bandsOwn(m, k, par, o.passes);
                    } else {
                        edgeN = m.edgeN = bandsPar(m, k, par);
                        m.eposF.clear();
                        m.eposF.put(m.ep, 0, m.edgeN * 3);
                        m.ecolI.clear();
                        m.ecolI.put(m.ec, 0, m.edgeN);
                    }
                    dbgEdgeFrames++;
                    dbgEdgeSum += edgeN;
                } else if (o == null) {
                    j.phase = 1;
                    FieldPar.run(j, CHUNKS, par);
                    m.edgeN = 0;
                }
                if (o != null) {
                    long tu = System.nanoTime();
                    try {
                        ownFill(m, o, edge, edgeN, par);
                        o.seen = seen;
                        o.made = fr;
                        if (dbgOwnCheck > 0) {
                            dbgOwnCheck--;
                            ownCheck(te, m, o, edge);
                        }
                    } catch (Throwable e) { // в этом кадре поля нет, со следующего — прежний путь массивами
                        o.made = -1;
                        o.body = o.edge = 0;
                        ownFail(e);
                    }
                    dbgOwnNs += System.nanoTime() - tu;
                    dbgOwnFrames++;
                }
                j.m = null;
            }
            dbgMoveNs += moveNs; // только передача сдвинутой модели в буфер: сам сдвиг идёт вместе с цветами вершин
            if (o == null) {
                m.seen = seen;
                if (!reuse) {
                    m.colInts.clear();
                    m.colInts.put(qc);
                }
                if (m.posStale) { // модель двигали для своего буфера видеокарты: буфер мест догоняет
                    m.posF.clear();
                    m.posF.put(m.st);
                    m.posStale = false;
                }
            }
            shadeNs = System.nanoTime() - ts;
            if (lens) {
                if (bk == 0 && m.owner == f && m.lensOk) { // иначе это повтор кадра без места для линзы или расчёт пачкой: запись не нужна
                    FieldLens.queue(s, m.lens, VIEW_M, k, now);
                }
                f.lensFrame = FieldOrder.frame();
                f.lensShell = s;
                f.lcx = camX;
                f.lcy = camY;
                f.lcz = camZ;
                f.lFeet = CloneRenderer.feetPx(te, partialTicks);
            }
        }

        long td = System.nanoTime();
        FieldOrder.glowOn(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE);
        GlStateManager.depthMask(false);
        GlStateManager.disableAlpha();
        GlStateManager.shadeModel(GL11.GL_SMOOTH);
        gpuBegin();
        try {
            if (gpu) {
                // места и цвета вершин уже в буфере видеокарты (FieldGpu): тот же порядок вершин и те же 16 байт на вершину
                FieldGpu.draw(f.pGpu, m.quads * 4);
            } else if (o != null) {
                o.frame = FieldOrder.frame();
                if (o.body + o.edge > 0) {
                    // свой буфер машины: видимые грани, за ними полоса кромки; те же вызовы, что у FieldGpu.draw
                    try {
                        // вершины — в буфере машины с начала либо в общем отображённом буфере пачки с места o.off
                        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, o.src != 0 ? o.src : o.buf);
                        GlStateManager.glVertexPointer(3, GL11.GL_FLOAT, 16, o.off);
                        GlStateManager.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                        GlStateManager.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, 16, o.off + 12);
                        GlStateManager.glEnableClientState(GL11.GL_COLOR_ARRAY);
                        if (o.body > 0) {
                            GlStateManager.glDrawArrays(GL11.GL_QUADS, 0, o.body);
                            RenderDebug.drew();
                        }
                        // с шейдерпаком полоса кладётся несколько раз (см. ниже у прежнего пути) — из одного буфера
                        for (int i = o.edge > 0 ? o.passes : 0; i > 0; i--) {
                            GlStateManager.glDrawArrays(GL11.GL_QUADS, o.body, o.edge);
                            RenderDebug.drew();
                        }
                        GlStateManager.glDisableClientState(GL11.GL_COLOR_ARRAY);
                        GlStateManager.glDisableClientState(GL11.GL_VERTEX_ARRAY);
                        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                    } catch (Throwable e) {
                        o.made = -1;
                        ownFail(e);
                    }
                }
            } else {
                // как WorldVertexBufferUploader: массивы вершин из памяти, по 4 вершины на грань. Рисование по номерам вершин
                // (glDrawElements, данных вчетверо меньше) проверено прогоном 37 и отклонено: перенос вершин дешевле на
                // 0,02–0,04 мс, но сама отрисовка дороже на 0,03–0,06 мс в каждом кадре, в том числе на спокойном поле
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                m.pos.position(0);
                m.col.position(0);
                GlStateManager.glVertexPointer(3, GL11.GL_FLOAT, 12, m.pos);
                GlStateManager.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                GlStateManager.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, 4, m.col);
                GlStateManager.glEnableClientState(GL11.GL_COLOR_ARRAY);
                GlStateManager.glDrawArrays(GL11.GL_QUADS, 0, m.quads * 4);
                RenderDebug.drew();
                if (m.edgeN > 0) { // полоса свечения у кромки
                    m.epos.position(0);
                    m.ecol.position(0);
                    GlStateManager.glVertexPointer(3, GL11.GL_FLOAT, 12, m.epos);
                    GlStateManager.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, 4, m.ecol);
                    // с шейдерпаком сложение идёт до сведения яркости кадра: днём один слой полосы почти не виден (прогон 15),
                    // поэтому полоса кладётся несколько раз; без шейдерпака — один
                    if (packTick-- <= 0) {
                        packTick = 120;
                        pack = RenderReplicator.shaderPackInUse();
                    }
                    // срыв — в два слоя: в три его красный с зелёным насыщались в золото, а хвост полосы расплывался (прогон 16)
                    for (int i = edgePasses(k); i > 0; i--) {
                        GlStateManager.glDrawArrays(GL11.GL_QUADS, 0, m.edgeN);
                        RenderDebug.drew();
                    }
                }
                GlStateManager.glDisableClientState(GL11.GL_COLOR_ARRAY);
                GlStateManager.glDisableClientState(GL11.GL_VERTEX_ARRAY);
            }
        } catch (Throwable e) {
            arraysBad = true;
            RenderDebug.must(te, "holding field: drawing from vertex arrays failed, field is not drawn: " + e);
        }
        gpuEnd();
        GlStateManager.resetColor();
        GlStateManager.color(1, 1, 1, 1);
        GlStateManager.shadeModel(GL11.GL_FLAT);
        GlStateManager.enableAlpha();
        GlStateManager.depthMask(true);
        FieldOrder.glowOff();
        GlStateManager.popMatrix();
        dbgDrawNs += System.nanoTime() - td;

        long dt = System.nanoTime() - t0 + f.pNs;
        if (dbgFrames < DBG_DT.length) {
            DBG_DT[dbgFrames] = (int) Math.min(dt, Integer.MAX_VALUE);
            DBG_SHADE[dbgFrames] = (int) Math.min(shadeNs, Integer.MAX_VALUE);
        }
        dbgSumNs += dt;
        dbgShadeNs += shadeNs;
        dbgWorstNs = Math.max(dbgWorstNs, dt);
        dbgSeenSum += seen;
        dbgFrames++;
    }
}
