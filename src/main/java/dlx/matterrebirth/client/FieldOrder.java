package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import java.nio.FloatBuffer;

/**
 * 5н-7, порядок слоёв. Правило Антона (14.12): искажение гнёт только то, что за ним; всё, что перед ним, остаётся на
 * месте — без исключений. Готовый кадр этого не даёт: стекло камеры, вода, цветное стекло глубину не пишут, и линза в
 * конце кадра сдвигала их вместе с картинкой. Поэтому линза стоит на своём месте в порядке слоёв — в конце
 * НЕПРОЗРАЧНОЙ части кадра, до всего полупрозрачного:
 *
 *   непрозрачный мир, сущности, TESR прохода 0 (клон, пыль)
 *   → запросы видимости машин (MachineCull), ячейки и свечение линз излучателей (EmitterLens)
 *   → свечения внутри поля (пыль, оболочка, лучи за оболочкой) → ЛИНЗА → части лучей перед оболочкой
 *   → рамка выделения, частицы, дождь, стекло, вода, TESR прохода 1, рука
 *
 * Всё, что рисуется после, линза не видит и согнуть не может; непрозрачное перед полем закрывает проверка глубины в
 * самой линзе. Плата: полупрозрачное ЗА полем (вода, цветное стекло позади машины) не преломляется.
 *
 * Точка в кадре (миксины mixin.early.FieldOrder*): без шейдерпака — сразу после сущностей прохода 0
 * (EntityRenderer.renderWorldPass); с шейдерпаком — начало блочных сущностей прохода 1: непрозрачная часть готова только
 * после проходов deferred пака, а Actinium рисует проход 1 до воды и стекла (ClaudeDevEnv notes/actinium-refraction.md,
 * раздел про 0.2.0). С шейдерпаком до этой точки уже нарисованы рамка выделения и граница мира — они остаются открытым
 * местом. Точка не сработала (нет миксина, чужой порядок кадра) — всё идёт по-старому: свечения в проходе 1, линза в
 * конце кадра.
 */
@SideOnly(Side.CLIENT)
@Mod.EventBusSubscriber(modid = MatterRebirth.MOD_ID, value = Side.CLIENT)
public final class FieldOrder {

    private FieldOrder() {
    }

    /** Точки кадра: после сущностей прохода 0; начало блочных сущностей прохода 1. */
    public static final int ENTITIES_END = 0, TESR1_START = 1;
    private static final String[] NAMES = {"after the entities of pass 0", "at the start of the block entities of pass 1"};

    private static final class Job {
        TileReplicator te;
        final FloatBuffer mv = BufferUtils.createFloatBuffer(16);
        float partial;
        boolean far, done;
    }

    /**
     * Машины кадра; массив растёт, предела нет. Был предел (8, потом 64): машины сверх него рисовали свечения в проходе 1, а
     * линзу в конце кадра — путь, который с шейдерпаком нигде больше не работает (70 машин в /mrtest load, прогон 72).
     */
    private static Job[] JOBS = new Job[64];
    private static int n;
    private static long frame;
    private static boolean staged, failed;
    /** Для журнала теста: где сработала точка в последнем кадре с машиной (−1 — не сработала), сколько кадров и машин. */
    static int dbgWhere = -1, dbgFrames, dbgJobs;
    static long dbgNs;

    static void dbgReset() {
        dbgWhere = -1;
        dbgFrames = dbgJobs = 0;
        dbgNs = 0;
    }

    static String dbgLine() {
        return dbgFrames == 0 ? "the lens point in the frame did NOT fire (glows in pass 1, lens at the end of the frame)"
                : String.format(java.util.Locale.ROOT, "lens point %s in %d frames, %.3f ms per frame with glows and lens", NAMES[dbgWhere], dbgFrames, dbgNs / 1e6 / dbgFrames);
    }

