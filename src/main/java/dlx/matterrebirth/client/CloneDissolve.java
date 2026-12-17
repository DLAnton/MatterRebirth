package dlx.matterrebirth.client;

import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.util.ResourceLocation;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;

import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.WeakHashMap;

/**
 * 5н-1. Распад вокселями (раскадровка «Распад клона» v5, идея Антона 06.12 «как по щелчку Таноса»): при откате кожи
 * (машина без энергии) и при распаде погибшего снятое не срезается ровной линией, а уходит по вокселю рельефным фронтом,
 * как идёт печать слоёв: воксель у фронта загорается переливом отката на месте, через GLOW_T отрывается и улетает
 * светящейся пылью — верх клона вдоль тела в излучатель на потолке, низ — в кольцо излучателя на полу (вариант Б, «В
 * материю»). Тело — препятствие: пыль обтекает его. До излучателя долетает каждая четвёртая частица — в бак возвращается
 * 1/4 UU (5г); остальные вспыхивают и выгорают по дороге.
 * <p>
 * Кожа — 4 вокселя на тексель скина (оба слоя; прозрачные тексели второго слоя пропускаются), каждый на своём месте
 * поверхности, вровень с ней внутрь. У погибшего под кожей — решётка вокселей по пикселю модели (тело уходит объёмом).
 * Ключ вокселя (RevealMesh) — доля стадии (или остаток распада), при которой он уходит: высота с объёмным шумом ±RELIEF.
 * Сетки собираются раз на скин (по картинке скина: какие тексели непрозрачны), держатся до перезагрузки ресурсов;
 * 5н-1+: считаются в фоновом потоке и грузятся в списки OpenGL порциями, до готовности тело рисуется ровным срезом.
 * Пыль считается на клиенте в координатах модели машины (1/16 блока, лицо — z = 0) по реальному времени, без пакетов.
 * Настройка «Производительность → Распад вокселями» (cloneDissolve); дальше detailDistance — как раньше, ровным срезом.
 */
public final class CloneDissolve {

    private CloneDissolve() {
    }

    // --- рельеф фронта (раскадровка: ±2,6 px машины = 3,3 px клона; шум 2,4 и 1,0 px машины) ---
    private static final float S = CloneRenderer.SCALE;
    static final float RELIEF = 2.6F / S;
    private static final float N1 = 2.4F / S, N2 = 1.0F / S, JITTER = 0.3F / S;
    /** Доля стадии 0..1 ↔ высота фронта: от ниже ступней до выше макушки с запасом на рельеф. */
    private static final float LO = -RELIEF - 0.3F, HI = 33F + RELIEF + 0.3F;
    /** Сколько секунд воксель светится на месте, прежде чем оторваться. */
    static final float GLOW_T = 0.6F;
    /** 5н-4: сколько последних напечатанных ключей кожи светятся кромкой роста (ключ ≈ 0,15 px высоты). */
    private static final int GROW_GLOW = 9;

    // --- пыль ---
    private static final float LIFE = 2.6F, REFUND = 0.25F, MARG = 0.6F, RING_R = 3.9F;
    /** Внутренность камеры в модели машины (лицо z = 0): пыль не выходит за стекло. */
    private static final float CH_X0 = 1.2F, CH_X1 = 14.8F, CH_Z0 = 1.2F, CH_Z1 = 14.3F, CH_Y0 = 2.4F, CH_Y1 = 29.4F;
    private static final float SUB_DT = 1 / 120F;
    private static final int MAX_DUST = 4000, MAX_SPAWN = 400;

    /** Выставляет отрисовщик машины: проход теней шейдера (там пыль не рождается и не рисуется). */
    static boolean shadow;
    /** Рисуется окно машины: как проход теней (без пыли и часов), но сетку можно запросить. */
    static boolean gui;

    /** Включено ли: настройка, подробная отрисовка (ближе detailDistance), не окно машины. */
    static boolean on() {
        return MRConfig.PERFORMANCE.cloneDissolve && !CloneRenderer.far;
    }

    // =================================================================================================================
    // Сетки вокселей
    // =================================================================================================================

    /** Сетки одного скина: по частям тела (у погибшего каждая часть в своей позе). */
    private static final class Mesh {
        final RevealMesh[] parts = new RevealMesh[6];
        /** Воксели для пыли, по возрастанию ключа: центр (пиксели клона, до позы), нормаль, размер, часть, объём ли. */
        float[] fv, x, y, z, nx, ny, nz, sz;
        int[] part;
        boolean[] inner;
        /** Тело посреди роста (кожи нет): вся пыль — ткань под кожей. */
        boolean tissue;
        int skinCount;
        /** 5н-4: воксели кожи по ключам в порядке вылета частиц роста: order[keyStart[k] .. keyStart[k + 1]). */
        int[] order, keyStart;
        long built;
        /** Картинка скина была прочитана (иначе — все тексели второго слоя; пересобрать, когда скин загрузится). */
        boolean pixels;
        /** Расчёт не удался: пустая сетка, тело рисуется ровным срезом (повтор через REBUILD_MS). */
        boolean failed;
        /** Кусочки по частям, пока списки OpenGL загружаются порциями (потом null). */
        RevealMesh.Builder[] bs;
        /** Только у сетки волн (#waves): кусочки [часть][набор] с порядком — ключ на фронте рисуется по одному вокселю. */
        RevealMesh.Kept[][] kept;
        /** Расчёт в фоне, нс. */
        long cpuNs;
    }

    /**
     * 5н-1+ (Антон 09.12): сетка, которая считается в фоне (воксели и кусочки, без OpenGL — поток CloneRenderer.PRE) и
     * затем загружается в списки OpenGL порциями по ~2 мс за кадр. Раньше всё собиралось одним кадром (64–75 мс).
     */
    private static final class Work {
        java.util.concurrent.Future<Mesh> fu;
        /** Посчитанная сетка (списки ещё грузятся); null — расчёт идёт. */
        Mesh mesh;
        boolean pixels;
        long startNs;
    }

    private static final Map<String, Mesh> MESHES = new HashMap<>();
    /** Сетки в работе по ключу скина (только поток отрисовки). */
    private static final Map<String, Work> WORK = new HashMap<>();
    /** Поколение: F3+T его меняет, работа прежнего поколения, не начавшись, ничего не считает. */
    private static volatile int gen;
    /**
     * TODO(релиз): для /mrtest dissolve — сколько сеток стало готово, худший кадр распада (вместе с порциями загрузки
     * списков), нс; расчёт в фоне, число порций загрузки и самая долгая порция.
     */
    static int dbgBuilt, dbgSlices;
    static long dbgWorstNs, dbgFrames, dbgSumNs, dbgCpuNs, dbgMaxSliceNs;
    /** Замер по частям (/mrtest load): воксельное тело, сетки и списки, шаг пыли — суммы по кадрам, нс. */
    static long dbgBodySumNs, dbgMeshSumNs, dbgStepSumNs;
    /** /mrtest dissolve, замер отрезка (сбрасывает тест): худший кадр, время рождения частиц роста и отрисовки частиц, пик частиц роста. */
    static long dbgSpanWorstNs, dbgStageSumNs, dbgDrawSumNs;
    static int dbgSeedPeak;
    /** Сколько четырёхугольников частиц (пыль и частицы роста) отправлено на отрисовку с начала замера: мерка, не зависящая от железа. */
    static long dbgQuads;
    /**
     * Первые 3 с после перезагрузки ресурсов (F3+T) кадры идут в отдельный счёт dbgReloadWorstNs: игра в это время
     * пересобирает чанки и списки, и порция загрузки сетки раз заняла 18,6 мс вместо обычных 2,2 (прогон 12.12).
     */
    static long dbgReloadWorstNs;
    private static boolean reloadMark;
    private static long reloadUntilNs;
    /**
     * /mrtest dissolve: время видеокарты на отрисовку частиц (запрос GL_TIME_ELAPSED вокруг пыли и частиц роста; итог
     * читается кадром-двумя позже, без ожидания). Антон 12.12: FPS на мощном железе нагрузку не показывает.
     */
    static boolean dbgGpuOn;
    static long dbgGpuNs;
    static int dbgGpuN;
    private static int[] gpuQ;
    private static int gpuHead, gpuTail;
    private static boolean gpuOpen, gpuBad;

