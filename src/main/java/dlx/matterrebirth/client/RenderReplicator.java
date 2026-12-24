package dlx.matterrebirth.client;

import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.init.MRContent;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.tileentity.TileEntitySpecialRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.MinecraftForgeClient;
import org.lwjgl.opengl.GL11;

/**
 * Отрисовщик репликатора (этап 5а): живые огни экранчика основания и ореол колец пола и потолка.
 * Излучатели пола и потолка — линзы (EmitterLens, 18.12): фиолетового «заряда» UU на них больше нет.
 * Отрисовщик машины рисует до полупрозрачного слоя, поэтому стекло ложится поверх клона и пыли.
 * Всё рисуется в координатах модели (1/16 блока), повёрнутых как машина: лицо — на север модели (z = 0).
 * Экранчик всегда работает (Антон 08.11): лампочка UU — есть UU в баке, лампочка EU — есть энергия,
 * пять делений — выращенные стадии, полоса — здоровье готового клона.
 * Ореол — мягкое цветное свечение вокруг колец (свет блока в 1.12 бесцветный), выключается настройкой ringGlow.
 * Клон в камере (этап 5б) рисует CloneRenderer — первым.
 */
public class RenderReplicator extends TileEntitySpecialRenderer<TileReplicator> {

    private static final int LED_UU = 0xC05CD8, LED_EU = 0xE8C83A, HEALTH = 0xD83A30;
    /** Выращенные стадии — зелёные, как текст готовой стадии в окне (Антон 08.11). */
    private static final int SEGMENT_DONE = 0x5ADC6E;
    /**
     * Планки якоря по бокам экранчика (5г, рисунок Антона 09.11): столбцы 7 и 24 лица, строки 3..6. Якорь стоит
     * и есть энергия — ярко; без энергии — тускло (40 % пути от гнезда планки к цвету, вариант А 13.11); якоря нет — ничего не рисуется,
     * видны гнёзда планок на самой текстуре лица, как у погасших ламп (Антон 13.11).
     */
    private static final int ANCHOR_BAR = 0x7030A0, ANCHOR_SLOT = 0x3E4C4D;
    /** Пульсация лампочек и текущей стадии, тиков на период: медленно — идёт процесс, быстро — тревога (Антон 08.11). */
    private static final float PULSE_SLOW = 40, PULSE_FAST = 12;

    /**
     * Цвет деления текущей стадии — тот же, что у значка стадии и линии печати в окне (одна палитра, Антон 13.11):
     * рост бирюзовый, ожидание жёлтое, тревога красная, откат — перелив красный ↔ фиолетовый (shimmer), пауза серая.
     */
    private static int segmentColor(BlockReplicator.Light light, boolean rollback, int shimmer) {
        if (rollback) {
            return shimmer;
        }
        switch (light) {
            case ROLLBACK:
                return shimmer;
            case GROW:
                return 0x5CC8C8;
            case WAIT:
                return 0xFFD84A;
            case ALERT:
                return 0xFF0000; // тревога — чистый красный (Антон 14.11)
            default: // пауза (кольца при ней белые — это подсветка, не цвет состояния)
                return 0x969696;
        }
    }

    /**
     * Цвета ореола по BlockReplicator.Light (OFF не рисуется) — те же, что у колец и в окне (одна палитра, Антон 14.11):
     * рост бирюзовый, ожидание жёлтое, тревога красная, клон здоров зелёный (как «Готов»), откат и распад — перелив
     * красный ↔ фиолетовый (shimmer, вместе с кольцами); пауза и пустая машина — белый.
     */
    static int glowColor(BlockReplicator.Light light, int shimmer) {
        switch (light) {
            case GROW:
                return 0x5CC8C8;
            case WAIT:
                return 0xFFD84A;
            case ALERT:
                return 0xFF0000; // тревога — чистый красный (Антон 14.11)
            case OK:
                return 0x5ADC6E;
            case ROLLBACK:
                return shimmer;
            default: // IDLE
                return 0xF4F8FA;
        }
    }

    /** IrisApi.isRenderingShadowPass (Actinium, Iris) через отражение; без шейдерного мода — null. */
    private static java.lang.reflect.Method shadowMethod;
    private static Object irisApi;
    private static boolean irisChecked;

    /** IrisApi.isShaderPackInUse; без шейдерного мода — null. */
    private static java.lang.reflect.Method packMethod;

    private static void checkIris() {
        if (!irisChecked) {
            irisChecked = true;
            try {
                Class<?> c = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
                irisApi = c.getMethod("getInstance").invoke(null);
                shadowMethod = c.getMethod("isRenderingShadowPass");
                packMethod = c.getMethod("isShaderPackInUse");
            } catch (Throwable t) {
                shadowMethod = null;
                packMethod = null;
            }
        }
    }

    /**
     * Включён ли пакет шейдеров (Iris, Actinium). Тогда грани модели блока шейдер затеняет сам (ванильное затенение
     * по сторонам света выключено), и отрисовщик своих граней корпуса тоже не затеняет (5и, видео Антона 29.11).
     */
    static boolean shaderPackInUse() {
        checkIris();
        if (packMethod == null) {
            return false;
        }
        try {
            return (Boolean) packMethod.invoke(irisApi);
        } catch (Throwable t) {
            packMethod = null;
            return false;
        }
    }

    /**
     * Выключатель шейдеров Actinium / Iris (IrisApi.getConfig().setShadersEnabledAndApply) — для /mrtest (Антон 12.12:
     * «чтобы сразу проверить, как поле будет себя вести с шейдером и без него»). Вызывать из тика клиента, не из
     * отрисовки: конвейер шейдеров пересоздаётся, чанки пересобираются. false — шейдерного мода нет или вызов не удался.
     */
    static boolean setShaders(boolean on) {
        checkIris();
        if (irisApi == null) {
            return false;
        }
        try {
            Object cfg = Class.forName("net.irisshaders.iris.api.v0.IrisApi").getMethod("getConfig").invoke(irisApi);
            Class.forName("net.irisshaders.iris.api.v0.IrisApiConfig").getMethod("setShadersEnabledAndApply", boolean.class).invoke(cfg, on);
            return true;
        } catch (Throwable t) {
            RenderDebug.always(null, "shader toggle failed: " + t);
            return false;
        }
    }

