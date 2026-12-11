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

    // --- пыль ---
    private static final float LIFE = 2.6F, REFUND = 0.25F, MARG = 0.6F, RING_R = 3.9F;
    /** Внутренность камеры в модели машины (лицо z = 0): пыль не выходит за стекло. */
    private static final float CH_X0 = 1.2F, CH_X1 = 14.8F, CH_Z0 = 1.2F, CH_Z1 = 14.3F, CH_Y0 = 2.4F, CH_Y1 = 29.4F;
    private static final float SUB_DT = 1 / 120F;
    private static final int MAX_DUST = 4000, MAX_SPAWN = 400;

    /** Выставляет отрисовщик машины: проход теней шейдера (там пыль не рождается и не рисуется). */
    static boolean shadow;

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
        int skinCount;
        long built;
        /** Картинка скина была прочитана (иначе — все тексели второго слоя; пересобрать, когда скин загрузится). */
        boolean pixels;
        /** Расчёт не удался: пустая сетка, тело рисуется ровным срезом (повтор через REBUILD_MS). */
        boolean failed;
        /** Кусочки по частям, пока списки OpenGL загружаются порциями (потом null). */
        RevealMesh.Builder[] bs;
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
    /** Из чего сложился худший кадр распада (12.12: первый прогон 5н-1+ — разовый кадр 13,46 мс, журнал не знал, чей). */
    static String dbgWorstWhat = "";
    /** Части текущего кадра, нс: чтение картинки скина, порция списков (обнуляет frameDone). */
    private static long fPixelsNs, fListsNs;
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
    }

    /** Наборы сетки: кожа (с текстурой скина), свечение фронта (сложением), объём погибшего по сторонам (цветом). */
    private static final int SET_SKIN = 0, SET_GLOW = 1, SET_IN_TOP = 2, SET_IN_X = 3, SET_IN_Z = 4, SET_GLOW_IN = 5;

    /** Картинка скина: ARGB, ширина, высота; null — ещё не загружена. */
    private static int[] pixels(ResourceLocation skin, int[] size) {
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
    private static Mesh mesh(CloneSkins.Skin skin, boolean slim) {
        String key = skin.texture + (slim ? "#slim" : "");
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
        nw.fu = CloneRenderer.PRE.submit(() -> {
            if (g != gen) {
                return null; // F3+T до начала
            }
            long t = System.nanoTime();
            Mesh r = compute(px, w0, h0, slim);
            r.cpuNs = System.nanoTime() - t;
            return r;
        });
        WORK.put(key, nw);
        return m;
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
    static void prepare(TileReplicator te, CloneSkins.Skin skin, boolean slim) {
        if (skin == null || shadow || !on()) {
            return;
        }
        long t0 = System.nanoTime();
        mesh(skin, slim);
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
    private static Mesh compute(int[] px, int w, int h, boolean slim) {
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
            cube(bs[vx.part], RevealMesh.key(vx.fv), vx);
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
    private static void cube(RevealMesh.Builder b, int key, V v) {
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
            if (v.inner) {
                b.add(ax == 1 ? SET_IN_TOP : ax == 0 ? SET_IN_X : SET_IN_Z, key, q);
            } else {
                b.add(SET_SKIN, key, q);
            }
            b.add(v.inner ? SET_GLOW_IN : SET_GLOW, key, q);
        }
    }

    // =================================================================================================================
    // Отрисовка тела
    // =================================================================================================================

    /** Состояние машины для распада: скорость фронта, прошлый край, пыль. */
    private static final class State {
        float prevF = Float.NaN, rate, edge = Float.NaN;
        long prevNs;
        boolean dead;
        Mesh mesh;
        final List<Dust> dust = new ArrayList<>();
        long dustNs;
        int spawned;
        /** Для /mrtest: когда последний раз рисовалось тело вокселями (мс), время распада в этом кадре (нс). */
        long lastDrawMs;
        long frameNs;
        /** Части кадра, нс (журнал худшего кадра): сетка (картинка скина, списки), тело, шаг пыли, отрисовка пыли; оторвалось за кадр. */
        long meshNs, bodyNs, glowNs, stepNs, dustDrawNs;
        int frameSpawn;
        /** Для /mrtest: сколько секунд прошло по часам пыли (должно идти вровень с настоящими, кроме паузы игры). */
        double dustClock;
    }

    private static final Map<TileReplicator, State> STATES = new WeakHashMap<>();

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
     */
    static boolean drawBody(TileReplicator te, float f, boolean slim, CloneSkins.Skin skin, boolean dead) {
        if (skin == null) {
            return false;
        }
        long t0 = System.nanoTime();
        State s = state(te);
        Mesh m = shadow ? MESHES.get(skin.texture + (slim ? "#slim" : "")) : mesh(skin, slim);
        long t1 = System.nanoTime();
        s.meshNs += t1 - t0;
        if (m == null || m.failed) { // сетка ещё считается в фоне или грузит списки: этот кадр — ровный срез
            s.frameNs += t1 - t0;
            return false;
        }
        int spawned0 = s.spawned;
        if (s.dead != dead || s.mesh != m) {
            s.dead = dead;
            s.mesh = m;
            s.prevF = s.edge = Float.NaN;
        }
        // скорость фронта (доля в секунду) по самой доле, сглаженно: окно свечения = путь фронта за GLOW_T
        long now = System.nanoTime();
        if (!shadow && !Minecraft.getMinecraft().isGamePaused()) {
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
        float edge = Math.min(1, f + Math.min(0.05F, s.rate * GLOW_T));
        if (!shadow) {
            spawn(te, s, m, edge);
        }
        int kf = RevealMesh.key(f), ke = RevealMesh.key(edge);
        if (f >= 1) {
            kf = ke = RevealMesh.KEYS - 1;
        }
        int shimmer = Shimmer.color(te.getWorld());
        Minecraft.getMinecraft().getTextureManager().bindTexture(dead ? PaleSkins.get(skin.texture) : skin.texture);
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
            if (dead) {
                CloneRenderer.slumpPart(p);
            }
            GlStateManager.enableTexture2D();
            GlStateManager.color(1, 1, 1, 1);
            r.draw(SET_SKIN, 0, ke);
            if (dead) { // тело внутри — цветом отката, затенение по сторонам (цветом: свет при отрисовке тела выключен)
                GlStateManager.disableTexture2D();
                float[] shade = {1F, 0.62F, 0.8F};
                int[] sets = {SET_IN_TOP, SET_IN_X, SET_IN_Z};
                for (int i = 0; i < 3; i++) {
                    GlStateManager.color(inner[0] * shade[i], inner[1] * shade[i], inner[2] * shade[i], 1);
                    r.draw(sets[i], 0, ke);
                }
                GlStateManager.enableTexture2D();
            }
            GlStateManager.popMatrix();
        }
        long tg = System.nanoTime();
        // фронт: воксели, которые фронт уже прошёл, светятся переливом на месте (сложением поверх своих граней)
        if (ke > kf) {
            OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240, 240);
            GlStateManager.disableTexture2D();
            GlStateManager.enableBlend();
            GlStateManager.blendFunc(GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE);
            GlStateManager.depthMask(false);
            GlStateManager.depthFunc(GL11.GL_LEQUAL);
            float t = (now % 100_000_000_000L) / 1e9F;
            float flick = 0.85F + 0.15F * (float) Math.sin(t * 9);
            float g = (dead ? 0.5F : 0.75F) * flick;
            float[] front = lighten(shimmer, 0.35F);
            int mid = kf + Math.max(1, (ke - kf) / 3);
            for (int p = 0; p < 6; p++) {
                RevealMesh r = m.parts[p];
                if (r == null) {
                    continue;
                }
                GlStateManager.pushMatrix();
                if (dead) {
                    CloneRenderer.slumpPart(p);
                }
                // только что пройденные — вполсилы, дальше — полностью (разгорается за ~0,2 с)
                GlStateManager.color(front[0] * g * 0.5F, front[1] * g * 0.5F, front[2] * g * 0.5F, 1);
                r.draw(SET_GLOW, kf + 1, mid);
                if (dead) {
                    r.draw(SET_GLOW_IN, kf + 1, mid);
                }
                GlStateManager.color(front[0] * g, front[1] * g, front[2] * g, 1);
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
            RenderDebug.state(te, "dissolve", (dead ? "decay" : "skin rollback") + " voxels: front " + (int) (f * 100) + "%, glow keys "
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
    }

    /** Поза погибшего по частям: матрица (по столбцам) из CloneRenderer.slump, считается один раз. */
    private static final Map<Integer, float[]> SLUMP = new HashMap<>();

    private static float[] slumpMatrix(int part) {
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
            if (s.dead) {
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
            d.sz = S * m.sz[i];
            d.inner = m.inner[i];
            d.pale = s.dead;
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
        if (shadow) {
            // проход теней шейдерпака идёт перед основным каждый кадр: не трогать часы пыли и итог кадра, иначе
            // основной проход шагает пыль только на промежуток между проходами и пыль почти не стареет (07.12)
            return;
        }
        if (s == null || s.dust.isEmpty()) {
            if (s != null) {
                s.dustNs = System.nanoTime();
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
        float[][] boxes = bodyBoxes(te, feet, s.dead);
        float hT = s.dead ? feet + S * (LO + te.getDecayLeft(partialTicks) * (HI - LO) - RELIEF) : 1e4F;
        int shimmer = Shimmer.color(te.getWorld());
        step(s, dt, feet, boxes, hT);
        long tStep = System.nanoTime();
        s.stepNs += tStep - t0;

        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240, 240);
        GlStateManager.disableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableCull();
        GlStateManager.enableBlend();
        GlStateManager.blendFunc(GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE);
        GlStateManager.depthMask(false);
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
        float[] hot = mixWhite(shimmer, 0.4F), lsh = mixWhite(shimmer, 0.15F);
        float[] o = new float[3];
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
            float gain = (d.inner ? 0.45F : 0.75F) * (0.3F + 0.7F * fade) * (1 + 1.4F * flare) * (d.pale ? 0.5F : 1);
            float cr = (hot[0] + (lsh[0] - hot[0]) * k) * gain, cg = (hot[1] + (lsh[1] - hot[1]) * k) * gain,
                    cb = (hot[2] + (lsh[2] - hot[2]) * k) * gain;
            int kids = a > 0.2F ? 4 : 1;
            for (int ch = 0; ch < kids; ch++) {
                float w = crumb(d, ch, a, boxes, hT, o);
                float size = d.sz * (kids > 1 ? 0.55F : 1) * (float) Math.pow(Math.max(0, fade), 0.7) * w * (d.inner ? 0.8F : 1);
                if (size < 0.02F) {
                    continue;
                }
                cubeColor(buf, o[0], o[1], o[2], size / 2, cr, cg, cb);
            }
        }
        tess.draw();
        GlStateManager.depthMask(true);
        GlStateManager.disableBlend();
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.enableCull();
        GlStateManager.enableLighting();
        GlStateManager.enableTexture2D();
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
        long tEnd = System.nanoTime();
        s.frameNs += tEnd - t0;
        s.dustDrawNs += tEnd - tStep;
        frameDone(te, s);
    }

    /**
     * Итог кадра распада для /mrtest: худший и средний (с 5н-1+ — вместе с порциями загрузки списков сеток). Худший и
     * каждый кадр дольше SLOW_FRAME_NS — с раскладкой по частям: журнал должен называть виновника сам.
     */
    private static void frameDone(TileReplicator te, State s) {
        if (s.frameNs > 0 && !shadow) {
            boolean worst = s.frameNs > dbgWorstNs;
            if (worst || s.frameNs > SLOW_FRAME_NS) {
                String what = String.format("%.2f ms = mesh %.2f (skin image read %.2f, list slice %.2f) + body %.2f (front glow %.2f) + dust step "
                                + "%.2f + dust draw %.2f; dust in air %d, broke off this frame %d, %s", s.frameNs / 1e6, s.meshNs / 1e6,
                        fPixelsNs / 1e6, fListsNs / 1e6, s.bodyNs / 1e6, s.glowNs / 1e6, s.stepNs / 1e6, s.dustDrawNs / 1e6, s.dust.size(),
                        s.frameSpawn, s.dead ? "decay" : "skin");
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
        }
        if (!shadow) {
            s.frameNs = s.meshNs = s.bodyNs = s.glowNs = s.stepNs = s.dustDrawNs = 0;
            s.frameSpawn = 0;
            fPixelsNs = fListsNs = 0;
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
            if (k > 0) {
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
            float y1 = Math.min(b[4], hT);
            if (y1 <= b[1]) {
                continue;
            }
            if (x > b[0] - m && x < b[3] + m && y > b[1] - m && y < y1 + m && z > b[2] - m && z < b[5] + m) {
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
        float x0 = x - h, x1 = x + h, y0 = y - h, y1 = y + h, z0 = z - h, z1 = z + h;
        quad(buf, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1, r, g, b);
        quad(buf, x1, y0, z0, x0, y0, z0, x0, y1, z0, x1, y1, z0, r, g, b);
        quad(buf, x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0, r, g, b);
        quad(buf, x1, y0, z1, x1, y0, z0, x1, y1, z0, x1, y1, z1, r, g, b);
        quad(buf, x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0, r, g, b);
        quad(buf, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1, r, g, b);
    }

    private static void quad(BufferBuilder buf, float ax, float ay, float az, float bx, float by, float bz, float cx, float cy,
                             float cz, float dx, float dy, float dz, float r, float g, float b) {
        buf.pos(ax, ay, az).color(r, g, b, 1F).endVertex();
        buf.pos(bx, by, bz).color(r, g, b, 1F).endVertex();
        buf.pos(cx, cy, cz).color(r, g, b, 1F).endVertex();
        buf.pos(dx, dy, dz).color(r, g, b, 1F).endVertex();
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

    private static float hash3(int x, int y, int z) {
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
