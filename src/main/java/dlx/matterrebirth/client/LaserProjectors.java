package dlx.matterrebirth.client;

import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GLAllocation;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.resources.IReloadableResourceManager;
import org.lwjgl.opengl.GL11;

/**
 * Лазерные проекторы в камере (шаг 5з, раскадровка «Рождение клона», утверждено Антоном 18–20.11): по 2 на каждый из
 * 4 углов. Передние — в гнёздах во внутренних углах передних стоек (выходят по диагонали), задние — в нишах задней
 * стенки (выходят вдоль глубины). Пазы и гнёзда — в модели блока (tools/replicator/gen_models.py), здесь — сами
 * проекторы и лучи. Выдвинутый проектор едет в пазу: у передних угол корпуса сидит в пазу стойки, у задних корпус
 * утоплен в стенку на 0,3 пикселя (Антон 21.11: на штанге проектор «висел в воздухе»), линза снаружи.
 *
 * Поведение — по облику машины, который уже приходит клиенту (свет колец, стадия, текущая стадия, распад):
 * рост начат (или линия роста уже идёт) и стадия ниже кожи — проекторы за 0,3 с выдвигаются по очереди; 0,6 с стоят
 * на стартовой высоте и калибруют лучи на центр площадки (фиксированное время, не по высоте среза: на долгой стадии срез
 * поднимается медленно, и калибровка тянулась секундами — Антон 21.11), дальше ведут лучи по контуру растущего
 * слоя на линии роста (CloneRenderer.laserTarget — в той же системе координат, что срез клона), катаясь по рейке:
 * верхний на 2,4 пикселя выше цели, нижний на 2,4 ниже. Рост — бирюзовые лучи, откат — цвета перелива. Пауза, ожидание
 * UU, диапауза, мало EU — лучи гаснут, линзы «готова», проекторы стоят где были. Кожа, готовый, погибший, корзина, пустая
 * машина без энергии — проекторы встают напротив гнезда и заезжают в него. Возврат в гнёзда — с задержкой 1 с, чтобы
 * скачущее питание не дёргало проекторы туда-обратно.
 *
 * Оптимизация: в покое все 8 проекторов — один готовый список отображения (один вызов на машину); в работе проекторы
 * — один буфер на машину (84 грани вместо 120: без штанг, у задних
 * нет грани в стенке), лучи — один буфер в прозрачном проходе
 * (после UU и стекла, без записи глубины — сквозь корпус не светят); без лучей прозрачный проход для машины не
 * вызывается вовсе. Каждый кадр — без выделения памяти; координаты атласа — раз до F3+T. Ничего не рисуется, когда
 * машина вне экрана:
 * отрисовщик вызывается только для видимых машин.
 */
final class LaserProjectors {

    /** Углы: 0 передний правый, 1 передний левый, 2 задний правый, 3 задний левый (координаты модели, лицо — z = 0). */
    private static final float[] CX = {1.5F, 14.5F, 1.5F, 14.5F}, CZ = {1.5F, 1.5F, 14.5F, 14.5F};
    private static final float[] IN_X = {1, -1, 1, -1}, IN_Z = {1, 1, -1, -1};
    /** Выход из гнезда по x: передние — по диагонали, задние — только вдоль глубины. */
    private static final float[] M_X = {1, -1, 0, 0};
    private static final float DOCK_LO = 6.6F, DOCK_HI = 27.4F;
    private static final float BODY = 0.45F;
    private static final float LENS_W = 0.21F, LENS_H = 0.18F, LENS_D = 0.08F, LENS_AT = 0.509F;
    /**
     * Тайминги (с): выдвижение 0,25 + 0,015 на угол — все снаружи за 0,3 с от начала роста (Антон 21.11: на ускорении
     * выходили, когда скелет уже рос). Калибровка на центр площадки — CALIB после выдвижения, дальше сразу слежение.
     * MOVE_HOLD — сколько после последнего сдвига линии роста она считается идущей (облик с сервера приходит на 0,5 с
     * позже самого роста).
     */
    private static final float EXTEND = 0.25F, STAGGER = 0.015F, DOCK_DELAY = 1.0F, MOVE_HOLD = 0.3F, CALIB = 0.6F;
    /** Конец калибровки от начала выдвижения: последний угол выдвинут, плюс CALIB. */
    private static final float CALIB_END = EXTEND + 3 * STAGGER + CALIB;
    /**
     * Цвет корпуса: в раскадровке side_lower с 9aa4a8 без затенения; в игре грани затенены (0,5–0,8) и стоят за UU и
     * стеклом — 9aa4a8 выходил почти чёрным, поэтому светлее (cdd7d8, как светлая часть паза).
     */
    private static final float BODY_R = 0xcd / 255F, BODY_G = 0xd7 / 255F, BODY_B = 0xd8 / 255F;
    private static final int LENS_OFF = 0x24413F, LENS_READY = 0x3F7C7A, LENS_LIT = 0x8FF0F0;
    private static final int CORE = 0xE8FFFF, HALO = 0x5FD8DC, SPOT = 0x9FF4F4;

