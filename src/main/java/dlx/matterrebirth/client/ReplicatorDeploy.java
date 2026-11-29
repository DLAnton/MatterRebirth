package dlx.matterrebirth.client;

import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumParticleTypes;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.lwjgl.opengl.GL11;

/**
 * 5и: развёртывание машины при сборке — раскадровка «Рождение клона» v28, вариант «Ламели» (Антон 29.11). Все времена
 * и размеры — из раскадровки (cinematic/v28-src/play28.js, assemble), в пикселях модели (1/16 блока), лицо — z = 0.
 * <p>
 * Только что собранная машина закрыта: лицо и бока закрывают по 16 ламелей 15,98 x 2 с текстурой корпуса (машина
 * выглядит как два конструкционных блока). Швы между ламелями вспыхивают бегущей волной, из них идёт пар; каждая
 * ламель на петле у кромки откидывается полкой, полки съезжают в пачку; крышка паза (полоса пояса между швами)
 * углубляется на 0,1 и уезжает за обшивку, пачка задвигается в паз (фасад — в плиту крышки, бока — в основание),
 * крышка возвращается. За ламелями с самого начала стоит стекло камеры (модель блока): откидываясь, они его открывают
 * (Антон 29.11: жёсткое стекло, выезжающее из крыши, — против логики). Потом загораются кольца, контакты портов по
 * одному, по стеклу проходит отблеск, на экранчике с морганием загораются лампочки (их рисует RenderReplicator.drawScreen).
 * Тряска машины из раскадровки в игре не делается: модель блока трясти нельзя.
 * <p>
 * Пока идёт закрытая фаза (до DEPLOY_MODEL_END), модель блока — без UU и полос поясов, где ходят крышки
 * (ReplicatorBakedModel); полосы рисует этот класс — и ещё немного после того, как чанк пересобран обычной моделью
 * (TileReplicator.deployClosedLook; полосы чуть глубже граней модели, поэтому та их перекрывает). Здесь от стекла —
 * только отблеск по нему.
 * Рисуется только 7 секунд после сборки; потом не стоит ничего.
 * Атлас блоков, нормали, свет снаружи машины (outsideLight); затенение граней по сторонам света — только без шейдеров.
 */
public final class ReplicatorDeploy {

    private ReplicatorDeploy() {
    }

    /** Ламели стоят на O перед гранью (не спорят с ней в глубине). */
    private static final float O = 0.06F;
    /**
     * Грани с ламелями: 0 лицо (z = 0), 1 бок x = 16, 2 бок x = 0. Местные оси грани: начало OR, ось a (вправо, если
     * смотреть на грань снаружи) AX, наружу NX; y — вверх.
     */
    private static final float[][] OR = {{16, 0, -O}, {16 + O, 0, 16}, {-O, 0, 0}};
    private static final float[][] AX = {{-1, 0, 0}, {0, 0, -1}, {0, 0, 1}};
    private static final float[][] NX = {{0, 0, -1}, {1, 0, 0}, {-1, 0, 0}};
    /** Паз: лицо — в плите крышки (y 30,02..31,48), бока — в основании (0,52..1,98); глубина 2,24; ход крышки 1,48. */
    private static final float[] SLOT_Y0 = {30.02F, 0.52F, 0.52F}, SLOT_Y1 = {31.48F, 1.98F, 1.98F};
    private static final float SLOT_D = 2.24F, COVER_DY = 1.48F;
    /** Щель в полу (лицо) или потолке (бока) паза, по которой крышка уходит за обшивку. */
    private static final float SLIT0 = 0.04F, SLIT1 = 0.16F;

    private static final String CASING = "matterrebirth:blocks/replicator_casing";
    private static final String SIDE_UPPER = "matterrebirth:blocks/replicator_side_upper";
    private static final String SIDE_LOWER = "matterrebirth:blocks/replicator_side_lower";

    /** Серый шва корпуса c0c8c9 — кромки ламелей и стенки паза (два серых машины, Антон 20.11). */
    private static final float SEAM_R = 0xC0 / 255F, SEAM_G = 0xC8 / 255F, SEAM_B = 0xC9 / 255F;
    /** Контакты порта: тексели 13..14 и 17..18 картинки 32x32, порядок загорания и цвета — как в gen_ic2.port. */
    private static final int[][] PIN_XY = {{13, 13}, {17, 13}, {13, 17}, {17, 17}};
    private static final int[] PIN_LIT = {0x40A5A6, 0xE8C83A, 0xA04CC0, 0x8A9293};
    private static final int PIN_GREY = 0x5A6162;

    // --- времена (с от сборки) ---