    /** Идёт ли проход теней шейдера (Iris, Actinium); без шейдерного мода или без пакета шейдеров — нет. */
    private static boolean shadowPass() {
        checkIris();
        if (shadowMethod == null) {
            return false;
        }
        try {
            return (Boolean) shadowMethod.invoke(irisApi);
        } catch (Throwable t) {
            shadowMethod = null;
            return false;
        }
    }

    /** Идёт ли проход карты теней шейдерпака (для FieldOrder). */
    static boolean shadowPassNow() {
        return shadowPass();
    }

    /**
     * 5н-Т: план объёмного поля машины на кадр до отрисовки (HoldField.plan) — FieldOrder зовёт для всех машин кадра
     * перед свечениями, чтобы видеокарта посчитала спокойные поля одной пачкой (FieldGpu). Условия те же, что у
     * HoldField.render в inField.
     */
    static void inFieldPlan(TileReplicator te, float partialTicks, boolean far) {
        if (!MRConfig.PERFORMANCE.hologram || !MRConfig.PERFORMANCE.fieldVolume) {
            return;
        }
        boolean tm = dbgTiming || RenderDebug.on();
        long q0 = tm ? System.nanoTime() : 0;
        BlockReplicator.Light light = te.deployClosedLook(te.getDeployTime(partialTicks)) ? BlockReplicator.Light.OFF : te.getLookLight();
        HoldField.plan(te, partialTicks, light, glowColor(light, Shimmer.color(te.getWorld())), far);
        if (tm) {
            PART[P_FIELD] += System.nanoTime() - q0;
        }
    }