    private static int dockedList = -1;
    /**
     * Рабочие массивы отрисовки — общие (всё рисуется в потоке клиента по одной машине), чтобы за кадр не создавать
     * сотни мелких массивов: цель луча, углы линзы, оси луча.
     */
    private static final float[] TARGET = new float[3];
    private static final float[][] LENS_C = new float[8][3];
    private static final float[][] AXES = new float[2][3];
    /** Вершины ромбов пятна: 3 осевые плоскости по 4 вершины, единичный радиус. */
    private static final float[][][] SPOT_TIPS = {
            {{1, 0, 0}, {0, 1, 0}, {-1, 0, 0}, {0, -1, 0}},
            {{0, 1, 0}, {0, 0, 1}, {0, -1, 0}, {0, 0, -1}},
            {{1, 0, 0}, {0, 0, 1}, {-1, 0, 0}, {0, 0, -1}}};

    private LaserProjectors() {
    }

    private static final class Projector {
        float sy, out, wantPrev = Float.NaN;
        final float[] st = new float[3];
        boolean stOk, on;
    }

    private static final class State {
        long last;
        boolean out;
        float since, offFor;
        /** Линия роста: прошлое значение, стадия, сколько секунд не сдвигалась. */
        float prevF = Float.NaN, still = 99;
        int prevStage = -1;
        boolean anyOut;
        boolean anyBeam;
        int beamRgb;
        final Projector[] p = new Projector[8];

        State() {
            for (int i = 0; i < 8; i++) {
                p[i] = new Projector();
                p[i].sy = dock(i);
            }
        }
    }

    private static float dock(int i) {
        return i % 2 == 0 ? DOCK_HI : DOCK_LO;
    }

    private static State state(TileReplicator te) {
        if (!(te.laserState instanceof State)) {
            te.laserState = new State();
        }
        return (State) te.laserState;
    }

    /**
     * Должны ли проекторы быть снаружи: рост начат, стадия ниже кожи, есть энергия, клон не погиб; настройка включена.
     * moving — линия роста идёт прямо сейчас: выдвигаться сразу, не дожидаясь облика с сервера.
     */
    private static boolean wantOut(TileReplicator te, boolean moving) {
        return MRConfig.CLIENT.laserProjectors && te.getStage() < 4 && !te.isDecaying()
                && (moving || te.getLookCurrent() && te.getLookStage() < 4 && te.getLookLight() != BlockReplicator.Light.OFF);
    }

    private static float smooth(float x) {
        x = Math.max(0, Math.min(1, x));
        return x * x * (3 - 2 * x);
    }

    private static float tri(float x) {
        x -= (float) Math.floor(x);
        return x < 0.5F ? x * 2 : 2 - x * 2;
    }

