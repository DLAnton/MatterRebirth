package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.item.ItemBloodSample;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GLAllocation;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import org.lwjgl.opengl.GL11;

import java.util.UUID;

/**
 * Клон в камере (этап 5б, лист v9 утверждён Антоном 08.11). Слои по стадиям: 1 скелет (ванильный, «свежий» —
 * FreshSkeletonTexture), 2 нервы и 3 сосуды (тонкие оболочки чуть больше костей, на сосудах нарисованы и нервы),
 * 4 мышцы, 5 кожа — скин того, чья кровь в шаблоне (CloneSkins). Лист v11 (Антон 21.11): глубокие сосуды и нервы
 * туловища — объёмом внутри скелета (clone_inner.json), там же сердце, которое бьётся, когда сосуды выращены.
 * Порядок стадий — как в развитии зародыша (Антон 21.11): нервы, сосуды, органы, скелет, мышцы, кожа; слой стадии — STAGE_LAYER.
 * Органы (Антон 21.11, лист clone_organs_v14): объём из кубиков 1/4 пикселя внутри туловища (organs в clone_inner.json),
 * растут волной от сердца; выращенные рисуются одним списком, а сосуды и нервы — без граней, закрытых органами.
 * Рост как в раскадровке clone-birth (Антон 21.11): нервы расходятся от мозга, сосуды — от сердца, скелет костенеет от
 * центров (позвоночник и рёбра от спины, череп вокруг мозга, смыкается на темени, кости рук и ног от середины к концам) —
 * с бирюзовой кромкой на фронте волны; мышцы ложатся спиралью по рукам, ногам и голове, туловище — от середины, и
 * укрывают слои под собой; кожа печатается снизу вверх срезом. Волна — по кусочкам граней (RevealMesh): каждый кусочек появляется
 * на своей доле роста, в кадре рисуется готовый диапазон списков. Откат идёт той же волной назад.
 * v12 (Антон 21.11): мозг — текстурные коробки в голове (clone_brain_boxes.json), растёт первым в волне нервов; сердце —
 * текстурные коробки (clone_heart_boxes.json), верхушкой влево и вниз; сосуды и нервы — одна сеть без обрывков (объём и
 * у шеи внутри головы). Коробки мозга и сердца — каждый одним списком отображения, закрытые соседом грани не рисуются.
 * Клон ~1,4 блока, лицом к стеклу, едва заметно покачивается («парит» в UU).
 * Погибший клон — мертвецки бледный (PaleSkins), обмякшая поза; около минуты распадается сверху вниз, срез переливается
 * красным и фиолетовым (5г, Антон 14.11), потом камера пуста.
 * Координаты клона — пиксели модели игрока: y от ступней вверх (0..32), перед — +z, x вправо от клона — к −x.
 * Обрезка роста — в самих коробках (не плоскостью отсечения: с шейдерами она ненадёжна).
 * На линии роста у срезанных коробок — светящаяся крышка (5б+, лист clone_cut_v1, вариант А утверждён Антоном 08.11):
 * поле с текстурой «сетка печати» и яркая кромка, цвет как у линии печати в окне, на полной яркости; откат и распад —
 * перелив красный ↔ фиолетовый (Shimmer: клон разрушается, UU возвращается в бак; Антон 14.11).
 */
final class CloneRenderer {

    private static final ResourceLocation NERVES = tex("clone_nerves");
    private static final ResourceLocation VESSELS = tex("clone_vessels");
    private static final ResourceLocation MUSCLE = tex("clone_muscle");
    /** Мозг и сердце коробками (v12): развёртка как у ModelBox, 4 текселя на пиксель клона; размеры атласов. */
    private static final ResourceLocation BRAIN = tex("clone_brain"), HEART = tex("clone_heart");
    private static final int BRAIN_TW = 256, BRAIN_TH = 128, HEART_TW = 128, HEART_TH = 32;
    /** Срез: плитка 16x16 в оттенках серого на 4x4 пикселя клона, кладётся по координатам клона (узор не тянется). */
    private static final ResourceLocation CUT = tex("clone_cut");
    private static final float CUT_TILE = 4;
    /** Кромка среза, пиксели клона. */
    private static final float RIM = 0.25F;
    /** Режимы коробок: обычные грани, поле среза, кромка среза. */
    private static final int FACES = 0, CAP = 1, CAP_RIM = 2;

    /**
     * Высота клона, блоки; модель — 32 пикселя. 1,5625 (камера выше, 5д, Антон 14.11: «не больше») — почти вся высота
     * камеры: макушка со вторым слоем скина в верхней точке покачивания — на 29,4/16, излучатель в нише — на 30/16.
     */
    private static final float HEIGHT = 1.5625F;
    /**
     * Ступни: клон парит в 1,5 пикселя над полом колодца (пол — 2/16 блока), покачивание: размах и период в тиках
     * (5д: ±0,5 пикселя, заметнее прежнего; подобрать в игре).
     */
    private static final float FEET = 3.5F / 16;
    /** Центр площадки в модели машины (1/16 блока), как у кольца пола (было 7,5 по глубине — на полпикселя к лицу, Антон 08.11). */
    static final float CENTER_X = 8, CENTER_Z = 8;
    /** Погибший клон сдвинут назад на столько пикселей клона: середина его наклонённой фигуры — над центром площадки. */
    static final float DEAD_SHIFT = 3;
    private static final float[] NO_TINT = {1, 1, 1};
    /** Высота погибшего клона для распада, пиксели клона: макушка со вторым слоем скина. */
    private static final float DECAY_TOP = 32.5F;
    private static final float ALL = 1000;

    /**
     * Глубокие стволы туловища (лист v11, Антон 21.11: «артерии не должны быть снаружи»): аорта, полые вены, ветви дуги,
     * почечные и подвздошные сосуды, поясничное и крестцовое сплетения — объём из кубиков внутри скелета.
     * clone_inner.json: {"vox", "vessels":[quad], "nerves":[quad]}, quad = [d, p, a0, b0, la, lb, c] — готовая наружная
     * грань в вокселях (1/vox пикселя клона), d — нормаль (+x, −x, +y, −y, +z, −z), c — пиксель палитры 16x1.
     * Координаты — как у коробок клона (y от ступней, перед +z, левая сторона клона +x).
     */
    private static final ResourceLocation INNER = new ResourceLocation(MatterRebirth.MOD_ID, "models/entity/clone_inner.json");
    private static final ResourceLocation INNER_PALETTE = tex("clone_inner_palette");
    /** Затенение граней объёма по d — как у коробок (бока 0,6, верх 1, низ 0,5, перед и зад 0,8). */
    private static final float[] INNER_SHADE = {0.6F, 0.6F, 1F, 0.5F, 0.8F, 0.8F};
    private static int innerVox = 4;
    /**
     * Печать без светодиодов на этот кадр (раздел «Производительность»: печать выключена или машина дальше подробной
     * отрисовки) — ставит RenderReplicator перед render.
     */
    static boolean lite;
    /** 5н: машина дальше detailDistance (выставляет RenderReplicator) — распад вокселями не рисуется. */
    static boolean far;

    /*
     * Оптимизация 13 (18.12): поздние части печати. С шейдерпаком каждая пара «текстура выкл/вкл» и «смешивание
     * вкл/выкл» между вызовами отрисовки — смена программы пака (~11,6 мкс); прежний порядок «готовое с текстурой →
     * изнанка → кромка → светодиоды» у каждой печати давал 2,8 пары текстуры и 1,5 пары смешивания на машину. Теперь
     * изнанка, кромка и светодиоды всех печатей машины только записываются (Late) и рисуются одним заходом после
     * проекторов (flushLate): всё с текстурой подряд, потом без неё — изнанки, кромки в одном включении смешивания,
     * светодиоды, и сразу следом частицы роста, экранчик и ореол.
     *
     * Кадр тот же: изнанка, светодиоды, проекторы и готовое с текстурой непрозрачны и пишут глубину (их порядок между
     * собой не важен); кромка (смешивание, без записи глубины) лежит ровно на своём непрозрачном близнеце — тех же
     * гранях набора 0 с теми же ключами, которые к этому моменту нарисованы, — поэтому пиксель кромки не зависит от того,
     * что из непрозрачного нарисовано до неё, а что после. Нельзя переносить через свечения без записи глубины (застывшее
     * тело, воксели кожи, развёртывание) — там поздних частей нет (lateAllowed, ветка роста body).
     *
     * Грани этих частей без нормали, а программа пака по нормали освещает. Какую нормаль они получают — зависит от
     * драйвера: Actinium (разбор байткода 18.12) рисует списки своими буферами с массивом нормалей в атрибуте 4, а без
     * массива атрибут берёт «текущее значение»; glNormal3f мод не зовёт. Текущее значение после отрисовки с массивом либо
     * остаётся прежним, либо равно нормали последней вершины (как делает NVIDIA) — спросить его нельзя (запрос
     * GL_CURRENT_NORMAL Actinium отдаёт из своего кэша). Поэтому состояние воспроизводится тем же способом, каким оно
     * возникало: перед поздней частью рисуется список из одной вырожденной грани (нулевой площади) с той нормалью,
     * которой кончалось готовое с текстурой её печати (RevealMesh.lastNormal), а после захода — с нормалью последней
     * вершины проекторов (её застают частицы роста и экранчик). При любом из двух поведений драйвера итог тот же, что
     * в прежнем порядке. Если готовое с текстурой печати ничего не нарисовало (самое начало стадии), нормаль осталась от
     * чужой отрисовки и неизвестна — части такой печати рисуются сразу, как раньше. В проходе теней пака цвет не
     * пишется — там нормаль не трогается.
     */
    /** Разрешены ли поздние части в этом вызове отрисовщика машины (ставит RenderReplicator: развёртывание не идёт). */
    static boolean lateAllowed;
    /** /mrtest load: прежний порядок (каждая печать рисует свои части сразу) — окно сравнения. */
    static boolean lateOff;
    private static boolean late, latePoly, lateHeart;
    private static TileReplicator lateTe;
    private static float lateFeet;
    private static final int L_CUT = 0, L_GLOW = 1, L_LEDS = 2, LATE_MAX = 32;

    private static final class Late {
        int kind, a, b, c, rgb;
        RevealMesh m;
        float f, band, nx, ny, nz;
        int[] units;
        boolean heart, offset;
    }

    private static final Late[] LATE = new Late[LATE_MAX];
    private static int lateN;

    static {
        for (int i = 0; i < LATE_MAX; i++) {
            LATE[i] = new Late();
        }
    }

    /** Нормаль, которой кончилась последняя отрисовка готового с текстурой в этой волне (curOk — известна). */
    private static final float[] CUR = new float[3];
    private static boolean curOk;
    /** /mrtest load: поздних частей записано, заходов, не поместилось в очередь, нарисовано сразу из-за неизвестной нормали. */
    static long dbgLateOps, dbgLateFlush, dbgLateOver, dbgLateNow, dbgLateNoEnd;

    /** Готовое с текстурой набора 0 сетки m по ключ hi только что нарисовано: запомнить, какой нормалью оно кончилось. */
    private static void drewTextured(RevealMesh m, int hi) {
        if (m.lastNormal(0, hi, CUR)) {
            curOk = true; // ничего не нарисовано — текущая нормаль осталась прежней
        }
    }

    /** Списки из одной вырожденной грани с нормалью (до 16 разных нормалей; у клона и проекторов их шесть). */
    private static final float[] NL_N = new float[16 * 3];
    private static final int[] NL_ID = new int[16];
    private static int nlCount;
    /** Нормаль, которой кончилась последняя отрисовка с нормалями в этом заходе (NaN — неизвестна). */
    private static float estX, estY, estZ;