    /** Начало откидывания ламелей грани: лицо 0,75, бока 0,9. */
    private static float base(int fi) {
        return fi == 0 ? 0.75F : 0.9F;
    }

    private static float tV(int fi) {   // крышка паза открывается
        return base(fi) + 0.695F;
    }

    private static float tS(int fi) {   // полки съезжаются в пачку
        return tV(fi) + 0.4F;
    }

    private static float tI(int fi) {   // пачка задвигается в паз
        return tS(fi) + 0.85F;
    }

    private static float tC(int fi) {   // крышка закрывается
        return tI(fi) + 0.42F;
    }

    static float smooth(float x) {
        x = x < 0 ? 0 : x > 1 ? 1 : x;
        return x * x * (3 - 2 * x);
    }

    private static float lerp(float a, float b, float k) {
        return a + (b - a) * k;
    }

    /** Лампочка загорается с морганием: 3 вспышки по 0,07 с, с 0,42 с — ровно (раскадровка, blinkOn). */
    static boolean blinkOn(float t, float t0) {
        if (t < t0) {
            return false;
        }
        float a = t - t0;
        return a >= 0.42F || (int) Math.floor(a / 0.07F) % 2 == 0;
    }

    /** Вспышка колец пола и излучателя при включении (4,5..5,0 с): множитель яркости ореола. */
    static float ringFlash(float t) {
        return t >= 4.5F && t < 5F ? 1 + 2 * 0.35F * (1 - (t - 4.5F) / 0.5F) : 1;
    }

    // --- затенение и геометрия ---

    private static boolean swapXZ, noShade;
    private static float sr, sg, sb, sa;

    /**
     * Затенение грани по нормали в координатах модели, как у модели блока (по сторонам света мира). С пакетом шейдеров
     * его нет: модель блока шейдер затеняет сам, и наше затенение легло бы вторым — ламели и крышки выходили темнее
     * корпуса (видео Антона 29.11).
     */
    private static float shade(float nx, float ny, float nz) {
        if (noShade) {
            return 1;
        }
        float wx = swapXZ ? 0.8F : 0.6F, wz = swapXZ ? 0.6F : 0.8F;
        return nx * nx * wx + nz * nz * wz + ny * ny * (ny > 0 ? 1 : 0.5F);
    }

    /**
     * Четырёхугольник с нормалью n: порядок вершин разворачивается так, чтобы лицевая сторона смотрела по n
     * (отсечение задних граней включено: торцы паза лежат в плоскостях боков машины и видны только изнутри паза).
     */
    private static void quad(BufferBuilder buf, float[][] p, float[][] uv, float[] col, float[] n) {
        float ux = p[1][0] - p[0][0], uy = p[1][1] - p[0][1], uz = p[1][2] - p[0][2];
        float vx = p[2][0] - p[0][0], vy = p[2][1] - p[0][1], vz = p[2][2] - p[0][2];
        float dot = (uy * vz - uz * vy) * n[0] + (uz * vx - ux * vz) * n[1] + (ux * vy - uy * vx) * n[2];
        for (int k = 0; k < 4; k++) {
            int i = dot >= 0 ? k : (4 - k) % 4;
            float c = col[i];
            buf.pos(p[i][0], p[i][1], p[i][2]).tex(uv[i][0], uv[i][1]).color(c * sr, c * sg, c * sb, sa)
                    .normal(n[0], n[1], n[2]).endVertex();
        }
    }

    private static final float[][] P = new float[4][3], UV = new float[4][2];
    private static final float[] COL = new float[4], N = new float[3];

    private static void setP(int i, float x, float y, float z) {
        P[i][0] = x;
        P[i][1] = y;
        P[i][2] = z;
    }

    private static void setUv(int i, float u, float v) {
        UV[i][0] = u;
        UV[i][1] = v;
    }

    private static void setN(float x, float y, float z) {
        N[0] = x;
        N[1] = y;
        N[2] = z;
    }

    private static void tint(float r, float g, float b, float a) {
        sr = r;
        sg = g;
        sb = b;
        sa = a;
    }

    /** Точка грани fi в координатах модели: a вдоль грани (как у facePt раскадровки), y, dep вглубь от плоскости грани. */
    private static void facePt(float[] out, int fi, float a, float y, float dep) {
        if (fi == 0) {
            out[0] = a;
            out[1] = y;
            out[2] = dep;
        } else if (fi == 1) {
            out[0] = 16 - dep;
            out[1] = y;
            out[2] = a;
        } else {
            out[0] = dep;
            out[1] = y;
            out[2] = a;
        }
    }