    /** Обновить положения (раз за кадр, в основном проходе). */
    private static void update(TileReplicator te, State s, float partialTicks) {
        long now = System.nanoTime();
        float dt = s.last == 0 ? -1 : (now - s.last) / 1e9F;
        s.last = now;
        boolean snap = !(dt > 0 && dt < 0.25F); // первый кадр или машина долго была вне экрана — сразу на место
        if (snap) {
            dt = 0;
        }
        float f = te.getShownGrowth(partialTicks);
        if (te.getStage() == s.prevStage && !Float.isNaN(s.prevF) && Math.abs(f - s.prevF) > 1e-6F) {
            s.still = 0;
        } else {
            s.still += dt;
        }
        s.prevF = f;
        s.prevStage = te.getStage();
        boolean moving = !snap && s.still < MOVE_HOLD;
        boolean want = wantOut(te, moving);
        if (want) {
            s.offFor = 0;
            if (!s.out) {
                s.out = true;
                s.since = 0;
            }
        } else if (s.out) {
            s.offFor += dt;
            if (snap || s.offFor >= DOCK_DELAY) {
                s.out = false;
            }
        }
        if (s.out) {
            s.since += dt;
            if (snap) {
                s.since = Math.max(s.since, CALIB_END); // машина попала в кадр посреди роста — без калибровки
            }
        }
        BlockReplicator.Light light = te.getLookLight();
        // лучи — пока рост или откат по облику, а также пока линия идёт (облик ещё не пришёл): цвет по откату
        boolean rollback = light == BlockReplicator.Light.ROLLBACK || te.getLookRollback();
        boolean beams = light == BlockReplicator.Light.GROW || light == BlockReplicator.Light.ROLLBACK || moving;
        s.beamRgb = rollback ? Shimmer.color(te.getWorld()) : -1;
        boolean calib = s.out && s.since < CALIB_END; // калибровка: фиксированные 0,6 с после выдвижения
        float t = (te.getWorld().getTotalWorldTime() + partialTicks) / 20F;
        float ky = snap ? 1 : 1 - (float) Math.exp(-dt * 4);
        float[] target = TARGET;
        s.anyOut = false;
        s.anyBeam = false;
        for (int i = 0; i < 8; i++) {
            Projector p = s.p[i];
            int ci = i / 2;
            boolean hi = i % 2 == 0;
            float dock = dock(i);
            float ylo = hi ? DOCK_LO + 1.4F : DOCK_LO, yhi = hi ? DOCK_HI : DOCK_HI - 1.4F;
            float start = hi ? ylo : DOCK_LO;
            float want_y = p.sy;
            boolean hasTarget = false;
            if (s.out) {
                if (snap) {
                    p.out = 1;
                } else if (s.since - ci * STAGGER > 0) {
                    p.out = Math.min(1, p.out + dt / EXTEND);
                }
                if (calib) {
                    want_y = start;
                    if (beams) {
                        target[0] = 8;
                        target[1] = 2.3F;
                        target[2] = 8;
                        hasTarget = true;
                    }
                } else if (beams) {
                    float ph = i + (((i * 0.29F) % 1) * 0.7F + 0.3F * tri(t * 0.75F + i * 0.31F)) / 3.7F;
                    if (CloneRenderer.laserTarget(te, partialTicks, ph, target)) {
                        hasTarget = true;
                        want_y = Math.max(ylo, Math.min(yhi, target[1] + (hi ? 2.4F : -2.4F)));
                    } else {
                        // слоя на линии пока нет (срез ещё не виден, смена стадии): луч там, где был, а если его не
                        // было — в центр площадки; проектор стоит
                        if (p.stOk) {
                            System.arraycopy(p.st, 0, target, 0, 3);
                        } else {
                            target[0] = 8;
                            target[1] = 2.3F;
                            target[2] = 8;
                        }
                        hasTarget = true;
                    }
                }
            } else {
                want_y = dock;
                if (Math.abs(p.sy - dock) < 0.05F) {
                    p.sy = dock;
                    p.out = snap ? 0 : Math.max(0, p.out - dt / EXTEND);
                }
            }
            // по рейке едет только полностью выдвинутый проектор; в гнездо заезжает, только встав напротив него
            if (p.out > 0.98F || snap) {
                // рядом с целью — плотно за линией роста (на ускорении она идёт быстро), далеко (переезд, смена
                // стадии) — быстрее прежнего, но плавно (Антон 21.11: на повышенных скоростях не успевали)
                boolean near = Math.abs(want_y - p.sy) < 4;
                float k = snap ? 1 : 1 - (float) Math.exp(-dt * (near ? 20 : 8));
                if (s.out && calib) {
                    p.sy += (want_y - p.sy) * ky;
                } else {
                    // рядом с целью — ещё и с её скоростью: проектор едет вровень с линией при любой скорости роста
                    if (near && dt > 0 && !Float.isNaN(p.wantPrev)) {
                        p.sy += want_y - p.wantPrev;
                    }
                    p.sy += (want_y - p.sy) * k;
                }
            }
            p.wantPrev = snap ? Float.NaN : want_y;
            p.on = hasTarget && beams && p.out > 0.9F;
            if (p.on) {
                // конец луча — точно на контуре клона на высоте среза в этот кадр (то же сглаженное значение роста,
                // что у отрисовки клона), без своего догоняния: проектор подтягивается за ним
                System.arraycopy(target, 0, p.st, 0, 3);
                p.stOk = true;
                s.anyBeam = true;
            } else {
                p.stOk = false;
            }
            if (p.out > 0 || Math.abs(p.sy - dock) > 0.01F) {
                s.anyOut = true;
            }
        }
        // прозрачный проход вызывается для машины, только пока есть лучи (TileReplicator.shouldRenderInPass)
        te.laserBeams = s.anyBeam;
    }