    private static void gpuBegin() {
        if (!dbgGpuOn || gpuBad || shadow) {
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
                dbgGpuNs += org.lwjgl.opengl.GL33.glGetQueryObjectui64(gpuQ[gpuTail % gpuQ.length], org.lwjgl.opengl.GL15.GL_QUERY_RESULT);
                dbgGpuN++;
                gpuTail++;
            }
            if (gpuHead - gpuTail < gpuQ.length) {
                org.lwjgl.opengl.GL15.glBeginQuery(org.lwjgl.opengl.GL33.GL_TIME_ELAPSED, gpuQ[gpuHead % gpuQ.length]);
                gpuOpen = true;
            }
        } catch (Throwable e) {
            gpuBad = true;
            RenderDebug.always(null, "dissolve GPU timer unavailable: " + e);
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
    /** Из чего сложился худший кадр распада (12.12: первый прогон 5н-1+ — разовый кадр 13,46 мс, журнал не знал, чей). */
    static String dbgWorstWhat = "";
    /** Части текущего кадра, нс: чтение картинки скина, порция списков (обнуляет frameDone). */
    private static long fPixelsNs, fListsNs, fSubmitNs;
    /** Кадр распада дольше этого — строка «slow dissolve frame» в журнал. */
    private static final long SLOW_FRAME_NS = 4_000_000;
    /** Как часто проверять, не загрузилась ли картинка скина (сетка без неё — все тексели второго слоя). */
    private static final long REBUILD_MS = 5000;

    private static void free(Mesh m) {
        for (int p = 0; p < m.parts.length; p++) {
            if (m.parts[p] != null) {
                m.parts[p].delete();
                m.parts[p] = null;
            }
        }
        if (m.bs != null) {
            for (RevealMesh.Builder b : m.bs) {
                b.discard(); // загруженные заранее списки
            }
            m.bs = null;
        }
    }

    /** Освободить всё (перезагрузка ресурсов): фоновые работы — дождаться и забыть. */
    static void reload() {
        gen++;
        reloadMark = true;
        for (Work w : WORK.values()) {
            Mesh m = w.mesh;
            if (m == null) {
                try {
                    m = w.fu.get();
                } catch (Exception ignored) {
                    // работа не удалась: освобождать нечего
                }
            }
            if (m != null) {
                free(m);
            }
        }
        WORK.clear();
        for (Mesh m : MESHES.values()) {
            free(m);
        }
        MESHES.clear();
        SLUMP.clear();
        for (java.util.concurrent.Future<Flow> fu : FLOW_FU) {
            if (fu != null) {
                try {
                    fu.get(); // читает вещество слоёв дерева печати: дождаться до его сброса
                } catch (Exception ignored) {
                    // прежнее поколение
                }
            }
        }
        for (int i = 0; i < spawnN; i++) { // заказы частиц прежнего поколения сеток — долой
            SPAWNS[i].s = null;
            SPAWNS[i].fl = null;
            SPAWNS[i].skin = null;
        }
        spawnN = 0;
        Arrays.fill(FLOWS, null);
        Arrays.fill(FLOW_FU, null);
        Arrays.fill(FLOW_BAD, false);
    }

    /** Наборы сетки: кожа (с текстурой скина), свечение фронта (сложением), объём погибшего по сторонам (цветом). */
    private static final int SET_SKIN = 0, SET_GLOW = 1, SET_IN_TOP = 2, SET_IN_X = 3, SET_IN_Z = 4, SET_GLOW_IN = 5;

    /** Картинка скина: ARGB, ширина, высота; null — ещё не загружена. */
    static int[] pixels(ResourceLocation skin, int[] size) {
        Minecraft.getMinecraft().getTextureManager().bindTexture(skin);
        int w = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
        int h = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
        if (w < 64 || h < 32 || w > 1024 || h > 1024) { // нет картинки или пока «нет текстуры» 16×16
            GlStateManager.bindTexture(0);
            return null;
        }
        IntBuffer buf = BufferUtils.createIntBuffer(w * h);
        GL11.glGetTexImage(GL11.GL_TEXTURE_2D, 0, GL12.GL_BGRA, GL12.GL_UNSIGNED_INT_8_8_8_8_REV, buf);
        int[] out = new int[w * h];
        buf.get(out);
        size[0] = w;
        size[1] = h;
        GlStateManager.bindTexture(0);
        return out;
    }

    /**
     * Сетка скина, готовая к показу, или null — ещё считается в фоне или грузит списки (вызывающий рисует ровный срез).
     * Каждый вызов двигает работу: готовый расчёт — порция списков OpenGL (одна на кадр, общая с сетками стадий).
     */
    private static Mesh mesh(CloneSkins.Skin skin, boolean slim, boolean waves) {
        // waves (5н-9): порядок вокселей — двумя волнами от макушки и ступней к поясу (распад, деструктор); иначе — снизу вверх (кожа)
        String key = skin.texture + (slim ? "#slim" : "") + (waves ? "#waves" : "");
        Mesh m = MESHES.get(key);
        Work w = WORK.get(key);
        if (w != null) {
            Mesh ready = advance(key, w);
            if (ready != null) {
                m = ready;
            }
            return m;
        }
        long now = System.currentTimeMillis();
        if (m != null && (m.pixels || now - m.built < REBUILD_MS)) {
            return m;
        }
        // картинку скина (OpenGL) читает поток отрисовки, до постановки работы
        int[] size = new int[2];
        long tp = System.nanoTime();
        int[] px = pixels(skin.texture, size);
        fPixelsNs += System.nanoTime() - tp;
        if (m != null) {
            m.built = now;
            if (px == null && !m.failed) {
                return m; // картинки всё ещё нет: то же самое не пересобирать
            }
        }
        if (px == null) {
            size[0] = size[1] = 64;
        }
        int w0 = size[0], h0 = size[1], g = gen;
        Work nw = new Work();
        nw.pixels = px != null;
        nw.startNs = System.nanoTime();
        // Обычный класс вместо лямбды: первый запрос сетки за игру стоил 2–6 мс сверх чтения картинки (прогоны 8, 9, 11:
        // кадр 8,27 мс, из них 6,3 мс не расписаны) — предположительно первая привязка лямбды; время постановки — в раскладке кадра
        long ts = System.nanoTime();
        nw.fu = CloneRenderer.PRE.submit(new Job(px, w0, h0, slim, waves, g));
        fSubmitNs += System.nanoTime() - ts;
        WORK.put(key, nw);
        return m;
    }

    /** Расчёт сетки в фоне. */
    private static final class Job implements java.util.concurrent.Callable<Mesh> {
        private final int[] px;
        private final int w, h, g;
        private final boolean slim, waves;

        Job(int[] px, int w, int h, boolean slim, boolean waves, int g) {
            this.waves = waves;
            this.px = px;
            this.w = w;
            this.h = h;
            this.slim = slim;
            this.g = g;
        }

        @Override
        public Mesh call() {
            if (g != gen) {
                return null; // F3+T до начала
            }
            long t = System.nanoTime();
            Mesh r = compute(px, w, h, slim, waves);
            r.cpuNs = System.nanoTime() - t;
            return r;
        }
    }

    /** Двинуть работу: расчёт готов — порция списков; всё загружено — сетка в MESHES (прежняя освобождается). */
    private static Mesh advance(String key, Work w) {
        if (w.mesh == null) {
            if (!w.fu.isDone()) {
                return null;
            }
            try {
                w.mesh = w.fu.get();
            } catch (Exception e) {
                dlx.matterrebirth.MatterRebirth.LOG.warn("dissolve voxel mesh {} failed: {}", key, e.toString());
            }
            if (w.mesh == null) { // не удалась или прежнее поколение: забыть, следующий вызов поставит заново (не чаще REBUILD_MS)
                WORK.remove(key);
                Mesh old = MESHES.get(key);
                if (old != null) {
                    old.built = System.currentTimeMillis();
                } else {
                    Mesh stub = new Mesh(); // пустая: тело рисуется ровным срезом, повтор через REBUILD_MS
                    stub.fv = stub.x = stub.y = stub.z = stub.nx = stub.ny = stub.nz = stub.sz = new float[0];
                    stub.part = new int[0];
                    stub.inner = new boolean[0];
                    stub.order = new int[0];
                    stub.keyStart = new int[RevealMesh.KEYS + 1];
                    stub.built = System.currentTimeMillis();
                    stub.failed = true;
                    MESHES.put(key, stub);
                }
                return null;
            }
        }
        Mesh m = w.mesh;
        if (!CloneRenderer.stageSlot()) {
            return null; // порция этого кадра уже была (другая машина, сетки стадий, проход теней)
        }
        long left = CloneRenderer.STAGE_BUDGET, tl = System.nanoTime();
        boolean all = true;
        for (RevealMesh.Builder b : m.bs) {
            long t = System.nanoTime();
            if (!b.stage(left)) {
                all = false;
                break;
            }
            left -= System.nanoTime() - t;
            if (left <= 0) {
                for (RevealMesh.Builder c : m.bs) {
                    all &= c.staged() != null && c.staged().compiled();
                }
                break;
            }
        }
        fListsNs += System.nanoTime() - tl;
        if (!all) {
            return null;
        }
        int slices = 0;
        long max = 0;
        for (int p = 0; p < 6; p++) {
            RevealMesh r = m.bs[p].build(); // уже загружена: только отдаёт
            m.parts[p] = r;
            slices += r.slices;
            max = Math.max(max, r.maxSlice);
        }
        m.bs = null;
        m.built = System.currentTimeMillis();
        m.pixels = w.pixels;
        WORK.remove(key);
        Mesh old = MESHES.put(key, m);
        if (old != null) {
            free(old);
        }
        dbgBuilt++;
        dbgCpuNs += m.cpuNs;
        dbgSlices += slices;
        dbgMaxSliceNs = Math.max(dbgMaxSliceNs, max);
        // мимо ограничения частоты: после F3+T строка терялась среди сотен строк пересборки (прогон 12.12)
        RenderDebug.always(null, String.format("built dissolve voxels %s: %d skin + %d body voxels, background cpu %.1f ms, "
                        + "lists loaded in %d slices, longest %.1f ms, ready %.0f ms after request%s", key, m.skinCount,
                m.fv.length - m.skinCount, m.cpuNs / 1e6, slices, max / 1e6, (System.nanoTime() - w.startNs) / 1e6,
                w.pixels ? "" : " (skin image not loaded yet)"));
        return m;
    }

    /**
     * Прогрев (кожа растёт, погибший ещё цел): сетка считается и грузится заранее, чтобы к началу отката или распада
     * была готова. Дёшево: готовая — один поиск в таблице.
     */
    static void prepare(TileReplicator te, CloneSkins.Skin skin, boolean slim, boolean waves) {
        if (skin == null || shadow || !on()) {
            return;
        }
        long t0 = System.nanoTime();
        mesh(skin, slim, waves);
        State s = state(te);
        long d = System.nanoTime() - t0;
        s.frameNs += d;
        s.meshNs += d;
    }

    /** Воксель (до сортировки). */
    private static final class V {
        float x, y, z, nx, ny, nz, sz, sx, sy, szz, u, v, fv;
        int part;
        boolean inner;
    }

    /** Расчёт сетки без OpenGL (фоновый поток): воксели, ключи, кусочки по частям. */
    private static Mesh compute(int[] px, int w, int h, boolean slim, boolean waves) {
        float[][] boxes = slim ? CloneRenderer.MUSCLE_BOXES_SLIM : CloneRenderer.MUSCLE_BOXES;
        List<V> all = new ArrayList<>();
        for (int p = 0; p < 6; p++) {
            final int part = p;
            CloneRenderer.skinFaces(p, slim, (ax, ay, az, au, av, bx, by, bz, bu, bv, dx, dy, dz, du, dv, fnx, fny, fnz, texW, texH) -> {
                float u0 = au * texW, v0 = av * texH, u1 = bu * texW, v1 = bv * texH, u3 = du * texW, v3 = dv * texH;
                float pax = u1 - u0, pay = v1 - v0, pbx = u3 - u0, pby = v3 - v0, det = pax * pby - pay * pbx;
                if (Math.abs(det) < 1e-6F) {
                    return;
                }
                float e1x = bx - ax, e1y = by - ay, e1z = bz - az, e2x = dx - ax, e2y = dy - ay, e2z = dz - az;
                float cx = e1y * e2z - e1z * e2y, cy = e1z * e2x - e1x * e2z, cz = e1x * e2y - e1y * e2x;
                float texel = (float) Math.sqrt(Math.sqrt(cx * cx + cy * cy + cz * cz) / Math.abs(det));
                float sz = texel / 2;
                float umin = Math.min(u0, Math.min(u1, u3)), umax = Math.max(u0, Math.max(u1, u3));
                float vmin = Math.min(v0, Math.min(v1, v3)), vmax = Math.max(v0, Math.max(v1, v3));
                for (int tx = (int) Math.floor(umin + 1e-4F); tx < Math.ceil(umax - 1e-4F); tx++) {
                    for (int ty = (int) Math.floor(vmin + 1e-4F); ty < Math.ceil(vmax - 1e-4F); ty++) {
                        if (px != null) {
                            int a = px[(Math.floorMod(ty, h)) * w + Math.floorMod(tx, w)] >>> 24;
                            if (a < 26) {
                                continue;
                            }
                        }
                        for (int k = 0; k < 4; k++) {
                            float ox = (k & 1) == 0 ? 0.25F : 0.75F, oy = (k & 2) == 0 ? 0.25F : 0.75F;
                            float qx = tx + ox - u0, qy = ty + oy - v0;
                            float sa = (qx * pby - qy * pbx) / det, ta = (pax * qy - pay * qx) / det;
                            V vx = new V();
                            vx.x = ax + e1x * sa + e2x * ta - fnx * sz / 2;
                            vx.y = ay + e1y * sa + e2y * ta - fny * sz / 2;
                            vx.z = az + e1z * sa + e2z * ta - fnz * sz / 2;
                            if (hidden(boxes, part, vx.x, vx.y, vx.z)) {
                                continue;
                            }
                            vx.nx = fnx;
                            vx.ny = fny;
                            vx.nz = fnz;
                            vx.sz = vx.sx = vx.sy = vx.szz = sz;
                            vx.u = (tx + 0.5F) / w;
                            vx.v = (ty + 0.5F) / h;
                            vx.part = part;
                            all.add(vx);
                        }
                    }
                }
            });
        }
        int skinCount = all.size();
        // тело погибшего: решётка по пикселю модели под слоем кожи (грани не совпадают с гранями кожи)
        for (int p = 0; p < 6; p++) {
            float[] b = boxes[p];
            float sk = 0.5F;
            float[] lo = {b[0] + sk, b[1] + sk, b[2] + sk}, hi = {b[3] - sk, b[4] - sk, b[5] - sk};
            int[] n = new int[3];
            float[] cs = new float[3];
            for (int a = 0; a < 3; a++) {
                n[a] = Math.max(1, Math.round(hi[a] - lo[a]));
                cs[a] = (hi[a] - lo[a]) / n[a];
            }
            for (int i = 0; i < n[0]; i++) {
                for (int j = 0; j < n[1]; j++) {
                    for (int k = 0; k < n[2]; k++) {
                        V vx = new V();
                        vx.x = lo[0] + (i + 0.5F) * cs[0];
                        vx.y = lo[1] + (j + 0.5F) * cs[1];
                        vx.z = lo[2] + (k + 0.5F) * cs[2];
                        float hx = vx.x, hz = vx.z, hl = (float) Math.sqrt(hx * hx + hz * hz);
                        vx.nx = hl > 1e-3F ? hx / hl : 0;
                        vx.nz = hl > 1e-3F ? hz / hl : 1;
                        vx.sx = cs[0] * 0.999F;
                        vx.sy = cs[1] * 0.999F;
                        vx.szz = cs[2] * 0.999F;
                        vx.sz = Math.min(cs[0], Math.min(cs[1], cs[2]));
                        vx.part = p;
                        vx.inner = true;
                        all.add(vx);
                    }
                }
            }
        }
        Random rnd = new Random(1234);
        for (V vx : all) {
            float n = 0.65F * noise(vx.x / N1, vx.y / N1, vx.z / N1) + 0.35F * noise(vx.x / N2 + 31, vx.y / N2 + 17, vx.z / N2 + 7);
            float ye = vx.y + (n * 2 - 1) * RELIEF + (rnd.nextFloat() - 0.5F) * JITTER;
            vx.fv = clamp01((ye - LO) / (HI - LO));
        }
        if (waves) { // 5н-9: первыми уходят макушка и ступни, последним — пояс (тот же порядок, что у застывшего тела)
            for (V vx : all) {
                vx.fv = 1 - CloneRenderer.destroyOrder(vx.x, vx.y, vx.z);
            }
        }
        all.sort((a, b) -> Float.compare(a.fv, b.fv));

        Mesh m = new Mesh();
        int n = all.size();
        m.fv = new float[n];
        m.x = new float[n];
        m.y = new float[n];
        m.z = new float[n];
        m.nx = new float[n];
        m.ny = new float[n];
        m.nz = new float[n];
        m.sz = new float[n];
        m.part = new int[n];
        m.inner = new boolean[n];
        m.skinCount = skinCount;
        RevealMesh.Builder[] bs = new RevealMesh.Builder[6];
        for (int p = 0; p < 6; p++) {
            bs[p] = new RevealMesh.Builder(RevealMesh.FULL, RevealMesh.POS, RevealMesh.POS, RevealMesh.POS, RevealMesh.POS, RevealMesh.POS);
        }
        for (int i = 0; i < n; i++) {
            V vx = all.get(i);
            m.fv[i] = vx.fv;
            m.x[i] = vx.x;
            m.y[i] = vx.y;
            m.z[i] = vx.z;
            m.nx[i] = vx.nx;
            m.ny[i] = vx.ny;
            m.nz[i] = vx.nz;
            m.sz[i] = vx.sz;
            m.part[i] = vx.part;
            m.inner[i] = vx.inner;
            cube(bs[vx.part], RevealMesh.key(vx.fv), vx, waves ? vx.fv : -1);
        }
        if (waves) {
            m.kept = new RevealMesh.Kept[6][6];
            for (int p = 0; p < 6; p++) {
                for (int set = 0; set < 6; set++) {
                    m.kept[p][set] = bs[p].keep(set);
                }
            }
        }
        // 5н-4: воксели кожи по ключам (fv по возрастанию — ключи тоже), внутри ключа — вразнобой
        long[] ord = new long[skinCount];
        int no = 0;
        for (int i = 0; i < n; i++) {
            if (!m.inner[i]) {
                ord[no++] = (long) RevealMesh.key(m.fv[i]) << 52 | (long) (hash3(i, 5, 11) * 0x100000) << 32 | i;
            }
        }
        Arrays.sort(ord, 0, no);
        m.order = new int[no];
        m.keyStart = new int[RevealMesh.KEYS + 1];
        for (int i = 0; i < no; i++) {
            m.order[i] = (int) ord[i];
            m.keyStart[(int) (ord[i] >>> 52) + 1]++;
        }
        for (int k = 0; k < RevealMesh.KEYS; k++) {
            m.keyStart[k + 1] += m.keyStart[k];
        }
        m.bs = bs;
        return m;
    }

    /** Воксель кожи внутри соседней части (стык рука — туловище, нога — нога, низ головы): не виден никогда. */
    private static boolean hidden(float[][] boxes, int own, float x, float y, float z) {
        for (int p = 0; p < boxes.length; p++) {
            if (p == own) {
                continue;
            }
            float[] b = boxes[p];
            float d = Math.min(Math.min(x - b[0], b[3] - x), Math.min(Math.min(y - b[1], b[4] - y), Math.min(z - b[2], b[5] - z)));
            if (d > 0.05F) {
                return true;
            }
        }
        return false;
    }

    /**
     * Куб вокселя в наборы: кожа — пять граней (внутренняя лежит на мышцах, её не видно), цвет — тексель скина;
     * свечение — те же грани без текстуры; объём — все шесть, по сторонам в свои наборы (затенение цветом).
     */
    private static void cube(RevealMesh.Builder b, int key, V v, float order) {
        float hx = v.sx / 2, hy = v.sy / 2, hz = v.szz / 2;
        // грани: +x, −x, +y, −y, +z, −z
        for (int f = 0; f < 6; f++) {
            int ax = f / 2, sg = f % 2 == 0 ? 1 : -1;
            float fnx = ax == 0 ? sg : 0, fny = ax == 1 ? sg : 0, fnz = ax == 2 ? sg : 0;
            if (!v.inner && fnx == -v.nx && fny == -v.ny && fnz == -v.nz) {
                continue; // внутренняя грань кожи
            }
            float[] q = new float[24];
            float cx = v.x + fnx * hx, cy = v.y + fny * hy, cz = v.z + fnz * hz;
            // два направления в плоскости грани
            float ux = ax == 0 ? 0 : 1, uy = 0, uz = ax == 0 ? 1 : 0;
            float wx = 0, wy = ax == 1 ? 0 : 1, wz = ax == 1 ? 1 : 0;
            float su = ax == 0 ? hz : hx, sw = ax == 1 ? hz : hy;
            float[][] c = {{-1, -1}, {1, -1}, {1, 1}, {-1, 1}};
            for (int i = 0; i < 4; i++) {
                q[i * 5] = cx + ux * su * c[i][0] + wx * sw * c[i][1];
                q[i * 5 + 1] = cy + uy * su * c[i][0] + wy * sw * c[i][1];
                q[i * 5 + 2] = cz + uz * su * c[i][0] + wz * sw * c[i][1];
                q[i * 5 + 3] = v.u;
                q[i * 5 + 4] = v.v;
            }
            q[20] = ax == 1 ? (sg > 0 ? 1F : 0.5F) : ax == 2 ? 0.8F : 0.6F;
            q[21] = fnx;
            q[22] = fny;
            q[23] = fnz;
            int set = v.inner ? (ax == 1 ? SET_IN_TOP : ax == 0 ? SET_IN_X : SET_IN_Z) : SET_SKIN;
            if (order >= 0) { // волны: порядок вокселя — фронт снимает воксели по одному, а не ключом разом
                b.addOrdered(set, key, q, order);
            } else {
                b.add(set, key, q);
            }
            b.add(v.inner ? SET_GLOW_IN : SET_GLOW, key, q);
        }
    }

    // =================================================================================================================
    // Отрисовка тела
    // =================================================================================================================

    /** Состояние машины для распада: скорость фронта, прошлый край, пыль. */
    private static final class State {
        /** Входы частиц роста в поле удержания, ещё не забранные HoldField (рябь). */
        final float[] fh = new float[FIELD_HITS * 3];
        int fhN;
        float prevF = Float.NaN, rate, edge = Float.NaN;
        long prevNs;
        boolean dead;
        /** Обмякшая поза и бледный скин погибшего (dead без slump — живой клон или застывшее тело под корзиной). */
        boolean slump;
        Mesh mesh;
        final List<Dust> dust = new ArrayList<>();
        long dustNs;
        int spawned;
        /** Для /mrtest: когда последний раз рисовалось тело вокселями (мс), время распада в этом кадре (нс). */
        long lastDrawMs;
        long frameNs;
        /** Пыль кадра ждёт прозрачного прохода: преграды, верх тела и цвет перелива, посчитанные в renderDust. */
        boolean glowPending;
        float[][] glowBoxes;
        float glowTop, glowBot;
        int glowShimmer;
        /** Части кадра, нс (журнал худшего кадра): сетка (картинка скина, списки), тело, шаг пыли, отрисовка пыли; оторвалось за кадр. */
        long meshNs, bodyNs, glowNs, stepNs, dustDrawNs, stageNs;
        /** 5н-2: стадия, у которой идёт откат (−1 — нет), ключ её фронта в прошлом кадре, сколько оторвалось и сколько без пути. */
        int stStage = -1, stTop, stSpawned, stHidden;
        /** Откат стадии постепенно: дробный ключ фронта прошлого кадра и сколько клеток ключа уже оторвалось. */
        float stF;
        final int[] stCount = new int[RevealMesh.KEYS];
        boolean stCounted;
        int frameSpawn;
        /** Для /mrtest: сколько секунд прошло по часам пыли (должно идти вровень с настоящими, кроме паузы игры). */
        double dustClock;
        /** 5н-4: частицы материи роста; стадия, которая растёт (−1 — нет), её фронт в ключах (дробный и целый), скорость фронта, ключей в секунду. */
        final List<Seed> seeds = new ArrayList<>();
        int grStage = -1, grKey = -1;
        float grF = Float.NaN, grRate;
        long grNs;
        /** Сколько клеток каждого ключа уже получили свою частицу (клетки ключа идут в порядке вылета). */
        final int[] grCount = new int[RevealMesh.KEYS];
        /** Отрисовщик клона в этом кадре вёл рост (иначе частицы роста убираются: клон не рисуется, окно машины, погибший). */
        boolean grSeen;
        /** Сетка кожи, которая в этом кадре рисовалась растущей (drawBody), — источник частиц роста кожи; stageGrow забирает. */
        Mesh grMesh;
        /** Камера в модели машины (view) и счётчик кадров до следующего чтения. */
        final float[] cam = new float[3];
        /** Оси экрана в модели машины (вправо, вверх), единичные: для частиц одной гранью к камере. */
        final float[] camR = {1, 0, 0}, camU = {0, 1, 0};
        int camAge;
        /** Для /mrtest: вылетело, встало на место до печати, напечатано раньше прилёта, кадров-частиц внутри напечатанного, без пути. */
        int grSpawned, grArrived, grLate, grInside, grNoPath;
        /** Растёт при каждом сбросе частиц роста: частицы, заказанные до сброса (spawnFlush), в список уже не попадут. */
        int grEpoch;
        /** Для /mrtest: сколько частиц летит путём раскадровки, сколько по клеткам (запасной путь), сколько входит в ткань. */
        int grFly, grGrid, grSink;
    }

    private static final Map<TileReplicator, State> STATES = new WeakHashMap<>();

    private static final long[] GUI_NS = new long[7];

    /** Окно машины: время его отрисовки не идёт в замер кадра камеры. */
    static void guiTimers(TileReplicator te, boolean save) {
        State s = state(te);
        if (save) {
            GUI_NS[0] = s.frameNs;
            GUI_NS[1] = s.meshNs;
            GUI_NS[2] = s.bodyNs;
            GUI_NS[3] = s.glowNs;
            GUI_NS[4] = s.stageNs;
            GUI_NS[5] = s.stepNs;
            GUI_NS[6] = s.dustDrawNs;
        } else {
            s.frameNs = GUI_NS[0];
            s.meshNs = GUI_NS[1];
            s.bodyNs = GUI_NS[2];
            s.glowNs = GUI_NS[3];
            s.stageNs = GUI_NS[4];
            s.stepNs = GUI_NS[5];
            s.dustDrawNs = GUI_NS[6];
        }
    }

    private static State state(TileReplicator te) {
        State s = STATES.get(te);
        if (s == null) {
            STATES.put(te, s = new State());
        }
        return s;
    }

    /** Идёт ли откат (машина без энергии): как у цвета среза. */
    static boolean rollback(TileReplicator te) {
        return te.getLookRollback() || te.getLookLight() == BlockReplicator.Light.ROLLBACK;
    }

    /**
     * Кожа при откате (f — доля стадии кожи, убывает) или погибший при распаде (f — остаток тела). Рисует в
     * координатах клона (как body); dead — в обмякшей позе, бледный скин и объём. Возвращает false, если рисовать
     * нечем (скин ещё не загружен) — тогда вызывающий рисует по-старому.
     * <p>
     * 5н-4: grow >= 0 — кожа РАСТЁТ (f прибывает), grow — цвет кромки по состоянию машины: тот же рельефный фронт, что
     * у отката, воксели появляются по одному под лучом (кромка цвета роста гаснет к хвосту), пыль не рождается;
     * частицы материи на места вокселей ведёт stageGrow.
     */
    static boolean drawBody(TileReplicator te, float f, boolean slim, CloneSkins.Skin skin, boolean dead, int grow) {
        return drawBody(te, f, slim, skin, dead, dead, grow);
    }

    /**
     * dead — разборка тела двумя волнами (5н-9): f — доля оставшегося от того, что было в начале; slump — обмякшая поза
     * и бледный скин погибшего (без неё — целый живой клон под корзиной).
     */
    static boolean drawBody(TileReplicator te, float f, boolean slim, CloneSkins.Skin skin, boolean dead, boolean slump, int grow) {
        if (skin == null) {
            return false;
        }
        long t0 = System.nanoTime();
        State s = state(te);
        Mesh m = shadow && !gui ? MESHES.get(skin.texture + (slim ? "#slim" : "") + (dead ? "#waves" : "")) : mesh(skin, slim, dead);
        long t1 = System.nanoTime();
        s.meshNs += t1 - t0;
        if (m == null || m.failed) { // сетка ещё считается в фоне или грузит списки: этот кадр — ровный срез
            s.frameNs += t1 - t0;
            return false;
        }
        int spawned0 = s.spawned;
        if (s.dead != dead || s.slump != slump || s.mesh != m) {
            s.dead = dead;
            s.slump = slump;
            s.mesh = m;
            s.prevF = s.edge = Float.NaN;
        }
        // скорость фронта (доля в секунду) по самой доле, сглаженно: окно свечения = путь фронта за GLOW_T
        long now = System.nanoTime();
        if (grow >= 0) {
            s.prevF = s.edge = Float.NaN; // откат после роста начнёт заново: без пыли за пройденное ростом
            s.rate = 0;
            if (!shadow) {
                s.grMesh = m;
            }
        } else if (!shadow && !Minecraft.getMinecraft().isGamePaused()) {
            if (!Float.isNaN(s.prevF)) {
                float dt = (now - s.prevNs) / 1e9F;
                if (dt > 1e-4F && dt < 0.5F) {
                    float r = Math.max(0, (s.prevF - f) / dt);
                    float k = Math.min(1, dt / 0.5F);
                    s.rate += (r - s.rate) * k;
                }
            }
            s.prevF = f;
            s.prevNs = now;
        }
        float edge = grow >= 0 ? f : Math.min(1, f + Math.min(0.05F, s.rate * GLOW_T));
        if (!shadow && grow < 0) {
            spawn(te, s, m, edge);
        }
        int kf = RevealMesh.key(f), ke = RevealMesh.key(edge);
        if (f >= 1) {
            kf = ke = RevealMesh.KEYS - 1;
        }
        if (grow >= 0) { // рост: кромка — последние напечатанные ключи (GROW_GLOW), ярче всего у самого фронта
            ke = kf;
            kf = Math.max(-1, ke - GROW_GLOW);
        }
        int shimmer = grow >= 0 ? grow : Shimmer.color(te.getWorld());
        Minecraft.getMinecraft().getTextureManager().bindTexture(slump ? PaleSkins.get(skin.texture) : skin.texture);
        float[] inner = new float[3];
        for (int i = 0; i < 3; i++) {
            inner[i] = (shimmer >> (16 - 8 * i) & 255) / 255F * 0.55F;
        }
        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        for (int p = 0; p < 6; p++) {
            RevealMesh r = m.parts[p];
            if (r == null) {
                continue;
            }
            GlStateManager.pushMatrix();
            if (slump) {
                CloneRenderer.slumpPart(p);
            }
            GlStateManager.enableTexture2D();
            GlStateManager.color(1, 1, 1, 1);
            RevealMesh.Kept[] kp = dead && m.kept != null ? m.kept[p] : null;
            if (kp != null) { // ключ на самом фронте — по одному вокселю (распад без питания идёт равномерно, не порциями)
                r.draw(SET_SKIN, 0, ke - 1);
                RevealMesh.drawKept(kp[SET_SKIN], ke, RevealMesh.FULL, -1, edge);
            } else {
                r.draw(SET_SKIN, 0, ke);
            }
            if (dead) { // тело внутри — цветом отката, затенение по сторонам (цветом: свет при отрисовке тела выключен)
                GlStateManager.disableTexture2D();
                float[] shade = {1F, 0.62F, 0.8F};
                int[] sets = {SET_IN_TOP, SET_IN_X, SET_IN_Z};
                for (int i = 0; i < 3; i++) {
                    GlStateManager.color(inner[0] * shade[i], inner[1] * shade[i], inner[2] * shade[i], 1);
                    if (kp != null) {
                        r.draw(sets[i], 0, ke - 1);
                        RevealMesh.drawKept(kp[sets[i]], ke, RevealMesh.POS, -1, edge);
                    } else {
                        r.draw(sets[i], 0, ke);
                    }
                }
                GlStateManager.enableTexture2D();
            }
            GlStateManager.popMatrix();
        }
        long tg = System.nanoTime();
        // фронт: воксели, которые фронт уже прошёл, светятся переливом на месте (сложением поверх своих граней)
        boolean byVoxel = dead && m.kept != null;
        if (byVoxel ? edge > f : ke > kf) {
            OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240, 240);
            GlStateManager.disableTexture2D();
            FieldOrder.glowOn(GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE);
            GlStateManager.depthMask(false);
            GlStateManager.depthFunc(GL11.GL_LEQUAL);
            float t = (now % 100_000_000_000L) / 1e9F;
            float flick = 0.85F + 0.15F * (float) Math.sin(t * 9);
            float g = 0.75F * flick; // одна яркость у всех тел, как у пыли
            float[] front = lighten(shimmer, 0.35F);
            // откат: только что пройденные — вполсилы, дальше — полностью; рост: у фронта полностью, хвост — вполсилы
            int mid = grow >= 0 ? ke - Math.max(1, (ke - kf) / 3) : kf + Math.max(1, (ke - kf) / 3);
            float g0 = grow >= 0 ? 0.4F : 0.5F, g1 = grow >= 0 ? 0.9F : 1;
            for (int p = 0; p < 6; p++) {
                RevealMesh r = m.parts[p];
                if (r == null) {
                    continue;
                }
                GlStateManager.pushMatrix();
                if (slump) {
                    CloneRenderer.slumpPart(p);
                }
                if (byVoxel) { // светятся ровно те воксели, что вот-вот оторвутся: порядок в (f, edge]
                    GlStateManager.color(front[0] * g, front[1] * g, front[2] * g, 1);
                    // по одному вокселю — только два крайних ключа окна; целые ключи между ними — списками (дешевле)
                    r.draw(SET_GLOW, kf + 1, ke - 1);
                    r.draw(SET_GLOW_IN, kf + 1, ke - 1);
                    for (int k = kf; k <= ke; k += Math.max(1, ke - kf)) {
                        RevealMesh.drawKept(m.kept[p][SET_GLOW], k, RevealMesh.POS, f, edge);
                        RevealMesh.drawKept(m.kept[p][SET_GLOW_IN], k, RevealMesh.POS, f, edge);
                    }
                    GlStateManager.popMatrix();
                    continue;
                }
                GlStateManager.color(front[0] * g * g0, front[1] * g * g0, front[2] * g * g0, 1);
                r.draw(SET_GLOW, kf + 1, mid);
                if (dead) {
                    r.draw(SET_GLOW_IN, kf + 1, mid);
                }
                GlStateManager.color(front[0] * g * g1, front[1] * g * g1, front[2] * g * g1, 1);
                r.draw(SET_GLOW, mid + 1, ke);
                if (dead) {
                    r.draw(SET_GLOW_IN, mid + 1, ke);
                }
                GlStateManager.popMatrix();
            }
            GlStateManager.depthMask(true);
            GlStateManager.disableBlend();
            GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
            GlStateManager.enableTexture2D();
            OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
        }
        GlStateManager.color(1, 1, 1, 1);
        if (!shadow) {
            s.lastDrawMs = System.currentTimeMillis();
        }
        long t2 = System.nanoTime();
        s.frameNs += t2 - t0;
        s.bodyNs += t2 - t1;
        s.glowNs += t2 - tg;
        s.frameSpawn += s.spawned - spawned0;
        if (RenderDebug.on()) {
            RenderDebug.state(te, "dissolve", (dead ? "decay" : grow >= 0 ? "skin growth" : "skin rollback") + " voxels: front " + (int) (f * 100) + "%, glow keys "
                    + (ke - kf) + ", rate " + String.format("%.4f/s", s.rate) + ", dust in air " + s.dust.size() + ", spawned " + s.spawned);
        }
        return true;
    }