    /**
     * Свет граней корпуса — снаружи машины, как у граней модели блока на её границе: наибольший у соседей обеих частей
     * по четырём сторонам. Свет внутри камеры (CloneRenderer.light, с подсветкой не ниже 8) делал ламели и стекло
     * темнее модели (видео Антона 29.11), а ночью светлее.
     */
    private static int outsideLight(TileReplicator te) {
        World w = te.getWorld();
        BlockPos p = te.getPos();
        int sky = 0, block = 0;
        for (int dy = 0; dy < 2; dy++) {
            BlockPos q = p.up(dy);
            for (EnumFacing f : EnumFacing.HORIZONTALS) {
                int c = w.getCombinedLight(q.offset(f), 0);
                sky = Math.max(sky, c >>> 16);
                block = Math.max(block, c & 0xFFFF);
            }
        }
        return sky << 16 | block;
    }

    // --- основной проход ---

    /** Ламели, паз, крышки, полосы поясов, контакты портов; потом сложением — швы и вспышки контактов. */
    static void renderSolid(TileReplicator te, IBlockState state, float t, boolean closed) {
        Minecraft mc = Minecraft.getMinecraft();
        TextureMap atlas = mc.getTextureMapBlocks();
        EnumFacing facing = state.getValue(BlockReplicator.FACING);
        swapXZ = facing.getAxis() == EnumFacing.Axis.X;
        noShade = RenderReplicator.shaderPackInUse();
        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        int light = outsideLight(te);
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, light & 0xFFFF, light >>> 16);
        mc.getTextureManager().bindTexture(TextureMap.LOCATION_BLOCKS_TEXTURE);
        GlStateManager.enableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.enableCull();
        GlStateManager.color(1, 1, 1, 1);
        TextureAtlasSprite white = atlas.getAtlasSprite(LaserProjectors.WHITE);
        float wu = white.getInterpolatedU(8), wv = white.getInterpolatedV(8);

        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL);
        if (closed) {
            TextureAtlasSprite casing = atlas.getAtlasSprite(CASING);
            for (int fi = 0; fi < 3; fi++) {
                slats(buf, fi, t, casing, wu, wv);
                if (t < tC(fi) + 0.45F) {
                    groove(buf, fi, wu, wv);
                }
                cover(buf, fi, t, atlas.getAtlasSprite(fi == 0 ? SIDE_UPPER : SIDE_LOWER));
            }
        }
        int lit = litPins(t);
        if (lit < 4) {
            pins(buf, lit, wu, wv);
        }
        tess.draw();

        // сложением: швы и вспышки загорающихся контактов
        GlStateManager.disableTexture2D();
        GlStateManager.disableCull();
        GlStateManager.enableBlend();
        GlStateManager.blendFunc(GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE);
        GlStateManager.depthMask(false);
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
        int n = 0;
        if (closed) {
            n += seams(buf, t);
        }
        n += pinFlash(buf, t, lit);
        if (n > 0) {
            tess.draw();
        } else {
            buf.finishDrawing();
        }
        GlStateManager.depthMask(true);
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.disableBlend();
        GlStateManager.enableTexture2D();
        GlStateManager.enableCull();
        GlStateManager.enableLighting();
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
        if (RenderDebug.on()) {
            RenderDebug.state(te, "deploy", stageName(t) + ", pins " + lit + "/4");
        }
    }

    /** Для журнала: что сейчас идёт (по раскадровке). */
    private static String stageName(float t) {
        if (t < base(0) - 0.55F) {
            return "closed";
        }
        if (t < base(0)) {
            return "seams";
        }
        if (t < tS(0)) {
            return "slats out";
        }
        if (t < tI(0)) {
            return "stack";
        }
        if (t < tC(2) + 0.45F) {
            return "into slot";
        }
        if (t < TileReplicator.DEPLOY_MODEL_END) {
            return "open";
        }
        return t < 5.35F ? "rings, pins, sweep" : "lamps";
    }

    private static final float[] Q = new float[3];

    /** Ламель j грани fi: коробка 15,98 x 2 x 0,05; петля у кромки, поворот полкой, съезд в пачку и в паз. */
    private static void slats(BufferBuilder buf, int fi, float t, TextureAtlasSprite casing, float wu, float wv) {
        boolean up = fi == 0;
        float tR = base(fi), gone = tC(fi) + 0.45F;
        if (t > gone) {
            return;
        }
        float k = smooth((t - tS(fi)) / 0.8F), sink = smooth((t - tI(fi)) / 0.4F) * (up ? 2.265F : 2.215F);
        for (int j = 0; j < 16; j++) {
            float sy0 = 2 * j, sy1 = sy0 + 2;
            float rs = tR + (up ? 15 - j : j) * 0.015F;
            float r = smooth((t - rs) / 0.45F);
            float th = (up ? 1 : -1) * r * (float) Math.PI / 2, c = (float) Math.cos(th), s = (float) Math.sin(th);
            float hy = up ? sy0 : sy1, hz = up ? 0.025F : -0.025F;
            float yf = up ? 31.40F - (15 - j) * 0.085F : 0.6F + j * 0.085F;
            float gy = lerp(hy, yf, k), gz = hz - sink;
            float my = up ? 1 : -1, mz = up ? -0.025F : 0.025F;
            int half = j / 8;
            for (int f = 0; f < 6; f++) {
                // местные грани коробки: 0 +z (наружу, текстура), 1 −z (внутрь, текстура), 2 +x, 3 −x, 4 +y, 5 −y (кромки)
                for (int q = 0; q < 4; q++) {
                    float lx, ly, lz;
                    int sx = (q == 1 || q == 2) ? 1 : -1, sy = q >= 2 ? 1 : -1;
                    if (f < 2) {
                        lx = 7.99F * sx;
                        ly = sy;
                        lz = f == 0 ? 0.025F : -0.025F;
                    } else if (f < 4) {
                        lx = f == 2 ? 7.99F : -7.99F;
                        ly = sy;
                        lz = 0.025F * sx;
                    } else {
                        lx = 7.99F * sx;
                        ly = f == 4 ? 1 : -1;
                        lz = 0.025F * sy;
                    }
                    if (f < 2) {
                        float yy = ly < 0 ? sy0 : sy1;
                        setUv(q, casing.getInterpolatedU(8 + lx), casing.getInterpolatedV(16 - (yy - 16 * half)));
                    } else {
                        setUv(q, wu, wv);
                    }
                    // в группе петли: сдвиг сетки, поворот вокруг местной x, сдвиг группы
                    float py = my + ly, pz = mz + lz;
                    float ry = py * c - pz * s, rz = py * s + pz * c;
                    toModel(Q, fi, 8 + lx, gy + ry, gz + rz);
                    setP(q, Q[0], Q[1], Q[2]);
                }
                float nlx = f == 2 ? 1 : f == 3 ? -1 : 0, nly0 = f == 4 ? 1 : f == 5 ? -1 : 0, nlz0 = f == 0 ? 1 : f == 1 ? -1 : 0;
                float nly = nly0 * c - nlz0 * s, nlz = nly0 * s + nlz0 * c;
                float nx = AX[fi][0] * nlx + NX[fi][0] * nlz, nz = AX[fi][2] * nlx + NX[fi][2] * nlz;
                setN(nx, nly, nz);
                float sh = shade(nx, nly, nz);
                COL[0] = COL[1] = COL[2] = COL[3] = sh;
                if (f < 2) {
                    tint(1, 1, 1, 1);
                } else {
                    tint(SEAM_R, SEAM_G, SEAM_B, 1);
                }
                quad(buf, P, UV, COL, N);
            }
        }
    }

    /** Местные координаты грани fi (lx вдоль a, ly вверх, lz наружу) → модель. */
    private static void toModel(float[] out, int fi, float lx, float ly, float lz) {
        float[] o = OR[fi], a = AX[fi], n = NX[fi];
        out[0] = o[0] + a[0] * lx + n[0] * lz;
        out[1] = ly;
        out[2] = o[2] + a[2] * lx + n[2] * lz;
    }

    /**
     * Паз во всю ширину грани: дно, торцы (в плоскостях боков машины, видны только изнутри), пол и потолок со щелью для
     * крышки, полость за щелью. Серый шва с затенением граней, вглубь темнее (до половины у дна).
     */
    private static void groove(BufferBuilder buf, int fi, float wu, float wv) {
        float y0 = SLOT_Y0[fi], y1 = SLOT_Y1[fi], d = SLOT_D;
        boolean slitLow = fi == 0; // у лица щель в полу паза (крышка уходит вниз), у боков — в потолке
        tint(SEAM_R, SEAM_G, SEAM_B, 1);
        for (int q = 0; q < 4; q++) {
            setUv(q, wu, wv);
        }
        float[] out = NX[fi];
        // дно
        wall(buf, fi, 0, 16, y0, y1, d, d, out[0], 0, out[2], 1, 1, 'b');
        // торцы: у a = 0 смотрят в +a, у a = 16 — в −a (в координатах модели a — это x у лица и z у боков)
        float ax = fi == 0 ? 1 : 0, az = fi == 0 ? 0 : 1;
        wall(buf, fi, 0, 0, y0, y1, 0, d, ax, 0, az, 0, 1, 'e');
        wall(buf, fi, 16, 16, y0, y1, 0, d, -ax, 0, -az, 0, 1, 'e');
        // пол (смотрит вверх) и потолок (вниз)
        if (slitLow) {
            lid(buf, fi, y0, 0, SLIT0, 1);
            lid(buf, fi, y0, SLIT1, d, 1);
            lid(buf, fi, y1, 0, d, -1);
        } else {
            lid(buf, fi, y0, 0, d, 1);
            lid(buf, fi, y1, 0, SLIT0, -1);
            lid(buf, fi, y1, SLIT1, d, -1);
        }
        // полость за щелью: две стенки по ходу крышки
        float c0 = slitLow ? y0 - COVER_DY : y1, c1 = slitLow ? y0 : y1 + COVER_DY;
        wall(buf, fi, 0, 16, c0, c1, SLIT1, SLIT1, out[0], 0, out[2], 1, 1, 'c');
        wall(buf, fi, 0, 16, c0, c1, SLIT0, SLIT0, -out[0], 0, -out[2], 1, 1, 'c');
    }

    /** Вертикальная стенка паза: от (a0, dep0) до (a1, dep1), y0..y1; глубина в долях паза — затемнение. */
    private static void wall(BufferBuilder buf, int fi, float a0, float a1, float y0, float y1, float dep0, float dep1,
                             float nx, float ny, float nz, float k0, float k1, char kind) {
        facePt(P[0], fi, a0, y0, dep0);
        facePt(P[1], fi, a1, y0, dep1);
        facePt(P[2], fi, a1, y1, dep1);
        facePt(P[3], fi, a0, y1, dep0);
        setN(nx, ny, nz);
        float sh = shade(nx, ny, nz);
        if (kind == 'c') {
            sh *= 0.5F; // полость за обшивкой — тёмная, видна только сквозь щель
        }
        float d0 = kind == 'e' ? dep0 / SLOT_D : 1, d1 = kind == 'e' ? dep1 / SLOT_D : 1;
        COL[0] = COL[3] = sh * (1 - 0.5F * d0);
        COL[1] = COL[2] = sh * (1 - 0.5F * d1);
        quad(buf, P, UV, COL, N);
    }

    /** Пол (ny = 1) или потолок (ny = −1) паза на высоте y от глубины t0 до t1. */
    private static void lid(BufferBuilder buf, int fi, float y, float t0, float t1, float ny) {
        facePt(P[0], fi, 0, y, t0);
        facePt(P[1], fi, 16, y, t0);
        facePt(P[2], fi, 16, y, t1);
        facePt(P[3], fi, 0, y, t1);
        setN(0, ny, 0);
        float sh = ny > 0 ? 1 : 0.5F;
        COL[0] = COL[1] = sh * (1 - 0.5F * t0 / SLOT_D);
        COL[2] = COL[3] = sh * (1 - 0.5F * t1 / SLOT_D);
        quad(buf, P, UV, COL, N);
    }

    /**
     * Крышка паза — кусок грани пояса (та же текстура и развёртка): углубляется на 0,1, уезжает за обшивку (лицо — вниз,
     * бока — вверх), после въезда пачки возвращается. Вокруг неё — неподвижные полосы той же грани (модель блока их на
     * время развёртывания не рисует).
     */
    private static void cover(BufferBuilder buf, int fi, float t, TextureAtlasSprite tex) {
        float a = t - tV(fi), b = t - tC(fi);
        float rc = smooth(a / 0.12F) * (1 - smooth((b - 0.28F) / 0.12F));
        float sl = smooth((a - 0.12F) / 0.28F) * (1 - smooth(b / 0.28F));
        float k = 0.012F - 0.112F * rc, dy = (fi == 0 ? -COVER_DY : COVER_DY) * sl;
        float y0 = SLOT_Y0[fi], y1 = SLOT_Y1[fi];
        float bandLo = fi == 0 ? 30 : 0, bandHi = fi == 0 ? 32 : 2;
        tint(1, 1, 1, 1);
        facePiece(buf, fi, tex, y0, y1, BAND_IN - k, dy);
        facePiece(buf, fi, tex, bandLo, y0, BAND_IN, 0);
        facePiece(buf, fi, tex, y1, bandHi, BAND_IN, 0);
    }

    /**
     * Пояс (полосы и крышка в покое) на 0,03 глубже грани модели: на смене модели обе какое-то время рисуются вместе,
     * и модель, оказавшись впереди, закрывает наши полосы, без мерцания граней на одной плоскости.
     */
    private static final float BAND_IN = 0.03F;

    /** Кусок грани пояса во всю ширину, y0..y1, сдвинутый вглубь на dep и по высоте на dy; текстура — с места покоя. */
    private static void facePiece(BufferBuilder buf, int fi, TextureAtlasSprite tex, float y0, float y1, float dep, float dy) {
        float[] ys = {y0, y0, y1, y1}, as = {0, 16, 16, 0};
        for (int q = 0; q < 4; q++) {
            facePt(P[q], fi, as[q], ys[q] + dy, dep);
            // лицо (верхняя часть): u = 16 − x, v = 32 − y; бок x = 16: u = 16 − z; бок x = 0: u = z; у боков v = 16 − y
            float u = fi == 2 ? as[q] : 16 - as[q], v = fi == 0 ? 32 - ys[q] : 16 - ys[q];
            setUv(q, tex.getInterpolatedU(u), tex.getInterpolatedV(v));
        }
        float[] n = NX[fi];
        setN(n[0], 0, n[2]);
        float sh = shade(n[0], 0, n[2]);
        COL[0] = COL[1] = COL[2] = COL[3] = sh;
        quad(buf, P, UV, COL, N);
    }

    // --- контакты портов ---

    /** Сколько контактов горит: с 4,7 с по одному каждые 0,16 с; до этого все погашены. */
    private static int litPins(float t) {
        return t < 4.7F ? 0 : Math.min(4, (int) Math.floor((t - 4.7F) / 0.16F) + 1);
    }

    /**
     * Погашенные контакты поверх горящих на текстуре порта: задние грани обеих частей, верх верхней и низ нижней.
     * Цвет погашенного — как в gen_ic2 (dim), затенение грани.
     */
    private static void pins(BufferBuilder buf, int lit, float wu, float wv) {
        for (int q = 0; q < 4; q++) {
            setUv(q, wu, wv);
        }
        for (int k = lit; k < 4; k++) {
            int rgb = dimPin(PIN_LIT[k]);
            tint((rgb >> 16 & 255) / 255F, (rgb >> 8 & 255) / 255F, (rgb & 255) / 255F, 1);
            pinQuads(buf, k, true);
        }
    }

    /** Квадраты контакта k на всех гранях порта; textured — с нормалью и затенением, иначе только место и цвет (сложение). */
    private static void pinQuads(BufferBuilder buf, int k, boolean textured) {
        float x0 = PIN_XY[k][0] / 2F, x1 = x0 + 1, v0 = PIN_XY[k][1] / 2F, v1 = v0 + 1;
        float e = 0.06F; // перед гранью: ближе издалека мерцало бы
        // задние грани (z = 16): v = 16 − y у каждой части
        for (int part = 0; part < 2; part++) {
            float yb = part * 16;
            pinQuad(buf, textured, x0, yb + 16 - v1, 16 + e, x1, yb + 16 - v1, 16 + e, x1, yb + 16 - v0, 16 + e, x0, yb + 16 - v0, 16 + e, 0, 0, 1);
        }
        // верх (y = 32): v = z; низ (y = 0): v = 16 − z
        pinQuad(buf, textured, x0, 32 + e, v0, x1, 32 + e, v0, x1, 32 + e, v1, x0, 32 + e, v1, 0, 1, 0);
        pinQuad(buf, textured, x0, -e, 16 - v1, x1, -e, 16 - v1, x1, -e, 16 - v0, x0, -e, 16 - v0, 0, -1, 0);
    }

    private static void pinQuad(BufferBuilder buf, boolean textured, float ax, float ay, float az, float bx, float by, float bz,
                                float cx, float cy, float cz, float dx, float dy, float dz, float nx, float ny, float nz) {
        setP(0, ax, ay, az);
        setP(1, bx, by, bz);
        setP(2, cx, cy, cz);
        setP(3, dx, dy, dz);
        if (textured) {
            setN(nx, ny, nz);
            float sh = shade(nx, ny, nz);
            COL[0] = COL[1] = COL[2] = COL[3] = sh;
            quad(buf, P, UV, COL, N);
        } else {
            for (int q = 0; q < 4; q++) {
                buf.pos(P[q][0], P[q][1], P[q][2]).color(sr, sg, sb, 1F).endVertex();
            }
        }
    }

    private static int dimPin(int c) {
        int r = Math.round((PIN_GREY >> 16 & 255) + ((c >> 16 & 255) - (PIN_GREY >> 16 & 255)) * 0.2F);
        int g = Math.round((PIN_GREY >> 8 & 255) + ((c >> 8 & 255) - (PIN_GREY >> 8 & 255)) * 0.2F);
        int b = Math.round((PIN_GREY & 255) + ((c & 255) - (PIN_GREY & 255)) * 0.2F);
        return r << 16 | g << 8 | b;
    }

    /** Вспышка горящих контактов при загорании (4,7..5,55 с): яркость до 1,5 — сложением половины цвета контакта. */
    private static int pinFlash(BufferBuilder buf, float t, int lit) {
        if (t < 4.7F || t >= 5.55F || lit == 0) {
            return 0;
        }
        float f = 0.5F * (1 - ((t - 4.7F) % 0.16F) / 0.16F);
        for (int k = 0; k < lit; k++) {
            int rgb = PIN_LIT[k];
            tint((rgb >> 16 & 255) / 255F * f, (rgb >> 8 & 255) / 255F * f, (rgb & 255) / 255F * f, 1);
            pinQuads(buf, k, false);
        }
        return lit;
    }

    /** Швы между ламелями: 15 на грань, вспыхивают волной в порядке откидывания (лицо сверху вниз, бока снизу вверх). */
    private static int seams(BufferBuilder buf, float t) {
        int n = 0;
        float flick = 0.75F + 0.25F * (float) Math.sin(t * 40);
        for (int fi = 0; fi < 3; fi++) {
            for (int k = 1; k < 16; k++) {
                int ord = fi == 0 ? 15 - k : k - 1;
                float a = t - (base(fi) - 0.55F + ord * 0.025F);
                if (a < 0 || a > 0.35F) {
                    continue;
                }
                float op = (a < 0.06F ? a / 0.06F : 1 - (a - 0.06F) / 0.29F) * flick;
                float r = 0x8F / 255F * op, g = 0xF0 / 255F * op, b = 0xF0 / 255F * op;
                float y = 2 * k, lz = O + 0.06F + 0.02F;
                float[][] c = {{0, y - 0.08F}, {16, y - 0.08F}, {16, y + 0.08F}, {0, y + 0.08F}};
                for (float[] cc : c) {
                    toModel(Q, fi, cc[0], cc[1], lz);
                    buf.pos(Q[0], Q[1], Q[2]).color(r, g, b, 1F).endVertex();
                }
                n++;
            }
        }
        return n;
    }

    // --- прозрачный проход: отблеск по стеклу ---

    /**
     * Отблеск по стеклу (TileReplicator.DEPLOY_SWEEP_FROM..DEPLOY_SWEEP_END, 4,6..5,35 с), складывается со светом.
     * Само стекло — модель блока, с самого начала развёртывания.
     */
    static void renderSweep(TileReplicator te, float t) {
        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        int light = outsideLight(te);
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, light & 0xFFFF, light >>> 16);
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        GlStateManager.disableLighting();
        GlStateManager.enableBlend();
        GlStateManager.depthMask(false);
        GlStateManager.disableTexture2D();
        GlStateManager.disableCull();
        GlStateManager.blendFunc(GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE);
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
        if (sweep(buf, t) > 0) {
            tess.draw();
        } else {
            buf.finishDrawing();
        }
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.depthMask(true);
        GlStateManager.disableBlend();
        GlStateManager.enableTexture2D();
        GlStateManager.enableCull();
        GlStateManager.enableLighting();
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
    }

    /**
     * Точка стекла грани fi: a — от 1,5 до 14,5 вдоль стекла (как u отблеска: слева направо, если смотреть снаружи),
     * y, out — расстояние от края машины (стекло на 0,5).
     */
    private static void paneAt(float[] o, int fi, float a, float y, float out) {
        if (fi == 0) {
            o[0] = 16 - a;
            o[1] = y;
            o[2] = out;
        } else if (fi == 1) {
            o[0] = 16 - out;
            o[1] = y;
            o[2] = 16 - a;
        } else {
            o[0] = out;
            o[1] = y;
            o[2] = a;
        }
    }


    /**
     * Отблеск по стеклу (4,6..5,35 с): полоса наискосок сверху вниз, d = 0,45·u + (1 − v) − s, яркость
     * exp(−220 d²)·0,28 + exp(−2500 d²)·0,4 (раскадровка, sweepMat); u — поперёк стекла, v — по высоте 5..28,5.
     */
    private static int sweep(BufferBuilder buf, float t) {
        float a = (t - TileReplicator.DEPLOY_SWEEP_FROM) / (TileReplicator.DEPLOY_SWEEP_END - TileReplicator.DEPLOY_SWEEP_FROM);
        if (a <= 0 || a >= 1) {
            return 0;
        }
        float s = lerp(-0.3F, 1.8F, a), kk = (float) Math.sin(Math.PI * a);
        int n = 0;
        for (int fi = 0; fi < 3; fi++) {
            for (int i = 0; i < 8; i++) {
                float u0 = i / 8F, u1 = (i + 1) / 8F;
                for (int j = 0; j + 1 < SWEEP_D.length; j++) {
                    float da = SWEEP_D[j], db = SWEEP_D[j + 1];
                    float ba = band(da) * kk, bb = band(db) * kk;
                    sweepVertex(buf, fi, u0, 1 + 0.45F * u0 - s - da, ba);
                    sweepVertex(buf, fi, u1, 1 + 0.45F * u1 - s - da, ba);
                    sweepVertex(buf, fi, u1, 1 + 0.45F * u1 - s - db, bb);
                    sweepVertex(buf, fi, u0, 1 + 0.45F * u0 - s - db, bb);
                    n++;
                }
            }
        }
        return n;
    }

    private static final float[] SWEEP_D = {-0.16F, -0.1F, -0.06F, -0.035F, -0.02F, -0.008F, 0, 0.008F, 0.02F, 0.035F, 0.06F, 0.1F, 0.16F};

    private static float band(float d) {
        return (float) (Math.exp(-d * d * 220) * 0.28 + Math.exp(-d * d * 2500) * 0.4);
    }

    private static void sweepVertex(BufferBuilder buf, int fi, float u, float v, float b) {
        v = v < 0 ? 0 : v > 1 ? 1 : v;
        paneAt(Q, fi, 1.5F + 13 * u, 5 + 23.5F * v, 0.44F);
        buf.pos(Q[0], Q[1], Q[2]).color(0.8F * b, b, b, 1F).endVertex();
    }

    // --- пар из швов (тик клиента) ---

    private static final int STEAM = 70;
    /** Пар (раскадровка, steam): грань (0 лицо, 1 x = 16, 2 x = 0), a вдоль грани, шов, задержка, скорость (пикс/с). */
    private static final float[][] STEAM_P = new float[STEAM][];

    static {
        int seed = 3;
        for (int i = 0; i < STEAM; i++) {
            int f = i % 5;
            float[] r = new float[6];
            for (int k = 0; k < 6; k++) {
                seed = (int) ((seed * 16807L) % 2147483647L);
                r[k] = seed / 2147483647F;
            }
            int face = f == 2 ? 1 : f == 3 ? 2 : 0;
            float along = r[0] * 16, side = (r[1] - 0.5F) * (f == 0 || f == 4 ? 3 : 2);
            float vy = f == 0 || f == 4 ? 1 + r[2] * 2 : (r[2] - 0.3F) * 2, out = 2 + r[3] * 3;
            STEAM_P[i] = new float[]{face, along, 2 + 2 * (float) Math.floor(r[5] * 15), r[4] * 0.15F, side, vy, out};
        }
    }

    /**
     * Клиент, раз в тик: пар из швов, когда начинается волна (0,5..0,65 с от сборки) — облачка Minecraft (их число —
     * по настройке частиц игрока), медленно расходятся от грани.
     */
    public static void tick(TileReplicator te) {
        float t = te.getDeployTime(0), prev = te.deployPrev;
        te.deployPrev = t;
        if (t < 0 || prev < 0 && t > 0.8F) {
            return; // не идёт или машину увидели посреди развёртывания — пар уже прошёл
        }
        World world = te.getWorld();
        IBlockState state = world.getBlockState(te.getPos());
        if (state.getBlock() != dlx.matterrebirth.init.MRContent.replicator) {
            return;
        }
        float rot = (float) Math.toRadians(180 - state.getValue(BlockReplicator.FACING).getHorizontalAngle());
        float cs = (float) Math.cos(rot), sn = (float) Math.sin(rot);
        for (float[] p : STEAM_P) {
            float at = 0.5F + p[3];
            if (!(prev < at && at <= t) && !(prev < 0 && at <= t)) {
                continue;
            }
            int fi = (int) p[0];
            toModel(Q, fi, p[1], p[2], 0.3F - O); // в 0,3 перед гранью
            float[] a = AX[fi], n = NX[fi];
            float vx = (a[0] * p[4] + n[0] * p[6]) / 16 / 20, vy = p[5] / 16 / 20, vz = (a[2] * p[4] + n[2] * p[6]) / 16 / 20;
            // модель → мир: как в RenderReplicator (поворот вокруг середины блока)
            float mx = Q[0] / 16 - 0.5F, mz = Q[2] / 16 - 0.5F;
            double wx = te.getPos().getX() + 0.5 + mx * cs + mz * sn, wz = te.getPos().getZ() + 0.5 - mx * sn + mz * cs;
            double wy = te.getPos().getY() + Q[1] / 16;
            world.spawnParticle(EnumParticleTypes.CLOUD, wx, wy, wz, vx * cs + vz * sn, vy, -vx * sn + vz * cs);
        }
    }
}