    // --- основной проход: проекторы ---

    private static final String SIDE_LOWER = "matterrebirth:blocks/replicator_side_lower";
    /** Белая плитка атласа: линзы — цветом вершин (так же, как корпус, — с текстурой и нормалями). */
    static final String WHITE = "matterrebirth:blocks/replicator_white";
    private static boolean reloadHook;
    /** Текстурные координаты: корпус — середина side_lower, белое — середина белой плитки; считаются раз до F3+T. */
    private static float bu0, bv0, bu1, bv1, wu, wv;
    private static boolean spritesOk;

    /**
     * В координатах модели машины (как у RenderReplicator). Как модель блока: текстура атласа блоков, нормали граней,
     * затенение граней (верх 1, низ 0,5, перед и зад 0,8, бока 0,6) и свет машины (без нормалей и текстуры шейдеры
     * рисовали проекторы чёрными — проверка Антона 21.11).
     */
    static void renderSolid(TileReplicator te, float partialTicks) {
        State s = state(te);
        update(te, s, partialTicks);
        Minecraft mc = Minecraft.getMinecraft();
        if (!reloadHook && mc.getResourceManager() instanceof IReloadableResourceManager) {
            reloadHook = true; // F3+T: атлас пересобран — список спящих проекторов собрать заново (в нём координаты атласа)
            ((IReloadableResourceManager) mc.getResourceManager()).registerReloadListener(manager -> {
                spritesOk = false;
                if (dockedList >= 0) {
                    GLAllocation.deleteDisplayLists(dockedList);
                    dockedList = -1;
                }
            });
        }
        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        int light = CloneRenderer.light(te);
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, light & 0xFFFF, light >>> 16);
        mc.getTextureManager().bindTexture(TextureMap.LOCATION_BLOCKS_TEXTURE);
        GlStateManager.enableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableCull(); // как у остальных огней машины (порядок обхода граней не важен)
        GlStateManager.color(1, 1, 1, 1);
        if (!s.anyOut) {
            if (dockedList < 0) {
                sprites(mc);
                dockedList = GLAllocation.generateDisplayLists(1);
                GlStateManager.glNewList(dockedList, GL11.GL_COMPILE);
                Tessellator tess = Tessellator.getInstance();
                BufferBuilder buf = tess.getBuffer();
                buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL);
                for (int i = 0; i < 8; i++) {
                    projector(buf, i, dock(i), 0, LENS_OFF, true);
                }
                tess.draw();
                GlStateManager.glEndList();
            }
            GlStateManager.callList(dockedList); // свет — текущий (lightmap задан выше), в списке его нет
        } else {
            sprites(mc);
            boolean rollback = s.beamRgb >= 0;
            int lit = rollback ? lighten(s.beamRgb, 0.5F) : LENS_LIT;
            Tessellator tess = Tessellator.getInstance();
            BufferBuilder buf = tess.getBuffer();
            buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL);
            for (int i = 0; i < 8; i++) {
                Projector p = s.p[i];
                int lens = p.on ? lit : s.out && p.out > 0.9F ? LENS_READY : LENS_OFF;
                projector(buf, i, p.sy, smooth(p.out), lens, false);
            }
            tess.draw();
        }
        GlStateManager.enableCull();
        GlStateManager.enableLighting();
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
    }

    private static void sprites(Minecraft mc) {
        if (spritesOk) {
            return;
        }
        spritesOk = true;
        TextureAtlasSprite body = mc.getTextureMapBlocks().getAtlasSprite(SIDE_LOWER);
        TextureAtlasSprite white = mc.getTextureMapBlocks().getAtlasSprite(WHITE);
        // корпус 0,9 пикселя модели — столько же текстуры из середины грани (как у элемента модели того же размера)
        bu0 = body.getInterpolatedU(7.55);
        bu1 = body.getInterpolatedU(8.45);
        bv0 = body.getInterpolatedV(7.55);
        bv1 = body.getInterpolatedV(8.45);
        wu = white.getInterpolatedU(8);
        wv = white.getInterpolatedV(8);
    }

    /**
     * Насколько центр проектора отстоит от угла: в гнезде −0,6 (внутри стойки), снаружи 0,15 — корпус в пазу: у передних
     * его угол (0,3 x 0,3) внутри паза стойки, у задних он утоплен в стенку на 0,3; линза снаружи.
     */
    private static float reach(float out) {
        return -0.6F + 0.75F * out;
    }

    /**
     * Корпус и линза одного проектора. docked — в гнезде: только грани, которые видны из камеры (к камере, верх и низ в
     * зазоре гнезда); остальные упираются в стенки гнезда. Выдвинутый задний — без грани, утопленной в стенку.
     */
    private static void projector(BufferBuilder buf, int i, float y, float out, int lensRgb, boolean docked) {
        int ci = i / 2;
        float mx = M_X[ci], ix = IN_X[ci], iz = IN_Z[ci];
        float d = reach(out);
        float x = CX[ci] + mx * d, z = CZ[ci] + iz * d;
        float x0 = x - BODY, x1 = x + BODY, y0 = y - BODY, y1 = y + BODY, z0 = z - BODY, z1 = z + BODY;
        boolean back = mx == 0;
        boolean px = !docked || mx > 0, nx = !docked || mx < 0;
        boolean pz = docked ? iz > 0 : !(back && iz < 0), nz = docked ? iz < 0 : !(back && iz > 0);
        box(buf, x0, y0, z0, x1, y1, z1, BODY_R, BODY_G, BODY_B, px, nx, pz, nz);
        // линза на ребре к центру камеры: местная ось z — к (ix, iz), ось x — поперёк
        float r2 = (float) Math.sqrt(0.5);
        float fzx = ix * r2, fzz = iz * r2, fxx = iz * r2, fxz = -ix * r2;
        float lr = (lensRgb >> 16 & 255) / 255F, lg = (lensRgb >> 8 & 255) / 255F, lb = (lensRgb & 255) / 255F;
        float[][] c = LENS_C;
        for (int k = 0; k < 8; k++) {
            float lx = (k & 1) == 0 ? -LENS_W : LENS_W, ly = (k & 2) == 0 ? -LENS_H : LENS_H, lz = LENS_AT + ((k & 4) == 0 ? -LENS_D : LENS_D);
            c[k][0] = x + lx * fxx + lz * fzx;
            c[k][1] = y + ly;
            c[k][2] = z + lx * fxz + lz * fzz;
        }
        white(buf, c[4], c[5], c[7], c[6], lr, lg, lb, fzx, 0, fzz);                                 // перед
        white(buf, c[1], c[3], c[7], c[5], lr * 0.7F, lg * 0.7F, lb * 0.7F, fxx, 0, fxz);             // бок +x
        white(buf, c[0], c[4], c[6], c[2], lr * 0.7F, lg * 0.7F, lb * 0.7F, -fxx, 0, -fxz);           // бок −x
        white(buf, c[2], c[6], c[7], c[3], lr, lg, lb, 0, 1, 0);                                     // верх
        white(buf, c[0], c[1], c[5], c[4], lr * 0.5F, lg * 0.5F, lb * 0.5F, 0, -1, 0);                // низ
    }

    /** Корпус: верх и низ всегда, бока — по флагам; текстура side_lower, притушенная цветом корпуса. */
    private static void box(BufferBuilder buf, float x0, float y0, float z0, float x1, float y1, float z1, float r, float g, float b,
                            boolean px, boolean nx, boolean pz, boolean nz) {
        tex(buf, x0, y1, z0, x0, y1, z1, x1, y1, z1, x1, y1, z0, r, g, b, 0, 1, 0);
        tex(buf, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1, r * 0.5F, g * 0.5F, b * 0.5F, 0, -1, 0);
        if (pz) {
            tex(buf, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1, r * 0.8F, g * 0.8F, b * 0.8F, 0, 0, 1);
        }
        if (nz) {
            tex(buf, x1, y0, z0, x0, y0, z0, x0, y1, z0, x1, y1, z0, r * 0.8F, g * 0.8F, b * 0.8F, 0, 0, -1);
        }
        if (px) {
            tex(buf, x1, y0, z1, x1, y0, z0, x1, y1, z0, x1, y1, z1, r * 0.6F, g * 0.6F, b * 0.6F, 1, 0, 0);
        }
        if (nx) {
            tex(buf, x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0, r * 0.6F, g * 0.6F, b * 0.6F, -1, 0, 0);
        }
    }

    /** Грань корпуса по четырём вершинам a, b, c, d (без промежуточных массивов). */
    private static void tex(BufferBuilder buf, float ax, float ay, float az, float bx, float by, float bz,
                            float cx, float cy, float cz, float dx, float dy, float dz, float r, float g, float bl,
                            float nx, float ny, float nz) {
        buf.pos(ax, ay, az).tex(bu0, bv1).color(r, g, bl, 1F).normal(nx, ny, nz).endVertex();
        buf.pos(bx, by, bz).tex(bu1, bv1).color(r, g, bl, 1F).normal(nx, ny, nz).endVertex();
        buf.pos(cx, cy, cz).tex(bu1, bv0).color(r, g, bl, 1F).normal(nx, ny, nz).endVertex();
        buf.pos(dx, dy, dz).tex(bu0, bv0).color(r, g, bl, 1F).normal(nx, ny, nz).endVertex();
    }

    private static void white(BufferBuilder buf, float[] a, float[] b, float[] c, float[] d, float r, float g, float bl,
                              float nx, float ny, float nz) {
        buf.pos(a[0], a[1], a[2]).tex(wu, wv).color(r, g, bl, 1F).normal(nx, ny, nz).endVertex();
        buf.pos(b[0], b[1], b[2]).tex(wu, wv).color(r, g, bl, 1F).normal(nx, ny, nz).endVertex();
        buf.pos(c[0], c[1], c[2]).tex(wu, wv).color(r, g, bl, 1F).normal(nx, ny, nz).endVertex();
        buf.pos(d[0], d[1], d[2]).tex(wu, wv).color(r, g, bl, 1F).normal(nx, ny, nz).endVertex();
    }

    // --- прозрачный проход: лучи ---

    /** Лучи всех проекторов машины одним буфером: стержень и ореол крест-накрест, пятно на конце; полная яркость. */
    static void renderBeams(TileReplicator te, float partialTicks) {
        if (!(te.laserState instanceof State) || !((State) te.laserState).anyBeam) {
            return;
        }
        State s = (State) te.laserState;
        int haloRgb = s.beamRgb >= 0 ? s.beamRgb : HALO;
        int coreRgb = s.beamRgb >= 0 ? lighten(s.beamRgb, 0.85F) : CORE;
        int spotRgb = s.beamRgb >= 0 ? lighten(s.beamRgb, 0.4F) : SPOT;
        float t = (te.getWorld().getTotalWorldTime() + partialTicks) / 20F;

        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240F, 240F);
        GlStateManager.disableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableCull();
        GlStateManager.disableAlpha();
        GlStateManager.enableBlend();
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE);
        GlStateManager.depthMask(false);
        GlStateManager.shadeModel(GL11.GL_SMOOTH);

        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
        for (int i = 0; i < 8; i++) {
            Projector p = s.p[i];
            if (!p.on) {
                continue;
            }
            int ci = i / 2;
            float d = reach(smooth(p.out));
            // начало луча — центр линзы: (0,36; 0,36) от центра корпуса к центру камеры
            float ox = CX[ci] + M_X[ci] * d + IN_X[ci] * 0.36F, oy = p.sy, oz = CZ[ci] + IN_Z[ci] * d + IN_Z[ci] * 0.36F;
            float fl = 0.85F + 0.15F * (float) Math.sin(t * 31 + i * 1.7F);
            beam(buf, ox, oy, oz, p.st, coreRgb, 0.035F, 0.95F * fl, haloRgb, 0.2F, 0.22F * fl);
            spot(buf, p.st, spotRgb, 0.65F * (1.1F + 0.25F * (float) Math.sin(t * 23 + i)) / 1.1F, 0.9F * fl);
        }
        tess.draw();

        GlStateManager.shadeModel(GL11.GL_FLAT);
        GlStateManager.depthMask(true);
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.disableBlend();
        GlStateManager.enableAlpha();
        GlStateManager.enableCull();
        GlStateManager.enableLighting();
        GlStateManager.enableTexture2D();
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
    }

    /** Стержень (2 квада крест-накрест) и ореол (по 2 полуквада в каждой плоскости, к краю гаснет). */
    private static void beam(BufferBuilder buf, float ox, float oy, float oz, float[] e, int coreRgb, float cr, float ca,
                             int haloRgb, float hr, float ha) {
        float dx = e[0] - ox, dy = e[1] - oy, dz = e[2] - oz;
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 0.01F) {
            return;
        }
        dx /= len;
        dy /= len;
        dz /= len;
        // a = d × up (или × x, если луч почти вертикален), b = d × a
        float ax, ay, az;
        if (Math.abs(dy) > 0.95F) {
            ax = 0;
            ay = dz;
            az = -dy;
        } else {
            ax = -dz;
            ay = 0;
            az = dx;
        }
        float al = (float) Math.sqrt(ax * ax + ay * ay + az * az);
        ax /= al;
        ay /= al;
        az /= al;
        float[][] axes = AXES;
        axes[0][0] = ax;
        axes[0][1] = ay;
        axes[0][2] = az;
        axes[1][0] = dy * az - dz * ay;
        axes[1][1] = dz * ax - dx * az;
        axes[1][2] = dx * ay - dy * ax;
        float hR = (haloRgb >> 16 & 255) / 255F, hG = (haloRgb >> 8 & 255) / 255F, hB = (haloRgb & 255) / 255F;
        float cR = (coreRgb >> 16 & 255) / 255F, cG = (coreRgb >> 8 & 255) / 255F, cB = (coreRgb & 255) / 255F;
        for (float[] v : axes) {
            for (int sgn = -1; sgn <= 1; sgn += 2) {
                float vx = v[0] * hr * sgn, vy = v[1] * hr * sgn, vz = v[2] * hr * sgn;
                buf.pos(ox, oy, oz).color(hR, hG, hB, ha).endVertex();
                buf.pos(e[0], e[1], e[2]).color(hR, hG, hB, ha).endVertex();
                buf.pos(e[0] + vx, e[1] + vy, e[2] + vz).color(hR, hG, hB, 0F).endVertex();
                buf.pos(ox + vx, oy + vy, oz + vz).color(hR, hG, hB, 0F).endVertex();
            }
            float vx = v[0] * cr, vy = v[1] * cr, vz = v[2] * cr;
            buf.pos(ox - vx, oy - vy, oz - vz).color(cR, cG, cB, ca).endVertex();
            buf.pos(e[0] - vx, e[1] - vy, e[2] - vz).color(cR, cG, cB, ca).endVertex();
            buf.pos(e[0] + vx, e[1] + vy, e[2] + vz).color(cR, cG, cB, ca).endVertex();
            buf.pos(ox + vx, oy + vy, oz + vz).color(cR, cG, cB, ca).endVertex();
        }
    }

    /** Пятно на конце луча: три ромба в осевых плоскостях, ярко в центре и гаснет к вершинам (виден с любой стороны). */
    private static void spot(BufferBuilder buf, float[] c, int rgb, float r, float a) {
        float cr = (rgb >> 16 & 255) / 255F, cg = (rgb >> 8 & 255) / 255F, cb = (rgb & 255) / 255F;
        for (float[][] tips : SPOT_TIPS) {
            for (int k = 0; k < 4; k++) {
                float[] p = tips[k], q = tips[(k + 1) % 4];
                buf.pos(c[0], c[1], c[2]).color(cr, cg, cb, a).endVertex();
                buf.pos(c[0] + p[0] * r, c[1] + p[1] * r, c[2] + p[2] * r).color(cr, cg, cb, 0F).endVertex();
                buf.pos(c[0] + q[0] * r, c[1] + q[1] * r, c[2] + q[2] * r).color(cr, cg, cb, 0F).endVertex();
                buf.pos(c[0], c[1], c[2]).color(cr, cg, cb, a).endVertex();
            }
        }
    }

    private static int lighten(int rgb, float k) {
        int r = rgb >> 16 & 255, g = rgb >> 8 & 255, b = rgb & 255;
        r += Math.round((255 - r) * k);
        g += Math.round((255 - g) * k);
        b += Math.round((255 - b) * k);
        return r << 16 | g << 8 | b;
    }
}
