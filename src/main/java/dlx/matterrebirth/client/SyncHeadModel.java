package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GLAllocation;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.resources.IReloadableResourceManager;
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
 *
 * Оптимизация (21.11): каждый вариант собирается один раз в список отображения — только видимые грани (без граней
 * между коробками), слитые по цвету в прямоугольники (VoxelMesher): на голове 662 квада вместо 876, на шапке 600
 * вместо 816; за кадр — один вызов списка. Грани, прижатые к голове, не убираются: у стойки для брони головы-куба нет,
 * у невидимого игрока голова не рисуется, а синхронизатор виден. Облик тот же до грани вокселя (сверено программой
 * по .boxes).
 * F3+T — списки удаляются, .boxes читается заново.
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
    private List<int[]> boxes; // x, y, z, dx, dy, dz, rgb, крючок (1/0)
    private boolean failed;
    /** Списки отображения: [0] — на голове, [1] — на кожаной шапке; −1 — ещё не собран. */
    private final int[] lists = {-1, -1};
    private boolean reloadHook;

    SyncHeadModel(String name) {
        this.source = new ResourceLocation(MatterRebirth.MOD_ID, "models/armor/" + name + ".boxes");
    }

    /** Рисует в текущих осях головы (после bipedHead.postRender): на голове или на кожаной шапке (без крючка). */
    void render(boolean onCap) {
        hookReload();
        int v = onCap ? 1 : 0;
        if (lists[v] < 0 && !build(v, onCap)) {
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
        GlStateManager.callList(lists[v]);
        GlStateManager.popMatrix();
    }

    /** F3+T: списки удалить и модель прочитать заново (файл .boxes мог смениться в пакете ресурсов). */
    private void hookReload() {
        if (reloadHook || !(Minecraft.getMinecraft().getResourceManager() instanceof IReloadableResourceManager)) {
            return;
        }
        reloadHook = true;
        ((IReloadableResourceManager) Minecraft.getMinecraft().getResourceManager()).registerReloadListener(manager -> {
            for (int i = 0; i < lists.length; i++) {
                if (lists[i] >= 0) {
                    GLAllocation.deleteDisplayLists(lists[i]);
                    lists[i] = -1;
                }
            }
            boxes = null;
            failed = false;
        });
    }

    /** Собрать список варианта: видимые грани, слитые по цвету. false — модель не прочитана. */
    private boolean build(int v, boolean onCap) {
        List<int[]> bs = boxes();
        if (bs.isEmpty()) {
            return false;
        }
        List<int[]> use = new ArrayList<>();
        for (int[] b : bs) {
            if (!onCap) {
                use.add(b);
            } else if (b[7] == 0) {
                use.add(capBox(b));
            }
        }
        List<VoxelMesher.Quad> quads = VoxelMesher.mesh(use);
        lists[v] = GLAllocation.generateDisplayLists(1);
        GlStateManager.glNewList(lists[v], GL11.GL_COMPILE);
        BufferBuilder buf = Tessellator.getInstance().getBuffer();
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL);
        float[] lo = new float[3], hi = new float[3];
        for (VoxelMesher.Quad q : quads) {
            int ua = (q.axis + 1) % 3, va = (q.axis + 2) % 3;
            lo[q.axis] = hi[q.axis] = q.plane * VOXEL;
            lo[ua] = q.u0 * VOXEL;
            hi[ua] = q.u1 * VOXEL;
            lo[va] = q.v0 * VOXEL;
            hi[va] = q.v1 * VOXEL;
            quad(buf, q.axis, q.sign, lo[0], lo[1], lo[2], hi[0], hi[1], hi[2], q.rgb);
        }
        Tessellator.getInstance().draw();
        GlStateManager.glEndList();
        return true;
    }

    /** Та же коробка для кожаной шапки: каждая грань за пределами головы сдвинута наружу на пиксель. */
    private static int[] capBox(int[] src) {
        int[] b = src.clone();
        for (int axis = 0; axis < 3; axis++) {
            int lo = push(axis, src[axis]), hi = push(axis, src[axis] + src[axis + 3]);
            b[axis] = lo;
            b[axis + 3] = hi - lo;
        }
        return b;
    }

    /** Координата за гранью головы уходит наружу на сдвиг этой стороны (оси головы: y вниз, перед -z). */
    private static int push(int axis, int c) {
        switch (axis) {
            case 0:
                return c >= HALF ? c + CAP_SIDE : c <= -HALF ? c - CAP_SIDE : c;
            case 1:
                return c <= -2 * HALF ? c - CAP_TOP : c; // шею не трогаем
            default:
                return c >= HALF ? c + CAP_BACK : c <= -HALF ? c - CAP_FRONT : c;
        }
    }

    /** Грань коробки [x0..x1]×[y0..y1]×[z0..z1] с нормалью (axis, sign): тот же обход вершин, что у прежних граней. */
    private static void quad(BufferBuilder buf, int axis, int sign, float x0, float y0, float z0, float x1, float y1, float z1,
                             int rgb) {
        float r = (rgb >> 16 & 255) / 255F, g = (rgb >> 8 & 255) / 255F, b = (rgb & 255) / 255F;
        switch (axis * 2 + (sign > 0 ? 1 : 0)) {
            case 1: // +x
                vertex(buf, x1, y0, z0, r, g, b, 1, 0, 0);
                vertex(buf, x1, y1, z0, r, g, b, 1, 0, 0);
                vertex(buf, x1, y1, z1, r, g, b, 1, 0, 0);
                vertex(buf, x1, y0, z1, r, g, b, 1, 0, 0);
                break;
            case 0: // −x
                vertex(buf, x0, y0, z1, r, g, b, -1, 0, 0);
                vertex(buf, x0, y1, z1, r, g, b, -1, 0, 0);
                vertex(buf, x0, y1, z0, r, g, b, -1, 0, 0);
                vertex(buf, x0, y0, z0, r, g, b, -1, 0, 0);
                break;
            case 3: // +y
                vertex(buf, x0, y1, z0, r, g, b, 0, 1, 0);
                vertex(buf, x0, y1, z1, r, g, b, 0, 1, 0);
                vertex(buf, x1, y1, z1, r, g, b, 0, 1, 0);
                vertex(buf, x1, y1, z0, r, g, b, 0, 1, 0);
                break;
            case 2: // −y
                vertex(buf, x0, y0, z1, r, g, b, 0, -1, 0);
                vertex(buf, x0, y0, z0, r, g, b, 0, -1, 0);
                vertex(buf, x1, y0, z0, r, g, b, 0, -1, 0);
                vertex(buf, x1, y0, z1, r, g, b, 0, -1, 0);
                break;
            case 5: // +z
                vertex(buf, x1, y0, z1, r, g, b, 0, 0, 1);
                vertex(buf, x1, y1, z1, r, g, b, 0, 0, 1);
                vertex(buf, x0, y1, z1, r, g, b, 0, 0, 1);
                vertex(buf, x0, y0, z1, r, g, b, 0, 0, 1);
                break;
            default: // −z
                vertex(buf, x0, y0, z0, r, g, b, 0, 0, -1);
                vertex(buf, x0, y1, z0, r, g, b, 0, 0, -1);
                vertex(buf, x1, y1, z0, r, g, b, 0, 0, -1);
                vertex(buf, x1, y0, z0, r, g, b, 0, 0, -1);
                break;
        }
    }

    private static void vertex(BufferBuilder buf, float x, float y, float z, float r, float g, float b,
                               float nx, float ny, float nz) {
        buf.pos(x, y, z).tex(0.5, 0.5).color(r, g, b, 1).normal(nx, ny, nz).endVertex();
    }

    private List<int[]> boxes() {
        if (boxes == null && !failed) {
            List<int[]> list = new ArrayList<>();
            try (IResource res = Minecraft.getMinecraft().getResourceManager().getResource(source);
                 BufferedReader in = new BufferedReader(new InputStreamReader(res.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) {
                        continue;
                    }
                    String[] f = line.split("\\s+");
                    int[] b = new int[8];
                    for (int i = 0; i < 6; i++) {
                        b[i] = Integer.parseInt(f[i]);
                    }
                    b[6] = Integer.parseInt(f[6], 16);
                    b[7] = f.length > 7 && "hook".equals(f[7]) ? 1 : 0;
                    list.add(b);
                }
                boxes = list;
            } catch (Exception e) {
                MatterRebirth.LOG.error("Neurosynchronizer head model {} could not be read", source, e);
                failed = true;
            }
        }
        return boxes != null ? boxes : new ArrayList<>();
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
