package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.resources.IResource;
import net.minecraft.util.ResourceLocation;
import org.lwjgl.opengl.GL11;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Синхронизатор на голове (этап 5е, лист v3 по концепту 05.11, Антон 14.11): обруч вокруг затылка, корпуса на висках,
 * веер усиков с сенсорами, крючок за ухом. Геометрия — коробки по 1/3 пикселя из файла *.boxes (генератор
 * stage5e/gen_sync_boxes.py), каждая своего цвета; рисуется гранями с цветом вершин на белой текстуре, так что
 * свет и шейдеры работают как у обычной модели. Оси — модели головы (y вниз, перед -z), начало — шея.
 * Модель одна на оба варианта (Антон 14.11): на кожаном шлеме те же детали того же размера сдвинуты наружу на пиксель
 * (шапка на пиксель шире головы во все стороны): всё, что за гранью головы, уходит за грань шапки, а коробки, которые
 * переходят через ребро головы (углы усиков, обруч), удлиняются на пиксель, чтобы углы сошлись. Увеличение всей модели
 * в 10/8 Антон отклонил — громоздко. Коробки с меткой hook (крючок за ухом) на шапке не рисуются.
 */
final class SyncHeadModel {

    private static final float VOXEL = 1 / 16F / 3; // 3 вокселя на пиксель
    private static final float HEAD_CENTER_Y = -4 / 16F; // центр головы (начало осей — шея)
    private static final float SHRINK = 0.995F;          // шапка 5 пикселей от центра → на 1/40 пикселя внутрь
    private static ResourceLocation white;

    private final ResourceLocation source;
    private static final int HALF = 12;  // полголовы в вокселях (грани x, z = ±12, макушка y = -24)
    // Сдвиг на кожаной шапке: она на пиксель (3 вокселя) шире головы во все стороны, а все детали модели лежат прямо
    // на поверхности головы — на шапке они так же ложатся прямо на неё.
    private static final int CAP_SIDE = 3, CAP_BACK = 3, CAP_TOP = 3, CAP_FRONT = 3;
    private float[][] boxes; // x, y, z, dx, dy, dz, r, g, b, крючок (1/0)
    private float[][] capBoxes;
    /** Готовые грани [голова, шапка]: без граней, прижатых к соседней коробке (faces). */
    private final float[][][] faces = new float[2][][];
    private boolean failed;

    SyncHeadModel(String name) {
        this.source = new ResourceLocation(MatterRebirth.MOD_ID, "models/armor/" + name + ".boxes");
    }