    @SubscribeEvent
    public static void onRenderTick(TickEvent.RenderTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            frame++;
            CloneRenderer.slimClear();
            clear();
        }
    }

    private static void clear() {
        for (int i = 0; i < n; i++) {
            JOBS[i].te = null;
        }
        n = 0;
        staged = false;
    }

    /**
     * 5н-Т (прогон 53, замер «gl cost»): с шейдерпаком дороже всего не вызовы отрисовки, а смена состояния между ними —
     * включить и выключить сложение цветов вокруг одного вызова стоит ~21 мкс, текстуру — ~12 мкс (Actinium заново
     * подбирает программу пака), и так у каждой машины по нескольку раз. Свечения всех машин в точке линзы идут подряд,
     * поэтому на время захода 0 общее состояние (смешивание включено, текстура и освещение выключены) ставится один раз:
     * отрисовщики свечений включают своё как раньше (повторное включение ничего не меняет), а возврат делают через
     * glowOff / textureOn / lightingOn — они молчат, пока состояние держит точка линзы. Порядок вызовов отрисовки и всё
     * остальное состояние (функция смешивания, запись глубины, проверка прозрачности, цвет) — как было.
     */
    private static boolean kept, keptFunc;

    /**
     * Свечение сложением: включить смешивание. Функция ставится ДО включения, а в glowOff возвращается ПОСЛЕ выключения.
     * Разбор Actinium (17.12): в фазах сущностей и блок-сущностей он подбирает программу пака заново, как только состояние
     * становится «прозрачным» — смешивание включено и функция (SRC_ALPHA, ONE_MINUS_SRC_ALPHA), обычная у игры, — или
     * перестаёт им быть; у пака для этого своя программа и свой кадровый буфер. Прежний порядок (включить, потом поставить
     * сложение; вернуть обычную функцию, потом выключить) дважды на миг давал такое состояние без единой отрисовки — 4 смены
     * программы на свечение (~21 мкс, замер «gl cost»). Состояние в момент каждой отрисовки и после свечения — то же.
     */
    static void glowOn(GlStateManager.SourceFactor src, GlStateManager.DestFactor dst) {
        GlStateManager.blendFunc(src, dst);
        GlStateManager.enableBlend();
    }

    /**
     * Конец свечения: выключить смешивание и вернуть обычную функцию. Пока состояние держит точка линзы — ничего:
     * смешивание остаётся включённым с функцией сложения (следующее свечение ставит свою), обычную вернёт keepEnd.
     */
    static void glowOff() {
        if (kept) {
            keptFunc = true;
            return;
        }
        GlStateManager.disableBlend();
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
    }

    private static void keepBegin() {
        GlStateManager.disableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.enableBlend();
        kept = true;
    }

    private static void keepEnd() {
        if (!kept) {
            return;
        }
        kept = false;
        GlStateManager.disableBlend();
        if (keptFunc) { // свечения оставили функцию сложения: обычная — уже при выключенном смешивании
            keptFunc = false;
            GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        }
        GlStateManager.enableLighting();
        GlStateManager.enableTexture2D();
    }

    /** Возврат состояния после свечения: включить текстуру и освещение — если их не держит точка линзы. */
    static void textureOn() {
        if (!kept) {
            GlStateManager.enableTexture2D();
        }
    }

    static void lightingOn() {
        if (!kept) {
            GlStateManager.enableLighting();
        }
    }

    /** Номер кадра (растёт перед каждым кадром). */
    static long frame() {
        return frame;
    }

    /** Машина в кадре (TESR прохода 0, не карта теней); матрица вида стоит на её модели (px). */
    static void note(TileReplicator te, float partial, boolean far) {
        if (staged) {
            clear(); // мир в этом кадре рисуют ещё раз (чужая камера) — записи первого раза уже отработаны
        }
        if (failed) {
            return;
        }
        for (int i = 0; i < n; i++) {
            if (JOBS[i].te == te) {
                return; // тот же кадр, та же машина ещё раз (трещины при ломании блока)
            }
        }
        if (n == JOBS.length) {
            JOBS = java.util.Arrays.copyOf(JOBS, n * 2);
        }
        Job j = JOBS[n];
        if (j == null) {
            JOBS[n] = j = new Job();
        }
        j.te = te;
        j.partial = partial;
        j.far = far;
        j.done = false;
        j.mv.clear();
        GlStateManager.getFloat(GL11.GL_MODELVIEW_MATRIX, j.mv);
        j.mv.rewind();
        n++;
    }

    /** Свечения внутри поля этой машины в этом кадре уже нарисованы (точка линзы сработала). */
    static boolean done(TileReplicator te) {
        for (int i = 0; i < n; i++) {
            if (JOBS[i].te == te) {
                return JOBS[i].done;
            }
        }
        return false;
    }

    /** Точка кадра at пройдена (зовут миксины). Первая подходящая за кадр рисует свечения внутри полей и линзу. */
    public static void stage(int at) {
        // машин с записью нет, но есть ждущие запроса видимости (все в кадре закрыты блоками) — точка нужна и им
        if (staged || failed || n == 0 && !MachineCull.waiting()) {
            return;
        }
        // с шейдерпаком непрозрачная часть кадра готова только после его проходов deferred — это начало прохода 1
        if (at == ENTITIES_END && RenderReplicator.shaderPackInUse() || RenderReplicator.shadowPassNow()) {
            return;
        }
        staged = true;
        long t0 = System.nanoTime();
        // свечения написаны под TESR и выходят с выключенным смешиванием и включённой записью глубины. В начале прохода 1
        // Actinium уже включил смешивание для всех блочных сущностей — вернуть как было, иначе чужие TESR, которые сами
        // его не включают, нарисовались бы непрозрачными
        boolean wasBlend = GL11.glIsEnabled(GL11.GL_BLEND), wasMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        try {
            float partial = 0;
            boolean jobs = n > 0; // false — точка сработала только ради запросов видимости (все машины кадра закрыты блоками)
            if (jobs && (FieldGpu.on() || HoldField.batchReady())) {
                // 5н-Т: планы полей всех машин кадра, затем видеокарта считает спокойные поля одной пачкой — программа
                // шейдерпака снимается и возвращается один раз за кадр, а не на каждую машину; поля с кромкой — тоже
                // одной пачкой, на потоках процессора (HoldField.batch)
                for (int i = 0; i < n; i++) {
                    Job j = JOBS[i];
                    if (j.te == null || j.te.isInvalid() || j.te.getWorld() == null) {
                        continue;
                    }
                    GlStateManager.pushMatrix();
                    try {
                        GlStateManager.loadIdentity();
                        j.mv.rewind();
                        GlStateManager.multMatrix(j.mv);
                        RenderReplicator.inFieldPlan(j.te, j.partial, j.far);
                    } finally {
                        GlStateManager.popMatrix();
                    }
                }
                long tg = System.nanoTime();
                if (FieldGpu.on()) {
                    FieldGpu.flush();
                }
                HoldField.batch(); // поля с кромкой всех машин кадра — одной раздачей потокам, до отрисовки
                RenderReplicator.PART[RenderReplicator.P_FIELD] += System.nanoTime() - tg;
            }
            // линзы излучателей: ячейки всех машин кадра в свою текстуру и их свечение — до свечений внутри поля (поле
            // гнёт и его); здесь же запросы видимости машин. Свой сбой гасит только линзы или запросы, не точку линзы
            EmitterLens.begin(n > 0 ? JOBS[0].partial : 0);
            for (int i = 0; i < n; i++) {
                Job j = JOBS[i];
                if (j.te != null && !j.te.isInvalid() && j.te.getWorld() != null) {
                    EmitterLens.add(j.te, j.mv, j.far, j.partial);
                }
            }
            EmitterLens.flush();
            for (int phase = 0; jobs && phase < 2; phase++) {
                if (phase == 0) {
                    keepBegin(); // заход 1 — только части лучей перед полем у машин с линзой (не больше четырёх): там как было
                }
                try {
                    for (int i = 0; i < n; i++) {
                        Job j = JOBS[i];
                        if (j.te == null || j.te.isInvalid() || j.te.getWorld() == null) {
                            continue;
                        }
                        j.done = true;
                        partial = j.partial;
                        GlStateManager.pushMatrix();
                        try {
                            GlStateManager.loadIdentity();
                            j.mv.rewind();
                            GlStateManager.multMatrix(j.mv);
                            RenderReplicator.inField(j.te, j.partial, j.far, phase);
                        } finally {
                            GlStateManager.popMatrix();
                        }
                    }
                } finally {
                    keepEnd(); // линза и всё дальше ждут обычного состояния
                }
                if (phase == 0) {
                    FieldLens.flush(partial, true);
                }
            }
            if (jobs) {
                dbgWhere = at;
                dbgFrames++;
                dbgJobs += n;
            }
        } catch (Throwable t) {
            failed = true;
            RenderDebug.always(null, "field order: the lens point in the frame is off until the game restarts (glows in pass 1, lens at the end of the frame): " + t);
        }
        if (wasBlend) {
            GlStateManager.enableBlend();
        } else {
            GlStateManager.disableBlend();
        }
        GlStateManager.depthMask(wasMask);
        dbgNs += System.nanoTime() - t0;
    }
}