    private static float[] lighten(int rgb, float k) {
        float[] c = new float[3];
        for (int i = 0; i < 3; i++) {
            float v = (rgb >> (16 - 8 * i) & 255) / 255F;
            c[i] = v + (1 - v) * k;
        }
        return c;
    }

    // =================================================================================================================
    // Пыль
    // =================================================================================================================

    private static final class Dust {
        float x, y, z, nx, ny, nz, sz, age, b0;
        float[] r = new float[6];
        boolean down, ret, inner, pale;
        /** 5н-2, пыль отката стадии: поле путей, клетка, следующая клетка (−1 — выбрать), место в пикселях клона, ускорение, ключ фронта. */
        Flow fl;
        int cell, next = -1, top;
        /** Оторвалась раньше своего слоя (откат идёт постепенно): её слой для неё уже свободен — фронт не выше этого ключа. */
        int topMax = Integer.MAX_VALUE;
        float px, py, pz, q = 1;
        /** Путь как в раскадровке (flyPath): точки через PSTEP секунд от места к излучателю; null — идёт по клеткам (flowStep). */
        float[] pts;
    }

    /** Поза погибшего по частям: матрица (по столбцам) из CloneRenderer.slump, считается один раз. */
    private static final Map<Integer, float[]> SLUMP = new HashMap<>();

    static float[] slumpMatrix(int part) {
        float[] m = SLUMP.get(part);
        if (m == null) {
            FloatBuffer fb = BufferUtils.createFloatBuffer(16);
            GlStateManager.pushMatrix();
            GlStateManager.loadIdentity();
            CloneRenderer.slumpPart(part);
            GlStateManager.getFloat(GL11.GL_MODELVIEW_MATRIX, fb);
            GlStateManager.popMatrix();
            m = new float[16];
            fb.get(m);
            SLUMP.put(part, m);
        }
        return m;
    }

    private static final Random RND = new Random();
    /** Низ уцелевшего тела (нижняя волна разборки) в модели машины — для преград пыли в этом вызове renderDust. */
    private static float hBot = -1e4F;

    /**
     * 5н-9: воксели застывшего тела (CloneRenderer.frozenBody) для пыли: cells — {x, y, z, nx, ny, nz, размер, порядок
     * снятия 0..1} в пикселях клона. Сетки граней у него свои — здесь только то, что нужно spawn.
     */
    static Object dustMesh(List<float[]> cells) {
        List<float[]> all = new ArrayList<>(cells);
        all.sort((a, b) -> Float.compare(b[7], a[7])); // fv = 1 − порядок, по возрастанию
        int n = all.size();
        Mesh m = new Mesh();
        m.fv = new float[n];
        m.x = new float[n];
        m.y = new float[n];
        m.z = new float[n];
        m.nx = new float[n];
        m.ny = new float[n];
        m.nz = new float[n];
        m.sz = new float[n];
        m.part = new int[n];
        m.inner = new boolean[n];
        m.tissue = true;
        for (int i = 0; i < n; i++) {
            float[] c = all.get(i);
            m.x[i] = c[0];
            m.y[i] = c[1];
            m.z[i] = c[2];
            m.nx[i] = c[3];
            m.ny[i] = c[4];
            m.nz[i] = c[5];
            m.sz[i] = c[6];
            m.fv[i] = 1 - c[7];
        }
        m.order = new int[0];
        m.keyStart = new int[RevealMesh.KEYS + 1];
        m.pixels = true;
        m.built = System.currentTimeMillis();
        return m;
    }

    /** 5н-9: пыль застывшего тела: волны прошли воксели с порядком до 1 − w (w — доля оставшегося от начального). */
    static void frozenDust(TileReplicator te, Object mesh, float w) {
        if (shadow || !(mesh instanceof Mesh) || !on()) {
            return;
        }
        State s = state(te);
        Mesh m = (Mesh) mesh;
        if (!s.dead || s.slump || s.mesh != m) {
            s.dead = true;
            s.slump = false;
            s.mesh = m;
            s.prevF = s.edge = Float.NaN;
        }
        int spawned0 = s.spawned;
        if (!Minecraft.getMinecraft().isGamePaused()) {
            spawn(te, s, m, w);
        }
        s.frameSpawn += s.spawned - spawned0;
        s.lastDrawMs = System.currentTimeMillis();
        if (te.isDestroying()) {
            dbgNatSkip = 40; // первые кадры после деструктора не в счёт: пакет сервера поправляет прогноз клиента скачком
        } else if (dbgNatSkip > 0) {
            dbgNatSkip--;
        } else if (!Minecraft.getMinecraft().isGamePaused()) { // для теста: ровно ли крошится тело без питания
            int n = s.spawned - spawned0;
            long nowNs = System.nanoTime();
            boolean stall = nowNs - dbgNatLastNs > 50_000_000L; // кадр после остановки игры (тест писал снимок 237 мс): за него накопилось — не рывок
            dbgNatLastNs = nowNs;
            dbgNatFrames++;
            dbgNatSum += n;
            if (stall) {
                dbgNatStall = Math.max(dbgNatStall, n);
            } else {
                dbgNatMax = Math.max(dbgNatMax, n);
            }
            if (n > 0) {
                dbgNatDustFrames++;
            }
        }
    }

    /** Естественный распад застывшего тела (без деструктора): кадров, из них с отрывом пыли, оторвалось всего и больше всего за кадр. */
    static int dbgNatFrames, dbgNatDustFrames, dbgNatSum, dbgNatMax, dbgNatSkip, dbgNatStall;
    private static long dbgNatLastNs;

    /** Края фронта прошли воксели с ключом в (edge, прежний край]: каждый отрывается пылью. */
    private static void spawn(TileReplicator te, State s, Mesh m, float edge) {
        float prev = s.edge;
        s.edge = edge;
        if (Float.isNaN(prev) || edge >= prev || prev - edge > 0.08F) {
            return; // первый кадр, фронт стоит или пошёл назад (энергия вернулась), скачок (загрузка) — без пыли
        }
        int hi = upper(m.fv, prev), lo = upper(m.fv, edge);
        float feet = CloneRenderer.feetPx(te, Minecraft.getMinecraft().getRenderPartialTicks());
        int made = 0;
        for (int i = lo; i < hi && made < MAX_SPAWN && s.dust.size() < MAX_DUST; i++) {
            if (m.inner[i] && !s.dead) {
                continue; // при откате кожи объёма нет: под кожей мышцы
            }
            Dust d = new Dust();
            float x = m.x[i], y = m.y[i], z = m.z[i], nx = m.nx[i], ny = m.ny[i], nz = m.nz[i];
            if (s.slump) {
                float[] a = slumpMatrix(m.part[i]);
                float tx = a[0] * x + a[4] * y + a[8] * z + a[12], ty = a[1] * x + a[5] * y + a[9] * z + a[13], tz = a[2] * x + a[6] * y + a[10] * z + a[14];
                float ux = a[0] * nx + a[4] * ny + a[8] * nz, uy = a[1] * nx + a[5] * ny + a[9] * nz, uz = a[2] * nx + a[6] * ny + a[10] * nz;
                x = tx;
                y = ty;
                z = tz - CloneRenderer.DEAD_SHIFT;
                nx = ux;
                ny = uy;
                nz = uz;
            }
            // клон повёрнут на 180° к лицу машины и уменьшен (CloneRenderer.render)
            d.x = CloneRenderer.CENTER_X - S * x;
            d.y = feet + S * y;
            d.z = CloneRenderer.CENTER_Z - S * z;
            d.nx = -nx;
            d.ny = ny;
            d.nz = -nz;
            d.sz = S * Math.min(m.sz[i], 0.5F); // один размер пыли разборки: внутренние воксели (1 px) крошатся так же мелко
            d.inner = m.inner[i] || m.tissue;
            d.pale = s.slump;
            for (int k = 0; k < 6; k++) {
                d.r[k] = RND.nextFloat();
            }
            d.down = d.r[5] < smooth((feet + 13 * S + 1.8F - d.y) / 3.6F);
            d.ret = d.r[2] < REFUND;
            d.b0 = 0.45F + 1.3F * d.r[4];
            s.dust.add(d);
            made++;
        }
        s.spawned += made;
    }

    /** Первый индекс с fv > v (fv по возрастанию). */
    private static int upper(float[] fv, float v) {
        int lo = 0, hi = fv.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (fv[mid] <= v) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }

    /**
     * Шаг и отрисовка пыли машины: в координатах модели машины (тот же кадр, что у CloneRenderer.render до его
     * переноса к ступням), после клона, до стекла. Без пыли — ничего не делает.
     */
    static void renderDust(TileReplicator te, float partialTicks) {
        State s = STATES.get(te);
        seedLateTe = null;
        seedLateS = null;
        if (shadow) {
            // проход теней шейдерпака идёт перед основным каждый кадр: не трогать часы пыли и итог кадра, иначе
            // основной проход шагает пыль только на промежуток между проходами и пыль почти не стареет (07.12)
            return;
        }
        if (s != null) {
            if (!s.grSeen) {
                s.seeds.clear(); // рост в этом кадре никто не вёл
                s.grEpoch++;
            }
            s.grSeen = false;
        }
        if (s == null || s.dust.isEmpty() && s.seeds.isEmpty()) {
            if (s != null) {
                // часы пыли идут и без пыли в воздухе (прогон 12.12: «2.70 s of 2.95 s» — первые кадры отката без пыли не считались)
                long n0 = System.nanoTime();
                if (s.dustNs != 0 && !Minecraft.getMinecraft().isGamePaused()) {
                    s.dustClock += Math.min(0.1F, (n0 - s.dustNs) / 1e9F);
                }
                s.dustNs = n0;
                frameDone(te, s);
            }
            return;
        }
        long t0 = System.nanoTime();
        long now = System.nanoTime();
        float dt = s.dustNs == 0 ? 0 : Math.min(0.1F, (now - s.dustNs) / 1e9F);
        s.dustNs = now;
        if (Minecraft.getMinecraft().isGamePaused()) {
            dt = 0;
        }
        s.dustClock += dt;
        float feet = CloneRenderer.feetPx(te, partialTicks);
        float[][] boxes = bodyBoxes(te, feet, s.slump);
        // 5н-9: разборка идёт двумя волнами к поясу — уцелевшее тело (преграда пыли) между нижним и верхним фронтом
        boolean dec = s.dead && te.isDecaying(); // после разборки состояние «dead» остаётся до следующего показа тела
        float wv = dec ? Math.max(0, Math.min(1, te.getDecayLeft(partialTicks) / Math.max(1e-6F, te.getDecayFrom()))) : 1;
        float hT = dec ? feet + S * (CloneRenderer.DW_Y + wv * CloneRenderer.DW_UP) : s.dead ? feet : 1e4F;
        hBot = dec ? feet + S * (CloneRenderer.DW_Y - wv * CloneRenderer.DW_DN) : -1e4F;
        int shimmer = Shimmer.color(te.getWorld());
        step(s, dt, feet, boxes, hT);
        long tStep = System.nanoTime();
        s.stepNs += tStep - t0;

        boolean seeds = !s.seeds.isEmpty();
        if (seeds || !s.dust.isEmpty()) {
            view(s);
        }
        if (seeds) { // 5н-4: частицы роста — плотные кубики, до пыли и ореолов
            // смешивание и цвет — здесь, как раньше (проекторы и всё, что рисуется следом, застают то же состояние)
            GlStateManager.disableBlend();
            GlStateManager.color(1, 1, 1, 1);
            // здесь частицы только считаются; рисует их drawSeedsLate — там, где отрисовщик машины уже выключил текстуру
            // для экранчика и ореола (17.12: своя пара «текстура выкл/вкл» стоила с шейдерпаком ~11 мкс на машину)
            if (seedsStep(s, dt, feet, now)) {
                seedLateTe = te;
                seedLateS = s;
                seedLateGpu = s.dust.isEmpty(); // замер видеокарты — там, где рисуется пыль; без пыли — у частиц
            }
        }
        // светящаяся пыль рисуется позже, в прозрачном проходе (renderDustGlow): в основном проходе шейдерпак клал облака
        // поверх пыли там, где за ней небо (видео Антона 13.12)
        s.glowBoxes = boxes;
        s.glowTop = hT;
        s.glowShimmer = shimmer;
        s.glowBot = hBot;
        s.glowPending = !s.dust.isEmpty();
        long tEnd = System.nanoTime();
        s.frameNs += tEnd - t0;
        s.dustDrawNs += tEnd - tStep;
        frameDone(te, s);
    }

    /** Частицы роста, посчитанные в renderDust этого вызова отрисовщика машины, ждут drawSeedsLate (участки SEED_CHUNKS). */
    private static TileReplicator seedLateTe;
    private static State seedLateS;
    private static int seedLateChunks, seedLateTotal;
    private static boolean seedLateGpu;