    /**
     * 5н-7, порядок слоёв (правило Антона 14.12: искажение гнёт только то, что за ним). Всё, что светится сложением без
     * записи глубины ВНУТРИ камеры: пыль, оболочка поля, лучи проекторов. Матрицы стоят на модели машины (px).
     * phase 0 — до линзы: всё, что за ближней стороной оболочки поля (гнётся вместе с телом); HoldField.render здесь же
     * отдаёт линзе запись. phase 1 — после линзы: части лучей перед оболочкой (линза их уже не тронет).
     * Вызывает FieldOrder в начале полупрозрачной части кадра; если та точка не сработала — проход 1, оба захода подряд.
     * В основном проходе этому не место: шейдерпак клал облака поверх такого света там, где за ним небо (видео Антона 13.12).
     */
    static void inField(TileReplicator te, float partialTicks, boolean far, int phase) {
        if (phase == 1) {
            if (HoldField.lensSplit(te)) {
                LaserProjectors.renderBeams(te, partialTicks, LaserProjectors.BEAMS_FRONT);
            }
            return;
        }
        BlockReplicator.Light light = te.deployClosedLook(te.getDeployTime(partialTicks)) ? BlockReplicator.Light.OFF : te.getLookLight();
        // свечение пыли — до линзы целиком: оно тех же размеров, что сама пылинка, а та пишет глубину. Пылинку перед
        // полем линза не трогает (проверка глубины), значит, и свечение на ней; пылинка за полем гнётся вместе со своим
        boolean tm = dbgTiming || RenderDebug.on();
        long q0 = tm ? System.nanoTime() : 0;
        if (tm) {
            cnt(-1);
        }
        CloneDissolve.renderDustGlow(te);
        long q1 = tm ? System.nanoTime() : 0;
        if (tm) {
            cnt(P_GLOW);
        }
        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240F, 240F);
        GlStateManager.disableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableCull();
        if (MRConfig.PERFORMANCE.hologram) {
            int ringRgb = glowColor(light, Shimmer.color(te.getWorld()));
            if (MRConfig.PERFORMANCE.fieldVolume) {
                if (MRConfig.PERFORMANCE.fieldLens && !far) {
                    FieldLens.warm(); // 5н-7: программу преломления собрать заранее, не на первом кадре кромки
                }
                HoldField.render(te, partialTicks, light, ringRgb, far); // 5н-5: поле удержания — оболочка
            } else {
                BirthEffects.hologram(te, partialTicks, light, ringRgb, far); // вид «Голограмма»: контур и сетка
            }
        }
        GlStateManager.enableCull();
        FieldOrder.lightingOn();
        FieldOrder.textureOn();
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
        long q2 = tm ? System.nanoTime() : 0;
        if (tm) {
            cnt(P_FIELD);
        }
        LaserProjectors.renderBeams(te, partialTicks, HoldField.lensSplit(te) ? LaserProjectors.BEAMS_BEHIND : LaserProjectors.BEAMS_ALL);
        if (tm) {
            cnt(P_BEAMS);
            PART[P_GLOW] += q1 - q0;
            PART[P_FIELD] += q2 - q1;
            PART[P_BEAMS] += System.nanoTime() - q2;
        }
    }

    /**
     * 5н-11, замер пресетов качества (/mrtest quality): время отрисовщика машины за оба прохода, число кадров (заходов
     * основного прохода) и из них кадров с закрытой колбой Potato. Считается только при включённом журнале отладки.
     * Свечения внутри поля и линзу в точке кадра FieldOrder считает сам (FieldOrder.dbgNs).
     */
    static long dbgNs;
    static int dbgFrames, dbgPotatoFrames;
    /** Замер без журнала отладки (/mrtest load): время считать и при выключенном debugLog. */
    static boolean dbgTiming;
    /**
     * Замер по частям (/mrtest load, 5н-Т), нс с начала игры: клон с вокселями и частицами материи; пыль (шаг и плотные
     * частицы); проекторы; остальное основного прохода (развёртывание, экранчик, ореол колец, заряд излучателей);
     * проход 1; проход теней шейдерпака целиком; в точке линзы — свечение пыли, поле (или голограмма), лучи.
     */
    static final int P_CLONE = 0, P_DUST = 1, P_PROJ = 2, P_REST = 3, P_PASS1 = 4, P_SHADOW = 5, P_GLOW = 6, P_FIELD = 7, P_BEAMS = 8;
    /** Внутри остатка основного прохода: запись для точки линзы, экранчик, ореол колец с зарядом; внутри прохода теней: клон, пыль, проекторы. */
    static final int P_NOTE = 9, P_SCREEN = 10, P_RING = 11, P_SH_CLONE = 12, P_SH_DUST = 13, P_SH_PROJ = 14;
    /** Вызовы отрисовки по тем же частям (списки отображения и прямые), с начала игры; считаются вместе с замером времени. */
    static final long[] PART_LISTS = new long[15], PART_DRAWS = new long[15];
    private static long cntLists, cntDraws;

    /** Вызовы с прошлой отметки — в часть part (−1 — только отметка). */
    private static void cnt(int part) {
        long l = RenderDebug.dbgLists, d = RenderDebug.dbgDraws;
        if (part >= 0) {
            PART_LISTS[part] += l - cntLists;
            PART_DRAWS[part] += d - cntDraws;
        }
        cntLists = l;
        cntDraws = d;
    }
    static final long[] PART = new long[15];
    private static boolean timedNow;

    @Override
    public void render(TileReplicator te, double x, double y, double z, float partialTicks, int destroyStage, float alpha) {
        boolean timed = dbgTiming || RenderDebug.on();
        timedNow = timed;
        long start = timed ? System.nanoTime() : 0;
        try {
            draw(te, x, y, z, partialTicks, destroyStage, alpha);
        } finally {
            if (timed) {
                dbgNs += System.nanoTime() - start;
            }
        }
    }

    /** Только /mrtest load: отрисовщик машин не рисует ничего — проверить, наша ли помеха на экране (артефакт неба, прогон 72). */
    static boolean dbgHide;
    /** Только /mrtest load: то же, но в проходе теней отрисовщик работает — отделить проход теней от основного. */
    static boolean dbgMainHide;

    private void draw(TileReplicator te, double x, double y, double z, float partialTicks, int destroyStage, float alpha) {
        if (dbgHide || dbgMainHide && !shadowPass()) {
            return;
        }
        IBlockState state = te.getWorld().getBlockState(te.getPos());
        if (state.getBlock() != MRContent.replicator || state.getValue(BlockReplicator.PART) != BlockReplicator.Part.LOWER) {
            return;
        }
        if (!MRConfig.PERFORMANCE.cloneShadows && shadowPass()) {
            // карта теней шейдера (Iris, Actinium): клон, проекторы, лучи и экранчик в неё не рисуются —
            // тень внутри капсулы почти не видна, а проход стоил почти столько же, сколько обычный (журнал 23.11:
            // 0,08 мс на машину сверх 0,10). Корпус машины — модель блока, его тень остаётся
            if (RenderDebug.on()) {
                RenderDebug.time("shadow pass skipped", 0);
            }
            return;
        }
        if (shadowPass() && MachineCull.shadowAway(te, partialTicks)) {
            // тень нутра этой машины не может попасть в кадр (машина за спиной или сбоку, тень падает туда же)
            if (RenderDebug.on()) {
                RenderDebug.time("shadow pass skipped: the shadow cannot reach the view", 0);
            }
            return;
        }
        EnumFacing facing = state.getValue(BlockReplicator.FACING);
        // 5и: секунды развёртывания после сборки (−1 — не идёт); пока машина закрыта, кольца погашены
        float deploy = te.getDeployTime(partialTicks);
        boolean closedLook = te.deployClosedLook(deploy);
        BlockReplicator.Light light = closedLook ? BlockReplicator.Light.OFF : te.getLookLight();

        GlStateManager.pushMatrix();
        GlStateManager.translate(x + 0.5, y, z + 0.5);
        GlStateManager.rotate(180 - facing.getHorizontalAngle(), 0, 1, 0); // как поворот модели в blockstate
        GlStateManager.translate(-0.5, 0, -0.5);
        GlStateManager.scale(1 / 16.0, 1 / 16.0, 1 / 16.0);

        boolean dbg = RenderDebug.on();
        long t0 = dbg ? System.nanoTime() : 0;
        boolean tm = timedNow, tmShadow = tm && shadowPass();
        long p0 = tm ? System.nanoTime() : 0, pParts = 0;
        // «Производительность»: дальше detailDistance блоков от игрока (до середины машины) — без светодиодов и лучей
        int detail = MRConfig.PERFORMANCE.detailDistance;
        double cx = x + 0.5, cy = y + 1, cz = z + 0.5;
        boolean far = detail > 0 && cx * cx + cy * cy + cz * cz > (double) detail * detail;
        // 5н-11, Potato: колба закрыта ламелями (модель блока) — внутри ничего не рисуется, остаются огни экранчика
        boolean potato = MRConfig.potato();
        if (potato && MinecraftForgeClient.getRenderPass() == 1) {
            GlStateManager.popMatrix();
            return;
        }
        if (!potato && !shadowPass()) {
            // машина вне поля зрения, камера за глухой задней стенкой или машина закрыта блоками (запрос видимости): нутро капсулы, экранчик и
            // свечения не рисуются вовсе; в проходе теней шейдерпака «камера» — солнце, там всё как было
            int hidden = MachineCull.check(te, deploy, MinecraftForgeClient.getRenderPass() == 0);
            if (hidden != MachineCull.SHOWN) {
                if (dbg) {
                    RenderDebug.state(te, "hidden", hidden == MachineCull.OUT_OF_VIEW ? "out of the camera's view: nothing is drawn"
                            : hidden == MachineCull.BEHIND_BACK ? "the camera is behind the blind back wall: nothing is drawn inside"
                            : "covered by blocks (visibility query): nothing is drawn");
                }
                GlStateManager.popMatrix();
                return;
            }
            if (dbg) {
                RenderDebug.state(te, "hidden", "no");
            }
        }
        if (MinecraftForgeClient.getRenderPass() == 1) {
            // проход 1 (без Actinium — после стекла, с Actinium — до него): при развёртывании — отблеск по стеклу (5и),
            // вспышка рождения. Свечения ВНУТРИ поля (пыль, оболочка, лучи) рисует FieldOrder в начале полупрозрачной
            // части кадра, вместе с линзой; здесь они рисуются, только если та точка кадра в этом кадре не сработала
            if (deploy >= TileReplicator.DEPLOY_SWEEP_FROM && deploy < TileReplicator.DEPLOY_SWEEP_END) {
                ReplicatorDeploy.renderSweep(te, deploy);
            }
            if (!shadowPass()) {
                if (!FieldOrder.done(te)) {
                    inField(te, partialTicks, far, 0);
                    inField(te, partialTicks, far, 1);
                }
                float birth = te.getBirthFlash(partialTicks);
                if (birth > 0) {
                    float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
                    OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240F, 240F);
                    GlStateManager.disableTexture2D();
                    GlStateManager.disableLighting();
                    GlStateManager.disableCull();
                    BirthEffects.flash(te, birth);
                    GlStateManager.enableCull();
                    GlStateManager.enableLighting();
                    GlStateManager.enableTexture2D();
                    OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
                }
                if (dbg) {
                    RenderDebug.state(te, "birth flash", birth > 0 ? "drawn" : "none");
                }
            } else {
                LaserProjectors.renderBeams(te, partialTicks, LaserProjectors.BEAMS_ALL);
            }
            GlStateManager.popMatrix();
            if (dbg) {
                RenderDebug.time("beams", System.nanoTime() - t0);
            }
            return;
        }

        dbgFrames++;
        if (potato) {
            dbgPotatoFrames++;
            if (dbg) {
                RenderDebug.state(te, "potato", "chamber closed with slats: nothing is drawn inside");
                debugConfig();
            }
        } else {
        if (MRConfig.PERFORMANCE.hologram && MRConfig.PERFORMANCE.fieldVolume) {
            HoldField.prepare(); // прогрев кода поля в фоне — один раз за запуск игры, до первого поля
        }
        if (!shadowPass()) {
            long n0 = tm ? System.nanoTime() : 0;
            FieldOrder.note(te, partialTicks, far); // 5н-7: матрицы стоят на модели машины — запомнить для точки линзы
            if (tm) {
                PART[P_NOTE] += System.nanoTime() - n0;
            }
        }
        CloneRenderer.lite = far || !MRConfig.PERFORMANCE.ledPrint;
        CloneRenderer.far = far;
        LaserProjectors.far = far;
        CloneDissolve.shadow = shadowPass();
        // поздние части печати клона (изнанка, кромка, светодиоды — после проекторов, см. CloneRenderer.flushLate): не при
        // развёртывании — его швы и вспышки идут сложением без записи глубины, порядок с ними менять нельзя
        CloneRenderer.lateAllowed = deploy < 0;
        RenderDebug.beginCalls();
        long pa = tm ? System.nanoTime() : 0;
        if (tm) {
            cnt(-1);
        }
        CloneRenderer.render(this, te, partialTicks); // клон первым: стекло ложится поверх
        long pb = tm ? System.nanoTime() : 0;
        if (tm) {
            cnt(tmShadow ? P_SH_CLONE : P_CLONE);
        }
        CloneDissolve.renderDust(te, partialTicks); // 5н-1: пыль отката и распада — после клона, до стекла
        if (deploy >= 0) {
            // идёт развёртывание: его швы и вспышки контактов кладутся сложением без записи глубины — частицы роста (если
            // они вдруг есть) должны лечь до них, на прежнем месте, а не перед экранчиком
            CloneDissolve.drawSeedsHere(te);
        }
        long t1 = dbg ? System.nanoTime() : 0;
        long pc = tm ? System.nanoTime() : 0;
        if (tm) {
            cnt(tmShadow ? P_SH_DUST : P_DUST);
        }
        LaserProjectors.timed = tm;
        LaserProjectors.renderSolid(te, partialTicks); // проекторы и штанги (5з); положения — раз за кадр, здесь
        if (tm) {
            cnt(tmShadow ? P_SH_PROJ : P_PROJ);
        }
        long pe = tm ? System.nanoTime() : 0;
        // изнанка, кромка и светодиоды печати — одним заходом без текстуры, сразу перед частицами роста и экранчиком
        CloneRenderer.flushLate(te);
        if (tm) {
            cnt(tmShadow ? P_SH_CLONE : P_CLONE);
        }
        if (tm && !tmShadow) {
            long pd = System.nanoTime();
            PART[P_CLONE] += pb - pa + (pd - pe);
            PART[P_DUST] += pc - pb;
            PART[P_PROJ] += pe - pc;
            pParts = pd - pa;
        } else if (tm) {
            long pd = System.nanoTime();
            PART[P_SH_CLONE] += pb - pa + (pd - pe);
            PART[P_SH_DUST] += pc - pb;
            PART[P_SH_PROJ] += pe - pc;
        }
        if (dbg) {
            long t2 = System.nanoTime();
            RenderDebug.time("clone", t1 - t0);
            RenderDebug.time("projectors", t2 - t1);
            RenderDebug.endCalls(te, "stage " + te.getStage() + " " + (int) (te.getShownGrowth(partialTicks) * 100) + "%"
                    + (CloneRenderer.lite ? " plain cut" : ""));
            debugConfig();
        }
        }
        if (deploy >= 0) {
            long d0 = dbg ? System.nanoTime() : 0;
            if (!shadowPass()) {
                te.deployFrame(deploy); // кадры считает только обычный проход (с тенями клона сюда заходит и проход теней)
            }
            ReplicatorDeploy.renderSolid(te, state, deploy, te.deployClosedLook(deploy)); // 5и: ламели, паз, крышки, контакты
            if (dbg) {
                RenderDebug.time("deploy", System.nanoTime() - d0);
            }
        }

        if (!potato && !far && !shadowPass()) {
            // линзы излучателей: грани «освещаемого» на плите пола и потолка — с текстурой, под светом мира (EmitterLens)
            EmitterLens.base(te, state);
        }

        if (shadowPass()) {
            // экранчик лежит на лицевой грани основания (модель блока, её тень рисует игра), ореол колец глубину не пишет:
            // в карте теней от них ничего нет, а два вызова на машину с шейдерпаком стоили 0,2 мс на 35 машин (прогон 72)
            if (tm) {
                PART[P_SHADOW] += System.nanoTime() - p0;
            }
            GlStateManager.popMatrix();
            return;
        }

        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240F, 240F); // огни светятся сами
        GlStateManager.disableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableCull();

        // плотные частицы роста (посчитаны в renderDust) — здесь: текстура уже выключена для экранчика и ореола
        long q0 = tm && !tmShadow ? System.nanoTime() : 0;
        if (tm) {
            cnt(-1);
        }
        CloneDissolve.drawSeedsLate(te);
        if (tm) {
            cnt(tmShadow ? P_SH_DUST : P_DUST);
        }
        long s0 = tm && !tmShadow ? System.nanoTime() : 0;
        if (tm && !tmShadow) {
            PART[P_DUST] += s0 - q0;
            pParts += s0 - q0;
        }
        if (tm) {
            cnt(-1);
        }
        drawScreen(te, partialTicks, deploy);
        long s1 = tm && !tmShadow ? System.nanoTime() : 0;
        if (tm) {
            cnt(tmShadow ? P_SHADOW : P_SCREEN);
        }
        float birth = te.getBirthFlash(partialTicks); // вспышка рождения: свет в камере, ореол колец ярче
        int ringRgb = glowColor(light, Shimmer.color(te.getWorld())); // 5л: этим же цветом — голограмма
        boolean ringsLit = !potato && MRConfig.PERFORMANCE.ringGlow && light != BlockReplicator.Light.OFF;
        if (ringsLit) {
            // ореол колец пола и потолка — одним вызовом отрисовки (с шейдерпаком каждый отдельный вызов стоил ~25 мкс
            // на машину, прогон 48). Фиолетовых дисков «заряда» (5н-6) больше нет: излучатели — линзы, светятся сами
            drawLights(ringRgb, deploy >= 0 ? ReplicatorDeploy.ringFlash(deploy) : 1 + 2 * birth);
        }
        if (tm) {
            cnt(tmShadow ? P_SHADOW : P_RING); // в проходе теней экранчик и ореол — в одну строку «остальное»
        }
        if (tm && !tmShadow) {
            PART[P_SCREEN] += s1 - s0;
            PART[P_RING] += System.nanoTime() - s1;
        }
        // поле удержания, голограмма и вспышка рождения — в прозрачном проходе (см. выше)

        GlStateManager.enableCull();
        GlStateManager.enableLighting();
        GlStateManager.enableTexture2D();
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
        if (dbg) {
            RenderDebug.time("solid", System.nanoTime() - t0);
            RenderDebug.state(te, "rings", (MRConfig.PERFORMANCE.ringGlow ? "glow " : "glow off in config, ") + light
                    + (te.getLookRollback() ? " rollback shimmer" : "") + ", " + EmitterLens.status());
            RenderDebug.state(te, "detail", (far ? "far (beyond " + detail + " blocks): plain cut, no beams"
                    : MRConfig.PERFORMANCE.ledPrint ? "full" : "led print off: plain cut")
                    + (MRConfig.PERFORMANCE.cloneShadows ? ", clone shadows on" : ""));
        }
        if (tm) {
            long all = System.nanoTime() - p0;
            PART[tmShadow ? P_SHADOW : MinecraftForgeClient.getRenderPass() == 1 ? P_PASS1 : P_REST] += tmShadow ? all : all - pParts;
        }
        if (dbgProbe != null && MinecraftForgeClient.getRenderPass() == 0 && !shadowPass()) {
            Runnable probe = dbgProbe; // /mrtest load: замер цены вызовов OpenGL — один раз, в обычном проходе, на матрицах машины
            dbgProbe = null;
            probe.run();
        }
        GlStateManager.popMatrix();
    }

    /** /mrtest load: работа, которую отрисовщик выполнит один раз в конце обычного прохода ближайшей машины (TestRun.glProbe). */
    static Runnable dbgProbe;

    /** Язык, для которого уже проверены подписи настроек (журнал). */
    private static String langChecked;

    /**
     * Журнал: значения настроек отображения (строка при смене — видно, что Forge сбросил или игрок сменил), FPS для
     * строк time и раз на язык — проверка, что у каждой настройки мода есть подпись и подсказка (Антон 23.11: пункты
     * тест-плана — по журналу).
     */
    private static void debugConfig() {
        Minecraft mc = Minecraft.getMinecraft();
        RenderDebug.fps = Minecraft.getDebugFPS();
        MRConfig.Performance pf = MRConfig.PERFORMANCE;
        RenderDebug.state(null, "config", "performance: cloneShadows " + pf.cloneShadows + ", laserProjectors " + pf.laserProjectors
                + ", ledPrint " + pf.ledPrint + ", hologram " + pf.hologram + ", fieldVolume " + pf.fieldVolume + ", detailDistance " + pf.detailDistance + ", deployAnimation "
                + pf.deployAnimation + ", ringGlow " + pf.ringGlow + ", cloneDissolve " + pf.cloneDissolve + ", matterParticles " + pf.matterParticles
                + ", fieldRipple " + pf.fieldRipple + ", fieldLens " + pf.fieldLens + ", emitterLens " + pf.emitterLens + ", skipHidden " + pf.skipHidden
                + ", effectsQuality " + pf.effectsQuality);
        String lang = mc.getLanguageManager().getCurrentLanguage().getLanguageCode();
        if (lang.equals(langChecked)) {
            return;
        }
        langChecked = lang;
        java.util.List<String> missing = new java.util.ArrayList<>();
        int keys = 0;
        for (java.lang.reflect.Field cat : MRConfig.class.getFields()) {
            net.minecraftforge.common.config.Config.LangKey ck = cat.getAnnotation(net.minecraftforge.common.config.Config.LangKey.class);
            if (ck == null) {
                continue;
            }
            java.util.List<String> want = new java.util.ArrayList<>();
            want.add(ck.value());
            want.add(ck.value() + ".tooltip");
            for (java.lang.reflect.Field f : cat.getType().getFields()) {
                net.minecraftforge.common.config.Config.LangKey k = f.getAnnotation(net.minecraftforge.common.config.Config.LangKey.class);
                if (k != null) {
                    want.add(k.value());
                    want.add(k.value() + ".tooltip");
                }
            }
            for (String k : want) {
                keys++;
                if (!net.minecraft.client.resources.I18n.hasKey(k)) {
                    missing.add(k);
                }
            }
        }
        RenderDebug.always(null, "config labels (" + lang + "): " + keys + " keys, missing " + (missing.isEmpty() ? "none" : missing));
    }

    /** Привязать текстуру (для CloneRenderer: bindTexture защищён). */
    void bind(ResourceLocation texture) {
        bindTexture(texture);
    }

    // --- экранчик основания ---

    /**
     * Огни поверх тёмного экранчика текстуры replicator_front. Тексели картинки 32x32 на лице: столбец u, строка снизу vy
     * (как в генераторе gen_textures5a.py). Лампочки UU (9, 4) и EU (10, 4), шесть делений стадий 12 + 2i в строке 4
     * (21.11: шестое деление — стадия «Органы»; EU встала вплотную к UU),
     * полоса здоровья 9..22 в строке 5.
     */
    private void drawScreen(TileReplicator te, float partialTicks, float deploy) {
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
        if (deploy >= 0 && deploy < SCREEN_REAL) {
            deployScreen(buf, deploy);
            tess.draw();
            RenderDebug.drew();
            return;
        }
        float time = te.getWorld().getTotalWorldTime() % 24000 + partialTicks;
        if (te.getLookAnchor()) {
            int bar = te.getLookEu() ? ANCHOR_BAR : mix(ANCHOR_SLOT, ANCHOR_BAR, 0.4F);
            for (int vy = 3; vy <= 6; vy++) {
                texel(buf, 7, vy, 1, bar);
                texel(buf, 24, vy, 1, bar);
            }
        }
        lamp(buf, 9, te.getLookUuLamp(), LED_UU, time);
        lamp(buf, 10, te.getLookEuLamp(), LED_EU, time);
        int stage = te.getLookStage();
        for (int i = 0; i < Math.min(stage, TileReplicator.STAGES); i++) {
            texel(buf, 12 + i * 2, 4, 1, SEGMENT_DONE);
        }
        // текущая стадия — цветом колец: рост медленно пульсирует, тревога быстро, ожидание и пауза ровно (Антон 08.11)
        BlockReplicator.Light light = te.getLookLight();
        if (te.getLookCurrent() && stage < TileReplicator.STAGES && light != BlockReplicator.Light.OFF) {
            int mode = light == BlockReplicator.Light.GROW ? 2
                    : light == BlockReplicator.Light.ALERT || light == BlockReplicator.Light.ROLLBACK ? 3 : 1;
            int rgb = segmentColor(light, te.getLookRollback(), Shimmer.color(te.getWorld()));
            texel(buf, 12 + stage * 2, 4, 1, dim(rgb, pulse(mode, time)));
        }
        int hw = 0;
        if (stage >= TileReplicator.STAGES) {
            int w = Math.round(14F * te.getLookHealth() / TileReplicator.MAX_HEALTH);
            hw = w;
            if (w > 0) {
                texel(buf, 9, 5, w, HEALTH);
            }
        }
        if (deploy >= SCREEN_REAL) {
            deployScreenTail(buf, te, deploy);
        }
        tess.draw();
        RenderDebug.drew();
        if (RenderDebug.on()) {
            // как читается экранчик: деления, текущее (цвет и мигание), лампочки (0 нет, 1 ровно, 2 медленно, 3 быстро)
            String cur = !te.getLookCurrent() ? "look not current" : stage >= TileReplicator.STAGES ? "no current (done)"
                    : light == BlockReplicator.Light.OFF ? "current off"
                    : "current " + (stage + 1) + " " + light + (te.getLookRollback() ? " shimmer" : "")
                    + (light == BlockReplicator.Light.GROW ? " slow pulse"
                    : light == BlockReplicator.Light.ALERT || light == BlockReplicator.Light.ROLLBACK ? " fast pulse" : " steady");
            RenderDebug.state(te, "screen", "done " + Math.min(stage, TileReplicator.STAGES) + "/" + TileReplicator.STAGES
                    + ", " + cur + ", UU lamp " + te.getLookUuLamp() + ", EU lamp " + te.getLookEuLamp()
                    + ", anchor " + (!te.getLookAnchor() ? "-" : te.getLookEu() ? "lit" : "dim")
                    + (stage >= TileReplicator.STAGES ? ", health " + hw + "/14 (" + te.getLookHealth() + ")" : ""));
        }
    }

    /**
     * 5и: проверка ламп при развёртывании (раскадровка v28, drawScreen): планки якоря с 4,8 с, EU с 5,02, UU с 5,24,
     * деления стадий с 5,3 через 0,05 — каждая загорается с тремя морганиями и горит ровно. Потом деления гаснут по
     * одному с последнего (с 6,15 через 0,05, каждое тает за 0,15 с), а с 6,55 экранчик показывает настоящее состояние,
     * и планки и лампочки, которые у машины не горят, тают за 0,4 с (deployScreenTail). Раньше всё гасло разом в 5,97
     * и в 6,0, сразу после последнего моргания — «слишком внезапно» (Антон 29.11).
     */
    private static final float STAGES_OFF = 6.15F, STAGES_OFF_STEP = 0.05F, LAMP_FADE = 0.15F, SCREEN_REAL = 6.55F,
            TAIL_FADE = 0.4F;
    /** Цвет погасшей ячейки лампочки на экранчике (как в текстуре replicator_front). */
    private static final int LAMP_OFF = ANCHOR_SLOT;

    private static void deployScreen(BufferBuilder buf, float t) {
        if (ReplicatorDeploy.blinkOn(t, 4.8F)) {
            for (int vy = 3; vy <= 6; vy++) {
                texel(buf, 7, vy, 1, ANCHOR_BAR);
                texel(buf, 24, vy, 1, ANCHOR_BAR);
            }
        }
        if (ReplicatorDeploy.blinkOn(t, 5.02F)) {
            texel(buf, 10, 4, 1, LED_EU);
        }
        if (ReplicatorDeploy.blinkOn(t, 5.24F)) {
            texel(buf, 9, 4, 1, LED_UU);
        }
        for (int k = 0; k < TileReplicator.STAGES; k++) {
            if (!ReplicatorDeploy.blinkOn(t, 5.3F + k * 0.05F)) {
                continue;
            }
            float f = 1 - (t - STAGES_OFF - (TileReplicator.STAGES - 1 - k) * STAGES_OFF_STEP) / LAMP_FADE;
            if (f > 0) {
                texel(buf, 12 + k * 2, 4, 1, f >= 1 ? SEGMENT_DONE : mix(LAMP_OFF, SEGMENT_DONE, f));
            }
        }
    }

    /** 5и, конец проверки: поверх настоящего экранчика тают планки и лампочки, которые у машины сейчас не горят. */
    private static void deployScreenTail(BufferBuilder buf, TileReplicator te, float t) {
        float f = 1 - (t - SCREEN_REAL) / TAIL_FADE;
        if (f <= 0) {
            return;
        }
        if (!te.getLookAnchor() || !te.getLookEu()) { // без якоря планки гаснут, без энергии — тускнеют до 0,4
            int bar = mix(LAMP_OFF, ANCHOR_BAR, te.getLookAnchor() ? 0.4F + 0.6F * f : f);
            for (int vy = 3; vy <= 6; vy++) {
                texel(buf, 7, vy, 1, bar);
                texel(buf, 24, vy, 1, bar);
            }
        }
        if (te.getLookEuLamp() == 0) {
            texel(buf, 10, 4, 1, mix(LAMP_OFF, LED_EU, f));
        }
        if (te.getLookUuLamp() == 0) {
            texel(buf, 9, 4, 1, mix(LAMP_OFF, LED_UU, f));
        }
    }

    /** Лампочка в строке 4 по режиму: 0 не горит, 1 ровно, 2 медленно, 3 быстро. */
    private static void lamp(BufferBuilder buf, int u, int mode, int rgb, float time) {
        if (mode != 0) {
            texel(buf, u, 4, 1, dim(rgb, pulse(mode, time)));
        }
    }

    /** Яркость 1 (ровно) или мягкая пульсация 0,25..1. */
    private static float pulse(int mode, float time) {
        if (mode < 2) {
            return 1;
        }
        float period = mode == 2 ? PULSE_SLOW : PULSE_FAST;
        return 0.25F + 0.75F * (0.5F + 0.5F * (float) Math.cos(Math.PI * 2 * time / period));
    }

    /** Цвет на доле k пути от a к b. */
    private static int mix(int a, int b, float k) {
        int r = Math.round((a >> 16 & 255) + ((b >> 16 & 255) - (a >> 16 & 255)) * k);
        int g = Math.round((a >> 8 & 255) + ((b >> 8 & 255) - (a >> 8 & 255)) * k);
        int bl = Math.round((a & 255) + ((b & 255) - (a & 255)) * k);
        return r << 16 | g << 8 | bl;
    }

    private static int dim(int rgb, float k) {
        int r = Math.round((rgb >> 16 & 255) * k), g = Math.round((rgb >> 8 & 255) * k), b = Math.round((rgb & 255) * k);
        return r << 16 | g << 8 | b;
    }

    /** Полоса из w текселей лица начиная с u (вправо по картинке), строка vy снизу; чуть перед гранью. */
    private static void texel(BufferBuilder buf, int u, int vy, int w, int rgb) {
        // на лице (север модели) картинка идёт справа налево по x: тексель u занимает x от 16 - (u + 1) / 2 до 16 - u / 2
        double x0 = 16 - (u + w) / 2.0, x1 = 16 - u / 2.0;
        double y0 = vy / 2.0, y1 = (vy + 1) / 2.0;
        double z = -0.06; // на 1/16 пикселя перед гранью: с 1/50 издалека мерцало бы (точность глубины)
        float r = (rgb >> 16 & 255) / 255F, g = (rgb >> 8 & 255) / 255F, b = (rgb & 255) / 255F;
        buf.pos(x0, y0, z).color(r, g, b, 1F).endVertex();
        buf.pos(x0, y1, z).color(r, g, b, 1F).endVertex();
        buf.pos(x1, y1, z).color(r, g, b, 1F).endVertex();
        buf.pos(x1, y0, z).color(r, g, b, 1F).endVertex();
    }

    // --- ореол колец ---

    /**
     * Ореол: полупрозрачное кольцо, ярче всего на самом кольце и тающее наружу; складывается со светом под ним.
     * Форма повторяет пиксельное кольцо текстуры, иначе гладкий ореол смазывает его: правильный восьмиугольник (в
     * текстуре кольцо — восьмиугольник с ровными сторонами по осям) над полом колодца (высота 2) и под потолком ниши
     * (16 + 14) — плита пола и потолка одна и та же.
     */
    private void drawLights(int rgb, float flash) {
        FieldOrder.glowOn(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE);
        GlStateManager.depthMask(false);
        GlStateManager.disableAlpha();
        GlStateManager.shadeModel(GL11.GL_SMOOTH);

        float r = (rgb >> 16 & 255) / 255F, g = (rgb >> 8 & 255) / 255F, b = (rgb & 255) / 255F;
        // первые сборки — буфером игры со сверкой, дальше те же грани готовыми числами в свой буфер видеокарты (OwnQuads)
        BufferBuilder buf = OwnQuads.start(lightsFast);
        lightQuads(buf, r, g, b, flash);
        if (buf != null && OwnQuads.checking(lightsFast)) {
            OwnQuads.begin();
            lightQuads(null, r, g, b, flash);
            lightsFast = OwnQuads.check(lightsFast, buf, "glow of the rings");
        }
        OwnQuads.end(buf);
        RenderDebug.drew();

        GlStateManager.shadeModel(GL11.GL_FLAT);
        GlStateManager.enableAlpha();
        GlStateManager.depthMask(true);
        FieldOrder.glowOff();
    }

    /** Быстрая запись граней ореола (OwnQuads): состояние сверки с буфером игры. */
    private static int lightsFast;

    static String lightsStatus() {
        return OwnQuads.status(lightsFast);
    }

    /**
     * Все грани ореола одной машины: кольца пола и потолка — одинаковые восьмиугольники (излучатели одинаковые, Антон
     * 18.12). buf == null — в запас OwnQuads. Ореол начинается от края выемки линзы (3,75), ярче всего на кольце
     * состояния (тексель 3,75..4) и тает наружу к 4,9: линзу он не закрывает.
     */
    private static void lightQuads(BufferBuilder buf, float r, float g, float b, float flash) {
        // на 1/10 пикселя над полом и под потолком: дальше не мерцает
        // flash — вспышка при включении в конце развёртывания (5и), иначе 1
        float a = Math.min(1, 0.22F * flash);
        ring(buf, 2.1F, 3.75 / OCT, 3.95 / OCT, 4.9 / OCT, OCT_C, OCT_S, r, g, b, a);
        ring(buf, 29.9F, 3.75 / OCT, 3.95 / OCT, 4.9 / OCT, OCT_C, OCT_S, r, g, b, a);
    }

    /** Восьмиугольник: от середины стороны до вершины в 1 / cos 22,5° дальше. */
    private static final double OCT = Math.cos(Math.PI / 8);

    /**
     * Косинусы и синусы вершин многоугольника (n отрезков, n + 1 вершина, первая под углом phase от оси x): считаются
     * один раз теми же выражениями, что раньше считались на каждую машину в каждом кадре.
     */
    private static double[] corners(int n, double phase, boolean sin) {
        double[] a = new double[n + 1];
        for (int i = 0; i <= n; i++) {
            double t = phase + Math.PI * 2 * i / n;
            a[i] = sin ? Math.sin(t) : Math.cos(t);
        }
        return a;
    }

    private static final double[] OCT_C = corners(8, Math.PI / 8, false), OCT_S = corners(8, Math.PI / 8, true);
    /**
     * Плоское многоугольное кольцо на высоте y вокруг центра (8, 8): от r0 (прозрачно) к r1 (яркость a) и к r2
     * (снова прозрачно). Радиусы — до вершин; cs, sn — косинусы и синусы вершин (corners).
     */
    private static void ring(BufferBuilder buf, float y, double r0, double r1, double r2, double[] cs, double[] sn,
                             float r, float g, float b, float a) {
        for (int i = 0; i + 1 < cs.length; i++) {
            double c0 = cs[i], s0 = sn[i], c1 = cs[i + 1], s1 = sn[i + 1];
            band(buf, y, c0, s0, c1, s1, r0, r1, r, g, b, 0F, a);
            band(buf, y, c0, s0, c1, s1, r1, r2, r, g, b, a, 0F);
        }
    }

    private static void band(BufferBuilder buf, float y, double c0, double s0, double c1, double s1,
                             double ra, double rb, float r, float g, float b, float aa, float ab) {
        OwnQuads.v(buf, (float) (8 + c0 * ra), y, (float) (8 + s0 * ra), r, g, b, aa);
        OwnQuads.v(buf, (float) (8 + c1 * ra), y, (float) (8 + s1 * ra), r, g, b, aa);
        OwnQuads.v(buf, (float) (8 + c1 * rb), y, (float) (8 + s1 * rb), r, g, b, ab);
        OwnQuads.v(buf, (float) (8 + c0 * rb), y, (float) (8 + s0 * rb), r, g, b, ab);
    }

    @Override
    public boolean isGlobalRenderer(TileReplicator te) {
        return false;
    }
}