    /**
     * Оставить текущую нормаль такой, какой её оставила бы отрисовка списка, кончающегося нормалью (x, y, z): тем же
     * путём — списком из вершин формата готовых кусочков. Грань вырожденная (все вершины в одной точке): на экран и
     * в глубину ничего не попадает.
     */
    private static void normalTo(float x, float y, float z) {
        if (x == estX && y == estY && z == estZ) {
            return;
        }
        RevealMesh.pause(); // посреди пачки кромок или светодиодов: список рисуется без привязанного буфера сетки
        int id = -1;
        for (int i = 0; i < nlCount; i++) {
            if (NL_N[i * 3] == x && NL_N[i * 3 + 1] == y && NL_N[i * 3 + 2] == z) {
                id = NL_ID[i];
                break;
            }
        }
        if (id < 0) {
            int i = nlCount < 16 ? nlCount++ : 15; // семнадцатая нормаль (не бывает) занимает последнее место
            if (NL_ID[i] == 0) {
                NL_ID[i] = GLAllocation.generateDisplayLists(1);
            }
            id = NL_ID[i];
            NL_N[i * 3] = x;
            NL_N[i * 3 + 1] = y;
            NL_N[i * 3 + 2] = z;
            GlStateManager.glNewList(id, GL11.GL_COMPILE);
            Tessellator tess = Tessellator.getInstance();
            BufferBuilder buf = tess.getBuffer();
            buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL);
            for (int v = 0; v < 4; v++) {
                buf.pos(0, 0, 0).tex(0, 0).color(1F, 1F, 1F, 1F).normal(x, y, z).endVertex();
            }
            tess.draw();
            GlStateManager.glEndList();
        }
        int prev = RenderDebug.src(RenderDebug.WAVE);
        RenderDebug.list(id);
        RenderDebug.src(prev);
        estX = x;
        estY = y;
        estZ = z;
    }

    /**
     * /mrtest load, проверка нормали: текущее значение атрибута 4 (нормаль программ пака в Actinium) спрашивается у
     * драйвера перед частями печати в прежнем порядке (0 — изнанка, 1 — кромка, 2 — светодиоды) и перед поздними
     * частями в новом (3); считается, сколько раз оно равно нормали, которой кончилось готовое с текстурой, и какие
     * значения встречались. Только на шагах проверки.
     */
    static boolean dbgNormProbe;
    static String dbgNormProbeFail;
    static final long[][] dbgNormMatch = new long[4][3]; // равно ожидаемой, не равно, ожидаемая неизвестна
    static final float[][] dbgNormSeen = new float[4][24];
    static final long[][] dbgNormCnt = new long[4][9];
    private static final java.nio.FloatBuffer NRM_FB = org.lwjgl.BufferUtils.createFloatBuffer(16);

    private static void normProbe(int where, boolean known, float x, float y, float z) {
        if (!dbgNormProbe || CloneDissolve.shadow || dbgNormProbeFail != null) {
            return;
        }
        float qx, qy, qz;
        try {
            NRM_FB.clear();
            org.lwjgl.opengl.GL20.glGetVertexAttrib(4, org.lwjgl.opengl.GL20.GL_CURRENT_VERTEX_ATTRIB, NRM_FB);
            qx = NRM_FB.get(0);
            qy = NRM_FB.get(1);
            qz = NRM_FB.get(2);
        } catch (Throwable e) {
            dbgNormProbeFail = e.toString();
            return;
        }
        // нормаль в вершинах — байтами (n * 127): сравнение с допуском в один шаг байта
        dbgNormMatch[where][!known ? 2 : Math.abs(qx - x) < 0.02F && Math.abs(qy - y) < 0.02F && Math.abs(qz - z) < 0.02F ? 0 : 1]++;
        float[] a = dbgNormSeen[where];
        long[] c = dbgNormCnt[where];
        for (int i = 0; i < 8; i++) {
            if (c[i] == 0) {
                a[i * 3] = qx;
                a[i * 3 + 1] = qy;
                a[i * 3 + 2] = qz;
            }
            if (a[i * 3] == qx && a[i * 3 + 1] == qy && a[i * 3 + 2] == qz) {
                c[i]++;
                return;
            }
        }
        c[8]++; // девятое и дальше — в общий счёт «прочие»
    }

    /** Строка журнала проверки нормали для места where (0–2 — части в прежнем порядке, 3 — поздние части). */
    static String normProbeText(int where) {
        StringBuilder sb = new StringBuilder();
        sb.append(dbgNormMatch[where][0]).append(" equal to the normal the textured pieces ended with, ").append(dbgNormMatch[where][1])
                .append(" not equal, ").append(dbgNormMatch[where][2]).append(" with that normal unknown; values seen: ");
        boolean any = false;
        for (int i = 0; i < 8 && dbgNormCnt[where][i] > 0; i++) {
            sb.append(any ? ", " : "").append(String.format(java.util.Locale.ROOT, "(%.3f %.3f %.3f) x%d", dbgNormSeen[where][i * 3],
                    dbgNormSeen[where][i * 3 + 1], dbgNormSeen[where][i * 3 + 2], dbgNormCnt[where][i]));
            any = true;
        }
        if (dbgNormCnt[where][8] > 0) {
            sb.append(", others x").append(dbgNormCnt[where][8]);
        }
        return sb.append(any ? "" : "none").toString();
    }

    static void normProbeReset() {
        for (int w = 0; w < 4; w++) {
            java.util.Arrays.fill(dbgNormCnt[w], 0);
            java.util.Arrays.fill(dbgNormMatch[w], 0);
        }
        dbgNormProbeFail = null;
    }

    /** Место для поздней части; null — рисовать сразу (не тот кадр, очередь полна или нормаль печати неизвестна). */
    private static Late lateSlot(int kind, RevealMesh m) {
        if (!late) {
            normProbe(kind, curOk, CUR[0], CUR[1], CUR[2]);
            return null;
        }
        boolean nrm = !CloneDissolve.shadow;
        if (lateN >= LATE_MAX || nrm && !curOk) {
            if (lateN >= LATE_MAX) {
                dbgLateOver++;
            } else {
                dbgLateNow++;
            }
            return null;
        }
        Late o = LATE[lateN++];
        o.kind = kind;
        o.m = m;
        o.heart = lateHeart;
        o.offset = false;
        if (nrm) {
            o.nx = CUR[0];
            o.ny = CUR[1];
            o.nz = CUR[2];
        }
        dbgLateOps++;
        return o;
    }

    /**
     * В прежнем порядке кромка и светодиоды, отрисовавшись, выключали сдвиг глубины, включённый волной мышц: следующее
     * готовое с текстурой (части тела без общего дерева печати) рисовалось уже без него. Запись поздней части делает то же.
     */
    private static void lateOffsetEnds() {
        if (latePoly) {
            GlStateManager.disablePolygonOffset();
            latePoly = false;
        }
    }

    /**
     * Поздние части печати машины te — на экран. Зовёт отрисовщик машины после проекторов, на матрицах модели машины;
     * end — нормаль последней вершины проекторов (null — неизвестна: тогда после захода она не возвращается).
     * Состояние OpenGL после захода — как после проекторов (текстура включена, цвет белый, отсечение и освещение
     * включены, карта света прежняя, нормаль прежняя).
     */
    static void flushLate(TileReplicator te, float[] end) {
        int n = lateN;
        if (n == 0) {
            return;
        }
        lateN = 0;
        late = false;
        if (lateTe != te) {
            RenderDebug.must(te, "late clone parts of another machine dropped: " + n);
            return;
        }
        boolean nrm = !CloneDissolve.shadow;
        if (nrm) {
            if (end != null) { // сейчас текущая нормаль — та, которой кончились проекторы
                estX = end[0];
                estY = end[1];
                estZ = end[2];
            } else {
                estX = estY = estZ = Float.NaN;
                dbgLateNoEnd++;
            }
        }
        dbgLateFlush++;
        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        GlStateManager.pushMatrix();
        GlStateManager.translate(CENTER_X, lateFeet, CENTER_Z); // те же матрицы, что в render
        GlStateManager.rotate(180, 0, 1, 0);
        GlStateManager.scale(SCALE, SCALE, SCALE);
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240, 240);
        GlStateManager.disableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableCull();
        GlStateManager.disableBlend();
        int glows = 0, ledOps = 0;
        for (int i = 0; i < n; i++) { // изнанки: непрозрачные, списками
            Late o = LATE[i];
            if (o.kind == L_GLOW) {
                glows++;
            } else if (o.kind == L_LEDS) {
                ledOps++;
            }
            if (o.kind != L_CUT) {
                continue;
            }
            lateEnter(o, nrm);
            if (o.offset) {
                GlStateManager.enablePolygonOffset();
                GlStateManager.doPolygonOffset(-1, -1);
            }
            cutDraw(o.m, o.a, o.b, o.rgb);
            if (o.offset) {
                GlStateManager.disablePolygonOffset();
            }
            lateLeave(o);
        }
        if (glows > 0) { // кромки всех печатей — одно включение смешивания
            glowBegin();
            try {
                for (int i = 0; i < n; i++) {
                    Late o = LATE[i];
                    if (o.kind == L_GLOW) {
                        lateEnter(o, nrm);
                        glowKeys(o.m, o.a, o.b, o.f, o.band, o.rgb);
                        lateLeave(o);
                    }
                }
            } finally {
                glowEnd();
            }
        }
        if (ledOps > 0) {
            float t = ledTime(te);
            ledsBegin();
            try {
                for (int i = 0; i < n; i++) {
                    Late o = LATE[i];
                    if (o.kind == L_LEDS) {
                        lateEnter(o, nrm);
                        ledsKeys(o.m, o.a, o.b, o.c, o.rgb, o.units, t);
                        lateLeave(o);
                    }
                }
            } finally {
                ledsEnd();
            }
        }
        for (int i = 0; i < n; i++) {
            LATE[i].m = null;
            LATE[i].units = null;
        }
        if (nrm && end != null) {
            normalTo(end[0], end[1], end[2]);
        }
        GlStateManager.enableTexture2D();
        GlStateManager.color(1, 1, 1, 1);
        GlStateManager.enableCull();
        GlStateManager.enableLighting();
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
        GlStateManager.popMatrix();
    }

    /** Перед поздней частью: нормаль её печати и, у сердца, его сдвиг с наклоном (как в heartPrint). */
    private static void lateEnter(Late o, boolean nrm) {
        if (nrm) {
            normalTo(o.nx, o.ny, o.nz);
            normProbe(3, true, o.nx, o.ny, o.nz);
        }
        if (o.heart) {
            GlStateManager.pushMatrix();
            GlStateManager.translate(heartX, heartY, heartZ);
            GlStateManager.rotate((float) Math.toDegrees(heartTilt), 0, 0, 1);
        }
    }

    private static void lateLeave(Late o) {
        if (o.heart) {
            GlStateManager.popMatrix();
        }
    }
    private static int[][] innerVessels, innerNerves;
    /**
     * Органы (stage5b/organvol14.py): грани как у сосудов, c — пиксель палитры 64x1 (по 4 тона на орган). После стадии
     * органов сосуды и нервы рисуются списками vesselsOut и nervesOut — без граней, которые закрыли органы.
     */
    private static final ResourceLocation ORGANS_PALETTE = tex("clone_organs_palette");
    private static int[][] innerOrgans, innerVesselsOut, innerNervesOut;
    /** Ширина палитр объёма, пикселей. */
    private static final int INNER_PAL_W = 16, ORGAN_PAL_W = 64;
    /** Радиус волны органов от центра сердца, пиксели клона: самая дальняя грань органа (считается при загрузке). */
    private static float organR = 9;
    /** Воксели объёмов для печати (clone_inner.json: nervesVox, vesselsVox, organsVox — четвёрки x, y, z0, n по z). */
    private static int[] voxNerves, voxVessels, voxOrgans;
    /**
     * Печать по вокселям (Антон 22.11: «каждый воксель печатается лазером, во время печати у него текстура печати, после —
     * бирюзовый, остывающий до конечного цвета»; «квадратики матрицы могут плавно переливаться в рамках цвета печати»;
     * лист voxel_led_v1 — мелкий рисунок внутри вокселя рябит, поэтому воксель — один светодиод матрицы).
     * [0] объём нервов, [1] объём сосудов, [2] органы; собирается при первом показе.
     */
    private static final PrintMesh[] PRINT = new PrintMesh[3];
    /**
     * Цели лучей (Антон 22.11: «лазеры отрисовывали реальные воксели»): центры печатаемых вокселей по ключам волны —
     * мозг, сердце, оболочки, кости, объёмы (только воксели, у которых при печати видна хоть одна грань).
     */
    private static Targets brainT, heartT, skeletonT;
    private static final Targets[] SHELL_T = new Targets[2], PRINT_T = new Targets[3];
    /** Сколько тиков луч держит один воксель, прежде чем перейти к следующему. */
    private static final int VOXEL_HOLD = 2;
    /** Из скольких случайных вокселей полосы печати проектор берёт ближайший по высоте к своей линзе. */
    private static final int VOXEL_TRIES = 8;
    /**
     * Зона проектора по высоте (пиксели клона от линзы): воксель дальше берётся, только если ближе нет (Антон 23.11:
     * в конце стадии костей печатались кисти, ступни и череп сразу, проекторы метались по рейке, а лучи верхних к ногам
     * шли сквозь грудную клетку).
     */
    private static final float VOXEL_ZONE = 5;
    /** Групп светодиодов (фаза перелива), наименьшая толщина печатаемого слоя в ключах, скорость перелива (1/с). */
    private static final int LED_GROUPS = 4, PRINT_BAND = 8;
    /**
     * Сдвиг глубины печатаемых вокселей (Антон 23.11: мерцание на печатаемых вокселях нервов): боковые грани кубиков у
     * ребра коробки лежат в плоскости лицевых граней кубиков соседней стороны, объёмы мозга и нервов местами совпадают
     * с кубиками оболочки — у совпадающих граней разный сдвиг, ближе всех лица кубиков оболочек и костей.
     */
    private static final int[] LED_CUBE_UNITS = {-2, -5}, LED_VOLUME_UNITS = {-3}, LED_ORGAN_UNITS = {-4};
    /** Яркость граней светодиода: верх, бока по z, бока по x и низ. */
    private static final float[] LED_SHADES = {1F, 0.8F, 0.62F};
    /** Наборов светодиодов в одном ярусе сдвига глубины: группы перелива × яркости граней. */
    private static final int LED_SETS = LED_GROUPS * 3;
    private static final float LED_SPEED = 0.6F;
    /**
     * Готовый объём без обрезки (стадия выращена — большую часть времени) — в списке отображения, собирается один раз:
     * каждый кадр только вызов списка. Растущий объём — в волне своего слоя (RevealMesh).
     * [0] нервы, [1] сосуды, [2] нервы и [3] сосуды после стадии органов, [4] органы.
     */
    private static final int[] INNER_LIST = {-1, -1, -1, -1, -1};
    /**
     * Коробки мозга и сердца (stage5b/brainbox12.py, heartbox12.py): [x0, y0, z0, x1, y1, z1, u, v, [скрытые грани]] в пикселях
     * клона; у сердца — относительно его центра до наклона, файл: {center, tilt, boxes}. Грань скрыта, если её целиком
     * закрывает соседняя коробка. ORGAN_LIST: [0] мозг, [1] сердце — по одному списку.
     */
    private static final ResourceLocation BRAIN_BOXES = new ResourceLocation(MatterRebirth.MOD_ID, "models/entity/clone_brain_boxes.json");
    private static final ResourceLocation HEART_BOXES = new ResourceLocation(MatterRebirth.MOD_ID, "models/entity/clone_heart_boxes.json");
    private static float[][] brainBoxes, heartBoxes;
    private static final int[] ORGAN_LIST = {-1, -1};
    /** Волна нервов на мозге: грани и свечение кромки (собирается при первом показе). */
    private static RevealMesh brainWave;
    /** Печать сердца в волне сосудов (heartWave): грани, остывание, изнанка, светодиоды. */
    private static RevealMesh heartWave;
    /** Толщина печатаемого слоя мозга и сердца в ключах (organVoxels). */
    private static int brainBand = PRINT_BAND, heartBand = PRINT_BAND;
    /**
     * 5н-3: толщина печатаемой полосы объёма в ключах (кости рук и ног; мышцы рук и ног, обычные и тонкие руки) — не
     * меньше наибольшей разницы ключей клетки объёма и соседа, который печатается позже, + 1: иначе в срезе щель.
     */
    private static volatile int skeletonVolBand = PRINT_BAND;
    private static final int[] MUSCLE_VOL_BAND = {PRINT_BAND, PRINT_BAND};
    /** Первый набор светодиодов объёма в сетках скелета и мышц: третий ярус после двух ярусов кубиков оболочки. */
    private static final int VOLUME_LEDS = 3 + 2 * LED_SETS;
    private static boolean reloadHook;

    // --- рост волной (раскадровка clone-birth, Антон 21.11) ---

    /** Волны: скелет от центров окостенения, нервы от мозга, сосуды и органы от сердца, мышцы (номера — как у слоёв; 5 — кожа). */
    private static final int SKELETON_WAVE = 1, NERVE_WAVE = 2, VESSEL_WAVE = 3, MUSCLE_WAVE = 4, ORGAN_WAVE = 6, DESTROY_WAVE = 7;
    /** Отбор клеток застывшего тела (Cells.cutKind): кожа, выросшая снизу до своей высоты. */
    private static final int SKIN_CUT = 8;
    /** Слой, который растёт на стадии i (0..5): нервы, сосуды, органы, скелет, мышцы, кожа (Антон 21.11). */
    private static final int[] STAGE_LAYER = {2, 3, 6, 1, 4, 5};
    /** Центр волны сосудов: над сердцем (heart12.CENTER + (0,3; 1,1), сердце поднято 21.11), как в раскадровке. */
    private static final float VESSEL_X = 1.5F, VESSEL_Y = 21F;
    /** Ширина кромки у скелета (как в раскадровке: уже, чем у нервов и сосудов). */
    private static final float SKELETON_BAND = 0.035F;
    /** Волна скелета: кость, свечение кромки (собирается при первом показе). */
    private static RevealMesh skeletonWave;
    /**
     * Окна мышц по частям (доли роста стадии мышц), порядок Part: голова, туловище, правая и левая рука, правая и левая
     * нога. Туловище первым, голова последней.
     */
    private static final float[][] MUS_WIN = {{0.74F, 1}, {0, 0.3F}, {0.2F, 0.6F}, {0.25F, 0.65F}, {0.4F, 0.82F}, {0.45F, 0.87F}};
    /** Кромка фронта: ширина по доле волны у нервов и сосудов (свечение гаснет к хвосту) и у мышц (срез). */
    private static final float GLOW_BAND = 0.05F;
    /** Слои под мышцей исчезают чуть раньше, чем она ложится (как в раскадровке). */
    /** Изнанка растущих мышц, костей и объёмов (видна в просветах) — на столько пикселей клона внутрь от лица. */
    private static final float INSET = 0.03125F;
    /** Глубина вокселя печати поверхностей (как у объёмов — 1/4 пикселя клона). */
    private static final float VOX = 0.25F;
    /** Изнанка растущего — ровный цвет печати, приглушённый (без узора и бегущей сетки: Антон 22.11). */
    private static final float INSIDE_DIM = 0.45F;
    /**
     * Зазоры против мерцания (Антон 22.11: грани на одной плоскости мерцали), в пикселях клона. Грани объёма (воксели
     * 1/4 пикселя) стоят на сетке 1/4, мышцы и кожа — на целых, поэтому кости, оболочки и мозг сдвинуты с этой сетки
     * на 1/16 и больше: кости уже на BONE_IN с каждой стороны (кроме бока руки у туловища), концы костей — на BONE_GAP
     * от торцов оболочек; оболочка нервов больше ванильной (0,25) на NERVE_SHELL, сосудов — на VESSEL_SHELL (на 1/8
     * над нервами: при 1/16 изнанка среза сосудов, на 1/32 внутри, ложилась на оболочку нервов); мозг больше на BRAIN_GROW.
     * Голова и туловище (Антон 22.11 «вены под мышцы»): оболочки внутри мышц — голова 7,5 вместо 8,5, туловище
     * 7,5 x 3,5 (сосуды на 1/16 под мышцами), череп и рёбра на 0,3 уже (HEAD_IN, RIB_IN); туловище 11,75..23,5,
     * голова от 24,5: у шеи и плеч бока и крышки оболочек не на одной плоскости друг с другом, с крышками рук и с низом мозга.
     * Грани объёма не двигаются: прежний сдвиг внутрь вокселя оставлял трубки открытыми (Антон 22.11, дыры на спине).
     */
    /** Кожа над мышцами (было 0,05 — ближе 1/16, мерцало издали). */
    private static final float SKIN_IN = 0.0625F;
    private static final float NERVE_SHELL = 0.0625F, VESSEL_SHELL = 0.1875F, BONE_GAP = 0.125F,
            BONE_IN = 0.0625F, BRAIN_GROW = 0.0625F;
    /**
     * Череп и рёбра уже ванильных на столько с каждой стороны (внутри оболочек). Бока рёбер — на 0,375: на 0,3125
     * они легли бы на внутреннюю грань оболочки нервов руки (3,6875); череп — так же (низ черепа не ложится на верх
     * костей рук, мозг внутри с зазором 1/16). Мозг прежний; органы поджаты внутрь рёбер (x ±3,5, z ±1,5;
     * tools/clone/organvol14.py squeeze, Антон 22.11 «Поджать органы внутрь»).
     */
    private static final float HEAD_IN = 0.375F, RIB_IN = 0.3125F, RIB_SIDE_IN = 0.375F;
    /**
     * Кости: x0, y0, z0, x1, y1, z1 — голова, туловище, руки, ноги (ванильный скелет на BONE_IN уже; концы рук и ног,
     * низ туловища и черепа — на BONE_GAP от торцов оболочек; ноги сдвинуты вверх на столько же, стыки закрыты без щелей;
     * внутренний бок руки — вровень с боком туловища, он не рисуется).
     */
    private static final float[][] BONES = {
            {-4 + HEAD_IN, 24 - BONE_GAP, -4 + HEAD_IN, 4 - HEAD_IN, 32 - HEAD_IN, 4 - HEAD_IN},
            {-4 + RIB_SIDE_IN, 12 + BONE_GAP, -2 + RIB_IN, 4 - RIB_SIDE_IN, 24 - BONE_GAP, 2 - RIB_IN},
            {-6 + BONE_IN, 12 + BONE_GAP, -1 + BONE_IN, -4 + RIB_SIDE_IN, 24 - BONE_GAP, 1 - BONE_IN},
            {4 - RIB_SIDE_IN, 12 + BONE_GAP, -1 + BONE_IN, 6 - BONE_IN, 24 - BONE_GAP, 1 - BONE_IN},
            {-3 + BONE_IN, BONE_GAP, -1 + BONE_IN, -1 - BONE_IN, 12 + BONE_GAP, 1 - BONE_IN},
            {1 + BONE_IN, BONE_GAP, -1 + BONE_IN, 3 - BONE_IN, 12 + BONE_GAP, 1 - BONE_IN}};
    /** Кусочек волны — столько текселей: оболочки и мышцы — пиксель клона (4 текселя), скелет — тексель (пиксель). */
    private static final int CELL4 = 4, CELL1 = 1;
    /** Сетки волны: [0] нервы, [1] сосуды — оболочка, объём внутри и свечение кромки. */
    private static final RevealMesh[] SHELL_WAVE = new RevealMesh[2];
    /** Мышцы по частям: [тонкие руки][часть] — лицо, срез на фронте, изнанка. */
    private static final RevealMesh[][] MUSCLE_WAVES = new RevealMesh[2][6];
    /** Цели лучей на мышцах: центры кубиков-светодиодов [тонкий][часть] по ключам (собираются с MUSCLE_WAVES). */
    private static final Targets[][] MUSCLE_T = new Targets[2][6];
    /**
     * Укрытие мышцами: [вид · 2 + тонкие руки][часть], вид 0 — скелет, 1 — сосуды, 2 — нервы; ключ кусочка — по клеткам
     * мышц над ним (MUSCLE_CELLS).
     */
    private static final RevealMesh[][] COVER = new RevealMesh[6][6];
    /** Клетки мышц [тонкие руки][часть]: {nx, ny, nz, x0, y0, z0, x1, y1, z1, ключ} — записываются при сборке их волны. */
    @SuppressWarnings("unchecked")
    private static final java.util.List<float[]>[][] MUSCLE_CELLS = new java.util.List[2][6];
    /** Готовые слои целиком: [слой 1..5][тонкие руки] — один список на все части (геометрия не зависит от ресурсов). */
    private static final int[][] STATIC = {{-1, -1}, {-1, -1}, {-1, -1}, {-1, -1}, {-1, -1}, {-1, -1}};

    /** Сброс объёма и сеток волны после перезагрузки ресурсов (вызывается в потоке отрисовки). */
    private static void resetMeshes() {
        dropPrebuilds(); // до сброса дерева печати: фоновая работа его читает
        RenderDebug.event(null, "resources reloaded: clone meshes and lists freed, rebuilt on next draw");
        CloneDissolve.reload();
        dropFrozen();
        RenderDebug.reset();
        innerVessels = innerNerves = innerOrgans = innerVesselsOut = innerNervesOut = null;
        brainBoxes = heartBoxes = null;
        frontRange = null; // зависит от сердца и органов
        java.util.Arrays.fill(TREE, null); // дерево печати — от текстур и json
        java.util.Arrays.fill(TREE_MAT, null);
        for (byte[][] k : HOLO_KEYS) {
            k[0] = k[1] = null;
        }
        musTree = null;
        treeDone = false;
        innerDone = false;
        WARM.clear(); // клон снова ждёт дерева и сеток в фоне, а не собирает их в кадре
        for (int[] lists : new int[][]{INNER_LIST, ORGAN_LIST}) {
            for (int i = 0; i < lists.length; i++) {
                if (lists[i] >= 0) {
                    GLAllocation.deleteDisplayLists(lists[i]);
                    lists[i] = -1;
                }
            }
        }
        if (brainWave != null) {
            brainWave.delete();
            brainWave = null;
        }
        if (heartWave != null) {
            heartWave.delete();
            heartWave = null;
        }
        if (skeletonWave != null) {
            skeletonWave.delete();
            skeletonWave = null;
        }
        for (int i = 0; i < PRINT.length; i++) {
            if (PRINT[i] != null) {
                PRINT[i].mesh.delete();
                PRINT[i] = null;
            }
        }
        for (int i = 0; i < SHELL_WAVE.length; i++) {
            if (SHELL_WAVE[i] != null) {
                SHELL_WAVE[i].delete();
                SHELL_WAVE[i] = null;
            }
        }
        for (RevealMesh[][] all : new RevealMesh[][][]{MUSCLE_WAVES, COVER}) {
            for (RevealMesh[] row : all) {
                for (int p = 0; p < row.length; p++) {
                    if (row[p] != null) {
                        row[p].delete();
                        row[p] = null;
                    }
                }
            }
        }
    }

    /** F3+T и смена пакета ресурсов: json и картинки прочитать заново, сетки собрать при следующем показе. */
    private static void hookReload() {
        if (!reloadHook && Minecraft.getMinecraft().getResourceManager() instanceof net.minecraft.client.resources.IReloadableResourceManager) {
            reloadHook = true;
            ((net.minecraft.client.resources.IReloadableResourceManager) Minecraft.getMinecraft().getResourceManager())
                    .registerReloadListener(manager -> resetMeshes());
        }
    }
    /**
     * Сердце (v12, stage5b/heart12.py): центр и наклон вокруг z (рад; плюс — верхушка влево и вниз) из clone_heart_boxes.json,
     * здесь — значения по умолчанию; с какой доли роста сосудов видно.
     */
    private static float heartX = 1.2F, heartY = 19.9F, heartZ = -0.1F, heartTilt = 0.3F;

    private enum Part { HEAD, BODY, ARM_R, ARM_L, LEG_R, LEG_L }

    // --- журнал отрисовки (RenderDebug, настройка debugLog): что нарисовано у клона в этом кадре ---
    private static final StringBuilder DRAWN = new StringBuilder();
    private static boolean dbg;
    private static final String[] LAYER_NAME = {"-", "skeleton", "nerves", "vessels", "muscles", "skin", "organs"};

    /** Для теста: какой веткой и с какой долей тела нарисован клон в камере и в окне машины (должны совпадать). */
    static String dbgBranchWorld = "", dbgBranchGui = "";
    static float dbgWavesWorld, dbgWavesGui;

    private static void branch(String s, float waves) {
        if (dbgGui) {
            dbgBranchGui = s;
            dbgWavesGui = waves;
        } else if (!CloneDissolve.shadow) {
            dbgBranchWorld = s;
            dbgWavesWorld = waves;
        }
    }

    private static void drawn(String s) {
        if (dbg) {
            DRAWN.append(DRAWN.length() > 0 ? ", " : "").append(s);
        }
    }

    /** Состояние части под мышцами или в волне: не начата, растёт (укрыта частично), готова (укрыта целиком). */
    private static String partState(float c) {
        return c <= 0 ? "-" : c >= 0.999F ? "full" : "part";
    }

    private static RevealMesh built(String name, RevealMesh m) {
        if (m == null) {
            return null;
        }
        RenderDebug.event(null, "built " + name + ": faces per set " + java.util.Arrays.toString(m.quads));
        return m;
    }

    /** Сборка сетки; при сборе дерева печати (treeCollect) — без списков: сетка выбрасывается. */
    private static RevealMesh mesh(RevealMesh.Builder b) {
        return treeCollect != 0 ? null : b.build();
    }

    private CloneRenderer() {
    }

    private static ResourceLocation tex(String name) {
        return new ResourceLocation(MatterRebirth.MOD_ID, "textures/entity/" + name + ".png");
    }

    /**
     * Нарисовать клона. Вызывается отрисовщиком машины в координатах модели (1/16 блока, лицо машины — z = 0),
     * до полупрозрачного слоя (стекло ложится поверх).
     */
    static void render(RenderReplicator renderer, TileReplicator te, float partialTicks) {
        boolean decaying = te.isDecaying();
        boolean dead = decaying && te.isDead(); // обмякшая поза — только у погибшего; тело под корзиной стоит как стояло
        int st = te.getStage();
        float f = te.getShownGrowth(partialTicks);
        // меньше 1/20 пикселя клона не рисуется: иначе на площадке видны донца коробок ступней
        boolean growing = growing(te, f);
        if (!decaying && st == 0 && !growing) {
            return;
        }
        GlStateManager.pushMatrix();
        // та же система координат, что у концов лучей проекторов (toModel): центр площадки, ступни с покачиванием
        GlStateManager.translate(CENTER_X, feetPx(te, partialTicks), CENTER_Z);
        GlStateManager.rotate(180, 0, 1, 0); // перед клона (+z) — к лицу машины (−z модели)
        GlStateManager.scale(SCALE, SCALE, SCALE);

        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        int light = light(te);
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, light & 0xFFFF, light >>> 16);
        if (dead) {
            // обмякший клон наклонён вперёд (голова выходит пикселей на 9 перед ступнями, затылок — на 3 назад):
            // сдвинуть назад, чтобы он был посередине камеры (Антон 08.11)
            GlStateManager.translate(0, 0, -DEAD_SHIFT);
        }
        if (lateN != 0) { // заход прошлой машины не состоялся (сбой в её отрисовщике): её части не рисовать здесь
            RenderDebug.must(te, "late clone parts left from the previous machine dropped: " + lateN);
            lateN = 0;
        }
        lateTe = te;
        lateFeet = feetPx(te, partialTicks);
        long t0 = System.nanoTime();
        FRAME_BUILT.setLength(0);
        PHASES.setLength(0);
        phT = t0;
        long gc0 = RenderDebug.on() ? gcMs() : 0;
        long wr0 = RenderDebug.writeNs;
        int gcN0 = gcCount;
        body(te, f, growing, te.getDecayLeft(partialTicks));
        long dt = System.nanoTime() - t0;
        dbgWorstNs = Math.max(dbgWorstNs, dt);
        if (dt > SLOW_FRAME && RenderDebug.on()) { // измерение, а не догадка: что именно в этом кадре стоило время
            // пауза сборщика мусора попадает в замер как наша работа: рядом — сколько её было за этот кадр (12.12)
            long gc = gcMs() - gc0;
            // always: строку срезал ограничитель частоты (прогон 9: в итоге 2 кадра, в журнале одна строка)
            RenderDebug.always(te, String.format(java.util.Locale.ROOT, "slow clone frame %.1f ms at stage %d%s: built this frame [%s]; parts over 0.3 ms [%s]; "
                            + "garbage collector %d ms (%d runs); writing journal lines %.1f ms", dt / 1e6, st, growing ? " growing" : "", FRAME_BUILT, PHASES,
                    gc, gcCount - gcN0, (RenderDebug.writeNs - wr0) / 1e6));
            dbgSlow++;
        }
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
        GlStateManager.popMatrix();
    }

    /**
     * Клон в окне машины на месте пунктирного каркаса (5б+, Антон 08.11): те же слои и срез, что в камере, в проекции
     * макетов окна (поворот 30°, наклон 25°), без покачивания. x, y — экранная точка начала координат каркаса
     * (ступни, левый передний угол фигуры в его системе), unit — пикселей окна на пиксель клона, z — над фоном окна.
     * f — доля роста текущей стадии (окно сглаживает её так же, как линию печати, чтобы срез и линия шли вместе).
     * Погибший клон — как в камере: бледный и обмякший (Антон 08.11, вместо красного каркаса). Возвращает true,
     * если что-то нарисовано.
     */
    /** Отладка: body рисует клона в окне машины (renderGui), а не в камере. */
    private static boolean dbgGui;

    static boolean renderGui(TileReplicator te, float f, float x, float y, float z, float unit) {
        int st = te.getStage();
        boolean growing = growing(te, f);
        boolean decaying = te.isDecaying(), dead = decaying && te.isDead(); // обмякшая поза — только у погибшего
        if (!decaying && st == 0 && !growing) {
            return false;
        }
        boolean depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST), lit = GL11.glIsEnabled(GL11.GL_LIGHTING);
        GlStateManager.pushMatrix();
        GlStateManager.translate(x, y, z);
        GlStateManager.scale(unit, unit, unit);
        // проекция каркаса (GuiReplicator.project): экран x = x1, вниз = −y2, к зрителю = −глубина
        GlStateManager.rotate(180, 1, 0, 0);
        GlStateManager.rotate(-25, 1, 0, 0);
        GlStateManager.rotate(30, 0, 1, 0);
        // каркас стоит как клон в камере: перед фигуры к −z, тело x 0..8, z 0..4
        GlStateManager.translate(4, 0, 2);
        GlStateManager.rotate(180, 0, 1, 0);
        if (dead) {
            GlStateManager.translate(0, 0, -DEAD_SHIFT); // как в камере: обмякшая фигура посередине
        }
        GlStateManager.enableDepth();
        GlStateManager.depthMask(true);
        dbgGui = true; // журнал: окно — своими строками (иначе строки камеры и окна чередовались каждый кадр)
        boolean wasShadow = CloneDissolve.shadow;
        CloneDissolve.guiTimers(te, true);
        CloneDissolve.shadow = CloneDissolve.gui = true; // распад в окне — тот же, что в камере, но без пыли
        try {
            body(te, f, growing, te.getDecayLeft(Minecraft.getMinecraft().getRenderPartialTicks()));
        } finally {
            dbgGui = false;
            CloneDissolve.shadow = wasShadow;
            CloneDissolve.gui = false;
            CloneDissolve.guiTimers(te, false);
        }
        // окно рисуется дальше плоским (линия печати, подтверждение корзины): глубина клона им не мешает
        GlStateManager.clear(GL11.GL_DEPTH_BUFFER_BIT);
        if (!depth) {
            GlStateManager.disableDepth();
        }
        if (!lit) {
            GlStateManager.disableLighting();
        }
        GlStateManager.popMatrix();
        GlStateManager.color(1, 1, 1, 1);
        return true;
    }

    /**
     * 5з: коробки слоёв для лучей проекторов — x0, y0, z0, x1, y1, z1 в пикселях клона (скелет и оболочки; у оболочек —
     * на 0,25 шире костей, как в shell).
     */
    private static final float[][] SKEL_BOXES = {{-3.75F, 24, -3.75F, 3.75F, 31.75F, 3.75F}, {-3.75F, 12, -1.75F, 3.75F, 24, 1.75F},
            {-6, 12, -1, -3.75F, 24, 1}, {3.75F, 12, -1, 6, 24, 1}, {-3, 0, -1, -1, 12, 1}, {1, 0, -1, 3, 12, 1}};
    private static final float[][] SHELL_BOXES = {{-3.75F, 24.5F, -3.75F, 3.75F, 31.75F, 3.75F}, {-3.75F, 11.75F, -1.75F, 3.75F, 23.5F, 1.75F},
            {-6.25F, 12, -1.25F, -3.75F, 24, 1.25F}, {3.75F, 12, -1.25F, 6.25F, 24, 1.25F}, {-3.25F, 0, -1.25F, -0.75F, 12, 1.25F},
            {0.75F, 0, -1.25F, 3.25F, 12, 1.25F}};
    static final float[][] MUSCLE_BOXES = {{-4, 24, -4, 4, 32, 4}, {-4, 12, -2, 4, 24, 2}, {-8, 12, -2, -4, 24, 2},
            {4, 12, -2, 8, 24, 2}, {-4, 0, -2, 0, 12, 2}, {0, 0, -2, 4, 12, 2}};
    /** Мышцы при тонком скине: руки 3 пикселя, с 11,5 (как muscle). */
    static final float[][] MUSCLE_BOXES_SLIM = {{-4, 24, -4, 4, 32, 4}, {-4, 12, -2, 4, 24, 2}, {-7, 11.5F, -2, -4, 23.5F, 2},
            {4, 11.5F, -2, 7, 23.5F, 2}, {-4, 0, -2, 0, 12, 2}, {0, 0, -2, 4, 12, 2}};
    /**
     * На мышцах проектор i ведёт свою часть — со своей стороны клона (Антон 22.11: луч не должен идти через всю модель
     * к дальней части): передние углы — рука и нога своей стороны (угол 0 у +x — левые, угол 1 у −x — правые), задние —
     * голова и туловище.
     */
    private static final Part[] PJ_PART = {Part.ARM_L, Part.LEG_L, Part.ARM_R, Part.LEG_R, Part.HEAD, Part.BODY, Part.HEAD, Part.BODY};
    /**
     * Если в выбранном месте граней фронта нет — ближайшее место с ним: шаги 1/32 пути в обе стороны (луч не скачет,
     * а сдвигается вместе с фронтом).
     */
    private static final int TRIES = 33;

    /** Доля пути для попытки t: q, q + 1/32, q − 1/32, q + 2/32, … */
    private static float tryAt(float q, int t) {
        float o = ((t + 1) / 2) / 32F * (t % 2 == 1 ? 1 : -1);
        float v = q + o;
        return v - (float) Math.floor(v);
    }

    /** Найденная точка фронта (пиксели клона) — общий массив, без выделений в кадре. */
    private static final float[] HIT = new float[3];

    /**
     * Часть p — со стороны проектора (px — x его угла в координатах клона): голова и туловище — с любой, руки и ноги —
     * только своей стороны (правые у −x). К дальней руке или ноге луч шёл бы мимо или сквозь туловище, а ближе к ней
     * стоит другой проектор.
     */
    private static boolean nearPart(int p, float px) {
        return p < 2 || (p == 2 || p == 4 ? px < 0 : px > 0);
    }

    /**
     * 5з: точка, в которую светит проектор i, — прямо на фронте волны растущего слоя (Антон 21.11: лучи должны вести
     * то, что печатается). Где слой печатается вокселями (все слои, мышцы — по дереву печати), — печатаемый воксель
     * (voxelTarget); дальше — прежний поиск фронта: на гранях коробок слоя, видимых из угла проектора (mx, mz — его место в модели машины),
     * высота находится из той же формулы волны, что у кусочков (wave), — луч всегда на кромке и движется непрерывно.
     * Только части со стороны проектора (nearPart, Антон 22.11: луч шёл через всю модель к дальней руке или ноге), у
     * туловища — только грань к проектору (бока закрыты руками). Скелет, нервы, сосуды и органы — по этим частям, где
     * фронт сейчас есть (у сфер от мозга и сердца верхние проекторы берут верхнюю ветвь, нижние — нижнюю); мышцы —
     * каждый проектор свою часть, пока она растёт, а если она не растёт — одну из растущих своей стороны; у туловища —
     * кольцо на грани к проектору. s — фаза обегания: целая часть выбирает часть (коробку),
     * дробная — место на гранях (туда-обратно). Результат — в координатах модели машины (1/16 блока, лицо — z = 0).
     * 1 — точка есть; 0 — фронта нет (не растёт, кожа, погибший): луч остаётся, где был; −1 — на мышцах ни одна часть
     * своей стороны сейчас не растёт: луч погашен, проектор едет к началу или концу своей части.
     */
    static int laserTarget(TileReplicator te, float partialTicks, float s, int i, float mx, float mz, float lx, float ly,
                           float lz, float[] out, float[] hold) {
        if (te.isDecaying() || !shown(te)) {
            return 0; // клон ещё не показан (первый показ ждёт фоновой подготовки): луч остаётся, где был
        }
        float f = te.getShownGrowth(partialTicks);
        if (!growing(te, f) || STAGE_LAYER[te.getStage()] == 5) {
            return 0;
        }
        boolean hi = i % 2 == 0;
        // угол проектора в координатах клона (обратное toModel)
        float px = (CENTER_X - mx) / SCALE, pz = (CENTER_Z - mz) / SCALE;
        // линза проектора (где он сейчас) в координатах клона — для проверки, не пройдёт ли луч сквозь другую часть
        float feet = feetPx(te, partialTicks);
        LENS[0] = (CENTER_X - lx) / SCALE;
        LENS[1] = (ly - feet) / SCALE;
        LENS[2] = (CENTER_Z - lz) / SCALE;
        // место на гранях ходит туда-обратно (а не по кругу с перескоком с конца пути в начало)
        float sq = s * 1.85F - (float) Math.floor(s * 1.85F);
        float q = 1 - Math.abs(2 * sq - 1);
        int base = (int) Math.floor(s);
        int g = STAGE_LAYER[te.getStage()]; // растущий слой
        int vr = voxelTarget(te, partialTicks, i, g, f, px, pz, out, hold);
        if (vr != 0) {
            // −2: у слоя есть воксели, но в полосе печати их пока нет (начало стадии) или ни до одного не дотянуться —
            // луча нет, а не прежний поиск по коробкам оболочки (видео Антона 23.11: лучи в пустую «коробку» вокруг мозга)
            return vr == -2 ? 0 : vr;
        }
        if (g == 4) { // мышцы без дерева печати: прежний поиск фронта по граням части
            if (musTree != null) {
                return 0; // по дереву — только воксели (сетка мышц ещё не собрана)
            }
            // свою часть, пока она растёт; иначе — помогать растущим своей стороны (Антон 21.11: лучи не должны
            // простаивать; 22.11: но и не тянуться через всю модель)
            int p = PJ_PART[i & 7].ordinal();
            if (!(musclePart(p, f) > 0 && musclePart(p, f) < 1)) {
                int n = 0;
                for (int k = 0; k < 6; k++) {
                    float tk = musclePart(k, f);
                    n += tk > 0 && tk < 1 && nearPart(k, px) ? 1 : 0;
                }
                if (n == 0) {
                    park(p, musclePart(p, f) >= 1, slim(te));
                    toModel(te, partialTicks, HIT[0], HIT[1], HIT[2], out);
                    return -1;
                }
                int pick = i % n;
                for (int k = 0; k < 6; k++) {
                    float tk = musclePart(k, f);
                    if (tk > 0 && tk < 1 && nearPart(k, px) && pick-- == 0) {
                        p = k;
                        break;
                    }
                }
            }
            float tp = clampToFront(4, p, musclePart(p, f), px, pz);
            boolean slim = slim(te);
            // фронт на видимых гранях; нет — ближайшая к нему доля, где он есть (у краёв окна части)
            for (int k = 0; k <= SEEK; k++) {
                float pr = seek(tp, k);
                if (pr > 0 && pr < 1 && muscleFront(p, pr, q, px, pz, slim) && !blocked(4, slim)) {
                    toModel(te, partialTicks, HIT[0], HIT[1], HIT[2], out);
                    return 1;
                }
            }
            return 0;
        }
        // фронт на видимых гранях какой-нибудь части; ещё не дошёл до поверхности или уже прошёл её —
        // ближайшая доля, где он есть: луч у места, где печать начнётся или где закончилась, а не застывший
        // части — только со стороны проектора (nearPart)
        float fc = clampToFront(g, g == ORGAN_WAVE ? Part.BODY.ordinal() : -1, f, px, pz); // органы — только в туловище
        for (int k = 0; k <= SEEK; k++) {
            float pr = seek(fc, k);
            for (int j = 0; j < 6; j++) {
                int p = Math.floorMod(base + j, 6);
                if ((g != ORGAN_WAVE || p == Part.BODY.ordinal()) && nearPart(p, px) && shellFront(g, p, pr, hi, q, px, pz)
                        && !blocked(g, false)) {
                    toModel(te, partialTicks, HIT[0], HIT[1], HIT[2], out);
                    return 1;
                }
            }
        }
        return 0;
    }

    /**
     * Луч — в настоящий печатаемый воксель (Антон 22.11): из вокселей полосы печати растущего слоя g (ключи
     * top − band + 1 .. top) со стороны проектора берётся случайный, на VOXEL_HOLD тиков, — из VOXEL_TRIES случайных
     * ближайший по высоте к месту, куда смотрит линза (проектор не мечется по рейке); луч не идёт сквозь другую часть.
     * 2 — нашёлся (в out — точка в координатах машины), −2 — у слоя есть воксели, но подходящего сейчас нет (луч
     * гаснет или стоит на прошлом), 0 — у слоя вокселей нет (мышцы: прежний поиск по фронту).
     * <p>
     * hold — выбранный воксель проектора {x, y, z (пиксели клона), ключ, полоса, слот, слой}; x = NaN — нет. Пока он не
     * вышел из полосы печати и слот выбора тот же, луч остаётся на нём (23.11: выбор зависел от того, где линза сейчас, и
     * на паузе проектор 7 метался между двумя вокселями 110 раз в секунду, луч — через раз сквозь руку). Виден ли луч
     * из нынешнего места линзы, решает LaserProjectors (beamCrosses).
     */
    private static int voxelTarget(TileReplicator te, float partialTicks, int i, int g, float f, float px, float pz, float[] out,
                                   float[] hold) {
        int top = revealed(f);
        if (top < 0) {
            return 0;
        }
        Targets[] ts = TS;
        int[] bands = TS_BAND;
        int nt = 0;
        if (g == NERVE_WAVE || g == VESSEL_WAVE) {
            int k = g - NERVE_WAVE;
            if (SHELL_WAVE[k] != null && SHELL_T[k] != null) {
                ts[nt] = SHELL_T[k];
                bands[nt++] = PRINT_BAND;
            }
            if (PRINT[k] != null && PRINT_T[k] != null) {
                ts[nt] = PRINT_T[k];
                bands[nt++] = PRINT[k].band;
            }
            Targets o = g == NERVE_WAVE ? (brainWave != null ? brainT : null) : (heartWave != null ? heartT : null);
            if (o != null) {
                ts[nt] = o;
                bands[nt++] = g == NERVE_WAVE ? brainBand : heartBand;
            }
        } else if (g == ORGAN_WAVE) {
            if (PRINT[2] != null && PRINT_T[2] != null) {
                ts[nt] = PRINT_T[2];
                bands[nt++] = PRINT[2].band;
            }
        } else if (g == SKELETON_WAVE && skeletonWave != null && skeletonT != null) {
            ts[nt] = skeletonT;
            bands[nt++] = PRINT_BAND;
        } else if (g == MUSCLE_WAVE && musTree != null) { // ключи мышц общие на всё тело — только по дереву печати
            int v = slim(te) ? 1 : 0;
            for (int p = 0; p < 6; p++) {
                if (MUSCLE_WAVES[v][p] != null && MUSCLE_T[v][p] != null) {
                    ts[nt] = MUSCLE_T[v][p];
                    bands[nt++] = PRINT_BAND;
                }
            }
        }
        if (nt == 0) {
            return 0;
        }
        int count = 0;
        for (int a = 0; a < nt; a++) {
            for (int key = Math.max(0, top - bands[a] + 1); key <= top; key++) {
                count += ts[a].n[key];
            }
        }
        if (count == 0) {
            hold[0] = Float.NaN;
            return -2;
        }
        long slot = te.getWorld().getTotalWorldTime() / VOXEL_HOLD;
        float slotF = (float) (slot % 1000000);
        if (!Float.isNaN(hold[0]) && hold[5] == slotF && hold[6] == g && hold[3] <= top && hold[3] > top - hold[4]) {
            toModel(te, partialTicks, hold[0], hold[1], hold[2], out);
            return 2;
        }
        // сторона проектора: воксели не дальше 1 пикселя за серединой клона по x и по z
        float sx = Math.signum(px), sz = Math.signum(pz);
        float[] h = HIT;
        float aimY = LENS[1] - (i % 2 == 0 ? 2.4F : -2.4F) / SCALE; // куда смотрит линза (как want_y у проектора)
        // прошлая точка луча этого проектора (out на входе, NaN — нет): следующий воксель — поблизости, луч обходит
        // соседние, а не прыгает через всю модель (переезд сквозь тело)
        boolean hasPrev = !Float.isNaN(out[0]);
        float feet = feetPx(te, partialTicks);
        float qx = hasPrev ? (CENTER_X - out[0]) / SCALE : 0, qy = hasPrev ? (out[1] - feet) / SCALE : 0,
                qz = hasPrev ? (CENTER_Z - out[2]) / SCALE : 0;
        float bestD = Float.MAX_VALUE, bx = 0, by = 0, bz = 0;
        int pk = 0, pb = 0, bk = 0, bb = 0;
        boolean slim = slim(te);
        float lensY = LENS[1], lift = (i % 2 == 0 ? 2.4F : -2.4F) / SCALE; // линза над целью (верхний) или под ней
        for (int tr = 0, ok = 0; tr < VOXEL_TRIES * 4 && ok < VOXEL_TRIES; tr++) {
            int hsh = (int) (slot * 0x9E3779B1L + i * 0x85EBCA77L + tr * 0xC2B2AE3DL);
            hsh ^= hsh >>> 15;
            hsh *= 0x2C1B3C6D;
            hsh ^= hsh >>> 12;
            int pick = Math.floorMod(hsh, count);
            for (int a = 0; a < nt && pick >= 0; a++) {
                for (int key = Math.max(0, top - bands[a] + 1); key <= top; key++) {
                    int n = ts[a].n[key];
                    if (pick < n) {
                        ts[a].get(key, pick, h);
                        pick = -1;
                        pk = key;
                        pb = bands[a];
                        break;
                    }
                    pick -= n;
                }
            }
            if (pick >= 0 || h[0] * sx < -1 || h[2] * sz < -1 || blocked(g, slim)) {
                continue;
            }
            // и оттуда, где линза встанет у этой цели: по пути к ней луч не должен пройти сквозь тело
            LENS[1] = h[1] + lift;
            boolean there = blocked(g, slim);
            LENS[1] = lensY;
            if (there) {
                continue;
            }
            ok++;
            float dl = Math.abs(h[1] - lensY);
            float dy = Math.abs(h[1] - aimY) + (dl > VOXEL_ZONE ? 100 + dl : 0);
            if (hasPrev) {
                float ex = h[0] - qx, ey = h[1] - qy, ez = h[2] - qz;
                dy += (float) Math.sqrt(ex * ex + ey * ey + ez * ez);
            }
            if (dy < bestD) {
                bestD = dy;
                bx = h[0];
                by = h[1];
                bz = h[2];
                bk = pk;
                bb = pb;
            }
        }
        if (bestD == Float.MAX_VALUE) {
            hold[0] = Float.NaN;
            return -2;
        }
        hold[0] = bx;
        hold[1] = by;
        hold[2] = bz;
        hold[3] = bk;
        hold[4] = bb;
        hold[5] = slotF;
        hold[6] = g;
        toModel(te, partialTicks, bx, by, bz, out);
        return 2;
    }

    private static final Targets[] TS = new Targets[6];
    private static final int[] TS_BAND = new int[6];

    /** Размер вокселя печати в координатах машины (для вспышки под лучом). */
    static float voxelSize() {
        return VOX * SCALE;
    }

    /**
     * Доли волны, на которых фронт есть на боковых гранях: [волна 1..6, без кожи 5][часть][грань −x, +x, −z, +z] = {мин, макс}
     * (считаются один раз по сетке в 1/4 пикселя). Прижимать долю — только по граням, видимым из угла проектора:
     * начало волны может быть на невидимой ему стороне (позвоночник — сзади).
     */
    private static float[][][][] frontRange;

    private static float clampToFront(int g, int part, float prog, float px, float pz) {
        if (frontRange == null) {
            ensureTrees();
            loadInner(); // волны сосудов и органов — от сердца из файла
            frontRange = new float[6][6][4][];
            for (int w : new int[]{SKELETON_WAVE, NERVE_WAVE, VESSEL_WAVE, MUSCLE_WAVE, ORGAN_WAVE}) {
                float[][] boxes = w == 4 ? MUSCLE_BOXES : w == 1 ? SKEL_BOXES : SHELL_BOXES;
                for (int p = 0; p < 6; p++) {
                    float[] b = boxes[p];
                    for (int face = 0; face < 4; face++) {
                        float lo = 9, hi = -9;
                        boolean xf = face < 2;
                        float fixed = b[face == 0 ? 0 : face == 1 ? 3 : face == 2 ? 2 : 5];
                        float a0 = xf ? b[2] : b[0], a1 = xf ? b[5] : b[3];
                        for (float y = b[1]; y <= b[4] + 1e-3F; y += 0.25F) {
                            for (float t = a0; t <= a1 + 1e-3F; t += 0.25F) {
                                float d = xf ? wave(w, p, fixed, y, t) : wave(w, p, t, y, fixed);
                                lo = Math.min(lo, d);
                                hi = Math.max(hi, d);
                            }
                        }
                        frontRange[w - 1][p][face] = new float[]{lo, hi};
                    }
                }
            }
        }
        float[][] boxes = g == 4 ? MUSCLE_BOXES : g == 1 ? SKEL_BOXES : SHELL_BOXES;
        float lo = 9, hi = -9;
        for (int p = 0; p < 6; p++) {
            if (part >= 0 ? p != part : !nearPart(p, px)) {
                continue;
            }
            float[] b = boxes[p];
            boolean fx = sideOpen(p, b, px), fz = pz < b[2] || pz > b[5];
            for (int face = 0; face < 4; face++) {
                boolean vis = face == 0 ? fx && px < b[0] : face == 1 ? fx && px > b[3] : face == 2 ? fz && pz < b[2] : fz && pz > b[5];
                if (vis || !fx && !fz) {
                    lo = Math.min(lo, frontRange[g - 1][p][face][0]);
                    hi = Math.max(hi, frontRange[g - 1][p][face][1]);
                }
            }
        }
        return lo > hi ? prog : Math.max(lo + 0.01F, Math.min(hi - 0.01F, prog));
    }

    /** Поиск ближайшей доли с фронтом (если у края его нет на видимых гранях): шагов и шаг, к середине. */
    private static final int SEEK = 5;
    private static final float SEEK_STEP = 0.02F;

    private static float seek(float prog, int k) {
        return prog < 0.5F ? Math.min(0.5F, prog + k * SEEK_STEP) : Math.max(0.5F, prog - k * SEEK_STEP);
    }

    /**
     * Видна ли проектору боковая (по x) грань коробки b части p: у рук и ног — только наружная (правая сторона клона —
     * к −x, внутренняя грань у неё x1); у туловища — нет (бока закрыты руками: луч шёл бы сквозь руку); у головы — к
     * проектору.
     */
    private static boolean sideOpen(int p, float[] b, float px) {
        if (p == 1) {
            return false;
        }
        return p >= 2 ? (p == 2 || p == 4 ? px < b[0] : px > b[3]) : px < b[0] || px > b[3];
    }

    /**
     * Место на гранях коробки b части p, видимых из (px, pz): доля q пути по ним (ближняя грань по z, затем по x) → x, z
     * в HIT. У рук и ног грань к туловищу или к другой ноге закрыта — только наружная, у туловища боков нет (sideOpen).
     * Проектор не сбоку — весь периметр.
     */
    private static void onFaces(int p, float[] b, float q, float px, float pz) {
        float x0 = b[0], x1 = b[3], z0 = b[2], z1 = b[5], w = x1 - x0, d = z1 - z0;
        boolean fx = sideOpen(p, b, px), fz = pz < z0 || pz > z1;
        float xs = px < x0 ? x0 : x1, zs = pz < z0 ? z0 : z1;
        if (fx && fz) {
            float l = q * (w + d);
            if (l < w) {
                HIT[0] = x0 + l;
                HIT[2] = zs;
            } else {
                HIT[0] = xs;
                HIT[2] = z0 + (l - w);
            }
        } else if (fz) {
            HIT[0] = x0 + q * w;
            HIT[2] = zs;
        } else if (fx) {
            HIT[0] = xs;
            HIT[2] = z0 + q * d;
        } else {
            float l = q * 2 * (w + d);
            if (l < w) {
                HIT[0] = x0 + l;
                HIT[2] = z1;
            } else if ((l -= w) < d) {
                HIT[0] = x1;
                HIT[2] = z1 - l;
            } else if ((l -= d) < w) {
                HIT[0] = x1 - l;
                HIT[2] = z0;
            } else {
                HIT[0] = x0;
                HIT[2] = z0 + (l - w);
            }
        }
    }

    /**
     * Скелет (1), нервы (2), сосуды (3) и органы (6, только туловище): на видимых гранях кости или оболочки части p — высота, где wave(...) = prog. Пробует TRIES мест
     * около q; у сфер (голова нервов, туловище, голова и руки сосудов) — сначала ветвь hi по всем местам, затем другую.
     */
    private static boolean shellFront(int g, int p, float prog, boolean hi, float q, float px, float pz) {
        float[] b = (g == SKELETON_WAVE ? SKEL_BOXES : SHELL_BOXES)[p];
        for (int br = 0; br < 2; br++) { // сначала своя ветвь по всем местам — верхний проектор не скачет вниз
            boolean up = hi == (br == 0);
            for (int t = 0; t < TRIES; t++) {
                onFaces(p, b, tryAt(q, t), px, pz);
                float y = shellY(g, p, prog, HIT[0], HIT[2], up);
                if (!Float.isNaN(y) && y >= b[1] && y <= b[4]) {
                    HIT[1] = y;
                    return true;
                }
            }
        }
        return false;
    }

    /** Высота фронта волны g части p над точкой (x, z) — обращение формул wave; NaN — фронта над ней нет. */
    private static float shellY(int g, int p, float prog, float x, float z, boolean up) {
        if (g == SKELETON_WAVE) {
            float k;
            switch (p) {
                case 1: // |y − 18| = (d·7,5/0,45 − расстояние до позвоночника) / 0,3
                    k = (prog * 7.5F / 0.45F - len(x, 0, z + 2)) / 0.3F;
                    return k < 0 ? Float.NaN : up ? 18 + k : 18 - k;
                case 0: { // на боковых гранях черепа (max(|x|, |z|) = 4) — линия по высоте
                    if (Math.max(Math.abs(x), Math.abs(z)) < 3.99F) {
                        return Float.NaN;
                    }
                    float a = (prog - 0.25F) / 0.45F * 1.25F;
                    return a < 0 || a > 1 ? Float.NaN : 24 + 8 * a;
                }
                case 2:
                case 3:
                    k = 6 * (prog - 0.35F) / 0.45F;
                    return k < 0 ? Float.NaN : up ? 18 + k : 18 - k;
                default:
                    k = 6 * (prog - 0.5F) / 0.5F;
                    return k < 0 ? Float.NaN : up ? 6 + k : 6 - k;
            }
        }
        if (g == NERVE_WAVE) {
            switch (p) {
                case 0:
                    return sphereY(30 * prog, x, z, 28, up);
                case 1:
                    return 28 + Math.abs(x) * 0.8F + Math.abs(z) * 0.4F - 30 * prog;
                case 2:
                case 3:
                    return 32 + Math.abs(z) * 0.3F - 30 * prog;
                default:
                    return 28 + Math.abs(z) * 0.3F - 30 * prog;
            }
        }
        if (g == ORGAN_WAVE) { // сфера от центра сердца, на оболочке туловища
            return p == 1 ? sphereY(organR * prog, x - heartX, z - heartZ, heartY, up) : Float.NaN;
        }
        float hx = VESSEL_X, hy = VESSEL_Y;
        switch (p) {
            case 1:
                return sphereY(22 * prog, x - hx, z, hy, up);
            case 0:
                return sphereY(22 * prog - 5, x, z, 24, up);
            case 2:
            case 3: {
                float sx = p == 2 ? -5 : 5;
                return sphereY(22 * prog - len(sx - hx, 22 - hy, 0), x - sx, z, 22, up);
            }
            default: {
                float jx = p == 4 ? -2 : 2;
                return 12 + len(jx - hx, 12 - hy, 0) + Math.abs(z) * 0.3F - 22 * prog;
            }
        }
    }

    /** Высота на сфере радиуса r с центром на высоте cy над точкой (dx, dz) от её оси: верхняя или нижняя; NaN — нет. */
    private static float sphereY(float r, float dx, float dz, float cy, boolean up) {
        float h = r * r - dx * dx - dz * dz;
        if (r <= 0 || h < 0) {
            return Float.NaN;
        }
        float k = (float) Math.sqrt(h);
        return up ? cy + k : cy - k;
    }

    /**
     * Мышцы части p при её доле tp: туловище — кольцо max(|x|/4, |y−18|/6) = tp на грани к проектору; руки, ноги и
     * голова — на видимых гранях высота, где (вдоль + угол/3)/1,3334 = tp.
     */
    private static boolean muscleFront(int p, float tp, float q, float px, float pz, boolean slim) {
        float[] b = (slim ? MUSCLE_BOXES_SLIM : MUSCLE_BOXES)[p];
        if (p == 1) {
            float a = 4 * tp, h = 6 * tp, l = q * 4 * (a + h);
            float x, y;
            if (l < 2 * a) {
                x = -a + l;
                y = 18 + h;
            } else if ((l -= 2 * a) < 2 * h) {
                x = a;
                y = 18 + h - l;
            } else if ((l -= 2 * h) < 2 * a) {
                x = a - l;
                y = 18 - h;
            } else {
                x = -a;
                y = 18 - h + (l - 2 * a);
            }
            HIT[0] = x;
            HIT[1] = y;
            HIT[2] = pz > 0 ? b[5] : b[2];
            return true;
        }
        float cx = p == 2 ? -6 : p == 3 ? 6 : p == 4 ? -2 : p == 5 ? 2 : 0;
        for (int t = 0; t < TRIES; t++) {
            onFaces(p, b, tryAt(q, t), px, pz);
            float ang = (float) (Math.atan2(HIT[2], HIT[0] - cx) / (Math.PI * 2)) + 0.5F;
            float along = 1.3334F * tp - ang / 3;
            if (along < 0 || along > 1) {
                continue;
            }
            float y = p == 0 ? 24 + 8 * along : p <= 3 ? 24 - 12 * along : 12 - 12 * along;
            if (y >= b[1] && y <= b[4]) {
                HIT[1] = y;
                return true;
            }
        }
        return false;
    }

    /** Луч погашен: проектор стоит у начала (у плеча, таза, шеи, середины) или конца части. */
    private static void park(int p, boolean end, boolean slim) {
        float[] b = (slim ? MUSCLE_BOXES_SLIM : MUSCLE_BOXES)[p];
        HIT[0] = (b[0] + b[3]) / 2;
        HIT[2] = b[5];
        HIT[1] = p == 1 ? 18 : p == 0 ? (end ? 32 : 24) : p <= 3 ? (end ? b[1] : b[4]) : (end ? 0 : 12);
    }

    /**
     * Точка, откуда начинается волна растущей стадии, — для калибровки лучей: мозг (нервы), сердце (сосуды и органы),
     * позвоночник (скелет), середина туловища спереди (мышцы); кожа и прочее — пол площадки. В координатах модели машины.
     */
    static void waveOrigin(TileReplicator te, float partialTicks, float[] out) {
        int st = te.getStage();
        int layer = st >= 0 && st < STAGE_LAYER.length ? STAGE_LAYER[st] : 0;
        switch (layer) {
            case 2:
                toModel(te, partialTicks, 0, 28, 0, out);
                break;
            case 3:
            case 6:
                loadInner();
                toModel(te, partialTicks, heartX, heartY, heartZ, out);
                break;
            case 1:
                toModel(te, partialTicks, 0, 18, -2, out);
                break;
            case 4:
                toModel(te, partialTicks, 0, 18, 2, out);
                break;
            default:
                out[0] = CENTER_X;
                out[1] = 2.3F;
                out[2] = CENTER_Z;
        }
    }

    /**
     * Отладка (RenderDebug): проходит ли луч из o в e (координаты модели машины) сквозь очертания другой части растущего
     * слоя (не той, где цель) глубже полупикселя клона. Очертания чуть ужаты (0,05), чтобы луч по касательной не
     * считался. Имя первой такой части или null.
     */
    static String beamCrosses(TileReplicator te, float partialTicks, float ox, float oy, float oz, float[] e) {
        int st = te.getStage();
        int g = st >= 0 && st < STAGE_LAYER.length ? STAGE_LAYER[st] : 0;
        if (g == 0 || g == 5) {
            return null;
        }
        float feet = feetPx(te, partialTicks);
        int p = crossPart(g, slim(te), (CENTER_X - ox) / SCALE, (oy - feet) / SCALE, (CENTER_Z - oz) / SCALE,
                (CENTER_X - e[0]) / SCALE, (e[1] - feet) / SCALE, (CENTER_Z - e[2]) / SCALE);
        return p < 0 ? null : Part.values()[p].name();
    }

    /**
     * Часть растущего слоя g (кроме той, где цель b), сквозь очертания которой проходит отрезок a → b (пиксели клона)
     * глубже полупикселя, или −1. Очертания ужаты на 0,05, чтобы касание не считалось. Без выделений памяти.
     */
    private static final float[] CROSS_D = new float[6];

    private static int crossPart(int g, boolean slim, float ax, float ay, float az, float bx, float by, float bz) {
        float dx = bx - ax, dy = by - ay, dz = bz - az;
        float len = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (len < 0.5F) {
            return -1;
        }
        float[][] boxes = g == 4 ? (slim ? MUSCLE_BOXES_SLIM : MUSCLE_BOXES) : g == 1 ? SKEL_BOXES : SHELL_BOXES;
        // цель в части (на грани или внутри: нервы, сосуды) — входить в неё лучу положено, но только в ту, где цель (или
        // ближайшую): рёбра у бока лежат в 0,3 пикселя и от кости руки, и луч к ним шёл сквозь руку (журнал 23.11). На мышцах
        // цель — воксель у самой поверхности: в свою часть луч входит неглубоко, её тоже проверяем
        int own = 0; // биты частей, в которые входить можно (цель внутри — все такие; рядом — одна ближайшая)
        if (g != 4) {
            float[] dist = CROSS_D;
            float best = 0.3F;
            for (int p = 0; p < 6; p++) {
                float[] b = boxes[p];
                float ex = Math.max(0, Math.max(b[0] - bx, bx - b[3])), ey = Math.max(0, Math.max(b[1] - by, by - b[4])),
                        ez = Math.max(0, Math.max(b[2] - bz, bz - b[5]));
                dist[p] = Math.max(ex, Math.max(ey, ez));
                best = Math.min(best, dist[p]);
            }
            for (int p = 0; p < 6; p++) {
                if (dist[p] < 0.3F && dist[p] <= best + 1e-3F) {
                    own |= 1 << p;
                }
            }
        }
        for (int p = 0; p < 6; p++) {
            float[] b = boxes[p];
            if ((own >> p & 1) != 0) {
                continue;
            }
            float t0 = 0, t1 = 1;
            for (int k = 0; k < 3 && t0 <= t1; k++) {
                float o = k == 0 ? ax : k == 1 ? ay : az, d = k == 0 ? dx : k == 1 ? dy : dz;
                float lo = b[k] + 0.05F, hi = b[k + 3] - 0.05F;
                if (Math.abs(d) < 1e-6F) {
                    if (o <= lo || o >= hi) {
                        t0 = 2;
                    }
                    continue;
                }
                float u = (lo - o) / d, v = (hi - o) / d;
                t0 = Math.max(t0, Math.min(u, v));
                t1 = Math.min(t1, Math.max(u, v));
            }
            if ((t1 - t0) * len > 0.5F) { // глубже полупикселя клона (задеть угол — не в счёт)
                return p;
            }
        }
        return -1;
    }

    /** Линза проектора, для которого ищется точка (пиксели клона). */
    private static final float[] LENS = new float[3];

    /**
     * Луч из линзы к найденной точке HIT прошёл бы сквозь другую часть (журнал 22.11: задний левый — через левую руку,
     * верхние — через низ головы; Антон 22.11: «лазер может пересекать всю модель»).
     */
    private static boolean blocked(int g, boolean slim) {
        return crossPart(g, slim, LENS[0], LENS[1], LENS[2], HIT[0], HIT[1], HIT[2]) >= 0;
    }

    /** Отладка: начало волны растущей стадии в координатах клона — для строки калибровки. */
    static String originName(TileReplicator te) {
        int st = te.getStage();
        int layer = st >= 0 && st < STAGE_LAYER.length ? STAGE_LAYER[st] : 0;
        return layer == 2 ? "brain" : layer == 3 || layer == 6 ? "heart" : layer == 1 ? "spine" : layer == 4 ? "body front" : "floor";
    }

    /** Части кадра клона дольше 0,3 мс — для строки «slow clone frame» (12.12: одиночные кадры 8–30 мс без названной причины). */
    private static final StringBuilder PHASES = new StringBuilder();
    private static long phT;
    /** /mrtest: худший кадр клона и число долгих кадров с начала прогона. */
    static long dbgWorstNs;
    static int dbgSlow;
    private static int gcCount;

    private static void ph(String name) {
        long now = System.nanoTime(), d = now - phT;
        phT = now;
        if (d > 300_000) {
            PHASES.append(PHASES.length() > 0 ? ", " : "").append(name).append(String.format(" %.1f", d / 1e6));
        }
    }

    /** Сколько всего миллисекунд работал сборщик мусора (и сколько раз — в gcCount). */
    private static long gcMs() {
        long ms = 0;
        int n = 0;
        for (java.lang.management.GarbageCollectorMXBean b : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            ms += Math.max(0, b.getCollectionTime());
            n += Math.max(0, b.getCollectionCount());
        }
        gcCount = n;
        return ms;
    }

    /** Кадр клона дольше этого — строка «slow clone frame» с тем, что в нём собиралось. */
    private static final long SLOW_FRAME = 8_000_000;

    /** Масштаб клона: пиксель клона в пикселях модели машины. */
    static final float SCALE = HEIGHT * 16 / 32;

    /**
     * Подъём ступней над началом модели машины, пиксели модели. 5н-10 (Антон 08.12): клон не покачивается — покачивание
     * осталось от жидкой UU в колбе, теперь тело неподвижно держит поле, и воксели, пути пыли и концы лучей совпадают
     * без подгонки.
     */
    static float feetPx(TileReplicator te, float partialTicks) {
        return FEET * 16;
    }

    /**
     * Точка клона (его пиксели) → координаты модели машины — ровно преобразование из render: перенос в центр площадки
     * на высоту ступней, поворот на 180° вокруг y (x → −x, z → −z), масштаб SCALE. Поворот по facing и 1/16 блока —
     * общие у отрисовщика машины для клона и лучей.
     */
    private static void toModel(TileReplicator te, float partialTicks, float x, float y, float z, float[] out) {
        out[0] = CENTER_X - x * SCALE;
        out[1] = feetPx(te, partialTicks) + y * SCALE;
        out[2] = CENTER_Z - z * SCALE;
    }

    /** Тонкие руки у мышц — по скину, как в body. */
    static boolean slim(TileReplicator te) {
        ItemStack pattern = te.getPattern();
        UUID id = pattern.isEmpty() ? null : ItemBloodSample.getOwnerId(pattern);
        CloneSkins.Skin skin = id != null ? CloneSkins.get(id, ItemBloodSample.getOwnerName(pattern), ItemBloodSample.getSkin(pattern))
                : CloneSkins.get(te.getOwnerId(), te.getOwnerName(), null);
        return skin != null && skin.slim;
    }

    /** Растёт ли слой текущей стадии настолько, что его видно (меньше 1/20 пикселя клона — нет). */
    private static boolean growing(TileReplicator te, float f) {
        return !te.isDecaying() && te.getStage() < TileReplicator.STAGES && f * 32 >= 0.05F;
    }

    /**
     * Сам клон в его координатах (пиксели модели, ступни y = 0, перед +z): слои, срез; погибший — обмякший,
     * распадается сверху: left — сколько тела осталось (0..1).
     */
    private static void body(TileReplicator te, float f, boolean growing, float left) {
        dbg = RenderDebug.on();
        DRAWN.setLength(0);
        late = latePoly = lateHeart = curOk = false;
        boolean decaying = te.isDecaying();
        boolean dead = decaying && te.isDead();
        // 5н-9: тело под корзиной застыло таким, каким было (стадия и доля её роста), и режется двумя волнами
        boolean frozen = decaying && !dead;
        int st = frozen ? te.getBodyStage() : te.getStage();
        if (frozen) {
            f = te.getBodyPart();
            growing = st < TileReplicator.STAGES && f * 32 >= 0.05F;
        }
        float waves = decaying ? Math.max(0, Math.min(1, left / Math.max(1e-6F, te.getDecayFrom()))) : 1;
        branch(decaying ? "plain" : "growth", waves);
        int g = st + 1;
        CloneSkins.Skin skin = null;
        if (decaying || st + (growing ? 1 : 0) >= 5) { // скин нужен и мышцам: при тонком скине руки тонкие
            ItemStack pattern = te.getPattern();
            UUID id = pattern.isEmpty() ? null : ItemBloodSample.getOwnerId(pattern);
            skin = id != null ? CloneSkins.get(id, ItemBloodSample.getOwnerName(pattern), ItemBloodSample.getSkin(pattern))
                    : CloneSkins.get(te.getOwnerId(), te.getOwnerName(), null);
        }
        boolean slim = skin != null && skin.slim;
        ph("skin lookup");

        GlStateManager.enableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableCull();
        GlStateManager.disableBlend();
        GlStateManager.enableAlpha();
        GlStateManager.alphaFunc(GL11.GL_GREATER, 0.1F);
        GlStateManager.color(1, 1, 1, 1);

        if (dead) {
            // бледная копия скина (PaleSkins); распад срезает сверху (в позе до наклона: срез наклонён вместе с телом)
            float clip = left >= 1 ? ALL : left * DECAY_TOP;
            hookReload();
            if (left >= 1 && !dbgGui) {
                CloneDissolve.prepare(te, skin, slim, true); // 5н-1+: сетки распада — заранее, пока тело цело
            }
            if (left < 1 && CloneDissolve.on() && CloneDissolve.drawBody(te, waves, slim, skin, true, -1)) { // и в окне машины: тот же вид, что в камере
                drawn("dead voxels (5н)");
                branch("dead voxels", waves); // 5н-1: распад вокселями рельефным фронтом, тело внутри — объёмом
            } else {
                layer(5, -ALL, clip, slim, skin, NO_TINT, true);
                drawn("dead skin" + (left < 1 ? " +cut" : ""));
                if (left < 1) {
                    cut(5, clip, slim, skin, Shimmer.color(te.getWorld()), true); // распад — перелив, как кольца (Антон 14.11)
                }
            }
        } else if (frozen && st >= TileReplicator.STAGES && skin != null) {
            // целый живой клон под корзиной: те же воксели кожи и объём, что у погибшего, но в своей позе и со своим скином
            hookReload();
            if (CloneDissolve.on() && CloneDissolve.drawBody(te, waves, slim, skin, true, false, -1)) {
                drawn("whole clone under destructor waves (5н-9)");
                branch("whole clone waves", waves);
            } else { // сетка ещё считается (или распад вокселями выключен): ровные срезы сверху и снизу
                layer(5, DW_Y - waves * DW_DN, DW_Y + waves * DW_UP, slim, skin, NO_TINT, false);
                drawn("whole clone, plain cuts");
            }
        } else if (frozen && st < TileReplicator.STAGES && CloneDissolve.on() && frozenBody(te, st, f, waves, slim, skin)) {
            drawn("frozen body under destructor waves (5н-9)");
            branch("frozen body waves", waves);
        } else {
            hookReload();
            if (!warm(te, st)) {
                drawn("hidden: print tree and stage meshes still loading");
                GlStateManager.enableCull();
                GlStateManager.enableLighting();
                if (dbg) {
                    RenderDebug.state(te, dbgGui ? "gui clone" : "clone", "stage " + st + " warming up: " + DRAWN);
                }
                return;
            }
            if (growing && st < TileReplicator.STAGES && !stageReady(te, st, slim)) {
                growing = false; // этот кадр — как до начала стадии: волна появится, когда её сетки загружены
                drawn("wave waits for its meshes");
            }
            ph("warm-up and stage meshes");
            prebuildAround(te, st);
            ph("prebuild around");
            // готовые слои — списком целиком; под растущими мышцами кости и сосуды — без кусочков, где мышца легла.
            // Готово st стадий: 1 — нервы, 2 — и сосуды (своя оболочка поверх нервов: на текстуре сосудов нервов нет —
            // Антон 22.11: «на этапе органы пропадают нервные окончания»), 3 — и органы (внутри, inside), 4 — и скелет,
            // 5 — мышцы, 6 — кожа
            int layer = growing ? STAGE_LAYER[st] : 0;
            boolean muscles = layer == 4;
            if (st >= 6) {
                staticLayer(5, slim, skin);
            } else if (st == 5) {
                staticLayer(4, slim, skin);
            } else {
                if (st >= 4) {
                    under(1, muscles, f, slim);
                }
                if (st >= 1) {
                    under(2, muscles, f, slim);
                }
                if (st >= 2) {
                    under(3, muscles, f, slim);
                }
            }
            ph("ready layers");
            // поздние части печати — только в камере, вне развёртывания и не в окне сравнения теста (см. lateAllowed)
            late = lateAllowed && !lateOff && !dbgGui && layer != 5; // у кожи частей печати нет
            inside(te, st, layer, growing, f);
            brain(st, layer, f);
            ph("inside and brain");
            if (layer == 1 || layer == 2 || layer == 3) {
                revealWave(te, layer, f);
            } else if (layer == ORGAN_WAVE) {
                organWave(te, f);
            } else if (layer == 4) {
                muscleWave(te, f, slim);
                if (!dbgGui && f > 0.5F) {
                    CloneDissolve.prepare(te, skin, slim, false); // 5н-4: сетка вокселей кожи — заранее, к началу её роста
                }
            } else if (layer == 5) {
                // кожа — печать снизу вверх со светящимся срезом
                float clip = f >= 1 ? ALL : f * 32;
                boolean roll = CloneDissolve.rollback(te);
                // 5н-1: откат кожи — рельефный фронт, воксели уходят пылью; 5н-4: кожа и растёт тем же рельефом, по
                // вокселю под лучом (сетка одна; пока она считается в фоне — ровный срез)
                if (f < 1 && !dbgGui && CloneDissolve.on() && CloneDissolve.drawBody(te, f, slim, skin, false, roll ? -1 : cutColor(te))) {
                    drawn(roll ? "skin rollback voxels (5н)" : "skin growth voxels (5н-4)");
                } else {
                    layer(5, -ALL, clip, slim, skin, NO_TINT, false);
                    drawn("wave skin" + (f < 1 ? " +cut" : ""));
                    if (f < 1) {
                        cut(5, clip, slim, skin, cutColor(te), false);
                    }
                }
            }
        }
        late = false;
        ph(dead ? "dead body" : "growing layer");
        if (!decaying && !dbgGui) {
            // 5н-4: рост стадий 0–4 — частицы материи летят из излучателей на места будущей печати
            CloneDissolve.stageGrow(te, growing && st <= 5 ? st : -1, f, CloneDissolve.rollback(te));
            // 5н-2: откат стадий 0–4 — воксели, которые сняла обратная волна, улетают пылью к излучателям
            CloneDissolve.stageDust(te, growing && st < 5 && CloneDissolve.rollback(te) ? st : -1, f);
        }
        ph("matter particles");
        GlStateManager.enableCull();
        GlStateManager.enableLighting();
        if (dbg) {
            String what = dead ? "dead" : growing ? "growing " + LAYER_NAME[STAGE_LAYER[st]] : "still";
            RenderDebug.state(te, dbgGui ? "gui clone" : "clone", "stage " + st + " " + what + (slim ? " slim" : "") + ": " + DRAWN);
            if (growing && !dead && !dbgGui) { // цвет кромки и среза по состоянию машины (рост, пауза, нет UU, откат)
                // перелив отката меняет цвет каждый кадр — в журнал «shimmer», а не число (23.11: 14 тыс. строк за откат)
                boolean shimmer = te.getLookLight() == dlx.matterrebirth.block.BlockReplicator.Light.ROLLBACK || te.getLookRollback();
                RenderDebug.state(te, "cut colour", (shimmer ? "shimmer" : String.format("#%06X", cutColor(te) & 0xFFFFFF))
                        + ", light " + te.getLookLight() + (te.getLookRollback() ? " rollback" : "") + (lite ? ", plain cut (no LEDs)" : ""));
            }
            if (dead || growing) {
                RenderDebug.state(te, dbgGui ? "gui progress" : "progress", dead ? "decay left " + (int) (left * 10) * 10 + "%"
                        : "stage " + st + " " + LAYER_NAME[STAGE_LAYER[st]] + " " + (int) (f * 10) * 10 + "%");
            }
        }
    }

    /** Готовый слой целиком — один список на все части (собирается при первом показе). */
    private static void staticLayer(int layer, boolean slim, CloneSkins.Skin skin) {
        drawn("ready " + LAYER_NAME[layer]);
        bindLayer(layer, skin, false);
        int v = layer >= 4 && slim ? 1 : 0;
        buildStatic(layer, v);
        int prevSrc = RenderDebug.src(RenderDebug.LAYERS);
        RenderDebug.list(STATIC[layer][v]);
        RenderDebug.src(prevSrc);
    }

    /** Список готового слоя (layer, тонкие руки v), если его ещё нет; вернёт, собран ли он сейчас. */
    private static boolean buildStatic(int layer, int v) {
        if (STATIC[layer][v] < 0) {
            long t0 = System.nanoTime();
            boolean slim = v == 1;
            int id = GLAllocation.generateDisplayLists(1);
            GlStateManager.glNewList(id, GL11.GL_COMPILE);
            Tessellator tess = Tessellator.getInstance();
            BufferBuilder buf = tess.getBuffer();
            buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL);
            Box b = new Box(buf, -ALL, ALL, NO_TINT, FACES);
            for (Part part : Part.values()) {
                boxes(b, layer, part, slim);
            }
            tess.draw();
            GlStateManager.glEndList();
            STATIC[layer][v] = id;
            listBuilt("ready " + LAYER_NAME[layer] + (v == 1 ? " slim" : ""), b.count + " faces, 1 list", t0);
            return true;
        }
        return false;
    }

    /** Журнал: собран небольшой список (сколько занял — в кадре, где собран) и что собрано в этом кадре. */
    private static void listBuilt(String name, String info, long t0) {
        double ms = (System.nanoTime() - t0) / 1e6;
        RenderDebug.event(null, String.format("built %s: %s, %.1f ms", name, info, ms));
        frameBuilt(name, ms);
    }

    /** Что собиралось в кадре (для строки «slow clone frame»). */
    private static final StringBuilder FRAME_BUILT = new StringBuilder();

    private static void frameBuilt(String name, double ms) {
        FRAME_BUILT.append(FRAME_BUILT.length() > 0 ? ", " : "").append(name).append(String.format(" %.1f ms", ms));
    }

    /**
     * Скелет (1), нервы (2) или сосуды (3) под мышцами: пока мышцы не растут — готовый список, на стадии мышц — по частям без
     * кусочков, над которыми мышца уже легла; часть, укрытая целиком, не рисуется. Ключи укрытия — те же, что у клеток
     * мышц над кусочком (cover), поэтому кость не пропадает раньше, чем над ней появится мышца (Антон 22.11).
     */
    private static void under(int layer, boolean muscles, float f, boolean slim) {
        if (!muscles) {
            staticLayer(layer, false, null);
            return;
        }
        bindLayer(layer, null, false);
        if (dbg) {
            StringBuilder sb = new StringBuilder("under muscles " + LAYER_NAME[layer] + " [");
            for (Part part : Part.values()) {
                sb.append(part.ordinal() > 0 ? " " : "").append(part).append(' ').append(partState(musclePart(part.ordinal(), f)));
            }
            drawn(sb.append(']').toString()); // full — часть укрыта целиком и не рисуется
        }
        int kind = layer == 1 ? 0 : layer == 3 ? 1 : 2;
        RenderDebug.src(RenderDebug.UNDER); // счёт вызовов (журнал); каждый рисующий шаг ставит свой источник сам
        if (musTree != null) { // одна сетка на всё тело (cover): кусочки укрытых частей — с ключами не выше фронта
            boolean any = false;
            for (Part part : Part.values()) {
                any |= musclePart(part.ordinal(), f) < 0.999F;
            }
            if (any) {
                cover(kind, Part.BODY, slim).draw(0, revealed(f) + 1, RevealMesh.KEYS - 1);
            }
            return;
        }
        for (Part part : Part.values()) {
            float c = musclePart(part.ordinal(), f);
            if (c >= 0.999F) {
                continue;
            }
            cover(kind, part, slim).draw(0, revealed(muscleProg(part.ordinal(), f)) + 1, RevealMesh.KEYS - 1);
        }
    }

    /**
     * Сколько части напечатано мышцами (0..1) при доле роста стадии мышц f: по окну части в дереве печати (musTree),
     * без дерева — по окну MUS_WIN.
     */
    private static float musclePart(int part, float f) {
        ensureTrees();
        float[] w = musTree != null ? musTree[part] : MUS_WIN[part];
        return Math.max(0, Math.min(1, (f - w[0]) / (w[1] - w[0])));
    }

    /** Ключи, проявившиеся при доле волны prog: −1 — ни одного. */
    private static int revealed(float prog) {
        return prog <= 0 ? -1 : prog >= 1 ? RevealMesh.KEYS - 1 : RevealMesh.key(prog);
    }

    /**
     * Скелет (1), нервы (2) или сосуды (3) растут волной. Скелет — проявившиеся кусочки, на фронте бирюзовая кромка
     * (при откате — цвет отката), гаснущая к хвосту, в просветах изнанка цвета среза. Нервы и сосуды печатаются
     * светодиодами (Антон 22.11, «воксель = светодиод»): оболочка — по пикселям (surfacePrint), объём внутри — по
     * вокселям (printWave), мозг в волне нервов — по пикселям своих коробок.
     */
    private static void revealWave(TileReplicator te, int layer, float f) {
        int top = revealed(f);
        if (top < 0) {
            return;
        }
        curOk = false; // до волны рисовались готовые слои, сердце, мозг: чем они кончились, не отслеживается
        RevealMesh m = layer == 1 ? skeletonWave() : shellWave(layer);
        drawn("wave " + LAYER_NAME[layer] + (layer == 2 ? " +brain" : "") + " +voxel print"
                + (f < 0.999F ? (layer == 1 ? " +inside" : "") + " +edge" : ""));
        bindLayer(layer, null, false);
        if (layer == 1) { // кость в просветах — сплошная, а не полая (Антон 22.11)
            surfacePrint(te, m, 3, 2, PRINT_BAND, top, f, LED_CUBE_UNITS);
            volumePrint(te, m, skeletonVolBand, top, f);
            return;
        }
        surfacePrint(te, m, 2, -1, PRINT_BAND, top, f, LED_CUBE_UNITS);
        printWave(te, printMesh(layer - 2), INNER_PALETTE, f);
        if (layer == 2) { // мозг — первым в волне нервов
            RevealMesh bm = brainWave();
            bind(BRAIN);
            surfacePrint(te, bm, 2, -1, brainBand, top, f, LED_ORGAN_UNITS);
        }
    }

    /**
     * 5н-3: объём под оболочкой (кости и мышцы рук и ног, volume) на фронте печати — кубики-светодиоды в полосе band
     * ключей за фронтом; без светодиодов (lite) и у готового слоя не рисуется.
     */
    private static void volumePrint(TileReplicator te, RevealMesh m, int band, int top, float f) {
        if (lite || f >= 0.999F) {
            return;
        }
        // нормаль — та, что осталась от готового с текстурой печати поверхности той же сетки (между ними отрисовки нет)
        leds(te, m, VOLUME_LEDS, Math.max(0, top - band + 1), top, cutColor(te), LED_VOLUME_UNITS);
    }

    /**
     * Печать поверхности светодиодами по пикселям: готовые кусочки (набор 0) — до фронта; на фронте, на PRINT_BAND
     * ключей, каждый непрозрачный тексель — светодиод (наборы ledBase.., группы перелива вразнобой); за фронтом остывание
     * из бирюзы (набор 1); inside ≥ 0 — изнанка в просветах (коробки мозга и сердца сплошные). Готовые и печатаемые
     * кусочки делят ключи, поэтому на одной плоскости не рисуются. Текстура слоя привязана заранее.
     */
    private static void surfacePrint(TileReplicator te, RevealMesh m, int ledBase, int inside, int band, int top, float f,
                                     int[] units) {
        RenderDebug.src(RenderDebug.WAVE);
        boolean open = f < 0.999F;
        if (lite) { // без светодиодов: готовые кусочки до фронта ровным срезом, изнанка в просветах остаётся
            m.draw(0, 0, top);
            drewTextured(m, top);
            if (open && inside >= 0) {
                insideCut(te, m, inside, top);
            }
            return;
        }
        int low = open ? top - band + 1 : top + 1;
        m.draw(0, 0, low - 1);
        drewTextured(m, low - 1);
        if (!open) {
            return;
        }
        if (inside >= 0) {
            insideCut(te, m, inside, top);
        }
        int rgb = cutColor(te);
        glowBand(m, 1, low - 1, (low - 0.5F) / RevealMesh.KEYS, GLOW_BAND, rgb);
        leds(te, m, ledBase, Math.max(0, low), top, rgb, units);
    }

    /**
     * Сердце в волне сосудов: коробки печатаются светодиодами по пикселям, ключ — волна сосудов в точке сердца
     * (с его сдвигом и наклоном), так что оно печатается первым; выращенное — бьётся (heart).
     */
    private static void heartPrint(TileReplicator te, float f) {
        int top = revealed(f);
        if (top < 0) {
            return;
        }
        drawn("heart led print" + (f < 0.999F ? " +edge" : ""));
        curOk = false; // до сердца рисовались готовые слои: чем они кончились, не отслеживается
        RevealMesh m = heartWave();
        GlStateManager.pushMatrix();
        GlStateManager.translate(heartX, heartY, heartZ);
        GlStateManager.rotate((float) Math.toDegrees(heartTilt), 0, 0, 1);
        bind(HEART);
        lateHeart = true; // поздние части сердца рисуются с тем же сдвигом и наклоном (lateEnter)
        surfacePrint(te, m, 2, -1, heartBand, top, f, LED_ORGAN_UNITS);
        lateHeart = false;
        GlStateManager.popMatrix();
    }

    /**
     * Изнанка растущего объёма — набор set (кусочки на INSET внутрь от лица) с ключами 0..top: сетка печати цвета среза,
     * как у мышц. В просветах ещё не выросших кусочков видна она, а не обратная сторона дальних граней — кость, мозг и
     * органы выглядят сплошными. Кусочки собраны один раз, в кадре — готовый диапазон списков.
     */
    private static void insideCut(TileReplicator te, RevealMesh m, int set, int top) {
        int rgb = cutColor(te);
        Late o = lateSlot(L_CUT, m);
        if (o != null) { // поздняя часть (flushLate): рисуется после проекторов, со сдвигом глубины волны мышц, если он был
            o.a = set;
            o.b = top;
            o.rgb = rgb;
            o.offset = latePoly;
            return;
        }
        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240, 240);
        GlStateManager.disableTexture2D();
        cutDraw(m, set, top, rgb);
        GlStateManager.enableTexture2D();
        GlStateManager.color(1, 1, 1, 1);
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
    }

    /** Изнанка — сами грани: текстура выключена, карта света 240. */
    private static void cutDraw(RevealMesh m, int set, int top, int rgb) {
        RenderDebug.src(RenderDebug.CUT);
        GlStateManager.resetColor();
        GlStateManager.color((rgb >> 16 & 255) / 255F * INSIDE_DIM, (rgb >> 8 & 255) / 255F * INSIDE_DIM, (rgb & 255) / 255F * INSIDE_DIM, 1);
        m.draw(set, 0, top);
    }

    /** Свечение кромки: кусочки набора set с ключами у фронта, прозрачность гаснет к хвосту на ширине band. */
    private static void glowBand(RevealMesh m, int set, int top, float f, float band, int rgb) {
        Late o = lateSlot(L_GLOW, m);
        if (o != null) { // поздняя часть (flushLate): кромки всех печатей машины — в одном включении смешивания
            o.a = set;
            o.b = top;
            o.f = f;
            o.band = band;
            o.rgb = rgb;
            lateOffsetEnds();
            return;
        }
        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240, 240);
        GlStateManager.disableTexture2D();
        glowBegin();
        try {
            glowKeys(m, set, top, f, band, rgb);
        } finally {
            glowEnd();
        }
        GlStateManager.enableTexture2D();
        GlStateManager.color(1, 1, 1, 1);
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
    }

    /** Состояние кромки: смешивание по прозрачности без записи глубины, сдвиг глубины поверх своих граней. Парой с glowEnd. */
    private static void glowBegin() {
        GlStateManager.enableBlend();
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.depthMask(false);
        GlStateManager.enablePolygonOffset();
        GlStateManager.doPolygonOffset(-1, -2);
        RevealMesh.begin(); // ключи кромки подряд из одного буфера: привязка и указатели — один раз
    }

    private static void glowEnd() {
        RevealMesh.end();
        latePoly = false; // сдвиг глубины волны мышц с этого места выключен (и когда кромка рисуется сразу)
        GlStateManager.disablePolygonOffset();
        GlStateManager.depthMask(true);
        GlStateManager.disableBlend();
    }

    /** Кромка — сами грани: ключи от фронта к хвосту, пока прозрачность выше отсечки. */
    private static void glowKeys(RevealMesh m, int set, int top, float f, float band, int rgb) {
        RenderDebug.src(RenderDebug.GLOW);
        float r = Math.min(1, (rgb >> 16 & 255) / 255F * 1.3F), gr = Math.min(1, (rgb >> 8 & 255) / 255F * 1.3F),
                b = Math.min(1, (rgb & 255) / 255F * 1.3F);
        for (int k = top; k >= 0; k--) {
            float e = Math.min(1, 1 - (f - (k + 0.5F) / RevealMesh.KEYS) / band);
            float a = 0.95F * e;
            if (a < 0.11F) { // отсечка прозрачности — 0,1
                break;
            }
            if (m.any(k, k)) {
                GlStateManager.resetColor(); // отрисовка с цветом вершин сбивает запомненный цвет
                GlStateManager.color(r, gr, b, a);
                m.draw(set, k, k);
            }
        }
    }

    /**
     * Мышцы печатаются светодиодами по текселям, как скелет (Антон 23.11: деревом от середины позвоночника, muscleTree):
     * готовое лицо (чуть ближе к камере — на одной плоскости с костями головы и туловища), остывание, изнанка в
     * просветах и светодиоды на фронте.
     */
    private static void muscleWave(TileReplicator te, float f, boolean slim) {
        if (dbg) {
            StringBuilder sb = new StringBuilder("wave muscles +voxel print [");
            for (Part part : Part.values()) {
                sb.append(part.ordinal() > 0 ? " " : "").append(part).append(' ').append(partState(musclePart(part.ordinal(), f)));
            }
            drawn(sb.append(']').toString());
        }
        bind(MUSCLE);
        ensureTrees();
        curOk = false;
        GlStateManager.enablePolygonOffset();
        GlStateManager.doPolygonOffset(-1, -1);
        latePoly = true; // изнанка, записанная поздней частью, рисуется с этим же сдвигом (flushLate)
        if (musTree != null) { // одна сетка на всё тело (muscleWave), ключи общие
            RevealMesh m = muscleWave(slim, Part.BODY);
            surfacePrint(te, m, 3, 2, PRINT_BAND, revealed(f), f, LED_CUBE_UNITS);
            volumePrint(te, m, MUSCLE_VOL_BAND[slim ? 1 : 0], revealed(f), f);
        } else {
            for (Part part : Part.values()) {
                int p = part.ordinal();
                if (musclePart(p, f) <= 0) {
                    continue;
                }
                float pr = muscleProg(p, f);
                surfacePrint(te, muscleWave(slim, part), 3, 2, PRINT_BAND, revealed(pr), pr, LED_CUBE_UNITS);
            }
        }
        latePoly = false;
        GlStateManager.disablePolygonOffset();
    }

    /**
     * Доля волны, по которой проявляются ключи мышц части: по дереву печати ключи общие на всё тело (f), по прежним
     * формулам — свои у части (окно MUS_WIN).
     */
    private static float muscleProg(int part, float f) {
        ensureTrees();
        return musTree != null ? f : musclePart(part, f);
    }

    /**
     * Внутри туловища, готовое: объём нервов (после стадии нервов), объём сосудов и сердце (после стадии сосудов),
     * органы (после стадии органов; сосуды и нервы тогда — без граней, закрытых органами), растущее сердце — на стадии
     * сосудов; растущий объём — в волне своего слоя (revealWave, organWave). Скрыто, когда мышцы закрыли туловище
     * целиком, и на коже. Всё готовое — по одному списку отображения.
     */
    private static void inside(TileReplicator te, int st, int layer, boolean growing, float f) {
        if (st >= 5 || layer == 4 && musclePart(Part.BODY.ordinal(), f) >= 0.999F) {
            drawn("inside hidden");
            return;
        }
        if (st >= 1) {
            drawn("inside " + (st >= 3 ? "nervesOut" : "nerves") + (st >= 2 ? st >= 3 ? "+vesselsOut+organs" : "+vessels" : ""));
        }
        if (st >= 1) {
            loadInner();
            bind(INNER_PALETTE);
            boolean out = st >= 3;
            inner(out ? 2 : 0, out ? innerNervesOut : innerNerves, INNER_PAL_W);
            if (st >= 2) {
                inner(out ? 3 : 1, out ? innerVesselsOut : innerVessels, INNER_PAL_W);
            }
            if (out) {
                bind(ORGANS_PALETTE);
                inner(4, innerOrgans, ORGAN_PAL_W);
            }
        }
        if (st >= 2) {
            heart(te, 1, true);
        } else if (layer == 3) {
            heartPrint(te, f); // сердце печатается первым в волне сосудов (от него они и расходятся)
        }
    }

    /**
     * Мозг готовый — после стадии нервов (растущий — в волне нервов, revealWave); в черепе виден сквозь глазницы,
     * скрыт, когда мышцы закрыли голову целиком, и на коже.
     */
    private static void brain(int st, int layer, float f) {
        if (st < 1 || st >= 5 || layer == 4 && musclePart(Part.HEAD.ordinal(), f) >= 0.999F) {
            if (st >= 1) {
                drawn("brain hidden");
            }
            return;
        }
        drawn("brain");
        loadInner();
        organ(0, BRAIN, brainBoxes, BRAIN_TW, BRAIN_TH);
    }

    /** Коробки органа (0 мозг, 1 сердце) с текстурой — один список (собирается один раз). */
    private static void organ(int kind, ResourceLocation texture, float[][] list, int tw, int th) {
        if (list == null || list.length == 0) {
            return;
        }
        bind(texture);
        buildOrgan(kind);
        int prevSrc = RenderDebug.src(RenderDebug.ORGANS);
        RenderDebug.list(ORGAN_LIST[kind]);
        RenderDebug.src(prevSrc);
    }

    /** Список коробок органа (0 мозг, 1 сердце), если его ещё нет; вернёт, собран ли он сейчас. */
    private static boolean buildOrgan(int kind) {
        float[][] list = kind == 0 ? brainBoxes : heartBoxes;
        int tw = kind == 0 ? BRAIN_TW : HEART_TW, th = kind == 0 ? BRAIN_TH : HEART_TH;
        if (list != null && list.length > 0 && ORGAN_LIST[kind] < 0) {
            long t0 = System.nanoTime();
            ORGAN_LIST[kind] = GLAllocation.generateDisplayLists(1);
            GlStateManager.glNewList(ORGAN_LIST[kind], GL11.GL_COMPILE);
            Tessellator tess = Tessellator.getInstance();
            BufferBuilder buf = tess.getBuffer();
            buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL);
            Box ob = new Box(buf, -ALL, ALL, NO_TINT, FACES);
            organBoxes(ob, list, tw, th);
            tess.draw();
            GlStateManager.glEndList();
            listBuilt(kind == 0 ? "brain" : "heart", list.length + " boxes, " + ob.count + " faces, 1 list", t0);
            return true;
        }
        return false;
    }

    /** Коробки органа в Box (в буфер или в кусочки волны): без скрытых граней. */
    private static void organBoxes(Box b, float[][] list, int tw, int th) {
        b.tex(tw, th);
        for (float[] e : list) {
            float w = e[3] - e[0], h = e[4] - e[1], d = e[5] - e[2];
            b.skip = (int) e[8];
            b.box(e[0], e[1], e[2], w, h, d, e[6], e[7], e[9], e[10], e[11], 0, false);
        }
        b.skip = 0;
    }

    /** Волна нервов на мозге (часть — голова): грани, свечение кромки, изнанка (собирается при первом показе). */
    private static RevealMesh brainWave() {
        if (brainWave == null) {
            ensureTrees();
            finish("brain print", CloneRenderer::brainJob);
        }
        return brainWave;
    }

    /** Расчёт печати мозга без OpenGL; присвоения и списки — в finish. */
    private static Done brainJob() {
            loadInner();
            RevealMesh.Builder b = new RevealMesh.Builder(withLeds(1, RevealMesh.FULL, RevealMesh.POS)).runs(2, LED_SETS);
            Cells c = new Cells(b, image(BRAIN), CELL1, NERVE_WAVE, 0, 1, -1, -1);
            c.part = Part.HEAD.ordinal();
            c.snap = true;
            Box box = new Box(null, -ALL, ALL, NO_TINT, FACES);
            box.sink = c;
            String info = "";
            Targets t = null;
            int band = PRINT_BAND;
            if (brainBoxes != null) {
                c.hide = brainBoxes;
                organBoxes(box, brainBoxes, BRAIN_TW, BRAIN_TH);
                t = new Targets();
                int[] r = organVoxels(b, c, brainBoxes, t);
                band = r[0];
                info = " (" + r[1] + " voxels, band " + r[0] + " keys, led faces " + r[2] + ")";
            }
            Targets bt = t;
            int bb = band;
            String bi = info;
            return new Done(() -> {
                if (brainWave == null) {
                    if (bt != null) {
                        brainT = bt;
                        brainBand = bb;
                    }
                    brainWave = built("brain voxel print" + bi, mesh(b));
                } else {
                    b.discard();
                }
            }, b);
    }

    /** Печать сердца (heartPrint): как у мозга, ключи — волна сосудов в точке сердца (собирается при первом показе). */
    private static RevealMesh heartWave() {
        if (heartWave == null) {
            ensureTrees();
            finish("heart print", CloneRenderer::heartJob);
        }
        return heartWave;
    }

    /** Расчёт печати сердца без OpenGL; присвоения и списки — в finish. */
    private static Done heartJob() {
            loadInner();
            RevealMesh.Builder b = new RevealMesh.Builder(withLeds(1, RevealMesh.FULL, RevealMesh.POS)).runs(2, LED_SETS);
            Cells c = new Cells(b, image(HEART), CELL1, VESSEL_WAVE, 0, 1, -1, -1);
            c.part = Part.BODY.ordinal();
            c.snap = true;
            c.place(heartX, heartY, heartZ, heartTilt);
            Box box = new Box(null, -ALL, ALL, NO_TINT, FACES);
            box.sink = c;
            String info = "";
            Targets t = null;
            int band = PRINT_BAND;
            if (heartBoxes != null) {
                c.hide = heartBoxes;
                organBoxes(box, heartBoxes, HEART_TW, HEART_TH);
                t = new Targets();
                t.place(heartX, heartY, heartZ, heartTilt);
                int[] r = organVoxels(b, c, heartBoxes, t);
                band = r[0];
                info = " (" + r[1] + " voxels, band " + r[0] + " keys, led faces " + r[2] + ")";
            }
            Targets ht = t;
            int hb = band;
            String hi = info;
            return new Done(() -> {
                if (heartWave == null) {
                    if (ht != null) {
                        heartT = ht;
                        heartBand = hb;
                    }
                    heartWave = built("heart voxel print" + hi, mesh(b));
                } else {
                    b.discard();
                }
            }, b);
    }

    /**
     * Сплошной объём органа из коробок list — воксели 1/4 (центр внутри коробки, без раздува BRAIN_GROW), ключ —
     * волна в центре вокселя (Cells.voxKey, со сдвигом и наклоном органа). Печатаемый воксель — кубик-светодиод в
     * наборы 2..5 (группа перелива): грани наружу и к соседям, которые напечатаются позже. Возвращает {толщина
     * печатаемого слоя в ключах (не меньше наибольшей разницы ключей соседей + 1 — иначе на фронте щель), вокселей,
     * граней-светодиодов}.
     */
    private static int[] organVoxels(RevealMesh.Builder b, Cells c, float[][] list, Targets t) {
        java.util.HashMap<Long, Integer> keys = new java.util.HashMap<>();
        for (float[] e : list) {
            int x0 = (int) Math.ceil(e[0] / VOX - 0.5F - 1e-3F), x1 = (int) Math.floor(e[3] / VOX - 0.5F + 1e-3F);
            int y0 = (int) Math.ceil(e[1] / VOX - 0.5F - 1e-3F), y1 = (int) Math.floor(e[4] / VOX - 0.5F + 1e-3F);
            int z0 = (int) Math.ceil(e[2] / VOX - 0.5F - 1e-3F), z1 = (int) Math.floor(e[5] / VOX - 0.5F + 1e-3F);
            for (int x = x0; x <= x1; x++) {
                for (int y = y0; y <= y1; y++) {
                    for (int z = z0; z <= z1; z++) {
                        float cx = (x + 0.5F) * VOX, cy = (y + 0.5F) * VOX, cz = (z + 0.5F) * VOX;
                        // центр строго внутри коробки без раздува (раздув — по 1/16 у открытых граней)
                        if (inside(e, cx, cy, cz)) {
                            keys.put(vkey(x, y, z), c.voxKey(cx, cy, cz));
                        }
                    }
                }
            }
        }
        int maxDiff = 0, leds = 0;
        for (java.util.Map.Entry<Long, Integer> en : keys.entrySet()) {
            long v = en.getKey();
            int x = (int) (v >> 20) - 512, y = (int) ((v >> 10) & 1023) - 512, z = (int) (v & 1023) - 512, kv = en.getValue();
            int g = ledGroup(x, y, z);
            boolean seen = false;
            for (int d = 0; d < 6; d++) {
                int sg = d % 2 == 0 ? 1 : -1, nx = x + (d < 2 ? sg : 0), ny = y + (d / 2 == 1 ? sg : 0), nz = z + (d >= 4 ? sg : 0);
                Integer kn = keys.get(vkey(nx, ny, nz));
                if (kn != null) {
                    maxDiff = Math.max(maxDiff, Math.abs(kn - kv));
                    if (kn <= kv) {
                        continue;
                    }
                }
                float[] vq = voxFace(x, y, z, d);
                b.add(2 + led(g, vq), kv, vq);
                if (!seen) { // видимый при печати воксель — цель лучей (в системе органа)
                    seen = true;
                    t.add(kv, (x + 0.5F) * VOX, (y + 0.5F) * VOX, (z + 0.5F) * VOX);
                }
                leds++;
            }
        }
        return new int[]{Math.max(maxDiff + 1, PRINT_BAND), keys.size(), leds};
    }

    /** Центр (x, y, z) внутри коробки органа e (её раздутые на BRAIN_GROW открытые грани не в счёт — до 1/8 от края). */
    private static boolean inside(float[] e, float x, float y, float z) {
        float m = VOX * 0.5F - 1e-3F; // центр вокселя у края без раздува — на 1/8 внутри, с раздувом 1/16 — на 3/16
        return x > e[0] + m - 1e-2F && x < e[3] - m + 1e-2F && y > e[1] + m - 1e-2F && y < e[4] - m + 1e-2F
                && z > e[2] + m - 1e-2F && z < e[5] - m + 1e-2F;
    }

    /** 5н-3: отступ объёма от нижних граней кубиков оболочки — грани объёма и кубиков не лежат на одной плоскости. */
    private static final float VOLUME_GAP = 0.03125F;
    /** Отступы объёма: со всех сторон под слоем оболочки (мышцы рук и ног). */
    private static final float[] VOLUME_ALL = {VOX, VOX, VOX, VOX, VOX, VOX};

    /**
     * 5н-3: сплошной объём внутри коробки box слоя w (мышцы рук и ног до кости, нутро костей рук и ног) — клетки около
     * 1/4 под слоем кубиков оболочки (отступ inset по сторонам {−x, −y, −z, +x, +y, +z}; 0 — оболочки с этой стороны
     * нет). Ключ клетки — ключ дерева печати в её центре. На фронте клетка рисуется кубиком-светодиодом в наборы
     * ledBase.. (как organVoxels): грани только к соседям своего слоя, которые напечатаются позже, и в пустоту; к
     * веществу other (кость под мышцей) граней нет. За фронтом объём не рисуется: его закрывают готовые кусочки, а срез
     * закрыт кубиками полосы печати. При сборе вещества слоя (treeCollect) клетки только отмечаются. Возвращает
     * {клеток, граней, наибольшая разница ключей клетки и соседа своего слоя, к которому у неё грань}.
     */
    private static int[] volume(RevealMesh.Builder b, int ledBase, int w, int part, float[] box, float[] inset,
                                java.util.BitSet other) {
        float[] lo = new float[3], size = new float[3];
        int[] n = new int[3];
        for (int a = 0; a < 3; a++) {
            lo[a] = box[a] + (inset[a] > 0 ? inset[a] + VOLUME_GAP : 0);
            float hi = box[a + 3] - (inset[a + 3] > 0 ? inset[a + 3] + VOLUME_GAP : 0);
            n[a] = Math.round((hi - lo[a]) / VOX);
            if (n[a] <= 0) {
                return new int[]{0, 0, 0};
            }
            size[a] = (hi - lo[a]) / n[a];
        }
        if (treeCollect != 0) { // сбор вещества слоя: клетки объёма — тоже вещество
            for (int i = 0; i < n[0]; i++) {
                for (int j = 0; j < n[1]; j++) {
                    for (int k = 0; k < n[2]; k++) {
                        wave(w, part, lo[0] + (i + 0.5F) * size[0], lo[1] + (j + 0.5F) * size[1], lo[2] + (k + 0.5F) * size[2]);
                    }
                }
            }
            return new int[]{n[0] * n[1] * n[2], 0, 0};
        }
        ensureTrees();
        java.util.BitSet own = TREE_MAT[w];
        byte[] keys = TREE[w];
        if (own == null || keys == null) {
            return new int[]{0, 0, 0}; // дерево не собралось: печать по прежним формулам, без объёма
        }
        int cells = 0, faces = 0, maxDiff = 0;
        float[] c = new float[3], q = new float[3];
        for (int i = 0; i < n[0]; i++) {
            for (int j = 0; j < n[1]; j++) {
                for (int k = 0; k < n[2]; k++) {
                    c[0] = lo[0] + (i + 0.5F) * size[0];
                    c[1] = lo[1] + (j + 0.5F) * size[1];
                    c[2] = lo[2] + (k + 0.5F) * size[2];
                    int cell = treeCell(c[0], c[1], c[2]);
                    if (!own.get(cell)) {
                        continue; // кость внутри мышцы
                    }
                    cells++;
                    int kv = keys[cell] & 255, g = ledGroup(i + 31 * part, j, k);
                    for (int d = 0; d < 6; d++) {
                        int a = d / 2, sg = d % 2 == 0 ? 1 : -1;
                        System.arraycopy(c, 0, q, 0, 3);
                        int idx = a == 0 ? i : a == 1 ? j : k;
                        // сосед: клетка объёма рядом, у края объёма — кубик оболочки (его центр на VOX/2 за краем)
                        boolean edge = sg > 0 ? idx == n[a] - 1 : idx == 0;
                        q[a] += sg * (edge ? size[a] * 0.5F + VOLUME_GAP + VOX * 0.5F : size[a]);
                        int nc = treeCell(q[0], q[1], q[2]);
                        if (nc == cell) {
                            continue; // сосед в той же клетке дерева — тот же ключ
                        }
                        if (own.get(nc)) {
                            if ((keys[nc] & 255) <= kv) {
                                continue;
                            }
                            maxDiff = Math.max(maxDiff, (keys[nc] & 255) - kv);
                        } else if (other != null && other.get(nc)) {
                            continue;
                        }
                        float x0 = lo[0] + i * size[0], y0 = lo[1] + j * size[1], z0 = lo[2] + k * size[2];
                        float[] vq = boxFace(x0, y0, z0, x0 + size[0], y0 + size[1], z0 + size[2], d);
                        b.add(ledBase + led(g, vq), kv, vq);
                        faces++;
                    }
                }
            }
        }
        return new int[]{cells, faces, maxDiff};
    }

    /** Грань d (0 +x, 1 −x, 2 +y, 3 −y, 4 +z, 5 −z) вокселя (x, y, z) сетки VOX: 4 вершины, затенение 1, нормаль. */
    private static float[] voxFace(int x, int y, int z, int d) {
        float x0 = x * VOX, y0 = y * VOX, z0 = z * VOX;
        return boxFace(x0, y0, z0, x0 + VOX, y0 + VOX, z0 + VOX, d);
    }

    /** Грань d коробки (x0, y0, z0)..(x1, y1, z1), как voxFace. */
    private static float[] boxFace(float x0, float y0, float z0, float x1, float y1, float z1, int d) {
        float[][] p;
        switch (d) {
            case 0: p = new float[][]{{x1, y0, z0}, {x1, y1, z0}, {x1, y1, z1}, {x1, y0, z1}}; break;
            case 1: p = new float[][]{{x0, y0, z1}, {x0, y1, z1}, {x0, y1, z0}, {x0, y0, z0}}; break;
            case 2: p = new float[][]{{x0, y1, z0}, {x0, y1, z1}, {x1, y1, z1}, {x1, y1, z0}}; break;
            case 3: p = new float[][]{{x0, y0, z1}, {x0, y0, z0}, {x1, y0, z0}, {x1, y0, z1}}; break;
            case 4: p = new float[][]{{x1, y0, z1}, {x1, y1, z1}, {x0, y1, z1}, {x0, y0, z1}}; break;
            default: p = new float[][]{{x0, y0, z0}, {x0, y1, z0}, {x1, y1, z0}, {x1, y0, z0}}; break;
        }
        float[] r = new float[24];
        for (int i = 0; i < 4; i++) {
            r[i * 5] = p[i][0];
            r[i * 5 + 1] = p[i][1];
            r[i * 5 + 2] = p[i][2];
        }
        r[20] = 1;
        r[21] = d == 0 ? 1 : d == 1 ? -1 : 0;
        r[22] = d == 2 ? 1 : d == 3 ? -1 : 0;
        r[23] = d == 4 ? 1 : d == 5 ? -1 : 0;
        return r;
    }


    /** Готовый объём из граней-вокселей — один список (собирается один раз); palW — ширина палитры. */
    private static void inner(int kind, int[][] quads, int palW) {
        if (quads == null || quads.length == 0) {
            return;
        }
        buildInner(kind);
        int prevSrc = RenderDebug.src(RenderDebug.INNER);
        RenderDebug.list(INNER_LIST[kind]);
        RenderDebug.src(prevSrc);
    }

    /** Список готового объёма kind (0 нервы, 1 сосуды, 2 нервы после органов, 3 сосуды после органов, 4 органы). */
    private static boolean buildInner(int kind) {
        int[][] quads = kind == 0 ? innerNerves : kind == 1 ? innerVessels : kind == 2 ? innerNervesOut
                : kind == 3 ? innerVesselsOut : innerOrgans;
        int palW = kind == 4 ? ORGAN_PAL_W : INNER_PAL_W;
        if (quads != null && quads.length > 0 && INNER_LIST[kind] < 0) {
            long t0 = System.nanoTime();
            INNER_LIST[kind] = GLAllocation.generateDisplayLists(1);
            GlStateManager.glNewList(INNER_LIST[kind], GL11.GL_COMPILE);
            Tessellator tess = Tessellator.getInstance();
            BufferBuilder buf = tess.getBuffer();
            buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL);
            for (int[] e : quads) {
                float[] q = innerQuad(e, e[2], e[3], e[2] + e[4], e[3] + e[5], palW);
                for (int i = 0; i < 4; i++) {
                    buf.pos(q[i * 5], q[i * 5 + 1], q[i * 5 + 2]).tex(q[i * 5 + 3], q[i * 5 + 4])
                            .color(q[20], q[20], q[20], 1F).normal(q[21], q[22], q[23]).endVertex();
                }
            }
            tess.draw();
            GlStateManager.glEndList();
            listBuilt("inside list " + kind, "(0 nerves, 1 vessels, 2 nervesOut, 3 vesselsOut, 4 organs): " + quads.length
                    + " faces, 1 list", t0);
            return true;
        }
        return false;
    }

    /**
     * Грань объёма e (или её кусок a0..a1 × b0..b1 в вокселях) — 4 вершины × (x, y, z, u, v), затенение, нормаль
     * (как у RevealMesh); palW — ширина палитры (16 у сосудов и нервов, 64 у органов).
     */
    private static float[] innerQuad(int[] e, int a0, int b0, int a1, int b1, int palW) {
        float q = 1F / innerVox;
        int d = e[0];
        float p = e[1] * q, fa0 = a0 * q, fb0 = b0 * q, fa1 = a1 * q, fb1 = b1 * q;
        float u = (e[6] + 0.5F) / palW, v = 0.5F;
        float[][] w = d < 2 ? new float[][]{{p, fa0, fb0}, {p, fa1, fb0}, {p, fa1, fb1}, {p, fa0, fb1}}
                : d < 4 ? new float[][]{{fa0, p, fb0}, {fa1, p, fb0}, {fa1, p, fb1}, {fa0, p, fb1}}
                : new float[][]{{fa0, fb0, p}, {fa1, fb0, p}, {fa1, fb1, p}, {fa0, fb1, p}};
        float[] out = new float[24];
        for (int i = 0; i < 4; i++) {
            out[i * 5] = w[i][0];
            out[i * 5 + 1] = w[i][1];
            out[i * 5 + 2] = w[i][2];
            out[i * 5 + 3] = u;
            out[i * 5 + 4] = v;
        }
        out[20] = INNER_SHADE[d];
        out[21] = d == 0 ? 1 : d == 1 ? -1 : 0;
        out[22] = d == 2 ? 1 : d == 3 ? -1 : 0;
        out[23] = d == 4 ? 1 : d == 5 ? -1 : 0;
        return out;
    }

    /** Прочитать clone_inner.json один раз; без файла объёма нет (в лог — предупреждение). */
    /** Объёмы прочитаны (поток дерева и поток отрисовки: чтение под замком, флаг — после всех присвоений). */
    private static volatile boolean innerDone;
    private static final Object INNER_LOCK = new Object();

    private static void loadInner() {
        if (innerDone) {
            return;
        }
        synchronized (INNER_LOCK) {
            if (!innerDone) {
                readInner();
                innerDone = true;
            }
        }
    }

    private static void readInner() {
        innerVessels = innerNerves = innerOrgans = innerVesselsOut = innerNervesOut = new int[0][];
        voxNerves = voxVessels = voxOrgans = new int[0];
        try (java.io.InputStream in = Minecraft.getMinecraft().getResourceManager().getResource(INNER).getInputStream();
             java.io.Reader r = new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8)) {
            com.google.gson.JsonObject o = new com.google.gson.JsonParser().parse(r).getAsJsonObject();
            innerVox = Math.max(1, o.get("vox").getAsInt());
            innerVessels = quads(o.getAsJsonArray("vessels"), INNER_PAL_W);
            innerNerves = quads(o.getAsJsonArray("nerves"), INNER_PAL_W);
            // без списков «после органов» (старый файл) — те же сети целиком
            innerVesselsOut = o.has("vesselsOut") ? quads(o.getAsJsonArray("vesselsOut"), INNER_PAL_W) : innerVessels;
            innerNervesOut = o.has("nervesOut") ? quads(o.getAsJsonArray("nervesOut"), INNER_PAL_W) : innerNerves;
            if (o.has("organs")) {
                innerOrgans = quads(o.getAsJsonArray("organs"), ORGAN_PAL_W);
            }
            voxNerves = ints(o, "nervesVox");
            voxVessels = ints(o, "vesselsVox");
            voxOrgans = ints(o, "organsVox");
        } catch (Exception e) {
            MatterRebirth.LOG.warn("clone_inner.json not loaded: {}", e.toString());
        }
        brainBoxes = heartBoxes = new float[0][];
        try {
            brainBoxes = organ(json(BRAIN_BOXES).getAsJsonArray(), BRAIN_GROW);
        } catch (Exception e) {
            MatterRebirth.LOG.warn("clone_brain_boxes.json not loaded: {}", e.toString());
        }
        try {
            com.google.gson.JsonObject o = json(HEART_BOXES).getAsJsonObject();
            com.google.gson.JsonArray c = o.getAsJsonArray("center");
            heartX = c.get(0).getAsFloat();
            heartY = c.get(1).getAsFloat();
            heartZ = c.get(2).getAsFloat();
            heartTilt = o.get("tilt").getAsFloat();
            heartBoxes = organ(o.getAsJsonArray("boxes"), 0);
        } catch (Exception e) {
            MatterRebirth.LOG.warn("clone_heart_boxes.json not loaded: {}", e.toString());
        }
        // радиус волны органов — до самого дальнего угла их граней (центр сердца — из файла выше)
        float far = 0, q = 1F / innerVox;
        for (int[] e : innerOrgans) {
            for (int i = 0; i < 4; i++) {
                float a = (e[2] + (i & 1) * e[4]) * q, b = (e[3] + (i >> 1) * e[5]) * q, p = e[1] * q;
                float x = e[0] < 2 ? p : a, y = e[0] < 2 ? a : e[0] < 4 ? p : b, z = e[0] < 4 ? b : p;
                far = Math.max(far, len(x - heartX, y - heartY, z - heartZ));
            }
        }
        organR = far > 0 ? far + 0.05F : 9;
    }

    private static com.google.gson.JsonElement json(ResourceLocation loc) throws java.io.IOException {
        try (java.io.InputStream in = Minecraft.getMinecraft().getResourceManager().getResource(loc).getInputStream();
             java.io.Reader r = new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8)) {
            return new com.google.gson.JsonParser().parse(r);
        }
    }

    /**
     * Коробки органа: [x0, y0, z0, x1, y1, z1, u, v, маска скрытых граней Box.skip, размеры развёртки w, h, d в
     * текселях]. В файле: те же 8 чисел, список скрытых граней и, если коробку разводили с соседкой, исходные размеры
     * развёртки (иначе — по размерам коробки, 4 текселя на пиксель). grow — насколько коробки больше со всех сторон,
     * кроме скрытых граней (развёртка не меняется).
     */
    private static float[][] organ(com.google.gson.JsonArray a, float grow) {
        float[][] out = new float[a.size()][];
        for (int i = 0; i < out.length; i++) {
            com.google.gson.JsonArray e = a.get(i).getAsJsonArray();
            float[] o = out[i] = new float[12];
            for (int k = 0; k < 8; k++) {
                o[k] = e.get(k).getAsFloat();
            }
            int mask = 0;
            if (e.size() > 8) {
                for (com.google.gson.JsonElement h : e.get(8).getAsJsonArray()) {
                    mask |= Box.face(h.getAsString());
                }
            }
            o[8] = mask;
            // скрытая грань (к соседней коробке) не сдвигается: иначе коробки зайдут друг на друга и их боковые грани
            // окажутся на одной плоскости
            int[] lo = {Box.S_WEST, Box.S_BOTTOM, Box.S_NORTH}, hi = {Box.S_EAST, Box.S_TOP, Box.S_SOUTH};
            for (int k = 0; k < 3; k++) {
                o[9 + k] = e.size() > 9 ? e.get(9).getAsJsonArray().get(k).getAsFloat() : (o[k + 3] - o[k]) * 4;
                o[k] -= (mask & lo[k]) == 0 ? grow : 0;
                o[k + 3] += (mask & hi[k]) == 0 ? grow : 0;
            }
        }
        return out;
    }

    /**
     * Грани объёма [d, p, a0, b0, la, lb, c]; c — не дальше края палитры шириной palW.
     */
    /** Плоский массив чисел ключа key (нет — пустой: печать тогда только по граням). */
    private static int[] ints(com.google.gson.JsonObject o, String key) {
        if (!o.has(key)) {
            return new int[0];
        }
        com.google.gson.JsonArray a = o.getAsJsonArray(key);
        int[] out = new int[a.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = a.get(i).getAsInt();
        }
        return out;
    }

    private static int[][] quads(com.google.gson.JsonArray a, int palW) {
        int[][] out = new int[a.size()][];
        for (int i = 0; i < out.length; i++) {
            com.google.gson.JsonArray e = a.get(i).getAsJsonArray();
            out[i] = new int[7];
            for (int k = 0; k < 7; k++) {
                out[i][k] = e.get(k).getAsInt();
            }
            out[i][0] = Math.max(0, Math.min(5, out[i][0]));
            out[i][6] = Math.max(0, Math.min(palW - 1, out[i][6]));
            out[i][4] = Math.max(1, out[i][4]);
            out[i][5] = Math.max(1, out[i][5]);
        }
        return out;
    }

    // --- 5н-9: застывшее тело под волнами деструктора ---

    /** Волны разборки (раскадровка: Y_W, Y_UP, Y_DN, CELL_W, DJ_N): пояс, пути до макушки и ступней, ячейка, разброс. */
    static final float DW_Y = 16, DW_UP = 16.5F, DW_DN = 16;
    private static final float DW_CELL = 0.5F, DW_J = 0.07F;

    /**
     * Порядок снятия точки тела волнами деструктора, 0..1 (пиксели клона): 0 — первыми (макушка и ступни), 1 —
     * последними (пояс); по ячейкам 0,5 px, с разбросом на столбец ячеек — фронт рельефный. Формула раскадровки
     * (cellD = 1 − cellU + colJ, время = (d + DJ_N) / (1 + 2·DJ_N)).
     */
    static float destroyOrder(float x, float y, float z) {
        int cx = (int) Math.floor(x / DW_CELL), cz = (int) Math.floor(z / DW_CELL);
        float cy = ((float) Math.floor(y / DW_CELL) + 0.5F) * DW_CELL;
        float u = Math.min(1, cy >= DW_Y ? (cy - DW_Y) / DW_UP : (DW_Y - cy) / DW_DN);
        float fx = cx * DW_CELL / 1.6F, fz = cz * DW_CELL / 1.6F;
        int ix = (int) Math.floor(fx), iz = (int) Math.floor(fz);
        float tx = fx - ix, tz = fz - iz, sx = tx * tx * (3 - 2 * tx), sz = tz * tz * (3 - 2 * tz);
        float a = CloneDissolve.hash3(ix, 555, iz), b = CloneDissolve.hash3(ix + 1, 555, iz);
        float c = CloneDissolve.hash3(ix, 555, iz + 1), e = CloneDissolve.hash3(ix + 1, 555, iz + 1);
        float n = (a + (b - a) * sx) + ((c + (e - c) * sx) - (a + (b - a) * sx)) * sz;
        float d = 1 - u + DW_J * (CloneDissolve.hash3(cx, 777, cz) - 0.5F) + 0.06F * (n - 0.5F);
        return Math.max(0, Math.min(1, (d + DW_J) / (1 + 2 * DW_J)));
    }

    /** Группы граней застывшего тела — по текстуре: кожа, мышцы, скелет, нервы, сосуды, объём, органы, мозг, сердце. */
    private static final int FZ_SKIN = 0, FZ_MUSCLE = 1, FZ_SKELETON = 2, FZ_NERVES = 3, FZ_VESSELS = 4, FZ_INNER = 5,
            FZ_ORGANS = 6, FZ_BRAIN = 7, FZ_HEART = 8, FZ_GROUPS = 9;

    private static final class Frozen {
        java.util.concurrent.Future<Object[]> fu;
        RevealMesh.Builder[] bs;
        RevealMesh[] mesh;
        /** Кусочки по ключам с порядком внутри ключа: ключ на фронте рисуется по одному кусочку (равномерный распад). */
        RevealMesh.Kept[] kept;
        int staged;
        Object dust;
        boolean failed;
        long used, startNs;
        int cells;
    }

    private static final java.util.Map<String, Frozen> FROZEN = new java.util.HashMap<>();

    /** F3+T: сетки застывших тел — прочь (идущий расчёт дождаться). */
    private static void dropFrozen() {
        for (Frozen z : FROZEN.values()) {
            freeFrozen(z);
        }
        FROZEN.clear();
    }

    private static void freeFrozen(Frozen z) {
        if (z.fu != null && z.bs == null) {
            try {
                Object[] r = z.fu.get();
                z.bs = r == null ? null : (RevealMesh.Builder[]) r[0];
            } catch (Exception ignored) {
                // расчёт не удался: освобождать нечего
            }
        }
        if (z.mesh != null) {
            for (RevealMesh m : z.mesh) {
                if (m != null) {
                    m.delete();
                }
            }
        } else if (z.bs != null) {
            for (RevealMesh.Builder b : z.bs) {
                if (b != null) {
                    b.discard();
                }
            }
        }
    }

    /**
     * Застывшее тело стадии st с долей роста part под волнами деструктора: w — доля оставшегося от начального. Все
     * слои, какие были в камере, одной сеткой на текстуру; ключ кусочка — порядок снятия (destroyOrder), поэтому
     * слои режутся одним рельефным фронтом сверху и снизу. Сетка считается в фоне и грузится порциями; пока её нет —
     * false (тело рисуется как стояло).
     */
    private static boolean frozenBody(TileReplicator te, int st, float part, float w, boolean slim, CloneSkins.Skin skin) {
        hookReload();
        if (!warm(te, st)) {
            return false;
        }
        boolean skinPart = st == 5 && part > 0 && skin != null;
        String key = st + "|" + Math.round(part * 256) + "|" + slim + "|" + (skinPart ? skin.texture : "");
        Frozen z = FROZEN.get(key);
        long now = System.currentTimeMillis();
        if (z == null) {
            if (FROZEN.size() >= 6) { // другие машины давно разобраны
                java.util.Iterator<Frozen> it = FROZEN.values().iterator();
                while (it.hasNext()) {
                    Frozen o = it.next();
                    if (now - o.used > 30_000) {
                        freeFrozen(o);
                        it.remove();
                    }
                }
            }
            z = new Frozen();
            z.startNs = System.nanoTime();
            java.awt.image.BufferedImage img = null;
            if (skinPart) { // картинку скина (OpenGL) читает поток отрисовки
                int[] size = new int[2];
                int[] px = CloneDissolve.pixels(skin.texture, size);
                if (px != null) {
                    img = new java.awt.image.BufferedImage(size[0], size[1], java.awt.image.BufferedImage.TYPE_INT_ARGB);
                    img.setRGB(0, 0, size[0], size[1], px, 0, size[0]);
                }
            }
            java.awt.image.BufferedImage skinImg = img;
            z.fu = PRE.submit(() -> frozenCompute(st, part, slim, skinImg));
            FROZEN.put(key, z);
        }
        z.used = now;
        if (z.failed) {
            return false;
        }
        if (z.mesh == null) {
            if (z.bs == null) {
                if (!z.fu.isDone()) {
                    return false;
                }
                try {
                    Object[] r = z.fu.get();
                    z.bs = (RevealMesh.Builder[]) r[0];
                    z.kept = (RevealMesh.Kept[]) r[2];
                    @SuppressWarnings("unchecked")
                    java.util.List<float[]> cells = (java.util.List<float[]>) r[1];
                    z.cells = cells.size();
                    z.dust = CloneDissolve.dustMesh(cells);
                } catch (Exception e) {
                    z.failed = true;
                    RenderDebug.always(te, "frozen body mesh failed: " + e);
                    return false;
                }
            }
            if (!stageSlot()) {
                return false;
            }
            long t0 = System.nanoTime();
            while (z.staged < FZ_GROUPS) {
                RevealMesh.Builder b = z.bs[z.staged];
                if (b != null && !b.stage(Math.max(200_000, STAGE_BUDGET - (System.nanoTime() - t0)))) {
                    return false;
                }
                z.staged++;
                if (System.nanoTime() - t0 > STAGE_BUDGET) {
                    break;
                }
            }
            if (z.staged < FZ_GROUPS) {
                return false;
            }
            z.mesh = new RevealMesh[FZ_GROUPS];
            int faces = 0;
            for (int i = 0; i < FZ_GROUPS; i++) {
                if (z.bs[i] != null) {
                    z.mesh[i] = z.bs[i].build();
                    faces += z.mesh[i].quads[0];
                }
            }
            z.bs = null;
            RenderDebug.event(te, String.format(java.util.Locale.ROOT, "built frozen body: stage %d, %.0f%% of it%s, %d faces, %d cells for dust, "
                    + "ready %.0f ms after the trash", st, part * 100, slim ? ", slim" : "", faces, z.cells, (System.nanoTime() - z.startNs) / 1e6));
        }
        float q = 1 - w;
        int kq = q <= 0 ? -1 : q >= 1 ? RevealMesh.KEYS - 1 : RevealMesh.key(q);
        int lo = kq + 1, hi = RevealMesh.KEYS - 1;
        if (lo <= hi) {
            GlStateManager.enableTexture2D();
            GlStateManager.color(1, 1, 1, 1);
            for (int i = 0; i < FZ_GROUPS; i++) {
                RevealMesh m = z.mesh[i];
                if (m == null || i == FZ_SKIN && skin == null) {
                    continue;
                }
                frozenBind(i, skin);
                frozenPose(i, true);
                m.draw(0, lo, hi);
                // ключ на самом фронте — по одному кусочку: при распаде без питания ключ живёт секунды, целиком он уходил бы порцией
                RevealMesh.drawKept(z.kept[i], kq, RevealMesh.FULL, q, 1);
                frozenPose(i, false);
            }
            // перед фронтом волны воксели горят переливом на месте (сложением поверх своих граней), потом отрываются:
            // окно свечения — путь фронта за время горения (как в раскадровке: 0,12 с под деструктором, GLOW_T сам)
            double perSec = te.getDecayRate() * 20 * Math.max(1, dlx.matterrebirth.init.MRConfig.DEBUG.debugReplicatorSpeed) / Math.max(1e-6, te.getDecayFrom());
            float qe = Math.min(1, q + (float) (perSec * (te.isDestroying() ? 0.12F : CloneDissolve.GLOW_T)));
            int ge = RevealMesh.key(qe);
            float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
            OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240, 240);
            GlStateManager.disableTexture2D();
            FieldOrder.glowOn(GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE);
            GlStateManager.depthMask(false);
            GlStateManager.depthFunc(GL11.GL_LEQUAL);
            float[] front = lighten(Shimmer.color(te.getWorld()), 0.35F);
            float t = (System.nanoTime() % 100_000_000_000L) / 1e9F, g = 0.75F * (0.85F + 0.15F * (float) Math.sin(t * 9));
            GlStateManager.resetColor();
            GlStateManager.color(front[0] * g, front[1] * g, front[2] * g, 1);
            for (int i = 0; i < FZ_GROUPS; i++) {
                if (z.mesh[i] == null) {
                    continue;
                }
                frozenPose(i, true);
                // по одному кусочку — только два крайних ключа окна; целые ключи между ними — списками (дешевле)
                int k0 = Math.max(0, kq);
                z.mesh[i].draw(1, k0 + 1, ge - 1);
                for (int k = k0; k <= ge; k += Math.max(1, ge - k0)) {
                    RevealMesh.drawKept(z.kept[i], k, RevealMesh.POS, q, qe);
                }
                frozenPose(i, false);
            }
            GlStateManager.depthMask(true);
            GlStateManager.disableBlend();
            GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
            if (st == 5) {
                frozenCaps(te, q, slim);
            }
            GlStateManager.enableTexture2D();
            GlStateManager.color(1, 1, 1, 1);
            OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
        }
        CloneDissolve.frozenDust(te, z.dust, w);
        return true;
    }

    private static void frozenBind(int group, CloneSkins.Skin skin) {
        switch (group) {
            case FZ_SKIN:
                bind(skin.texture);
                break;
            case FZ_MUSCLE:
                bind(MUSCLE);
                break;
            case FZ_SKELETON:
                bind(FreshSkeletonTexture.LOCATION);
                break;
            case FZ_NERVES:
                bind(NERVES);
                break;
            case FZ_VESSELS:
                bind(VESSELS);
                break;
            case FZ_INNER:
                bind(INNER_PALETTE);
                break;
            case FZ_ORGANS:
                bind(ORGANS_PALETTE);
                break;
            case FZ_BRAIN:
                bind(BRAIN);
                break;
            default:
                bind(HEART);
        }
    }

    /** Сердце лежит в своих координатах (сдвиг и наклон, как heart); остальное — в координатах клона. */
    private static void frozenPose(int group, boolean push) {
        if (group != FZ_HEART) {
            return;
        }
        if (push) {
            GlStateManager.pushMatrix();
            GlStateManager.translate(heartX, heartY, heartZ);
            GlStateManager.rotate((float) Math.toDegrees(heartTilt), 0, 0, 1);
        } else {
            GlStateManager.popMatrix();
        }
    }

    /**
     * Крышки срезов (раскадровка drawCapsD; Антон 09.12: «видно, что тело пустотелое»): когда мышцы выращены — по
     * плоскости на коробку тела у верхнего и нижнего фронта, чуть внутри уцелевшего, цветом поля. q — доля пройденного.
     */
    private static void frozenCaps(TileReplicator te, float q, boolean slim) {
        float u = 1 + DW_J - (q + 0.6F * DW_J) * (1 + 2 * DW_J); // доля пути от пояса, где сейчас фронт (минус запас)
        if (u <= 0.01F || u >= 1) {
            return;
        }
        float yU = DW_Y + u * DW_UP, yD = DW_Y - u * DW_DN;
        float[] c = lighten(Shimmer.color(te.getWorld()), 0.25F);
        GlStateManager.color(c[0] * 0.85F, c[1] * 0.85F, c[2] * 0.85F, 1);
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION);
        for (float[] b : slim ? MUSCLE_BOXES_SLIM : MUSCLE_BOXES) {
            for (int side = 0; side < 2; side++) {
                float y = side == 0 ? yU : yD, in = 0.05F;
                if (y <= b[1] + 0.02F || y >= b[4] - 0.02F) {
                    continue;
                }
                buf.pos(b[0] + in, y, b[2] + in).endVertex();
                buf.pos(b[0] + in, y, b[5] - in).endVertex();
                buf.pos(b[3] - in, y, b[5] - in).endVertex();
                buf.pos(b[3] - in, y, b[2] + in).endVertex();
            }
        }
        tess.draw();
        RenderDebug.drew();
    }

    /** Клетки (Cells) застывшего тела в группу b: ключ — порядок снятия, свечение — набор 1, клетки — в rec для пыли. */
    private static Cells frozenCells(RevealMesh.Builder b, java.awt.image.BufferedImage img, int sub, java.util.List<float[]> rec) {
        Cells c = new Cells(b, img, CELL1, DESTROY_WAVE, 0, 1, -1, -1);
        c.sub = sub;
        c.rec = rec;
        return c;
    }

    /**
     * Расчёт сетки застывшего тела без OpenGL (поток PRE): {кусочки по группам, клетки для пыли}. Слои — те же, что
     * рисует body для стадии st; у растущего слоя — только клетки, напечатанные к доле part (тот же ключ волны печати).
     */
    /** Размер пылинки застывшего тела, px клона: как воксель кожи в сетке распада (4 на пиксель скина по площади). */
    private static final float FZ_DUST = 0.5F;

    private static Object[] frozenCompute(int st, float part, boolean slim, java.awt.image.BufferedImage skinImg) {
        RevealMesh.Builder[] bs = new RevealMesh.Builder[FZ_GROUPS];
        java.util.List<float[]> rec = new java.util.ArrayList<>();
        int cut = revealed(part);
        Box box = new Box(null, -ALL, ALL, NO_TINT, FACES);
        if (st == 5) {
            Cells c = frozenCells(bs[FZ_MUSCLE] = frozenBuilder(), image(MUSCLE), 2, rec);
            box.sink = c;
            for (Part p : Part.values()) {
                c.part = p.ordinal();
                muscle(box, p, slim);
            }
            if (part > 0) { // кожа росла снизу вверх
                c = frozenCells(bs[FZ_SKIN] = frozenBuilder(), skinImg, 2, rec);
                c.cutKind = SKIN_CUT;
                c.cutMax = cut;
                box.sink = c;
                for (Part p : Part.values()) {
                    c.part = p.ordinal();
                    skin(box, p, slim);
                }
            }
        } else {
            if (st >= 4 || st == 3 && part > 0) {
                Cells c = frozenCells(bs[FZ_SKELETON] = frozenBuilder(), FreshSkeletonTexture.alphaImage(), 2, rec);
                if (st == 3) {
                    c.cutKind = SKELETON_WAVE;
                    c.cutMax = cut;
                }
                box.sink = c;
                for (Part p : Part.values()) {
                    c.part = p.ordinal();
                    skeleton(box, p);
                }
            }
            for (int g = 2; g <= 3; g++) { // оболочки нервов (стадия 0) и сосудов (стадия 1)
                int own = g - 2;
                if (st > own || st == own && part > 0) {
                    Cells c = frozenCells(bs[g == 2 ? FZ_NERVES : FZ_VESSELS] = frozenBuilder(), image(g == 2 ? NERVES : VESSELS), 1, rec);
                    if (st == own) {
                        c.cutKind = g;
                        c.cutMax = cut;
                    }
                    box.sink = c;
                    for (Part p : Part.values()) {
                        c.part = p.ordinal();
                        shell(box, p, g == 3 ? VESSEL_SHELL : NERVE_SHELL);
                    }
                }
            }
            if (st == 4 && part > 0) { // мышцы: у каждой части своя доля роста
                RevealMesh.Builder b = bs[FZ_MUSCLE] = frozenBuilder();
                java.awt.image.BufferedImage img = image(MUSCLE);
                for (Part p : Part.values()) {
                    Cells c = frozenCells(b, img, 2, rec);
                    c.part = p.ordinal();
                    c.cutKind = MUSCLE_WAVE;
                    c.cutMax = revealed(muscleProg(p.ordinal(), part));
                    box.sink = c;
                    muscle(box, p, slim);
                }
            }
            loadInner();
            boolean out = st >= 3;
            if (st >= 1 || part > 0) {
                frozenInner(bs, FZ_INNER, out ? innerNervesOut : innerNerves, INNER_PAL_W, st == 0 ? NERVE_WAVE : 0, cut, rec);
            }
            if (st >= 2 || st == 1 && part > 0) {
                frozenInner(bs, FZ_INNER, out ? innerVesselsOut : innerVessels, INNER_PAL_W, st == 1 ? VESSEL_WAVE : 0, cut, rec);
            }
            if (st >= 3 || st == 2 && part > 0) {
                frozenInner(bs, FZ_ORGANS, innerOrgans, ORGAN_PAL_W, st == 2 ? ORGAN_WAVE : 0, cut, rec);
            }
            if ((st >= 1 || part > 0) && brainBoxes != null && brainBoxes.length > 0) {
                Cells c = frozenCells(bs[FZ_BRAIN] = frozenBuilder(), image(BRAIN), 1, rec);
                c.part = Part.HEAD.ordinal();
                c.hide = brainBoxes;
                if (st == 0) {
                    c.cutKind = NERVE_WAVE;
                    c.cutMax = cut;
                }
                box.sink = c;
                organBoxes(box, brainBoxes, BRAIN_TW, BRAIN_TH);
            }
            if ((st >= 2 || st == 1 && part > 0) && heartBoxes != null && heartBoxes.length > 0) {
                Cells c = frozenCells(bs[FZ_HEART] = frozenBuilder(), image(HEART), 1, null); // свои координаты: без пыли
                c.part = Part.BODY.ordinal();
                c.place(heartX, heartY, heartZ, heartTilt);
                c.hide = heartBoxes;
                if (st == 1) {
                    c.cutKind = VESSEL_WAVE;
                    c.cutMax = cut;
                }
                box.sink = c;
                organBoxes(box, heartBoxes, HEART_TW, HEART_TH);
            }
        }
        // клетки Cells (cellBox: нормаль, углы, ключ) → воксели пыли {центр, нормаль, размер, порядок}
        java.util.List<float[]> cells = new java.util.ArrayList<>(rec.size());
        for (float[] r : rec) {
            // порядок пыли — свой у каждого вокселя, а не ступенями по 1/256 пути: при естественном распаде ступень
            // живёт секунды, и пыль шла порциями (Антон 12.12; принцип — равномерно, без порций)
            float jit = (CloneDissolve.hash3(cells.size(), 3, 7) - 0.5F) / RevealMesh.KEYS;
            if (r.length == 8) {
                r[7] = Math.max(0, Math.min(1, destroyOrder(r[0], r[1], r[2]) + jit));
                cells.add(r);
            } else if (r[9] >= 0) {
                float sz = Math.max(r[6] - r[3], Math.max(r[7] - r[4], r[8] - r[5])) * 0.5F;
                float cx = (r[3] + r[6]) * 0.5F, cy = (r[4] + r[7]) * 0.5F, cz = (r[5] + r[8]) * 0.5F;
                // ключ клетки считан на полвокселя вглубь грани — та же точка и здесь, иначе пыль разойдётся со своей гранью
                float o = (r[9] + CloneDissolve.hash3(cells.size(), 5, 9)) / RevealMesh.KEYS;
                cells.add(new float[]{cx, cy, cz, r[0], r[1], r[2], Math.max(0.1F, Math.min(0.25F, sz)), Math.max(0, Math.min(1, o))});
            }
        }
        // пыль застывшего тела — тех же вокселей, что у погибшего и готового клона: 1/2 px, как воксель кожи (Антон
        // 12.12: мелкая пыль стадий читалась плоскими квадратами, «не такие же, как если бы разрушался труп»). Клетки
        // слоёв мельче (1/8–1/4 px), поэтому пылинка несёт материю нескольких клеток, а самих пылинок меньше
        float dsz = FZ_DUST;
        float share = Math.min(1, (float) Math.pow(CloneDissolve.CELL / dsz, 3));
        java.util.List<float[]> thin = new java.util.ArrayList<>((int) (cells.size() * share) + 16);
        for (int i = 0; i < cells.size(); i++) {
            if (share >= 1 || CloneDissolve.hash3(i, 11, 13) < share) {
                float[] c = cells.get(i);
                c[6] = Math.max(c[6], dsz);
                thin.add(c);
            }
        }
        cells = thin;
        RevealMesh.Kept[] kept = new RevealMesh.Kept[FZ_GROUPS];
        for (int i = 0; i < FZ_GROUPS; i++) {
            if (bs[i] != null) {
                kept[i] = bs[i].keep(0);
            }
        }
        return new Object[]{bs, cells, kept};
    }

    private static RevealMesh.Builder frozenBuilder() {
        return new RevealMesh.Builder(RevealMesh.FULL, RevealMesh.POS);
    }

    /**
     * Грани объёма (нервы, сосуды, органы внутри туловища и головы) кусками по 2 вокселя — в группу застывшего тела;
     * cutKind ≠ 0 — только напечатанное к моменту корзины.
     */
    private static void frozenInner(RevealMesh.Builder[] bs, int group, int[][] quads, int palW, int cutKind, int cutMax,
                                    java.util.List<float[]> rec) {
        if (quads == null || quads.length == 0) {
            return;
        }
        if (bs[group] == null) {
            bs[group] = frozenBuilder();
        }
        int n = 0;
        for (int[] e : quads) {
            for (int a = e[2]; a < e[2] + e[4]; a += 2) {
                for (int b = e[3]; b < e[3] + e[5]; b += 2) {
                    float[] q = innerQuad(e, a, b, Math.min(a + 2, e[2] + e[4]), Math.min(b + 2, e[3] + e[5]), palW);
                    float x = (q[0] + q[5] + q[10] + q[15]) * 0.25F, y = (q[1] + q[6] + q[11] + q[16]) * 0.25F,
                            z = (q[2] + q[7] + q[12] + q[17]) * 0.25F;
                    if (cutKind != 0) {
                        float pw = wave(cutKind, Part.BODY.ordinal(), x, y, z);
                        if (pw >= 1 ? cutMax < RevealMesh.KEYS - 1 : RevealMesh.key(pw) > cutMax) {
                            continue;
                        }
                    }
                    float o = destroyOrder(x, y, z);
                    int k = RevealMesh.key(o);
                    bs[group].add(0, k, q);
                    bs[group].add(1, k, q);
                    if ((n++ & 3) == 0) { // пыль — от каждого четвёртого куска: объём плотный
                        rec.add(new float[]{x, y, z, q[21], q[22], q[23], 0.2F, (k + 0.5F) / RevealMesh.KEYS});
                    }
                }
            }
        }
    }

    // --- сетки волны ---

    /**
     * Доля волны (0..1), на которой появляется точка части part (пиксели клона): по дереву печати (ensureTrees); если
     * оно не собралось — formulaWave.
     */
    static float wave(int w, int part, float x, float y, float z) {
        if (w == DESTROY_WAVE) {
            return destroyOrder(x, y, z);
        }
        if (w == MUSCLE_WAVE) { // вещество мышц — по коробкам (muscleTree), без пробной сборки
            if (treeCollect != 0) {
                return 0.5F;
            }
            ensureTrees();
            byte[] t = TREE[w];
            if (t != null) {
                return ((t[treeCell(x, y, z)] & 255) + 0.5F) / RevealMesh.KEYS;
            }
        } else if (w == SKELETON_WAVE || w == NERVE_WAVE || w == VESSEL_WAVE || w == ORGAN_WAVE) {
            int c = treeCell(x, y, z);
            if (treeCollect != 0) { // сбор вещества слоя: точка — клетка сетки дерева
                if (treeCollect == w) {
                    treeMark.set(c);
                    if (treeOld != null && treeOld[c] == 0) {
                        treeOld[c] = (char) (1 + RevealMesh.key(formulaWave(w, part, x, y, z)));
                    }
                }
                return 0.5F;
            }
            ensureTrees();
            byte[] t = TREE[w];
            if (t != null) {
                return ((t[c] & 255) + 0.5F) / RevealMesh.KEYS;
            }
        }
        return formulaWave(w, part, x, y, z);
    }

    /**
     * Прежние формулы раскадровки (мышцы; остальные слои — если дерево печати не собралось): нервы от мозга,
     * сосуды от сердца (через плечо в руки, через таз в ноги), органы — шаром от центра сердца (только туловище), мышцы — спираль по рукам, ногам и голове (вдоль
     * от плеча, таза, шеи и вокруг оси), туловище — от середины.
     */
    private static float formulaWave(int w, int part, float x, float y, float z) {
        if (w == SKELETON_WAVE) {
            // окостенение (Антон 21.11): позвоночник и рёбра — от спины вокруг к груди, от середины вверх и вниз (0..0,45);
            // череп — вокруг мозга снизу вверх, смыкается к середине темени (0,25..0,7); кости рук и ног — от середины
            // к концам (руки 0,35..0,8, ноги 0,5..1)
            switch (part) {
                case 1:
                    return (len(x, 0, z + 2) + Math.abs(y - 18) * 0.3F) / 7.5F * 0.45F;
                case 0: {
                    float a = (y - 24) / 8 + (1 - Math.max(Math.abs(x), Math.abs(z)) / 4) * 0.25F;
                    return 0.25F + 0.45F * Math.max(0, Math.min(1.25F, a)) / 1.25F;
                }
                case 2:
                case 3:
                    return 0.35F + 0.45F * Math.abs(y - 18) / 6;
                default:
                    return 0.5F + 0.5F * Math.abs(y - 6) / 6;
            }
        }
        if (w == NERVE_WAVE) {
            switch (part) {
                case 0:
                    return len(x, y - 28, z) / 30;
                case 1:
                    return (4 + (24 - y) + Math.abs(x) * 0.8F + Math.abs(z) * 0.4F) / 30;
                case 2:
                case 3:
                    return (8 + Math.abs(24 - y) + Math.abs(z) * 0.3F) / 30;
                default:
                    return (16 + (12 - y) + Math.abs(z) * 0.3F) / 30;
            }
        }
        if (w == ORGAN_WAVE) {
            loadInner();
            return part == 1 ? len(x - heartX, y - heartY, z - heartZ) / organR : 2;
        }
        if (w == VESSEL_WAVE) {
            float hx = VESSEL_X, hy = VESSEL_Y;
            switch (part) {
                case 1:
                    return len(x - hx, y - hy, z) / 22;
                case 0:
                    return (5 + len(x, y - 24, z)) / 22;
                case 2:
                case 3: {
                    float sx = part == 2 ? -5 : 5;
                    return (len(sx - hx, 22 - hy, 0) + len(x - sx, y - 22, z)) / 22;
                }
                default: {
                    float jx = part == 4 ? -2 : 2;
                    return (len(jx - hx, 12 - hy, 0) + (12 - y) + Math.abs(z) * 0.3F) / 22;
                }
            }
        }
        // мышцы
        if (part == 1) {
            return Math.max(Math.abs(x) / 4, Math.abs(y - 18) / 6);
        }
        float cx = part == 2 ? -6 : part == 3 ? 6 : part == 4 ? -2 : part == 5 ? 2 : 0;
        float along = part == 0 ? (y - 24) / 8 : part <= 3 ? (24 - y) / 12 : (12 - y) / 12;
        float ang = (float) (Math.atan2(z, x - cx) / (Math.PI * 2)) + 0.5F;
        return (along + ang / 3) / 1.3334F;
    }

    // --- 5м: сетка голограммы по фронту печати (BirthEffects.hologram) ---

    /** Поле голограммы вокруг коробок мышц, пиксели клона. */
    static final float HOLO_PAD = 0.25F;
    /**
     * Ключ узла сетки — у ближайшей клетки вещества слоя не дальше стольких клеток (1/4 пикселя); дальше фронт не доходит.
     * Органы — только в туловище и голове: у них 2 пикселя, чтобы волна органов не перекидывалась на руки.
     */
    private static final int HOLO_REACH = 24, HOLO_REACH_ORGANS = 8;
    /**
     * Грани, которыми коробки прилегают друг к другу (сетки на них нет), по частям: биты 0 −x, 1 +x, 2 −y, 3 +y, 4 −z,
     * 5 +z. Голова — без низа, туловище — без боков, верха и низа, руки — без боков у туловища, ноги — без верха и боков
     * друг у друга.
     */
    private static final int[] HOLO_HIDDEN = {4, 15, 2, 1, 10, 9};
    /**
     * [slim] отрезки сетки по 7 чисел (x0 y0 z0 x1 y1 z1, ось нормали грани + 4 × номер части), пиксели клона: линии по границам пикселей
     * скина (шаг 1, Антон 30.11: шаг 2 — крупно), узлы — на каждом пикселе и на краях контура.
     */
    private static final float[][] HOLO_GRID = {holoGrid(MUSCLE_BOXES), holoGrid(MUSCLE_BOXES_SLIM)};
    /** [вид волны][slim] ключ волны у концов отрезков (2 на отрезок), 255 — фронт не доходит; собирается с деревом. */
    private static final byte[][][] HOLO_KEYS = new byte[7][2][];

    private static float[] holoGrid(float[][] boxes) {
        float[] out = new float[7 * 4096];
        int n = 0;
        for (int p = 0; p < 6; p++) {
            float[] lo = new float[3], hi = new float[3];
            for (int a = 0; a < 3; a++) {
                lo[a] = boxes[p][a] - HOLO_PAD;
                hi[a] = boxes[p][a + 3] + HOLO_PAD;
            }
            for (int face = 0; face < 6; face++) {
                if ((HOLO_HIDDEN[p] >> face & 1) != 0) {
                    continue;
                }
                int w = face / 2, u = (w + 1) % 3, v = (w + 2) % 3;
                float fixed = face % 2 == 0 ? lo[w] : hi[w];
                for (int dir = 0; dir < 2; dir++) { // линии поперёк u (вдоль v), потом поперёк v
                    int a = dir == 0 ? u : v, b = dir == 0 ? v : u;
                    int na = Math.round(boxes[p][a + 3] - boxes[p][a]), nb = Math.round(boxes[p][b + 3] - boxes[p][b]);
                    for (int i = 1; i < na; i++) {
                        for (int j = 0; j < nb; j++) {
                            for (int e = 0; e < 2; e++) {
                                int node = j + e; // узел: край контура или граница пикселя
                                float[] q = new float[3];
                                q[w] = fixed;
                                q[a] = boxes[p][a] + i;
                                q[b] = node == 0 ? lo[b] : node == nb ? hi[b] : boxes[p][b] + node;
                                System.arraycopy(q, 0, out, n + e * 3, 3);
                            }
                            out[n + 6] = w + p * 4;
                            n += 7;
                        }
                    }
                }
            }
        }
        return java.util.Arrays.copyOf(out, n);
    }

    /** Отрезки сетки голограммы (пиксели клона, по 7 чисел: два конца и код — ось нормали грани + 4 × номер части). */
    static float[] holoGrid(boolean slim) {
        return HOLO_GRID[slim ? 1 : 0];
    }

    /** Ключи концов отрезков сетки для растущей стадии; null — дерево ещё не собрано или стадии без волны (кожа). */
    static byte[] holoKeys(TileReplicator te) {
        int st = te.getStage();
        if (!treeDone || st < 0 || st >= STAGE_LAYER.length) {
            return null;
        }
        return HOLO_KEYS[STAGE_LAYER[st]][slim(te) ? 1 : 0];
    }

    /** Ключ фронта печати растущей стадии (как у вокселей: revealed доли роста); −1 — печать не началась. */
    static int holoTop(TileReplicator te, float partialTicks) {
        return revealed(te.getShownGrowth(partialTicks));
    }

    /**
     * Ключи узлов сетки голограммы по дереву печати t (в фоне, вместе с деревом): ключ ближайшей клетки вещества —
     * заливкой от вещества наружу по 6 соседям не дальше HOLO_REACH клеток.
     */
    private static void holoKeys(int w) {
        byte[] t = TREE[w];
        if (t == null) {
            return;
        }
        byte[] fill = t.clone();
        int[] queue = new int[TREE_N];
        int head = 0, tail = 0;
        for (int c = 0; c < TREE_N; c++) {
            if ((t[c] & 255) < RevealMesh.KEYS - 1) {
                queue[tail++] = c;
            }
        }
        int[] step = {1, -1, TREE_NX, -TREE_NX, TREE_NX * TREE_NZ, -TREE_NX * TREE_NZ};
        int reach = w == ORGAN_WAVE ? HOLO_REACH_ORGANS : HOLO_REACH;
        for (int d = 0; d < reach && head < tail; d++) {
            int end = tail;
            while (head < end) {
                int c = queue[head++];
                int i = c % TREE_NX, k = c / TREE_NX % TREE_NZ, j = c / (TREE_NX * TREE_NZ);
                for (int s = 0; s < 6; s++) {
                    boolean in = s == 0 ? i < TREE_NX - 1 : s == 1 ? i > 0 : s == 2 ? k < TREE_NZ - 1 : s == 3 ? k > 0
                            : s == 4 ? j < TREE_NY - 1 : j > 0;
                    int c2 = c + step[s];
                    if (in && (fill[c2] & 255) == RevealMesh.KEYS - 1 && (t[c2] & 255) == RevealMesh.KEYS - 1) {
                        fill[c2] = fill[c];
                        queue[tail++] = c2;
                    }
                }
            }
        }
        for (int sl = 0; sl < 2; sl++) {
            float[] g = HOLO_GRID[sl];
            byte[] keys = new byte[g.length / 7 * 2];
            for (int v = 0; v < keys.length; v++) {
                int o = v / 2 * 7 + v % 2 * 3;
                keys[v] = fill[treeCell(g[o], g[o + 1], g[o + 2])];
            }
            HOLO_KEYS[w][sl] = keys;
        }
    }

    // --- дерево печати (Антон 23.11: «всё в стадии проистекает из чего-то») ---

    /**
     * Сетка дерева: клетки 1/4 пикселя клона (как воксели печати) на весь клон. Доля волны клетки — длина кратчайшего
     * пути от корня слоя по веществу слоя (щель в один тексель — как вещество; сквозь пустоту — в TREE_AIR раз дороже,
     * то есть только если иначе не дойти), делённая на самую длинную. Поэтому новый воксель
     * всегда растёт от напечатанного, а не появляется отдельно там, где ближе к началу по прямой.
     */
    static final float TREE_X0 = -8.5F, TREE_Y0 = -0.5F, TREE_Z0 = -4.5F; // руки мышц — до x ±8
    static final int TREE_NX = 68, TREE_NY = 132, TREE_NZ = 36, TREE_N = TREE_NX * TREE_NY * TREE_NZ;
    /**
     * 5н-2: вещество слоя по виду волны на сетке дерева (какие клетки заняты его вокселями) — для пыли отката: что
     * отрывается и что стоит на пути. Собирается вместе с деревом, сбрасывается с ним.
     */
    private static final java.util.BitSet[] TREE_MAT = new java.util.BitSet[7];

    /**
     * 5н-2. Данные слоя стадии st (0–4) для пыли отката: [0] — ключи клеток слоя (byte[], сетка дерева), [1] — его
     * вещество (BitSet), дальше — вещество слоёв нижних стадий (всё, что уже напечатано и стоит). null — дерево печати
     * не собрано. Массивы после сборки не меняются: можно читать из фонового потока.
     */
    static Object[] dustInput(int st) {
        if (!treeDone || st < 0 || st > 5) {
            return null;
        }
        Object[] r = new Object[2 + st];
        if (st == 5) { // 5н-4, кожа: своего слоя на сетке нет (воксели кожи — по текселям скина), препятствие — всё тело
            r[0] = new byte[0];
            r[1] = new java.util.BitSet();
        } else {
            int w = STAGE_LAYER[st];
            if (TREE[w] == null || TREE_MAT[w] == null) {
                return null;
            }
            r[0] = TREE[w];
            r[1] = TREE_MAT[w];
        }
        for (int i = 0; i < st; i++) {
            java.util.BitSet m = TREE_MAT[STAGE_LAYER[i]];
            if (m == null) {
                return null;
            }
            r[2 + i] = m;
        }
        return r;
    }

    /** 5н-2: ключ фронта слоя на доле f (−1 — слоя ещё нет), как у сеток волны. */
    static int frontKey(float f) {
        return revealed(f);
    }
    private static final int TREE_AIR = 40;
    /**
     * Шаг фронта — 1/2 пикселя (20 единиц пути, шаг к соседу — 10): воксели печатаются слоями по два, у клеток одного
     * слоя один ключ, и грани склеиваются в прямоугольники (без шага граней скелета было в 1,7 раза больше прежнего).
     */
    private static final int TREE_STEP = 20;
    /** [вид волны] — ключ клетки 0..255 (null — не собрано): 5 × 323 тыс. клеток = 1,6 МБ. */
    private static final byte[][] TREE = new byte[7][];
    /** Сбор вещества: вид волны (0 — нет), отмеченные клетки и прежний ключ клетки +1 (для отчёта). */
    private static int treeCollect;
    private static java.util.BitSet treeMark;
    private static char[] treeOld;
    /** Дерево собрано (или не собралось — тогда прежние формулы); сбрасывается с ресурсами. */
    private static volatile boolean treeDone;
    /** Поток, который сейчас собирает дерево (вложенные вызовы ensureTrees в нём не ждут); null — никто. */
    private static volatile Thread treeThread;
    /** Сборка дерева в фоне (только поток отрисовки) и сколько она шла, мс (для журнала первого показа). */
    private static java.util.concurrent.Future<?> treeFuture;
    private static volatile long treeMs;

    private static int treeCell(float x, float y, float z) {
        int i = Math.max(0, Math.min(TREE_NX - 1, (int) Math.floor((x - TREE_X0) * 4)));
        int j = Math.max(0, Math.min(TREE_NY - 1, (int) Math.floor((y - TREE_Y0) * 4)));
        int k = Math.max(0, Math.min(TREE_NZ - 1, (int) Math.floor((z - TREE_Z0) * 4)));
        return (j * TREE_NZ + k) * TREE_NX + i;
    }

    /**
     * Дерево печати пяти слоёв (один раз, до первой их сетки): вещество слоя собирается пробной сборкой его сеток
     * (точки, где сетка спрашивает волну), корни — центр мозга (нервы), центр сердца (сосуды и органы: к органу путь идёт
     * по сосудам, орган растёт от места, где в него входит сосуд), середина позвоночника (скелет и мышцы, muscleTree).
     */
    private static void ensureTrees() {
        Thread me = Thread.currentThread();
        if (treeDone || treeThread == me) {
            return;
        }
        if (me.getName().equals(PRE_NAME)) {
            buildTrees(); // работа в фоне после F3+T: дерево — здесь же (ждать очередь своего потока нельзя)
            return;
        }
        requestTrees();
        long t = System.nanoTime();
        try {
            treeFuture.get(); // нужно сейчас (первый показ не дождался): как раньше, в кадре
        } catch (Exception e) {
            MatterRebirth.LOG.warn("clone print tree in background failed: {}", e.toString());
        }
        if (!treeDone) {
            buildTrees();
        }
        RenderDebug.event(null, String.format("print tree: waited %.1f ms in frame", (System.nanoTime() - t) / 1e6));
    }

    /** Дерево печати — в фоновом потоке сеток (один раз до сброса ресурсов); только поток отрисовки. */
    private static void requestTrees() {
        if (treeDone || treeFuture != null) {
            return;
        }
        int gen = preGen;
        treeFuture = PRE.submit(() -> {
            if (gen == preGen) {
                buildTrees();
            }
        });
    }

    private static void buildTrees() {
        if (treeDone) {
            return;
        }
        treeThread = Thread.currentThread();
        long t0 = System.nanoTime();
        try {
            loadInner();
            treeOld = RenderDebug.on() ? new char[TREE_N] : null; // прежние ключи — только для отчёта
            java.util.BitSet nerves = treeCollect(NERVE_WAVE), vessels = treeCollect(VESSEL_WAVE),
                    organs = treeCollect(ORGAN_WAVE), bones = treeCollect(SKELETON_WAVE);
            float bx = 0, by = 28, bz = 0;
            if (brainBoxes != null && brainBoxes.length > 0) {
                float[] lo = {9, 99, 9}, hi = {-9, -99, -9};
                for (float[] e : brainBoxes) {
                    for (int a = 0; a < 3; a++) {
                        lo[a] = Math.min(lo[a], e[a]);
                        hi[a] = Math.max(hi[a], e[a + 3]);
                    }
                }
                bx = (lo[0] + hi[0]) / 2;
                by = (lo[1] + hi[1]) / 2;
                bz = (lo[2] + hi[2]) / 2;
            }
            StringBuilder info = new StringBuilder();
            TREE[NERVE_WAVE] = tree("nerves", nerves, null, bx, by, bz, info);
            TREE[VESSEL_WAVE] = tree("vessels", vessels, null, heartX, heartY, heartZ, info);
            TREE[ORGAN_WAVE] = tree("organs", organs, vessels, heartX, heartY, heartZ, info);
            TREE[SKELETON_WAVE] = tree("skeleton", bones, null, 0, 18, -2, info);
            TREE[MUSCLE_WAVE] = muscleTree(info, bones);
            TREE_MAT[NERVE_WAVE] = nerves;
            TREE_MAT[VESSEL_WAVE] = vessels;
            TREE_MAT[ORGAN_WAVE] = organs;
            TREE_MAT[SKELETON_WAVE] = bones;
            for (int w : STAGE_LAYER) {
                holoKeys(w); // 5м: сетка голограммы
            }
            treeMs = (System.nanoTime() - t0) / 1000000;
            treeDone = true;
            RenderDebug.event(null, "print tree built in " + treeMs + " ms (" + Thread.currentThread().getName() + "):" + info);
        } catch (RuntimeException e) {
            treeDone = true; // не пересобирать на каждом кадре: до перезагрузки ресурсов — прежние формулы
            java.util.Arrays.fill(TREE, null);
            java.util.Arrays.fill(TREE_MAT, null);
            for (byte[][] k : HOLO_KEYS) {
                k[0] = k[1] = null;
            }
            musTree = null;
            MatterRebirth.LOG.warn("Clone print tree failed, using wave formulas: {}", e.toString());
        } finally {
            treeThread = null;
            treeOld = null;
        }
    }

    /** Пробная сборка сеток слоя w: отмечает клетки, где сетки спрашивают волну; сетки и цели лучей выбрасываются. */
    private static java.util.BitSet treeCollect(int w) {
        java.util.BitSet m = new java.util.BitSet(TREE_N);
        treeMark = m;
        treeCollect = w;
        try {
            if (w == NERVE_WAVE) {
                shellWave(2);
                printMesh(0);
                brainWave();
            } else if (w == VESSEL_WAVE) {
                shellWave(3);
                printMesh(1);
                heartWave();
            } else if (w == ORGAN_WAVE) {
                printMesh(2);
            } else {
                skeletonWave();
            }
        } finally {
            treeCollect = 0;
            treeMark = null;
            SHELL_WAVE[0] = SHELL_WAVE[1] = null;
            java.util.Arrays.fill(PRINT, null);
            java.util.Arrays.fill(SHELL_T, null);
            java.util.Arrays.fill(PRINT_T, null);
            brainWave = heartWave = skeletonWave = null;
            brainT = heartT = skeletonT = null;
            brainBand = heartBand = PRINT_BAND;
        }
        return m;
    }

    /**
     * Кратчайшие пути от клетки вещества, ближайшей к (rx, ry, rz), по 26 соседям (шаг 10, по ребру 14, по углу 17;
     * в пустоту — ×TREE_AIR) и через клетку от вещества к веществу (20 и 22); conduit — вещество, по которому путь идёт, но которое в этом слое не печатается (сосуды
     * для органов). Доля — (путь с шагом TREE_STEP − наименьший) / (наибольший − наименьший) по клеткам слоя.
     */
    private static byte[] tree(String name, java.util.BitSet mat, java.util.BitSet conduit, float rx, float ry, float rz,
                               StringBuilder info) {
        if (mat.isEmpty()) {
            return null;
        }
        java.util.BitSet walk = mat;
        if (conduit != null) {
            walk = (java.util.BitSet) mat.clone();
            walk.or(conduit);
        }
        int[] dist = new int[TREE_N];
        java.util.Arrays.fill(dist, Integer.MAX_VALUE);
        paths(mat, walk, nearest(walk, rx, ry, rz), 0, dist);
        return treeKeys(name, mat, conduit, dist, info);
    }

    /** Клетка вещества, ближайшая к точке (x, y, z). */
    private static int nearest(java.util.BitSet walk, float x, float y, float z) {
        int root = -1;
        float best = Float.MAX_VALUE;
        for (int c = walk.nextSetBit(0); c >= 0; c = walk.nextSetBit(c + 1)) {
            int i = c % TREE_NX, k = c / TREE_NX % TREE_NZ, j = c / (TREE_NX * TREE_NZ);
            float dx = TREE_X0 + (i + 0.5F) / 4 - x, dy = TREE_Y0 + (j + 0.5F) / 4 - y, dz = TREE_Z0 + (k + 0.5F) / 4 - z;
            float d = dx * dx + dy * dy + dz * dz;
            if (d < best) {
                best = d;
                root = c;
            }
        }
        return root;
    }

    /**
     * Кратчайшие пути от клетки root (длина d0) по веществу walk; dist — длины (MAX_VALUE — не дошли), уже записанные
     * короче не меняются. Стоп, когда дошли до всех клеток mat.
     */
    private static void paths(java.util.BitSet mat, java.util.BitSet walk, int root, int d0, int[] dist) {
        boolean[] solid = new boolean[TREE_N];
        for (int c = walk.nextSetBit(0); c >= 0; c = walk.nextSetBit(c + 1)) {
            solid[c] = true;
        }
        // 26 соседей, затем 30 через клетку (смещение 2 по одной оси и до 1 по другой) — только от вещества к веществу:
        // щель в один тексель (вена под артерией, стык костей) перешагивается как вещество, а не прыжком сквозь пустоту
        int[] off = new int[56], cost = new int[56];
        int no = 0;
        for (int pass = 0; pass < 2; pass++) {
            for (int dj = -2; dj <= 2; dj++) {
                for (int dk = -2; dk <= 2; dk++) {
                    for (int di = -2; di <= 2; di++) {
                        int m = Math.max(Math.abs(di), Math.max(Math.abs(dj), Math.abs(dk))), q = di * di + dj * dj + dk * dk;
                        if (pass == 0 ? m == 1 : m == 2 && q <= 5) {
                            off[no] = (dj * TREE_NZ + dk) * TREE_NX + di;
                            cost[no++] = Math.round((float) Math.sqrt(q) * 10);
                        }
                    }
                }
            }
        }
        // очередь по корзинам (длины целые, шаг не длиннее 22 · TREE_AIR); стоп, когда дошли до всего вещества слоя
        int nb = 22 * TREE_AIR + 1;
        boolean[] reached = new boolean[TREE_N];
        int[][] bucket = new int[nb][];
        int[] bn = new int[nb];
        dist[root] = d0;
        bucket[d0 % nb] = new int[]{root};
        bn[d0 % nb] = 1;
        int left = 1, todo = mat.cardinality();
        for (int d = d0; left > 0 && todo > 0; d++) {
            int q = d % nb;
            while (bn[q] > 0) {
                int c = bucket[q][--bn[q]];
                left--;
                if (dist[c] != d) {
                    continue;
                }
                if (mat.get(c) && !reached[c]) {
                    reached[c] = true;
                    todo--;
                }
                int i = c % TREE_NX, k = c / TREE_NX % TREE_NZ, j = c / (TREE_NX * TREE_NZ);
                if (i == 0 || k == 0 || j == 0 || i == TREE_NX - 1 || k == TREE_NZ - 1 || j == TREE_NY - 1) {
                    continue; // край сетки (вещества у края нет): соседи вне сетки
                }
                boolean far = solid[c] && i > 1 && k > 1 && j > 1 && i < TREE_NX - 2 && k < TREE_NZ - 2 && j < TREE_NY - 2;
                for (int e = 0, ne = far ? 56 : 26; e < ne; e++) {
                    int n = c + off[e];
                    if (e >= 26 && !solid[n]) {
                        continue;
                    }
                    int nd = d + (solid[n] ? cost[e] : cost[e] * TREE_AIR);
                    if (nd < dist[n]) {
                        dist[n] = nd;
                        int b = nd % nb;
                        if (bucket[b] == null) {
                            bucket[b] = new int[256];
                        } else if (bn[b] == bucket[b].length) {
                            bucket[b] = java.util.Arrays.copyOf(bucket[b], bn[b] * 2);
                        }
                        bucket[b][bn[b]++] = n;
                        left++;
                    }
                }
            }
        }
    }

    /**
     * Окна частей в волне мышц по дереву печати: [часть] = {первая доля, последняя доля} (null — дерева нет, окна MUS_WIN).
     */
    private static float[][] musTree;

    /**
     * Дерево мышц (Антон 23.11, «максимально приближено к реальной физике»; по ходу развития зародыша): от середины
     * позвоночника по мышечному слою туловища — спина, бока, грудь и живот; руки — от плеча (от верха туловища у
     * края), ноги — от таза (низ туловища), голова — от шеи (верх туловища у спины). Каждая часть — свой путь по своим
     * клеткам, начатый с длиной пути туловища в месте стыка: иначе рука, прижатая к боку, начиналась бы с середины.
     * Вещество — наружный слой вокселей коробок мышц (обычных и тонких рук). 5н-3 (Антон 06.12: «откат мышц не
     * должен обнажать пустотелость модели, равно как и рост»): у рук и ног вещество — вся коробка до кости (клетки
     * скелета bones не в счёт), глубже — печатается раньше: длина пути клетки меньше на шаг за каждую клетку глубины
     * от боковых граней (не раньше начала своей части). Голова и туловище — по-прежнему слой: внутри череп и рёбра.
     */
    private static byte[] muscleTree(StringBuilder info, java.util.BitSet bones) {
        java.util.BitSet[] part = new java.util.BitSet[6];
        java.util.BitSet mat = new java.util.BitSet(TREE_N);
        byte[] depth = new byte[TREE_N];
        int inner = 0;
        for (int p = 0; p < 6; p++) {
            part[p] = new java.util.BitSet(TREE_N);
            for (float[] b : new float[][]{MUSCLE_BOXES[p], MUSCLE_BOXES_SLIM[p]}) {
                for (float x = b[0] + 0.125F; x < b[3]; x += 0.25F) {
                    for (float y = b[1] + 0.125F; y < b[4]; y += 0.25F) {
                        for (float z = b[2] + 0.125F; z < b[5]; z += 0.25F) {
                            int c = treeCell(x, y, z);
                            if (x - b[0] < 0.25F || b[3] - x < 0.25F || y - b[1] < 0.25F || b[4] - y < 0.25F
                                    || z - b[2] < 0.25F || b[5] - z < 0.25F) {
                                part[p].set(c);
                            } else if (p >= 2 && (bones == null || !bones.get(c))) {
                                if (!part[p].get(c)) {
                                    inner++;
                                }
                                part[p].set(c);
                                int dep = (int) (Math.min(Math.min(x - b[0], b[3] - x), Math.min(z - b[2], b[5] - z)) * 4);
                                depth[c] = (byte) Math.max(depth[c], dep);
                            }
                        }
                    }
                }
            }
            mat.or(part[p]);
        }
        info.append(" muscles volume: ").append(inner).append(" inner cells of arms and legs;");
        int[] dist = new int[TREE_N], run = new int[TREE_N];
        java.util.Arrays.fill(dist, Integer.MAX_VALUE);
        int body = Part.BODY.ordinal();
        java.util.Arrays.fill(run, Integer.MAX_VALUE);
        paths(part[body], part[body], nearest(part[body], 0, 18, -2), 0, run);
        int[] bodyRun = run.clone();
        // стык с туловищем: {точка на туловище, точка на части}
        float[][] joint = {{0, 23.875F, -1.875F, 0, 24.125F, -1.875F}, null,
                {-3.875F, 23.875F, 0, -4.125F, 23.875F, 0}, {3.875F, 23.875F, 0, 4.125F, 23.875F, 0},
                {-2, 12.125F, 0, -2, 11.875F, 0}, {2, 12.125F, 0, 2, 11.875F, 0}};
        for (int p = 0; p < 6; p++) {
            if (p != body) {
                float[] j = joint[p];
                int d0 = bodyRun[nearest(part[body], j[0], j[1], j[2])];
                java.util.Arrays.fill(run, Integer.MAX_VALUE);
                paths(part[p], part[p], nearest(part[p], j[3], j[4], j[5]), d0 + 10, run);
            } else {
                System.arraycopy(bodyRun, 0, run, 0, TREE_N);
            }
            int first = Integer.MAX_VALUE;
            for (int c = part[p].nextSetBit(0); c >= 0; c = part[p].nextSetBit(c + 1)) {
                first = Math.min(first, run[c]);
            }
            for (int c = part[p].nextSetBit(0); c >= 0; c = part[p].nextSetBit(c + 1)) {
                int d = run[c];
                if (depth[c] > 0 && d != Integer.MAX_VALUE) {
                    d = Math.max(first, d - 10 * depth[c]); // 5н-3: глубже — раньше
                }
                dist[c] = Math.min(dist[c], d);
            }
        }
        byte[] t = treeKeys("muscles", mat, null, dist, info);
        TREE_MAT[MUSCLE_WAVE] = mat;
        float[][] win = new float[6][];
        for (int p = 0; p < 6; p++) {
            int lo = 255, hi = 0;
            for (int c = part[p].nextSetBit(0); c >= 0; c = part[p].nextSetBit(c + 1)) {
                lo = Math.min(lo, t[c] & 255);
                hi = Math.max(hi, t[c] & 255);
            }
            win[p] = new float[]{lo / (float) RevealMesh.KEYS, (hi + 1) / (float) RevealMesh.KEYS};
            info.append(p == 0 ? " (" : ", ").append(Part.values()[p]).append(' ').append(lo).append("..").append(hi);
        }
        info.append(')');
        musTree = win;
        return t;
    }

    /** Ключи клеток по длинам путей dist: (длина с шагом TREE_STEP − наименьшая) / (наибольшая − наименьшая) по клеткам mat. */
    private static byte[] treeKeys(String name, java.util.BitSet mat, java.util.BitSet conduit, int[] dist, StringBuilder info) {
        int lo = Integer.MAX_VALUE, hi = 0;
        for (int c = mat.nextSetBit(0); c >= 0; c = mat.nextSetBit(c + 1)) {
            lo = Math.min(lo, dist[c]);
            hi = Math.max(hi, dist[c]);
        }
        byte[] t = new byte[TREE_N];
        float span = Math.max(1, hi - lo);
        for (int c = 0; c < TREE_N; c++) {
            t[c] = (byte) RevealMesh.key(dist[c] == Integer.MAX_VALUE ? 1 : (Math.round(dist[c] / (float) TREE_STEP) * TREE_STEP - lo) / span);
        }
        info.append(' ').append(name).append(' ').append(mat.cardinality()).append(" cells, path ").append(hi / 40F).append(" px");
        if (RenderDebug.on()) { // отчёт для журнала (debugLog): отдельно начинающихся кусков до и после
            info.append(", islands ").append(islands(mat, conduit, treeOld, null)).append(" -> ").append(islands(mat, conduit, null, t));
        }
        return t;
    }

    /**
     * Сколько раз печать начинается отдельно от уже напечатанного (отчёт): связные куски клеток слоя с одним ключом,
     * у которых ни одной клетки слоя с меньшим ключом ближе 1/2 пикселя (conduit — напечатан раньше, слой предыдущей
     * стадии). old — прежние ключи (+1), иначе — по дереву t.
     */
    private static int islands(java.util.BitSet mat, java.util.BitSet conduit, char[] old, byte[] t) {
        int[] key = new int[TREE_N];
        if (conduit != null) {
            for (int c = conduit.nextSetBit(0); c >= 0; c = conduit.nextSetBit(c + 1)) {
                key[c] = -1;
            }
        }
        for (int c = mat.nextSetBit(0); c >= 0; c = mat.nextSetBit(c + 1)) {
            key[c] = old != null ? old[c] : 1 + (t[c] & 255);
        }
        java.util.BitSet seen = new java.util.BitSet(TREE_N);
        int[] stack = new int[TREE_N];
        int count = 0;
        for (int c0 = mat.nextSetBit(0); c0 >= 0; c0 = mat.nextSetBit(c0 + 1)) {
            if (seen.get(c0) || key[c0] <= 0) { // нет вещества или conduit
                continue;
            }
            int kv = key[c0], sp = 0;
            boolean lower = false;
            stack[sp++] = c0;
            seen.set(c0);
            while (sp > 0) {
                int c = stack[--sp];
                int i = c % TREE_NX, k = c / TREE_NX % TREE_NZ, j = c / (TREE_NX * TREE_NZ);
                for (int dj = -2; dj <= 2; dj++) {
                    for (int dk = -2; dk <= 2; dk++) {
                        for (int di = -2; di <= 2; di++) {
                            int ni = i + di, nj = j + dj, nk = k + dk;
                            if (ni < 0 || nj < 0 || nk < 0 || ni >= TREE_NX || nj >= TREE_NY || nk >= TREE_NZ) {
                                continue;
                            }
                            int n = (nj * TREE_NZ + nk) * TREE_NX + ni, kn = key[n];
                            if (kn == 0) {
                                continue;
                            }
                            if (kn < kv) {
                                lower = true;
                            } else if (kn == kv && !seen.get(n) && Math.abs(di) <= 1 && Math.abs(dj) <= 1 && Math.abs(dk) <= 1) {
                                seen.set(n);
                                stack[sp++] = n;
                            }
                        }
                    }
                }
            }
            if (!lower) {
                count++;
            }
        }
        return count;
    }

    private static float len(float x, float y, float z) {
        return (float) Math.sqrt(x * x + y * y + z * z);
    }

    /** Волна нервов (2) или сосудов (3): оболочка, остывание и светодиоды по пикселям (собирается при первом показе). */
    // --- сборка сеток заранее (Антон 25.11: на старте стадии один кадр 32–102 мс — сборка сеток в потоке отрисовки) ---

    /** Расчёт сетки без OpenGL (в фоне или сейчас); вернёт, что доделать в потоке отрисовки: списки и присвоения. */
    private interface Job {
        Done cpu();
    }

    /** Посчитанная сетка: что доделать в потоке отрисовки и её кусочки (списки OpenGL загружаются заранее, stagePrebuilt). */
    private static final class Done {
        final Runnable finish;
        final RevealMesh.Builder[] builders;
        long cpuNanos;
        boolean staged;

        Done(Runnable finish, RevealMesh.Builder... builders) {
            this.finish = finish;
            this.builders = builders;
        }
    }

    /** Когда в последний раз грузились списки заранее (одна порция на кадр, а не на каждую машину). */
    private static long lastStage;
    /** Порция загрузки списков заранее за кадр, нс. */
    static final long STAGE_BUDGET = 2_000_000;

    /** Занять порцию загрузки списков этого кадра (5н-1+: сетки распада делят её с сетками стадий); false — уже занята. */
    static boolean stageSlot() {
        long now = System.nanoTime();
        if (now - lastStage < 6_000_000) {
            return false;
        }
        lastStage = now;
        return true;
    }

    private static final String PRE_NAME = "Matter Rebirth clone mesh prebuild";
    /** Один фоновый поток низкого приоритета: работы по очереди, без OpenGL. */
    static final java.util.concurrent.ExecutorService PRE = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, PRE_NAME);
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    /** Работы в фоне по имени сетки (только поток отрисовки). */
    private static final java.util.HashMap<String, java.util.concurrent.Future<Done>> PENDING = new java.util.HashMap<>();
    /** Поколение сеток: F3+T его меняет, работа прежнего поколения, не начавшись, ничего не считает. */
    private static volatile int preGen;

    /** Сетка нужна сейчас: готовая в фоне доделывается (списки), иначе ждём её или считаем здесь, как раньше. */
    private static void finish(String key, Job job) {
        if (treeCollect != 0) { // сбор вещества для дерева печати (поток дерева): сетка без списков, без журнала и очереди
            job.cpu().finish.run();
            return;
        }
        java.util.concurrent.Future<Done> fu = PENDING.remove(key);
        long t0 = System.nanoTime();
        Done d = null;
        String how = "built now";
        if (fu != null) {
            boolean ready = fu.isDone();
            try {
                d = fu.get();
                how = ready ? "prebuilt in background" : "waited for background";
            } catch (Exception e) {
                MatterRebirth.LOG.warn("clone mesh prebuild {} failed, building now: {}", key, e.toString());
            }
        }
        if (d == null) {
            long c = System.nanoTime();
            d = job.cpu();
            d.cpuNanos = System.nanoTime() - c;
        } else if (d.staged) {
            how += ", lists loaded ahead";
        }
        long t1 = System.nanoTime();
        d.finish.run();
        long t2 = System.nanoTime();
        if (treeCollect == 0) {
            frameBuilt(key, (t2 - t0) / 1e6);
            RenderDebug.event(null, String.format("mesh %s: %s, cpu %.1f ms, this frame %.1f ms (gl lists %.1f ms)", key, how,
                    d.cpuNanos / 1e6, (t2 - t0) / 1e6, (t2 - t1) / 1e6));
        }
    }

    /**
     * Заранее, в фоне: сетка, которой ещё нет (missing) и которая скоро понадобится. Только когда дерево печати готово.
     * Вернёт, готова ли сетка к показу без расчёта в кадре: уже есть, посчитана и списки загружены, или работа не удалась
     * (тогда finish соберёт сейчас).
     */
    private static boolean prebuild(String key, boolean missing, Job job) {
        if (!missing) {
            return true;
        }
        java.util.concurrent.Future<Done> fu = PENDING.get(key);
        if (fu != null) {
            if (!fu.isDone()) {
                return false;
            }
            try {
                Done d = fu.get();
                return d == null || d.staged;
            } catch (Exception e) {
                return true;
            }
        }
        if (!treeDone || treeCollect != 0) {
            return false;
        }
        int gen = preGen;
        PENDING.put(key, PRE.submit(() -> {
            if (gen != preGen) {
                return null; // F3+T до начала: считать по прежним картинкам незачем
            }
            long t = System.nanoTime();
            Done d = job.cpu();
            d.cpuNanos = System.nanoTime() - t;
            return d;
        }));
        return false;
    }

    /**
     * Списки OpenGL посчитанных в фоне сеток — заранее, порцией до STAGE_BUDGET за кадр (Антон 25.11: в кадре на старте
     * стадии 11–47 мс уходило на них). На старте стадии сетка уже загружена, build её только отдаёт.
     */
    private static void stagePrebuilt() {
        long now = System.nanoTime();
        if (now - lastStage < 6_000_000) {
            return; // эта порция уже была в этом кадре (другая машина)
        }
        for (java.util.Map.Entry<String, java.util.concurrent.Future<Done>> e : PENDING.entrySet()) {
            java.util.concurrent.Future<Done> f = e.getValue();
            if (!f.isDone()) {
                continue;
            }
            Done d;
            try {
                d = f.get();
            } catch (Exception ex) {
                continue; // finish соберёт сейчас и напишет в журнал
            }
            if (d == null || d.staged) {
                continue;
            }
            lastStage = now;
            long left = STAGE_BUDGET;
            for (RevealMesh.Builder b : d.builders) {
                long t = System.nanoTime();
                if (!b.stage(left)) {
                    return;
                }
                left -= System.nanoTime() - t;
                if (left <= 0) {
                    break;
                }
            }
            boolean all = true;
            int slices = 0;
            long max = 0;
            for (RevealMesh.Builder b : d.builders) {
                RevealMesh m = b.staged();
                all &= m != null && m.compiled();
                if (m != null) {
                    slices = Math.max(slices, m.slices);
                    max = Math.max(max, m.maxSlice);
                }
            }
            if (all) {
                d.staged = true;
                RenderDebug.event(null, String.format("mesh %s: lists loaded ahead, %d meshes, up to %d slices, longest slice %.1f ms",
                        e.getKey(), d.builders.length, slices, max / 1e6));
            }
            return;
        }
    }

    /** F3+T: фоновые работы — дождаться (идущая читает дерево печати) и забыть, до сброса сеток. */
    private static void dropPrebuilds() {
        preGen++;
        if (treeFuture != null) {
            try {
                treeFuture.get(); // идущая сборка дерева пишет в TREE и объёмы: дождаться до сброса
            } catch (Exception ignored) {
                // прежнее поколение
            }
            treeFuture = null;
        }
        for (java.util.concurrent.Future<Done> f : PENDING.values()) {
            try {
                Done d = f.get();
                if (d != null) {
                    for (RevealMesh.Builder b : d.builders) {
                        b.discard(); // загруженные заранее списки — освободить
                    }
                }
            } catch (Exception ignored) {
                // работа прежнего поколения: результат не нужен
            }
        }
        PENDING.clear();
    }

    /**
     * Сетки соседних стадий — заранее в фоне (каждый кадр, дёшево): следующая при росте, предыдущая при откате. Готовые
     * слои (десятки граней) собираются сразу, как раньше.
     */
    private static void prebuildAround(TileReplicator te, int st) {
        if (!treeDone || st >= TileReplicator.STAGES) {
            return;
        }
        stagePrebuilt();
        prebuildStage(te, st - 1);
        prebuildStage(te, st + 1);
        boolean slim = st + 1 >= 4 && slim(te);
        listsReady(st + 1, slim);
        listsReady(st - 1, slim);
    }

    /**
     * Сетки растущего слоя стадии s — в фоне, если их ещё нет: волна, печать по вокселям, мозг и сердце (Антон 26.11:
     * печать сердца, сосудов и органов на старте стадии ещё 12–18 мс в кадре). Вернёт, все ли готовы к показу.
     */
    private static boolean prebuildStage(TileReplicator te, int s) {
        switch (s) {
            case 0:
                return prebuild("nerves wave", SHELL_WAVE[0] == null, () -> shellJob(2))
                        & prebuild(PRINT_KEY[0], PRINT[0] == null, () -> printJob(0))
                        & prebuild("brain print", brainWave == null, CloneRenderer::brainJob);
            case 1:
                return prebuild("vessels wave", SHELL_WAVE[1] == null, () -> shellJob(3))
                        & prebuild(PRINT_KEY[1], PRINT[1] == null, () -> printJob(1))
                        & prebuild("heart print", heartWave == null, CloneRenderer::heartJob);
            case 2:
                return prebuild(PRINT_KEY[2], PRINT[2] == null, () -> printJob(2));
            case 3:
                return prebuild("skeleton wave", skeletonWave == null, CloneRenderer::skeletonJob);
            case 4: {
                boolean slim = slim(te);
                int v = slim ? 1 : 0;
                return prebuild("muscles" + (slim ? " slim" : ""), MUSCLE_WAVES[v][Part.BODY.ordinal()] == null
                        || COVER[v][Part.BODY.ordinal()] == null, () -> musclesJob(slim));
            }
            default:
                return true;
        }
    }

    // --- первый показ (Антон 26.11: первая загрузка 270 мс в кадре, после F3+T 71–123 мс — дерево печати и сетки стадии) ---

    /** Машины, у которых клон показан: [когда впервые нужен, нс; показан 0/1]. F3+T очищает. */
    private static final java.util.WeakHashMap<TileReplicator, long[]> WARM = new java.util.WeakHashMap<>();
    /** Дольше этого клон не ждёт фоновой подготовки: недостающее собирается в кадре, как раньше. */
    private static final long WARM_MAX = 2_000_000_000L;

    /**
     * Клона можно рисовать: дерево печати и сетки текущей стадии готовы (посчитаны в фоне, списки загружены по кусочку).
     * До того клон не рисуется (доли секунды после появления машины или F3+T), и в кадре нет ни дерева, ни сборки сеток.
     */
    private static boolean warm(TileReplicator te, int st) {
        long[] w = WARM.get(te);
        if (w != null && w[1] != 0) {
            return true;
        }
        long now = System.nanoTime();
        if (w == null) {
            w = new long[]{now, 0, 0, 0};
            WARM.put(te, w);
        }
        boolean late = now - w[0] > WARM_MAX;
        if (!late) {
            if (!treeDone) {
                requestTrees();
                return false;
            }
            stagePrebuilt();
            boolean meshes = st >= TileReplicator.STAGES || prebuildStage(te, st);
            if (!(meshes & listsReady(st, slim(te)))) {
                return false;
            }
        }
        w[1] = 1;
        RenderDebug.event(te, String.format("clone warm-up: shown after %d ms at stage %d (print tree in background %d ms%s)",
                (now - w[0]) / 1000000, st, treeMs, late ? "; timed out, the rest is built now" : ", stage meshes loaded ahead"));
        return true;
    }

    /**
     * Небольшие списки готового состояния стадии st (готовые слои, объёмы внутри, мозг и сердце) — заранее, не больше
     * одного за кадр (Антон 26.11, Actinium beta: три списка объёмов в кадре старта скелета — 112 мс, на alpha 6 мс).
     * Вернёт, все ли уже есть.
     */
    private static boolean listsReady(int st, boolean slim) {
        if (st < 1 || !innerDone) {
            return st < 1;
        }
        if (System.nanoTime() - lastStage < 6_000_000) {
            return listsMissing(st, slim, false) == 0; // порция этого кадра уже ушла
        }
        int left = listsMissing(st, slim, true);
        return left == 0;
    }

    /** Сколько списков стадии st нет; build — собрать первый недостающий (и считать его ещё не готовым в этом кадре). */
    private static int listsMissing(int st, boolean slim, boolean build) {
        int n = 0;
        int v = slim ? 1 : 0;
        int[][] need = st >= 6 ? new int[][]{{0, 5, v}} : st == 5 ? new int[][]{{0, 4, v}} : null;
        if (need == null) {
            java.util.List<int[]> l = new java.util.ArrayList<>();
            l.add(new int[]{0, 2, 0});
            if (st >= 2) {
                l.add(new int[]{0, 3, 0});
            }
            if (st >= 4) {
                l.add(new int[]{0, 1, 0});
            }
            l.add(new int[]{1, st >= 3 ? 2 : 0, 0});
            if (st >= 2) {
                l.add(new int[]{1, st >= 3 ? 3 : 1, 0});
            }
            if (st >= 3) {
                l.add(new int[]{1, 4, 0});
            }
            l.add(new int[]{2, 0, 0});
            if (st >= 2) {
                l.add(new int[]{2, 1, 0});
            }
            need = l.toArray(new int[0][]);
        }
        for (int[] e : need) {
            boolean missing = e[0] == 0 ? STATIC[e[1]][e[2]] < 0 : e[0] == 1 ? INNER_LIST[e[1]] < 0 && innerSize(e[1]) > 0
                    : ORGAN_LIST[e[1]] < 0 && (e[1] == 0 ? brainBoxes : heartBoxes) != null && (e[1] == 0 ? brainBoxes : heartBoxes).length > 0;
            if (!missing) {
                continue;
            }
            n++;
            if (build) {
                build = false;
                lastStage = System.nanoTime();
                if (e[0] == 0) {
                    buildStatic(e[1], e[2]);
                } else if (e[0] == 1) {
                    buildInner(e[1]);
                } else {
                    buildOrgan(e[1]);
                }
            }
        }
        return n;
    }

    private static int innerSize(int kind) {
        int[][] q = kind == 0 ? innerNerves : kind == 1 ? innerVessels : kind == 2 ? innerNervesOut : kind == 3 ? innerVesselsOut : innerOrgans;
        return q == null ? 0 : q.length;
    }

    /**
     * Растущий слой стадии st показывается, когда его сетки и списки готовы (посчитаны в фоне и загружены заранее):
     * стадия, до которой не дошла подготовка соседних (перезапуск с готового клона на нервы, скачок), начинается на
     * несколько кадров позже, а не одним кадром в 60–180 мс (журнал 26.11). Не дольше WARM_MAX — потом как раньше.
     */
    private static boolean stageReady(TileReplicator te, int st, boolean slim) {
        long[] w = WARM.get(te);
        if (w == null || w.length < 4) {
            return true;
        }
        stagePrebuilt();
        boolean ok = prebuildStage(te, st) & listsReady(st, slim);
        long now = System.nanoTime();
        if (ok || w[2] == st + 1 && now - w[3] > WARM_MAX) {
            if (w[2] == st + 1) {
                RenderDebug.event(te, String.format("stage %d wave: waited %d ms for meshes not loaded ahead%s", st,
                        (now - w[3]) / 1000000, ok ? "" : "; timed out, the rest is built now"));
                w[2] = 0;
            }
            return true;
        }
        if (w[2] != st + 1) {
            w[2] = st + 1;
            w[3] = now;
        }
        return false;
    }

    /** Клон этой машины уже показан (лучам проекторов есть куда светить). */
    private static boolean shown(TileReplicator te) {
        long[] w = WARM.get(te);
        return w != null && w[1] != 0;
    }

    private static RevealMesh shellWave(int g) {
        int i = g - 2;
        if (SHELL_WAVE[i] == null) {
            ensureTrees();
            finish(g == 2 ? "nerves wave" : "vessels wave", () -> shellJob(g));
        }
        return SHELL_WAVE[i];
    }

    /** Расчёт оболочки нервов (g 2) или сосудов (3) без OpenGL; списки и присвоения — в том, что вернётся (finish). */
    private static Done shellJob(int g) {
        int i = g - 2;
        // объём внутри туловища и головы — печать по вокселям (printMesh), здесь только оболочка
        RevealMesh.Builder b = new RevealMesh.Builder(withLeds(2, RevealMesh.FULL, RevealMesh.POS)).runs(2, LED_SETS);
        Cells c = new Cells(b, image(g == 2 ? NERVES : VESSELS), CELL1, g, 0, 1, -1, -1); // ключ — у каждого вокселя
        c.ledSet = 2;
        c.targets = new Targets();
        Box box = new Box(null, -ALL, ALL, NO_TINT, FACES);
        box.sink = c;
        for (Part part : Part.values()) {
            c.part = part.ordinal();
            shell(box, part, g == 3 ? VESSEL_SHELL : NERVE_SHELL);
        }
        Targets t = c.targets;
        return new Done(() -> {
            if (SHELL_WAVE[i] == null) {
                SHELL_T[i] = t;
                SHELL_WAVE[i] = built(g == 2 ? "nerves wave" : "vessels wave", mesh(b));
            } else {
                b.discard();
            }
        }, b);
    }

    /** Органы растут волной от сердца — печать по вокселям (printWave), лучи на фронте. */
    private static void organWave(TileReplicator te, float f) {
        if (revealed(f) < 0) {
            return;
        }
        drawn("wave organs +voxel print" + (f < 0.999F ? " +edge" : ""));
        curOk = false;
        printWave(te, printMesh(2), ORGANS_PALETTE, f);
    }

    /**
     * Печать по вокселям, сетка объёма i (0 нервы, 1 сосуды, 2 органы): набор 0 — грани объёма по вокселям (палитра),
     * 1 — те же грани для остывания (бирюза поверх, гаснет к хвосту), 2.. — светодиоды по группам перелива: печатаемый
     * воксель — куб цвета печати (его грани наружу и к ещё не напечатанным соседям). Ключ грани — ключ её вокселя
     * (центр вокселя на волне), поэтому печатаемые и готовые грани делят объём без щелей и без граней на одной
     * плоскости. Толщина печатаемого слоя — не меньше наибольшей разницы ключей соседей (иначе на фронте щель).
     */
    private static PrintMesh printMesh(int i) {
        if (PRINT[i] == null) {
            ensureTrees();
            finish(PRINT_KEY[i], () -> printJob(i));
        }
        return PRINT[i];
    }

    /** Имена печати по вокселям в журнале сеток и в работах заранее. */
    private static final String[] PRINT_KEY = {"nerves print", "vessels print", "organs print"};

    /** Расчёт печати по вокселям объёма i без OpenGL; присвоения и списки — в finish. */
    private static Done printJob(int i) {
            loadInner();
            int[][] faces = i == 0 ? innerNerves : i == 1 ? innerVessels : innerOrgans;
            int[] vox = i == 0 ? voxNerves : i == 1 ? voxVessels : voxOrgans;
            int w = i == 0 ? NERVE_WAVE : i == 1 ? VESSEL_WAVE : ORGAN_WAVE, palW = i == 2 ? ORGAN_PAL_W : INNER_PAL_W;
            int body = Part.BODY.ordinal();
            float q = 1F / innerVox;
            java.util.HashMap<Long, Integer> keys = new java.util.HashMap<>();
            for (int r = 0; r + 3 < vox.length; r += 4) {
                for (int z = vox[r + 2]; z < vox[r + 2] + vox[r + 3]; z++) {
                    keys.put(vkey(vox[r], vox[r + 1], z),
                            RevealMesh.key(wave(w, body, (vox[r] + 0.5F) * q, (vox[r + 1] + 0.5F) * q, (z + 0.5F) * q)));
                }
            }
            RevealMesh.Builder b = new RevealMesh.Builder(withLeds(1, RevealMesh.FULL, RevealMesh.POS)).runs(2, LED_SETS);
            int leds = 0;
            java.util.HashSet<Long> own = new java.util.HashSet<>(); // грани вокселей из json: (воксель, направление)
            for (int[] e : faces) {
                int d = e[0], v0 = e[1] - (d % 2 == 0 ? 1 : 0);
                for (int a = e[2]; a < e[2] + e[4]; a++) {
                    for (int bb = e[3]; bb < e[3] + e[5]; bb++) {
                        float[] cq = innerQuad(e, a, bb, a + 1, bb + 1, palW);
                        int x = d < 2 ? v0 : a, y = d < 2 ? a : d < 4 ? v0 : bb, z = d < 4 ? bb : v0;
                        Integer k = keys.get(vkey(x, y, z));
                        int kk = k != null ? k : RevealMesh.key(wave(w, body, (cq[0] + cq[10]) / 2, (cq[1] + cq[11]) / 2, (cq[2] + cq[12]) / 2));
                        b.add(0, kk, cq);
                        b.add(1, kk, cq);
                        b.add(2 + led(ledGroup(x, y, z), cq), kk, cq);
                        own.add(vkey(x, y, z) * 8 + d);
                        leds++;
                    }
                }
            }
            int maxDiff = 0;
            int[] cell = new int[7];
            Targets tg = new Targets();
            for (java.util.Map.Entry<Long, Integer> en : keys.entrySet()) {
                long v = en.getKey();
                int x = (int) (v >> 20) - 512, y = (int) ((v >> 10) & 1023) - 512, z = (int) (v & 1023) - 512, kv = en.getValue();
                boolean shown = false;
                for (int d = 0; d < 6; d++) {
                    shown |= own.contains(v * 8 + d);
                }
                for (int d = 0; d < 6; d++) {
                    int sg = d % 2 == 0 ? 1 : -1, nx = x + (d < 2 ? sg : 0), ny = y + (d / 2 == 1 ? sg : 0), nz = z + (d >= 4 ? sg : 0);
                    Integer kn = keys.get(vkey(nx, ny, nz));
                    if (kn == null) {
                        continue;
                    }
                    maxDiff = Math.max(maxDiff, Math.abs(kn - kv));
                    // грань к соседу, который напечатается позже: видна, пока печатается этот воксель; если json уже
                    // дал эту грань (стык двух объёмов, например сосудов туловища и головы), второй раз не кладём
                    if (kn > kv && !own.contains(v * 8 + d)) {
                        int up = sg > 0 ? 1 : 0;
                        cell[0] = d;
                        cell[1] = (d < 2 ? x : d < 4 ? y : z) + up;
                        cell[2] = d < 2 ? y : x;
                        cell[3] = d < 4 ? z : y;
                        cell[4] = cell[5] = 1;
                        float[] lq = innerQuad(cell, cell[2], cell[3], cell[2] + 1, cell[3] + 1, palW);
                        b.add(2 + led(ledGroup(x, y, z), lq), kv, lq);
                        leds++;
                        shown = true;
                    }
                }
                if (shown) { // видимый при печати воксель — цель лучей
                    tg.add(kv, (x + 0.5F) * q, (y + 0.5F) * q, (z + 0.5F) * q);
                }
            }
            int band = Math.max(maxDiff + 1, PRINT_BAND);
            String name = i == 0 ? "nerves" : i == 1 ? "vessels" : "organs";
            String info = name + " voxel print (" + keys.size() + " voxels, band " + band + " keys, led faces " + leds + ")";
            return new Done(() -> {
                if (PRINT[i] == null) {
                    PRINT_T[i] = tg;
                    PRINT[i] = new PrintMesh(built(info, mesh(b)), band);
                } else {
                    b.discard();
                }
            }, b);
    }

    /** Воксель (x, y, z) в одном числе (координаты сетки объёма −512..511). */
    private static long vkey(int x, int y, int z) {
        return ((long) (x + 512) << 20) | ((long) (y + 512) << 10) | (z + 512);
    }

    /** Группа перелива светодиода вокселя: одна на все его грани, у соседей — вразнобой. */
    private static int ledGroup(int x, int y, int z) {
        int h = (x * 73856093) ^ (y * 19349663) ^ (z * 83492791);
        h = (h ^ (h >>> 16)) * 0x45D9F3B; // перемешать: у малого органа (сердце) верхние биты почти не меняются
        return (h ^ (h >>> 16)) & (LED_GROUPS - 1);
    }

    /**
     * Набор светодиода от base: группа перелива × класс освещённости грани по нормали (верх, бока z, бока x и низ),
     * чтобы кубики читались объёмом, а не сплошным пятном.
     */
    private static int led(int group, float[] q) {
        float nx = Math.abs(q[21]), ny = q[22], nz = Math.abs(q[23]);
        int cls = ny > 0.5F ? 0 : nz >= nx && nz > 0.5F ? 1 : 2;
        return group * LED_SHADES.length + cls;
    }

    /** Форматы наборов head, затем наборы светодиодов (LED_GROUPS × LED_SHADES, без текстуры). */
    /** Наборы светодиодов после head: tiers ярусов сдвига глубины (LED_SETS наборов в каждом). */
    private static int[] withLeds(int tiers, int... head) {
        int[] r = java.util.Arrays.copyOf(head, head.length + tiers * LED_SETS);
        java.util.Arrays.fill(r, head.length, r.length, RevealMesh.POS);
        return r;
    }

    /** Центры вокселей (пиксели клона) по ключам волны; у сердца — в его системе, place — сдвиг и наклон. */
    private static final class Targets {
        final float[][] pts = new float[RevealMesh.KEYS][];
        final int[] n = new int[RevealMesh.KEYS];
        boolean placed;
        float ox, oy, oz, cos = 1, sin;
        int total;

        void add(int key, float x, float y, float z) {
            if (key < 0 || key >= RevealMesh.KEYS) {
                return;
            }
            float[] a = pts[key];
            int k = n[key] * 3;
            if (a == null || k + 3 > a.length) {
                pts[key] = a = java.util.Arrays.copyOf(a == null ? new float[24] : a, a == null ? 24 : a.length * 2);
            }
            a[k] = x;
            a[k + 1] = y;
            a[k + 2] = z;
            n[key]++;
            total++;
        }

        void place(float x, float y, float z, float tilt) {
            placed = true;
            ox = x;
            oy = y;
            oz = z;
            cos = (float) Math.cos(tilt);
            sin = (float) Math.sin(tilt);
        }

        /** Точка j ключа key в пикселях клона — в out[0..2]. */
        void get(int key, int j, float[] out) {
            float[] a = pts[key];
            float x = a[j * 3], y = a[j * 3 + 1], z = a[j * 3 + 2];
            if (placed) { // как GlStateManager.translate, затем rotate вокруг z (heartPrint)
                out[0] = ox + x * cos - y * sin;
                out[1] = oy + x * sin + y * cos;
                out[2] = oz + z;
            } else {
                out[0] = x;
                out[1] = y;
                out[2] = z;
            }
        }
    }

    /** Сетка печати и толщина печатаемого слоя в ключах. */
    private static final class PrintMesh {
        final RevealMesh mesh;
        final int band;

        PrintMesh(RevealMesh mesh, int band) {
            this.mesh = mesh;
            this.band = band;
        }
    }

    /**
     * Печать объёма на доле f: готовые воксели — гранями с палитрой, за фронтом остывают из бирюзы (свечение гаснет к
     * хвосту), на фронте печатаемые воксели — светодиоды. Выращенный (f ≥ 0,999) — только грани.
     */
    private static void printWave(TileReplicator te, PrintMesh pm, ResourceLocation palette, float f) {
        int top = revealed(f);
        if (top < 0) {
            return;
        }
        boolean open = f < 0.999F && !lite; // lite: ровный срез без светодиодов и свечения
        int low = open ? top - pm.band + 1 : top + 1;
        bind(palette);
        RenderDebug.src(RenderDebug.WAVE);
        pm.mesh.draw(0, 0, low - 1);
        drewTextured(pm.mesh, low - 1);
        if (open) {
            int rgb = cutColor(te);
            glowBand(pm.mesh, 1, low - 1, (low - 0.5F) / RevealMesh.KEYS, GLOW_BAND, rgb);
            leds(te, pm.mesh, 2, Math.max(0, low), top, rgb, LED_VOLUME_UNITS);
        }
    }

    /**
     * Светодиоды с ключами lo..hi (наборы base..base+3 по группам): каждая группа своим оттенком цвета печати, плавно
     * переливается; полная яркость.
     */
    private static void leds(TileReplicator te, RevealMesh m, int base, int lo, int hi, int rgb, int[] units) {
        Late o = lateSlot(L_LEDS, m);
        if (o != null) { // поздняя часть (flushLate): светодиоды всех печатей машины — подряд, после кромок
            o.a = base;
            o.b = lo;
            o.c = hi;
            o.rgb = rgb;
            o.units = units;
            lateOffsetEnds();
            return;
        }
        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240, 240);
        GlStateManager.disableTexture2D();
        ledsBegin();
        try {
            ledsKeys(m, base, lo, hi, rgb, units, ledTime(te));
        } finally {
            ledsEnd();
        }
        GlStateManager.enableTexture2D();
        GlStateManager.color(1, 1, 1, 1);
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
    }

    /** Время перелива светодиодов, с. */
    private static float ledTime(TileReplicator te) {
        return (te.getWorld().getTotalWorldTime() % 100000 + Minecraft.getMinecraft().getRenderPartialTicks()) / 20F;
    }

    /** Состояние светодиодов: сдвиг глубины (значение — у каждого яруса своё), наборы подряд из одного буфера. Парой с ledsEnd. */
    private static void ledsBegin() {
        // печатаемый воксель поверх всего, что лежит с ним в одной плоскости (готовые слои, оболочки) — без мерцания
        GlStateManager.enablePolygonOffset();
        RevealMesh.begin(); // наборы светодиодов подряд из одного буфера: привязка и указатели — один раз
    }

    private static void ledsEnd() {
        RevealMesh.end();
        latePoly = false;
        GlStateManager.disablePolygonOffset();
    }

    /** Светодиоды — сами грани: текстура выключена, карта света 240. */
    private static void ledsKeys(RevealMesh m, int base, int lo, int hi, int rgb, int[] units, float t) {
        RenderDebug.src(RenderDebug.LEDS);
        float[] c = lighten(rgb, 0.25F);
        // проход теней шейдерпака пишет только глубину: ярус светодиодов (12 наборов, разных лишь цветом) — одним
        // вызовом из слитого набора (те же грани с тем же сдвигом глубины). Окно интерфейса (gui) цвет рисует.
        boolean depthOnly = CloneDissolve.shadow && !CloneDissolve.gui;
        if (depthOnly) {
            GlStateManager.resetColor();
            GlStateManager.color(Math.min(1, c[0]), Math.min(1, c[1]), Math.min(1, c[2]), 1);
        }
        for (int tier = 0; tier < units.length; tier++) {
            GlStateManager.doPolygonOffset(-1, units[tier]);
            if (depthOnly && m.drawRun(base + tier * LED_SETS, lo, hi)) {
                continue;
            }
            for (int g = 0; g < LED_GROUPS; g++) {
                float lv = 0.85F + 0.3F * (float) Math.sin((t * LED_SPEED + g / (float) LED_GROUPS) * Math.PI * 2);
                for (int s = 0; s < LED_SHADES.length; s++) {
                    float v = lv * LED_SHADES[s];
                    GlStateManager.resetColor(); // отрисовка с цветом вершин сбивает запомненный цвет
                    GlStateManager.color(Math.min(1, c[0] * v), Math.min(1, c[1] * v), Math.min(1, c[2] * v), 1);
                    m.draw(base + tier * LED_SETS + g * LED_SHADES.length + s, lo, hi);
                }
            }
        }
    }

    /**
     * Волна скелета: кость (по кусочку на пиксель, пустые выкинуты), свечение кромки, изнанка (собирается при первом
     * показе).
     */
    private static RevealMesh skeletonWave() {
        if (skeletonWave == null) {
            ensureTrees();
            finish("skeleton wave", CloneRenderer::skeletonJob);
        }
        return skeletonWave;
    }

    private static Done skeletonJob() {
        RevealMesh.Builder b = new RevealMesh.Builder(withLeds(3, RevealMesh.FULL, RevealMesh.POS, RevealMesh.POS_TEX)).runs(3, LED_SETS);
        Cells c = new Cells(b, FreshSkeletonTexture.alphaImage(), CELL1, SKELETON_WAVE, 0, 1, -1, 2);
        c.ledSet = 3;
        c.sub = 4; // тексель скелета — пиксель клона, воксели по 1/4
        c.targets = new Targets();
        Box box = new Box(null, -ALL, ALL, NO_TINT, FACES);
        box.sink = c;
        int[] vol = {0, 0, 0};
        for (Part part : Part.values()) {
            c.part = part.ordinal();
            skeleton(box, part);
            if (part.ordinal() >= 2) { // 5н-3: кости рук и ног — сплошные
                int[] r = volume(b, VOLUME_LEDS, SKELETON_WAVE, part.ordinal(), BONES[part.ordinal()], boneInset(part), null);
                vol[0] += r[0];
                vol[1] += r[1];
                vol[2] = Math.max(vol[2], r[2]);
            }
        }
        if (treeCollect == 0) {
            skeletonVolBand = Math.max(PRINT_BAND, vol[2] + 1);
            RenderDebug.event(null, "skeleton volume: " + vol[0] + " cells inside arm and leg bones, " + vol[1]
                    + " led faces, print band " + skeletonVolBand + " keys");
        }
        Targets t = c.targets;
        return new Done(() -> {
            if (skeletonWave == null) {
                skeletonT = t;
                skeletonWave = built("skeleton wave", mesh(b));
            } else {
                b.discard();
            }
        }, b);
    }

    /**
     * 5н-3: отступы объёма кости части от её граней: под кубиками оболочки — на воксель; с той стороны, где грани у
     * кости нет (skeleton: бок руки к туловищу, верх ноги), — до самой грани.
     */
    private static float[] boneInset(Part part) {
        float[] r = VOLUME_ALL.clone();
        if (part == Part.ARM_R) {
            r[3] = 0; // +x, к туловищу
        } else if (part == Part.ARM_L) {
            r[0] = 0; // −x, к туловищу
        } else {
            r[4] = 0; // верх ноги
        }
        return r;
    }

    /**
     * Волна мышц части (собирается при первом показе): лицо (0), остывание (1), изнанка (2) и светодиоды по текселям
     * (3..), как у скелета; ключ — у каждого вокселя, как у скелета (Антон 23.11: клетки в пиксель печатались заметно крупнее); клетки берёт и укрытие костей cover.
     */
    private static RevealMesh muscleWave(boolean slim, Part part) {
        int v = slim ? 1 : 0, p = part.ordinal();
        if (MUSCLE_WAVES[v][p] == null) {
            ensureTrees();
            finish("muscles" + (slim ? " slim" : ""), () -> musclesJob(slim));
        }
        return MUSCLE_WAVES[v][p];
    }

    /**
     * Скелет (0), сосуды (1) или нервы (2) части с ключами по клеткам мышц над кусочками — для укрытия (собирается при
     * первом показе). Кость (лежит под мышцей или на её плоскости) уходит, когда появились все клетки мышц над ней, — без
     * просвета внутрь; сосуды и нервы (оболочки снаружи мышц) — когда появилась первая.
     */
    private static RevealMesh cover(int kind, Part part, boolean slim) {
        int p = part.ordinal(), v = slim ? 1 : 0, idx = kind * 2 + v;
        if (COVER[idx][p] == null) {
            ensureTrees();
            finish("muscles" + (slim ? " slim" : ""), () -> musclesJob(slim));
        }
        return COVER[idx][p];
    }

    /**
     * Расчёт волны мышц и укрытия костей, сосудов и нервов под ними (одна стадия — одной работой: укрытию нужны клетки
     * мышц) без OpenGL. По дереву печати ключи мышц общие на всё тело — все шесть частей в одной сетке (23.11 вечером:
     * шесть сеток рисовались по отдельности, и на мышцах вызовов было вшестеро больше, чем на скелете; журнал вызовов:
     * под мышцами шесть сеток на слой давали до 152 из 194 вызовов на кадр); без дерева — сетка на часть. У каждой
     * части свои клетки (укрытие, скрытые грани) и цели лучей, кусочки те же.
     */
    private static Done musclesJob(boolean slim) {
        int v = slim ? 1 : 0;
        boolean all = musTree != null;
        Part[][] groups = all ? new Part[][]{Part.values()}
                : java.util.Arrays.stream(Part.values()).map(q -> new Part[]{q}).toArray(Part[][]::new);
        java.awt.image.BufferedImage img = image(MUSCLE);
        RevealMesh.Builder[] mb = new RevealMesh.Builder[groups.length];
        @SuppressWarnings("unchecked")
        java.util.List<float[]>[] cells = new java.util.List[6];
        Targets[] targets = new Targets[6];
        int[] vol = {0, 0, 0};
        for (int gi = 0; gi < groups.length; gi++) {
            RevealMesh.Builder b = new RevealMesh.Builder(withLeds(3, RevealMesh.FULL, RevealMesh.POS, RevealMesh.POS_TEX)).runs(3, LED_SETS);
            mb[gi] = b;
            for (Part q : groups[gi]) {
                int qi = q.ordinal();
                Cells c = new Cells(b, img, CELL1, MUSCLE_WAVE, 0, 1, -1, 2);
                c.ledSet = 3;
                c.targets = new Targets();
                c.part = qi;
                if (q != Part.BODY) {
                    // грань, прижатая к туловищу (рука к боку, верх ноги, низ головы над ним), печатается позже его грани и
                    // всегда закрыта ею — не строится; грани туловища нужны, пока рука, нога или голова не напечатаны
                    c.hide = new float[][]{MUSCLE_BOXES[Part.BODY.ordinal()]};
                }
                c.rec = new java.util.ArrayList<>();
                cells[qi] = c.rec;
                targets[qi] = c.targets;
                Box box = new Box(null, -ALL, ALL, NO_TINT, FACES);
                box.sink = c;
                muscle(box, q, slim);
                if (all && qi >= 2) { // 5н-3: мышцы рук и ног — сплошные до кости
                    int[] r = volume(b, VOLUME_LEDS, MUSCLE_WAVE, qi, (slim ? MUSCLE_BOXES_SLIM : MUSCLE_BOXES)[qi], VOLUME_ALL,
                            TREE_MAT[SKELETON_WAVE]);
                    vol[0] += r[0];
                    vol[1] += r[1];
                    vol[2] = Math.max(vol[2], r[2]);
                }
            }
        }
        MUSCLE_VOL_BAND[v] = Math.max(PRINT_BAND, vol[2] + 1);
        RenderDebug.event(null, "muscles volume" + (slim ? " slim" : "") + ": " + vol[0] + " cells inside arms and legs, "
                + vol[1] + " led faces, print band " + MUSCLE_VOL_BAND[v] + " keys");
        // укрытие: скелет (0), сосуды (1), нервы (2)
        RevealMesh.Builder[][] cb = new RevealMesh.Builder[3][groups.length];
        java.awt.image.BufferedImage[] cimg = {FreshSkeletonTexture.alphaImage(), image(VESSELS), image(NERVES)};
        for (int kind = 0; kind < 3; kind++) {
            for (int gi = 0; gi < groups.length; gi++) {
                RevealMesh.Builder b = new RevealMesh.Builder(RevealMesh.FULL);
                cb[kind][gi] = b;
                for (Part q : groups[gi]) {
                    int qi = q.ordinal();
                    Cells c = new Cells(b, cimg[kind], kind == 0 ? CELL1 : CELL4, MUSCLE_WAVE, 0, -1, -1, -1);
                    c.part = qi;
                    c.over = cells[qi];
                    c.overAll = kind == 0;
                    Box box = new Box(null, -ALL, ALL, NO_TINT, FACES);
                    box.sink = c;
                    if (kind == 0) {
                        skeleton(box, q);
                    } else {
                        shell(box, q, kind == 1 ? VESSEL_SHELL : NERVE_SHELL);
                    }
                }
            }
        }
        RevealMesh.Builder[] allB = new RevealMesh.Builder[groups.length * 4];
        for (int gi = 0; gi < groups.length; gi++) {
            allB[gi * 4] = mb[gi];
            for (int kind = 0; kind < 3; kind++) {
                allB[gi * 4 + 1 + kind] = cb[kind][gi];
            }
        }
        return new Done(() -> {
            for (int gi = 0; gi < groups.length; gi++) {
                Part[] grp = groups[gi];
                String name = all ? "all parts" : grp[0].name();
                if (MUSCLE_WAVES[v][grp[0].ordinal()] == null) {
                    RevealMesh m = built("muscles wave " + name + (v == 1 ? " slim" : ""), mb[gi].build());
                    for (Part q : grp) {
                        MUSCLE_WAVES[v][q.ordinal()] = m;
                        MUSCLE_CELLS[v][q.ordinal()] = cells[q.ordinal()];
                        MUSCLE_T[v][q.ordinal()] = targets[q.ordinal()];
                    }
                } else {
                    mb[gi].discard();
                }
                for (int kind = 0; kind < 3; kind++) {
                    int idx = kind * 2 + v;
                    if (COVER[idx][grp[0].ordinal()] == null) {
                        RevealMesh m = built("cover " + (kind == 0 ? "skeleton " : kind == 1 ? "vessels " : "nerves ") + name
                                + (v == 1 ? " slim" : ""), cb[kind][gi].build());
                        for (Part q : grp) {
                            COVER[idx][q.ordinal()] = m;
                        }
                    } else {
                        cb[kind][gi].discard();
                    }
                }
            }
        }, allB);
    }

    /** Картинка текстуры мода (для прозрачности кусочков); нет — null (всё непрозрачно), в лог — предупреждение. */
    private static java.awt.image.BufferedImage image(ResourceLocation loc) {
        try (java.io.InputStream in = Minecraft.getMinecraft().getResourceManager().getResource(loc).getInputStream()) {
            return net.minecraft.client.renderer.texture.TextureUtil.readBufferedImage(in);
        } catch (Exception e) {
            MatterRebirth.LOG.warn("{} not read for the growth wave: {}", loc, e.toString());
            return null;
        }
    }

    /** Приёмник граней коробок: Box отдаёт ему грани вместо буфера (A, B, D — углы, B − A и D − A — стороны). */
    private interface FaceSink {
        void face(float ax, float ay, float az, float au, float av, float bx, float by, float bz, float bu, float bv,
                  float dx, float dy, float dz, float du, float dv, float nx, float ny, float nz, float shade,
                  float texW, float texH);
    }

    /**
     * Грани коробок → кусочки волны: грань делится на клетки по cell текселей, пустые (все тексели прозрачные) выкинуты,
     * соседние в ряду с одним ключом слиты. Набор main — грань с текстурой слоя; glow — свечение кромки по непрозрачным
     * текселям (рядами); band — срез поверх лица (сетка печати по координатам клона); inside — изнанка (чуть внутрь).
     */
    private static final class Cells implements FaceSink {
        private final RevealMesh.Builder out;
        private final int[] alpha;
        private final int imgW, imgH;
        private final int cell, waveKind, mainSet, glowSet, bandSet, insideSet;
        int part;
        /** Не null — записывать сюда клетки (cellBox): так волна мышц отдаёт свои клетки укрытию. */
        java.util.List<float[]> rec;
        /** Не null — ключ клетки не по формуле волны, а по клеткам мышц над ней (overKey); overAll — по всем, иначе по первой. */
        java.util.List<float[]> over;
        boolean overAll;
        /**
         * ≥ 0 — печать вокселями: каждый непрозрачный тексель (делённый на sub × sub) — воксель VOX вглубь от грани;
         * его ключ — по центру вокселя, на фронте он рисуется кубиком-светодиодом в набор ledSet + группа перелива
         * (4 набора подряд): лицо, низ и бока (кроме боков на ребре коробки и к соседу с тем же ключом).
         */
        int ledSet = -1;
        /** Куда класть центры кубиков-светодиодов (цели лучей), или null. */
        Targets targets;
        /** Построенные кубики-светодиоды (воксель сетки 1/8, любой части) и номер их грани: у ребра коробки воксель общий для двух граней. */
        private final java.util.HashMap<Long, Integer> cubes = new java.util.HashMap<>();
        /** Номер грани коробки (face), чьи кубики сейчас строятся. */
        private int faceNo;
        /** Делитель текселя: скелет — тексель = пиксель клона, воксели по 1/4 — sub 4. */
        int sub = 1;
        /**
         * Грань сплошного объёма из вокселей (мозг, сердце): ключ клетки — ключ вокселя сетки 1/4 под ней (центр вокселя
         * на VOX/2 вглубь, привязанный к сетке), чтобы готовые клетки и печатаемые воксели делили ключи без наложений.
         */
        boolean snap;
        /**
         * Коробки органа (свои координаты): тексель грани, чья точка чуть снаружи лежит внутри другой коробки, скрыт
         * внутри органа и не строится (Антон 23.11, вид из мозга: грани на стыках коробок внутри).
         */
        float[][] hide;

        private boolean buried(float[] f, float s, float t) {
            if (hide == null) {
                return false;
            }
            float x = f[0] + s * f[5] + t * f[10] + f[15] * 0.01F, y = f[1] + s * f[6] + t * f[11] + f[16] * 0.01F,
                    z = f[2] + s * f[7] + t * f[12] + f[17] * 0.01F;
            for (float[] e : hide) {
                if (x > e[0] + 1e-3F && x < e[3] - 1e-3F && y > e[1] + 1e-3F && y < e[4] - 1e-3F && z > e[2] + 1e-3F
                        && z < e[5] - 1e-3F) {
                    return true;
                }
            }
            return false;
        }

        /** Сдвиг и наклон вокруг z (place): грани в своих координатах, ключ волны — в координатах клона. */
        private float px, py, pz, pc = 1, ps;

        void place(float x, float y, float z, float tilt) {
            px = x;
            py = y;
            pz = z;
            pc = (float) Math.cos(tilt);
            ps = (float) Math.sin(tilt);
        }

        /** Ключ вокселя с центром (x, y, z) в своих координатах (сдвиг и наклон — place). */
        int voxKey(float x, float y, float z) {
            return RevealMesh.key(wave(waveKind, part, px + x * pc - y * ps, py + x * ps + y * pc, pz + z));
        }

        /**
         * 5н-9: ≠ 0 — брать только клетки, уже напечатанные к моменту корзины: ключ волны cutKind в точке клетки не
         * больше cutMax (SKIN_CUT — кожа: высота не больше cutMax ключей из 32 px); остальные клетки пропускаются.
         */
        int cutKind, cutMax;

        private int key(float x, float y, float z) {
            if (cutKind != 0) {
                float wx = px + x * pc - y * ps, wy = py + x * ps + y * pc, wz = pz + z;
                float pw = cutKind == SKIN_CUT ? wy / 32F : wave(cutKind, part, wx, wy, wz);
                if (pw >= 1 ? cutMax < RevealMesh.KEYS - 1 : RevealMesh.key(pw) > cutMax) {
                    return -1;
                }
            }
            if (snap) {
                x = ((float) Math.floor(x / VOX) + 0.5F) * VOX;
                y = ((float) Math.floor(y / VOX) + 0.5F) * VOX;
                z = ((float) Math.floor(z / VOX) + 0.5F) * VOX;
            }
            return RevealMesh.key(wave(waveKind, part, px + x * pc - y * ps, py + x * ps + y * pc, pz + z));
        }

        Cells(RevealMesh.Builder out, java.awt.image.BufferedImage img, int cell, int waveKind,
              int mainSet, int glowSet, int bandSet, int insideSet) {
            this.out = out;
            if (img != null) {
                imgW = img.getWidth();
                imgH = img.getHeight();
                alpha = img.getRGB(0, 0, imgW, imgH, null, 0, imgW);
            } else {
                imgW = imgH = 1;
                alpha = null;
            }
            this.cell = cell;
            this.waveKind = waveKind;
            this.mainSet = mainSet;
            this.glowSet = glowSet;
            this.bandSet = bandSet;
            this.insideSet = insideSet;
        }

        private boolean opaque(float u, float v) {
            if (alpha == null) {
                return true;
            }
            int x = Math.max(0, Math.min(imgW - 1, (int) Math.floor(u * imgW)));
            int y = Math.max(0, Math.min(imgH - 1, (int) Math.floor(v * imgH)));
            return (alpha[y * imgW + x] >>> 24) > 25; // как отсечка прозрачности 0,1
        }

        @Override
        public void face(float ax, float ay, float az, float au, float av, float bx, float by, float bz, float bu, float bv,
                         float dx, float dy, float dz, float du, float dv, float nx, float ny, float nz, float shade,
                         float texW, float texH) {
            faceNo++;
            int nS = Math.round(Math.abs(bu - au) * texW + Math.abs(bv - av) * texH) * sub;
            int nT = Math.round(Math.abs(du - au) * texW + Math.abs(dv - av) * texH) * sub;
            if (nS <= 0 || nT <= 0) {
                return;
            }
            float[] f = {ax, ay, az, au, av, bx - ax, by - ay, bz - az, bu - au, bv - av, dx - ax, dy - ay, dz - az, du - au, dv - av,
                    nx, ny, nz, shade};
            // обход лица (A, A+S, A+S+T, A+T) относительно нормали: кубики повторяют его
            float wx = f[6] * f[12] - f[7] * f[11], wy = f[7] * f[10] - f[5] * f[12], wz = f[5] * f[11] - f[6] * f[10];
            wind = wx * nx + wy * ny + wz * nz >= 0 ? 1 : -1;
            int cs = (nS + cell - 1) / cell, ct = (nT + cell - 1) / cell;
            boolean[] op = new boolean[nS * nT];
            int[] ck = new int[cs * ct];
            java.util.Arrays.fill(ck, -1);
            for (int j = 0; j < nT; j++) {
                for (int i = 0; i < nS; i++) {
                    float s = (i + 0.5F) / nS, t = (j + 0.5F) / nT;
                    if (opaque(au + s * f[8] + t * f[13], av + s * f[9] + t * f[14]) && !buried(f, s, t)) {
                        op[j * nS + i] = true;
                        ck[j / cell * cs + i / cell] = 0;
                    }
                }
            }
            for (int cj = 0; cj < ct; cj++) {
                for (int ci = 0; ci < cs; ci++) {
                    if (ck[cj * cs + ci] < 0) {
                        continue;
                    }
                    float s0 = ci * cell / (float) nS, s1 = Math.min(nS, ci * cell + cell) / (float) nS;
                    float t0 = cj * cell / (float) nT, t1 = Math.min(nT, cj * cell + cell) / (float) nT;
                    if (over != null) {
                        ck[cj * cs + ci] = overKey(cellBox(f, s0, t0, s1, t1, 0));
                    } else {
                        float s = (s0 + s1) * 0.5F, t = (t0 + t1) * 0.5F, in = ledSet >= 0 || snap ? VOX * 0.5F : 0; // центр вокселя
                        ck[cj * cs + ci] = key(ax + s * f[5] + t * f[10] - nx * in, ay + s * f[6] + t * f[11] - ny * in,
                                az + s * f[7] + t * f[12] - nz * in);
                    }
                    if (rec != null) {
                        rec.add(cellBox(f, s0, t0, s1, t1, ck[cj * cs + ci]));
                    }
                }
            }
            // лицо, срез и изнанка: прямоугольники клеток с одним ключом — одним куском (ряд, затем вниз, пока ряд
            // ниже такой же; меньше граней, Антон 23.11: «оптимизировать и печатаемое»)
            boolean[] used = new boolean[cs * ct];
            for (int cj = 0; cj < ct; cj++) {
                for (int ci = 0; ci < cs; ) {
                    int k = ck[cj * cs + ci];
                    if (k < 0 || used[cj * cs + ci]) {
                        ci++;
                        continue;
                    }
                    int ce = ci + 1;
                    while (ce < cs && ck[cj * cs + ce] == k && !used[cj * cs + ce]) {
                        ce++;
                    }
                    int cje = cj + 1;
                    while (cje < ct && sameRun(ck, used, cs, cje, ci, ce, k)) {
                        cje++;
                    }
                    for (int r = cj; r < cje; r++) {
                        java.util.Arrays.fill(used, r * cs + ci, r * cs + ce, true);
                    }
                    float s0 = ci * cell / (float) nS, s1 = Math.min(nS, ce * cell) / (float) nS;
                    float t0 = cj * cell / (float) nT, t1 = Math.min(nT, cje * cell) / (float) nT;
                    out.add(mainSet, k, rect(f, s0, t0, s1, t1, 0));
                    if (bandSet >= 0) {
                        out.add(bandSet, k, rect(f, s0, t0, s1, t1, 1));
                    }
                    if (insideSet >= 0) {
                        out.add(insideSet, k, rect(f, s0, t0, s1, t1, 2));
                    }
                    ci = ce;
                }
            }
            if (glowSet < 0) {
                return;
            }
            // свечение: прямоугольники непрозрачных текселей с одним ключом клетки (ряд, затем вниз); кубики — по текселю
            boolean[] glowUsed = new boolean[nS * nT];
            for (int j = 0; j < nT; j++) {
                for (int i = 0; i < nS; ) {
                    int k = op[j * nS + i] && !glowUsed[j * nS + i] ? ck[j / cell * cs + i / cell] : -1;
                    if (k < 0) {
                        i++;
                        continue;
                    }
                    int ie = i + 1;
                    while (ie < nS && op[j * nS + ie] && !glowUsed[j * nS + ie] && ck[j / cell * cs + ie / cell] == k) {
                        ie++;
                    }
                    int je = j + 1;
                    while (je < nT && glowRow(op, ck, glowUsed, nS, cs, je, i, ie, k)) {
                        je++;
                    }
                    for (int r = j; r < je; r++) {
                        java.util.Arrays.fill(glowUsed, r * nS + i, r * nS + ie, true);
                        if (ledSet >= 0) {
                            for (int q = i; q < ie; q++) {
                                cube(f, op, ck, nS, nT, cs, q, r, k);
                            }
                        }
                    }
                    out.add(glowSet, k, rect(f, i / (float) nS, j / (float) nT, ie / (float) nS, je / (float) nT, 0));
                    i = ie;
                }
            }
        }

        /**
         * Кубик-светодиод вокселя под текселем (q, j) с ключом k: лицо, низ (на VOX вглубь) и бока. Воксель у ребра
         * коробки общий с соседней гранью: он строится один раз (первой гранью, со всеми боками — иначе на ребре, где у
         * соседней грани пусто, кубик открыт), второй раз не кладётся (двойные грани на одной плоскости). Бок к
         * непрозрачному соседу с тем же ключом скрыт (печатаются вместе). Порядок обхода вершин — как у лица.
         */
        private void cube(float[] f, boolean[] op, int[] ck, int nS, int nT, int cs, int q, int j, int k) {
            float s0 = q / (float) nS, s1 = (q + 1) / (float) nS, t0 = j / (float) nT, t1 = (j + 1) / (float) nT;
            float sm = (s0 + s1) * 0.5F, tm = (t0 + t1) * 0.5F;
            int vx = Math.round((f[0] + sm * f[5] + tm * f[10] - f[15] * VOX * 0.5F) * 8),
                    vy = Math.round((f[1] + sm * f[6] + tm * f[11] - f[16] * VOX * 0.5F) * 8),
                    vz = Math.round((f[2] + sm * f[7] + tm * f[12] - f[17] * VOX * 0.5F) * 8);
            long own = vkey(vx, vy, vz); // без части: оболочки туловища и руки у плеча заходят друг в друга
            if (cubes.containsKey(own)) {
                return; // этот воксель уже построен соседней гранью
            }
            // кубик другой грани почти там же (у ребра коробки сетки текселей двух граней сдвинуты на 1/8; коробки одной
            // части перекрываются, как оболочка туловища у плеча): совпадающие боковины двух кубиков мерцали (Антон 23.11).
            // Кубики одной грани стоят через 2/8, сюда не попадают.
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        Integer fo = cubes.get(vkey(vx + dx, vy + dy, vz + dz));
                        if (fo != null && fo != faceNo) {
                            return;
                        }
                    }
                }
            }
            cubes.put(own, faceNo);
            int grp = ledGroup(vx, vy, vz);
            if (targets != null) {
                targets.add(k, f[0] + sm * f[5] + tm * f[10] - f[15] * VOX * 0.5F, f[1] + sm * f[6] + tm * f[11] - f[16] * VOX * 0.5F,
                        f[2] + sm * f[7] + tm * f[12] - f[17] * VOX * 0.5F);
            }
            float[] a = pt(f, s0, t0, 0), b = pt(f, s1, t0, 0), c = pt(f, s1, t1, 0), d = pt(f, s0, t1, 0);
            float[] a2 = pt(f, s0, t0, VOX), b2 = pt(f, s1, t0, VOX), c2 = pt(f, s1, t1, VOX), d2 = pt(f, s0, t1, VOX);
            float[] sv = {f[5], f[6], f[7]}, tv = {f[10], f[11], f[12]};
            out.add(ledSet + LED_SETS + CloneRenderer.led(grp, quad(a, b, c, d, f[15], f[16], f[17], f[18])), k,
                    quad(a, b, c, d, f[15], f[16], f[17], f[18]));                            // лицо — ярус ближе
            led(grp, quad(d2, c2, b2, a2, -f[15], -f[16], -f[17], f[18]), k);                // низ
            if (q == 0 || !same(op, ck, nS, cs, q - 1, j, k)) {
                led(grp, side(a, d, d2, a2, sv, -1, f[18]), k);
            }
            if (q == nS - 1 || !same(op, ck, nS, cs, q + 1, j, k)) {
                led(grp, side(b, c, c2, b2, sv, 1, f[18]), k);
            }
            if (j == 0 || !same(op, ck, nS, cs, q, j - 1, k)) {
                led(grp, side(a, b, b2, a2, tv, -1, f[18]), k);
            }
            if (j == nT - 1 || !same(op, ck, nS, cs, q, j + 1, k)) {
                led(grp, side(d, c, c2, d2, tv, 1, f[18]), k);
            }
        }

        /** Ряд клеток r, столбцы ci..ce−1: все с ключом k и ещё не взяты (тогда прямоугольник растёт вниз). */
        private static boolean sameRun(int[] ck, boolean[] used, int cs, int r, int ci, int ce, int k) {
            for (int c = ci; c < ce; c++) {
                if (ck[r * cs + c] != k || used[r * cs + c]) {
                    return false;
                }
            }
            return true;
        }

        private boolean glowRow(boolean[] op, int[] ck, boolean[] used, int nS, int cs, int r, int i, int ie, int k) {
            for (int q = i; q < ie; q++) {
                if (!op[r * nS + q] || used[r * nS + q] || ck[r / cell * cs + q / cell] != k) {
                    return false;
                }
            }
            return true;
        }

        private void led(int grp, float[] q, int k) {
            out.add(ledSet + CloneRenderer.led(grp, q), k, q);
        }

        private boolean same(boolean[] op, int[] ck, int nS, int cs, int q, int j, int k) {
            return op[j * nS + q] && ck[j / cell * cs + q / cell] == k;
        }

        /** Точка грани (s, t), на depth вглубь. */
        private static float[] pt(float[] f, float s, float t, float depth) {
            return new float[]{f[0] + s * f[5] + t * f[10] - f[15] * depth, f[1] + s * f[6] + t * f[11] - f[16] * depth,
                    f[2] + s * f[7] + t * f[12] - f[17] * depth};
        }

        /** Четырёхугольник p0..p3 в формате кусочка (x, y, z, u, v ×4, затенение, нормаль). */
        private static float[] quad(float[] p0, float[] p1, float[] p2, float[] p3, float nx, float ny, float nz, float shade) {
            float[] r = new float[24];
            float[][] p = {p0, p1, p2, p3};
            for (int i = 0; i < 4; i++) {
                r[i * 5] = p[i][0];
                r[i * 5 + 1] = p[i][1];
                r[i * 5 + 2] = p[i][2];
            }
            r[20] = shade;
            r[21] = nx;
            r[22] = ny;
            r[23] = nz;
            return r;
        }

        /**
         * Бок кубика с наружу направленной нормалью sign·dir (dir — сторона грани): обход вершин выбирается так, чтобы
         * лицевая сторона смотрела наружу так же, как у лица кубика.
         */
        private float[] side(float[] p0, float[] p1, float[] p2, float[] p3, float[] dir, int sign, float shade) {
            float l = (float) Math.sqrt(dir[0] * dir[0] + dir[1] * dir[1] + dir[2] * dir[2]);
            float nx = dir[0] / l * sign, ny = dir[1] / l * sign, nz = dir[2] / l * sign;
            float ux = p1[0] - p0[0], uy = p1[1] - p0[1], uz = p1[2] - p0[2];
            float vx = p2[0] - p0[0], vy = p2[1] - p0[1], vz = p2[2] - p0[2];
            float cx = uy * vz - uz * vy, cy = uz * vx - ux * vz, cz = ux * vy - uy * vx;
            boolean flip = (cx * nx + cy * ny + cz * nz) * windSign() < 0;
            return flip ? quad(p3, p2, p1, p0, nx, ny, nz, shade) : quad(p0, p1, p2, p3, nx, ny, nz, shade);
        }

        /** Знак обхода лица относительно нормали в текущей грани (задаётся в face перед кубиками). */
        private float wind = 1;

        private float windSign() {
            return wind;
        }

        /** Клетка грани s0..s1 × t0..t1: {nx, ny, nz, x0, y0, z0, x1, y1, z1, ключ}. */
        private static float[] cellBox(float[] f, float s0, float t0, float s1, float t1, int key) {
            float[] r = {f[15], f[16], f[17], Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE, -Float.MAX_VALUE,
                    -Float.MAX_VALUE, -Float.MAX_VALUE, key};
            for (int i = 0; i < 4; i++) {
                float s = i == 1 || i == 2 ? s1 : s0, t = i >= 2 ? t1 : t0;
                for (int a = 0; a < 3; a++) {
                    float x = f[a] + s * f[5 + a] + t * f[10 + a];
                    r[3 + a] = Math.min(r[3 + a], x);
                    r[6 + a] = Math.max(r[6 + a], x);
                }
            }
            return r;
        }

        /**
         * Ключ укрытия клетки c (cellBox): клетки мышц с той же нормалью, перекрывающие её в плоскости грани, — наибольший
         * их ключ (overAll) или наименьший; таких нет (под прозрачным местом мышцы) — последний, кусочек уходит с частью.
         */
        private int overKey(float[] c) {
            int ax = Math.abs(c[0]) > 0.5F ? 0 : Math.abs(c[1]) > 0.5F ? 1 : 2;
            int a1 = ax == 0 ? 1 : 0, a2 = ax == 2 ? 1 : 2;
            int k = -1;
            for (float[] m : over) {
                if (m[0] * c[0] + m[1] * c[1] + m[2] * c[2] < 0.5F) {
                    continue;
                }
                if (Math.min(c[6 + a1], m[6 + a1]) - Math.max(c[3 + a1], m[3 + a1]) < 0.02F
                        || Math.min(c[6 + a2], m[6 + a2]) - Math.max(c[3 + a2], m[3 + a2]) < 0.02F) {
                    continue;
                }
                int mk = (int) m[9];
                k = k < 0 ? mk : overAll ? Math.max(k, mk) : Math.min(k, mk);
            }
            return k < 0 ? RevealMesh.KEYS - 1 : k;
        }

        /**
         * Кусок грани s0..s1 × t0..t1 (доли сторон A→B и A→D): 4 вершины × (x, y, z, u, v), затенение, нормаль.
         * kind 0 — текстура слоя; 1 — сетка печати по координатам клона (как крышка среза); 2 — то же, на INSET внутрь.
         */
        private static float[] rect(float[] f, float s0, float t0, float s1, float t1, int kind) {
            float[] q = new float[24];
            float[] ss = {s0, s1, s1, s0}, tt = {t0, t0, t1, t1};
            float in = kind == 2 ? INSET : 0;
            for (int i = 0; i < 4; i++) {
                float s = ss[i], t = tt[i];
                float x = f[0] + s * f[5] + t * f[10] - f[15] * in;
                float y = f[1] + s * f[6] + t * f[11] - f[16] * in;
                float z = f[2] + s * f[7] + t * f[12] - f[17] * in;
                q[i * 5] = x;
                q[i * 5 + 1] = y;
                q[i * 5 + 2] = z;
                if (kind == 0) {
                    q[i * 5 + 3] = f[3] + s * f[8] + t * f[13];
                    q[i * 5 + 4] = f[4] + s * f[9] + t * f[14];
                } else { // бока — по z и y, верх и низ — по x и z, перед и зад — по x и y
                    boolean side = f[15] != 0, flat = f[16] != 0;
                    q[i * 5 + 3] = (side ? z : x) / CUT_TILE;
                    q[i * 5 + 4] = (side || !flat ? y : z) / CUT_TILE;
                }
            }
            q[20] = f[18];
            q[21] = f[15];
            q[22] = f[16];
            q[23] = f[17];
            return q;
        }
    }

    /**
     * Сердце внутри скелета: коробки с текстурой (желудочки, верхушка, предсердия), одним списком. Растёт с долей
     * сосудов (scale); когда сосуды выращены — бьётся: ph = (t·1,2) mod 1, удар = e^(−9ph) + 0,6·e^(−14|ph−0,22|).
     */
    private static void heart(TileReplicator te, float scale, boolean beating) {
        drawn(beating ? "heart beating" : "heart growing");
        if (beating) {
            float t = (te.getWorld().getTotalWorldTime() + Minecraft.getMinecraft().getRenderPartialTicks()) / 20F;
            float ph = (t * 1.2F) % 1;
            float beat = (float) (Math.exp(-ph * 9) + 0.6 * Math.exp(-Math.abs(ph - 0.22F) * 14));
            scale *= 1 + 0.14F * beat;
        }
        loadInner();
        GlStateManager.pushMatrix();
        GlStateManager.translate(heartX, heartY, heartZ);
        GlStateManager.rotate((float) Math.toDegrees(heartTilt), 0, 0, 1);
        GlStateManager.scale(scale, scale, scale);
        organ(1, HEART, heartBoxes, HEART_TW, HEART_TH);
        GlStateManager.popMatrix();
    }

    private static void bind(ResourceLocation texture) {
        Minecraft.getMinecraft().getTextureManager().bindTexture(texture);
    }

    /** Свет в камере: как у блоков машины (берётся ярче из двух), не темнее 8 по свету блоков — UU слегка светится. */
    static int light(TileReplicator te) {
        BlockPos pos = te.getPos();
        int a = te.getWorld().getCombinedLight(pos, 0), b = te.getWorld().getCombinedLight(pos.up(), 0);
        int block = Math.max(8 << 4, Math.max(a & 0xFFFF, b & 0xFFFF));
        int sky = Math.max(a >>> 16, b >>> 16);
        return sky << 16 | block;
    }

    /**
     * Цвет среза растущего слоя — как у линии печати в окне: рост бирюзовый, откат — перелив красный ↔ фиолетовый
     * (Shimmer, Антон 14.11), перегрузка красная, ожидание (UU, энергия) жёлтое, пауза серая.
     */
    private static int cutColor(TileReplicator te) {
        if (te.getLookRollback()) {
            return Shimmer.color(te.getWorld());
        }
        switch (te.getLookLight()) {
            case ROLLBACK:
                return Shimmer.color(te.getWorld());
            case GROW:
                return 0x5CC8C8;
            case ALERT:
                return 0xFF0000; // перегрузка — чистый красный (Антон 14.11)
            case WAIT:
                return 0xFFD84A;
            default: // пауза
                return 0x969696;
        }
    }

    /**
     * Светящийся срез слоя на высоте clip: поле с текстурой, затем кромка без текстуры, на полной яркости.
     * slump — срез обмякшего погибшего клона (в его позе).
     */
    private static void cut(int layer, float clip, boolean slim, CloneSkins.Skin skin, int rgb, boolean slump) {
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240, 240);
        layerMode(layer, -ALL, clip, slim, skin, lighten(rgb, 0.25F), slump, CAP);
        GlStateManager.disableTexture2D();
        layerMode(layer, -ALL, clip, slim, skin, lighten(rgb, 0.45F), slump, CAP_RIM);
        GlStateManager.enableTexture2D();
    }

    /** Цвет, подмешанный к белому на долю k (срез светлее, чем линия печати: он на тёмной UU). */
    private static float[] lighten(int rgb, float k) {
        float[] c = new float[3];
        for (int i = 0; i < 3; i++) {
            float v = (rgb >> (16 - 8 * i) & 255) / 255F;
            c[i] = v + (1 - v) * k;
        }
        return c;
    }

    /** Слой 1..5 по частям тела; видна часть коробок с yLo <= y <= yHi (пиксели клона). */
    private static void layer(int layer, float yLo, float yHi, boolean slim,
                              CloneSkins.Skin skin, float[] tint, boolean slump) {
        layerMode(layer, yLo, yHi, slim, skin, tint, slump, FACES);
    }

    private static void layerMode(int layer, float yLo, float yHi, boolean slim,
                                  CloneSkins.Skin skin, float[] tint, boolean slump, int mode) {
        if (mode == CAP) {
            bind(CUT);
        } else if (mode == FACES) {
            bindLayer(layer, skin, slump);
        } // кромка — без текстуры
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        for (Part part : Part.values()) {
            GlStateManager.pushMatrix();
            if (slump) {
                slump(part);
            }
            buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL);
            boxes(new Box(buf, yLo, yHi, tint, mode), layer, part, slim);
            tess.draw();
            RenderDebug.drew();
            GlStateManager.popMatrix();
        }
    }

    /** Текстура слоя 1..5 (кожа погибшего — бледная). */
    private static void bindLayer(int layer, CloneSkins.Skin skin, boolean slump) {
        switch (layer) {
            case 1:
                bind(FreshSkeletonTexture.LOCATION);
                break;
            case 2:
                bind(NERVES);
                break;
            case 3:
                bind(VESSELS);
                break;
            case 4:
                bind(MUSCLE);
                break;
            default:
                // погибший (обмякший) — мертвецки бледный, вместо прежнего серо-зелёного (Антон 08.11)
                bind(slump ? PaleSkins.get(skin.texture) : skin.texture);
        }
    }

    /** Коробки слоя 1..5 одной части. */
    private static void boxes(Box b, int layer, Part part, boolean slim) {
        switch (layer) {
            case 1:
                skeleton(b, part);
                break;
            case 2:
                shell(b, part, NERVE_SHELL);
                break;
            case 3:
                shell(b, part, VESSEL_SHELL); // поверх нервов той же оболочки
                break;
            case 4:
                muscle(b, part, slim);
                break;
            default:
                skin(b, part, slim);
        }
    }

    /**
     * Обмякшая поза погибшего клона (Антон 08.11): корпус чуть вперёд от таза, голова свешена на грудь,
     * руки висят отвесно и чуть врозь.
     */
    private static void slump(Part part) {
        if (part == Part.LEG_R || part == Part.LEG_L) {
            return;
        }
        pivot(0, 12, 0, 6, 1, 0, 0);
        if (part == Part.HEAD) {
            pivot(0, 24, 0, 20, 1, 0, 0);
        } else if (part == Part.ARM_R) {
            pivot(-5, 22, 0, -6, 1, 0, 0);
            pivot(-5, 22, 0, -4, 0, 0, 1);
        } else if (part == Part.ARM_L) {
            pivot(5, 22, 0, -6, 1, 0, 0);
            pivot(5, 22, 0, 4, 0, 0, 1);
        }
    }

    private static void pivot(float x, float y, float z, float angle, float ax, float ay, float az) {
        GlStateManager.translate(x, y, z);
        GlStateManager.rotate(angle, ax, ay, az);
        GlStateManager.translate(-x, -y, -z);
    }

    // --- коробки слоёв (как на листе v9: stage5b/gen5b2.py) ---

    /**
     * Ванильная модель скелета, развёртка 64x32; левые руки и ноги зеркальные, как в игре. Коробки — BONES; грани,
     * лежащие на гранях соседней коробки, не рисуются (верх туловища под низом черепа, внутренние бока рук на боках
     * туловища, верх ног под низом туловища): на одной плоскости они мерцали.
     */
    private static void skeleton(Box b, Part part) {
        b.tex(64, 64 / 2F);
        float[] k = BONES[part.ordinal()];
        float w = k[3] - k[0], h = k[4] - k[1], d = k[5] - k[2];
        switch (part) {
            case HEAD:
                b.box(k[0], k[1], k[2], w, h, d, 0, 0, 8, 8, 8, 0, false);
                break;
            case BODY:
                b.skip = Box.S_TOP;
                b.box(k[0], k[1], k[2], w, h, d, 16, 16, 8, 12, 4, 0, false);
                break;
            case ARM_R:
            case ARM_L: // внутренний бок: у зеркальной левой руки «+x» грань развёртки — тоже к туловищу
                b.skip = Box.S_EAST;
                b.box(k[0], k[1], k[2], w, h, d, 40, 16, 2, 12, 2, 0, part == Part.ARM_L);
                break;
            default:
                b.skip = Box.S_TOP;
                b.box(k[0], k[1], k[2], w, h, d, 0, 16, 2, 12, 2, 0, part == Part.LEG_L);
        }
        b.skip = 0;
    }

    /**
     * Оболочки нервов и сосудов: голова и туловище внутри мышц (7,5 и 7,5 x 12 x 3,5), руки и ноги 2,5 x 12 x 2,5;
     * своя развёртка 256x256, 4 текселя на пиксель (рисует tools/clone/gen_layers12.py).
     */
    private static void shell(Box b, Part part, float inflate) {
        b.tex(256, 256);
        switch (part) {
            case HEAD: // от 24,5: бока не на одной плоскости с боками туловища, низ — с верхом оболочек рук
                b.box(-3.75F, 24.5F, -3.75F, 7.5F, 7.25F, 7.5F, 0, 0, 7.5F * 4, 7.25F * 4, 7.5F * 4, inflate, false);
                break;
            case BODY: // 11,75..23,5: верх не на одной плоскости с низом мозга, низ — с низом оболочек рук
                b.box(-3.75F, 11.75F, -1.75F, 7.5F, 11.75F, 3.5F, 0, 68, 7.5F * 4, 11.75F * 4, 3.5F * 4, inflate, false);
                break;
            case ARM_R:
                b.box4(-6.25F, 12, -1.25F, 2.5F, 12, 2.5F, 104, 68, inflate);
                break;
            case ARM_L:
                b.box4(3.75F, 12, -1.25F, 2.5F, 12, 2.5F, 144, 68, inflate);
                break;
            case LEG_R:
                b.box4(-3.25F, 0, -1.25F, 2.5F, 12, 2.5F, 184, 68, inflate);
                break;
            default:
                b.box4(0.75F, 0, -1.25F, 2.5F, 12, 2.5F, 0, 136, inflate);
        }
    }

    /** Мышцы: коробки игрока, развёртка скина x4 (256x256). При тонком скине руки тоже тонкие (иначе вылезут из кожи). */
    private static void muscle(Box b, Part part, boolean slim) {
        b.tex(256, 256);
        switch (part) {
            case HEAD:
                b.box(-4, 24, -4, 8, 8, 8, 0, 0, 32, 32, 32, 0, false);
                break;
            case BODY:
                b.box(-4, 12, -2, 8, 12, 4, 64, 64, 32, 48, 16, 0, false);
                break;
            case ARM_R:
                b.box(slim ? -7 : -8, slim ? 11.5F : 12, -2, slim ? 3 : 4, 12, 4, 160, 64, 16, 48, 16, 0, false);
                break;
            case ARM_L:
                b.box(4, slim ? 11.5F : 12, -2, slim ? 3 : 4, 12, 4, 128, 192, 16, 48, 16, 0, false);
                break;
            case LEG_R:
                b.box(-4, 0, -2, 4, 12, 4, 0, 64, 16, 48, 16, 0, false);
                break;
            default:
                b.box(0, 0, -2, 4, 12, 4, 64, 192, 16, 48, 16, 0, false);
        }
    }

    /**
     * Кожа: скин 64x64 на коробках игрока (поверх мышц на SKIN_IN) и второй слой скина (шляпа, куртка, рукава,
     * штанины), как у игрока, стыки — без перекрытия (seam). Тонкие руки — 3 пикселя.
     */
    private static void skin(Box b, Part part, boolean slim) {
        b.tex(64, 64);
        float in = SKIN_IN;
        int aw = slim ? 3 : 4;
        float ax = slim ? -7 : -8, ay = slim ? 11.5F : 12;
        for (int k = 0; k < 2; k++) {
            float i = k == 0 ? in : in + (part == Part.HEAD ? 0.5F : 0.25F);
            b.seam = k == 1 && part == Part.HEAD ? null : seam(part, i); // шляпа ни с чем не на одной плоскости
            b.noCap = k == 0;
            switch (part) {
                case HEAD:
                    b.box(-4, 24, -4, 8, 8, 8, k == 0 ? 0 : 32, 0, 8, 8, 8, i, false);
                    break;
                case BODY:
                    b.box(-4, 12, -2, 8, 12, 4, 16, k == 0 ? 16 : 32, 8, 12, 4, i, false);
                    break;
                case ARM_R:
                    b.box(ax, ay, -2, aw, 12, 4, 40, k == 0 ? 16 : 32, aw, 12, 4, i, false);
                    break;
                case ARM_L:
                    b.box(4, ay, -2, aw, 12, 4, k == 0 ? 32 : 48, 48, aw, 12, 4, i, false);
                    break;
                case LEG_R:
                    b.box(-4, 0, -2, 4, 12, 4, 0, k == 0 ? 16 : 32, 4, 12, 4, i, false);
                    break;
                default:
                    b.box(0, 0, -2, 4, 12, 4, k == 0 ? 16 : 0, 48, 4, 12, 4, i, false);
            }
        }
        b.seam = null;
        b.noCap = false;
    }

    /**
     * Стыки раздутой кожи (Антон 22.11, мерцание): раздутые во все стороны соседние коробки заходили друг на друга, и их
     * перед, зад и бока на общей плоскости мерцали полосой вдоль стыка (рука у туловища, ноги между собой и под
     * туловищем, голова над ним). Со стороны стыка коробка доходит только до грани соседки — спиной к спине, без
     * перекрытия: внутренний бок руки — до бока туловища, ноги — до середины и до низа туловища, низ головы — до верха
     * туловища.
     */
    private static float[] seam(Part part, float i) {
        switch (part) {
            case HEAD:
                return new float[]{0, 2 * i, 0, 0, 0, 0};
            case ARM_R:
                return new float[]{0, 0, 0, -2 * i, 0, 0};
            case ARM_L:
                return new float[]{2 * i, 0, 0, 0, 0, 0};
            case LEG_R:
                return new float[]{0, 0, 0, -i, -2 * i, 0};
            case LEG_L:
                return new float[]{i, 0, 0, 0, -2 * i, 0};
            default:
                return null;
        }
    }


    // --- 5н: для распада вокселями (CloneDissolve) ---

    /** Грань кожи: углы a, b, d (пиксели клона) с развёрткой (доли картинки), нормаль, размер картинки. */
    interface FaceOut {
        void face(float ax, float ay, float az, float au, float av, float bx, float by, float bz, float bu, float bv,
                  float dx, float dy, float dz, float du, float dv, float nx, float ny, float nz, float texW, float texH);
    }

    /** Все грани кожи части part (порядок Part: голова, туловище, руки, ноги; оба слоя скина) — без отрисовки. */
    static void skinFaces(int part, boolean slim, FaceOut out) {
        Box b = new Box(null, -ALL, ALL, NO_TINT, FACES);
        b.sink = (ax, ay, az, au, av, bx, by, bz, bu, bv, dx, dy, dz, du, dv, nx, ny, nz, shade, texW, texH)
                -> out.face(ax, ay, az, au, av, bx, by, bz, bu, bv, dx, dy, dz, du, dv, nx, ny, nz, texW, texH);
        skin(b, Part.values()[part], slim);
    }

    /** Поза погибшего для части part (в текущую матрицу). */
    static void slumpPart(int part) {
        slump(Part.values()[part]);
    }

    /**
     * Коробка с развёрткой как у ModelBox Minecraft: полоса граней «−x, перед, +x, зад» под верхом и низом.
     * Видна часть по высоте yLo..yHi; у срезанной коробки нет верха (или низа), боковые грани укорочены вместе с картинкой.
     * Затенение граней — как у блоков (верх 1, перед и зад 0,8, бока 0,6, низ 0,5).
     */
    private static final class Box {
        private final BufferBuilder buf;
        private final float yLo, yHi;
        private final float[] tint;
        private final int mode;
        private float texW, texH;
        /** Вместо буфера — разложить грани на кусочки волны (RevealMesh). */
        FaceSink sink;
        /** Не рисовать грани (закрыты соседней коробкой): маска S_* — перед, зад, −x, +x, верх, низ. */
        int skip;
        static final int S_SOUTH = 1, S_NORTH = 2, S_WEST = 4, S_EAST = 8, S_TOP = 16, S_BOTTOM = 32;
        /** Поправка к краям раздутой коробки (x0, y0, z0, x1, y1, z1) — стык кожи с соседней частью (skin); null — нет. */
        float[] seam;
        /** Без крышки среза: у кожи её рисует только второй слой, он охватывает первый (иначе две крышки почти вровень). */
        boolean noCap;
        /** Сколько граней записано в буфер (журнал отрисовки). */
        int count;

        /** Имя грани в clone_*_boxes.json → бит маски skip (south — перед +z, north — зад, west — −x, east — +x). */
        static int face(String name) {
            switch (name) {
                case "south": return S_SOUTH;
                case "north": return S_NORTH;
                case "west": return S_WEST;
                case "east": return S_EAST;
                case "top": return S_TOP;
                case "bottom": return S_BOTTOM;
                default: return 0;
            }
        }

        Box(BufferBuilder buf, float yLo, float yHi, float[] tint, int mode) {
            this.buf = buf;
            this.yLo = yLo;
            this.yHi = yHi;
            this.tint = tint;
            this.mode = mode;
        }

        void tex(float w, float h) {
            texW = w;
            texH = h;
        }

        /** Оболочка: размеры в пикселях, развёртка в текселях по 4 на пиксель. */
        void box4(float x, float y, float z, float w, float h, float d, float u, float v, float inflate) {
            box(x, y, z, w, h, d, u, v, w * 4, h * 4, d * 4, inflate, false);
        }

        /**
         * x, y, z, w, h, d — коробка в пикселях клона; u, v — угол развёртки, tw, th, td — размеры коробки в развёртке
         * (в пикселях картинки); inflate — раздуть во все стороны (картинка та же); mirror — зеркально по x, как в игре.
         */
        void box(float x, float y, float z, float w, float h, float d, float u, float v, float tw, float th, float td,
                 float inflate, boolean mirror) {
            float x0 = x - inflate, y0 = y - inflate, z0 = z - inflate;
            float x1 = x + w + inflate, y1 = y + h + inflate, z1 = z + d + inflate;
            if (seam != null) {
                x0 += seam[0];
                y0 += seam[1];
                z0 += seam[2];
                x1 += seam[3];
                y1 += seam[4];
                z1 += seam[5];
            }
            float lo = Math.max(y0, yLo), hi = Math.min(y1, yHi);
            if (hi <= lo) {
                return;
            }
            if (mode != FACES) {
                if (yHi < y1) { // срез только у коробок, через которые проходит линия роста
                    if (!noCap) {
                        cap(x0, z0, x1, z1, hi + inflate * 0.02F);
                    }
                }
                return;
            }
            float vt = (v + td + (y1 - hi) / (y1 - y0) * th) / texH, vb = (v + td + (y1 - lo) / (y1 - y0) * th) / texH;
            float xa = mirror ? x1 : x0, xb = mirror ? x0 : x1; // где у «перед» левый край картинки и правый
            float nxSide = mirror ? 1 : -1; // «−x» грань развёртки у зеркальной коробки — справа
            // перед (+z)
            // skip: «−x» грань развёртки — west, «+x» — east (у зеркальной коробки west — справа, x1)
            float u0 = (u + td) / texW, u1 = (u + td + tw) / texW;
            if ((skip & S_SOUTH) == 0) {
                quad(xa, lo, z1, u0, vb, xb, lo, z1, u1, vb, xb, hi, z1, u1, vt, xa, hi, z1, u0, vt, 0, 0, 1, 0.8F);
            }
            // зад (−z)
            u0 = (u + td * 2 + tw) / texW;
            u1 = (u + td * 2 + tw * 2) / texW;
            if ((skip & S_NORTH) == 0) {
                quad(xb, lo, z0, u0, vb, xa, lo, z0, u1, vb, xa, hi, z0, u1, vt, xb, hi, z0, u0, vt, 0, 0, -1, 0.8F);
            }
            // «−x» грань развёртки: от зада к переду
            u0 = u / texW;
            u1 = (u + td) / texW;
            if ((skip & S_WEST) == 0) {
                quad(xa, lo, z0, u0, vb, xa, lo, z1, u1, vb, xa, hi, z1, u1, vt, xa, hi, z0, u0, vt, nxSide, 0, 0, 0.6F);
            }
            // «+x» грань развёртки: от переда к заду
            u0 = (u + td + tw) / texW;
            u1 = (u + td * 2 + tw) / texW;
            if ((skip & S_EAST) == 0) {
                quad(xb, lo, z1, u0, vb, xb, lo, z0, u1, vb, xb, hi, z0, u1, vt, xb, hi, z1, u0, vt, -nxSide, 0, 0, 0.6F);
            }
            float ua = (u + td) / texW, ub = (u + td + tw) / texW;
            float va = v / texH, vz = (v + td) / texH;
            if (yHi >= y1 && (skip & S_TOP) == 0) { // верх: u по x, v от зада к переду
                quad(xa, y1, z0, ua, va, xa, y1, z1, ua, vz, xb, y1, z1, ub, vz, xb, y1, z0, ub, va, 0, 1, 0, 1F);
            }
            if (yLo <= y0 && (skip & S_BOTTOM) == 0) { // низ
                float uc = (u + td + tw) / texW, ud = (u + td + tw * 2) / texW;
                quad(xa, y0, z0, uc, va, xa, y0, z1, uc, vz, xb, y0, z1, ud, vz, xb, y0, z0, ud, va, 0, -1, 0, 0.5F);
            }
        }

        /** Крышка среза на высоте y: поле внутри кромки (текстура по координатам клона) или сама кромка — 4 полосы. */
        private void cap(float x0, float z0, float x1, float z1, float y) {
            float r = Math.min(RIM, Math.min(x1 - x0, z1 - z0) / 4);
            float ix0 = x0 + r, ix1 = x1 - r, iz0 = z0 + r, iz1 = z1 - r;
            if (mode == CAP) {
                flat(ix0, iz0, ix1, iz1, y, true);
            } else {
                flat(x0, z0, x1, iz0, y, false);
                flat(x0, iz1, x1, z1, y, false);
                flat(x0, iz0, ix0, iz1, y, false);
                flat(ix1, iz0, x1, iz1, y, false);
            }
        }

        private void flat(float x0, float z0, float x1, float z1, float y, boolean tex) {
            float u0 = tex ? x0 / CUT_TILE : 0, u1 = tex ? x1 / CUT_TILE : 0;
            float v0 = tex ? z0 / CUT_TILE : 0, v1 = tex ? z1 / CUT_TILE : 0;
            quad(x0, y, z0, u0, v0, x0, y, z1, u0, v1, x1, y, z1, u1, v1, x1, y, z0, u1, v0, 0, 1, 0, 1F);
        }

        private void quad(float x0, float y0, float z0, float u0, float v0, float x1, float y1, float z1, float u1, float v1,
                          float x2, float y2, float z2, float u2, float v2, float x3, float y3, float z3, float u3, float v3,
                          float nx, float ny, float nz, float shade) {
            if (sink != null) {
                sink.face(x0, y0, z0, u0, v0, x1, y1, z1, u1, v1, x3, y3, z3, u3, v3, nx, ny, nz, shade, texW, texH);
                return;
            }
            count++;
            float r = tint[0] * shade, g = tint[1] * shade, b = tint[2] * shade;
            buf.pos(x0, y0, z0).tex(u0, v0).color(r, g, b, 1F).normal(nx, ny, nz).endVertex();
            buf.pos(x1, y1, z1).tex(u1, v1).color(r, g, b, 1F).normal(nx, ny, nz).endVertex();
            buf.pos(x2, y2, z2).tex(u2, v2).color(r, g, b, 1F).normal(nx, ny, nz).endVertex();
            buf.pos(x3, y3, z3).tex(u3, v3).color(r, g, b, 1F).normal(nx, ny, nz).endVertex();
        }
    }
}
