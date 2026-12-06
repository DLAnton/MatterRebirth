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
import net.minecraft.entity.Entity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.MinecraftForgeClient;
import org.lwjgl.opengl.GL11;

/**
 * Отрисовщик репликатора (этап 5а): живые огни экранчика основания и ореол колец пола и излучателя.
 * Здесь же пузырьки в камере: отрисовщик машины рисует до полупрозрачного слоя, поэтому стекло и UU ложатся поверх них,
 * как и должно быть (частицы Minecraft рисовались поверх стекла — замечание Антона 08.11).
 * UU в камере — часть модели блока (ReplicatorBakedModel), не отсюда.
 * Всё рисуется в координатах модели (1/16 блока), повёрнутых как машина: лицо — на север модели (z = 0).
 * Экранчик всегда работает (Антон 08.11): лампочка UU — есть UU в баке, лампочка EU — есть энергия,
 * пять делений — выращенные стадии, полоса — здоровье готового клона.
 * Ореол — мягкое цветное свечение вокруг колец (свет блока в 1.12 бесцветный), выключается настройкой ringGlow.
 * Клон в камере (этап 5б) рисует CloneRenderer — первым, до пузырьков.
 */
public class RenderReplicator extends TileEntitySpecialRenderer<TileReplicator> {

    private static final ResourceLocation PARTICLES = new ResourceLocation("textures/particle/particles.png");
    /** Пузырёк на листе частиц Minecraft (номер 32: столбец 0, строка 2 по 8 пикселей из 128). */
    private static final float BUB_U0 = 0F, BUB_U1 = 8 / 128F, BUB_V0 = 16 / 128F, BUB_V1 = 24 / 128F;
    /** Пузырьки полупрозрачные (Антон 08.11). */
    private static final float BUB_ALPHA = 0.4F;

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
    private static int glowColor(BlockReplicator.Light light, int shimmer) {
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

    @Override
    public void render(TileReplicator te, double x, double y, double z, float partialTicks, int destroyStage, float alpha) {
        IBlockState state = te.getWorld().getBlockState(te.getPos());
        if (state.getBlock() != MRContent.replicator || state.getValue(BlockReplicator.PART) != BlockReplicator.Part.LOWER) {
            return;
        }
        if (!MRConfig.PERFORMANCE.cloneShadows && shadowPass()) {
            // карта теней шейдера (Iris, Actinium): клон, проекторы, лучи, экранчик и пузырьки в неё не рисуются —
            // тень внутри капсулы почти не видна, а проход стоил почти столько же, сколько обычный (журнал 23.11:
            // 0,08 мс на машину сверх 0,10). Корпус машины — модель блока, его тень остаётся
            if (RenderDebug.on()) {
                RenderDebug.time("shadow pass skipped", 0);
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
        if (MinecraftForgeClient.getRenderPass() == 1) {
            // прозрачный проход (после UU и стекла): лучи проекторов (5з); при развёртывании — отблеск по стеклу (5и)
            if (deploy >= TileReplicator.DEPLOY_SWEEP_FROM && deploy < TileReplicator.DEPLOY_SWEEP_END) {
                ReplicatorDeploy.renderSweep(te, deploy);
            }
            LaserProjectors.renderBeams(te, partialTicks);
            GlStateManager.popMatrix();
            if (dbg) {
                RenderDebug.time("beams", System.nanoTime() - t0);
            }
            return;
        }

        // «Производительность»: дальше detailDistance блоков от игрока (до середины машины) — без светодиодов и лучей
        int detail = MRConfig.PERFORMANCE.detailDistance;
        double cx = x + 0.5, cy = y + 1, cz = z + 0.5;
        boolean far = detail > 0 && cx * cx + cy * cy + cz * cz > (double) detail * detail;
        CloneRenderer.lite = far || !MRConfig.PERFORMANCE.ledPrint;
        CloneRenderer.far = far;
        LaserProjectors.far = far;
        CloneDissolve.shadow = shadowPass();
        RenderDebug.beginCalls();
        CloneRenderer.render(this, te, partialTicks); // клон первым: пузырьки за ним прячутся, стекло и UU ложатся поверх
        CloneDissolve.renderDust(te, partialTicks); // 5н-1: пыль отката и распада — после клона, до стекла
        long t1 = dbg ? System.nanoTime() : 0;
        LaserProjectors.renderSolid(te, partialTicks); // проекторы и штанги (5з); положения — раз за кадр, здесь
        if (dbg) {
            long t2 = System.nanoTime();
            RenderDebug.time("clone", t1 - t0);
            RenderDebug.time("projectors", t2 - t1);
            RenderDebug.endCalls(te, "stage " + te.getStage() + " " + (int) (te.getShownGrowth(partialTicks) * 100) + "%"
                    + (CloneRenderer.lite ? " plain cut" : ""));
            debugConfig();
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

        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240F, 240F); // огни светятся сами
        GlStateManager.disableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableCull();

        drawScreen(te, partialTicks, deploy);
        float birth = te.getBirthFlash(partialTicks); // вспышка рождения: свет в камере, ореол колец ярче
        int ringRgb = glowColor(light, Shimmer.color(te.getWorld())); // 5л: этим же цветом — голограмма
        if (MRConfig.PERFORMANCE.ringGlow && light != BlockReplicator.Light.OFF) {
            drawGlow(ringRgb, deploy >= 0 ? ReplicatorDeploy.ringFlash(deploy) : 1 + 2 * birth);
        }
        if (!shadowPass()) { // голограмма и вспышка — свет, тени у них нет
            if (MRConfig.PERFORMANCE.hologram) {
                BirthEffects.hologram(te, partialTicks, light, ringRgb, far);
            }
            BirthEffects.flash(te, birth);
            if (dbg) {
                RenderDebug.state(te, "birth flash", birth > 0 ? "drawn" : "none");
            }
        }

        GlStateManager.enableCull();
        GlStateManager.enableLighting();
        GlStateManager.enableTexture2D();
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
        if (dbg) {
            RenderDebug.time("solid", System.nanoTime() - t0);
            RenderDebug.state(te, "rings", (MRConfig.PERFORMANCE.ringGlow ? "glow " : "glow off in config, ") + light
                    + (te.getLookRollback() ? " rollback shimmer" : ""));
            RenderDebug.state(te, "detail", (far ? "far (beyond " + detail + " blocks): plain cut, no beams"
                    : MRConfig.PERFORMANCE.ledPrint ? "full" : "led print off: plain cut")
                    + (MRConfig.PERFORMANCE.cloneShadows ? ", clone shadows on" : ""));
        }
        GlStateManager.popMatrix();

        drawBubbles(te, x, y, z, partialTicks);
    }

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
                + ", ledPrint " + pf.ledPrint + ", hologram " + pf.hologram + ", detailDistance " + pf.detailDistance + ", deployAnimation "
                + pf.deployAnimation + ", ringGlow " + pf.ringGlow + ", cloneDissolve " + pf.cloneDissolve + "; debug: debugClearGlass "
                + MRConfig.DEBUG.debugClearGlass);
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

    // --- пузырьки ---

    /**
     * Пузырьки лицом к камере, как частицы; координаты пузырьков — в блоках от нижней части, без поворота машины.
     * Направления «вправо» и «вверх» для камеры считаются здесь по взгляду игрока: готовые значения ActiveRenderInfo
     * под Actinium не годятся (пузырьки были видны только спереди и сплющены — проверка Антона 08.11).
     */
    private void drawBubbles(TileReplicator te, double x, double y, double z, float partialTicks) {
        if (te.getBubbles().isEmpty()) {
            return;
        }
        Entity view = Minecraft.getMinecraft().getRenderViewEntity();
        if (view == null) {
            return;
        }
        double yaw = Math.toRadians(view.prevRotationYaw + (view.rotationYaw - view.prevRotationYaw) * partialTicks);
        double pitch = Math.toRadians(view.prevRotationPitch + (view.rotationPitch - view.prevRotationPitch) * partialTicks);
        // взгляд f, «вправо» r (горизонтально), «вверх» u = r × f
        double fx = -Math.sin(yaw) * Math.cos(pitch), fy = -Math.sin(pitch), fz = Math.cos(yaw) * Math.cos(pitch);
        double rx = -Math.cos(yaw), rz = -Math.sin(yaw);
        double ux = -rz * fy, uy = rz * fx - rx * fz, uz = rx * fy;
        bindTexture(PARTICLES);
        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 200F, 200F); // UU слегка светится
        GlStateManager.enableBlend();
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.depthMask(false);
        GlStateManager.disableLighting();
        GlStateManager.disableCull();
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR);
        for (float[] b : te.getBubbles()) {
            double bx = x + b[3] + (b[0] - b[3]) * partialTicks;
            double by = y + b[4] + (b[1] - b[4]) * partialTicks;
            double bz = z + b[5] + (b[2] - b[5]) * partialTicks;
            float s = b[9];
            bubbleVertex(buf, bx - (rx + ux) * s, by - uy * s, bz - (rz + uz) * s, BUB_U0, BUB_V1);
            bubbleVertex(buf, bx + (rx - ux) * s, by - uy * s, bz + (rz - uz) * s, BUB_U1, BUB_V1);
            bubbleVertex(buf, bx + (rx + ux) * s, by + uy * s, bz + (rz + uz) * s, BUB_U1, BUB_V0);
            bubbleVertex(buf, bx - (rx - ux) * s, by + uy * s, bz - (rz - uz) * s, BUB_U0, BUB_V0);
        }
        tess.draw();
        GlStateManager.enableCull();
        GlStateManager.depthMask(true);
        GlStateManager.disableBlend();
        GlStateManager.enableLighting();
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
    }