    /** Рисует в текущих осях головы (после bipedHead.postRender): на голове или на кожаной шапке (без крючка). */
    void render(boolean onCap) {
        float[][] fs = faces(onCap);
        if (fs.length == 0) {
            return;
        }
        Minecraft.getMinecraft().getTextureManager().bindTexture(white());
        GlStateManager.pushMatrix();
        // Чуть уже головы (Антон 14.11): корпуса и усики лежат прямо на коже или шапке, и их внутренние грани были
        // в одной плоскости с гранями головы — с шейдером это мерцало. Сжатие к центру головы на 1/40 пикселя утапливает
        // эти грани в голову: плоскости больше не совпадают, а зазора нет (расширение на 1/10 давало видимый зазор).
        // Все детали толщиной от 1/3 пикселя, так что снаружи ничего не теряется; волосы второго слоя скина
        // (1/2 пикселя) по-прежнему внутри корпусов и усиков.
        GlStateManager.translate(0, HEAD_CENTER_Y, 0);
        GlStateManager.scale(SHRINK, SHRINK, SHRINK);
        GlStateManager.translate(0, -HEAD_CENTER_Y, 0);
        BufferBuilder buf = Tessellator.getInstance().getBuffer();
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL);
        for (float[] q : fs) {
            for (int i = 0; i < 12; i += 3) {
                buf.pos(q[i], q[i + 1], q[i + 2]).tex(0.5, 0.5).color(q[12], q[13], q[14], 1).normal(q[15], q[16], q[17]).endVertex();
            }
        }
        Tessellator.getInstance().draw();
        GlStateManager.popMatrix();
    }

    /** Те же коробки для кожаной шапки: каждая грань за пределами головы сдвинута наружу на пиксель. */
    private float[][] capBoxes() {
        if (capBoxes == null) {
            float[][] bs = boxes();
            float[][] out = new float[bs.length][];
            for (int i = 0; i < bs.length; i++) {
                float[] b = bs[i].clone();
                for (int axis = 0; axis < 3; axis++) {
                    float lo = b[axis], hi = b[axis] + b[axis + 3];
                    lo = push(axis, lo);
                    hi = push(axis, hi);
                    b[axis] = lo;
                    b[axis + 3] = hi - lo;
                }
                out[i] = b;
            }
            if (bs.length > 0) {
                capBoxes = out; // пока модель не прочитана, не запоминать пустой список
            }
            return out;
        }
        return capBoxes;
    }

    /** Координата за гранью головы уходит наружу на сдвиг этой стороны (оси головы: y вниз, перед -z). */
    private static float push(int axis, float c) {
        switch (axis) {
            case 0:
                return c >= HALF ? c + CAP_SIDE : c <= -HALF ? c - CAP_SIDE : c;
            case 1:
                return c <= -2 * HALF ? c - CAP_TOP : c; // шею не трогаем
            default:
                return c >= HALF ? c + CAP_BACK : c <= -HALF ? c - CAP_FRONT : c;
        }
    }

    /**
     * Грани модели [x, y, z × 4, r, g, b, nx, ny, nz] (собираются один раз): у каждой коробки — только клетки граней,
     * не прижатые вплотную к соседней коробке. Прижатые грани внутри, но лежат в одной плоскости с гранью соседки и
     * без отсечения обратных граней (слои игрока) мерцают на стыке (Антон 22.11); заодно граней меньше.
     */
    private float[][] faces(boolean onCap) {
        int v = onCap ? 1 : 0;
        if (faces[v] != null) {
            return faces[v];
        }
        float[][] bs = onCap ? capBoxes() : boxes();
        if (bs.length == 0) {
            return bs;
        }
        java.util.Set<Long> occ = new java.util.HashSet<>();
        for (float[] b : bs) {
            if (!onCap || b[9] == 0) {
                for (int x = (int) b[0]; x < b[0] + b[3]; x++) {
                    for (int y = (int) b[1]; y < b[1] + b[4]; y++) {
                        for (int z = (int) b[2]; z < b[2] + b[5]; z++) {
                            occ.add(cell(x, y, z));
                        }
                    }
                }
            }
        }
        List<float[]> out = new ArrayList<>();
        int[] c = new int[3];
        for (float[] b : bs) {
            if (onCap && b[9] != 0) {
                continue;
            }
            for (int ax = 0; ax < 3; ax++) {
                int ia = ax == 0 ? 1 : 0, ib = ax == 2 ? 1 : 2;
                int a0 = (int) b[ia], a1 = a0 + (int) b[ia + 3], b0 = (int) b[ib], b1 = b0 + (int) b[ib + 3];
                for (int s = -1; s <= 1; s += 2) {
                    int plane = s < 0 ? (int) b[ax] : (int) (b[ax] + b[ax + 3]);
                    boolean[][] open = new boolean[a1 - a0][b1 - b0];
                    for (int a = a0; a < a1; a++) {
                        for (int bb = b0; bb < b1; bb++) {
                            c[ax] = s < 0 ? plane - 1 : plane;
                            c[ia] = a;
                            c[ib] = bb;
                            open[a - a0][bb - b0] = !occ.contains(cell(c[0], c[1], c[2]));
                        }
                    }
                    // открытые клетки — полосами по b, одинаковые соседние полосы по a — одним прямоугольником
                    for (int a = 0; a < a1 - a0; a++) {
                        for (int bb = 0; bb < b1 - b0; ) {
                            if (!open[a][bb]) {
                                bb++;
                                continue;
                            }
                            int be = bb;
                            while (be < b1 - b0 && open[a][be]) {
                                be++;
                            }
                            int ae = a + 1;
                            while (ae < a1 - a0 && run(open[ae], bb, be)) {
                                for (int k = bb; k < be; k++) {
                                    open[ae][k] = false;
                                }
                                ae++;
                            }
                            out.add(quad(ax, s, plane, a0 + a, b0 + bb, a0 + ae, b0 + be, b));
                            bb = be;
                        }
                    }
                }
            }
        }
        faces[v] = out.toArray(new float[0][]);
        return faces[v];
    }

    private static long cell(int x, int y, int z) {
        return ((long) (x + 1024) << 22) | ((long) (y + 1024) << 11) | (z + 1024);
    }

    /** Клетки lo..hi ряда открыты, а соседние с ними по краям — нет (полоса та же, не шире). */
    private static boolean run(boolean[] row, int lo, int hi) {
        for (int k = lo; k < hi; k++) {
            if (!row[k]) {
                return false;
            }
        }
        return (lo == 0 || !row[lo - 1]) && (hi == row.length || !row[hi]);
    }

    /** Обход вершин граней (+x, −x, +y, −y, +z, −z) в осях (a, b) грани — тот же, что был у граней коробки. */
    private static final int[][][] ORDER = {
            {{0, 0}, {1, 0}, {1, 1}, {0, 1}}, {{0, 1}, {1, 1}, {1, 0}, {0, 0}},
            {{0, 0}, {0, 1}, {1, 1}, {1, 0}}, {{0, 1}, {0, 0}, {1, 0}, {1, 1}},
            {{1, 0}, {1, 1}, {0, 1}, {0, 0}}, {{0, 0}, {0, 1}, {1, 1}, {1, 0}}};

    /** Прямоугольник грани (оси a, b — как в faces) в единицах модели. */
    private static float[] quad(int ax, int s, int plane, int a0, int b0, int a1, int b1, float[] col) {
        float[] q = new float[18];
        int[][] uv = ORDER[ax * 2 + (s > 0 ? 0 : 1)];
        int ia = ax == 0 ? 1 : 0, ib = ax == 2 ? 1 : 2;
        for (int i = 0; i < 4; i++) {
            float[] p = new float[3];
            p[ax] = plane * VOXEL;
            p[ia] = (uv[i][0] == 0 ? a0 : a1) * VOXEL;
            p[ib] = (uv[i][1] == 0 ? b0 : b1) * VOXEL;
            System.arraycopy(p, 0, q, i * 3, 3);
        }
        q[12] = col[6];
        q[13] = col[7];
        q[14] = col[8];
        q[12 + 3 + ax] = s;
        return q;
    }

    private float[][] boxes() {
        if (boxes == null && !failed) {
            List<float[]> list = new ArrayList<>();
            try (IResource res = Minecraft.getMinecraft().getResourceManager().getResource(source);
                 BufferedReader in = new BufferedReader(new InputStreamReader(res.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) {
                        continue;
                    }
                    String[] f = line.split("\\s+");
                    int rgb = Integer.parseInt(f[6], 16);
                    float[] b = new float[10];
                    b[9] = f.length > 7 && "hook".equals(f[7]) ? 1 : 0;
                    for (int i = 0; i < 6; i++) {
                        b[i] = Integer.parseInt(f[i]);
                    }
                    b[6] = (rgb >> 16 & 255) / 255F;
                    b[7] = (rgb >> 8 & 255) / 255F;
                    b[8] = (rgb & 255) / 255F;
                    list.add(b);
                }
                boxes = list.toArray(new float[0][]);
            } catch (Exception e) {
                MatterRebirth.LOG.error("Neurosynchronizer head model {} could not be read", source, e);
                failed = true;
            }
        }
        return boxes != null ? boxes : new float[0][];
    }

    /** Белая текстура 1×1: цвет дают вершины. */
    private static ResourceLocation white() {
        if (white == null) {
            DynamicTexture tex = new DynamicTexture(1, 1);
            Arrays.fill(tex.getTextureData(), 0xFFFFFFFF);
            tex.updateDynamicTexture();
            white = Minecraft.getMinecraft().getTextureManager().getDynamicTextureLocation("matterrebirth_white", tex);
        }
        return white;
    }
}