    /**
     * Плотные частицы роста этой машины — на экран. Зовёт отрисовщик машины в том же вызове, что и renderDust, когда
     * текстура, освещение и отсечение граней уже выключены и карта света стоит на 240 (перед экранчиком и ореолом колец):
     * то же состояние, в котором частицы рисовались раньше, но без своей пары переключений. Всё между прежним местом и
     * этим (проекторы, детали развёртывания) непрозрачно и пишет глубину — итог кадра тот же. Время идёт в замер
     * следующего кадра (как у renderDustGlow).
     */
    /**
     * Те же частицы — сразу, на прежнем месте (после клона), со своим состоянием OpenGL: для кадров, где дальше идёт
     * что-то без записи глубины (развёртывание). После этого drawSeedsLate в этом вызове отрисовщика ничего не рисует.
     */
    static void drawSeedsHere(TileReplicator te) {
        if (seedLateTe != te || te == null) {
            return;
        }
        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240, 240);
        GlStateManager.disableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableCull();
        drawSeedsLate(te);
        GlStateManager.enableCull();
        GlStateManager.enableLighting();
        GlStateManager.enableTexture2D();
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
    }

    static void drawSeedsLate(TileReplicator te) {
        if (seedLateTe != te || te == null) {
            return;
        }
        State s = seedLateS;
        seedLateTe = null;
        seedLateS = null;
        long t0 = System.nanoTime();
        boolean gpu = seedLateGpu;
        if (gpu) {
            gpuBegin();
        }
        GlStateManager.disableBlend();
        GlStateManager.color(1, 1, 1, 1);
        int chunks = seedLateChunks, total = seedLateTotal;
        if (!seedOwn(chunks, total)) {
            Tessellator tess = Tessellator.getInstance();
            BufferBuilder buf = tess.getBuffer();
            buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
            int[] all = new int[total];
            for (int c = 0, at = 0; c < chunks; c++) {
                System.arraycopy(SEED_CHUNKS[c].q, 0, all, at, SEED_CHUNKS[c].n);
                at += SEED_CHUNKS[c].n;
            }
            put(buf, all);
            tess.draw();
        }
        RenderDebug.drew();
        if (gpu) {
            gpuEnd();
        }
        long d = System.nanoTime() - t0;
        s.frameNs += d;
        s.dustDrawNs += d;
    }

    /**
     * Светящаяся пыль этого кадра — в прозрачном проходе отрисовщика машины (после стекла, как лучи проекторов): положения
     * уже посчитаны в renderDust. Время идёт в замер следующего кадра.
     */
    static void renderDustGlow(TileReplicator te) {
        State s = STATES.get(te);
        if (s == null || !s.glowPending) {
            return;
        }
        s.glowPending = false;
        if (s.dust.isEmpty()) {
            return;
        }
        long t0 = System.nanoTime();
        float[][] boxes = s.glowBoxes;
        float hT = s.glowTop;
        int shimmer = s.glowShimmer;
        hBot = s.glowBot; // низ уцелевшего тела этой машины (общее поле: в проходе 0 его могла сменить другая машина)
        gpuBegin();
        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240, 240);
        GlStateManager.disableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableCull();
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        // Без шейдерпака крошка светится и частично закрывает то, что за ней (цвет + фон × (1 − покрытие)): яркость кадра
        // ограничена, и чистым сложением на светлом фоне (день) цвет отката терялся — красная фаза давала бледно-розовый,
        // фиолетовая — белый (Антон 15–16.12, прогон 41). Кадр шейдерпака держит яркость выше белого, сложение там цвет
        // не обрезает и даёт ореол; с покрытием пыль в нём гасла (прогон 43) — там всё как было (вид принят, прогон 26).
        boolean pack = RenderReplicator.shaderPackInUse();
        float coverK = pack ? 0 : DUST_COVER;
        FieldOrder.glowOn(GlStateManager.SourceFactor.ONE, pack ? GlStateManager.DestFactor.ONE : GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.depthMask(false);
        boolean own = !dustOwnBad && OwnQuads.on();
        if (own) {
            OwnQuads.begin();
        } else {
            buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
        }
        qOwn = own;
        float[] hot = mixWhite(shimmer, 0.4F), lsh = mixWhite(shimmer, 0.15F);
        float[] o = new float[3];
        try {
            for (Dust d : s.dust) {
                float a = d.age;
                float fade, flare = 0;
                if (d.ret) {
                    fade = 1 - smooth((a - (LIFE - 0.3F)) / 0.3F);
                } else {
                    fade = 1 - smooth((a - d.b0) / 0.3F);
                    float q = (a - d.b0) / 0.1F;
                    flare = (float) Math.exp(-q * q);
                }
                float k = smooth(a / 0.5F);
                float gain = (d.inner ? 0.45F : 0.75F) * (0.3F + 0.7F * fade) * (1 + 1.4F * flare); // как в раскадровке, у всех тел: кожа 0,75, ткань под кожей 0,45 (такая крошка идёт одной гранью — дешевле)
                float cr = (hot[0] + (lsh[0] - hot[0]) * k) * gain, cg = (hot[1] + (lsh[1] - hot[1]) * k) * gain,
                        cb = (hot[2] + (lsh[2] - hot[2]) * k) * gain;
                int kids = a > 0.2F ? 4 : 1;
                if (pack) { // как в раскадровке: каждый канал не больше 1
                    cr = Math.min(1, cr);
                    cg = Math.min(1, cg);
                    cb = Math.min(1, cb);
                } else { // вспышка выгорания (яркость до 1,8) светлеет в свой оттенок: обрезка по каналам уводила её в белёсый
                    float top = Math.max(cr, Math.max(cg, cb));
                    if (top > 1) {
                        cr /= top;
                        cg /= top;
                        cb /= top;
                    }
                }
                // покрытие одного слоя; крошка — два слоя (куб: передняя и задняя грань; плоская — то же одной гранью)
                float cover = coverK * Math.min(1, gain), both = 2 - cover;
                float cr2 = cr * both, cg2 = cg * both, cb2 = cb * both;
                int a1 = pack ? 255 : dustAlpha(cover), a2 = pack ? 255 : dustAlpha(1 - (1 - cover) * (1 - cover));
                for (int ch = 0; ch < kids; ch++) {
                    float w = crumb(d, ch, a, boxes, hT, o);
                    float size = d.sz * (kids > 1 ? 0.55F : 1) * (float) Math.pow(Math.max(0, fade), 0.7) * w;
                    if (size < 0.02F) {
                        continue;
                    }
                    if (kids == 1) {
                        qAlpha = a1;
                        cubeColor(buf, o[0], o[1], o[2], size / 2, cr, cg, cb);
                    } else if (cr2 <= 1 && cg2 <= 1 && cb2 <= 1) {
                        qAlpha = a2;
                        flat(buf, o[0], o[1], o[2], size / 2, cr2, cg2, cb2, s.camR, s.camU);
                    } else { // яркая: два слоя не уместить в один цвет — две грани
                        qAlpha = a1;
                        flat(buf, o[0], o[1], o[2], size / 2, cr, cg, cb, s.camR, s.camU);
                        flat(buf, o[0], o[1], o[2], size / 2, cr, cg, cb, s.camR, s.camU);
                    }
                }
            }
            qAlpha = 255;
            qFlush(buf);
        } finally {
            qOwn = false;
            qAlpha = 255;
        }
        if (own) {
            if (OwnQuads.draw()) {
                dbgDustOwn++;
            } else { // свой буфер не вышел: эти же грани — буфером игры, дальше всегда им
                dustOwnBad = true;
                RenderDebug.must(te, "dissolve dust: its own buffer on the video card failed, the game's vertex builder as before from now on");
                buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
                OwnQuads.toGame(buf);
                tess.draw();
                dbgDustGame++;
            }
        } else {
            tess.draw();
            dbgDustGame++;
        }
        RenderDebug.drew();
        GlStateManager.depthMask(true);
        FieldOrder.glowOff(); // в точке линзы смешивание, текстуру и освещение держит FieldOrder: один раз на все машины
        GlStateManager.enableCull();
        FieldOrder.lightingOn();
        FieldOrder.textureOn();
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
        gpuEnd();
        long d = System.nanoTime() - t0;
        s.frameNs += d;
        s.dustDrawNs += d;
    }

    private static final FloatBuffer VIEW_FB = BufferUtils.createFloatBuffer(16);
    private static final float[] VIEW_M = new float[16];

    /**
     * Камера в координатах модели машины — из текущей матрицы вида (какие три грани кубика частицы рисовать). Матрицу
     * читает раз в 15 кадров: чтение из OpenGL может ждать видеокарту, а камера за это время грани не сменит.
     */
    private static void view(State s) {
        if (s.camAge++ % 15 != 0) {
            return;
        }
        VIEW_FB.clear();
        GlStateManager.getFloat(GL11.GL_MODELVIEW_MATRIX, VIEW_FB);
        VIEW_FB.get(VIEW_M);
        float[] m = VIEW_M;
        float s2 = Math.max(1e-9F, m[0] * m[0] + m[1] * m[1] + m[2] * m[2]);
        for (int j = 0; j < 3; j++) {
            s.cam[j] = -(m[j * 4] * m[12] + m[j * 4 + 1] * m[13] + m[j * 4 + 2] * m[14]) / s2;
        }
        float sc = (float) Math.sqrt(s2);
        for (int j = 0; j < 3; j++) {
            s.camR[j] = m[j * 4] / sc;
            s.camU[j] = m[j * 4 + 1] / sc;
        }
    }

    /**
     * Итог кадра распада для /mrtest: худший и средний (с 5н-1+ — вместе с порциями загрузки списков сеток). Худший и
     * каждый кадр дольше SLOW_FRAME_NS — с раскладкой по частям: журнал должен называть виновника сам.
     */
    /** Кадры ближайших ms миллисекунд — отдельным счётом, не в пределе теста (перезагрузка шейдеров, как после F3+T). */
    static void quiet(long ms) {
        reloadUntilNs = Math.max(reloadUntilNs, System.nanoTime() + ms * 1_000_000L);
    }

    private static void frameDone(TileReplicator te, State s) {
        if (reloadMark && !shadow) {
            reloadMark = false;
            reloadUntilNs = System.nanoTime() + 3_000_000_000L;
        }
        if (s.frameNs > 0 && !shadow && System.nanoTime() < reloadUntilNs) {
            if (s.frameNs > dbgReloadWorstNs) {
                dbgReloadWorstNs = s.frameNs;
                RenderDebug.event(te, String.format("dissolve frame right after resource reload: %.2f ms (mesh %.2f, list slice %.2f), not counted in the limit",
                        s.frameNs / 1e6, s.meshNs / 1e6, fListsNs / 1e6));
            }
            dbgSumNs += s.frameNs;
            dbgFrames++;
        } else if (s.frameNs > 0 && !shadow) {
            boolean worst = s.frameNs > dbgWorstNs;
            if (worst || s.frameNs > SLOW_FRAME_NS) {
                String what = String.format("%.2f ms = mesh %.2f (skin image read %.2f, job submit %.2f, list slice %.2f) + body %.2f (front glow %.2f) + stage particles %.2f + dust step "
                                + "%.2f + dust draw %.2f; dust in air %d, matter particles in air %d, born this frame %d, %s", s.frameNs / 1e6, s.meshNs / 1e6,
                        fPixelsNs / 1e6, fSubmitNs / 1e6, fListsNs / 1e6, s.bodyNs / 1e6, s.glowNs / 1e6, s.stageNs / 1e6, s.stepNs / 1e6, s.dustDrawNs / 1e6, s.dust.size(),
                        s.seeds.size(), s.frameSpawn, s.dead ? "decay" : "skin");
                if (worst) {
                    dbgWorstWhat = what;
                }
                if (s.frameNs > SLOW_FRAME_NS) {
                    RenderDebug.event(te, "slow dissolve frame: " + what);
                }
            }
            dbgWorstNs = Math.max(dbgWorstNs, s.frameNs);
            dbgSumNs += s.frameNs;
            dbgFrames++;
            dbgSpanWorstNs = Math.max(dbgSpanWorstNs, s.frameNs);
            dbgStageSumNs += s.stageNs;
            dbgDrawSumNs += s.dustDrawNs;
            dbgBodySumNs += s.bodyNs;
            dbgMeshSumNs += s.meshNs;
            dbgStepSumNs += s.stepNs;
            dbgSeedPeak = Math.max(dbgSeedPeak, s.seeds.size());
        }
        if (!shadow) {
            s.frameNs = s.meshNs = s.bodyNs = s.glowNs = s.stageNs = s.stepNs = s.dustDrawNs = 0;
            s.frameSpawn = 0;
            fPixelsNs = fListsNs = fSubmitNs = 0;
        }
    }

    /** Для /mrtest: пыли в воздухе, всего оторвалось вокселей, когда последний раз рисовалось тело вокселями (мс, 0 — никогда). */
    static int debugDust(TileReplicator te) {
        State s = STATES.get(te);
        return s == null ? 0 : s.dust.size();
    }

    static int debugSpawned(TileReplicator te) {
        State s = STATES.get(te);
        return s == null ? 0 : s.spawned;
    }

    static long debugLastDraw(TileReplicator te) {
        State s = STATES.get(te);
        return s == null ? 0 : s.lastDrawMs;
    }

    /** Для /mrtest: часы пыли, с. */
    static double debugDustClock(TileReplicator te) {
        State s = STATES.get(te);
        return s == null ? 0 : s.dustClock;
    }

    /** Для /mrtest: сумма возрастов пыли в воздухе (на паузе игры не меняется). */
    static double debugAgeSum(TileReplicator te) {
        State s = STATES.get(te);
        double a = 0;
        if (s != null) {
            for (Dust d : s.dust) {
                a += d.age;
            }
        }
        return a;
    }

    private static float[] mixWhite(int rgb, float k) {
        return lighten(rgb, k);
    }

    /**
     * Коробки тела в модели машины: x0, y0, z0, x1, y1, z1 (с запасом считает pushOut). У погибшего — коробка вокруг
     * каждой части в обмякшей позе (наклонённая часть целиком внутри своей коробки).
     */
    private static float[][] bodyBoxes(TileReplicator te, float feet, boolean dead) {
        float[][] src = CloneRenderer.MUSCLE_BOXES;
        float[][] out = new float[src.length][];
        for (int i = 0; i < src.length; i++) {
            float[] b = src[i];
            float[] a = dead ? slumpMatrix(i) : null;
            float x0 = 1e9F, y0 = 1e9F, z0 = 1e9F, x1 = -1e9F, y1 = -1e9F, z1 = -1e9F;
            for (int c = 0; c < 8; c++) {
                float x = (c & 1) == 0 ? b[0] : b[3], y = (c & 2) == 0 ? b[1] : b[4], z = (c & 4) == 0 ? b[2] : b[5];
                if (a != null) {
                    float tx = a[0] * x + a[4] * y + a[8] * z + a[12], ty = a[1] * x + a[5] * y + a[9] * z + a[13];
                    float tz = a[2] * x + a[6] * y + a[10] * z + a[14] - CloneRenderer.DEAD_SHIFT;
                    x = tx;
                    y = ty;
                    z = tz;
                }
                float mx = CloneRenderer.CENTER_X - S * x, my = feet + S * y, mz = CloneRenderer.CENTER_Z - S * z;
                x0 = Math.min(x0, mx);
                y0 = Math.min(y0, my);
                z0 = Math.min(z0, mz);
                x1 = Math.max(x1, mx);
                y1 = Math.max(y1, my);
                z1 = Math.max(z1, mz);
            }
            out[i] = new float[]{x0, y0, z0, x1, y1, z1};
        }
        return out;
    }

    /** Движение частиц на dt секунд (шагами SUB_DT); догоревшие — прочь. */
    private static void step(State s, float dt, float feet, float[][] boxes, float hT) {
        float[] v = new float[3];
        float[] o = new float[3];
        for (int i = s.dust.size() - 1; i >= 0; i--) {
            Dust d = s.dust.get(i);
            float left = dt;
            if (d.fl != null) { // 5н-2: по полю путей к излучателю, в обход напечатанного
                d.top = d.fl.st == s.stStage ? Math.min(s.stTop, d.topMax) : -1;
                if (d.pts != null) { // путь раскадровки: место — по возрасту
                    d.age += left;
                    left = 0;
                    float[] p = d.pts;
                    int n = p.length / 3;
                    float f = Math.min(n - 1, d.age / PSTEP);
                    int j = Math.min(n - 1, (int) f), b = j * 3, b2 = Math.min(n - 1, j + 1) * 3;
                    float t = f - j;
                    float x = p[b] + (p[b2] - p[b]) * t, y = p[b + 1] + (p[b2 + 1] - p[b + 1]) * t, z = p[b + 2] + (p[b2 + 2] - p[b + 2]) * t;
                    if (!d.fl.open(x, y, z, d.top)) { // отрезок срезал угол — в ближнюю точку пути
                        int q = t < 0.5F ? b : b2;
                        x = p[q];
                        y = p[q + 1];
                        z = p[q + 2];
                    }
                    if (!d.fl.open(x, y, z, d.top)) { // путь закрылся (питание вернулось, слой снова растёт): догорает на месте
                        d.ret = false;
                        d.b0 = Math.min(d.b0, d.age);
                    } else {
                        d.px = x;
                        d.py = y;
                        d.pz = z;
                        if (f >= n - 1) { // у излучателя: возвращённая гаснет, остальные догорают
                            if (d.ret) {
                                d.age = Math.max(d.age, LIFE - 0.3F);
                            } else {
                                d.b0 = Math.min(d.b0, d.age);
                            }
                        }
                    }
                }
                while (left > 1e-6F) {
                    float h = Math.min(SUB_DT, left);
                    left -= h;
                    flowStep(d, h);
                    d.age += h;
                }
                d.x = CloneRenderer.CENTER_X - S * d.px;
                d.y = feet + S * d.py;
                d.z = CloneRenderer.CENTER_Z - S * d.pz;
                if (d.age >= LIFE || !d.ret && d.age > d.b0 + 0.3F) {
                    s.dust.remove(i);
                }
                continue;
            }
            while (left > 1e-6F) {
                float h = Math.min(SUB_DT, left);
                left -= h;
                float a = d.age + h / 2;
                vel(d, a, feet, hT, v);
                d.x = clamp(d.x + v[0] * h, CH_X0, CH_X1);
                d.y = clamp(d.y + v[1] * h, CH_Y0 - 0.2F, CH_Y1 + 0.5F);
                d.z = clamp(d.z + v[2] * h, CH_Z0, CH_Z1);
                o[0] = d.x;
                o[1] = d.y;
                o[2] = d.z;
                pushOut(o, boxes, hT, MARG * smooth((a + h / 2) / 0.3F));
                d.x = o[0];
                d.y = o[1];
                d.z = o[2];
                d.age += h;
            }
            if (d.age >= LIFE || !d.ret && d.age > d.b0 + 0.3F) {
                s.dust.remove(i);
            }
        }
    }

    /** Поле скоростей варианта Б (раскадровка, vel): отрыв по нормали, верх — к потолку, низ — к кольцу пола. */
    private static void vel(Dust d, float a, float feet, float hT, float[] v) {
        float r0 = d.r[0];
        float push = 2.25F * (float) Math.exp(-5 * a);
        v[0] = d.nx * push;
        v[1] = d.ny * push;
        v[2] = d.nz * push;
        float dx = d.x - 8, dz = d.z - 8;
        if (d.down) {
            float rad = Math.max(1e-3F, (float) Math.sqrt(dx * dx + dz * dz)), k = smooth((feet + 3.2F - d.y) / 2.6F);
            v[1] -= (1.6F + 0.6F * r0) + 3.6F * a;
            float rad2 = (1 - k) * 0.9F + (RING_R - rad) * 2.4F * k;
            v[0] += dx / rad * rad2 - dz * 1.1F;
            v[2] += dz / rad * rad2 + dx * 1.1F;
        } else {
            v[1] += (2 + 0.6F * r0) + 4.8F * a;
            float top = Math.min(feet + 32 * S, hT), pull = 1.8F * smooth((d.y - top + 0.5F) / 2.5F);
            v[0] += -dx * pull - dz * 1.1F;
            v[2] += -dz * pull + dx * 1.1F;
        }
    }

    /** Крошка ch частицы (с 0,2 с воксель распадается на 4): положение в o; вернёт ослабление у стенок 0..1. */
    private static float crumb(Dust d, int ch, float a, float[][] boxes, float hT, float[] o) {
        o[0] = d.x;
        o[1] = d.y;
        o[2] = d.z;
        if (ch > 0 || a > 0.2F) {
            float k = a - 0.2F, ang = d.r[5] * 6.283F + ch * 1.571F;
            if (k > 0 && d.fl != null) { // крошка — не дальше препятствия: занято — остаётся у частицы
                float ex = (float) Math.cos(ang) * 0.3F * k, ez = (float) Math.sin(ang) * 0.3F * k, ey = (ch - 1.5F) * 0.15F * k;
                if (d.fl.open(d.px - ex / S, d.py + ey / S, d.pz - ez / S, d.top)) {
                    o[0] += ex;
                    o[1] += ey;
                    o[2] += ez;
                }
            } else if (k > 0) {
                o[0] += (float) Math.cos(ang) * 0.55F * k;
                o[2] += (float) Math.sin(ang) * 0.55F * k;
                o[1] += (ch - 1.5F) * 0.25F * k;
                pushOut(o, boxes, hT, MARG * smooth(a / 0.3F));
            }
        }
        float w = Math.min(1, Math.min(Math.min((o[0] - CH_X0) / 1.2F, (CH_X1 - o[0]) / 1.2F), Math.min((o[2] - CH_Z0) / 1.2F, (CH_Z1 - o[2]) / 1.2F)));
        w = Math.min(w, Math.min((CH_Y1 - o[1]) / 1.6F, (o[1] - CH_Y0 + 0.2F) / 1.1F));
        return Math.max(0, w);
    }

    /** Коробка тела, в которой точка (с запасом m; у погибшего тело только ниже hT), или null. */
    private static float[] inBody(float[][] boxes, float x, float y, float z, float hT, float m) {
        for (float[] b : boxes) {
            float y1 = Math.min(b[4], hT), y0 = Math.max(b[1], hBot);
            if (y1 <= y0) {
                continue;
            }
            if (x > b[0] - m && x < b[3] + m && y > y0 - m && y < y1 + m && z > b[2] - m && z < b[5] + m) {
                return b;
            }
        }
        return null;
    }

    /** Вытолкнуть к ближайшей грани, откуда не попадёшь в соседнюю коробку (щели рука — туловище, нога — нога). */
    private static void pushOut(float[] o, float[][] boxes, float hT, float m) {
        for (int it = 0; it < 4; it++) {
            float[] b = inBody(boxes, o[0], o[1], o[2], hT, m);
            if (b == null) {
                return;
            }
            float y1 = Math.min(b[4], hT);
            float[][] c = {{o[0] - (b[0] - m), 0, b[0] - m}, {(b[3] + m) - o[0], 0, b[3] + m}, {o[1] - (b[1] - m), 1, b[1] - m},
                    {(y1 + m) - o[1], 1, y1 + m}, {o[2] - (b[2] - m), 2, b[2] - m}, {(b[5] + m) - o[2], 2, b[5] + m}};
            Arrays.sort(c, (p, q) -> Float.compare(p[0], q[0]));
            boolean done = false;
            for (float[] e : c) {
                float[] q = {o[0], o[1], o[2]};
                q[(int) e[1]] = e[2];
                if (inBody(boxes, q[0], q[1], q[2], hT, m * 0.99F) == null) {
                    o[(int) e[1]] = e[2];
                    done = true;
                    break;
                }
            }
            if (!done) {
                o[(int) c[0][1]] = c[0][2];
            }
        }
    }

    private static void cubeColor(BufferBuilder buf, float x, float y, float z, float h, float r, float g, float b) {
        // вспышка выгорания поднимает яркость до 1,8: BufferBuilder.color обрезает число до байта, и цвет «переворачивался»
        // в зелёный (Антон 12.12). Как в раскадровке — каждый канал не больше 1.
        r = Math.min(1, r);
        g = Math.min(1, g);
        b = Math.min(1, b);
        float x0 = x - h, x1 = x + h, y0 = y - h, y1 = y + h, z0 = z - h, z1 = z + h;
        quad(buf, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1, r, g, b);
        quad(buf, x1, y0, z0, x0, y0, z0, x0, y1, z0, x1, y1, z0, r, g, b);
        quad(buf, x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0, r, g, b);
        quad(buf, x1, y0, z1, x1, y0, z0, x1, y1, z0, x1, y1, z1, r, g, b);
        quad(buf, x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0, r, g, b);
        quad(buf, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1, r, g, b);
    }

    /**
     * Грани частиц пишутся в буфер пачкой (addVertexData), а не по вершине: замер 12.12 — 0,13 мкс процессора на грань
     * при записи по вершине, время кадра росло прямо с числом граней. Вершина — 4 числа: x, y, z, цвет.
     */
    private static final float[] FLAT_SHADE = {1F, 0.8F, 0.9F, 0.85F};
    private static final int[] QV = new int[16 * 64];
    private static int qn;
    private static boolean qSlow;
    private static final boolean LE = java.nio.ByteOrder.nativeOrder() == java.nio.ByteOrder.LITTLE_ENDIAN;

    /**
     * Непрозрачность следующих граней, 0..255. Нужна только пыли распада (покрытие фона); остальные свечения идут
     * сложением и на неё не смотрят — у них всегда 255.
     */
    private static int qAlpha = 255;
    /** Доля фона, которую закрывает один слой крошки полной яркости (0 — чистое сложение, 1 — непрозрачный цвет). */
    private static final float DUST_COVER = 0.6F;

    /** Покрытие 0..1 → байт; не ниже 0,12: в обычной отрисовке включена проверка прозрачности с порогом 0,1. */
    private static int dustAlpha(float cover) {
        return (int) (Math.min(1, Math.max(0.12F, cover)) * 255);
    }

    private static int rgb(float r, float g, float b) {
        int ir = (int) (Math.min(1, Math.max(0, r)) * 255), ig = (int) (Math.min(1, Math.max(0, g)) * 255), ib = (int) (Math.min(1, Math.max(0, b)) * 255);
        return LE ? qAlpha << 24 | ib << 16 | ig << 8 | ir : ir << 24 | ig << 16 | ib << 8 | qAlpha;
    }

    private static void quad(BufferBuilder buf, float ax, float ay, float az, float bx, float by, float bz, float cx, float cy,
                             float cz, float dx, float dy, float dz, float r, float g, float b) {
        if (qn + 16 > QV.length) {
            qFlush(buf);
        }
        int c = rgb(r, g, b), n = qn;
        int[] q = QV;
        q[n] = Float.floatToRawIntBits(ax);
        q[n + 1] = Float.floatToRawIntBits(ay);
        q[n + 2] = Float.floatToRawIntBits(az);
        q[n + 3] = c;
        q[n + 4] = Float.floatToRawIntBits(bx);
        q[n + 5] = Float.floatToRawIntBits(by);
        q[n + 6] = Float.floatToRawIntBits(bz);
        q[n + 7] = c;
        q[n + 8] = Float.floatToRawIntBits(cx);
        q[n + 9] = Float.floatToRawIntBits(cy);
        q[n + 10] = Float.floatToRawIntBits(cz);
        q[n + 11] = c;
        q[n + 12] = Float.floatToRawIntBits(dx);
        q[n + 13] = Float.floatToRawIntBits(dy);
        q[n + 14] = Float.floatToRawIntBits(dz);
        q[n + 15] = c;
        qn = n + 16;
        dbgQuads++;
    }

    /**
     * 5н-Т (17.12): грани светящейся пыли копятся в запасе OwnQuads и уходят своим буфером видеокарты одним вызовом
     * (числа те же, что шли в буфер игры; с шейдерпаком буфер игры стоил копии Actinium и его обхода каждой вершины).
     * Стоит только на время сборки граней в renderDustGlow.
     */
    private static boolean qOwn;
    private static boolean dustOwnBad;
    /** /mrtest load: кадров машин, где светящаяся пыль ушла своим буфером / буфером игры. */
    static int dbgDustOwn, dbgDustGame;

    static String dustOwnStatus() {
        return dustOwnBad ? "own buffer is OFF after a failure, the game's vertex builder as before" : "own buffer ok";
    }

    /** Накопленные грани — в буфер отрисовки (перед каждым tess.draw()) или, при qOwn, в запас своего буфера. */
    private static void qFlush(BufferBuilder buf) {
        if (qn == 0) {
            return;
        }
        if (qOwn) {
            OwnQuads.add(QV, qn);
            qn = 0;
            return;
        }
        put(buf, qn == QV.length ? QV : Arrays.copyOf(QV, qn));
        qn = 0;
    }

    /** Готовые вершины (место 3 числа и цвет одним числом, массив ровно по длине данных) — в буфер отрисовки. */
    private static void put(BufferBuilder buf, int[] v) {
        if (buf.getVertexFormat().getIntegerSize() == 4) {
            buf.addVertexData(v);
        } else { // формат вершины расширен (шейдеры): пачкой нельзя — по вершине, как раньше
            if (!qSlow) {
                qSlow = true;
                RenderDebug.always(null, "dissolve particles: vertex format is " + buf.getVertexFormat().getIntegerSize() + " ints per vertex, writing vertex by vertex");
            }
            for (int i = 0; i < v.length; i += 4) {
                int c = v[i + 3];
                buf.pos(Float.intBitsToFloat(v[i]), Float.intBitsToFloat(v[i + 1]), Float.intBitsToFloat(v[i + 2]))
                        .color(LE ? c & 255 : c >>> 24, LE ? c >> 8 & 255 : c >> 16 & 255, LE ? c >> 16 & 255 : c >> 8 & 255, LE ? c >>> 24 : c & 255).endVertex();
            }
        }
    }

    /**
     * Мелкая частица (крошка) одной гранью к камере вместо куба: на экране это несколько пикселей, разницы не видно, а
     * граней втрое-вшестеро меньше. Квадрат чуть шире куба — как его силуэт. R, U — оси экрана в модели машины.
     */
    private static void flat(BufferBuilder buf, float x, float y, float z, float h, float r, float g, float b, float[] R, float[] U) {
        float k = h * 1.15F, rx = R[0] * k, ry = R[1] * k, rz = R[2] * k, ux = U[0] * k, uy = U[1] * k, uz = U[2] * k;
        quad(buf, x - rx - ux, y - ry - uy, z - rz - uz, x + rx - ux, y + ry - uy, z + rz - uz, x + rx + ux, y + ry + uy, z + rz + uz,
                x - rx + ux, y - ry + uy, z - rz + uz, r, g, b);
    }

    // =================================================================================================================
    // 5н-2. Пыль отката стадий 0–4 (нервы, сосуды, органы, скелет, мышцы)
    // =================================================================================================================

    /**
     * Сетка путей: клетки 1/4 пикселя клона (как воксели печати и сетка дерева печати CloneRenderer.TREE) на всю камеру.
     * Правила частиц — PLAN 5н-14 (Антон 11.12): препятствие — каждый напечатанный воксель (нижние стадии — всегда, свой
     * слой — пока не снят), путь — по полю расстояний от излучателей (обход в ширину по свободным клеткам), частица
     * идёт от клетки к клетке и угол занятой клетки не срезает; нет пути — не летит.
     */
    private static final int FN_X = 72, FN_Y = 144, FN_Z = 72, FN = FN_X * FN_Y * FN_Z;
    private static final float F_X0 = -9F, F_Y0 = -2.5F, F_Z0 = -9F;
    static final float CELL = 0.25F;
    /** Сдвиг сетки дерева печати в сетке путей, клетки. */
    private static final int T_OX = Math.round((CloneRenderer.TREE_X0 - F_X0) * 4), T_OY = Math.round((CloneRenderer.TREE_Y0 - F_Y0) * 4),
            T_OZ = Math.round((CloneRenderer.TREE_Z0 - F_Z0) * 4);
    private static final char FAR = 0xFFFF;
    /** Ступни над началом модели машины без покачивания, пиксели машины (CloneRenderer.FEET). */
    private static final float FEET_PX = 3.5F;
    private static final int[] F_OFF = {1, -1, FN_X, -FN_X, FN_X * FN_Z, -FN_X * FN_Z};

    /** Поле путей слоя стадии st. После расчёта не меняется. */
    static final class Flow {
        final int st;
        /** Стоит всегда: напечатанное нижними стадиями и всё вне камеры. */
        final boolean[] wall = new boolean[FN];
        /** Воксель своего слоя: ключ + 1 (0 — нет); занят, пока ключ не выше фронта. */
        final char[] own = new char[FN];
        /** Шагов до излучателя потолка и до кольца пола (FAR — пути нет). */
        final char[] dTop = new char[FN], dBot = new char[FN];
        /**
         * Для полёта как в раскадровке (flyPath): шагов до слоя над макушкой клона (у раскадровки цель верхнего поля —
         * весь слой над телом, а не ядро излучателя: уклон поля вдоль тела вертикальный, и вихрь частицы виден; с целью
         * в ядре частицы шли к оси прямыми диагоналями — Антон 12.12: «траектория как будто не изменилась»).
         */
        final char[] gTop = new char[FN];
        /** Клетки своего слоя по ключам. */
        final int[][] byKey = new int[RevealMesh.KEYS][];
        /**
         * 5н-4: клетка слоя без пути (закрыта тканью своего слоя, которая печатается раньше) → ближайшая клетка слоя с
         * путём: частица роста долетает до поверхности ткани и там пропадает (PLAN 5н-14).
         */
        final Map<Integer, Integer> via = new HashMap<>();
        int cells, lower, noPath;
        long cpuNs;

        Flow(int st) {
            this.st = st;
        }

        /** Свободна ли клетка при фронте top. */
        boolean free(int c, int top) {
            return !wall[c] && (own[c] == 0 || own[c] - 1 > top);
        }

        /** Свободно ли место (пиксели клона) при фронте top. */
        boolean open(float x, float y, float z, int top) {
            int i = (int) Math.floor((x - F_X0) * 4), j = (int) Math.floor((y - F_Y0) * 4), k = (int) Math.floor((z - F_Z0) * 4);
            return i > 0 && j > 0 && k > 0 && i < FN_X - 1 && j < FN_Y - 1 && k < FN_Z - 1 && free((j * FN_Z + k) * FN_X + i, top);
        }
    }

    /** Для /mrtest: сколько полей путей посчитано. */
    static int dbgFlows;

    /**
     * Поля путей по стадиям (17.12, прогон 51: «dust flows built 2771»). Раньше хранилось одно поле — последней спрошенной
     * стадии: у машин на разных стадиях каждая вытесняла поле соседки, поля пересчитывались в фоне по 18 раз в секунду, а
     * частицы роста вылетали только у тех машин, чья стадия сейчас в запасе (сверено прогоном 53). Теперь поле своё у
     * каждой стадии; поле, которое не спрашивали FLOW_KEEP_NS, отпускается (7 МБ на стадию).
     */
    private static final Flow[] FLOWS = new Flow[6];
    @SuppressWarnings("unchecked")
    private static final java.util.concurrent.Future<Flow>[] FLOW_FU = new java.util.concurrent.Future[6];
    private static final boolean[] FLOW_BAD = new boolean[6];
    private static final long[] FLOW_T = new long[6];
    private static final long FLOW_KEEP_NS = 60_000_000_000L;
    /** Поле путей стадии st: готовое или null — считается в фоне (поток сеток), пыль появится, когда будет готово. */
    private static Flow flow(int st) {
        if (st < 0 || st >= FLOWS.length) {
            return null;
        }
        long now = System.nanoTime();
        FLOW_T[st] = now;
        for (int i = 0; i < FLOWS.length; i++) {
            if (i != st && FLOWS[i] != null && now - FLOW_T[i] > FLOW_KEEP_NS) {
                FLOWS[i] = null; // стадию давно никто не растит и не откатывает
            }
        }
        if (FLOWS[st] != null) {
            return FLOWS[st];
        }
        java.util.concurrent.Future<Flow> fu = FLOW_FU[st];
        if (fu != null) {
            if (!fu.isDone()) {
                return null;
            }
            FLOW_FU[st] = null;
            Flow r = null;
            try {
                r = fu.get();
            } catch (Exception e) {
                FLOW_BAD[st] = true;
                dlx.matterrebirth.MatterRebirth.LOG.warn("rollback dust flow of stage {} failed: {}", st, e.toString());
            }
            if (r != null) {
                FLOWS[st] = r;
                dbgFlows++;
                RenderDebug.always(null, String.format("built rollback dust flow of stage %d: %d layer cells (%d with no way out, %d of them "
                        + "near tissue with a way), %d cells of lower stages, background cpu %.1f ms", r.st, r.cells, r.noPath, r.via.size(),
                        r.lower, r.cpuNs / 1e6));
                return r;
            }
        }
        if (FLOW_BAD[st]) {
            return null;
        }
        Object[] in = CloneRenderer.dustInput(st);
        if (in == null) {
            return null;
        }
        int g = gen;
        FLOW_FU[st] = CloneRenderer.PRE.submit(() -> g != gen ? null : computeFlow(st, in));
        return null;
    }

    /** Расчёт поля путей без OpenGL (фоновый поток). */
    private static Flow computeFlow(int st, Object[] in) {
        long t0 = System.nanoTime();
        Flow fl = new Flow(st);
        int tnx = CloneRenderer.TREE_NX, tnz = CloneRenderer.TREE_NZ;
        // камера: всё, что вне её (и край сетки), — стена
        int jLo = FN_Y, jHi = -1;
        for (int j = 0; j < FN_Y; j++) {
            float my = FEET_PX + S * (F_Y0 + (j + 0.5F) * CELL);
            boolean yIn = j > 0 && j < FN_Y - 1 && my > CH_Y0 && my < CH_Y1;
            if (yIn) {
                jLo = Math.min(jLo, j);
                jHi = Math.max(jHi, j);
            }
            for (int k = 0; k < FN_Z; k++) {
                float mz = CloneRenderer.CENTER_Z - S * (F_Z0 + (k + 0.5F) * CELL);
                boolean zIn = k > 0 && k < FN_Z - 1 && mz > CH_Z0 && mz < CH_Z1;
                for (int i = 0; i < FN_X; i++) {
                    float mx = CloneRenderer.CENTER_X - S * (F_X0 + (i + 0.5F) * CELL);
                    if (!(yIn && zIn && i > 0 && i < FN_X - 1 && mx > CH_X0 && mx < CH_X1)) {
                        fl.wall[(j * FN_Z + k) * FN_X + i] = true;
                    }
                }
            }
        }
        // напечатанное нижними стадиями
        for (int a = 2; a < in.length; a++) {
            java.util.BitSet m = (java.util.BitSet) in[a];
            for (int c = m.nextSetBit(0); c >= 0; c = m.nextSetBit(c + 1)) {
                int f = toFlow(c, tnx, tnz);
                if (!fl.wall[f]) {
                    fl.wall[f] = true;
                    fl.lower++;
                }
            }
        }
        // свой слой: клетка, где уже стоит нижняя стадия, остаётся стеной (воксель в толще напечатанного не летит)
        byte[] keys = (byte[]) in[0];
        java.util.BitSet mat = (java.util.BitSet) in[1];
        int[] count = new int[RevealMesh.KEYS];
        for (int c = mat.nextSetBit(0); c >= 0; c = mat.nextSetBit(c + 1)) {
            int f = toFlow(c, tnx, tnz);
            if (!fl.wall[f]) {
                int key = keys[c] & 255;
                fl.own[f] = (char) (key + 1);
                count[key]++;
                fl.cells++;
            }
        }
        for (int key = 0; key < RevealMesh.KEYS; key++) {
            fl.byKey[key] = new int[count[key]];
            count[key] = 0;
        }
        for (int f = 0; f < FN; f++) {
            if (fl.own[f] != 0) {
                int key = fl.own[f] - 1;
                fl.byKey[key][count[key]++] = f;
            }
        }
        // 5н-4: клетки ключа — в порядке вылета частиц роста (по случайному числу клетки: меньше — вылетает раньше)
        for (int key = 0; key < RevealMesh.KEYS; key++) {
            int[] arr = fl.byKey[key];
            long[] t = new long[arr.length];
            for (int i = 0; i < arr.length; i++) {
                t[i] = (long) (cellHash(arr[i]) * 0x40000000) << 32 | arr[i];
            }
            Arrays.sort(t);
            for (int i = 0; i < arr.length; i++) {
                arr[i] = (int) t[i];
            }
        }
        // излучатели: ядро на потолке (у оси) и кольцо на полу
        int[] queue = new int[FN];
        float ring = RING_R / S;
        int jGoal = Math.min(jHi, (int) Math.floor((32 + 0.3F / S - F_Y0) * 4)); // над макушкой (BODY_TOP + 0,3 px машины)
        for (int pass = 0; pass < 3; pass++) {
            char[] d = pass == 0 ? fl.dTop : pass == 1 ? fl.dBot : fl.gTop;
            Arrays.fill(d, FAR);
            int n = 0, j = pass == 0 ? jHi : jLo;
            if (pass == 2) {
                for (int jj = jGoal; jj <= jHi; jj++) {
                    for (int k = 1; k < FN_Z - 1; k++) {
                        for (int i = 1; i < FN_X - 1; i++) {
                            int c = (jj * FN_Z + k) * FN_X + i;
                            if (!fl.wall[c] && fl.own[c] == 0) {
                                d[c] = 0;
                                queue[n++] = c;
                            }
                        }
                    }
                }
            } else if (j >= 0 && j < FN_Y) {
                for (int k = 1; k < FN_Z - 1; k++) {
                    for (int i = 1; i < FN_X - 1; i++) {
                        int c = (j * FN_Z + k) * FN_X + i;
                        float x = F_X0 + (i + 0.5F) * CELL, z = F_Z0 + (k + 0.5F) * CELL, r = (float) Math.sqrt(x * x + z * z);
                        if (!fl.wall[c] && fl.own[c] == 0 && (pass == 0 ? r <= 1.5F : Math.abs(r - ring) <= 0.6F)) {
                            d[c] = 0;
                            queue[n++] = c;
                        }
                    }
                }
            }
            // обход в ширину: свободная клетка — только из свободной; клетка своего слоя — из свободной или из клетки
            // слоя с ключом не меньше (та снимается не позже), поэтому путь частицы идёт только по уже снятому
            for (int head = 0; head < n; head++) {
                int c = queue[head], oc = fl.own[c], dc = d[c] + 1;
                if (dc >= FAR) {
                    continue;
                }
                for (int o : F_OFF) {
                    int m = c + o;
                    if (fl.wall[m] || d[m] != FAR) {
                        continue;
                    }
                    int om = fl.own[m];
                    if (om == 0 ? oc != 0 : oc != 0 && oc < om) {
                        continue;
                    }
                    d[m] = (char) dc;
                    queue[n++] = m;
                }
            }
        }
        // 5н-4: клеткам без пути — ближайшая клетка слоя с путём (обход в ширину по запертым клеткам)
        int[] from = new int[FN];
        int qn = 0;
        for (int f = 0; f < FN; f++) {
            if (fl.own[f] != 0) {
                if (fl.dTop[f] == FAR && fl.dBot[f] == FAR) {
                    fl.noPath++;
                } else {
                    from[qn] = f;
                    queue[qn++] = f;
                }
            }
        }
        for (int head = 0; head < qn && fl.noPath > 0; head++) {
            int c = queue[head];
            for (int o : F_OFF) {
                int m = c + o;
                if (fl.own[m] == 0 || fl.wall[m] || fl.dTop[m] != FAR || fl.dBot[m] != FAR || fl.via.containsKey(m)) {
                    continue;
                }
                fl.via.put(m, from[head]);
                from[qn] = from[head];
                queue[qn++] = m;
            }
        }
        fl.cpuNs = System.nanoTime() - t0;
        return fl;
    }

    /** Клетка сетки дерева печати → клетка сетки путей. */
    private static int toFlow(int c, int tnx, int tnz) {
        int i = c % tnx, k = c / tnx % tnz, j = c / (tnx * tnz);
        return ((j + T_OY) * FN_Z + (k + T_OZ)) * FN_X + (i + T_OX);
    }

    /**
     * Откат стадии st (0–4; −1 — отката нет) на доле f: воксели слоя, которые фронт прошёл с прошлого кадра (обратная
     * волна печати их сняла), отрываются пылью. Вызывает отрисовщик клона каждый кадр, в основном проходе и в тенях.
     */
    static void stageDust(TileReplicator te, int st, float f) {
        if (shadow) {
            return;
        }
        State s = STATES.get(te);
        if (st < 0 || !on()) {
            if (s != null) {
                s.stStage = -1;
            }
            return;
        }
        long t0 = System.nanoTime();
        if (s == null) {
            s = state(te);
        }
        Flow fl = flow(st);
        int top = CloneRenderer.frontKey(f);
        boolean same = s.stStage == st;
        int prev = s.stTop;
        s.stStage = st;
        if (fl == null && same && top < prev && prev - top <= 24) {
            // поле путей ещё считается в фоне (первые кадры отката, ≈30 мс): пройденные фронтом ключи не теряются —
            // отметка фронта стоит, и воксели оторвутся, как только поле будет готово (журнал 12.12: «flow pending»)
            top = prev;
        }
        s.stTop = top;
        float ff = f * RevealMesh.KEYS, was = s.stF;
        s.stF = ff;
        boolean back = same && (top < prev || ff < was - 1e-4F) && prev - top <= 24;
        if (!back && s.stCounted && (!same || ff > was + 1e-4F || prev - top > 24)) { // рост пошёл снова, другая стадия, скачок: счёт заново
            Arrays.fill(s.stCount, 0);
            s.stCounted = false;
        }
        // первый кадр, фронт стоит или идёт вперёд, скачок (загрузка) — без пыли
        if (fl != null && back && !Minecraft.getMinecraft().isGamePaused()) {
            int made = 0;
            float feet = CloneRenderer.feetPx(te, Minecraft.getMinecraft().getRenderPartialTicks());
            // пылинок на стадию — как вокселей в раскадровке (ROLL_N), а не по одной на клетку 1/4 px: у мышц клеток
            // 46 тысяч против 16 тысяч вокселей; пылинка крупнее — несёт материю нескольких клеток (как частицы роста)
            float share = Math.min(1, ROLL_N[st] / (float) Math.max(1, fl.cells));
            float dsz = S * CELL * Math.min(1.5F, (float) Math.cbrt(1 / share));
            // Антон 12.12: «откат происходит порциями с перерывами… изменим по новому принципу — постепенно». Ключи печати
            // идут слоями (занят примерно каждый шестой), слой снимался разом — раз в ~7 с на обычной скорости. Теперь
            // слой, к которому подходит фронт, крошится заранее и равномерно: пока фронт идёт к нему от прошлого занятого
            // ключа (не дальше GAP_MAX), отрывается та же доля его клеток; остаток — когда фронт слой прошёл.
            int act = -1, gap = 1;
            for (int k = Math.max(0, top); k >= 0 && k > top - GAP_MAX; k--) {
                if (fl.byKey[k].length > 0) {
                    act = k;
                    break;
                }
            }
            if (act >= 0) {
                while (gap < GAP_MAX && act + gap < RevealMesh.KEYS && fl.byKey[act + gap].length == 0) {
                    gap++;
                }
            }
            if (!s.stCounted && act >= 0) { // откат только начался: уже пройденная фронтом доля слоя не срывается разом — уйдёт со слоем
                s.stCount[act] = (int) (fl.byKey[act].length * clamp01((act + gap - ff) / gap));
                s.stCounted = true;
            }
            for (int q = Math.min(RevealMesh.KEYS - 1, Math.max(prev, top)); q >= top; q--) {
                int key = q > top ? q : act; // ключи, которые фронт прошёл за кадр, — целиком; последним — слой перед фронтом
                if (key < 0) {
                    break;
                }
                int[] arr = fl.byKey[key];
                int want = q > top ? arr.length : (int) (arr.length * clamp01((act + gap - ff) / gap));
                int n = s.stCount[key];
                while (n < want) {
                    if (made >= MAX_SPAWN || s.dust.size() >= MAX_DUST) {
                        break;
                    }
                    int c = arr[n++];
                    s.stCounted = true;
                    if (hash3(c, 11, 17) >= share) {
                        continue;
                    }
                    Dust d = new Dust();
                    for (int k = 0; k < 6; k++) {
                        d.r[k] = RND.nextFloat();
                    }
                    int i = c % FN_X, k = c / FN_X % FN_Z, j = c / (FN_X * FN_Z);
                    d.px = F_X0 + (i + 0.5F) * CELL;
                    d.py = F_Y0 + (j + 0.5F) * CELL;
                    d.pz = F_Z0 + (k + 0.5F) * CELL;
                    // низ клона — в кольцо пола, верх — в потолок (как у кожи); нет пути туда — в другой излучатель
                    d.down = d.r[5] < smooth((13 + 1.8F / S - d.py) / (3.6F / S));
                    if ((d.down ? fl.dBot : fl.dTop)[c] == FAR) {
                        d.down = !d.down;
                    }
                    int steps = (d.down ? fl.dBot : fl.dTop)[c];
                    if (steps == FAR) {
                        s.stHidden++; // заперт напечатанным: не летит
                        continue;
                    }
                    d.fl = fl;
                    d.cell = c;
                    d.topMax = key - 1; // свой слой для неё уже снят, даже если фронт до него ещё не дошёл
                    d.top = Math.min(top, d.topMax);
                    // не успевает долететь за жизнь — быстрее, с пределом
                    float tl = LIFE - 0.5F, reach = (d.down ? 1.6F * tl + 1.8F * tl * tl : 2 * tl + 2.4F * tl * tl) / S;
                    d.q = clamp(steps * CELL / reach, 1, 3);
                    if (made < MAX_SEED_SPAWN && System.nanoTime() - t0 < SPAWN_NS) { // полёт как в раскадровке (в пределах времени кадра; остальные — по клеткам)
                        float hl = (float) Math.sqrt(d.px * d.px + d.pz * d.pz);
                        d.pts = flyPath(fl, d.px, d.py, d.pz, hl > 1e-3F ? d.px / hl : 0, 0, hl > 1e-3F ? d.pz / hl : 1, d.top, d.down, d.r[0], MAIN);
                    }
                    d.x = CloneRenderer.CENTER_X - S * d.px;
                    d.y = feet + S * d.py;
                    d.z = CloneRenderer.CENTER_Z - S * d.pz;
                    d.sz = dsz;
                    d.ret = d.r[2] < REFUND;
                    d.b0 = 0.45F + 1.3F * d.r[4];
                    s.dust.add(d);
                    made++;
                }
                s.stCount[key] = n;
            }
            s.spawned += made;
            s.stSpawned += made;
            s.frameSpawn += made;
        }
        long dt = System.nanoTime() - t0;
        s.frameNs += dt;
        s.stageNs += dt;
        if (RenderDebug.on()) {
            RenderDebug.state(te, "stage dust", "stage " + st + " rollback: front key " + top / 8 * 8 + "+, flow " + (fl == null ? "pending"
                    : "ready") + ", broke off " + s.stSpawned / 50 * 50 + "+, no way out " + s.stHidden);
        }
    }

    /** Шаг частицы по полю путей на h секунд: от центра клетки к центру соседней с меньшим расстоянием до излучателя. */
    private static void flowStep(Dust d, float h) {
        Flow fl = d.fl;
        char[] dist = d.down ? fl.dBot : fl.dTop;
        float a = d.age + h / 2;
        float move = (d.down ? 1.6F + 0.6F * d.r[0] + 3.6F * a : 2 + 0.6F * d.r[0] + 4.8F * a) / S * d.q * h;
        while (move > 1e-5F) {
            if (d.next < 0) {
                if (dist[d.cell] == 0) { // у излучателя: возвращённая гаснет, остальные догорают
                    if (d.ret) {
                        d.age = Math.max(d.age, LIFE - 0.3F);
                    } else {
                        d.b0 = Math.min(d.b0, d.age);
                    }
                    return;
                }
                d.next = pick(fl, dist, d);
                if (d.next < 0) { // путь закрылся (питание вернулось, слой снова растёт): догорает на месте
                    d.ret = false;
                    d.b0 = Math.min(d.b0, d.age);
                    return;
                }
            }
            int c = d.next, i = c % FN_X, k = c / FN_X % FN_Z, j = c / (FN_X * FN_Z);
            float dx = F_X0 + (i + 0.5F) * CELL - d.px, dy = F_Y0 + (j + 0.5F) * CELL - d.py, dz = F_Z0 + (k + 0.5F) * CELL - d.pz;
            float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (len <= move) {
                d.px += dx;
                d.py += dy;
                d.pz += dz;
                move -= len;
                d.cell = c;
                d.next = -1;
            } else {
                float t = move / len;
                d.px += dx * t;
                d.py += dy * t;
                d.pz += dz * t;
                move = 0;
            }
        }
    }

    /**
     * Следующая клетка пути: из 18 соседей (по оси и по диагонали в плоскости) свободная с наименьшим расстоянием до
     * излучателя, меньшим нынешнего. По диагонали — только если свободны обе клетки по осям (угол занятой не срезается).
     * Равные — вразнобой по частице, чтобы пыль не шла одной ниткой. −1 — некуда.
     */
    private static int pick(Flow fl, char[] dist, Dust d) {
        int c = d.cell, best = -1, bestD = dist[c], ties = 0, top = d.top;
        int seed = (int) (d.r[1] * 1024) + c;
        for (int a = 0; a < 6; a++) {
            int m = c + F_OFF[a];
            boolean fm = fl.free(m, top);
            if (fm && dist[m] <= bestD && dist[m] != FAR) {
                if (dist[m] < bestD) {
                    bestD = dist[m];
                    best = m;
                    ties = 1;
                } else if (best >= 0 && (seed + ++ties * 31) % ties == 0) {
                    best = m;
                }
            }
            if (!fm) {
                continue;
            }
            for (int b = a + 1; b < 6; b++) {
                if (b / 2 == a / 2) {
                    continue; // та же ось
                }
                int n = c + F_OFF[b], m2 = m + F_OFF[b];
                // по диагонали — только если она короче двух шагов по осям (на 2 ближе к излучателю)
                if (!fl.free(n, top) || !fl.free(m2, top) || dist[m2] == FAR || dist[m2] > bestD || dist[m2] + 2 > dist[c]) {
                    continue;
                }
                if (dist[m2] < bestD) {
                    bestD = dist[m2];
                    best = m2;
                    ties = 1;
                } else if (best >= 0 && (seed + ++ties * 31) % ties == 0) {
                    best = m2;
                }
            }
        }
        return best;
    }

    /** Для /mrtest: сколько вокселей оторвалось при откате стадий и сколько не полетело (заперты напечатанным). */
    static int debugStageSpawned(TileReplicator te) {
        State s = STATES.get(te);
        return s == null ? 0 : s.stSpawned;
    }

    static int debugStageHidden(TileReplicator te) {
        State s = STATES.get(te);
        return s == null ? 0 : s.stHidden;
    }

    // =================================================================================================================
    // 5н-4. Рост из частиц материи (стадии 0–4)
    // =================================================================================================================

    /**
     * Частица материи роста (раскадровка v4–v7, Антон 06.12 «апофеоз идеи», правила PLAN 5н-14): цвета UU, вылетает из
     * излучателя (ядро потолка или кольцо пола) примерно за LIFE секунд до печати своего вокселя, идёт по тому же полю
     * путей, что пыль отката (в обход всего напечатанного), встаёт на место ровно за WAIT до луча и ждёт. Луч печатает
     * воксель — частица пропадает (дальше его рисует печать светодиодами). Движется не по часам, а по фронту печати:
     * рост встал (нет UU, пауза) — частицы висят; питание пропало — летят обратно в излучатель пылью отката.
     */
    private static final class Seed {
        Flow fl;
        /** Клетки пути от излучателя к месту и длина пути до каждой, клетки. */
        int[] path;
        float[] cum;
        /** Ключ вокселя; за сколько ключей до печати вылетела и за сколько встаёт на место. */
        int key;
        float lead, wait;
        float r, age, u;
        /** Место закрыто тканью своего слоя: долетает до её поверхности и пропадает. */
        boolean sink;
        boolean down;
        /** Где сейчас: пиксели клона и клетка пути. */
        float px, py, pz;
        /** Для ряби поля удержания: 1 — снаружи поля, 2 — внутри. */
        byte fld;
        int cell;
        /**
         * Путь как в раскадровке (flyPath): точки через PSTEP секунд полёта, от места к излучателю (x, y, z подряд);
         * tf — время полёта по нему, с. null — путь по клеткам сетки (path, cum).
         */
        float[] pts;
        float tf = GRID_TF;
        /** Размер вокселя, пиксели машины; до какого времени до прилёта видна (кадр). */
        float sz = S * CELL;
        /** Во сколько раз частица на месте меньше, чем в полёте (в полёте несёт материю нескольких клеток). */
        float szPlace = 1;
        /** Кожа: место вокселя на поверхности (последний отрезок пути — от центра последней клетки к нему), длина отрезка в клетках. */
        float[] end;
        float endLen;
        /** Косинусы и синусы направлений трёх крошек (угол от r), считаются при первом показе крошек. */
        float[] kid;
    }

    private static final float WAIT = 0.3F;
    /** Сколько времени кадра можно потратить на пути новых частиц (расчёт пути раскадровки — до 0,2 мс), нс. */
    private static final long SPAWN_NS = 1_500_000;
    /** Цвет UU-материи #C05CD8. */
    private static final float UU_R = 192 / 255F, UU_G = 92 / 255F, UU_B = 216 / 255F;
    private static final float[] UU = {UU_R, UU_G, UU_B};
    /** Шаг записи пути flyPath, с; подшагов расчёта на шаг; сколько секунд полёта считать самое большее. */
    private static final float PSTEP = 1 / 30F, FLY_MAX = 4;
    private static final int FLY_SUB = 4;
    /** Время полёта по пути из клеток сетки (запасной путь), с. */
    private static final float GRID_TF = 2.2F;
    /** Предел скорости расчёта пути, пиксели машины в секунду (раскадровка VMAXP). */
    private static final float FLY_VMAX = 16;
    /** Цвет раскадровки: UU у места (UUH — на 55 % к белому). */
    private static final float[] UUH = {UU_R + (1 - UU_R) * 0.55F, UU_G + (1 - UU_G) * 0.55F, UU_B + (1 - UU_B) * 0.55F};
    private static final int MAX_SEEDS = 3000, MAX_SEED_SPAWN = 30;
    /** Сколько частиц роста на всю стадию 0–4 (раскадровка v7: st0g…st4g); доля вокселей кожи с частицей. */
    /** На сколько ключей назад (до прошлого занятого ключа печати) растягивать вылет частиц одного слоя. */
    private static final int GAP_MAX = 16;
    private static final int[] GROW_N = {4559, 3166, 1830, 5283, 8149};
    private static final float SKIN_SHARE = 0.45F;
    /** Сколько пылинок отката на всю стадию 0–4 (раскадровка v7: вокселей в st0r…st4r). */
    static final int[] ROLL_N = {9000, 6369, 3667, 10536, 16364};
    /** Не дальше скольких ключей вперёд готовить частицы (при ускорении машины). */
    private static final float MAX_LEAD = 96;

    /** Случайное число клетки 0..1 (одно и то же в фоне и в кадре). */
    private static float cellHash(int c) {
        return hash3(c, 91, 7);
    }

    /**
     * Рост стадии st (0–5; −1 — роста нет) на доле f. Вызывает отрисовщик клона каждый кадр перед stageDust.
     * rollback — питание пропало: частицы в воздухе возвращаются в излучатели пылью отката.
     * Кожа (st 5): частицы — на воксели сетки распада, которая в этом кадре рисовалась растущей (drawBody); поле путей —
     * без своего слоя, препятствие — всё тело под кожей.
     */
    static void stageGrow(TileReplicator te, int st, float f, boolean rollback) {
        if (shadow) {
            return;
        }
        long fr = FieldOrder.frame();
        if (fr != spawnFrame) { // первый клон нового кадра: частицы, заказанные машинами в прошлом кадре, — одной пачкой на потоках
            spawnFrame = fr;
            spawnFlush();
            spawnWantPrev = spawnWant;
            spawnWant = 0;
            // сколько заказов посчитать за кадр: по времени (SPAWN_BUDGET_NS), из средней цены заказа в прошлых пачках
            spawnLimit = (int) Math.max(SPAWN_FLOOR, Math.min(SPAWN_MAX, SPAWN_BUDGET_NS / Math.max(500, spawnCostNs)));
        }
        State s = STATES.get(te);
        Mesh skin = null;
        if (s != null) {
            skin = s.grMesh;
            s.grMesh = null;
        }
        if (st == 5 && skin == null && !rollback) {
            st = -1; // кожа рисуется ровным срезом (сетка не готова, окно машины): частиц нет
        }
        if (st < 0 || rollback || !on()) {
            if (s != null) {
                if (rollback && st >= 0 && on() && !s.seeds.isEmpty()) {
                    release(s, CloneRenderer.frontKey(f));
                }
                s.seeds.clear();
                s.grEpoch++;
                s.grStage = -1;
                s.grF = Float.NaN;
            }
            return;
        }
        long t0 = System.nanoTime();
        if (s == null) {
            s = state(te);
        }
        s.grSeen = true;
        Flow fl = flow(st);
        float front = f * RevealMesh.KEYS;
        boolean paused = Minecraft.getMinecraft().isGamePaused();
        // та же стадия, фронт идёт вперёд без скачка (скачок — загрузка, отладочная команда): иначе всё заново
        boolean same = s.grStage == st && !Float.isNaN(s.grF) && front >= s.grF - 0.01F && front - s.grF <= 24;
        if (!same) {
            s.seeds.clear();
            s.grEpoch++;
            Arrays.fill(s.grCount, 0);
            s.grRate = 0;
        } else if (!paused) {
            float dt = (t0 - s.grNs) / 1e9F;
            if (dt > 1e-4F && dt < 0.5F) {
                float r = Math.max(0, (front - s.grF) / dt);
                s.grRate = s.grRate == 0 ? r : s.grRate + (r - s.grRate) * Math.min(1, dt / 0.5F);
            }
        }
        s.grStage = st;
        s.grF = front;
        s.grKey = CloneRenderer.frontKey(f);
        s.grNs = t0;
        float lead = Math.min(MAX_LEAD, s.grRate * LIFE);
        if (fl != null && !paused && lead > 0.02F && MRConfig.PERFORMANCE.matterParticles > 0) { // 0 — частиц нет (пресеты Potato и «Низкое»)
            // клетки ключей впереди фронта: частица вылетает, когда до печати её вокселя осталось lead ключей (у каждой
            // своя доля 0,6–1: вылетают вразнобой, на место встают вместе — за WAIT до луча)
            float wait = s.grRate * WAIT;
            // частиц на стадию — как в раскадровке (там воксель крупнее клетки сетки и частица несёт материю на два вокселя):
            // по частице на каждую клетку 1/4 px рой сливался в сплошные комья у места печати (Антон 12.12)
            // пункт настроек «Густота частиц материи»: 100 % — как в раскадровке; больше — на клетку может лететь несколько частиц
            float share = (skin != null ? SKIN_SHARE : Math.max(0.1F, Math.min(1, GROW_N[st] / (float) Math.max(1, fl.cells))))
                    * MRConfig.PERFORMANCE.matterParticles / 100F;
            float size = S * CELL * Math.min(1.5F, (float) Math.cbrt(1 / Math.min(1, share)));
            // Пути новых частиц считаются не здесь: машина только заказывает частицы (клетка, ключ, сроки), а считает их
            // spawnFlush в начале следующего кадра — все машины одной пачкой на потоках FieldPar. Новая частица первый
            // кадр всё равно невидима (появляется плавно с нулевого размера), а место в полёте задаёт фронт печати, а не
            // её возраст, так что на вид задержка в кадр не влияет. Прогон 53: расчёт путей в потоке отрисовки стоил 2,1 мс
            // на кадр на 35 машин и до 15 мс в кадре, когда частицы вылетали у всех машин разом.
            // Заказы кадра делятся между растущими машинами поровну (по их числу в прошлом кадре); если машин больше, чем
            // заказов по SPAWN_MIN на каждую, — машины заказывают по очереди, раз в div кадров (никто не остаётся без частиц)
            int want = Math.max(1, spawnWantPrev);
            int cap = Math.max(SPAWN_MIN, Math.min(MAX_SEED_SPAWN, spawnLimit / want));
            int div = (want * SPAWN_MIN + spawnLimit - 1) / Math.max(1, spawnLimit);
            if (div > 1 && (fr + (te.getPos().hashCode() & 0x7FFF)) % div != 0) {
                cap = 0;
            }
            spawnWant++;
            int made = 0, k1 = Math.min(RevealMesh.KEYS - 1, (int) Math.floor(front + lead) + 1 + GAP_MAX);
            for (int k = Math.max(0, s.grKey + 1); k <= k1 && made < cap; k++) {
                int[] arr = skin == null ? fl.byKey[k] : null;
                int n = s.grCount[k], len = skin == null ? arr.length : skin.keyStart[k + 1] - skin.keyStart[k];
                if (len == 0) {
                    continue;
                }
                // Ключи печати идут слоями (дерево печати: шаг фронта 1/2 px — занят примерно каждый шестой ключ мышц), и на
                // обычной скорости машины рой вылетал порцией раз в ~7 с, а между порциями камера стояла пустой (прогон 9,
                // 12.12). В раскадровке у каждого вокселя своё время: частицы слоя вылетают равномерно за весь промежуток
                // от прошлого занятого ключа, ранние ждут луча на месте.
                int gap = 1;
                while (gap < GAP_MAX && k - gap >= 0 && (skin == null ? fl.byKey[k - gap].length : skin.keyStart[k - gap + 1] - skin.keyStart[k - gap]) == 0) {
                    gap++;
                }
                while (n < len && made < cap && s.seeds.size() + made < MAX_SEEDS && spawnN < spawnLimit) {
                    int c = skin == null ? arr[n] : skin.order[skin.keyStart[k] + n];
                    float li = lead * (1 - 0.4F * (skin == null ? cellHash(c) : hash3(c, 5, 11)));
                    float early = (gap - 1) * (1 - (n + 0.5F) / len); // на сколько ключей раньше своего слоя встаёт на место
                    if (k - early - front > li) {
                        break;
                    }
                    n++;
                    int cnt = (int) share + (hash3(c, 7, 13) < share - (int) share ? 1 : 0); // остальные клетки несёт соседняя частица
                    if (cnt <= 0) {
                        continue;
                    }
                    Spawn t = SPAWNS[spawnN];
                    if (t == null) {
                        SPAWNS[spawnN] = t = new Spawn();
                    }
                    spawnN++;
                    t.s = s;
                    t.epoch = s.grEpoch;
                    t.fl = fl;
                    t.skin = skin;
                    t.c = c;
                    t.key = k;
                    t.lead = li + early;
                    t.wait = Math.min(wait, li * 0.5F) + early;
                    t.cnt = Math.min(cnt, SPAWN_COPIES);
                    t.size = size;
                    made++;
                }
                s.grCount[k] = n;
            }
        }
        long dt = System.nanoTime() - t0;
        s.frameNs += dt;
        s.stageNs += dt;
        if (RenderDebug.on()) {
            RenderDebug.state(te, "stage growth", "stage " + st + " growth: front key " + s.grKey / 8 * 8 + "+, flow " + (fl == null
                    ? "pending" : "ready") + ", matter particles flew in " + s.grSpawned / 200 * 200 + "+, no way in " + s.grNoPath);
        }
    }

    /**
     * Частица для клетки c слоя (ключ key): путь — спуск по полю расстояний от места к излучателю, задом наперёд.
     * У клетки без пути — путь ближайшей клетки с путём, обрезанный там, где он входит в ткань, напечатанную раньше
     * ключа key. null — пути нет вовсе (место замуровано нижними стадиями).
     */
    /** Запас одного потока для расчёта пути частицы (seed, flyPath): у потока отрисовки — MAIN, у помощников FieldPar — свой. */
    private static final class Scratch {
        final Dust pick = new Dust();
        final float[] flyBuf = new float[((int) (FLY_MAX / PSTEP) + 2) * 3], flyDir = new float[3];
        final Random rnd = new Random();
    }

    private static final Scratch MAIN = new Scratch();
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /** Заказ частиц роста одной клетки: считает spawnFlush (на потоках), результат — в out. */
    private static final class Spawn {
        State s;
        int epoch;
        Flow fl;
        Mesh skin;
        int c, key, cnt, made;
        float lead, wait, size;
        boolean noPath;
        final Seed[] out = new Seed[SPAWN_COPIES];
    }

    /**
     * Заказов на кадр на все машины — не больше SPAWN_MAX и не меньше SPAWN_FLOOR, а между ними столько, сколько
     * укладывается в SPAWN_BUDGET_NS времени кадра по средней цене заказа; копий частицы на клетку (густота выше 100 %);
     * заказов на машину при общей нехватке.
     */
    private static final int SPAWN_MAX = 1024, SPAWN_FLOOR = 48, SPAWN_COPIES = 8, SPAWN_MIN = 4;
    private static final long SPAWN_BUDGET_NS = 2_000_000;
    private static final Spawn[] SPAWNS = new Spawn[SPAWN_MAX];
    private static int spawnN, spawnWant, spawnWantPrev, spawnWarm, spawnLimit = SPAWN_FLOOR;
    private static long spawnFrame = -1, spawnWarmNs;
    /** Средняя цена заказа, нс времени кадра (на потоках — уже с их выигрышем); до первых пачек — с запасом. */
    private static long spawnCostNs = 20_000;
    private static Thread spawnThread;
    /** /mrtest load: пачек заказов всего и из них на нескольких потоках; частиц посчитано. */
    static int dbgSpawnRuns, dbgSpawnPar, dbgSpawnSeeds;

    private static final FieldPar.Job SPAWN_JOB = (c, n) -> {
        Spawn t = SPAWNS[c];
        Scratch x = Thread.currentThread() == spawnThread ? MAIN : SCRATCH.get();
        t.made = 0;
        t.noPath = false;
        for (int q = 0; q < t.cnt; q++) {
            Seed sd = t.skin == null ? seed(t.fl, t.c, t.key, t.lead, t.wait, true, x) : skinSeed(t.fl, t.skin, t.c, t.key, t.lead, t.wait, x);
            if (sd == null) {
                t.noPath = true;
                break;
            }
            if (t.skin == null) {
                sd.sz = t.size;
                sd.szPlace = S * CELL / t.size;
            }
            t.out[t.made++] = sd;
        }
    };

    /**
     * Частицы, заказанные машинами в прошлом кадре: пути — одной пачкой на потоках FieldPar (первые 3000 заказов с
     * запуска игры и ещё 2 с — одним потоком, пока виртуальная машина не собрала код), затем частицы — в списки своих
     * машин в порядке заказа. Машина, сбросившая частицы после заказа (смена стадии, откат), свои не получает.
     */
    private static void spawnFlush() {
        int n = spawnN;
        if (n == 0) {
            return;
        }
        spawnN = 0;
        long t0 = System.nanoTime();
        boolean par = false;
        if (spawnWarmNs == 0) {
            spawnWarm += n;
            if (spawnWarm >= 3000) {
                spawnWarmNs = t0;
            }
        } else {
            par = n >= 2 && t0 - spawnWarmNs > 2_000_000_000L;
        }
        dbgSpawnRuns++;
        if (par && FieldPar.on()) {
            dbgSpawnPar++;
        }
        spawnThread = Thread.currentThread();
        try {
            FieldPar.run(SPAWN_JOB, n, par);
            for (int i = 0; i < n; i++) {
                Spawn t = SPAWNS[i];
                State s = t.s;
                if (s.grEpoch != t.epoch) {
                    continue;
                }
                if (t.noPath) {
                    s.grNoPath++;
                }
                for (int q = 0; q < t.made && s.seeds.size() < MAX_SEEDS; q++) {
                    Seed sd = t.out[q];
                    s.seeds.add(sd);
                    if (sd.pts != null) {
                        s.grFly++;
                    } else if (sd.sink) {
                        s.grSink++;
                    } else {
                        s.grGrid++;
                    }
                    s.grSpawned++;
                    s.frameSpawn++;
                    dbgSpawnSeeds++;
                }
            }
        } finally {
            for (int i = 0; i < n; i++) {
                Spawn t = SPAWNS[i];
                t.s = null;
                t.fl = null;
                t.skin = null;
                Arrays.fill(t.out, null);
            }
            long dt = System.nanoTime() - t0;
            dbgStageSumNs += dt;
            spawnCostNs = (spawnCostNs * 7 + dt / n) / 8;
        }
    }

    private static Seed seed(Flow fl, int c, int key, float lead, float wait, boolean fly, Scratch sc) {
        int v = c;
        boolean sink = false;
        if (fl.dTop[c] == FAR && fl.dBot[c] == FAR) {
            Integer via = fl.via.get(c);
            if (via == null) {
                return null;
            }
            v = via;
            sink = true;
        }
        Seed sd = new Seed();
        sd.r = sc.rnd.nextFloat();
        float y = F_Y0 + (c / (FN_X * FN_Z) + 0.5F) * CELL;
        // низ клона — из кольца пола, верх — из потолка (как у пыли отката); нет пути оттуда — из другого излучателя
        sd.down = sc.rnd.nextFloat() < smooth((13 + 1.8F / S - y) / (3.6F / S));
        if ((sd.down ? fl.dBot : fl.dTop)[v] == FAR) {
            sd.down = !sd.down;
        }
        char[] dist = sd.down ? fl.dBot : fl.dTop;
        int n = dist[v] + 1, len = 0;
        int[] path = new int[n];
        sc.pick.cell = v;
        // как при откате в миг, когда снят воксель v: свободны клетки слоя с ключом не меньше (кожа: клетка не слоя — key)
        sc.pick.top = fl.own[v] != 0 ? fl.own[v] - 2 : key - 1;
        sc.pick.r[1] = sd.r;
        path[n - 1 - len++] = v;
        while (dist[sc.pick.cell] != 0) {
            int m = pick(fl, dist, sc.pick);
            if (m < 0 || len >= n) {
                return null;
            }
            sc.pick.cell = m;
            path[n - 1 - len++] = m;
        }
        if (len < n) { // по диагоналям путь короче числа шагов: к началу массива
            System.arraycopy(path, n - len, path, 0, len);
        }
        // вход в ткань, напечатанную раньше этого вокселя: дальше частица не летит
        for (int i = 0; i < len; i++) {
            int o = fl.own[path[i]];
            if (o != 0 && o - 1 < key) {
                len = i;
                sink = true;
                break;
            }
        }
        if (len < 1) {
            return null;
        }
        float[] cum = new float[len];
        for (int i = 1; i < len; i++) {
            int d = Math.abs(path[i] - path[i - 1]);
            boolean axis = d == 1 || d == FN_X || d == FN_X * FN_Z;
            cum[i] = cum[i - 1] + (axis ? 1 : 1.41421F);
        }
        sd.fl = fl;
        sd.path = len == path.length ? path : Arrays.copyOf(path, len);
        sd.cum = cum;
        sd.key = key;
        sd.lead = lead;
        sd.wait = wait;
        sd.sink = sink;
        sd.cell = sd.path[0];
        if (!sink && fly) {
            // путь как в раскадровке: полёт пыли отката от места к излучателю (подъём, вихрь, курс по полю путей,
            // скольжение вдоль препятствий), задом наперёд; не дошёл до излучателя — остаётся путь по клеткам
            float x = F_X0 + (c % FN_X + 0.5F) * CELL, z = F_Z0 + (c / FN_X % FN_Z + 0.5F) * CELL, hl = (float) Math.sqrt(x * x + z * z);
            sd.pts = flyPath(fl, x, y, z, hl > 1e-3F ? x / hl : 0, 0, hl > 1e-3F ? z / hl : 1, key - 1, sd.down, sd.r, sc);
            if (sd.pts != null) {
                sd.tf = (sd.pts.length / 3 - 1) * PSTEP;
            }
        }
        place(sd, 1, key - 1);
        return sd;
    }

    private static final int[][] SL_AX = {{1, 0, 1}, {0, 1, 1}, {1, 1, 0}, {1, 0, 0}, {0, 1, 0}, {0, 0, 1}};

    /** Клетка сетки путей в точке (пиксели клона) или −1 — вне сетки. */
    private static int cellAt(float x, float y, float z) {
        int i = (int) Math.floor((x - F_X0) * 4), j = (int) Math.floor((y - F_Y0) * 4), k = (int) Math.floor((z - F_Z0) * 4);
        return i > 0 && j > 0 && k > 0 && i < FN_X - 1 && j < FN_Y - 1 && k < FN_Z - 1 ? (j * FN_Z + k) * FN_X + i : -1;
    }

    /**
     * Направление к излучателю в клетке c (раскадровка flowDir): уклон поля расстояний по шести соседям (занятый сосед —
     * как на 2 шага дальше); уклона нет — к лучшему из 26 соседей. false — некуда.
     */
    private static boolean flowDir(Flow fl, char[] dist, int c, int top, float[] out) {
        int d0 = dist[c];
        float[] g = out;
        for (int a = 0; a < 3; a++) {
            int m0 = c - F_OFF[a * 2], m1 = c + F_OFF[a * 2];
            int v0 = dist[m0] == FAR || !fl.free(m0, top) ? d0 + 2 : dist[m0], v1 = dist[m1] == FAR || !fl.free(m1, top) ? d0 + 2 : dist[m1];
            g[a] = v0 - v1;
        }
        // F_OFF: x, z, y → в порядок x, y, z
        float gx = g[0], gz = g[1], gy = g[2];
        if (gx * gx + gy * gy + gz * gz < 1e-6F) {
            int bd = d0;
            gx = gy = gz = 0;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        int m = c + dx + dz * FN_X + dy * FN_X * FN_Z;
                        if (m == c || dist[m] == FAR || !fl.free(m, top) || dist[m] >= bd) {
                            continue;
                        }
                        bd = dist[m];
                        gx = dx;
                        gy = dy;
                        gz = dz;
                    }
                }
            }
        }
        float l = (float) Math.sqrt(gx * gx + gy * gy + gz * gz);
        if (l < 1e-3F) {
            return false;
        }
        out[0] = gx / l;
        out[1] = gy / l;
        out[2] = gz / l;
        return true;
    }

    /**
     * Путь частицы как в раскадровке (raspad.js buildPaths): пыль отката летит от места (x, y, z — пиксели клона, n —
     * нормаль отрыва) к излучателю — скорость поля vel (отрыв, подъём или спуск, вихрь вокруг оси, стягивание к
     * излучателю), курс по полю путей (свой вихрь — примесью; упёрлась или уходит от излучателя — только по полю),
     * вдоль препятствия скользит. Препятствия — как у пути по клеткам: стена и клетки своего слоя с ключом не выше top.
     * Точки — через PSTEP секунд полёта, от места к излучателю. null — за FLY_MAX секунд не дошла или зависла.
     */
    private static float[] flyPath(Flow fl, float x, float y, float z, float nx, float ny, float nz, int top, boolean down, float r0, Scratch sc) {
        char[] dist = down ? fl.dBot : fl.gTop, goal = down ? fl.dBot : fl.dTop;
        float[] buf = sc.flyBuf, dir = sc.flyDir;
        float ox = x, oy = y, oz = z, a = 0, dt = PSTEP / FLY_SUB, nd = 0, fm = 0, tBest = 0, tTop = -1;
        int best = FAR, n = 1, maxN = (int) (FLY_MAX / PSTEP);
        buf[0] = x;
        buf[1] = y;
        buf[2] = z;
        for (int j = 1; j <= maxN; j++) {
            for (int q = 0; q < FLY_SUB; q++) {
                // скорость в модели машины (как vel у пыли кожи), затем в пиксели клона: x и z — с обратным знаком
                float am = a + dt / 2, push = 2.25F * (float) Math.exp(-5 * am);
                float mx = -S * ox, mz = -S * oz, my = FEET_PX + S * oy; // от оси камеры
                float vx = -nx * push, vy = ny * push, vz = -nz * push;
                if (down) {
                    float rad = Math.max(1e-3F, (float) Math.sqrt(mx * mx + mz * mz)), k = smooth((FEET_PX + 3.2F - my) / 2.6F);
                    vy -= (1.6F + 0.6F * r0) + 3.6F * am;
                    float rad2 = (1 - k) * 0.9F + (RING_R - rad) * 2.4F * k;
                    vx += mx / rad * rad2 - mz * 1.1F;
                    vz += mz / rad * rad2 + mx * 1.1F;
                } else {
                    vy += (2 + 0.6F * r0) + 4.8F * am;
                    float pull = 1.8F * smooth((my - (FEET_PX + 32 * S) + 0.5F) / 2.5F);
                    vx += -mx * pull - mz * 1.1F;
                    vz += -mz * pull + mx * 1.1F;
                }
                vx = -vx / S;
                vy = vy / S;
                vz = -vz / S;
                float cx = ox + vx * dt, cy = oy + vy * dt, cz = oz + vz * dt;
                int pc = cellAt(ox, oy, oz);
                int dp = pc >= 0 && fl.free(pc, top) ? dist[pc] : FAR;
                if (dp != FAR && a > 0.12F) {
                    int cc = cellAt(cx, cy, cz);
                    boolean occ = cc < 0 || !fl.free(cc, top);
                    int dn = cc < 0 ? FAR : dist[cc];
                    boolean force = fm > 0 || dn > dp || occ;
                    if (!force) {
                        if (dn < best) {
                            best = dn;
                            nd = 0;
                            tBest = a;
                        } else if (dp > 0 && (nd += dt) > 0.25F) {
                            fm = 0.3F;
                            nd = 0;
                            force = true;
                        }
                    }
                    if (dp > 0 && flowDir(fl, dist, pc, top, dir)) {
                        float vl = (float) Math.sqrt(vx * vx + vy * vy + vz * vz), sp = Math.max(3 / S, vl);
                        float dx = dir[0], dy = dir[1], dz = dir[2];
                        if (force) {
                            fm -= dt;
                        } else if (vl > 1e-4F) {
                            dx += 0.6F * vx / vl;
                            dy += 0.6F * vy / vl;
                            dz += 0.6F * vz / vl;
                            float l = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                            if (l > 1e-4F) {
                                dx /= l;
                                dy /= l;
                                dz /= l;
                            }
                        }
                        cx = ox + dx * sp * dt;
                        cy = oy + dy * sp * dt;
                        cz = oz + dz * sp * dt;
                    }
                    if (dp < best) {
                        best = dp;
                        tBest = a;
                    }
                }
                float ex = cx - ox, ey = cy - oy, ez = cz - oz, el = (float) Math.sqrt(ex * ex + ey * ey + ez * ez), lim = FLY_VMAX / S * dt;
                if (el > lim) {
                    ex *= lim / el;
                    ey *= lim / el;
                    ez *= lim / el;
                }
                // скольжение: занято — самое длинное перемещение по части осей, которое не заходит в занятое; иначе стоит
                if (!fl.open(ox + ex, oy + ey, oz + ez, top)) {
                    float bl = -1, bx = 0, by = 0, bz = 0;
                    for (int[] ax : SL_AX) {
                        float sx = ex * ax[0], sy = ey * ax[1], sz = ez * ax[2], l = sx * sx + sy * sy + sz * sz;
                        if (l > bl && fl.open(ox + sx, oy + sy, oz + sz, top)) {
                            bl = l;
                            bx = sx;
                            by = sy;
                            bz = sz;
                        }
                    }
                    ex = bx;
                    ey = by;
                    ez = bz;
                }
                ox += ex;
                oy += ey;
                oz += ez;
                a += dt;
            }
            buf[n * 3] = ox;
            buf[n * 3 + 1] = oy;
            buf[n * 3 + 2] = oz;
            n++;
            int oc = cellAt(ox, oy, oz);
            if (oc >= 0 && goal[oc] == 0) {
                return Arrays.copyOf(buf, n * 3);
            }
            if (oc >= 0 && dist[oc] == 0) {
                // над макушкой поле путей кончилось: дальше к ядру стягивает сама скорость (vel); там частица уже
                // почти погасла, поэтому путь можно кончить и не дойдя до ядра — через 0,5 с
                if (tTop < 0) {
                    tTop = a;
                } else if (a - tTop > 0.5F) {
                    return Arrays.copyOf(buf, n * 3);
                }
                tBest = a;
            }
            if (a - tBest > 1) {
                return null; // зависла: ближе к излучателю не становится
            }
        }
        return null;
    }

    /**
     * Частица для вокселя кожи i: путь — к свободной клетке у самой поверхности над вокселем, последний отрезок — к
     * наружной грани вокселя. null — над вокселем занято (стык руки с туловищем, ноги с ногой): воксель без частицы.
     */
    private static Seed skinSeed(Flow fl, Mesh m, int i, int key, float lead, float wait, Scratch sc) {
        // место ожидания — на поверхности тела над вокселем (кубик частицы 0,38 px лежит на ней, в тело не входит)
        float h = m.sz[i] / 2 + 0.19F, x = m.x[i] + m.nx[i] * h, y = m.y[i] + m.ny[i] * h, z = m.z[i] + m.nz[i] * h;
        for (int t = 0; t < 2; t++) {
            float o = 0.25F * t;
            float cx = x + m.nx[i] * o, cy = y + m.ny[i] * o, cz = z + m.nz[i] * o;
            int ci = (int) Math.floor((cx - F_X0) * 4), cj = (int) Math.floor((cy - F_Y0) * 4), ck = (int) Math.floor((cz - F_Z0) * 4);
            if (ci < 1 || cj < 1 || ck < 1 || ci >= FN_X - 1 || cj >= FN_Y - 1 || ck >= FN_Z - 1) {
                return null;
            }
            int c = (cj * FN_Z + ck) * FN_X + ci;
            if (fl.wall[c] || fl.dTop[c] == FAR && fl.dBot[c] == FAR) {
                continue;
            }
            Seed sd = seed(fl, c, key, lead, wait, false, sc);
            if (sd == null) {
                return null;
            }
            float dx = x - (F_X0 + (ci + 0.5F) * CELL), dy = y - (F_Y0 + (cj + 0.5F) * CELL), dz = z - (F_Z0 + (ck + 0.5F) * CELL);
            sd.sz = S * m.sz[i];
            if (fl.open(x, y, z, key - 1)) {
                sd.end = new float[]{x, y, z};
                sd.endLen = (float) Math.sqrt(dx * dx + dy * dy + dz * dz) / CELL;
            } // иначе место над вокселем занято (прогон 12.12: 820 кадров-частиц «внутри напечатанного»): ждёт в свободной клетке рядом
            sd.pts = sd.end != null ? flyPath(fl, x, y, z, m.nx[i], m.ny[i], m.nz[i], key - 1, sd.down, sd.r, sc) : null;
            sd.tf = sd.pts != null ? (sd.pts.length / 3 - 1) * PSTEP : GRID_TF;
            place(sd, 1, key - 1);
            return sd;
        }
        return null;
    }

    /**
     * Место частицы при доле полёта u (0 — у излучателя, 1 — на месте) и фронте печати front. Путь раскадровки — по
     * времени до прилёта (скорость как у пыли отката задом наперёд); отрезок между точками срезал угол занятой клетки
     * — частица встаёт в ближнюю точку пути. Путь по клеткам — от излучателя быстро, к месту замедляясь.
     */
    private static void place(Seed sd, float u, int front) {
        if (sd.pts != null) {
            float[] p = sd.pts;
            int n = p.length / 3;
            float f = n < 2 ? 0 : Math.min(n - 1.001F, (1 - u) * sd.tf / PSTEP);
            int j = (int) f, b = j * 3, b2 = Math.min(n - 1, j + 1) * 3;
            float t = f - j;
            sd.px = p[b] + (p[b2] - p[b]) * t;
            sd.py = p[b + 1] + (p[b2 + 1] - p[b + 1]) * t;
            sd.pz = p[b + 2] + (p[b2 + 2] - p[b + 2]) * t;
            if (!sd.fl.open(sd.px, sd.py, sd.pz, front)) {
                int q = t < 0.5F ? b : b2;
                sd.px = p[q];
                sd.py = p[q + 1];
                sd.pz = p[q + 2];
            }
            sd.cell = cellAt(sd.px, sd.py, sd.pz);
            return;
        }
        float[] cum = sd.cum;
        float at = (1 - (1 - u) * (1 - u)) * (cum[cum.length - 1] + sd.endLen);
        if (sd.end != null && at > cum[cum.length - 1]) {
            int a = sd.path[cum.length - 1];
            float t = clamp01((at - cum[cum.length - 1]) / Math.max(1e-3F, sd.endLen));
            float ax = F_X0 + (a % FN_X + 0.5F) * CELL, ay = F_Y0 + (a / (FN_X * FN_Z) + 0.5F) * CELL, az = F_Z0 + (a / FN_X % FN_Z + 0.5F) * CELL;
            sd.px = ax + (sd.end[0] - ax) * t;
            sd.py = ay + (sd.end[1] - ay) * t;
            sd.pz = az + (sd.end[2] - az) * t;
            sd.cell = a;
            return;
        }
        int lo = 0, hi = cum.length - 1;
        while (lo < hi) { // последняя клетка с cum <= at
            int mid = (lo + hi + 1) >>> 1;
            if (cum[mid] <= at) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        int a = sd.path[lo], b = lo + 1 < cum.length ? sd.path[lo + 1] : a;
        float t = b == a ? 0 : clamp01((at - cum[lo]) / (cum[lo + 1] - cum[lo]));
        float ax = a % FN_X, az = a / FN_X % FN_Z, ay = a / (FN_X * FN_Z);
        float bx = b % FN_X, bz = b / FN_X % FN_Z, by = b / (FN_X * FN_Z);
        sd.px = F_X0 + (ax + (bx - ax) * t + 0.5F) * CELL;
        sd.py = F_Y0 + (ay + (by - ay) * t + 0.5F) * CELL;
        sd.pz = F_Z0 + (az + (bz - az) * t + 0.5F) * CELL;
        sd.cell = t < 0.5F ? a : b;
    }

    /** Питание пропало: частицы роста в воздухе — обратно в свой излучатель пылью отката (материя не потрачена: долетают все). */
    private static void release(State s, int top) {
        for (Seed sd : s.seeds) {
            if (s.dust.size() >= MAX_DUST) {
                break;
            }
            int steps = sd.cell < 0 ? FAR : (sd.down ? sd.fl.dBot : sd.fl.dTop)[sd.cell];
            if (sd.u <= 0 || steps == FAR) {
                continue;
            }
            Dust d = new Dust();
            for (int k = 0; k < 6; k++) {
                d.r[k] = RND.nextFloat();
            }
            d.fl = sd.fl;
            d.cell = sd.cell;
            d.top = top;
            d.px = sd.px;
            d.py = sd.py;
            d.pz = sd.pz;
            d.down = sd.down;
            float tl = LIFE - 0.5F, reach = (d.down ? 1.6F * tl + 1.8F * tl * tl : 2 * tl + 2.4F * tl * tl) / S;
            d.q = clamp(steps * CELL / reach, 1, 3);
            d.x = CloneRenderer.CENTER_X - S * d.px;
            d.y = FEET_PX + S * d.py;
            d.z = CloneRenderer.CENTER_Z - S * d.pz;
            d.sz = S * CELL * 0.8F;
            d.ret = true;
            d.b0 = LIFE;
            s.dust.add(d);
        }
    }

    /**
     * Шаг и отрисовка частиц роста, вид — как в раскадровке (raspad.js drawDust, рост): плотные кубики (без сложения),
     * далеко от места — мелкие, цвета UU, к месту растут и светлеют; с 0,2 с до прилёта и раньше частица — четыре
     * крошки, которые сходятся в один воксель; на месте мерцает, ждёт луча. cam — камера в модели машины (у кубика
     * рисуются три грани, обращённые к ней). Ореола раскадровки нет: в игре частицы с ним «заметно светились», Антон
     * 12.12 — «неуместно».
     */
    private static final int FIELD_HITS = 24;

    /** Точки (координаты оболочки поля), где частицы роста вошли в поле с прошлого вызова: в out по 3 числа; возвращает число. */
    static int fieldHits(TileReplicator te, float[] out) {
        State s = STATES.get(te);
        if (s == null) {
            return 0;
        }
        int n = Math.min(s.fhN, out.length / 3);
        System.arraycopy(s.fh, 0, out, 0, n * 3);
        s.fhN = 0;
        return n;
    }

    /** Участок частиц роста (до SEED_CHUNK штук) — своему потоку FieldPar: свой запас граней, свои счётчики и удары по полю. */
    private static final class SeedChunk {
        final int[] q = new int[SEED_CHUNK * 64]; // до 4 граней на частицу, 16 чисел на грань
        final float[] hit = new float[FIELD_HITS * 3];
        int n, inside, quads, hitN;
    }

    private static final int SEED_CHUNK = 32;
    private static final SeedChunk[] SEED_CHUNKS = new SeedChunk[(MAX_SEEDS + SEED_CHUNK - 1) / SEED_CHUNK];
    /** С какого числа частиц машины участки раздаются потокам (меньше — передача работы дороже самой работы). */
    private static final int SEED_PAR_MIN = 128;
    /** /mrtest load: кадров частиц всего и из них на нескольких потоках. */
    static int dbgSeedRuns, dbgSeedPar;
    private static int seedWarm;
    private static long seedWarmNs;

    /**
     * Можно ли раздавать участки потокам. Первые 40 тысяч частиц-кадров с запуска игры (секунда-две первого роста) и ещё
     * 2 с считает один поток: тот же код на нескольких потоках, пока виртуальная машина его не собрала, в 3–5 раз
     * медленнее одного (прогон 47, поле удержания).
     */
    private static boolean seedsPar(int n) {
        if (seedWarmNs == 0) {
            seedWarm += n;
            if (seedWarm >= 40_000) {
                seedWarmNs = System.nanoTime();
            }
            return false;
        }
        return n >= SEED_PAR_MIN && System.nanoTime() - seedWarmNs > 2_000_000_000L;
    }

    private static final class SeedJob implements FieldPar.Job {
        State s;
        int count, alpha;
        float dt, feet, t;
        boolean rippleOn;

        @Override
        public void run(int c, int n) {
            // частицы идут от последней к первой, как на одном потоке: участок 0 — конец списка
            int hi = count - 1 - c * SEED_CHUNK;
            seedsRange(s, Math.max(0, hi - SEED_CHUNK + 1), hi, SEED_CHUNKS[c], dt, feet, t, rippleOn, alpha);
        }
    }

    private static final SeedJob SEED_JOB = new SeedJob();

    /**
     * Шаг частиц роста и их вершины — в участки SEED_CHUNKS (рисует drawSeedsLate). 17.12 (5н-Т): счёт частиц — участками
     * на потоках FieldPar; поток вершин, счётчики и удары по полю — те же и в том же порядке, что на одном потоке (сверено
     * вне игры, fieldtest/seeds). true — есть что рисовать (seedLateChunks, seedLateTotal).
     */
    private static boolean seedsStep(State s, float dt, float feet, long now) {
        float t = (now % 100_000_000_000L) / 1e9F;
        // частицы, чей воксель напечатан или которые вошли в ткань, — долой (это меняет список: одним потоком, заранее)
        for (int i = s.seeds.size() - 1; i >= 0; i--) {
            Seed sd = s.seeds.get(i);
            if (s.grKey >= sd.key) { // воксель напечатан
                if (sd.u >= 1) {
                    s.grArrived++;
                } else {
                    s.grLate++;
                }
                s.seeds.remove(i);
                continue;
            }
            float u = clamp01((sd.lead - (sd.key - s.grF)) / Math.max(1e-3F, sd.lead - sd.wait));
            sd.u = u;
            if (sd.sink && u >= 1) { // вошла в ткань
                s.grArrived++;
                s.seeds.remove(i);
            }
        }
        int count = s.seeds.size(), chunks = (count + SEED_CHUNK - 1) / SEED_CHUNK;
        if (chunks == 0) {
            return false;
        }
        for (int c = 0; c < chunks; c++) {
            if (SEED_CHUNKS[c] == null) {
                SEED_CHUNKS[c] = new SeedChunk();
            }
        }
        SeedJob j = SEED_JOB;
        j.s = s;
        j.count = count;
        j.alpha = qAlpha;
        j.dt = dt;
        j.feet = feet;
        j.t = t;
        j.rippleOn = MRConfig.PERFORMANCE.hologram && MRConfig.PERFORMANCE.fieldVolume && MRConfig.PERFORMANCE.fieldRipple;
        boolean par = seedsPar(count);
        dbgSeedRuns++;
        if (par && FieldPar.on()) {
            dbgSeedPar++;
        }
        try {
            FieldPar.run(j, chunks, par);
        } finally {
            j.s = null;
        }
        int total = 0;
        for (int c = 0; c < chunks; c++) {
            SeedChunk ch = SEED_CHUNKS[c];
            s.grInside += ch.inside;
            dbgQuads += ch.quads;
            for (int h = 0; h < ch.hitN && s.fhN < FIELD_HITS; h++) {
                System.arraycopy(ch.hit, h * 3, s.fh, s.fhN * 3, 3);
                s.fhN++;
            }
            total += ch.n;
        }
        if (total == 0) {
            return false;
        }
        seedLateChunks = chunks;
        seedLateTotal = total;
        return true;
    }

    /** Свой буфер видеокарты плотных частиц (один на все машины, данные кадра машины — заново), запас для передачи. */
    private static int seedBuf;
    private static java.nio.ByteBuffer SEED_UP;
    private static IntBuffer SEED_UPI;
    private static boolean seedOwnBad;
    /** /mrtest load: кадров машин, где частицы ушли своим буфером. */
    static int dbgSeedOwn;

    static String seedOwnStatus() {
        return seedOwnBad ? "own buffer is OFF after a failure, the game's vertex builder as before" : "own buffer ok";
    }

    /**
     * 5н-Т (17.12): вершины плотных частиц машины (total чисел в участках SEED_CHUNKS, по 16 байт на вершину: место и цвет)
     * — одним копированием в свой буфер видеокарты и одним вызовом отрисовки. Раньше: копия в новый массив, копия в
     * буфер игры, копия Actinium в его буфер и, с шейдерпаком, его обход каждой вершины (касательная, середина UV) —
     * ~7,5 нс на вершину, 70 тыс. вершин на кадр при 35 машинах. Без текстуры Actinium у своего буфера ничего не
     * достраивает (разбор 17.12, так же рисуются светодиоды печати и поле). Вершины и их порядок — те же.
     * false — не вышло (дальше прежним путём, насовсем).
     */
    private static boolean seedOwn(int chunks, int total) {
        if (seedOwnBad || !LE) {
            return false;
        }
        boolean drawn = false;
        try {
            if (SEED_UP == null) {
                SEED_UP = BufferUtils.createByteBuffer(SEED_CHUNKS.length * SEED_CHUNK * 64 * 4);
                SEED_UPI = SEED_UP.asIntBuffer();
                seedBuf = OpenGlHelper.glGenBuffers();
            }
            IntBuffer ib = SEED_UPI;
            ib.clear();
            for (int c = 0; c < chunks; c++) {
                ib.put(SEED_CHUNKS[c].q, 0, SEED_CHUNKS[c].n);
            }
            SEED_UP.clear();
            SEED_UP.limit(total * 4);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, seedBuf);
            OpenGlHelper.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, SEED_UP, org.lwjgl.opengl.GL15.GL_STREAM_DRAW);
            GlStateManager.glVertexPointer(3, GL11.GL_FLOAT, 16, 0);
            GlStateManager.glEnableClientState(GL11.GL_VERTEX_ARRAY);
            GlStateManager.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, 16, 12);
            GlStateManager.glEnableClientState(GL11.GL_COLOR_ARRAY);
            GlStateManager.glDrawArrays(GL11.GL_QUADS, 0, total / 4);
            drawn = true;
            dbgSeedOwn++;
        } catch (Throwable e) {
            seedOwnBad = true;
            RenderDebug.must(null, "matter particles: their own buffer on the video card failed, the game's vertex builder as before from now on: " + e);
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

    /** Частицы i1…i0 (по убыванию) — в запас участка out. Список частиц здесь не меняется; каждая частица — в одном участке. */
    private static void seedsRange(State s, int i0, int i1, SeedChunk out, float dt, float feet, float t, boolean rippleOn, int alpha) {
        int[] q = out.q;
        int n = 0, quads = 0, inside = 0, hitN = 0;
        float[] cam = s.cam, camR = s.camR, camU = s.camU;
        int front = s.grKey;
        for (int i = i1; i >= i0; i--) {
            Seed sd = s.seeds.get(i);
            float u = sd.u;
            sd.age += dt;
            place(sd, u, front);
            if (rippleOn) { // частица входит в поле удержания — по полю идёт кольцо ряби
                byte in = HoldField.inside(sd.px * S, sd.py * S, sd.pz * S) ? (byte) 2 : 1;
                if (sd.fld == 1 && in == 2 && hitN < FIELD_HITS) {
                    out.hit[hitN * 3] = sd.px * S;
                    out.hit[hitN * 3 + 1] = sd.py * S;
                    out.hit[hitN * 3 + 2] = sd.pz * S;
                    hitN++;
                }
                sd.fld = in;
            }
            if (!sd.fl.open(sd.px, sd.py, sd.pz, front)) {
                inside++;
            }
            float ag = (1 - u) * sd.tf; // секунд полёта до места
            // размер по времени до места — как в раскадровке (от LIFE, не от длины своего пути: иначе частица мельчала до
            // точки уже на полпути, Антон 12.12); у излучателя появляется плавно
            float fade = (1 - smooth((ag - 0.35F) / (LIFE - 0.35F))) * smooth(sd.age / 0.2F) * smooth((sd.tf - ag) / 0.25F + 0.2F);
            if (sd.sink) {
                fade *= smooth(ag / 0.25F); // входит в ткань у её поверхности
            }
            if (fade < 0.01F) {
                continue;
            }
            float cr, cg, cb;
            if (u < 1) {
                float k = smooth(ag / 0.5F), m = 0.85F + 0.3F * sd.r;
                cr = Math.min(1, (UUH[0] + (UU[0] - UUH[0]) * k) * m);
                cg = Math.min(1, (UUH[1] + (UU[1] - UUH[1]) * k) * m);
                cb = Math.min(1, (UUH[2] + (UU[2] - UUH[2]) * k) * m);
            } else {
                float m = 0.9F + 0.25F * (0.5F + 0.5F * (float) Math.sin(t * 26 + sd.r * 6));
                cr = Math.min(1, UUH[0] * m);
                cg = Math.min(1, UUH[1] * m);
                cb = Math.min(1, UUH[2] * m);
            }
            float x = CloneRenderer.CENTER_X - S * sd.px, y = feet + S * sd.py, z = CloneRenderer.CENTER_Z - S * sd.pz;
            int kids = ag > 0.2F ? 4 : 1;
            // у места частица сжимается до своей клетки: крупные ждущие кубики сливались в сплошные пятна у кромки печати
            float pw = (float) Math.pow(fade, 0.7) * (sd.szPlace + (1 - sd.szPlace) * smooth(ag / 0.3F));
            if (kids > 1 && sd.kid == null) { // направления трёх крошек у частицы свои и не меняются: косинусы — один раз
                float[] kd = new float[6];
                for (int ch = 1; ch < 4; ch++) {
                    float ang = sd.r * 6.283F + ch * 1.571F;
                    kd[ch * 2 - 2] = (float) Math.cos(ang);
                    kd[ch * 2 - 1] = (float) Math.sin(ang);
                }
                sd.kid = kd;
            }
            for (int ch = 0; ch < kids; ch++) {
                float ox = x, oy = y, oz = z;
                if (ch > 0) { // крошка — не дальше препятствия: занято — остаётся у частицы
                    float k = ag - 0.2F;
                    float ex = sd.kid[ch * 2 - 2] * 0.55F * k, ez = sd.kid[ch * 2 - 1] * 0.55F * k, ey = (ch - 1.5F) * 0.25F * k;
                    if (sd.fl.open(sd.px - ex / S, sd.py + ey / S, sd.pz - ez / S, front)) {
                        ox += ex;
                        oy += ey;
                        oz += ez;
                    }
                }
                // у стенок и под потолком гаснет
                float w = Math.min(1, Math.min(Math.min((ox - CH_X0) / 1.2F, (CH_X1 - ox) / 1.2F), Math.min((oz - CH_Z0) / 1.2F, (CH_Z1 - oz) / 1.2F)));
                w = Math.max(0, Math.min(w, Math.min((CH_Y1 - oy) / 1.6F, (oy - CH_Y0 + 0.2F) / 1.1F)));
                float size = sd.sz * (kids > 1 ? 0.55F : 1) * pw * w;
                if (size < 0.02F) {
                    continue;
                }
                float h = size / 2;
                if (kids == 1) {
                    // три грани кубика, обращённые к камере (как cube3)
                    float x0 = ox - h, x1 = ox + h, y0 = oy - h, y1 = oy + h, z0 = oz - h, z1 = oz + h;
                    float fx = cam[0] > ox ? x1 : x0, fy = cam[1] > oy ? y1 : y0, fz = cam[2] > oz ? z1 : z0;
                    n = quadTo(q, n, fx, y0, z0, fx, y0, z1, fx, y1, z1, fx, y1, z0, rgbA(cr * 0.8F, cg * 0.8F, cb * 0.8F, alpha));
                    n = quadTo(q, n, x0, fy, z0, x1, fy, z0, x1, fy, z1, x0, fy, z1, rgbA(cr, cg, cb, alpha));
                    n = quadTo(q, n, x0, y0, fz, x1, y0, fz, x1, y1, fz, x0, y1, fz, rgbA(cr * 0.9F, cg * 0.9F, cb * 0.9F, alpha));
                    quads += 3;
                } else {
                    float sh = FLAT_SHADE[ch]; // у куба три грани разной яркости: без этого крошки рядом сливались в плоское пятно
                    // одна грань к камере (как flat)
                    float k = h * 1.15F, rx = camR[0] * k, ry = camR[1] * k, rz = camR[2] * k, ux = camU[0] * k, uy = camU[1] * k, uz = camU[2] * k;
                    n = quadTo(q, n, ox - rx - ux, oy - ry - uy, oz - rz - uz, ox + rx - ux, oy + ry - uy, oz + rz - uz, ox + rx + ux, oy + ry + uy, oz + rz + uz,
                            ox - rx + ux, oy - ry + uy, oz - rz + uz, rgbA(cr * sh, cg * sh, cb * sh, alpha));
                    quads++;
                }
            }
        }
        out.n = n;
        out.quads = quads;
        out.inside = inside;
        out.hitN = hitN;
    }

    /** Цвет вершины одним числом, как rgb(), но с прозрачностью из вызова (для потоков: общего qAlpha не читает). */
    private static int rgbA(float r, float g, float b, int alpha) {
        int ir = (int) (Math.min(1, Math.max(0, r)) * 255), ig = (int) (Math.min(1, Math.max(0, g)) * 255), ib = (int) (Math.min(1, Math.max(0, b)) * 255);
        return LE ? alpha << 24 | ib << 16 | ig << 8 | ir : ir << 24 | ig << 16 | ib << 8 | alpha;
    }

    /** Грань — в запас q с места n (те же 16 чисел, что пишет quad()); возвращает новое n. */
    private static int quadTo(int[] q, int n, float ax, float ay, float az, float bx, float by, float bz, float cx, float cy,
                              float cz, float dx, float dy, float dz, int c) {
        q[n] = Float.floatToRawIntBits(ax);
        q[n + 1] = Float.floatToRawIntBits(ay);
        q[n + 2] = Float.floatToRawIntBits(az);
        q[n + 3] = c;
        q[n + 4] = Float.floatToRawIntBits(bx);
        q[n + 5] = Float.floatToRawIntBits(by);
        q[n + 6] = Float.floatToRawIntBits(bz);
        q[n + 7] = c;
        q[n + 8] = Float.floatToRawIntBits(cx);
        q[n + 9] = Float.floatToRawIntBits(cy);
        q[n + 10] = Float.floatToRawIntBits(cz);
        q[n + 11] = c;
        q[n + 12] = Float.floatToRawIntBits(dx);
        q[n + 13] = Float.floatToRawIntBits(dy);
        q[n + 14] = Float.floatToRawIntBits(dz);
        q[n + 15] = c;
        return n + 16;
    }

    /** Три грани кубика, обращённые к камере cam (модель машины). */
    private static void cube3(BufferBuilder buf, float x, float y, float z, float h, float r, float g, float b, float[] cam) {
        float x0 = x - h, x1 = x + h, y0 = y - h, y1 = y + h, z0 = z - h, z1 = z + h;
        float fx = cam[0] > x ? x1 : x0, fy = cam[1] > y ? y1 : y0, fz = cam[2] > z ? z1 : z0;
        quad(buf, fx, y0, z0, fx, y0, z1, fx, y1, z1, fx, y1, z0, r * 0.8F, g * 0.8F, b * 0.8F);
        quad(buf, x0, fy, z0, x1, fy, z0, x1, fy, z1, x0, fy, z1, r, g, b);
        quad(buf, x0, y0, fz, x1, y0, fz, x1, y1, fz, x0, y1, fz, r * 0.9F, g * 0.9F, b * 0.9F);
    }

    /** Для /mrtest: частиц роста в воздухе; итоги: вылетело, встало на место, напечатано до прилёта, внутри напечатанного, без пути. */
    static int debugSeeds(TileReplicator te) {
        State s = STATES.get(te);
        return s == null ? 0 : s.seeds.size();
    }

    static int[] debugGrow(TileReplicator te) {
        State s = STATES.get(te);
        return s == null ? new int[8] : new int[]{s.grSpawned, s.grArrived, s.grLate, s.grInside, s.grNoPath, s.grFly, s.grGrid, s.grSink};
    }


    // =================================================================================================================
    // Мелочи
    // =================================================================================================================

    private static float clamp(float x, float a, float b) {
        return x < a ? a : x > b ? b : x;
    }

    private static float clamp01(float x) {
        return clamp(x, 0, 1);
    }

    static float smooth(float x) {
        x = clamp01(x);
        return x * x * (3 - 2 * x);
    }

    static float hash3(int x, int y, int z) {
        int h = x * 374761393 + y * 668265263 + z * 1274126177;
        h = (h ^ (h >>> 13)) * 1274126177;
        return ((h ^ (h >>> 16)) & 0xFFFFFFFFL) / 4294967296F;
    }

    /** Объёмный шум 0..1 (как в раскадровке). */
    private static float noise(float x, float y, float z) {
        int X = (int) Math.floor(x), Y = (int) Math.floor(y), Z = (int) Math.floor(z);
        float fx = x - X, fy = y - Y, fz = z - Z;
        float sx = fx * fx * (3 - 2 * fx), sy = fy * fy * (3 - 2 * fy), sz = fz * fz * (3 - 2 * fz);
        float a = lerp(lerp(hash3(X, Y, Z), hash3(X + 1, Y, Z), sx), lerp(hash3(X, Y + 1, Z), hash3(X + 1, Y + 1, Z), sx), sy);
        float b = lerp(lerp(hash3(X, Y, Z + 1), hash3(X + 1, Y, Z + 1), sx), lerp(hash3(X, Y + 1, Z + 1), hash3(X + 1, Y + 1, Z + 1), sx), sy);
        return lerp(a, b, sz);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }
}