    private static void bubbleVertex(BufferBuilder buf, double x, double y, double z, float u, float v) {
        buf.pos(x, y, z).tex(u, v).color(0.88F, 0.75F, 1F, BUB_ALPHA).endVertex();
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
     * Ореол: полупрозрачное кольцо, ярче всего на самом кольце и тающее внутрь и наружу; складывается со светом под ним.
     * Форма повторяет пиксельное кольцо текстуры, иначе гладкий ореол смазывает его. Пол: правильный восьмиугольник
     * (в текстуре кольцо — восьмиугольник с ровными сторонами по осям, середина линии в 3,75 от центра) над полом колодца
     * (высота 2). Излучатель: ромб «радиусом» 3,5 на потолке ниши (16 + 14).
     * Яркость пола вдвое ниже: верхнюю грань игра освещает полностью, нижнюю (потолок) вдвое темнее, и при 0,55 светлый
     * пол уходил в сплошной белый диск (Антон 22.11).
     */
    private void drawGlow(int rgb, float flash) {
        float r = (rgb >> 16 & 255) / 255F, g = (rgb >> 8 & 255) / 255F, b = (rgb & 255) / 255F;
        GlStateManager.enableBlend();
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE);
        GlStateManager.depthMask(false);
        GlStateManager.disableAlpha();
        GlStateManager.shadeModel(GL11.GL_SMOOTH);

        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
        // на 1/10 пикселя над полом и под потолком: дальше не мерцает
        // flash — вспышка при включении в конце развёртывания (5и), иначе 1
        ring(buf, 2.1, 2.9 / OCT, 3.75 / OCT, 5.2 / OCT, 8, Math.PI / 8, r, g, b, 0.25F * flash); // восьмиугольник, стороны по осям
        ring(buf, 29.9, 2.4, 3.5, 5.2, 4, 0, r, g, b, Math.min(1, 0.5F * flash)); // 4 отрезка — ромб, вершины на осях
        tess.draw();

        GlStateManager.shadeModel(GL11.GL_FLAT);
        GlStateManager.enableAlpha();
        GlStateManager.depthMask(true);
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.disableBlend();
    }

    /** Восьмиугольник: от середины стороны до вершины в 1 / cos 22,5° дальше. */
    private static final double OCT = Math.cos(Math.PI / 8);

    /**
     * Плоское многоугольное кольцо на высоте y вокруг центра (8, 8): от r0 (прозрачно) к r1 (яркость a) и к r2
     * (снова прозрачно). Радиусы — до вершин; n отрезков, первая вершина под углом phase от оси x.
     */
    private static void ring(BufferBuilder buf, double y, double r0, double r1, double r2, int n, double phase,
                             float r, float g, float b, float a) {
        for (int i = 0; i < n; i++) {
            double t0 = phase + Math.PI * 2 * i / n, t1 = phase + Math.PI * 2 * (i + 1) / n;
            double c0 = Math.cos(t0), s0 = Math.sin(t0), c1 = Math.cos(t1), s1 = Math.sin(t1);
            band(buf, y, c0, s0, c1, s1, r0, r1, r, g, b, 0F, a);
            band(buf, y, c0, s0, c1, s1, r1, r2, r, g, b, a, 0F);
        }
    }

    private static void band(BufferBuilder buf, double y, double c0, double s0, double c1, double s1,
                             double ra, double rb, float r, float g, float b, float aa, float ab) {
        buf.pos(8 + c0 * ra, y, 8 + s0 * ra).color(r, g, b, aa).endVertex();
        buf.pos(8 + c1 * ra, y, 8 + s1 * ra).color(r, g, b, aa).endVertex();
        buf.pos(8 + c1 * rb, y, 8 + s1 * rb).color(r, g, b, ab).endVertex();
        buf.pos(8 + c0 * rb, y, 8 + s0 * rb).color(r, g, b, ab).endVertex();
    }

    @Override
    public boolean isGlobalRenderer(TileReplicator te) {
        return false;
    }
}
