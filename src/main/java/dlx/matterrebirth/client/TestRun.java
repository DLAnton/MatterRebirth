package dlx.matterrebirth.client;

import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.init.MRContent;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiIngameMenu;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GLAllocation;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ScreenShotHelper;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.world.World;
import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/**
 * TODO(релиз): ОТЛАДКА — убрать перед выпуском вместе с TileReplicator.debugTest и проверками debugNoInput.
 * Прогон /mrtest (Антон 25.11: «Сведи ручное тестирование к минимуму, логирование должно давать тебе полную картину
 * поведения машины»): в одиночной игре команда сама проводит машину, на которую смотрит игрок (или ближайшую), через
 * всё, что раньше проверялось руками: развёртывание (5и), рост всех стадий, пауза кнопкой, пауза игры (Esc), F3+T, печать без
 * светодиодов, проекторы выключены, отход дальше подробной отрисовки, «Нужно UU», «Диапауза», тени клона, откат
 * без питания с мышц до нервов (с паузой игры и F3+T на откате), снова рост до готового клона. Каждый шаг — строка
 * «mrtest step» в журнале; Claude читает журнал. /mrtest [скорость 1–16, по умолчанию 4] — запуск, /mrtest stop — стоп.
 * На время прогона включён журнал (debugLog) и ускорение машины; настройки потом возвращаются.
 * <p>
 * /mrtest dissolve [скорость] (5н-1, Антон 07.12: «Нужны автотесты»): клон сразу на коже, откат кожи вокселями без
 * питания — пауза игры, F3+T, выключенная настройка, отход, тени, возврат питания; потом гибель и распад до конца.
 * Каждый шаг сам проверяет итог (рисуется ли распад вокселями, отрываются ли воксели, замирает ли пыль на паузе, гаснет
 * ли после возврата питания, пересобираются ли сетки после F3+T) и останавливает прогон с причиной (FAILED); в конце —
 * строка «mrtest dissolve summary» с пиком пыли и временем кадра распада.
 */
public final class TestRun {

    private static final class Step {
        final String name;
        final boolean ownPause;
        /** Когда начать шаг (по облику машины на клиенте). */
        final BooleanSupplier when;
        final Runnable start;
        /** Сколько держать шаг, мс (0 — сразу дальше), и что сделать в конце. */
        final long holdMs;
        final Runnable end;
        /** Посередине выдержки (для проверок «до/после»), может быть null. */
        Runnable mid;

        Step(String name, BooleanSupplier when, Runnable start, long holdMs, Runnable end) {
            this.name = name;
            this.ownPause = name.contains("game paused"); // шаг сам открывает меню паузы и сам закрывает
            this.when = when;
            this.start = start;
            this.holdMs = holdMs;
            this.end = end;
        }

        Step mid(Runnable r) {
            mid = r;
            return this;
        }

        /**
         * После конечного снимка шага (может быть null): вернуть взгляд или игрока. В end это делать нельзя — конечный
         * снимок снимается кадром позже и выходил смазанным или мимо машины (прогон 32: снимки 15, 21, 60).
         */
        Runnable after;

        Step after(Runnable r) {
            after = r;
            return this;
        }

        /** Снимок экрана в конце шага (после проверок): имя файла без номера и расширения. */
        String shot;
        /** Ещё снимки по ходу шага: на этих долях выдержки (имя — с буквой a, b, c…). */
        float[] shotAt;
        int shotsDone;

        Step shots(String name, float... at) {
            shot = name;
            shotAt = at;
            return this;
        }

        Step shot(String name) {
            shot = name;
            return this;
        }

        /** Шаг, на который нужно смотреть Антону (12.12): полоска прогресса выделяется рамкой и строкой «СМОТРИ: …». */
        String look;

        Step look(String what) {
            look = what;
            return this;
        }
    }

    private static final long STEP_TIMEOUT_MS = 20 * 60 * 1000;

    private static List<Step> steps;
    private static int index;
    private static long stepStart, waitStart, runStart, pausedAt;
    /** Полоска прогресса (Антон 25.11): сколько пройдено, не убывает от дрожания роста. */
    private static float shown;
    /**
     * Самопроверка (Антон 25.11: «команда не самодостаточна и не выполняет проверку сама?»): место роста клона и когда
     * оно последний раз сдвигалось; рост стоит дольше STALL_MS без причины от шага — прогон останавливается с причиной.
     */
    private static float lastPlace = -1;
    private static long lastMove;
    private static final long STALL_MS = 30 * 1000;
    /** /mrtest dissolve: сколько ждать пересборки вокселей после F3+T (сама перезагрузка — несколько секунд). */
    private static final long RELOAD_WAIT_MS = 30 * 1000;
    private static boolean holding, midDone;
    /** Возврат взгляда прошлого шага ждёт, пока снимется его конечный снимок. */
    private static Runnable afterShot;
    /** /mrtest dissolve: режим, причина провала из проверки шага, замеры. */
    private static boolean dissolve, wasDissolve, lensOnly, wasLens, holoOnly, qualityOnly, dustOnly, loadOnly, destrOnly, skyOnly;
    /** /mrtest dissolve (5н-1+): сколько сеток было готово к началу прогона; предел худшего кадра распада, нс. */
    private static int builtStart, stageMark;
    private static final long WORST_FRAME_NS = 8_000_000;
    private static String fail;
    private static int peakRoll, peakDecay, spawnMark, builtMark, decaySpawn0, decayTicks, decayDrawn;
    private static double ageMark, clockMark;
    private static long clockMs;
    private static BlockPos pos;
    private static int dim;
    private static double homeX, homeY, homeZ;
    // настройки до прогона
    private static boolean wasLog, wasLed, wasLasers, wasShadows;
    private static int wasDensity = 100;
    private static long spanFrames, spanSum;
    private static int wasSpeed;
    private static int runSpeed;
    private static int rollMid;
    private static boolean wasHolo, wasFieldVolume, wasRipple;
    private static float decayLeft0;
    private static long decayTick0;
    /** Тест выключил шейдеры и ещё не вернул. */
    private static boolean shadersOff;
    private static boolean registered;

    private TestRun() {
    }

    /** ProxyClient.init: команда и тик клиента. */
    public static void register() {
        if (registered) {
            return;
        }
        registered = true;
        ClientCommandHandler.instance.registerCommand(new Command());
        MinecraftForge.EVENT_BUS.register(TestRun.class);
        TestBench.register();
    }

    private static final class Command extends CommandBase {
        @Override
        public String getName() {
            return "mrtest";
        }

        @Override
        public String getUsage(ICommandSender sender) {
            return "/mrtest [speed 1-16] | /mrtest dissolve [speed 1-16] | /mrtest lens | /mrtest holo | /mrtest quality | /mrtest dust | /mrtest destr | /mrtest load | /mrtest sky | /mrtest stop";
        }

        @Override
        public int getRequiredPermissionLevel() {
            return 0;
        }

        @Override
        public boolean checkPermission(MinecraftServer server, ICommandSender sender) {
            return true;
        }

        @Override
        public void execute(MinecraftServer server, ICommandSender sender, String[] args) {
            if (args.length > 0 && "stop".equals(args[0])) {
                if (steps == null && TestBench.busy()) {
                    boolean over = TestBench.resetting();
                    TestBench.restore(); // остановили ещё на подготовке или уже после сброса машины (пауза до снимка)
                    say(over ? "the test is already over: the player is back" : "stopped while preparing");
                    return;
                }
                finish("stopped by command");
                return;
            }
            int speed = 4;
            int a0 = 0;
            lensOnly = args.length > 0 && "lens".equals(args[0]);
            holoOnly = args.length > 0 && "holo".equals(args[0]);
            qualityOnly = args.length > 0 && "quality".equals(args[0]);
            dustOnly = args.length > 0 && "dust".equals(args[0]);
            skyOnly = args.length > 0 && "sky".equals(args[0]);
            loadOnly = skyOnly || args.length > 0 && "load".equals(args[0]);
            destrOnly = args.length > 0 && "destr".equals(args[0]);
            dissolve = lensOnly || holoOnly || qualityOnly || dustOnly || loadOnly || destrOnly || args.length > 0 && "dissolve".equals(args[0]);
            if (dissolve) {
                a0 = 1;
            }
            if (args.length > a0) {
                try {
                    speed = Math.max(1, Math.min(16, Integer.parseInt(args[a0])));
                } catch (NumberFormatException e) {
                    say(getUsage(sender));
                    return;
                }
            }
            if (dissolve) {
                speed = Math.min(speed, 4); // откат кожи с ~88 % должен пережить все шаги (при x4 ~53 с, шаги ~30 с); рост 1,5 с не успевает до готового
            }
            start(speed);
        }
    }

    private static void say(String text) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.player != null) {
            mc.player.sendMessage(new TextComponentString("[mrtest] " + text));
        }
    }

    /**
     * Пуск любого прогона: сначала общая подготовка (TestBench — машина находится или собирается, получает шаблон, игрок
     * встаёт на обычный ракурс), потом сам прогон. От игрока не нужно ничего (правило Антона 15.12).
     */
    private static void start(int speed) {
        Minecraft mc = Minecraft.getMinecraft();
        if (steps != null || TestBench.busy()) {
            say("already running, /mrtest stop to stop");
            return;
        }
        if (!mc.isIntegratedServerRunning() || mc.getIntegratedServer() == null) {
            say("single player only");
            return;
        }
        if (scenePlaced) {
            scene(false); // прошлый прогон оборвался посреди проверки F (вышли из мира): убрать своё стекло или забыть его
        }
        say("preparing the machine and the view...");
        TestBench.prepare(() -> begin(speed), why -> {
            RenderDebug.always(null, "mrtest NOT started: " + why);
            say("NOT started: " + why);
        });
    }

    private static void begin(int speed) {
        Minecraft mc = Minecraft.getMinecraft();
        pos = TestBench.pos();
        dim = TestBench.dim();
        TileReplicator te = machine();
        if (te == null || mc.player == null) {
            TestBench.restore();
            say("NOT started: the machine is gone");
            return;
        }
        // «дом» прогона — обычный ракурс у машины; на своё место игрока возвращает TestBench в конце
        homeX = TestBench.standX();
        homeY = TestBench.standY();
        homeZ = TestBench.standZ();
        viewMoved = false;
        wasLog = MRConfig.DEBUG.debugLog;
        wasSpeed = MRConfig.DEBUG.debugReplicatorSpeed;
        wasLed = MRConfig.PERFORMANCE.ledPrint;
        wasHolo = MRConfig.PERFORMANCE.hologram;
        wasFieldVolume = MRConfig.PERFORMANCE.fieldVolume;
        wasRipple = MRConfig.PERFORMANCE.fieldRipple;
        wasLens = MRConfig.PERFORMANCE.fieldLens;
        // 5н-7: преломление поля включено во всех прогонах — его цену и работу меряют шаги поля (строки «mrtest lens …»)
        MRConfig.PERFORMANCE.fieldLens = true;
        FieldLens.debugMode = 0;
        wasDensity = MRConfig.PERFORMANCE.matterParticles;
        wasQuality = MRConfig.PERFORMANCE.effectsQuality;
        wasDeploy = MRConfig.PERFORMANCE.deployAnimation;
        if (MRConfig.potato()) { // прогоны идут с открытой колбой; пресет вернётся в конце (пункты пресета тест выставляет сам)
            MRConfig.PERFORMANCE.effectsQuality = MRConfig.EffectsQuality.CUSTOM;
        }
        wasLasers = MRConfig.PERFORMANCE.laserProjectors;
        wasShadows = MRConfig.PERFORMANCE.cloneShadows;
        wasDissolve = MRConfig.PERFORMANCE.cloneDissolve;
        MRConfig.PERFORMANCE.cloneDissolve = true;
        fail = null;
        later = null;
        handTurned = false;
        peakRoll = peakDecay = decayTicks = decayDrawn = 0;
        CloneDissolve.dbgWorstNs = CloneDissolve.dbgSumNs = CloneDissolve.dbgFrames = 0;
        CloneDissolve.dbgReloadWorstNs = 0;
        CloneRenderer.dbgWorstNs = 0;
        CloneRenderer.dbgSlow = 0;
        CloneDissolve.dbgCpuNs = CloneDissolve.dbgMaxSliceNs = 0;
        CloneDissolve.dbgSlices = 0;
        CloneDissolve.dbgWorstWhat = "";
        builtStart = CloneDissolve.dbgBuilt;
        MRConfig.DEBUG.debugLog = true;
        MRConfig.DEBUG.debugReplicatorSpeed = runSpeed = speed;
        dlx.matterrebirth.mind.MRAdvancements.debugMute = true; // машины и клоны теста — не достижения игрока (как у /mrhud)
        shotNo = 0;
        shotRun = new java.text.SimpleDateFormat("yyyy-MM-dd_HH.mm.ss").format(new java.util.Date());
        steps = lensOnly ? planLens() : holoOnly ? planHolo() : qualityOnly ? planQuality() : dustOnly ? planDust() : destrOnly ? planDestr() : skyOnly ? planSky() : loadOnly ? planLoad() : dissolve ? planDissolve() : plan();
        index = 0;
        holding = false;
        waitStart = runStart = lastMove = System.currentTimeMillis();
        pausedAt = 0;
        shown = 0;
        lastPlace = -1;
        RenderDebug.always(te, "mrtest" + (lensOnly ? " lens" : holoOnly ? " holo" : qualityOnly ? " quality" : dustOnly ? " dust" : destrOnly ? " destr" : skyOnly ? " sky" : loadOnly ? " load" : dissolve ? " dissolve" : "") + " started: speed x" + speed + ", " + steps.size() + " steps, machine "
                + TestBench.note() + ", player at " + String.format(Locale.ROOT, "%.1f %.1f %.1f", homeX, homeY, homeZ) + ", config before: debugLog " + wasLog
                + ", ledPrint " + wasLed + ", laserProjectors " + wasLasers + ", cloneShadows " + wasShadows
                + ", detailDistance " + MRConfig.PERFORMANCE.detailDistance);
        say("started on " + pos.getX() + " " + pos.getY() + " " + pos.getZ() + ", speed x" + speed
                + ". The test holds the view itself; the run takes several minutes.");
    }

    private static TileReplicator machine() {
        World w = Minecraft.getMinecraft().world;
        TileEntity t = w != null && pos != null ? w.getTileEntity(pos) : null;
        return t instanceof TileReplicator ? (TileReplicator) t : null;
    }

    /** Шаг на сервере (в его потоке): TileReplicator.debugTest. */
    private static void server(String what) {
        MinecraftServer server = Minecraft.getMinecraft().getIntegratedServer();
        BlockPos p = pos;
        int d = dim;
        if (server == null) {
            return;
        }
        server.addScheduledTask(() -> {
            World w = server.getWorld(d);
            TileEntity t = w.getTileEntity(p);
            if (t instanceof TileReplicator) {
                ((TileReplicator) t).debugTest(what);
            }
        });
    }

    /** Переставить игрока (на сервере): отход дальше подробной отрисовки и обратно. Взгляд остаётся на машине. */
    private static void teleport(double x, double y, double z) {
        TestBench.teleport(x, y, z);
    }

    private static boolean at(int stage, float f) {
        TileReplicator te = machine();
        return te != null && te.getStage() == stage && te.getShownGrowth(1) >= f;
    }

    private static boolean light(BlockReplicator.Light l) {
        TileReplicator te = machine();
        return te != null && te.getLookLight() == l;
    }

    private static List<Step> plan() {
        List<Step> s = new ArrayList<>();
        Minecraft mc = Minecraft.getMinecraft();
        Runnable none = () -> {
        };
        s.add(new Step("deploy: unfolding as right after assembly, 8 s (5и)", () -> true, () -> server("deploy"), 8000, none));
        s.add(new Step("restart: clone from nerves, tank and storage full", () -> true, () -> server("restart"), 3000, none));
        s.add(new Step("grow: pause button 5 s at nerves 40%", () -> at(0, 0.4F), () -> server("pause"), 5000, () -> server("pause")));
        s.add(new Step("grow: game paused (Esc menu) 4 s at nerves 70%", () -> at(0, 0.7F),
                () -> mc.displayGuiScreen(new GuiIngameMenu()), 4000, () -> mc.displayGuiScreen(null)));
        s.add(new Step("grow: F3+T at vessels 40%", () -> at(1, 0.4F), mc::scheduleResourcesRefresh, 4000, none));
        s.add(new Step("grow: LED print off 5 s at organs 30%", () -> at(2, 0.3F),
                () -> MRConfig.PERFORMANCE.ledPrint = false, 5000, () -> MRConfig.PERFORMANCE.ledPrint = true));
        s.add(new Step("grow: laser projectors off 4 s at organs 60%", () -> at(2, 0.6F),
                () -> MRConfig.PERFORMANCE.laserProjectors = false, 4000, () -> MRConfig.PERFORMANCE.laserProjectors = true));
        s.add(new Step("grow: player 48 blocks away 5 s at skeleton 50% (beyond detail distance)", () -> at(3, 0.5F),
                () -> teleport(homeX + 48, homeY, homeZ), 5000, () -> teleport(homeX, homeY, homeZ)));
        s.add(new Step("grow: no UU from skeleton 90% until 4 s into muscles (need UU)", () -> at(3, 0.9F),
                () -> server("nouu"), 0, none));
        s.add(new Step("grow: need UU shown, hold 4 s", () -> light(BlockReplicator.Light.WAIT) || at(4, 0.05F), none, 4000,
                () -> server("uu")));
        s.add(new Step("grow: diapause (no input, storage at half) 6 s at muscles 30%", () -> at(4, 0.3F),
                () -> server("diapause"), 6000, () -> server("poweron")));
        s.add(new Step("grow: clone shadows on 5 s at muscles 50%", () -> at(4, 0.5F),
                () -> MRConfig.PERFORMANCE.cloneShadows = true, 5000, () -> MRConfig.PERFORMANCE.cloneShadows = wasShadows)); // после шага — как в настройках (26.11: шаги 12–16 шли без теней)
        s.add(new Step("rollback: power off at muscles 60%", () -> at(4, 0.6F), () -> server("poweroff"), 0, none));
        s.add(new Step("rollback: game paused (Esc menu) 4 s at skeleton", () -> machine() != null && machine().getStage() <= 3,
                () -> mc.displayGuiScreen(new GuiIngameMenu()), 4000, () -> mc.displayGuiScreen(null)));
        s.add(new Step("rollback: F3+T at organs", () -> machine() != null && machine().getStage() <= 2,
                mc::scheduleResourcesRefresh, 4000, none));
        s.add(new Step("rollback: down to nerves 50%, then power on", () -> {
            TileReplicator te = machine();
            return te != null && te.getStage() == 0 && te.getShownGrowth(1) <= 0.5F;
        }, () -> server("poweron"), 0, none));
        s.add(new Step("grow: to the ready clone", () -> machine() != null && machine().getStage() >= TileReplicator.STAGES,
                none, 5000, none));
        return s;
    }

    /** Проверка шага /mrtest dissolve: не выполнено — запомнить причину (onTick остановит прогон). */
    private static void expect(boolean ok, String why) {
        if (!ok && fail == null) {
            fail = why;
        }
    }

    /** Тело рисовалось вокселями не позже ms назад. */
    private static boolean drawn(long ms) {
        TileReplicator te = machine();
        long t = te == null ? 0 : CloneDissolve.debugLastDraw(te);
        return t > 0 && System.currentTimeMillis() - t <= ms;
    }

    /** Начало замера часов пыли (середина шага). */
    private static void clockMark() {
        TileReplicator te = machine();
        clockMark = te == null ? 0 : CloneDissolve.debugDustClock(te);
        clockMs = System.currentTimeMillis();
    }

    /**
     * Часы пыли идут вровень с настоящими (не медленнее 80 %): иначе пыль копится и не гаснет (07.12: проход теней
     * шейдерпака сбрасывал часы, пыль старела в разы медленнее). Пыль в воздухе всё время замера — откат идёт.
     */
    private static void clockCheck(String where) {
        TileReplicator te = machine();
        double ran = (te == null ? 0 : CloneDissolve.debugDustClock(te)) - clockMark;
        double real = (System.currentTimeMillis() - clockMs) / 1000.0;
        RenderDebug.always(te, String.format("mrtest dissolve: dust clock %.2f s of %.2f s real (%s), dust in air %d", ran, real, where, dust()));
        expect(ran >= 0.8 * real, String.format("dust ages too slowly (%s): %.2f s of %.2f s real", where, ran, real));
    }

    private static int dust() {
        TileReplicator te = machine();
        return te == null ? 0 : CloneDissolve.debugDust(te);
    }

    private static int stageSpawned() {
        TileReplicator te = machine();
        return te == null ? 0 : CloneDissolve.debugStageSpawned(te);
    }

    private static int spawned() {
        TileReplicator te = machine();
        return te == null ? 0 : CloneDissolve.debugSpawned(te);
    }

    private static int shotNo;
    private static String shotRun = "run";
    /** Снимок ждёт кадра без интерфейса: имя; каким был hideGUI до него. */
    private static String shotWait;
    private static boolean shotHid;
    /**
     * Сколько ближайших промежутков между кадрами не входят в замер /mrtest load: файл снимка пишется в главном потоке
     * (прогон 75: «кадры» 329–467 мс закрытой комнаты — это сам тест). Два: порядок onFrame и onFrameLoad не задан.
     */
    private static int shotSkip;
    /** Кадров снимков, не вошедших в окно замера. */
    private static int lShotSkipped;

    /**
     * Снимок всего экрана в screenshots/mrtest (Антон 05.12 и 12.12: визуал Claude смотрит по снимкам прогона; у
     * /mrtest dissolve их не было — свечение частиц роста 12.12 заметил Антон, а не журнал). Снимается следующий кадр,
     * нарисованный без интерфейса (F1): подсказка блока и уведомление «Клон погиб» закрывали верх камеры. Игра стоит,
     * пока пишется файл.
     */
    private static void shot(String name) {
        Minecraft mc = Minecraft.getMinecraft();
        if (shotWait != null) {
            RenderDebug.always(machine(), "mrtest shot " + shotWait + " skipped: the next one came first");
        } else {
            shotHid = mc.gameSettings.hideGUI;
        }
        shotWait = name;
        if (!name.contains("_hand") && !name.contains("_gui")) { // снимок с рукой: без интерфейса рука не рисуется; _gui — нужен сам интерфейс
            mc.gameSettings.hideGUI = true;
        }
    }

    /** Снимок общей подготовки (камера машины после сброса в конце теста) — в папку этого же прогона. */
    static void benchShot(String name) {
        shot(name);
    }

    /** Кадр без интерфейса нарисован — снять его и вернуть интерфейс. */
    @SubscribeEvent
    public static void onFrame(TickEvent.RenderTickEvent event) {
        if (event.phase == TickEvent.Phase.END && skyOnly) {
            long t = System.nanoTime();
            if (skyFrames < SKY_MS.length && skyLast != 0) {
                SKY_MS[skyFrames] = (t - skyLast) / 1e6F;
            }
            skyFrames += skyLast == 0 ? 0 : 1;
            skyLast = t;
        }
        if (event.phase != TickEvent.Phase.END || shotWait == null) {
            return;
        }
        String name = shotWait;
        shotWait = null;
        Minecraft mc = Minecraft.getMinecraft();
        mc.gameSettings.hideGUI = shotHid;
        long t0 = System.nanoTime();
        try {
            File dir = new File(new File(new File(mc.gameDir, "screenshots"), "mrtest"), shotRun); // у каждого прогона своя папка
            dir.mkdirs();
            File f = new File(dir, String.format("%02d_%s.png", ++shotNo, name));
            BufferedImage img = ScreenShotHelper.createScreenshot(mc.displayWidth, mc.displayHeight, mc.getFramebuffer());
            if (name.startsWith("room_") || name.startsWith("sky_")) {
                sky(name, img);
            }
            ImageIO.write(img, "png", f);
            TileReplicator te = machine();
            RenderDebug.always(te, "mrtest shot " + f.getName() + " (" + img.getWidth() + "x" + img.getHeight() + ", "
                    + (System.nanoTime() - t0) / 1_000_000L + " ms): dust in air " + dust() + ", matter particles in air "
                    + (te == null ? 0 : CloneDissolve.debugSeeds(te)) + ", folder " + dir);
        } catch (Exception e) {
            RenderDebug.always(machine(), "mrtest shot " + name + " failed: " + e);
        }
        shotSkip = 2;
    }

    /** 5н-4: итоги частиц роста машины (вылетело, встало на место, напечатано до прилёта, внутри напечатанного, без пути). */
    private static int[] grow() {
        TileReplicator te = machine();
        return te == null ? new int[8] : CloneDissolve.debugGrow(te);
    }

    private static int growMark;

    /** 5н-1: откат кожи и распад погибшего вокселями (раскадровка «Распад клона»). */
    private static List<Step> planDissolve() {
        List<Step> s = new ArrayList<>();
        Minecraft mc = Minecraft.getMinecraft();
        Runnable none = () -> {
        };
        // 5н-2: откат стадий 0–4 — воксели слоя, снятые обратной волной, улетают пылью по полю путей
        for (int n = 0; n < TileReplicator.STAGES - 1; n++) {
            int stage = n;
            // 5н-4: пока стадия растёт — частицы материи летят из излучателей на места печати (3 с: первая секунда уходит
            // на поле путей в фоне и на замер скорости фронта)
            // посреди стадии: частицы идут от обоих излучателей через всю камеру (у 85 % печать уже у кистей и ступней —
            // пути короткие, облака не видно; Антон 12.12: «совсем не дотягивает» до раскадровки)
            s.add(new Step("dissolve: clone at stage " + n + " 40%, growing 4 s", () -> true, () -> {
                server("poweron");
                server("grow" + stage);
            }, 4000, () -> {
                TileReplicator te = machine();
                RenderDebug.always(te, "mrtest dissolve: stage " + stage + " growth from 40%: matter particles in air " + (te == null ? 0 : CloneDissolve.debugSeeds(te)));
                expect(te != null && te.getStage() == stage, "clone is not at stage " + stage + ": stage " + (te == null ? -1 : te.getStage()));
            }).shots("stage" + n + "_mid", 0.5F, 0.6F, 0.7F, 0.8F, 0.9F));
            s.add(new Step("dissolve: clone at stage " + n + " 85%, growing 3 s", () -> true, () -> {
                growMark = grow()[0];
                server("poweron");
                server("stage" + stage);
            }, 3000, () -> {
                TileReplicator te = machine();
                int[] g = grow();
                RenderDebug.always(te, "mrtest dissolve: stage " + stage + " growth: matter particles flew in " + (g[0] - growMark)
                        + ", in air " + (te == null ? 0 : CloneDissolve.debugSeeds(te)) + "; total: reached place " + g[1]
                        + ", printed before arrival " + g[2] + ", inside printed " + g[3] + ", no way in " + g[4]);
                expect(te != null && te.getStage() == stage, "clone is not at stage " + stage + ": stage " + (te == null ? -1 : te.getStage()));
                expect(g[0] > growMark, "no matter particle flew in during growth of stage " + stage);
            }).shot("stage" + n + "_growth"));
            s.add(new Step("dissolve: power off, stage " + n + " rollback 5 s", () -> true, () -> {
                stageMark = stageSpawned();
                server("poweroff");
            }, 5000, () -> {
                TileReplicator te = machine();
                int made = stageSpawned() - stageMark;
                RenderDebug.always(te, "mrtest dissolve: stage " + stage + " rollback: voxels broke off " + made + ", no way out "
                        + (te == null ? 0 : CloneDissolve.debugStageHidden(te)) + " (total), dust in air " + dust());
                expect(light(BlockReplicator.Light.ROLLBACK), "no rollback of stage " + stage + " 5 s after power off");
                expect(te == null || CloneDissolve.debugSeeds(te) == 0, "matter particles of growth still in air during rollback of stage " + stage);
                expect(made > 0, "no voxel broke off during rollback of stage " + stage);
            }).shot("stage" + n + "_rollback"));
        }
        // 5н-4: кожа растёт тем же рельефом вокселей, что уходит при откате, частицы материи встают на места вокселей
        // Антон 12.12: густоту частиц сравнить в тесте по производительности — рост мышц с 40 % при 100, 200, 400 и 800 %
        // последняя пара — рост на обычной скорости машины (×1), как в игре: Антон 12.12 «полностью закрыть шаг» —
        // до этого рост из частиц смотрели и мерили только на скорости теста
        for (int[] run : new int[][]{{100, 0}, {200, 0}, {400, 0}, {800, 0}, {100, 1}}) {
            int d = run[0];
            boolean real = run[1] == 1;
            String label = real ? "normal speed x1, density " + d + "%" : "density " + d + "%";
            // сначала другая стадия: возврат той же стадии с ~48 % (или с отката) на 40 % отрисовщик принимает за откат
            // и откалывает тысячи вокселей разом (прогон 12.12: 3996 пылинок, кадр 9,66 мс — не из-за густоты)
            s.add(new Step("dissolve: clone to stage 3 before the density step", () -> true, () -> {
                server("poweron");
                server("grow3");
            }, 700, () -> { }));
            s.add(new Step(real ? "dissolve: growth at normal speed x1, muscles from 40%, growing 12 s"
                    : "dissolve: matter particle density " + d + "%, muscles from 40%, growing 6 s", () -> true, () -> {
                MRConfig.PERFORMANCE.matterParticles = d;
                if (real) {
                    MRConfig.DEBUG.debugReplicatorSpeed = 1;
                }
                server("poweron");
                server("grow4");
            }, real ? 12000 : 6000, () -> {
                TileReplicator te = machine();
                long n = Math.max(1, CloneDissolve.dbgFrames - spanFrames);
                RenderDebug.always(te, String.format(Locale.ROOT, "mrtest dissolve %s: matter particles in air %d (peak %d), dissolve frame avg %.3f ms, worst %.2f ms "
                                + "over %d frames (born %.3f ms, drawn %.3f ms per frame), %d particle quads per frame, GPU %.3f ms per frame (%d samples), game fps %d", label, te == null ? 0 : CloneDissolve.debugSeeds(te),
                        CloneDissolve.dbgSeedPeak, (CloneDissolve.dbgSumNs - spanSum) / 1e6 / n, CloneDissolve.dbgSpanWorstNs / 1e6, n,
                        CloneDissolve.dbgStageSumNs / 1e6 / n, CloneDissolve.dbgDrawSumNs / 1e6 / n, CloneDissolve.dbgQuads / n, CloneDissolve.dbgGpuNs / 1e6 / Math.max(1, CloneDissolve.dbgGpuN), CloneDissolve.dbgGpuN, Minecraft.getDebugFPS()));
                CloneDissolve.dbgGpuOn = false;
                MRConfig.PERFORMANCE.matterParticles = wasDensity;
                MRConfig.DEBUG.debugReplicatorSpeed = runSpeed;
                expect(te != null && CloneDissolve.debugSeeds(te) > 0, "no matter particles in air at " + label);
            }).mid(() -> { // замер — вторая половина шага: рой уже набрался
                spanFrames = CloneDissolve.dbgFrames;
                spanSum = CloneDissolve.dbgSumNs;
                CloneDissolve.dbgSpanWorstNs = CloneDissolve.dbgStageSumNs = CloneDissolve.dbgDrawSumNs = 0;
                CloneDissolve.dbgSeedPeak = 0;
                CloneDissolve.dbgQuads = 0;
                CloneDissolve.dbgGpuNs = 0;
                CloneDissolve.dbgGpuN = 0;
                CloneDissolve.dbgGpuOn = true;
            }).shots(real ? "normal_speed" : "density" + d, real ? new float[]{0.3F, 0.4F, 0.47F} : new float[]{0.4F, 0.47F}));
            if (real) {
                // Антон 12.12: откат шёл порциями с перерывами (слой печати снимался разом, раз в 7–20 с на обычной скорости) —
                // теперь слой крошится постепенно; проверка: пыль в воздухе и в середине, и в конце шага
                s.add(new Step("dissolve: power off, muscles rollback at normal speed x1, 14 s", () -> true, () -> {
                    MRConfig.DEBUG.debugReplicatorSpeed = 1;
                    stageMark = stageSpawned();
                    rollMid = -1;
                    server("poweroff");
                }, 14000, () -> {
                    TileReplicator te = machine();
                    RenderDebug.always(te, "mrtest dissolve rollback at normal speed x1: voxels broke off " + (stageSpawned() - stageMark)
                            + ", dust in air at half time " + rollMid + ", at the end " + dust());
                    MRConfig.DEBUG.debugReplicatorSpeed = runSpeed;
                    expect(light(BlockReplicator.Light.ROLLBACK), "no rollback at normal speed 14 s after power off");
                    expect(rollMid > 0 && dust() > 0, "rollback at normal speed goes in bursts: no dust in air at half time or at the end");
                }).mid(() -> rollMid = dust()).shots("normal_speed_rollback", 0.35F, 0.6F, 0.85F));
            } // снимки — до замера: запись файла останавливает игру
        }
        // 5н-5, 5н-13: поле удержания — формирование, удержание (замер), срыв «рваным фронтом», затягивание; затем то же
        // без шейдеров (Антон 12.12: выключатель шейдеров Actinium в тесте), шейдеры обратно, отпускание готового
        boolean pack = RenderReplicator.shaderPackInUse();
        fieldSteps(s, pack ? "shaders on" : "no shader pack", "");
        if (pack) {
            shaderSteps(s, false);
            fieldSteps(s, "shaders off", "_noshaders");
            shaderSteps(s, true);
        } else {
            RenderDebug.always(machine(), "mrtest field: no shader pack in use, steps without shaders skipped");
        }
        s.add(new Step("field: clone ready, the field lets it go, 1.8 s", () -> true, () -> server("ready"), 1800,
                () -> expect("releasing".equals(HoldField.debugState(machine())), "holding field is not releasing the ready clone: " + HoldField.debugState(machine())))
                .shots("field_release", 0.3F, 0.55F, 0.8F));
        s.add(new Step("field: released, 1.5 s", () -> true, none, 1500,
                () -> expect("off".equals(HoldField.debugState(machine())), "holding field still there 3.3 s after the clone became ready: " + HoldField.debugState(machine()))));
        s.add(new Step("dissolve: clone at skin 40%, growing 4 s", () -> true, () -> {
            server("poweron");
            server("grow5");
        }, 4000, () -> {
            TileReplicator te = machine();
            RenderDebug.always(te, "mrtest dissolve: skin growth from 40%: matter particles in air " + (te == null ? 0 : CloneDissolve.debugSeeds(te)));
            expect(drawn(1500), "growing skin is not drawn with voxels at 40% (setting on, player near)");
        }).shots("skin_mid", 0.5F, 0.6F, 0.7F, 0.8F, 0.9F));
        s.add(new Step("dissolve: clone at skin 85%, growing 3 s", () -> true, () -> {
            growMark = grow()[0];
            server("poweron");
            server("skin");
        }, 3000, () -> {
            TileReplicator te = machine();
            int[] g = grow();
            RenderDebug.always(te, "mrtest dissolve: skin growth: matter particles flew in " + (g[0] - growMark) + ", in air "
                    + (te == null ? 0 : CloneDissolve.debugSeeds(te)) + ", no way in " + g[4] + " (total)");
            expect(te != null && te.getStage() == TileReplicator.STAGES - 1, "clone is not at the skin stage: stage " + (te == null ? -1 : te.getStage()));
            expect(drawn(1500), "growing skin is not drawn with voxels (setting on, player near)");
            expect(g[0] > growMark, "no matter particle flew in during skin growth");
        }).shots("skin_growth", 0.25F, 0.4F));
        s.add(new Step("dissolve: power off, skin rollback 6 s", () -> true, () -> server("poweroff"), 6000, () -> {
            expect(light(BlockReplicator.Light.ROLLBACK), "no rollback 6 s after power off, light " + (machine() == null ? null : machine().getLookLight()));
            expect(drawn(1500), "skin rollback is not drawn with voxels (setting on, player near)");
            expect(spawned() > 0, "no voxel broke off during skin rollback");
            clockCheck("rollback");
        }).mid(TestRun::clockMark).shot("skin_rollback"));
        s.add(new Step("dissolve: game paused (Esc) 3 s during rollback", () -> true, () -> mc.displayGuiScreen(new GuiIngameMenu()), 3000,
                () -> {
                    TileReplicator te = machine();
                    double a = te == null ? 0 : CloneDissolve.debugAgeSum(te);
                    expect(Math.abs(a - ageMark) < 1e-6, String.format("dust moved while the game was paused: ages %.3f -> %.3f", ageMark, a));
                    mc.displayGuiScreen(null);
                }).mid(() -> {
                    TileReplicator te = machine();
                    ageMark = te == null ? 0 : CloneDissolve.debugAgeSum(te);
                    RenderDebug.always(te, "mrtest dissolve: dust in air while paused " + dust());
                }));
        // F3+T держит игру несколько секунд (у Антона ~6 с) без тиков и кадров: часы идут, а пересборки ещё нет —
        // поэтому не фиксированная выдержка, а ожидание пересборки и первой отрисовки (не дольше RELOAD_WAIT_MS)
        s.add(new Step("dissolve: F3+T during rollback", () -> true, () -> {
            builtMark = CloneDissolve.dbgBuilt;
            mc.scheduleResourcesRefresh();
        }, 0, none));
        s.add(new Step("dissolve: voxels rebuilt and drawn after F3+T, 2 s",
                () -> CloneDissolve.dbgBuilt > builtMark && drawn(300) || System.currentTimeMillis() - waitStart > RELOAD_WAIT_MS,
                () -> RenderDebug.always(machine(), "mrtest dissolve: redrawn " + (System.currentTimeMillis() - waitStart) + " ms after F3+T"),
                2000, () -> {
                    expect(CloneDissolve.dbgBuilt > builtMark, "voxel meshes were not rebuilt " + RELOAD_WAIT_MS / 1000 + " s after F3+T");
                    expect(drawn(1500), "voxels not drawn after F3+T");
                }));
        s.add(new Step("dissolve: setting 'voxel dissolve' off 4 s", () -> true, () -> MRConfig.PERFORMANCE.cloneDissolve = false, 4000,
                () -> {
                    expect(!drawn(3000), "voxels still drawn with the setting off");
                    MRConfig.PERFORMANCE.cloneDissolve = true;
                }));
        s.add(new Step("dissolve: player 48 blocks away 4 s (beyond detail distance)", () -> true, () -> teleport(homeX + 48, homeY, homeZ), 4000,
                () -> {
                    expect(!drawn(3000), "voxels drawn beyond detail distance");
                    teleport(homeX, homeY, homeZ);
                }));
        s.add(new Step("dissolve: clone shadows on 4 s", () -> drawn(300) || System.currentTimeMillis() - waitStart > 10000, () -> MRConfig.PERFORMANCE.cloneShadows = true, 4000, () -> {
            expect(drawn(1500), "voxels not drawn with clone shadows on");
            clockCheck("clone shadows on");
            MRConfig.PERFORMANCE.cloneShadows = wasShadows;
        }).mid(TestRun::clockMark));
        s.add(new Step("dissolve: power on 4 s: no new voxels break off, dust drains", () -> true, () -> server("poweron"), 4000, () -> {
            expect(spawned() == spawnMark, "voxels still break off 2-4 s after power returned: " + (spawned() - spawnMark));
            expect(dust() == 0, "dust still in air 4 s after power returned: " + dust());
        }).mid(() -> spawnMark = spawned()));
        s.add(new Step("dissolve: power off again 3 s", () -> true, () -> server("poweroff"), 3000, none));
        s.add(new Step("dissolve: clone dies, decay starts", () -> true, () -> {
            server("die");
            decaySpawn0 = -1;
        }, 2000, () -> expect(machine() != null && machine().isDecaying(), "decay did not start after the clone died")).shots("decay", 0.3F, 0.6F));
        s.add(new Step("decay: its own speed 2 s (natural: twice the growth time; with repeat: fast)", () -> true, () -> {
            decayLeft0 = machine() == null ? 0 : machine().getDecayLeft(0);
            decayTick0 = machine() == null ? 0 : machine().getWorld().getTotalWorldTime();
        }, 2000, () -> {
            TileReplicator te = machine();
            if (te == null) {
                return;
            }
            float left = te.getDecayLeft(0);
            long ticks = te.getWorld().getTotalWorldTime() - decayTick0;
            int speed = Math.max(1, MRConfig.DEBUG.debugReplicatorSpeed);
            double rate = te.getDecayRate(), want = rate * ticks * speed, grow = TileReplicator.getCloneGrowTicks();
            RenderDebug.always(te, String.format(Locale.ROOT, "mrtest decay speed: body left %.4f -> %.4f over %d ticks at machine speed x%d, %.6f of the body per tick = whole body in %.1f min "
                    + "(growth %.1f min: natural decay x2 = %.1f min, fast 1/20 = %.1f min)", decayLeft0, left, ticks, speed, rate, rate > 0 ? 1 / rate / 1200 : 0,
                    grow / 1200, grow / 1200 * 2, grow / 1200 / 20));
            expect(rate > 0 && Math.abs(decayLeft0 - left - want) <= Math.max(0.002, want * 0.25),
                    String.format(Locale.ROOT, "decay moved %.4f of the body in %d ticks, the rate says %.4f", decayLeft0 - left, ticks, want));
            double nat = TileReplicator.NATURAL_DECAY / grow, fast = TileReplicator.FAST_DECAY / grow;
            expect(Math.abs(rate - nat) < nat * 0.01 || Math.abs(rate - fast) < fast * 0.01, "decay rate is neither natural nor fast: " + rate);
            server("poweron"); // деструктору нужна энергия (2 × удержание); до этого места распад шёл без питания
            server("decayfast"); // дальше тест ждёт конца распада: естественный шёл бы два времени роста
        }));
        s.add(new Step("decay: the destructor takes the dead clone apart with two waves, 6 s", () -> true, none, 6000, () -> {
            TileReplicator te = machine();
            if (te != null) {
                RenderDebug.always(te, String.format(Locale.ROOT, "mrtest destructor on the dead clone: %.3f left, %.6f per tick, field %s, dust in air %d",
                        te.getDecayLeft(0), te.getDecayRate(), HoldField.debugState(te), dust()));
            }
        }).shots("decayfast", 0.2F, 0.5F, 0.75F).look("\u0434\u0435\u0441\u0442\u0440\u0443\u043A\u0442\u043E\u0440 \u0440\u0430\u0437\u0431\u0438\u0440\u0430\u0435\u0442 \u043F\u043E\u0433\u0438\u0431\u0448\u0435\u0433\u043E")); // 0,5 и 0,75 шага: осталось 0,8 и 0,7 тела — те же доли, что на снимках двух других тел
        s.add(windowStep("dead clone under the destructor", "window_dead"));
        s.add(new Step("dissolve: fast decay to the end, dust drains 4 s", () -> machine() != null && !machine().isDecaying(), none, 4000, () -> {
            int made = spawned() - Math.max(0, decaySpawn0);
            expect(decayTicks == 0 || decayDrawn >= decayTicks * 8 / 10,
                    "decay drawn with voxels only " + decayDrawn + " of " + decayTicks + " ticks");
            expect(made > 1000, "too few voxels broke off during decay: " + made);
            expect(dust() == 0, "dust still in air 4 s after decay: " + dust());
            // 5н-1+: сетки считаются в фоне и грузятся порциями — кадры с загрузкой больше не исключаются из замера
            expect(CloneDissolve.dbgBuilt > builtStart, "no voxel mesh became ready during the run");
            expect(grow()[3] == 0, "matter particles of growth were drawn inside printed voxels: " + grow()[3] + " particle-frames");
            expect(CloneDissolve.dbgWorstNs < WORST_FRAME_NS, String.format("dissolve frame worst over the %.0f ms limit: %s",
                    WORST_FRAME_NS / 1e6, CloneDissolve.dbgWorstWhat));
        }));
        // 5н-8 (часть 2) и 5н-9: корзина посреди роста — поле-деструктор, тело режется двумя волнами к поясу
        s.add(new Step("destructor: power on, muscles from 40%, growing 2 s", () -> true, () -> {
            server("poweron");
            server("grow4");
        }, 2000, () -> expect(machine() != null && machine().getStage() == 4 && !machine().isDecaying(), "the clone did not start growing muscles")));
        s.add(new Step("destructor: trash mid-growth, two waves take the body apart, 4 s", () -> true, () -> {
            server("trash");
            decayLeft0 = -1;
            HoldField.dbgReset();
            HoldField.dbgGpuOn = true;
            lensOn();
        }, 4000, () -> {
            lensLine("destructor", "dissolve");
            TileReplicator te = machine();
            int fn = Math.max(1, HoldField.dbgFrames);
            RenderDebug.always(te, String.format(Locale.ROOT, "mrtest destructor field: %.3f ms per frame (vertex colours, front and running stripes %.3f ms), worst %.2f ms "
                            + "over %d frames, GPU %.3f ms per frame (%d samples, " + HoldField.dbgGpuSpread() + "), edge vertices per frame %d", HoldField.dbgSumNs / 1e6 / fn, HoldField.dbgShadeNs / 1e6 / fn,
                    HoldField.dbgWorstNs / 1e6, HoldField.dbgFrames, HoldField.dbgGpuNs / 1e6 / Math.max(1, HoldField.dbgGpuN), HoldField.dbgGpuN,
                    HoldField.dbgEdgeSum / Math.max(1, HoldField.dbgEdgeFrames)));
            HoldField.dbgGpuOn = false;
            if (te == null) {
                return;
            }
            expect(te.isDecaying() && te.isDestroying(), "trash with power did not start the destructor: decaying " + te.isDecaying()
                    + ", destroying " + te.isDestroying() + ", status " + te.getStatus());
            expect(te.getBodyStage() == 4 && te.isTrashing() && !te.getPattern().isEmpty(),
                    "frozen body is stage " + te.getBodyStage() + ", trashing " + te.isTrashing());
            double grow = TileReplicator.getCloneGrowTicks(), fast = TileReplicator.FAST_DECAY / grow, rate = te.getDecayRate();
            RenderDebug.always(te, String.format(Locale.ROOT, "mrtest destructor: body %.3f of a whole at the trash, %.3f left, %.6f per tick "
                    + "(fast %.6f), %.0f EU/t, field %s, dust in air %d, light %s", te.getDecayFrom(), te.getDecayLeft(0), rate, fast,
                    te.euUseNow(), HoldField.debugState(te), dust(), te.getLookLight()));
            expect(Math.abs(rate - fast) < fast * 0.01, "destructor rate is not 20x growth: " + rate);
            expect(HoldField.debugState(te).startsWith("destroying"), "the field did not turn into the destructor: " + HoldField.debugState(te));
        }).shots("destructor", 0.15F, 0.35F, 0.57F, 0.85F, 0.95F).look("\u043A\u043E\u0440\u0437\u0438\u043D\u0430 \u043F\u043E\u0441\u0440\u0435\u0434\u0438 \u0440\u043E\u0441\u0442\u0430 \u2014 \u0434\u0435\u0441\u0442\u0440\u0443\u043A\u0442\u043E\u0440, \u0434\u0432\u0435 \u0432\u043E\u043B\u043D\u044B")); // 0,57 и 0,85 шага: осталось 0,8 и 0,7 от тела на момент корзины
        s.add(windowStep("body trashed mid-growth", "window_frozen"));
        s.add(new Step("destructor: power off 3 s — the field tears apart like the holding field, the rest crumbles by itself", () -> true, () -> {
            server("poweroff");
            CloneDissolve.dbgNatFrames = CloneDissolve.dbgNatDustFrames = CloneDissolve.dbgNatSum = CloneDissolve.dbgNatMax = CloneDissolve.dbgNatStall = 0;
        }, 3000, () -> {
            TileReplicator te = machine();
            if (te == null) {
                return;
            }
            double nat = TileReplicator.NATURAL_DECAY / TileReplicator.getCloneGrowTicks(), rate = te.getDecayRate();
            RenderDebug.always(te, String.format(Locale.ROOT, "mrtest destructor without power: %.3f left, %.6f per tick (natural %.6f), field %s, light %s; "
                    + "voxels broke off %d in %d frames, dust left in %d of them, most in one frame %d (after a stalled frame, e.g. a screenshot: %d)",
                    te.getDecayLeft(0), rate, nat, HoldField.debugState(te), te.getLookLight(), CloneDissolve.dbgNatSum, CloneDissolve.dbgNatFrames,
                    CloneDissolve.dbgNatDustFrames, CloneDissolve.dbgNatMax, CloneDissolve.dbgNatStall));
            // равномерно, без порций (Антон 12.12): раньше ключ из ~130 вокселей отрывался разом раз в ~2 с на скорости теста
            expect(CloneDissolve.dbgNatSum >= 6 && CloneDissolve.dbgNatMax <= 12 && CloneDissolve.dbgNatDustFrames * 6 >= CloneDissolve.dbgNatSum,
                    "without power the body must crumble evenly, voxel by voxel: " + CloneDissolve.dbgNatSum + " voxels, most in one frame "
                            + CloneDissolve.dbgNatMax + ", frames with dust " + CloneDissolve.dbgNatDustFrames);
            expect(te.isDecaying() && !te.isDestroying() && Math.abs(rate - nat) < nat * 0.01,
                    "without power the body must crumble at the natural rate: destroying " + te.isDestroying() + ", rate " + rate);
        }).shots("destructor_nopower", 0.1F, 0.27F, 0.6F).look("\u043F\u0438\u0442\u0430\u043D\u0438\u0435 \u043F\u0440\u043E\u043F\u0430\u043B\u043E \u2014 \u0441\u0440\u044B\u0432 \u043F\u043E\u043B\u044F-\u0434\u0435\u0441\u0442\u0440\u0443\u043A\u0442\u043E\u0440\u0430, \u0442\u0435\u043B\u043E \u043A\u0440\u043E\u0448\u0438\u0442\u0441\u044F \u0441\u0430\u043C\u043E")); // срыв поля: 0,3 и 0,8 с после отключения; потом поля нет
        s.add(new Step("destructor: power back — the waves go on, 2 s", () -> true, () -> server("poweron"), 2000, () -> {
            TileReplicator te = machine();
            expect(te != null && (!te.isDecaying() || te.isDestroying()), "the destructor did not come back with power");
        }).shots("destructor_back", 0.5F).look("\u043F\u0438\u0442\u0430\u043D\u0438\u0435 \u0432\u0435\u0440\u043D\u0443\u043B\u043E\u0441\u044C \u2014 \u0434\u0435\u0441\u0442\u0440\u0443\u043A\u0442\u043E\u0440 \u043F\u043E\u043B\u043E\u0441\u043E\u0439"));
        s.add(new Step("destructor: the body is gone, the pattern is removed, dust drains 4 s", () -> machine() != null && !machine().isDecaying(), none, 4000, () -> {
            TileReplicator te = machine();
            if (te == null) {
                return;
            }
            RenderDebug.always(te, String.format(Locale.ROOT, "mrtest destructor end: pattern %s, stage %d, status %s, dust in air %d, dissolve frame worst %.2f ms",
                    te.getPattern().isEmpty() ? "removed" : "still there", te.getStage(), te.getStatus(), dust(), CloneDissolve.dbgWorstNs / 1e6));
            expect(te.getPattern().isEmpty(), "the trash did not remove the pattern after the disassembly");
            expect(dust() == 0, "dust still in air 4 s after the disassembly: " + dust());
            expect(CloneDissolve.dbgWorstNs < WORST_FRAME_NS, String.format("dissolve frame worst over the %.0f ms limit: %s",
                    WORST_FRAME_NS / 1e6, CloneDissolve.dbgWorstWhat));
            server("pattern"); // машина теста остаётся с шаблоном — следующий прогон начнётся как обычно
        }).shots("destructor_end", 0.1F));
        // целый готовый клон под корзиной: две волны по коже, в окне — то же
        s.add(new Step("destructor: a ready clone, 2 s", () -> machine() != null && !machine().getPattern().isEmpty(), () -> {
            server("poweron");
            server("ready");
        }, 2000, none));
        s.add(new Step("destructor: trash on the ready clone, two waves over the skin, 5 s", () -> true, () -> server("trash"), 5000, () -> {
            TileReplicator te = machine();
            if (te == null) {
                return;
            }
            RenderDebug.always(te, String.format(Locale.ROOT, "mrtest destructor on the ready clone: body %.3f at the trash, %.3f left, frozen stage %d, field %s, drawn '%s'",
                    te.getDecayFrom(), te.getDecayLeft(0), te.getBodyStage(), HoldField.debugState(te), CloneRenderer.dbgBranchWorld));
            expect(te.isTrashing() && te.isDestroying(), "the trash did not start the destructor on the ready clone");
            expect("whole clone waves".equals(CloneRenderer.dbgBranchWorld), "the ready clone is not taken apart by two waves: " + CloneRenderer.dbgBranchWorld);
        }).shots("trash_ready", 0.3F, 0.6F, 0.9F).look("\u043A\u043E\u0440\u0437\u0438\u043D\u0430 \u043D\u0430 \u0433\u043E\u0442\u043E\u0432\u043E\u043C \u043A\u043B\u043E\u043D\u0435")); // 0,6 и 0,9 шага: осталось 0,8 и 0,7 тела
        s.add(windowStep("ready clone under the trash", "window_ready"));
        s.add(new Step("destructor: the two waves meet at the belt, 1 s", () -> machine() != null && (!machine().isDecaying()
                || machine().getDecayLeft(0) <= 0.06F * machine().getDecayFrom()), none, 1000, none).shots("destructor_meet", 0.2F, 0.5F, 0.8F).look("\u0432\u043E\u043B\u043D\u044B \u0441\u0445\u043E\u0434\u044F\u0442\u0441\u044F \u043D\u0430 \u043F\u043E\u044F\u0441\u0435, \u0432\u0441\u043F\u044B\u0448\u043A\u0430"));
        s.add(new Step("destructor: the ready clone is gone, dust drains 3 s", () -> machine() != null && !machine().isDecaying(), none, 3000, () -> {
            TileReplicator te = machine();
            expect(te != null && te.getPattern().isEmpty(), "the trash did not remove the pattern after the ready clone");
            server("pattern");
        }));
        return s;
    }

    /** Открыть окно машины, как правым щелчком (сервер открывает его игроку). */
    private static void openWindow() {
        MinecraftServer server = Minecraft.getMinecraft().getIntegratedServer();
        BlockPos p = pos;
        if (server == null || p == null) {
            return;
        }
        server.addScheduledTask(() -> {
            for (net.minecraft.entity.player.EntityPlayerMP pl : server.getPlayerList().getPlayers()) {
                pl.openGui(dlx.matterrebirth.MatterRebirth.instance, dlx.matterrebirth.inventory.MRGuiHandler.REPLICATOR, pl.world, p.getX(), p.getY(), p.getZ());
                break;
            }
        });
    }

    /**
     * Шаг «окно машины во время разборки» (Антон 12.12: окно показывало тело целым, пока камера его резала; «что мешает
     * доработать тест?»): окно открыто 1,5 с, снимок, в журнал — ветка отрисовки и доля тела в окне и в камере.
     */
    private static Step windowStep(String what, String shot) {
        return new Step("window: " + what + " — the machine window shows the same disassembly as the chamber, 1.5 s", () -> true, () -> {
            CloneRenderer.dbgBranchGui = "not drawn";
            openWindow();
        }, 1500, () -> {
            Minecraft mc = Minecraft.getMinecraft();
            TileReplicator te = machine();
            boolean open = mc.currentScreen instanceof GuiReplicator;
            String gui = CloneRenderer.dbgBranchGui, world = CloneRenderer.dbgBranchWorld;
            RenderDebug.always(te, String.format(Locale.ROOT, "mrtest window (%s): window %s, in the window '%s' with %.3f of the body, in the chamber '%s' with %.3f",
                    what, open ? "open" : "NOT open", gui, CloneRenderer.dbgWavesGui, world, CloneRenderer.dbgWavesWorld));
            if (mc.player != null && open) {
                mc.player.closeScreen();
            }
            expect(open, "the machine window did not open (" + what + ")");
            expect(gui.equals(world) && !gui.equals("plain") && !gui.equals("growth"),
                    "the window draws the disassembly differently from the chamber (" + what + "): window '" + gui + "', chamber '" + world + "'");
            expect(Math.abs(CloneRenderer.dbgWavesGui - CloneRenderer.dbgWavesWorld) < 0.02F, "the window and the chamber show a different share of the body (" + what + ")");
        }).shots(shot, 0.5F, 0.9F);
    }

    /** Шаги: выключить шейдеры Actinium (on = false) или вернуть их, и дождаться перерисовки мира. */
    private static void shaderSteps(List<Step> s, boolean on) {
        Runnable none = () -> {
        };
        if (!on) {
            s.add(new Step("field: shaders off", () -> true, () -> {
                CloneDissolve.quiet(15000);
                shadersOff = RenderReplicator.setShaders(false);
                expect(shadersOff, "could not turn the shaders off (IrisApi config)");
            }, 0, none));
            s.add(new Step("field: world redrawn without shaders, 2 s",
                    () -> !RenderReplicator.shaderPackInUse() && System.currentTimeMillis() - waitStart > 3000 || System.currentTimeMillis() - waitStart > RELOAD_WAIT_MS,
                    () -> {
                        RenderDebug.always(machine(), "mrtest field: shaders off after " + (System.currentTimeMillis() - waitStart) + " ms");
                        CloneDissolve.quiet(3000);
                    }, 2000, () -> expect(!RenderReplicator.shaderPackInUse(), "shader pack still in use after the toggle")));
            return;
        }
        s.add(new Step("field: shaders back on", () -> true, () -> {
            CloneDissolve.quiet(15000);
            boolean ok = RenderReplicator.setShaders(true);
            shadersOff = !ok;
            expect(ok, "could not turn the shaders back on (IrisApi config) - turn them on by hand");
        }, 0, none));
        s.add(new Step("field: world redrawn with shaders, 2 s",
                () -> RenderReplicator.shaderPackInUse() && System.currentTimeMillis() - waitStart > 3000 || System.currentTimeMillis() - waitStart > RELOAD_WAIT_MS,
                () -> {
                    RenderDebug.always(machine(), "mrtest field: shaders on after " + (System.currentTimeMillis() - waitStart) + " ms");
                    CloneDissolve.quiet(3000);
                }, 2000, () -> expect(RenderReplicator.shaderPackInUse(), "shader pack is not in use after turning the shaders back on")));
    }

    /**
     * 5н-10: вид поля «Голограмма» (контур и сетка) с тем же поведением, что у объёмного поля. Тот же ход состояний,
     * что в lensSteps: формирование, удержание (замер), срыв, затягивание, отпускание, рост заново, корзина — деструктор.
     */
    private static List<Step> planHolo() {
        List<Step> s = new ArrayList<>();
        boolean pack = RenderReplicator.shaderPackInUse();
        holoSteps(s, pack ? "shaders on" : "no shader pack", "");
        if (pack) {
            shaderSteps(s, false);
            holoSteps(s, "shaders off", "_noshaders");
            shaderSteps(s, true);
        } else {
            RenderDebug.always(machine(), "mrtest holo: no shader pack in use, one pass only");
        }
        return s;
    }

    private static void holoLine(String what, String mode) {
        int n = Math.max(1, BirthEffects.dbgFrames);
        RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest hologram %s (%s): %.3f ms per frame over %d frames, grid segments per frame %d, field state %s",
                what, mode, BirthEffects.dbgNs / 1e6 / n, BirthEffects.dbgFrames, BirthEffects.dbgGridSegs / n, HoldField.debugState(machine())));
        if (BirthEffects.dbgFrames == 0) {
            expect(false, "the hologram was not drawn while " + what + " (" + mode + ")");
        }
    }

    private static void holoMark() {
        BirthEffects.dbgNs = 0;
        BirthEffects.dbgFrames = BirthEffects.dbgGridSegs = 0;
    }

    private static void holoSteps(List<Step> s, String mode, String tag) {
        Runnable none = () -> {
        };
        BooleanSupplier idle = () -> machine() != null && !machine().isDecaying() && !machine().getPattern().isEmpty();
        // прогон 40: тело после grow4 появлялось через ~3 с (строятся сетки стадии), и снимки формирования шли с пустой
        // камерой — сначала тело, потом формирование поля
        s.add(new Step("hologram (" + mode + "): power on, muscles from 40%, the body appears, 3.5 s", idle, () -> {
            MRConfig.PERFORMANCE.hologram = true;
            MRConfig.PERFORMANCE.fieldVolume = false;
            MRConfig.PERFORMANCE.fieldRipple = false;
            server("poweron");
            server("grow4");
        }, 3500, none));
        s.add(new Step("hologram (" + mode + "): the field forms, 4.5 s", () -> true, () -> {
            HoldField.debugForm(machine());
            holoMark();
        }, 4500, () -> {
            holoLine("forming", mode);
            expect("holding".equals(HoldField.debugState(machine())), "hologram view: the field is not holding 4.5 s after power on (" + mode + "): " + HoldField.debugState(machine()));
        }).shots("holo_form" + tag, 0.093F, 0.173F, 0.253F, 0.333F, 0.413F).look("\u0432\u0438\u0434 \u00AB\u0413\u043E\u043B\u043E\u0433\u0440\u0430\u043C\u043C\u0430\u00BB: \u043A\u043E\u043D\u0442\u0443\u0440 \u0444\u043E\u0440\u043C\u0438\u0440\u0443\u0435\u0442\u0441\u044F \u043E\u0442 \u0438\u0437\u043B\u0443\u0447\u0430\u0442\u0435\u043B\u0435\u0439 \u043A \u043F\u043E\u044F\u0441\u0443, \u0441\u0435\u0442\u043A\u0430 \u0441\u0432\u0435\u0442\u0438\u0442\u0441\u044F \u0442\u043E\u043B\u044C\u043A\u043E \u043D\u0430 \u043A\u0440\u043E\u043C\u043A\u0435"));
        s.add(new Step("hologram (" + mode + "): holding while the muscles are printed, measuring 3 s", () -> true, TestRun::holoMark, 3000,
                () -> holoLine("holding", mode)).shots("holo_hold" + tag, 0.5F).look("\u0433\u043E\u043B\u043E\u0433\u0440\u0430\u043C\u043C\u0430 \u0434\u0435\u0440\u0436\u0438\u0442: \u0441\u0435\u0442\u043A\u0430 \u0442\u043E\u043B\u044C\u043A\u043E \u043F\u043E\u043B\u043E\u0441\u043E\u0439 \u0443 \u0444\u0440\u043E\u043D\u0442\u0430 \u043F\u0435\u0447\u0430\u0442\u0438, \u0444\u043E\u043D\u043E\u043C \u043A\u043E\u043D\u0442\u0443\u0440"));
        s.add(new Step("hologram (" + mode + "): power off, the field collapses, 1.6 s", () -> true, () -> {
            holoMark();
            server("poweroff");
        }, 1600, () -> {
            holoLine("collapsing", mode);
            expect(HoldField.debugState(machine()).startsWith("collaps"), "hologram view: the field is not collapsing 1.6 s after power off (" + mode + "): " + HoldField.debugState(machine()));
        }).shots("holo_collapse" + tag, 0.15F, 0.35F, 0.55F, 0.75F, 0.95F).look("\u0433\u043E\u043B\u043E\u0433\u0440\u0430\u043C\u043C\u0430: \u0441\u0440\u044B\u0432 \u0440\u0432\u0430\u043D\u044B\u043C \u0444\u0440\u043E\u043D\u0442\u043E\u043C \u043E\u0442 \u043F\u043E\u044F\u0441\u0430, \u043C\u0435\u0440\u0446\u0430\u043D\u0438\u0435 \u043A\u043E\u043D\u0442\u0443\u0440\u0430"));
        s.add(new Step("hologram (" + mode + "): power back in the middle of the collapse, holes heal, 5 s", () -> true, () -> {
            holoMark();
            server("poweron");
        }, 5000, () -> {
            holoLine("healing", mode);
            expect("holding".equals(HoldField.debugState(machine())), "hologram view: the field did not heal 5 s after power returned (" + mode + "): " + HoldField.debugState(machine()));
        }).shots("holo_heal" + tag, 0.056F, 0.14F, 0.245F));
        s.add(new Step("hologram (" + mode + "): clone ready, the field lets it go, 1.8 s", () -> true, () -> {
            holoMark();
            server("ready");
        }, 1800, () -> {
            holoLine("releasing", mode);
            expect("releasing".equals(HoldField.debugState(machine())), "hologram view: the field is not releasing the ready clone (" + mode + "): " + HoldField.debugState(machine()));
        }).shots("holo_release" + tag, 0.3F, 0.55F, 0.8F).look("\u0433\u043E\u043B\u043E\u0433\u0440\u0430\u043C\u043C\u0430 \u043E\u0442\u043F\u0443\u0441\u043A\u0430\u0435\u0442 \u0433\u043E\u0442\u043E\u0432\u043E\u0433\u043E \u043A\u043B\u043E\u043D\u0430"));
        s.add(new Step("hologram (" + mode + "): released, 1.5 s", () -> true, none, 1500,
                () -> expect("off".equals(HoldField.debugState(machine())), "hologram view: the field is still there 3.3 s after the clone became ready (" + mode + "): " + HoldField.debugState(machine()))));
        s.add(new Step("hologram (" + mode + "): muscles from 40% again, growing 2.5 s", idle, () -> {
            server("poweron");
            server("grow4");
        }, 2500, none));
        s.add(new Step("hologram (" + mode + "): trash in the middle of growth, the destructor waves, 4 s", () -> true, () -> {
            holoMark();
            server("trash");
        }, 4000, () -> holoLine("destructor", mode)).shots("holo_destructor" + tag, 0.15F, 0.3F, 0.57F, 0.85F).look("\u0433\u043E\u043B\u043E\u0433\u0440\u0430\u043C\u043C\u0430: \u0432\u043E\u043B\u043D\u044B \u0434\u0435\u0441\u0442\u0440\u0443\u043A\u0442\u043E\u0440\u0430 \u0438\u0434\u0443\u0442 \u043E\u0442 \u0438\u0437\u043B\u0443\u0447\u0430\u0442\u0435\u043B\u0435\u0439, \u043F\u0435\u0440\u0435\u0434 \u0444\u0440\u043E\u043D\u0442\u043E\u043C \u0431\u0435\u0433\u0443\u0442 \u043F\u043E\u043B\u043E\u0441\u044B \u0441\u0435\u0442\u043A\u0438"));
        s.add(new Step("hologram (" + mode + "): the body is gone", () -> machine() != null && !machine().isDecaying(), none, 1000, () -> {
            MRConfig.PERFORMANCE.fieldVolume = true;
            server("pattern");
        }));
    }

    // --- 5н-11: пресеты «Качество эффектов» ---

    private static MRConfig.EffectsQuality wasQuality = MRConfig.EffectsQuality.HIGH;
    private static boolean wasDeploy = true;
    private static long qNs, qOrderNs;
    private static int qFrames, qPotato;

    private static void quality(MRConfig.EffectsQuality q) {
        MRConfig.PERFORMANCE.effectsQuality = q;
        MRConfig.applyPreset(q);
    }

    /**
     * Время отрисовки машины по кадрам ЭКРАНА: отрисовщик заходит и в проход теней шейдерпака, поэтому «на заход»
     * с паком выходило заниженным (прогон 42). Здесь — сумма всех заходов и точки FieldOrder за один кадр экрана.
     */
    private static final int[] Q_DT = new int[4096];
    private static int qN;
    private static long qLast;
    private static boolean qSampling;

    @SubscribeEvent
    public static void onFrameQuality(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.END || !qSampling) {
            return;
        }
        long now = RenderReplicator.dbgNs + FieldOrder.dbgNs, d = now - qLast;
        qLast = now;
        if (d >= 0 && qN < Q_DT.length) {
            Q_DT[qN++] = (int) Math.min(d, Integer.MAX_VALUE);
        }
    }

    private static void qualityMark() {
        qNs = RenderReplicator.dbgNs;
        qOrderNs = FieldOrder.dbgNs;
        qFrames = RenderReplicator.dbgFrames;
        qPotato = RenderReplicator.dbgPotatoFrames;
        qN = 0;
        qLast = qNs + qOrderNs;
        qSampling = true;
    }

    private static void qualityLine(String what, String mode) {
        qSampling = false;
        int n = RenderReplicator.dbgFrames - qFrames, fr = qN;
        int[] a = java.util.Arrays.copyOf(Q_DT, fr);
        java.util.Arrays.sort(a);
        MRConfig.Performance p = MRConfig.PERFORMANCE;
        RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest quality %s (%s): machine drawing per screen frame average %.3f, median %.3f, worst %.3f ms over %d screen frames "
                        + "(%d passes of the renderer, the shadow pass included; CPU side: the renderer in all passes plus glows and lens at their point in the frame), "
                        + "passes with the closed chamber %d; cloneDissolve %s, matterParticles %d, fieldVolume %s, fieldRipple %s, "
                        + "fieldLens %s, deployAnimation %s, field state %s",
                what, mode, fr == 0 ? 0 : (RenderReplicator.dbgNs - qNs + FieldOrder.dbgNs - qOrderNs) / 1e6 / fr, fr == 0 ? 0 : a[fr / 2] / 1e6, fr == 0 ? 0 : a[fr - 1] / 1e6, fr,
                n, RenderReplicator.dbgPotatoFrames - qPotato,
                p.cloneDissolve, p.matterParticles, p.fieldVolume, p.fieldRipple, p.fieldLens, p.deployAnimation, HoldField.debugState(machine())));
    }

    /** Пресет ↔ пункты без окна: набор совпадает сам с собой, правка пункта включает «Своё», выбор набора расставляет пункты, наборы с голограммой не трогают рябь и преломление. Файл настроек не пишется. */
    private static void qualityLogic() {
        MRConfig.Performance p = MRConfig.PERFORMANCE;
        StringBuilder log = new StringBuilder();
        for (MRConfig.EffectsQuality q : MRConfig.EffectsQuality.values()) {
            if (q == MRConfig.EffectsQuality.CUSTOM) {
                continue;
            }
            quality(q);
            expect(MRConfig.matches(q), "quality: preset " + q + " does not match its own values");
            log.append(q).append(" [dissolve ").append(p.cloneDissolve).append(", particles ").append(p.matterParticles).append(", volume ").append(p.fieldVolume)
                    .append(", ripple ").append(p.fieldRipple).append(", lens ").append(p.fieldLens).append(", deploy ").append(p.deployAnimation).append("] ");
        }
        MRConfig.settleQuality(); // сейчас HIGH: запомнить
        p.fieldLens = false; // правка пункта вручную
        boolean a = MRConfig.settleQuality() && p.effectsQuality == MRConfig.EffectsQuality.CUSTOM;
        expect(a, "quality: a hand-changed option did not switch the preset to CUSTOM: " + p.effectsQuality);
        p.effectsQuality = MRConfig.EffectsQuality.MEDIUM; // выбор набора
        boolean b = MRConfig.settleQuality() && MRConfig.matches(MRConfig.EffectsQuality.MEDIUM) && p.matterParticles == 25 && !p.fieldLens && p.fieldRipple;
        expect(b, "quality: choosing MEDIUM did not set its options");
        p.fieldLens = true; // значение игрока; набор с голограммой его не трогает
        p.effectsQuality = MRConfig.EffectsQuality.LOW;
        boolean c = MRConfig.settleQuality() && p.effectsQuality == MRConfig.EffectsQuality.LOW && !p.fieldVolume && p.fieldLens && p.fieldRipple && p.matterParticles == 0;
        expect(c, "quality: choosing LOW must set the hologram look and keep ripple and refraction values");
        quality(MRConfig.EffectsQuality.HIGH);
        MRConfig.settleQuality();
        RenderDebug.always(machine(), "mrtest quality logic: presets " + log + "| hand change -> CUSTOM " + a + ", choose MEDIUM -> options set " + b
                + ", choose LOW keeps ripple and refraction " + c);
    }

    private static QualityEntry qEntry(net.minecraftforge.fml.client.config.GuiConfig g, String name) {
        for (net.minecraftforge.fml.client.config.GuiConfigEntries.IConfigEntry e : g.entryList.listEntries) {
            if (e instanceof QualityEntry && name.equals(e.getName())) {
                return (QualityEntry) e;
            }
        }
        return null;
    }

    private static void qPress(QualityEntry e, String until) {
        for (int i = 0; i < 8 && !until.equals(e.getCurrentValue()); i++) {
            e.valueButtonPressed(0);
        }
    }

    /** Окно настроек «Производительность»: то же самое щелчками по пунктам; окно закрывается без сохранения. */
    private static void qualityWindow() {
        if (!(Minecraft.getMinecraft().currentScreen instanceof net.minecraftforge.fml.client.config.GuiConfig)) {
            expect(false, "quality: the settings window is not open: " + Minecraft.getMinecraft().currentScreen);
            return;
        }
        net.minecraftforge.fml.client.config.GuiConfig g = (net.minecraftforge.fml.client.config.GuiConfig) Minecraft.getMinecraft().currentScreen;
        StringBuilder order = new StringBuilder();
        for (net.minecraftforge.fml.client.config.GuiConfigEntries.IConfigEntry e : g.entryList.listEntries) {
            order.append(order.length() == 0 ? "" : ",").append(e.getName());
        }
        QualityEntry q = qEntry(g, "effectsQuality"), vol = qEntry(g, "fieldVolume"), rip = qEntry(g, "fieldRipple"), lens = qEntry(g, "fieldLens"),
                dis = qEntry(g, "cloneDissolve"), par = qEntry(g, "matterParticles"), dep = qEntry(g, "deployAnimation");
        if (q == null || vol == null || rip == null || lens == null || dis == null || par == null || dep == null) {
            expect(false, "quality: the settings window has no effects quality entries (order " + order + ")");
            return;
        }
        qPress(q, "POTATO");
        boolean potato = "false".equals(vol.getCurrentValue()) && "false".equals(dis.getCurrentValue()) && "0".equals(par.getCurrentValue())
                && "false".equals(dep.getCurrentValue()) && !rip.enabled() && !lens.enabled();
        expect(potato, "quality window: POTATO did not set the options or ripple/refraction are not greyed out");
        qPress(q, "HIGH");
        boolean high = "true".equals(vol.getCurrentValue()) && "true".equals(dis.getCurrentValue()) && "100".equals(par.getCurrentValue())
                && "true".equals(lens.getCurrentValue()) && "true".equals(rip.getCurrentValue()) && rip.enabled() && lens.enabled();
        expect(high, "quality window: HIGH did not set the options");
        lens.valueButtonPressed(0);
        boolean custom = "CUSTOM".equals(q.getCurrentValue()) && "false".equals(lens.getCurrentValue());
        expect(custom, "quality window: changing an option did not switch the preset to CUSTOM: " + q.getCurrentValue());
        vol.valueButtonPressed(0);
        boolean grey = "false".equals(vol.getCurrentValue()) && !rip.enabled() && !lens.enabled() && "true".equals(rip.getCurrentValue());
        expect(grey, "quality window: with the hologram look ripple and refraction must be greyed out and keep their values");
        RenderDebug.always(machine(), "mrtest quality window: order " + order + "; POTATO sets options " + potato + ", HIGH sets options " + high
                + ", option change -> CUSTOM " + custom + ", hologram look greys ripple and refraction " + grey);
    }

    // =================================================================================================================
    // 5н-Т: большой тест нагрузки — десятки машин одновременно (/mrtest load)
    // =================================================================================================================

    private static final int LOAD_COLS = 7, LOAD_ROWS = 5, LOAD_STEP = 3;
    private static final int[] L_MOD = new int[8192], L_FRAME = new int[8192];
    private static int lN, lPasses0, lOrderFrames0, lOrderJobs0, lLensFrames0, lLensEntries0;
    private static long lLastMod, lLastT;
    private static final long[] L_PART0 = new long[RenderReplicator.PART.length + 15];
    private static int lWarm0, lGpuJobs0;
    private static long lGpuNs0, lLists0, lDraws0, lQuads0;
    private static final long[] L_LISTS0 = new long[RenderReplicator.PART_LISTS.length], L_DRAWS0 = new long[RenderReplicator.PART_DRAWS.length];
    private static final long[] L_SRC0 = new long[RenderDebug.SRC_SUM.length];
    /** Худший кадр окна по частям: счётчики частей на конец прошлого кадра, части худшего кадра, сборщик мусора. */
    private static long[] lPrev = new long[L_PART0.length], lCur = new long[L_PART0.length];
    private static final long[] L_WORST = new long[L_PART0.length];
    private static long lWorstMod, lWorstFrame, lGcPrev, lWorstGc;
    /**
     * Самый долгий кадр окна ЦЕЛИКОМ (прогон 54: кадры 140–280 мс вне отрисовки мода, которых «worst frame» по времени мода
     * не видит): на что ушло время — тики клиента, отрисовка от начала до конца тика отрисовки, остаток (смена буферов,
     * задачи между кадрами), сборщик мусора, сборка кода.
     */
    private static long lLongNs, lLongMod, lLongTick, lLongRender, lLongGc, lLongJit, lTickT0, lTickAcc, lRenderT0, lJitPrev;
    private static int lLongAt, lLongTicks, lTickCount, lOwnFrames0, lOwnReuse0;
    private static long lOwnVerts0, lOwnNs0;

    /** Сколько всего миллисекунд Java собирала код с запуска игры (сборка идёт в своих потоках; всплеск — признак нового пути кода). */
    private static long jitMs() {
        try {
            java.lang.management.CompilationMXBean b = java.lang.management.ManagementFactory.getCompilationMXBean();
            return b != null && b.isCompilationTimeMonitoringSupported() ? b.getTotalCompilationTime() : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /** Время тиков клиента внутри кадра — для разбора самого долгого кадра окна. */
    @SubscribeEvent
    public static void onTickLoad(TickEvent.ClientTickEvent event) {
        if (!lSampling) {
            return;
        }
        if (event.phase == TickEvent.Phase.START) {
            lTickT0 = System.nanoTime();
        } else if (lTickT0 != 0) {
            lTickAcc += System.nanoTime() - lTickT0;
            lTickCount++;
            lTickT0 = 0;
        }
    }
    private static int lWorstAt, lSeedRuns0, lSeedPar0, lSpawnRuns0, lSpawnPar0, lSpawnSeeds0, lSeedOwn0, lSolidBuilt0, lSolidKept0, lDustOwn0, lDustGame0;

    /**
     * Сторож долгих кадров (прогоны 54 и 56: одиночный кадр ~270 мс вне отрисовки мода, в «остатке кадра»): отдельный
     * поток смотрит, давно ли закончился прошлый кадр, и если основной поток стоит дольше 80 мс — снимает, где он стоит
     * (до трёх раз за кадр: 80, 140, 200 мс). Строку печатает основной поток в конце этого кадра.
     */
    private static volatile long lEndWall;
    private static volatile String lStall;
    private static volatile Thread lMain;
    private static volatile boolean lWatchOn;

    private static void watchStart() {
        lMain = Thread.currentThread();
        if (lWatchOn) {
            return;
        }
        lWatchOn = true;
        Thread w = new Thread(() -> {
            long seen = 0;
            int shots = 0;
            StringBuilder sb = new StringBuilder();
            while (lWatchOn) {
                try {
                    Thread.sleep(10);
                    long end = lEndWall;
                    Thread main = lMain;
                    if (!lSampling || end == 0 || main == null) {
                        continue;
                    }
                    if (end != seen) {
                        seen = end;
                        shots = 0;
                    }
                    long late = System.nanoTime() - end;
                    if (shots < 3 && late > (80 + shots * 60) * 1000000L) {
                        StackTraceElement[] st = main.getStackTrace();
                        sb.setLength(0);
                        sb.append(late / 1000000).append(" ms: ");
                        for (int i = 0; i < st.length && i < 14; i++) {
                            sb.append(i > 0 ? " < " : "").append(st[i].getClassName()).append('.').append(st[i].getMethodName()).append(':').append(st[i].getLineNumber());
                        }
                        String prev = lStall;
                        lStall = prev == null ? sb.toString() : prev + " || " + sb;
                        shots++;
                    }
                } catch (Throwable e) {
                    return;
                }
            }
        }, "MR test stall watch");
        w.setDaemon(true);
        w.start();
    }

    /** Сколько всего миллисекунд работал сборщик мусора с запуска игры. */
    private static long gcMs() {
        long ms = 0;
        for (java.lang.management.GarbageCollectorMXBean b : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) {
            ms += Math.max(0, b.getCollectionTime());
        }
        return ms;
    }

    /** Счётчики частей: части отрисовщика, затем воксели и пыль (CloneDissolve), поле (HoldField), голограмма, точка линзы. */
    private static void loadParts(long[] to) {
        int n = RenderReplicator.PART.length;
        System.arraycopy(RenderReplicator.PART, 0, to, 0, n);
        to[n] = CloneDissolve.dbgSumNs;
        to[n + 1] = CloneDissolve.dbgBodySumNs;
        to[n + 2] = CloneDissolve.dbgMeshSumNs;
        to[n + 3] = CloneDissolve.dbgStageSumNs;
        to[n + 4] = CloneDissolve.dbgStepSumNs;
        to[n + 5] = CloneDissolve.dbgDrawSumNs;
        to[n + 6] = HoldField.dbgSumNs;
        to[n + 7] = HoldField.dbgShadeNs;
        to[n + 8] = FieldOrder.dbgNs;
        to[n + 9] = HoldField.dbgRippleNs;
        to[n + 10] = HoldField.dbgDrawNs;
        to[n + 11] = LaserProjectors.dbgUpdNs;
        to[n + 12] = LaserProjectors.dbgTargetNs;
        to[n + 13] = LaserProjectors.dbgCrossNs;
        to[n + 14] = LaserProjectors.dbgBuildNs;
    }
    private static boolean lSampling;
    private static int wasFps = -1;
    private static boolean wasVsync;

    /** Кадр экрана закончен: время кадра целиком и время отрисовки мода в нём (все заходы отрисовщика и точка FieldOrder). */
    @SubscribeEvent
    public static void onFrameLoad(TickEvent.RenderTickEvent event) {
        if (!lSampling) {
            return;
        }
        if (event.phase != TickEvent.Phase.END) {
            lRenderT0 = System.nanoTime();
            return;
        }
        long t = System.nanoTime(), m = RenderReplicator.dbgNs + FieldOrder.dbgNs;
        lEndWall = t;
        boolean ownShot = shotSkip > 0; // в этом промежутке тест писал свой снимок
        if (ownShot) {
            shotSkip--;
            lShotSkipped++;
        }
        if (lOrderAb) {
            ordFrame(t, m, ownShot);
        }
        if (tSet != null) {
            turnsFrame(t, m, ownShot);
        }
        if (HoldField.dbgAb) { // время расчёта полей этого кадра — тому способу, которым кадр считался
            long sh = HoldField.dbgShadeNs;
            if (lAbLast >= 0 && sh >= lAbLast) {
                int md = HoldField.dbgAbMode();
                lAbNs[md] += sh - lAbLast;
                lAbFrames[md]++;
            }
            lAbLast = sh;
        }
        String stall = lStall;
        if (stall != null) {
            lStall = null;
            RenderDebug.must(machine(), "mrtest load stall: the main thread stood inside one frame for over 80 ms" + (ownShot ? " (the test was writing its own screenshot, not in the numbers)" : "")
                    + ", where it was (thread samples, newest call first): " + stall);
        }
        loadParts(lCur);
        long gc = gcMs(), jit = jitMs();
        if (lLastT != 0 && !ownShot && lN < L_MOD.length) {
            L_MOD[lN] = (int) Math.max(0, Math.min(m - lLastMod, Integer.MAX_VALUE));
            L_FRAME[lN] = (int) Math.max(0, Math.min(t - lLastT, Integer.MAX_VALUE));
            if (t - lLastT > lLongNs) {
                lLongNs = t - lLastT;
                lLongMod = m - lLastMod;
                lLongAt = lN;
                lLongTick = lTickAcc;
                lLongTicks = lTickCount;
                lLongRender = lRenderT0 != 0 ? t - lRenderT0 : 0;
                lLongGc = gc - lGcPrev;
                lLongJit = jit - lJitPrev;
            }
            if (m - lLastMod > lWorstMod) { // худший кадр окна: что именно в нём стоило время (прогон 51: одиночные кадры 45–60 мс)
                lWorstMod = m - lLastMod;
                lWorstFrame = t - lLastT;
                lWorstAt = lN;
                lWorstGc = gc - lGcPrev;
                for (int i = 0; i < lCur.length; i++) {
                    L_WORST[i] = lCur[i] - lPrev[i];
                }
            }
            lN++;
        }
        long[] swap = lPrev;
        lPrev = lCur;
        lCur = swap;
        lGcPrev = gc;
        lJitPrev = jit;
        lTickAcc = 0;
        lTickCount = 0;
        lLastT = t;
        lLastMod = m;
    }

    /** Ограничение частоты кадров на время теста снято: иначе время кадра упирается в предел и нагрузки не видно. */
    private static void loadUncap() {
        net.minecraft.client.settings.GameSettings g = Minecraft.getMinecraft().gameSettings;
        if (wasFps < 0) {
            wasFps = g.limitFramerate;
            wasVsync = g.enableVsync;
        }
        g.limitFramerate = 260;
        if (wasVsync) {
            g.enableVsync = false;
            org.lwjgl.opengl.Display.setVSyncEnabled(false);
        }
        RenderDebug.always(machine(), "mrtest load: the frame rate limit is off for the test (before: " + wasFps + ", vsync " + (wasVsync ? "on" : "off") + "); the settings file is not written");
    }

    /** Конец прогона (и обрыв): предел кадров вернуть, поле убрать, замер снять. */
    private static void loadEnd() {
        lSampling = false;
        lWatchOn = false;
        HoldField.dbgAb = false;
        CloneRenderer.lateOff = false;
        lOrderAb = false;
        tSet = null;
        MachineCull.backOff = false;
        MachineCull.queryOff = false;
        MachineCull.shadowOff = false;
        MachineCull.shadowNone = false;
        MachineCull.shadowFar = MachineCull.SHADOW_FAR;
        ReplicatorBakedModel.dbgHide = 0; // комнату loadEnd убирает ниже — её участки соберутся заново
        lodSwitch(true);
        TestBench.away(false);
        TestBench.aim(0, 0);
        if (TestField.room()) {
            TestField.unbury();
            RenderDebug.always(machine(), "mrtest load: the run ended with the closed room still standing behind the field - it is removed");
        }
        FieldPar.limit = FieldPar.LIMIT_DEFAULT;
        RenderDebug.testWindow = false;
        RenderReplicator.dbgTiming = false;
        FieldPar.enabled = true;
        FieldGpu.enabled = true;
        HoldField.dbgGpuCheck = 0;
        HoldField.dbgOwnCheck = 0;
        RenderReplicator.dbgProbe = null;
        if (wasFps >= 0) {
            net.minecraft.client.settings.GameSettings g = Minecraft.getMinecraft().gameSettings;
            g.limitFramerate = wasFps;
            if (wasVsync) {
                g.enableVsync = true;
                org.lwjgl.opengl.Display.setVSyncEnabled(true);
            }
            wasFps = -1;
        }
        if (TestField.count() > 0) {
            TestField.remove();
            RenderDebug.always(machine(), "mrtest load: the run ended with the field still standing - the field is removed");
        }
    }

    /** Начало окна замера. Журнал отладки на время окна выключен: меряется то, что платит игрок, без строк журнала. */
    private static final long[] lAbNs = new long[3];
    private static final int[] lAbFrames = new int[3];
    private static long lAbLast = -1;
    private static int lBatchFrames0, lBatchTasks0, lBatchMiss0, lRingTasks0, lRingMade0;
    private static long lBatchNs0, lBatchCalcNs0, lRingWait0;

    /**
     * Начало окна замера; ab — кадры окна по два считают поля тремя способами (по одной машине, пачкой на прежнем числе
     * потоков, пачкой на всех помощниках), время расчёта полей копится по способам. Только в проходе без шейдеров: числа
     * окон с шейдерпаком остаются чистыми, а цена расчёта на процессоре от пака не зависит.
     */
    private static void loadMark(boolean ab) {
        loadMark();
        HoldField.dbgAb = ab;
        java.util.Arrays.fill(lAbNs, 0);
        java.util.Arrays.fill(lAbFrames, 0);
        lAbLast = -1;
    }

    private static void loadMark() {
        HoldField.dbgAb = false;
        lBatchFrames0 = HoldField.dbgBatchFrames;
        lBatchTasks0 = HoldField.dbgBatchTasks;
        lBatchMiss0 = HoldField.dbgBatchMiss;
        lBatchNs0 = HoldField.dbgBatchNs;
        lBatchCalcNs0 = HoldField.dbgBatchCalcNs;
        lRingTasks0 = HoldField.dbgRingTasks;
        lRingMade0 = FieldRing.dbgMade;
        lRingWait0 = FieldRing.dbgWaitNs;
        lN = 0;
        lLastT = 0;
        emitterMark(L_EM0);
        lPasses0 = RenderReplicator.dbgFrames;
        lOrderFrames0 = FieldOrder.dbgFrames;
        lOrderJobs0 = FieldOrder.dbgJobs;
        lLensFrames0 = FieldLens.dbgFrames;
        lLensEntries0 = FieldLens.dbgEntries;
        loadParts(L_PART0);
        lWarm0 = HoldField.dbgWarmCalls;
        lGpuJobs0 = FieldGpu.dbgJobs;
        lGpuNs0 = FieldGpu.dbgNs;
        lLists0 = RenderDebug.dbgLists;
        lDraws0 = RenderDebug.dbgDraws;
        lQuads0 = CloneDissolve.dbgQuads;
        System.arraycopy(RenderReplicator.PART_LISTS, 0, L_LISTS0, 0, L_LISTS0.length);
        System.arraycopy(RenderReplicator.PART_DRAWS, 0, L_DRAWS0, 0, L_DRAWS0.length);
        System.arraycopy(RenderDebug.SRC_SUM, 0, L_SRC0, 0, L_SRC0.length);
        lWorstMod = -1;
        lLongNs = -1;
        lTickAcc = 0;
        lTickCount = 0;
        lTickT0 = 0;
        lRenderT0 = 0;
        lOwnFrames0 = HoldField.dbgOwnFrames;
        lOwnReuse0 = HoldField.dbgOwnReuse;
        lOwnVerts0 = HoldField.dbgOwnVerts;
        lOwnNs0 = HoldField.dbgOwnNs;
        lSeedRuns0 = CloneDissolve.dbgSeedRuns;
        lSeedOwn0 = CloneDissolve.dbgSeedOwn;
        lDustOwn0 = CloneDissolve.dbgDustOwn;
        lDustGame0 = CloneDissolve.dbgDustGame;
        lSolidBuilt0 = LaserProjectors.dbgSolidBuilt;
        lSolidKept0 = LaserProjectors.dbgSolidKept;
        lEndWall = 0;
        lShotSkipped = 0;
        shotSkip = 0;
        lStall = null;
        watchStart();
        lSeedPar0 = CloneDissolve.dbgSeedPar;
        lSpawnRuns0 = CloneDissolve.dbgSpawnRuns;
        lSpawnPar0 = CloneDissolve.dbgSpawnPar;
        lSpawnSeeds0 = CloneDissolve.dbgSpawnSeeds;
        MRConfig.DEBUG.debugLog = false;
        RenderDebug.testWindow = true;
        RenderReplicator.dbgTiming = true;
        lSampling = true;
    }

    private static double lMs(int[] sorted, int n, double part) {
        return n == 0 ? 0 : sorted[Math.min(n - 1, (int) (n * part))] / 1e6;
    }

    private static void loadLine(String what, String mode) {
        lSampling = false;
        RenderReplicator.dbgTiming = false;
        RenderDebug.testWindow = false;
        boolean ab = HoldField.dbgAb;
        HoldField.dbgAb = false;
        FieldPar.limit = FieldPar.LIMIT_DEFAULT;
        MRConfig.DEBUG.debugLog = true;
        int n = lN;
        long modSum = 0, frameSum = 0;
        for (int i = 0; i < n; i++) {
            modSum += L_MOD[i];
            frameSum += L_FRAME[i];
        }
        int[] mod = java.util.Arrays.copyOf(L_MOD, n), frame = java.util.Arrays.copyOf(L_FRAME, n);
        java.util.Arrays.sort(mod);
        java.util.Arrays.sort(frame);
        int machines = TestField.count() + 1, fr = Math.max(1, n);
        double frameAvg = frameSum / 1e6 / fr, modAvg = modSum / 1e6 / fr;
        int orderFrames = Math.max(1, FieldOrder.dbgFrames - lOrderFrames0), lensFrames = Math.max(1, FieldLens.dbgFrames - lLensFrames0);
        RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest load %s (%s): %d machines; frame average %.2f ms (%.0f fps), median %.2f, 1%% worst %.2f, worst %.2f ms; "
                        + "mod drawing per frame average %.3f ms, median %.3f, 1%% worst %.3f, worst %.3f ms (%.1f%% of the frame, %.4f ms per machine); "
                        + "renderer passes per frame %.1f, machines at the lens point per frame %.1f, lenses per frame %.1f; server tick average %.2f ms over the last 100 ticks; "
                        + "machines taken apart right now %d; %d screen frames; quality %s; field vertices computed on %d thread(s), edge strips redone on one thread since the game started %d; "
                        + "calm fields computed by the video card per frame %.1f (%s), handing them over %.3f ms per frame",
                what, mode, machines, frameAvg, frameAvg > 0 ? 1000 / frameAvg : 0, lMs(frame, n, 0.5), lMs(frame, n, 0.99), lMs(frame, n, 1),
                modAvg, lMs(mod, n, 0.5), lMs(mod, n, 0.99), lMs(mod, n, 1), frameAvg > 0 ? modAvg / frameAvg * 100 : 0, modAvg / machines,
                (RenderReplicator.dbgFrames - lPasses0) / (double) fr, (FieldOrder.dbgJobs - lOrderJobs0) / (double) orderFrames,
                (FieldLens.dbgEntries - lLensEntries0) / (double) lensFrames, TestField.serverTickMs(),
                TestField.decaying() + (machine() != null && machine().isDecaying() ? 1 : 0), n, MRConfig.PERFORMANCE.effectsQuality, FieldPar.threads(), HoldField.dbgEdgeRedo,
                (FieldGpu.dbgJobs - lGpuJobs0) / (double) fr, FieldGpu.status(), (FieldGpu.dbgNs - lGpuNs0) / 1e6 / fr));
        long[] now = new long[L_PART0.length];
        loadParts(now);
        double[] p = new double[now.length];
        for (int i = 0; i < p.length; i++) {
            p[i] = (now[i] - L_PART0[i]) / 1e6 / fr;
        }
        int b = RenderReplicator.PART.length;
        double atLens = p[RenderReplicator.P_GLOW] + p[RenderReplicator.P_FIELD] + p[RenderReplicator.P_BEAMS];
        RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest load parts %s (%s), ms per screen frame for all machines: main pass - clone with voxels and matter particles %.3f, "
                        + "dust step and solid dust %.3f, projectors %.3f, deployment, screen and ring lights %.3f; pass 1 %.3f; shadow pass of the pack %.3f; "
                        + "at the lens point - dust glow %.3f, field or hologram %.3f, beams %.3f, lens and the rest %.3f | inside these: voxels and dust by their own count %.3f "
                        + "(voxel body %.3f, meshes and lists %.3f, matter particles %.3f, dust step %.3f, dust drawing %.3f); volume field %.3f (of it vertex colours and the model %.3f, "
                        + "ripple %.3f, drawing calls %.3f; computed on one thread while the code warms up in the background: %d calls) | the rest of the main pass, of it: record for the lens point %.3f, "
                        + "screen %.3f, ring lights and charge %.3f | shadow pass, of it: clone %.3f, dust %.3f, projectors %.3f | projectors of both passes, of it: "
                        + "position update %.3f (beam target search %.3f, check that the beam does not pass through another part %.3f), vertex build %.3f",
                what, mode, p[RenderReplicator.P_CLONE], p[RenderReplicator.P_DUST], p[RenderReplicator.P_PROJ], p[RenderReplicator.P_REST], p[RenderReplicator.P_PASS1],
                p[RenderReplicator.P_SHADOW], p[RenderReplicator.P_GLOW], p[RenderReplicator.P_FIELD], p[RenderReplicator.P_BEAMS], Math.max(0, p[b + 8] - atLens),
                p[b], p[b + 1], p[b + 2], p[b + 3], p[b + 4], p[b + 5], p[b + 6], p[b + 7], p[b + 9], p[b + 10], HoldField.dbgWarmCalls - lWarm0,
                p[RenderReplicator.P_NOTE], p[RenderReplicator.P_SCREEN], p[RenderReplicator.P_RING],
                p[RenderReplicator.P_SH_CLONE], p[RenderReplicator.P_SH_DUST], p[RenderReplicator.P_SH_PROJ],
                p[b + 11], p[b + 12], p[b + 13], p[b + 14]));
        // вызовы отрисовки по частям: «списки + прямые» на кадр экрана на все машины; остальное — линза, части лучей перед полем
        StringBuilder cs = new StringBuilder();
        String[] names = {"clone", "solid particles", "projectors", null, null, "shadow pass: screen and lights", "dust glow", "field", "beams", null, "screen",
                "ring lights", "shadow pass: clone", "shadow pass: particles", "shadow pass: projectors"};
        long partSum = 0;
        for (int i = 0; i < names.length; i++) {
            long l = RenderReplicator.PART_LISTS[i] - L_LISTS0[i], d = RenderReplicator.PART_DRAWS[i] - L_DRAWS0[i];
            partSum += l + d;
            if (names[i] != null) {
                cs.append(cs.length() > 0 ? ", " : "").append(names[i]).append(String.format(Locale.ROOT, " %.1f + %.1f", l / (double) fr, d / (double) fr));
            }
        }
        long lists = RenderDebug.dbgLists - lLists0, draws = RenderDebug.dbgDraws - lDraws0;
        RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest load calls %s (%s), drawing calls per screen frame for all machines (display lists + direct): %s, "
                        + "lens and the rest %.1f; in all %.1f lists and %.1f direct calls (%.1f per machine); faces of matter particles and dust per frame %.0f; "
                        + "clone layer calls by source, both passes: %s; matter particles counted on several threads in %d of %d machine frames; "
                        + "new matter particles: %.1f per screen frame, their paths in %d batches, %d of them on several threads",
                what, mode, cs, (lists + draws - partSum) / (double) fr, lists / (double) fr, draws / (double) fr, (lists + draws) / (double) fr / machines,
                (CloneDissolve.dbgQuads - lQuads0) / (double) fr, RenderDebug.srcLine(L_SRC0, fr), CloneDissolve.dbgSeedPar - lSeedPar0, CloneDissolve.dbgSeedRuns - lSeedRuns0,
                (CloneDissolve.dbgSpawnSeeds - lSpawnSeeds0) / (double) fr, CloneDissolve.dbgSpawnRuns - lSpawnRuns0, CloneDissolve.dbgSpawnPar - lSpawnPar0));
        if (lWorstMod >= 0) {
            long[] w = L_WORST;
            double lens = Math.max(0, w[b + 8] - w[RenderReplicator.P_GLOW] - w[RenderReplicator.P_FIELD] - w[RenderReplicator.P_BEAMS]) / 1e6;
            RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest load worst frame %s (%s): frame %d of %d, mod drawing %.2f ms of the whole frame %.2f ms; "
                            + "garbage collector %d ms in this frame; parts of this frame, ms: clone %.2f (voxel body %.2f, meshes and lists %.2f, new matter particles %.2f), "
                            + "solid particles %.2f (step %.2f, drawing %.2f), projectors %.2f, screen %.2f, ring lights %.2f, the rest of the main pass %.2f, pass 1 %.2f, "
                            + "shadow pass %.2f (clone %.2f, particles %.2f, projectors %.2f), dust glow %.2f, field %.2f (vertex colours %.2f, ripple %.2f, drawing calls %.2f), "
                            + "beams %.2f, lens and the rest %.2f",
                    what, mode, lWorstAt + 1, n, lWorstMod / 1e6, lWorstFrame / 1e6, lWorstGc,
                    w[RenderReplicator.P_CLONE] / 1e6, w[b + 1] / 1e6, w[b + 2] / 1e6, w[b + 3] / 1e6,
                    w[RenderReplicator.P_DUST] / 1e6, w[b + 4] / 1e6, w[b + 5] / 1e6, w[RenderReplicator.P_PROJ] / 1e6, w[RenderReplicator.P_SCREEN] / 1e6,
                    w[RenderReplicator.P_RING] / 1e6, Math.max(0, w[RenderReplicator.P_REST] - w[RenderReplicator.P_SCREEN] - w[RenderReplicator.P_RING]) / 1e6,
                    w[RenderReplicator.P_PASS1] / 1e6, w[RenderReplicator.P_SHADOW] / 1e6, w[RenderReplicator.P_SH_CLONE] / 1e6, w[RenderReplicator.P_SH_DUST] / 1e6,
                    w[RenderReplicator.P_SH_PROJ] / 1e6, w[RenderReplicator.P_GLOW] / 1e6, w[RenderReplicator.P_FIELD] / 1e6, w[b + 7] / 1e6, w[b + 9] / 1e6, w[b + 10] / 1e6,
                    w[RenderReplicator.P_BEAMS] / 1e6, lens));
        }
        if (lLongNs >= 0) {
            RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest load longest frame %s (%s): frame %d of %d, %.2f ms: client ticks %.2f ms (%d ticks), "
                            + "rendering from the start of the render tick to its end %.2f ms (of it mod drawing %.2f ms), the rest of the frame (buffer swap, tasks between frames) %.2f ms; "
                            + "garbage collector %d ms, code compilation %d ms in this frame; frames of the test's own screenshots left out of the numbers: %d",
                    what, mode, lLongAt + 1, n, lLongNs / 1e6, lLongTick / 1e6, lLongTicks, lLongRender / 1e6, lLongMod / 1e6,
                    Math.max(0, lLongNs - lLongTick - lLongRender) / 1e6, lLongGc, lLongJit, lShotSkipped));
        }
        int own = HoldField.dbgOwnFrames - lOwnFrames0, ownRe = HoldField.dbgOwnReuse - lOwnReuse0;
        RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest load field buffers %s (%s): fields computed by the processor into their own buffer %.1f per screen frame, "
                        + "frames repeated from the buffer %.1f per screen frame, %.0f KB of vertices to the video card per screen frame, writing and handing over %.3f ms per screen frame; %s | "
                        + "matter particles from their own buffer in %d of %d machine frames (%s) | vertices of moved-out projectors: built %.1f and taken ready %.1f times per screen frame (%s) | "
                        + "fast writers of glow quads: beams of the projectors - %s, glow of the rings - %s; %s | "
                        + "dust glow from its own buffer in %d machine frames, through the game's vertex builder in %d (%s)",
                what, mode, own / (double) fr, ownRe / (double) fr, (HoldField.dbgOwnVerts - lOwnVerts0) * 16 / 1024.0 / fr, (HoldField.dbgOwnNs - lOwnNs0) / 1e6 / fr,
                HoldField.ownStatus(), CloneDissolve.dbgSeedOwn - lSeedOwn0, CloneDissolve.dbgSeedRuns - lSeedRuns0, CloneDissolve.seedOwnStatus(),
                (LaserProjectors.dbgSolidBuilt - lSolidBuilt0) / (double) fr, (LaserProjectors.dbgSolidKept - lSolidKept0) / (double) fr, LaserProjectors.fastStatus(),
                LaserProjectors.beamStatus(), RenderReplicator.lightsStatus(), OwnQuads.status(),
                CloneDissolve.dbgDustOwn - lDustOwn0, CloneDissolve.dbgDustGame - lDustGame0, CloneDissolve.dustOwnStatus()));
        int bt = HoldField.dbgBatchTasks - lBatchTasks0;
        int few = Math.min(FieldPar.HELPERS, FieldPar.LIMIT_DEFAULT) + 1;
        String by = !ab ? "" : String.format(Locale.ROOT, " | frames of this window took turns in three ways, field calculation in ms per screen frame: "
                        + "batch on %d threads with glBufferData per machine %.3f (%d frames), batch on %d threads into the shared mapped buffer %.3f (%d frames), "
                        + "batch on %d threads into the shared mapped buffer %.3f (%d frames)",
                few, lAbFrames[0] == 0 ? 0 : lAbNs[0] / 1e6 / lAbFrames[0], lAbFrames[0], few,
                lAbFrames[1] == 0 ? 0 : lAbNs[1] / 1e6 / lAbFrames[1], lAbFrames[1], FieldPar.HELPERS + 1, lAbFrames[2] == 0 ? 0 : lAbNs[2] / 1e6 / lAbFrames[2], lAbFrames[2]);
        RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest load field batch %s (%s): machines with an edge computed in a batch %.1f per screen frame (%d batches), "
                        + "the batch %.3f ms per screen frame, of it on the threads %.3f; machines that did not fit %d; %s; "
                        + "machines written straight into the shared mapped buffer %.1f per screen frame, waiting for the video card before writing %.3f ms per screen frame, "
                        + "the buffer made %d time(s) (%s)%s",
                what, mode, bt / (double) fr, HoldField.dbgBatchFrames - lBatchFrames0, (HoldField.dbgBatchNs - lBatchNs0) / 1e6 / fr,
                (HoldField.dbgBatchCalcNs - lBatchCalcNs0) / 1e6 / fr, HoldField.dbgBatchMiss - lBatchMiss0, HoldField.batchStatus(),
                (HoldField.dbgRingTasks - lRingTasks0) / (double) fr, (FieldRing.dbgWaitNs - lRingWait0) / 1e6 / fr, FieldRing.dbgMade - lRingMade0, FieldRing.status(), by));
        long[] em = new long[L_EM0.length];
        emitterMark(em);
        for (int i = 0; i < em.length; i++) {
            em[i] -= L_EM0[i];
        }
        RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest load emitters %s (%s): lens cells drawn per screen frame %.1f (%.0f thousand points of their own texture), "
                        + "plate faces %.1f, glow faces %.1f, emitters the camera cannot look into %.1f, cells made smaller to fit %d times, lens work on the processor %.3f ms per screen frame; %s | "
                        + "hidden machines, renderer calls of both passes per screen frame: drawn %.1f, skipped behind the blind back wall %.1f, skipped as covered by blocks %.1f; "
                        + "visibility queries %.1f per screen frame, answers read %.1f, %.3f ms per screen frame; %s | "
                        + "shadow pass of the pack, machines per screen frame: drawn %.1f, skipped as their shadow cannot reach the view %.1f | "
                        + "machines the game handed over although they are out of view %.1f, drawn because the answer of the video card was too old %.1f",
                what, mode, em[1] / (double) fr, em[2] / 1000.0 / fr, em[3] / (double) fr, em[4] / (double) fr, em[5] / (double) fr, em[7], em[6] / 1e6 / fr, EmitterLens.status(),
                em[8] / (double) fr, em[9] / (double) fr, em[10] / (double) fr, em[11] / (double) fr, em[12] / (double) fr, em[13] / 1e6 / fr, MachineCull.status(),
                em[14] / (double) fr, em[15] / (double) fr, em[16] / (double) fr, em[17] / (double) fr));
        lShownMain = em[8];
        expect(n > 0, "load: no screen frames were measured in the window (" + what + ", " + mode + ")");
    }

    /** Счётчики линз излучателей и отсечения невидимых машин на начало окна. */
    private static long lShownMain; // машин нарисовано основными проходами за последнее окно
    private static final long[] L_EM0 = new long[18];

    private static void emitterMark(long[] to) {
        to[0] = EmitterLens.dbgFrames;
        to[1] = EmitterLens.dbgCells;
        to[2] = EmitterLens.dbgPixels;
        to[3] = EmitterLens.dbgBase;
        to[4] = EmitterLens.dbgGlow;
        to[5] = EmitterLens.dbgHidden;
        to[6] = EmitterLens.dbgNs;
        to[7] = EmitterLens.dbgShrunk;
        to[8] = MachineCull.dbgShown;
        to[9] = MachineCull.dbgBack;
        to[10] = MachineCull.dbgCovered;
        to[11] = MachineCull.dbgQueries;
        to[12] = MachineCull.dbgAnswers;
        to[13] = MachineCull.dbgNs;
        to[14] = MachineCull.dbgShadowDrawn;
        to[15] = MachineCull.dbgShadowSkip;
        to[16] = MachineCull.dbgOut;
        to[17] = MachineCull.dbgLate;
    }

    /**
     * Сравнение двух вариантов кадрами по очереди (общий фон ПК, как у порядка частей печати): каждые tEvery кадров
     * вариант меняется, первые два кадра после смены не в счёт (ответ запроса видимости приходит кадром позже).
     * tNs — [вариант][кадр целиком, отрисовка мода], нс; вариант 0 — отсечение выключено, 1 — включено (как у игрока).
     */
    private static final long[] tNs = new long[4];
    private static final int[] tN = new int[2];
    private static long tLastT, tLastMod;
    private static boolean tHas;
    private static int tFrame, tVar, tEvery;
    private static java.util.function.IntConsumer tSet;

    private static void turnsStart(int every, java.util.function.IntConsumer set) {
        java.util.Arrays.fill(tNs, 0);
        java.util.Arrays.fill(tN, 0);
        tHas = false;
        tFrame = 0;
        tVar = 0;
        tEvery = every;
        set.accept(0);
        tSet = set;
    }

    private static void turnsStop() {
        java.util.function.IntConsumer set = tSet;
        tSet = null;
        if (set != null) {
            set.accept(1);
        }
    }

    private static void turnsFrame(long t, long mod, boolean skip) {
        if (tHas && !skip && tFrame % tEvery > 1) {
            tNs[tVar * 2] += t - tLastT;
            tNs[tVar * 2 + 1] += mod - tLastMod;
            tN[tVar]++;
        }
        tLastT = t;
        tLastMod = mod;
        tHas = true;
        tFrame++;
        if (tFrame % tEvery == 0) {
            tVar ^= 1;
            tSet.accept(tVar);
        }
    }

    private static String turnsLine(String head, String off, String on) {
        return String.format(Locale.ROOT, "%s, frames taken by turns, ms per screen frame: %s - frame %.3f, mod drawing %.3f (%d frames) | %s - frame %.3f, mod drawing %.3f (%d frames)",
                head, off, tN[0] == 0 ? 0 : tNs[0] / 1e6 / tN[0], tN[0] == 0 ? 0 : tNs[1] / 1e6 / tN[0], tN[0],
                on, tN[1] == 0 ? 0 : tNs[2] / 1e6 / tN[1], tN[1] == 0 ? 0 : tNs[3] / 1e6 / tN[1], tN[1]);
    }

    /** Счётчики поздних частей печати клона на начало окна роста (CloneRenderer.dbgLate*). */
    private static final long[] lLate0 = new long[3];
    /**
     * Сравнение порядка частей печати кадрами по очереди: [порядок 0 прежний / 1 новый][кадр целиком, отрисовка мода, клон
     * основного прохода, клон прохода теней], нс, и число кадров; lOrdLast — те же четыре счётчика на конец прошлого кадра.
     */
    private static final long[] lOrdNs = new long[8];
    private static final int[] lOrdN = new int[2];
    private static long[] lOrdLast;
    private static int lOrdFrame;
    private static boolean lOrderAb;

    private static double ordMs(int order, int what) {
        return lOrdN[order] == 0 ? 0 : lOrdNs[order * 4 + what] / 1e6 / lOrdN[order];
    }

    /** Конец кадра экрана в окне сравнения: его время — тому порядку, которым он нарисован; каждые 8 кадров порядок меняется. */
    private static void ordFrame(long t, long mod, boolean skip) {
        long clone = RenderReplicator.PART[RenderReplicator.P_CLONE], shClone = RenderReplicator.PART[RenderReplicator.P_SH_CLONE];
        int order = CloneRenderer.lateOff ? 0 : 1;
        if (lOrdLast != null && !skip && lOrdFrame % 8 != 0) { // первый кадр после смены порядка не в счёт
            lOrdNs[order * 4] += t - lOrdLast[0];
            lOrdNs[order * 4 + 1] += mod - lOrdLast[1];
            lOrdNs[order * 4 + 2] += clone - lOrdLast[2];
            lOrdNs[order * 4 + 3] += shClone - lOrdLast[3];
            lOrdN[order]++;
        }
        lOrdLast = new long[] {t, mod, clone, shClone};
        lOrdFrame++;
        if (lOrdFrame % 8 == 0) {
            CloneRenderer.lateOff = !CloneRenderer.lateOff;
        }
    }

    private static final int[] PROBE_4 = new int[4 * 4], PROBE_400 = new int[400 * 4], PROBE_4000 = new int[4000 * 4];

    /** Вырожденные грани (все вершины в начале модели машины, цвет 0): весь путь вызова отрисовки, на экране ничего. */
    private static void probeDraw(int[] v) {
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
        if (buf.getVertexFormat().getIntegerSize() == 4) {
            buf.addVertexData(v);
        } else {
            for (int i = 0; i < v.length; i += 4) {
                buf.pos(0, 0, 0).color(0, 0, 0, 0).endVertex();
            }
        }
        tess.draw();
    }

    private static double probe(int reps, Runnable r) {
        for (int i = 0; i < 20; i++) {
            r.run();
        }
        long t0 = System.nanoTime();
        for (int i = 0; i < reps; i++) {
            r.run();
        }
        return (System.nanoTime() - t0) / 1e3 / reps;
    }

    /**
     * Цена вызовов OpenGL на стороне процессора в этой игре (мкс): вызов отрисовки по числу вершин, список отображения,
     * диапазон из своего буфера и пары «переключение состояния → вызов → возврат → вызов» за вычетом двух простых вызовов.
     * Зовёт отрисовщик машины в конце обычного прохода (RenderReplicator.dbgProbe); состояние возвращается как было.
     */
    static void glProbe(String mode) {
        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        int list = -1, vbo = 0;
        try {
            Runnable d = () -> probeDraw(PROBE_4);
            double d4 = probe(200, d), d400 = probe(100, () -> probeDraw(PROBE_400)), d4000 = probe(40, () -> probeDraw(PROBE_4000));
            double two = probe(200, () -> {
                d.run();
                d.run();
            });
            double tex = probe(200, () -> {
                GlStateManager.disableTexture2D();
                d.run();
                GlStateManager.enableTexture2D();
                d.run();
            }) - two;
            double blend = probe(200, () -> {
                GlStateManager.enableBlend();
                GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE);
                GlStateManager.depthMask(false);
                d.run();
                GlStateManager.depthMask(true);
                GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
                GlStateManager.disableBlend();
                d.run();
            }) - two;
            double blendNew = probe(200, () -> { // как теперь у свечений мода (FieldOrder.glowOn / glowOff): функция до включения, возврат после выключения
                GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE);
                GlStateManager.enableBlend();
                GlStateManager.depthMask(false);
                d.run();
                GlStateManager.depthMask(true);
                GlStateManager.disableBlend();
                GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
                d.run();
            }) - two;
            double blendAlpha = probe(200, () -> { // обычное смешивание по прозрачности (свечение кромки печати клона): у пака это другая программа
                GlStateManager.enableBlend();
                d.run();
                GlStateManager.disableBlend();
                d.run();
            }) - two;
            GlStateManager.enableBlend();
            double func = probe(200, () -> {
                GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE);
                d.run();
                GlStateManager.blendFunc(GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE);
                d.run();
            }) - two;
            double again = probe(200, () -> { // смешивание уже включено и включается повторно перед каждым вызовом (так в точке линзы)
                GlStateManager.enableBlend();
                d.run();
                GlStateManager.enableBlend();
                d.run();
            }) - probe(200, () -> {
                d.run();
                d.run();
            });
            GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
            GlStateManager.disableBlend();
            double depth = probe(200, () -> {
                GlStateManager.depthMask(false);
                d.run();
                GlStateManager.depthMask(true);
                d.run();
            }) - two;
            double lighting = probe(200, () -> {
                GlStateManager.disableLighting();
                d.run();
                GlStateManager.enableLighting();
                d.run();
            }) - two;
            double alpha = probe(200, () -> {
                GlStateManager.disableAlpha();
                d.run();
                GlStateManager.enableAlpha();
                d.run();
            }) - two;
            double cull = probe(200, () -> {
                GlStateManager.disableCull();
                d.run();
                GlStateManager.enableCull();
                d.run();
            }) - two;
            double shade = probe(200, () -> {
                GlStateManager.shadeModel(GL11.GL_SMOOTH);
                d.run();
                GlStateManager.shadeModel(GL11.GL_FLAT);
                d.run();
            }) - two;
            double colour = probe(200, () -> {
                GlStateManager.color(0.5F, 0.5F, 0.5F, 1);
                d.run();
                GlStateManager.color(1, 1, 1, 1);
                d.run();
            }) - two;
            double lightmap = probe(200, () -> {
                OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240, 240);
                d.run();
                OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
                d.run();
            }) - two;
            double offset = probe(200, () -> {
                GlStateManager.enablePolygonOffset();
                GlStateManager.doPolygonOffset(-1, -2);
                d.run();
                GlStateManager.disablePolygonOffset();
                d.run();
            }) - two;
            // как у светодиодов печати: текстура выключена, свет полный
            OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240, 240);
            GlStateManager.disableTexture2D();
            double d4off = probe(200, d);
            list = GLAllocation.generateDisplayLists(1);
            GlStateManager.glNewList(list, GL11.GL_COMPILE);
            d.run();
            GlStateManager.glEndList();
            int l = list;
            double dl = probe(200, () -> GlStateManager.callList(l));
            vbo = OpenGlHelper.glGenBuffers();
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vbo);
            OpenGlHelper.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, org.lwjgl.BufferUtils.createByteBuffer(48), GL15.GL_STATIC_DRAW);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            int v = vbo;
            double range1 = probe(200, () -> {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, v);
                GlStateManager.glVertexPointer(3, GL11.GL_FLOAT, 12, 0);
                GlStateManager.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                GlStateManager.glDrawArrays(GL11.GL_QUADS, 0, 4);
                GlStateManager.glDisableClientState(GL11.GL_VERTEX_ARRAY);
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            });
            double range12 = probe(100, () -> {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, v);
                GlStateManager.glVertexPointer(3, GL11.GL_FLOAT, 12, 0);
                GlStateManager.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                for (int i = 0; i < 12; i++) { // как 12 наборов светодиодов подряд: свой цвет на каждый вызов
                    GlStateManager.resetColor();
                    GlStateManager.color(0.5F + i * 0.01F, 0.5F, 0.5F, 1);
                    GlStateManager.glDrawArrays(GL11.GL_QUADS, 0, 4);
                }
                GlStateManager.glDisableClientState(GL11.GL_VERTEX_ARRAY);
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            }) / 12;
            RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest load gl cost (%s), microseconds on the processor side: drawing call of 4 vertices %.2f, of 400 vertices %.2f, "
                            + "of 4000 vertices %.2f; with the texture off: drawing call of 4 vertices %.2f, display list %.2f, range from an own buffer %.2f, the same 12 in a row with a colour each %.2f per call; "
                            + "a state change before one drawing call and back before the next one, over two plain calls: texture off and on %.2f, additive blending with no depth writing %.2f "
                            + "(the function set before switching on and restored after switching off, as the mod does now: %.2f), alpha blending %.2f, blending function only %.2f, blending switched on again while it is on %.2f, depth writing only %.2f, lighting %.2f, alpha test %.2f, face culling %.2f, smooth shading %.2f, colour %.2f, "
                            + "light map coordinates %.2f, polygon offset %.2f",
                    mode, d4, d400, d4000, d4off, dl, range1, range12, tex, blend, blendNew, blendAlpha, func, again, depth, lighting, alpha, cull, shade, colour, lightmap, offset));
        } catch (Throwable e) {
            RenderDebug.always(machine(), "mrtest load gl cost (" + mode + "): failed - " + e);
        } finally {
            if (vbo != 0) {
                GlStateManager.glDisableClientState(GL11.GL_VERTEX_ARRAY);
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                OpenGlHelper.glDeleteBuffers(vbo);
            }
            if (list >= 0) {
                GLAllocation.deleteDisplayLists(list, 1);
            }
            GlStateManager.disablePolygonOffset();
            GlStateManager.shadeModel(GL11.GL_FLAT);
            GlStateManager.enableCull();
            GlStateManager.enableAlpha();
            GlStateManager.enableLighting();
            GlStateManager.depthMask(true);
            GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
            GlStateManager.disableBlend();
            GlStateManager.enableTexture2D();
            GlStateManager.resetColor();
            GlStateManager.color(1, 1, 1, 1);
            OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
        }
    }

    /** Все машины растут: стадии 0–5 с 40 % по кругу; машина теста — мышцы. */
    private static void loadGrow() {
        TestField.each(i -> "grow" + i % 6);
        server("poweron");
        server("grow4");
    }

    /**
     * 5н-Т (Антон 16.12): десятки машин одновременно. Одна машина — точка отсчёта; затем поле (LOAD_COLS × LOAD_ROWS мест):
     * развёртывание, рост по пресетам качества, срыв и затягивание полей у половины, деструктор / распад погибшего /
     * отпускание по третям. С шейдерпаком и без него. В каждом окне — время кадра целиком и время отрисовки мода на кадр
     * экрана (среднее, срединное, 1 % худших, худший), тик сервера. Снимков по шагам нет (снимок останавливает кадр и
     * портит замер, Антон 16.12 01:02) — два общих кадра вне окон замера. В конце поле убирается.
     */
    private static List<Step> planLoad() {
        List<Step> s = new ArrayList<>();
        Runnable none = () -> {
        };
        BooleanSupplier idle = () -> machine() != null && !machine().isDecaying() && !machine().getPattern().isEmpty();
        boolean pack = RenderReplicator.shaderPackInUse();
        String mode = pack ? "shaders on" : "no shader pack";
        s.add(new Step("load: frame limit off, one machine grows muscles from 40%, 4 s (the reference)", idle, () -> {
            loadUncap();
            quality(MRConfig.EffectsQuality.HIGH);
            server("poweron");
            server("grow4");
            loadMark();
        }, 4000, () -> loadLine("one machine, growth, HIGH", mode)));
        s.add(new Step("load: the field is being built", () -> true, () -> TestField.build(LOAD_COLS, LOAD_ROWS, LOAD_STEP), 300, none));
        s.add(new Step("load: the field deploys, 5 s", () -> TestField.ready() && (TestField.seen() == TestField.count() || System.currentTimeMillis() - waitStart > 5000), () -> {
            RenderDebug.always(machine(), "mrtest load: " + TestField.note() + "; seen by the client " + TestField.seen());
            expect(TestField.count() >= 20, "load: the field has only " + TestField.count() + " machines - " + TestField.note());
            if (!TestBench.view(9, 0)) {
                RenderDebug.always(machine(), "mrtest load: no free place 9 blocks in front of the test machine - the view stays");
            }
            loadMark();
        }, 5000, () -> loadLine("deployment of the field", mode)));
        loadSteps(s, mode, "", true);
        if (pack) {
            shaderSteps(s, false);
            loadSteps(s, "shaders off", "_noshaders", false);
            shaderSteps(s, true);
        } else {
            RenderDebug.always(machine(), "mrtest load: no shader pack in use, one pass only");
        }
        s.add(new Step("load: the field is removed, 2 s", () -> true, () -> {
            TestField.remove();
            TestBench.viewHome();
        }, 2000, () -> {
            RenderDebug.always(machine(), "mrtest load: " + TestField.note());
            expect(TestField.ready() && TestField.count() == 0, "load: the field was not removed - " + TestField.note());
        }));
        return s;
    }

    private static void loadSteps(List<Step> s, String mode, String tag, boolean shots) {
        Runnable none = () -> {
        };
        MRConfig.EffectsQuality[] presets = {MRConfig.EffectsQuality.HIGH, MRConfig.EffectsQuality.MEDIUM, MRConfig.EffectsQuality.LOW, MRConfig.EffectsQuality.POTATO};
        for (MRConfig.EffectsQuality q : presets) {
            if (q == MRConfig.EffectsQuality.HIGH) {
                // цена вызовов OpenGL в этой игре (Actinium, шейдерпак или без него): по ней выбираются следующие правки
                s.add(new Step("load (" + mode + "): cost of OpenGL calls, 0.8 s", () -> true, () -> RenderReplicator.dbgProbe = () -> glProbe(mode), 800, () -> {
                    if (RenderReplicator.dbgProbe != null) {
                        RenderReplicator.dbgProbe = null;
                        RenderDebug.always(machine(), "mrtest load gl cost (" + mode + "): not measured, no machine was drawn in the main pass");
                    }
                }));
            }
            if (q == MRConfig.EffectsQuality.HIGH) {
                // поля у машин формируются 1,6 с и в это время считаются на процессоре: окно роста начинается после них
                // (прогон 55: окно шло сразу за развёртыванием, и в рост попадала цена формирования)
                s.add(new Step("load (" + mode + ") HIGH: all machines start to grow, the fields form, 2.5 s (not measured)", () -> true, () -> {
                    quality(q);
                    loadGrow();
                }, 2500, none));
            }
            if (q == MRConfig.EffectsQuality.HIGH) {
                // Оптимизация 13: изнанка, кромка и светодиоды печати рисуются после проекторов одним заходом. Сравнение с
                // прежним порядком — кадрами по очереди (по 8 кадров, первый после смены не в счёт): фон ПК за окно плывёт
                // (прогон 66: два окна подряд разошлись на 5–25 % в частях, которых правка не касалась), а так он общий
                s.add(new Step("load (" + mode + ") HIGH: all machines grow, old and new order of the clone print parts by turns, 6 s", () -> true, () -> {
                    quality(q);
                    loadGrow();
                    java.util.Arrays.fill(lOrdNs, 0);
                    java.util.Arrays.fill(lOrdN, 0);
                    lOrdLast = null;
                    lOrdFrame = 0;
                    CloneRenderer.lateOff = true;
                    lOrderAb = true;
                    loadMark();
                }, 6000, () -> {
                    lOrderAb = false;
                    CloneRenderer.lateOff = false;
                    loadLine("growth, HIGH, old and new order of the print parts by turns", mode); // общая строка окна (и конец замера)
                    RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest load print parts order (%s), growth, HIGH, frames taken by turns, ms per screen frame: "
                                    + "old order - frame %.3f, mod drawing %.3f, clone in the main pass %.3f, clone in the shadow pass %.3f (%d frames) | "
                                    + "new order - frame %.3f, mod drawing %.3f, clone in the main pass %.3f, clone in the shadow pass %.3f (%d frames)", mode,
                            ordMs(0, 0), ordMs(0, 1), ordMs(0, 2), ordMs(0, 3), lOrdN[0], ordMs(1, 0), ordMs(1, 1), ordMs(1, 2), ordMs(1, 3), lOrdN[1]));
                    expect(lOrdN[0] > 20 && lOrdN[1] > 20, "load: too few frames in the comparison of the print parts order (" + mode + "): " + lOrdN[0] + " and " + lOrdN[1]);
                }));
                if (shots) {
                    s.add(new Step("load (" + mode + "): overview shot, growth, old order", () -> true, () -> CloneRenderer.lateOff = true, 600, none)
                            .shots("load_growth_old" + tag, 0.5F));
                }
            }
            s.add(new Step("load (" + mode + ") " + q + ": all machines grow, stages 0-5 from 40%, 5 s", () -> true, () -> {
                quality(q);
                loadGrow();
                CloneRenderer.lateOff = false;
                lLate0[0] = CloneRenderer.dbgLateOps;
                lLate0[1] = CloneRenderer.dbgLateFlush;
                lLate0[2] = CloneRenderer.dbgLateOver;
                loadMark(!shots);
            }, 5000, () -> {
                loadLine("growth, " + q, mode);
                long ops = CloneRenderer.dbgLateOps - lLate0[0], fl = CloneRenderer.dbgLateFlush - lLate0[1];
                RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest load late print parts growth, %s (%s): %d cut, edge glow and LED parts drawn after the "
                                + "projectors in %d renderer passes (%.1f per pass); did not fit the queue: %d", q, mode, ops, fl, fl == 0 ? 0 : ops / (double) fl,
                        CloneRenderer.dbgLateOver - lLate0[2]));
                if (q == MRConfig.EffectsQuality.HIGH) {
                    expect(ops > 0, "load: no late print parts in the growth window (" + mode + ")");
                }
            }));
            if (q != MRConfig.EffectsQuality.HIGH) {
                continue;
            }
            if (shots) { // общий кадр — вне окна замера
                // заодно сверка расчёта видеокарты с процессором на трёх машинах (строки «check against the processor»)
                s.add(new Step("load (" + mode + "): overview shot, growth", () -> true, () -> HoldField.dbgGpuCheck = 3, 600, none).shots("load_growth" + tag, 0.5F));
            }
            lensShots(s, mode, tag, false); // линзы вблизи при росте — до окон отсечения: их снимки нужны, даже если дальше сбой
            hiddenSteps(s, mode, tag, shots);
            s.add(new Step("load (" + mode + ") HIGH: every second machine loses power, its field tears, 3 s", () -> true, () -> {
                TestField.each(i -> i % 2 == 0 ? "poweroff" : null);
                loadMark(!shots);
            }, 3000, () -> loadLine("half of the machines without power, HIGH", mode)));
            s.add(new Step("load (" + mode + ") HIGH: power back, the fields heal, 3 s", () -> true, () -> {
                TestField.each(i -> i % 2 == 0 ? "poweron" : null);
                loadMark(!shots);
            }, 3000, () -> loadLine("power back, HIGH", mode)));
            s.add(new Step("load (" + mode + ") HIGH: a third under the destructor, a third dead, a third ready, 4 s", () -> true, () -> {
                TestField.each(i -> i % 3 == 0 ? "trash" : i % 3 == 1 ? "die" : "ready");
                server("trash");
                loadMark(!shots);
            }, 4000, () -> loadLine("destructor, decay and release, HIGH", mode)).mid(() -> TestField.each(i -> i % 3 == 1 ? "decayfast" : null)));
            if (shots) {
                // заодно сверка своих буферов поля с массивами прежнего пути на четырёх машинах (строки «check against the vertex arrays»)
                s.add(new Step("load (" + mode + "): overview shot, destructor", () -> true, () -> {
                    HoldField.dbgOwnCheck = 4;
                    HoldField.dbgBatchCheck = 4; // и четыре машины пачки — против расчёта по одной машине
                }, 600, none).shots("load_destructor" + tag, 0.5F));
            }
            s.add(new Step("load (" + mode + "): the bodies are gone, the patterns are back, 1 s",
                    () -> machine() != null && !machine().isDecaying() && TestField.decaying() == 0 || System.currentTimeMillis() - waitStart > 25000, () -> {
                        RenderDebug.always(machine(), "mrtest load: bodies taken apart after " + (System.currentTimeMillis() - waitStart) + " ms, still taken apart " + TestField.decaying());
                        TestField.each(i -> i % 3 == 0 ? "pattern" : null);
                        server("pattern");
                    }, 1000, none));
        }
        s.add(new Step("load (" + mode + "): back to HIGH, the chambers open, 1.5 s", () -> true, () -> quality(MRConfig.EffectsQuality.HIGH), 1500, none));
        lensShots(s, mode, tag, true);
    }

    /**
     * Отсечение невидимого (Антон 18.12), три окна на Высоком при росте: камера за рядами машин (видны глухие задние
     * стенки) — проверка задней стенки выключена и включена по очереди; камера отвёрнута от машин; за полем машины в
     * глухой каменной комнате (как подземная база: закрыты блоками со всех сторон) — запрос видимости выключен и включён
     * по очереди.
     */
    private static void hiddenSteps(List<Step> s, String mode, String tag, boolean shots) {
        Runnable none = () -> {
        };
        int back = (LOAD_ROWS - 1) * LOAD_STEP + 6;
        s.add(new Step("load (" + mode + ") HIGH: the camera goes behind the rows of machines, 1.5 s (not measured)", () -> true, () -> {
            quality(MRConfig.EffectsQuality.HIGH);
            loadGrow();
            if (!TestBench.view(-back, 0)) {
                RenderDebug.always(machine(), "mrtest load: no free place " + back + " blocks behind the test machine - the view stays in front");
            }
        }, 1500, none));
        s.add(new Step("load (" + mode + ") HIGH: camera behind the rows, the back wall check off and on by turns, 5 s", () -> true, () -> {
            loadMark();
            turnsStart(8, v -> MachineCull.backOff = v == 0);
        }, 5000, () -> {
            turnsStop();
            loadLine("growth, HIGH, camera behind the rows", mode);
            RenderDebug.always(machine(), turnsLine("mrtest load back wall (" + mode + ")", "every machine in view is drawn inside", "machines seen from behind their blind back wall are skipped"));
            expect(tN[0] > 20 && tN[1] > 20, "load: too few frames in the comparison of the back wall check (" + mode + "): " + tN[0] + " and " + tN[1]);
        }));
        if (shots) {
            s.add(new Step("load (" + mode + "): shot from behind the rows", () -> true, none, 600, none).shots("load_behind" + tag, 0.5F));
        }
        s.add(new Step("load (" + mode + ") HIGH: the camera is back in front and turns away from the machines, 1.5 s (not measured)", () -> true, () -> {
            TestBench.view(9, 0);
            TestBench.away(true);
        }, 1500, none));
        s.add(new Step("load (" + mode + ") HIGH: camera turned away from the machines, the shadow check off and on by turns, 4 s", () -> true, () -> {
            loadMark();
            turnsStart(8, v -> MachineCull.shadowOff = v == 0);
        }, 4000, () -> {
            turnsStop();
            loadLine("growth, HIGH, camera turned away from the machines", mode);
            RenderDebug.always(machine(), turnsLine("mrtest load shadows out of view (" + mode + ")", "every machine is drawn into the shadow pass",
                    "machines whose shadow cannot reach the view are skipped") + String.format(Locale.ROOT,
                    "; the sun ray from the shadow pass matrix (%.3f, %.3f, %.3f)", MachineCull.dbgLx, MachineCull.dbgLy, MachineCull.dbgLz));
            expect(tN[0] > 20 && tN[1] > 20, "load: too few frames in the comparison of the shadow check (" + mode + "): " + tN[0] + " and " + tN[1]);
            // прогон 72: игра отдавала машины за спиной камеры, и мод рисовал их, пока ответ видеокарты был в пути
            expect(lShownMain == 0, "load: machines behind the camera were drawn " + lShownMain + " times in the window with the camera turned away (" + mode + ")");
            TestBench.away(false);
        }));
        if ("shaders on".equals(mode)) { // без пака прохода теней нет
            // Оптимизация 15 (21.12): сколько вообще стоит нутро машин в проходе теней, когда машины в кадре, — потолок
            // выигрыша от упрощённой тени клона и проекторов; в половине кадров нутро в проход теней не рисуется (только тест)
            s.add(new Step("load (" + mode + ") HIGH: the camera looks at the machines again, 1 s (not measured)", () -> true, none, 1000, none));
            s.add(new Step("load (" + mode + ") HIGH: machines in view, the interior in the shadow pass off and on by turns, 4 s", () -> true, () -> {
                loadMark();
                turnsStart(8, v -> MachineCull.shadowNone = v == 0);
            }, 4000, () -> {
                turnsStop();
                MachineCull.shadowNone = false;
                loadLine("growth, HIGH, the interior in the shadow pass by turns", mode);
                RenderDebug.always(machine(), turnsLine("mrtest load interior in the shadow pass (" + mode + ")",
                        "no machine draws its interior into the shadow pass (test only: the ceiling of a simpler shadow)",
                        "the interior is drawn into the shadow pass as the player sees it"));
                expect(tN[0] > 20 && tN[1] > 20, "load: too few frames in the comparison of the interior in the shadow pass (" + mode + "): " + tN[0] + " and " + tN[1]);
            }));
            // 25.12: предел теней нутра по дальности (MachineCull.SHADOW_FAR) — замер кадрами по очереди и парные снимки с
            // одного места: в полдень солнце за машинами, во второй половине дня светит в боковые стёкла
            s.add(new Step("load (" + mode + ") HIGH: the interior in the shadow pass only within 12 blocks and everywhere by turns, 4 s", () -> true, () -> {
                loadMark();
                turnsStart(8, v -> MachineCull.shadowFar = v == 0 ? 0 : MachineCull.SHADOW_FAR);
            }, 4000, () -> {
                turnsStop();
                loadLine("growth, HIGH, the interior in the shadow pass by distance", mode);
                RenderDebug.always(machine(), turnsLine("mrtest load shadows by distance (" + mode + ")",
                        "the interior is drawn into the shadow pass at any distance (test only)", "the interior is drawn into the shadow pass only within 12 blocks"));
                expect(tN[0] > 20 && tN[1] > 20, "load: too few frames in the comparison of the shadows by distance (" + mode + "): " + tN[0] + " and " + tN[1]);
            }));
            for (boolean side : new boolean[] {false, true}) {
                String sun = side ? "the sun shines into the side glass" : "noon", sfx = (side ? "_side" : "") + tag;
                if (side) {
                    s.add(new Step("load (" + mode + ") HIGH: afternoon, " + sun + ", 2.5 s (not measured)", () -> true, () -> TestBench.timeOfDay(9000), 2500, none));
                }
                s.add(new Step("load (" + mode + ") HIGH: shot with the interior shadows only within 12 blocks, " + sun, () -> true, none, 800, none).mid(() -> shot("shadow_12" + sfx)));
                s.add(new Step("load (" + mode + ") HIGH: shot with the interior shadows everywhere, " + sun, () -> true, () -> MachineCull.shadowFar = 0, 800,
                        () -> MachineCull.shadowFar = MachineCull.SHADOW_FAR).mid(() -> shot("shadow_all" + sfx)));
            }
            s.add(new Step("load (" + mode + ") HIGH: noon again, 2.5 s (not measured)", () -> true, () -> TestBench.timeOfDay(TestBench.noon()), 2500, none));
        }
        // Прогон 72: на этих шагах Антон увидел сильную просадку и серую растянутую текстуру на половине неба, а снимков и
        // замера здесь не было. Теперь есть и то, и другое; причину ищет отдельная команда /mrtest sky (planSky)
        s.add(new Step("load (" + mode + ") HIGH: the sky before the closed room is built", () -> true, none, 800, none).mid(() -> shot("room_before" + tag)));
        s.add(new Step("load (" + mode + ") HIGH: a closed stone room with machines is built behind the field", () -> true, () ->
                TestField.bury(LOAD_COLS, LOAD_ROWS, LOAD_STEP), 300, none));
        s.add(roomStep("deployment of the machines in the closed room", "the machines in the closed room deploy, 7.5 s", mode, tag, "deploy", TestField::ready, () ->
                RenderDebug.always(machine(), "mrtest load: " + TestField.note()), 7500, 0.1F, 0.8F));
        s.add(roomStep("growth starts, machines in the closed room", "all machines grow, the fields form, 2.5 s", mode, tag, "form", () -> true, TestRun::loadGrow, 2500, 0.1F, 0.5F));
        s.add(new Step("load (" + mode + ") HIGH: machines in a closed room, the visibility query off and on by turns, 6 s", () -> true, () -> {
            loadMark();
            turnsStart(16, v -> MachineCull.queryOff = v == 0);
        }, 6000, () -> {
            turnsStop();
            loadLine("growth, HIGH, machines in a closed room behind the field", mode);
            RenderDebug.always(machine(), turnsLine("mrtest load covered machines (" + mode + "), " + TestField.buried() + " machines in the closed room",
                    "no visibility queries, every machine the game hands over is drawn", "machines covered by blocks are skipped"));
            expect(TestField.buried() > 0, "load: no machines stand in the closed room behind the field (" + mode + ") - " + TestField.note());
            expect(tN[0] > 20 && tN[1] > 20, "load: too few frames in the comparison of the visibility query (" + mode + "): " + tN[0] + " and " + tN[1]);
        }).shots("room_grow_gui" + tag, 0.5F));
        s.add(new Step("load (" + mode + ") HIGH: the closed room is removed", () -> true, TestField::unbury, 300, none));
        s.add(new Step("load (" + mode + ") HIGH: the ground is back, 1 s", TestField::ready, () -> {
            RenderDebug.always(machine(), "mrtest load: " + TestField.note());
            expect(!TestField.room(), "load: the closed room was not removed - " + TestField.note());
        }, 1000, none));
    }

    /** Шаг с машинами в закрытой комнате: замер и серия снимков (снимок сам стоит долгого кадра — смотреть на медиану). */
    private static Step roomStep(String window, String what, String mode, String tag, String shot, BooleanSupplier when, Runnable start, long ms, float... at) {
        return new Step("load (" + mode + ") HIGH: " + what, when, () -> {
            start.run();
            loadMark();
        }, ms, () -> loadLine(window, mode)).shots("room_" + shot + "_gui" + tag, at);
    }

    /**
     * /mrtest sky: серая растянутая текстура на небе (Антон 24.12). Прогон 73: она стоит и тогда, когда отрисовщик машин не
     * рисует ничего, — остались корпуса машин в сетке чанка, камень комнаты и Distant Horizons. Те же условия, что в
     * /mrtest load (поле растёт, за ним закрытая комната с машинами), затем подозреваемые убираются по одному. У каждой
     * проверки — снимок, доля неба, не похожего на снимок до комнаты, медиана кадра и глубина верха кадра: на каком
     * расстоянии стоит то, что закрыло небо (глубина 1 — сетка чанков там ничего не рисовала). Distant Horizons —
     * последним: его переключение заставляет Actinium собирать шейдерпак заново (около минуты).
     */
    private static List<Step> planSky() {
        List<Step> s = new ArrayList<>();
        Runnable none = () -> {
        };
        BooleanSupplier idle = () -> machine() != null && !machine().isDecaying() && !machine().getPattern().isEmpty();
        skyBase = null;
        skyAll.setLength(0);
        s.add(new Step("sky: the field is being built", idle, () -> {
            loadUncap();
            quality(MRConfig.EffectsQuality.HIGH);
            TestField.build(LOAD_COLS, LOAD_ROWS, LOAD_STEP);
        }, 300, none));
        s.add(new Step("sky: the field deploys, 7.5 s", () -> TestField.ready() && (TestField.seen() == TestField.count() || System.currentTimeMillis() - waitStart > 5000), () ->
                TestBench.view(9, 0), 7500, none));
        s.add(new Step("sky: the field grows, 3 s", () -> true, TestRun::loadGrow, 3000, none));
        s.add(skyCheck("before", "before the closed room"));
        skyRoom(s, "the closed room with machines", true, true);
        s.add(skyCheck("room", "closed room with machines"));
        skyBody(s, "without the glass of the bodies", ReplicatorBakedModel.HIDE_GLASS);
        s.add(skyCheck("noglass", "room, bodies without glass"));
        skyBody(s, "without the opaque part of the bodies", ReplicatorBakedModel.HIDE_BODY);
        s.add(skyCheck("glassonly", "room, only the glass of the bodies"));
        skyBody(s, "without the bodies", ReplicatorBakedModel.HIDE_ALL);
        s.add(skyCheck("nobody", "room, no bodies in the chunk mesh"));
        skyBody(s, "with whole bodies", 0);
        s.add(skyCheck("again", "room, whole bodies again"));
        // то же с других мест: где на самом деле стоят эти стены
        int back = (LOAD_ROWS - 1) * LOAD_STEP + 6;
        s.add(new Step("sky: the view from behind the room, 1.5 s", () -> true, () -> TestBench.view(-back - 40, 0), 1500, none));
        s.add(skyCheck("behind", "room, the view from behind it"));
        s.add(new Step("sky: the view from the side, 1.5 s", () -> true, () -> TestBench.view(9, 40), 1500, none));
        s.add(skyCheck("side", "room, the view from the side"));
        s.add(new Step("sky: back in front, 1.5 s", () -> true, () -> TestBench.view(9, 0), 1500, none));
        skyRoom(s, "the stone box without machines", true, false);
        s.add(skyCheck("stone", "stone box, no machines"));
        skyRoom(s, "the machines without the stone box", false, true);
        s.add(skyCheck("open", "machines at the same places, no stone box"));
        skyRoom(s, "the closed room with machines", true, true);
        s.add(skyCheck("room2", "closed room with machines, built again"));
        s.add(new Step("sky: Distant Horizons is switched off, the shader pack loads again (about a minute)", () -> true, () -> lodSwitch(false), 500, none));
        s.add(new Step("sky: the world is drawn again without Distant Horizons, 8 s", skyDrawn(), none, 8000, none));
        s.add(skyCheck("nodh", "room, Distant Horizons draws nothing"));
        s.add(new Step("sky: the machines of the room grow, 2.5 s", () -> true, TestRun::loadGrow, 2500, none));
        s.add(skyCheck("grow", "room, the machines grow, Distant Horizons draws nothing"));
        s.add(new Step("sky: the results", () -> true, () -> RenderDebug.always(machine(), "mrtest sky, all checks: " + skyAll), 100, none));
        return s;
    }

    /** Прежняя комната убирается, новая строится; 2,5 с на сборку чанков (развёртывание машин на текстуру не влияет). */
    private static void skyRoom(List<Step> s, String what, boolean stone, boolean machines) {
        s.add(new Step("sky: the place behind the field is cleared", TestField::ready, TestField::unbury, 1000, () -> {
        }));
        s.add(new Step("sky: " + what + " is built", TestField::ready, () -> TestField.bury(LOAD_COLS, LOAD_ROWS, LOAD_STEP, stone, machines), 300, () -> {
        }));
        s.add(new Step("sky: " + what + " stands, 2.5 s", TestField::ready, () -> RenderDebug.always(machine(), "mrtest sky: " + TestField.note()), 2500, () -> {
        }));
    }

    private static void skyBody(List<Step> s, String what, int hide) {
        s.add(new Step("sky: the chunk sections of the room are rebuilt " + what + ", 1 s", () -> true, () -> {
            ReplicatorBakedModel.dbgHide = hide;
            TestField.remeshRoom();
        }, 1000, () -> {
        }));
    }

    /** С начала ожидания нарисовано не меньше 60 кадров (после загрузки шейдерпака мир рисуется не сразу). */
    private static BooleanSupplier skyDrawn() {
        int[] from = {-1};
        return () -> {
            if (from[0] < 0) {
                from[0] = skyFrames;
            }
            return skyFrames - from[0] >= 60;
        };
    }

    private static Step skyCheck(String shot, String what) {
        return new Step("sky check: " + what + ", 1.2 s", () -> true, () -> {
            skyDiff = -1;
            skyDepth = "";
            skyFrames = 0;
            skyLast = 0;
        }, 1200, () -> {
            int n = Math.min(skyFrames, SKY_MS.length);
            float[] f = java.util.Arrays.copyOf(SKY_MS, n);
            java.util.Arrays.sort(f);
            float ms = n == 0 ? 0 : f[n / 2];
            String line = String.format(Locale.ROOT, "%s - %s, frame %.1f ms (%.0f fps, %d frames), what covers the sky: %s", what,
                    skyDiff < 0 ? "no picture" : String.format(Locale.ROOT, "sky changed %.0f%%", skyDiff * 100), ms, ms > 0 ? 1000 / ms : 0, n, skyFar);
            skyAll.append(skyAll.length() == 0 ? "" : "; ").append(line);
            RenderDebug.always(machine(), "mrtest sky check: " + line);
            RenderDebug.always(machine(), "mrtest sky depth: " + what + ": " + skyDepth);
        }).mid(() -> {
            skyProbe = true;
            shot("sky_" + shot);
        });
    }

    private static final float[] SKY_MS = new float[2048];
    private static int skyFrames;
    private static long skyLast;
    private static boolean skyProbe;
    private static String skyDepth = "", skyFar = "";

    /**
     * Глубина верха кадра (сетка 7 × 4 точек) в конце мира: место в мире того, что там нарисовано. Глубина 1 — ни чанки, ни
     * модели там не рисовались: видно небо, Distant Horizons (у него своя глубина) или картинка последней обработки.
     */
    @SubscribeEvent
    public static void onWorldLast(net.minecraftforge.client.event.RenderWorldLastEvent event) {
        if (!skyProbe) {
            return;
        }
        skyProbe = false;
        Minecraft mc = Minecraft.getMinecraft();
        net.minecraft.entity.Entity e = mc.getRenderViewEntity();
        if (e == null) {
            return;
        }
        try {
            java.nio.FloatBuffer b = org.lwjgl.BufferUtils.createFloatBuffer(16);
            float[] m = new float[16], p = new float[16];
            GlStateManager.getFloat(GL11.GL_MODELVIEW_MATRIX, b);
            b.get(m);
            b.clear();
            GlStateManager.getFloat(GL11.GL_PROJECTION_MATRIX, b);
            b.get(p);
            float pt = event.getPartialTicks();
            double cx = e.lastTickPosX + (e.posX - e.lastTickPosX) * pt, cy = e.lastTickPosY + (e.posY - e.lastTickPosY) * pt, cz = e.lastTickPosZ + (e.posZ - e.lastTickPosZ) * pt;
            StringBuilder out = new StringBuilder(String.format(Locale.ROOT, "projection %.4f %.4f %.6f %.4f;", p[0], p[5], p[10], p[14]));
            int far = 0, near = 0;
            float min = Float.MAX_VALUE, max = 0;
            for (int j = 0; j < 4; j++) {
                for (int i = 0; i < 7; i++) {
                    float u = 0.05F + i * 0.15F, v = 0.68F + j * 0.09F;
                    b.clear();
                    GL11.glReadPixels((int) (u * mc.displayWidth), (int) (v * mc.displayHeight), 1, 1, GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, b);
                    float d = b.get(0);
                    if (d >= 1) {
                        far++;
                        out.append(String.format(Locale.ROOT, " (%.2f %.2f) none;", u, v));
                        continue;
                    }
                    near++;
                    float z = -p[14] / (d * 2 - 1 + p[10]), x = -z * (u * 2 - 1 + p[8]) / p[0], y = -z * (v * 2 - 1 + p[9]) / p[5];
                    float dist = (float) Math.sqrt(x * x + y * y + z * z);
                    min = Math.min(min, dist);
                    max = Math.max(max, dist);
                    float ex = x - m[12], ey = y - m[13], ez = z - m[14];
                    out.append(String.format(Locale.ROOT, " (%.2f %.2f) depth %.6f at %.1f %.1f %.1f, %.0f blocks away;", u, v, d,
                            cx + m[0] * ex + m[1] * ey + m[2] * ez, cy + m[4] * ex + m[5] * ey + m[6] * ez, cz + m[8] * ex + m[9] * ey + m[10] * ez, dist));
                }
            }
            skyFar = near == 0 ? "nothing in the depth of the game" : String.format(Locale.ROOT, "%d of %d points drawn by the game, %.0f to %.0f blocks away", near, near + far, min, max);
            skyDepth = out.toString();
            int err = GL11.glGetError();
            if (err != 0) {
                skyDepth += " GL error " + err;
            }
        } catch (Throwable t) {
            skyFar = "depth not read";
            skyDepth = "not read: " + t;
        }
    }

    /** Верх кадра (небо) сеткой средних яркостей: образец до постройки комнаты и доля клеток, ушедших от него дальше 30 из 255. */
    private static final int SKY_W = 64, SKY_H = 20;
    private static float[] skyBase;
    private static float skyDiff;
    private static final StringBuilder skyAll = new StringBuilder();

    private static void sky(String name, BufferedImage img) {
        int cw = img.getWidth() / SKY_W, ch = img.getHeight() * 3 / 10 / SKY_H;
        if (cw < 1 || ch < 1) {
            return;
        }
        float[] g = new float[SKY_W * SKY_H];
        for (int i = 0; i < g.length; i++) {
            int x0 = i % SKY_W * cw, y0 = i / SKY_W * ch, n = 0;
            for (int y = y0; y < y0 + ch; y += 4) {
                for (int x = x0; x < x0 + cw; x += 4, n++) {
                    int c = img.getRGB(x, y);
                    g[i] += (c >> 16 & 255) * 0.3F + (c >> 8 & 255) * 0.59F + (c & 255) * 0.11F;
                }
            }
            g[i] /= n;
        }
        if (name.contains("_before")) {
            skyBase = g;
            skyDiff = 0;
        } else if (skyBase != null) {
            int far = 0;
            for (int i = 0; i < g.length; i++) {
                far += Math.abs(g[i] - skyBase[i]) > 30 ? 1 : 0;
            }
            skyDiff = far / (float) g.length;
        }
        RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest shot %s: the sky differs from the picture before the closed room in %.0f%% of the upper part", name, skyDiff * 100));
    }

    /**
     * Distant Horizons через его API (без зависимости мода от него): рисовать или нет. Файл настроек не меняется — это
     * значение поверх настройки, в конце прогона оно снимается (loadEnd).
     */
    private static boolean lodOff;

    /** Метод API по имени — через открытый интерфейс: сами классы Distant Horizons могут быть закрыты. */
    private static Object lodCall(Object on, String name, Object... args) throws ReflectiveOperationException {
        for (Class<?> c = on.getClass(); c != null; c = c.getSuperclass()) {
            java.util.ArrayDeque<Class<?>> todo = new java.util.ArrayDeque<>(java.util.Arrays.asList(c.getInterfaces()));
            while (!todo.isEmpty()) {
                Class<?> i = todo.poll();
                for (java.lang.reflect.Method m : i.getMethods()) {
                    if (m.getName().equals(name) && m.getParameterCount() == args.length) {
                        return m.invoke(on, args);
                    }
                }
                todo.addAll(java.util.Arrays.asList(i.getInterfaces()));
            }
        }
        throw new NoSuchMethodException(on.getClass().getName() + "." + name);
    }

    private static void lodSwitch(boolean on) {
        if (on && !lodOff) {
            return;
        }
        String r;
        try {
            Object configs = Class.forName("com.seibel.distanthorizons.api.DhApi$Delayed").getField("configs").get(null);
            Object value = lodCall(lodCall(configs, "graphics"), "renderingEnabled");
            Object was = lodCall(value, "getValue");
            if (on) {
                lodCall(value, "clearValue");
            } else if (Boolean.TRUE.equals(was)) {
                lodOff = true; // до вызова: сбой посередине тоже вернёт loadEnd
                lodCall(value, "setValue", Boolean.FALSE);
            }
            Object now = lodCall(value, "getValue");
            if (on) {
                lodOff = !Boolean.TRUE.equals(now);
            }
            r = "before " + was + ", now " + now;
        } catch (Throwable t) {
            r = "not possible: " + t;
        }
        RenderDebug.always(machine(), "mrtest load: Distant Horizons rendering " + (on ? "back on" : "off") + ": " + r);
    }

    /**
     * Линзы излучателей вблизи (18.12): пол сверху через стекло и потолок снизу, при росте (свои цвета ядра) или у готового
     * клона (ready: зелёное состояние). По журналу — что линзы посчитаны и нарисованы; вид — по снимкам lens_*.
     */
    private static void lensShots(List<Step> s, String mode, String tag, boolean ready) {
        Runnable none = () -> {
        };
        String state = ready ? "ready clone" : "growth", name = ready ? "_ok" : "";
        s.add(new Step("load (" + mode + "): emitter lens of the floor close up, " + state + ", 2 s", () -> true, () -> {
            if (ready) {
                TestField.each(i -> "ready");
                server("ready");
            } else {
                loadGrow();
            }
            TestBench.view(1.3, 0);
            TestBench.aim(0, -0.86);
            emitterMark(L_EM0);
        }, 2000, () -> {
            long[] em = new long[L_EM0.length];
            emitterMark(em);
            RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest load lens close up, %s (%s): lens cells %d in %d frames, plate faces %d, glow faces %d; %s",
                    state, mode, em[1] - L_EM0[1], em[0] - L_EM0[0], em[3] - L_EM0[3], em[4] - L_EM0[4], EmitterLens.status()));
            expect(!MRConfig.PERFORMANCE.emitterLens || em[3] > L_EM0[3] && em[4] > L_EM0[4],
                    "load: the emitter lens was not drawn in the close-up (" + mode + "): " + EmitterLens.status());
        }).shots("lens_floor" + name + tag, 0.5F));
        s.add(new Step("load (" + mode + "): emitter lens of the ceiling close up, " + state + ", 1.5 s", () -> true, () -> {
            TestBench.view(0.9, 0);
            TestBench.aim(0, 1.23);
        }, 1500, none).shots("lens_ceiling" + name + tag, 0.5F));
        s.add(new Step("load (" + mode + "): the camera is back, 1 s", () -> true, () -> {
            TestBench.aim(0, 0);
            TestBench.view(9, 0);
        }, 1000, none));
    }

    /**
     * Цвет пыли распада на светлом фоне (Антон 15–16.12: днём без шейдеров пыль белела). Короткий прогон: корзина посреди
     * роста (деструктор), срыв без питания, остаток — с шейдерпаком и без него; полдень и ясная погода ставит TestBench.
     * Смотреть: пыль красная с переходом в фиолетовый (цвет колец отката), молодая крошка и вспышка светлее в свой
     * оттенок, белой пыли нет; без шейдеров — как с шейдерпаком.
     */
    /**
     * Поле-деструктор вблизи ночью — для сравнения с раскадровкой v8 (Антон 18.12: «такое поведение поля деструктора
     * перенести в мод»): готовый клон под корзиной, волны от излучателей, встреча на поясе, схлопывание (остатки по
     * бокам). Шейдерпак как есть; снимки чаще обычного.
     */
    private static List<Step> planDestr() {
        List<Step> s = new ArrayList<>();
        // первый проход со снимками, затем ещё два без снимков — смотреть глазами (Антон 18.12: «толком разглядеть
        // поведение в моде не могу» — камера ближе, на уровне пояса)
        for (int pass = 0; pass < 3; pass++) {
            destrPass(s, pass);
        }
        s.add(new Step("destr: back to noon", () -> true, () -> {
            TestBench.timeOfDay(TestBench.noon());
            server("pattern");
            viewBack();
        }, 500, () -> {
        }));
        return s;
    }

    private static void destrPass(List<Step> s, int pass) {
        Runnable none = () -> {
        };
        boolean shots = pass == 0;
        String p = " (pass " + (pass + 1) + "/3" + (shots ? ", shots" : ", watch") + ")";
        Step st = new Step("destr: night, close view, a ready clone, 3 s" + p, () -> machine() != null && !machine().getPattern().isEmpty()
                && !machine().isDecaying(), () -> {
            TestBench.timeOfDay(18000);
            viewTo(1.7, 0);
            server("poweron");
            server("ready");
        }, 3000, none);
        s.add(shots ? st.shots("destr_ready", 0.9F) : st);
        st = new Step("destr: trash on the ready clone, waves from the emitters, 5 s" + p, () -> true, () -> server("trash"), 5000, () -> {
            TileReplicator te = machine();
            if (te == null) {
                return;
            }
            RenderDebug.always(te, String.format(Locale.ROOT, "mrtest destr: %.3f of the body left, field %s", te.getDecayLeft(0), HoldField.debugState(te)));
            expect(te.isTrashing() && te.isDestroying(), "destr: the trash did not start the destructor on the ready clone");
        });
        s.add(shots ? st.shots("destr_waves", 0.05F, 0.2F, 0.35F, 0.5F, 0.65F, 0.8F, 0.95F) : st);
        if (shots) {
            // вторая половина разборки (прогон 63 её не снимал: 9 с без снимков) — по доле оставшегося тела
            float[] left = {0.5F, 0.38F, 0.28F, 0.2F, 0.14F, 0.1F};
            for (int i = 0; i < left.length; i++) {
                float l = left[i];
                s.add(new Step(String.format(Locale.ROOT, "destr: %.0f%% of the body left", l * 100), () -> machine() != null && (!machine().isDecaying()
                        || machine().getDecayLeft(0) <= l * machine().getDecayFrom()), none, 150, none).shots(String.format(Locale.ROOT, "destr_left%02d", Math.round(l * 100)), 0.5F));
            }
        }
        st = new Step("destr: the waves meet at the belt" + p, () -> machine() != null && (!machine().isDecaying()
                || machine().getDecayLeft(0) <= 0.06F * machine().getDecayFrom()), none, 1500, none);
        s.add(shots ? st.shots("destr_meet", 0.1F, 0.4F, 0.7F, 0.95F) : st);
        st = new Step("destr: the field collapses, 3 s" + p, () -> machine() != null && !machine().isDecaying(), none, 3000, () -> server("pattern"));
        s.add(shots ? st.shots("destr_end", 0.05F, 0.15F, 0.3F, 0.5F, 0.8F) : st);
    }

    private static List<Step> planDust() {
        List<Step> s = new ArrayList<>();
        boolean pack = RenderReplicator.shaderPackInUse();
        dustSteps(s, pack ? "shaders on" : "no shader pack", "");
        if (pack) {
            shaderSteps(s, false);
            dustSteps(s, "shaders off", "_noshaders");
            shaderSteps(s, true);
        } else {
            RenderDebug.always(machine(), "mrtest dust: no shader pack in use, one pass only");
        }
        return s;
    }

    private static void dustSteps(List<Step> s, String mode, String tag) {
        Runnable none = () -> {
        };
        BooleanSupplier idle = () -> machine() != null && !machine().isDecaying() && !machine().getPattern().isEmpty();
        s.add(new Step("dust (" + mode + "): power on, muscles from 40%, growing 2 s", idle, () -> {
            server("poweron");
            server("grow4");
        }, 2000, () -> expect(machine() != null && machine().getStage() == 4 && !machine().isDecaying(), "dust: the clone did not start growing muscles (" + mode + ")")));
        s.add(new Step("dust (" + mode + "): trash mid-growth, the destructor takes the body apart, 4 s", () -> true, () -> {
            server("trash");
            dustPeak = 0;
        }, 4000, () -> {
            dustPeak = Math.max(dustPeak, dust());
            RenderDebug.always(machine(), "mrtest dust destructor (" + mode + "): dust in air at the end of the step " + dust() + ", rollback colour now #"
                    + String.format("%06X", Shimmer.color(Minecraft.getMinecraft().world) & 0xFFFFFF));
            expect(dustPeak > 0, "dust: no dust in the air under the destructor (" + mode + ")");
        }).mid(() -> dustPeak = Math.max(dustPeak, dust())).shots("dust_destructor" + tag, 0.3F, 0.5F, 0.7F, 0.9F).look("\u043F\u044B\u043B\u044C \u0434\u0435\u0441\u0442\u0440\u0443\u043A\u0442\u043E\u0440\u0430: \u043A\u0440\u0430\u0441\u043D\u0430\u044F \u0441 \u043F\u0435\u0440\u0435\u0445\u043E\u0434\u043E\u043C \u0432 \u0444\u0438\u043E\u043B\u0435\u0442\u043E\u0432\u044B\u0439, \u043D\u0435 \u0431\u0435\u043B\u0430\u044F"));
        s.add(new Step("dust (" + mode + "): power off 2.5 s, the rest crumbles by itself", () -> true, () -> server("poweroff"), 2500, none)
                .shots("dust_nopower" + tag, 0.25F, 0.6F).look("\u043F\u044B\u043B\u044C \u0431\u0435\u0437 \u043F\u0438\u0442\u0430\u043D\u0438\u044F: \u0446\u0432\u0435\u0442 \u0442\u043E\u0442 \u0436\u0435, \u0431\u0435\u043B\u043E\u0439 \u043D\u0435\u0442"));
        s.add(new Step("dust (" + mode + "): power back, 1.5 s", () -> true, () -> server("poweron"), 1500, none).shots("dust_back" + tag, 0.5F));
        s.add(new Step("dust (" + mode + "): the body is gone, dust drains 3 s", () -> machine() != null && !machine().isDecaying(), none, 3000, () -> {
            expect(dust() == 0, "dust still in air 3 s after the disassembly (" + mode + "): " + dust());
            server("pattern"); // корзина убрала шаблон — вернуть: следующий проход и следующий прогон начнутся как обычно
        }));
    }

    private static int dustPeak;

    /**
     * /mrtest quality (5н-11, ~1,5 минуты): пресеты «Качество эффектов». Логика пресет ↔ пункты (без окна и в окне
     * настроек, окно закрывается без сохранения), затем рост мышц на каждом пресете с замером отрисовщика машины и
     * снимками: Высокое, Среднее, Низкое, Potato (колба закрыта ламелями: рост, без питания, возврат стекла). В конце два
     * шага вида «Голограмма», которых нет в /mrtest holo: погибший под деструктором и срыв деструктора без питания.
     * С шейдерпаком и без него — пресеты; окно и логика — один раз.
     */
    private static List<Step> planQuality() {
        List<Step> s = new ArrayList<>();
        Runnable none = () -> {
        };
        BooleanSupplier idle = () -> machine() != null && !machine().isDecaying() && !machine().getPattern().isEmpty();
        s.add(new Step("quality: presets and options without the window", idle, TestRun::qualityLogic, 300, none));
        s.add(new Step("quality: settings window, game paused 3 s", () -> true, () -> {
            net.minecraftforge.fml.client.config.IConfigElement perf = null;
            for (net.minecraftforge.fml.client.config.IConfigElement e : ConfigGuiFactory.elements()) {
                if ("performance".equals(e.getName())) {
                    perf = e;
                }
            }
            if (perf == null) {
                expect(false, "quality: no performance section in the settings");
                return;
            }
            Minecraft.getMinecraft().displayGuiScreen(new net.minecraftforge.fml.client.config.GuiConfig(null, perf.getChildElements(), dlx.matterrebirth.MatterRebirth.MOD_ID, false, false,
                    dlx.matterrebirth.MatterRebirth.MOD_NAME));
        }, 3000, () -> Minecraft.getMinecraft().displayGuiScreen(null)).mid(TestRun::qualityWindow).shots("quality_window", 0.25F, 0.8F)
                .look("\u043E\u043A\u043D\u043E \u043D\u0430\u0441\u0442\u0440\u043E\u0435\u043A: \u043F\u0440\u0435\u0441\u0435\u0442 \u043F\u0435\u0440\u0432\u044B\u043C, \u00AB\u0420\u044F\u0431\u044C \u043F\u043E\u043B\u044F\u00BB \u0438 \u00AB\u041F\u0440\u0435\u043B\u043E\u043C\u043B\u0435\u043D\u0438\u0435 \u043F\u043E\u043B\u044F\u00BB \u0441\u0435\u0440\u044B\u0435 \u043F\u0440\u0438 \u0432\u0438\u0434\u0435 \u00AB\u0413\u043E\u043B\u043E\u0433\u0440\u0430\u043C\u043C\u0430\u00BB"));
        boolean pack = RenderReplicator.shaderPackInUse();
        qualitySteps(s, pack ? "shaders on" : "no shader pack", "");
        if (pack) {
            shaderSteps(s, false);
            qualitySteps(s, "shaders off", "_noshaders");
            shaderSteps(s, true);
        } else {
            RenderDebug.always(machine(), "mrtest quality: no shader pack in use, one pass only");
        }
        // вид «Голограмма»: погибший (контур и сетка по его позе) и срыв деструктора без питания — /mrtest holo их не снимает
        s.add(new Step("quality, hologram look: muscles from 40%, 2 s", idle, () -> {
            quality(MRConfig.EffectsQuality.HIGH);
            MRConfig.PERFORMANCE.fieldVolume = false;
            server("poweron");
            server("grow4");
        }, 2000, none));
        s.add(new Step("quality, hologram look: trash, then power off in the middle of the destructor waves, 4 s", () -> true, () -> server("trash"), 4000, () -> {
            RenderDebug.always(machine(), "mrtest hologram destructor without power: field " + HoldField.debugState(machine()));
            server("poweron");
        }).mid(() -> server("poweroff")).shots("holo_destructor_nopower", 0.3F, 0.56F, 0.7F, 0.9F).look("\u0433\u043E\u043B\u043E\u0433\u0440\u0430\u043C\u043C\u0430: \u0434\u0435\u0441\u0442\u0440\u0443\u043A\u0442\u043E\u0440 \u0431\u0435\u0437 \u043F\u0438\u0442\u0430\u043D\u0438\u044F, \u0441\u0440\u044B\u0432"));
        s.add(new Step("quality, hologram look: the body is gone", () -> machine() != null && !machine().isDecaying(), none, 800, () -> server("pattern")));
        s.add(new Step("quality, hologram look: muscles from 40% again, 2 s, then the clone dies", idle, () -> {
            server("poweron");
            server("grow4");
        }, 2000, () -> {
            server("poweroff");
            server("die");
        }));
        s.add(new Step("quality, hologram look: the dead clone, then the destructor takes it apart, 6 s", () -> machine() != null && machine().isDecaying(), none, 6000,
                () -> RenderDebug.always(machine(), "mrtest hologram on the dead clone: field " + HoldField.debugState(machine())))
                .mid(() -> {
                    server("poweron");
                    server("decayfast");
                }).shots("holo_dead", 0.2F, 0.4F, 0.6F, 0.8F, 0.95F).look("\u0433\u043E\u043B\u043E\u0433\u0440\u0430\u043C\u043C\u0430 \u0443 \u043F\u043E\u0433\u0438\u0431\u0448\u0435\u0433\u043E: \u043A\u043E\u043D\u0442\u0443\u0440 \u043F\u043E \u043F\u043E\u0437\u0435, \u0432\u043E\u043B\u043D\u044B \u0434\u0435\u0441\u0442\u0440\u0443\u043A\u0442\u043E\u0440\u0430"));
        s.add(new Step("quality: the body is gone, settings back", () -> machine() != null && !machine().isDecaying(), none, 800, () -> {
            quality(MRConfig.EffectsQuality.HIGH);
            server("pattern");
        }));
        return s;
    }

    private static void qualitySteps(List<Step> s, String mode, String tag) {
        Runnable none = () -> {
        };
        BooleanSupplier idle = () -> machine() != null && !machine().isDecaying() && !machine().getPattern().isEmpty();
        MRConfig.EffectsQuality[] order = {MRConfig.EffectsQuality.HIGH, MRConfig.EffectsQuality.MEDIUM, MRConfig.EffectsQuality.LOW, MRConfig.EffectsQuality.POTATO};
        for (MRConfig.EffectsQuality q : order) {
            String low = q.name().toLowerCase(Locale.ROOT);
            s.add(new Step("quality " + q + " (" + mode + "): muscles from 40%, 4 s", idle, () -> {
                quality(q);
                server("poweron");
                server("grow4");
                qualityMark();
            }, 4000, () -> {
                qualityLine(q.name(), mode);
                boolean closed = RenderReplicator.dbgPotatoFrames - qPotato > 0;
                expect(closed == (q == MRConfig.EffectsQuality.POTATO), "quality " + q + " (" + mode + "): frames with the closed chamber " + (RenderReplicator.dbgPotatoFrames - qPotato));
            }).shots("quality_" + low + tag, 0.5F, 0.9F).look(q == MRConfig.EffectsQuality.POTATO ? "Potato: \u043A\u043E\u043B\u0431\u0430 \u0437\u0430\u043A\u0440\u044B\u0442\u0430 \u043B\u0430\u043C\u0435\u043B\u044F\u043C\u0438, \u0441\u0442\u044B\u043A\u0438 \u0446\u0432\u0435\u0442\u0430 \u043A\u043E\u043B\u0435\u0446, \u044D\u043A\u0440\u0430\u043D\u0447\u0438\u043A \u0432\u0438\u0434\u0435\u043D" : "\u0440\u043E\u0441\u0442 \u043D\u0430 \u044D\u0442\u043E\u043C \u043F\u0440\u0435\u0441\u0435\u0442\u0435 \u043A\u0430\u0447\u0435\u0441\u0442\u0432\u0430"));
        }
        s.add(new Step("quality POTATO (" + mode + "): power off, the slat seams take the rollback colour, 2.5 s", () -> true, () -> server("poweroff"), 2500,
                () -> server("poweron")).shots("quality_potato_nopower" + tag, 0.5F, 0.9F));
        s.add(new Step("quality (" + mode + "): back to HIGH, the glass returns, 2 s", () -> true, () -> quality(MRConfig.EffectsQuality.HIGH), 2000, none)
                .shots("quality_back" + tag, 0.8F).look("\u0441\u0442\u0435\u043A\u043B\u043E \u043A\u043E\u043B\u0431\u044B \u0432\u0435\u0440\u043D\u0443\u043B\u043E\u0441\u044C"));
    }

    /**
     * /mrtest lens (5н-7, ПРОБНИК, ~2 минуты): преломление поля по готовому кадру (FieldLens) с шейдерпаком и без него —
     * рисуется ли оно, на месте ли (проверка A: оболочка зелёным без сдвига), не закрывает ли его глубина стекла
     * (проверка B: то же без теста глубины — сравнить число закрашенных пикселей), сколько стоит (проверка C: вся
     * оболочка преломляет в полную силу; мс процессора и видеокарты, копия кадра отдельно) и как выглядит на кромке
     * формирования, в ряби, в срыве, при отпускании клона и у поля-деструктора. Неудача линзы прогон не останавливает —
     * она и есть результат: причина стоит в строках «mrtest lens …».
     */
    private static List<Step> planLens() {
        List<Step> s = new ArrayList<>();
        boolean pack = RenderReplicator.shaderPackInUse();
        lensSteps(s, pack ? "shaders on" : "no shader pack", "");
        if (pack) {
            shaderSteps(s, false);
            lensSteps(s, "shaders off", "_noshaders");
            shaderSteps(s, true);
        } else {
            RenderDebug.always(machine(), "mrtest lens: no shader pack in use, one pass only");
        }
        return s;
    }

    private static void lensMark() {
        HoldField.dbgReset();
        lensOn();
    }

    /** Начать замер преломления (шаг, который сам сбрасывает замеры поля). */
    private static void lensOn() {
        FieldOrder.dbgReset();
        FieldLens.dbgReset();
        FieldLens.dbgOn = true;
    }

    /**
     * Проверка руки: взгляд ставится так, чтобы середина клона была в кадре правее и ниже центра (доли половины кадра
     * HAND_X и HAND_Y) — там, где рука или предмет в руке. Угол абсолютный и держится каждый кадр: в прогоне 28 поворот
     * «на столько-то градусов от текущего взгляда» поле под руку не привёл (взгляд не был на машине, мышь двигалась).
     */
    private static final double HAND_X = 0.5, HAND_Y = 0.35;
    /** 5н-7, порядок слоёв: тест переставил игрока к стеклу машины; с какой стороны (1 или −1); блоки сцены, поставленные тестом. */
    private static boolean viewMoved;
    private static int viewSide = 1;
    private static final List<BlockPos> SCENE = new ArrayList<>();
    /** Блоки сцены стоят (или ставятся): знает поток игры; сам список SCENE трогает только поток сервера. Мир сцены. */
    private static volatile boolean scenePlaced;
    private static int sceneDim;
    /** Мир (папка сохранения), в котором стоит сцена: в другом мире по тем же координатам ничего не трогать. */
    private static String sceneWorld = "";

    /**
     * Переставить игрока к машине: fwd блоков перед ней и side блоков вбок от её середины (сторона — где свободно).
     * false — встать негде (оба места заняты блоками).
     */
    private static boolean viewTo(double fwd, double side) {
        if (!TestBench.view(fwd, side)) {
            return false;
        }
        viewSide = TestBench.side();
        viewMoved = true;
        return true;
    }

    /** Вернуть игрока на обычный ракурс, если шаг его переставлял. */
    private static void viewBack() {
        if (viewMoved) {
            viewMoved = false;
            TestBench.viewHome();
        }
    }

    /**
     * Сцена для правила «гнётся только то, что за полем»: цветное стекло (полупрозрачный слой, глубину не пишет) ПЕРЕД
     * машиной со стороны игрока (нижний блок) и ЗА ней (верхний блок). Ставится только в воздух; on = false — убрать
     * поставленное.
     */
    private static void scene(boolean on) {
        Minecraft mc = Minecraft.getMinecraft();
        MinecraftServer server = mc.getIntegratedServer();
        TileReplicator te = machine();
        if (server == null || te == null && on) {
            return; // сервера нет (вышли из мира): блоки остались в том мире, scenePlaced и список не сбрасываются
        }
        if (on) {
            scenePlaced = true;
            sceneDim = dim;
            sceneWorld = String.valueOf(server.getFolderName());
        }
        boolean same = on || sceneWorld.equals(String.valueOf(server.getFolderName()));
        int d = on ? dim : sceneDim, side = viewSide;
        BlockPos p = on ? te.getPos() : null;
        net.minecraft.util.EnumFacing r = on ? mc.world.getBlockState(p).getValue(BlockReplicator.FACING).rotateY() : null;
        server.addScheduledTask(() -> {
            World w = server.getWorld(d);
            if (!on) {
                for (BlockPos q : SCENE) { // убирается только то, что тест поставил сам, в том же мире, и что всё ещё цветное стекло
                    if (same && w != null && w.isBlockLoaded(q) && w.getBlockState(q).getBlock() == net.minecraft.init.Blocks.STAINED_GLASS) {
                        w.setBlockToAir(q);
                    }
                }
                SCENE.clear();
                scenePlaced = false;
                return;
            }
            SCENE.clear(); // остаток прошлого раза (вышли из мира посреди проверки): чужие координаты не трогать
            BlockPos front = p.offset(r, side), behind = p.offset(r, -side).up();
            net.minecraft.item.EnumDyeColor[] dye = {net.minecraft.item.EnumDyeColor.MAGENTA, net.minecraft.item.EnumDyeColor.LIME};
            BlockPos[] at = {front, behind};
            for (int i = 0; i < 2; i++) {
                if (w.isAirBlock(at[i])) {
                    w.setBlockState(at[i], net.minecraft.init.Blocks.STAINED_GLASS.getDefaultState().withProperty(net.minecraft.block.BlockStainedGlass.COLOR, dye[i]));
                    SCENE.add(at[i]);
                }
            }
            RenderDebug.always(null, "mrtest lens scene: stained glass placed by the test: " + SCENE.size() + " of 2 blocks (in front of the machine and behind it)");
        });
    }

    /** Проверка руки кончилась: машина снова по центру кадра, в руке прежний слот. */
    private static void aimBack() {
        net.minecraft.client.entity.EntityPlayerSP p = Minecraft.getMinecraft().player;
        if (handTurned && p != null) {
            p.inventory.currentItem = handSlot;
        }
        handTurned = false;
        TestBench.aim(0, 0);
    }

    private static int handSlot;
    private static boolean handTurned;
    /** Провал, который прогон не обрывает (преломление): причина для последней строки. */
    private static String later;

    private static void lensLine(String what, String mode) {
        int n = Math.max(1, FieldLens.dbgFrames), g = Math.max(1, FieldLens.dbgGpuN);
        RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest lens %s (%s): %s; drawn in %d frames of %d frames with the field; CPU %.3f ms per frame "
                        + "(of it handing the edge distances over %.3f ms); GPU: copy of the frame %.3f ms, drawing %.3f ms per frame (%d samples); "
                        + "pixels refracted per frame %d; copied rectangle %d px per frame; field model: %d vertices moved per frame, copying it to the buffer %.3f ms per frame; the field itself %.3f ms per frame, median %.3f, worst %.3f (of it vertex colours and the model %.3f ms, median %.3f); " + FieldOrder.dbgLine(),
                what, mode, FieldLens.status(), FieldLens.dbgFrames, HoldField.dbgFrames, (FieldLens.dbgCpuNs + FieldLens.dbgQueueNs) / 1e6 / n, FieldLens.dbgQueueNs / 1e6 / n,
                FieldLens.dbgCopyNs / 1e6 / g, FieldLens.dbgDrawNs / 1e6 / g, FieldLens.dbgGpuN, FieldLens.dbgSamples / g, FieldLens.dbgRectPx / n,
                HoldField.dbgMoved / Math.max(1, HoldField.dbgFrames), HoldField.dbgMoveNs / 1e6 / Math.max(1, HoldField.dbgFrames),
                HoldField.dbgSumNs / 1e6 / Math.max(1, HoldField.dbgFrames), HoldField.dbgMedianMs(false), HoldField.dbgWorstNs / 1e6,
                HoldField.dbgShadeNs / 1e6 / Math.max(1, HoldField.dbgFrames), HoldField.dbgMedianMs(true)));
        // прогон 35: оболочка не рисовалась (вершины разлетались), а строка говорила «ok». В проверках с включённой целиком
        // оболочкой (режимы пробника 1–3) она обязана закрашивать пиксели, и не больше двух своих прямоугольников (две стороны)
        long px = FieldLens.dbgSamples / g, rect = FieldLens.dbgRectPx / n;
        if (later == null && FieldLens.dbgFrames > 0 && FieldLens.dbgGpuN > 0 && FieldLens.debugMode != 0 && (px == 0 || px > rect * 2)) {
            later = "lens " + what + " (" + mode + "): the shell covers " + px + " px per frame with a copied rectangle of " + rect
                    + " px - the lens is not drawn where the field is";
            RenderDebug.always(machine(), "mrtest lens FAILED: " + later);
        }
        // «finished: done» само не значит, что преломление работало. Прогон из-за линзы не обрывается (остальные замеры
        // нужны все), но в конце вместо «done» будет FAILED с первой причиной
        if (FieldLens.dbgFrames == 0 && later == null) {
            later = "the lens drew nothing while " + what + " (" + mode + "): " + FieldLens.status();
        }
        FieldLens.dbgOn = false;
    }

    private static void lensSteps(List<Step> s, String mode, String tag) {
        Runnable none = () -> {
        };
        BooleanSupplier idle = () -> machine() != null && !machine().isDecaying() && !machine().getPattern().isEmpty();
        s.add(new Step("lens (" + mode + "): power on, muscles from 40%, the field forms, 3 s", idle, () -> {
            MRConfig.PERFORMANCE.hologram = true;
            MRConfig.PERFORMANCE.fieldVolume = true;
            MRConfig.PERFORMANCE.fieldRipple = false;
            MRConfig.PERFORMANCE.fieldLens = true;
            FieldLens.debugMode = 0;
            server("poweron");
            server("grow4");
            HoldField.debugForm(machine());
            lensMark();
        }, 3000, () -> lensLine("forming", mode)).shots("lens_form" + tag, 0.14F, 0.26F, 0.38F, 0.5F).look("\u043F\u0440\u0435\u043B\u043E\u043C\u043B\u0435\u043D\u0438\u0435 \u043D\u0430 \u043A\u0440\u043E\u043C\u043A\u0435 \u043F\u043E\u043B\u044F, \u043F\u043E\u043A\u0430 \u043E\u043D\u043E \u0444\u043E\u0440\u043C\u0438\u0440\u0443\u0435\u0442\u0441\u044F"));
        s.add(new Step("lens (" + mode + "): check A - the shell in green, no shift, depth test on, 2 s", () -> true, () -> {
            FieldLens.debugMode = 1;
            lensMark();
        }, 2000, () -> lensLine("check A, green shell with the depth test", mode)).shots("lens_checkA" + tag, 0.5F));
        s.add(new Step("lens (" + mode + "): check B - the shell in green, no shift, depth test off, 2 s", () -> true, () -> {
            FieldLens.debugMode = 2;
            lensMark();
        }, 2000, () -> lensLine("check B, green shell without the depth test", mode)).shots("lens_checkB" + tag, 0.5F));
        s.add(new Step("lens (" + mode + "): check C - the whole shell refracts at full strength, 3 s", () -> true, () -> {
            FieldLens.debugMode = 3;
            lensMark();
        }, 3000, () -> {
            lensLine("check C, whole shell at full strength", mode);
            FieldLens.debugMode = 0;
        }).shots("lens_checkC" + tag, 0.4F, 0.8F).look("\u043F\u0440\u043E\u0432\u0435\u0440\u043A\u0430: \u0432\u0441\u044F \u043E\u0431\u043E\u043B\u043E\u0447\u043A\u0430 \u043F\u043E\u043B\u044F \u043F\u0440\u0435\u043B\u043E\u043C\u043B\u044F\u0435\u0442 \u0432 \u043F\u043E\u043B\u043D\u0443\u044E \u0441\u0438\u043B\u0443"));
        // рука (или предмет в руке) перед полем: с шейдерпаком она к концу кадра уже нарисована — линза не должна ни
        // закрасить её, ни затянуть в преломление. Взгляд тест поворачивает сам: поле уходит вправо вниз, под руку
        s.add(new Step("lens (" + mode + "): check D - the test holds the view for 2.5 s so that the hand is in front of the field at full strength", () -> true, () -> {
            Minecraft mc = Minecraft.getMinecraft();
            // в руке должен быть предмет: голую руку в прогоне 29 не было видно. Берётся первый непустой слот панели
            handSlot = mc.player.inventory.currentItem;
            for (int i = 0; i < 9; i++) {
                if (!mc.player.inventory.getStackInSlot(i).isEmpty()) {
                    mc.player.inventory.currentItem = i;
                    break;
                }
            }
            RenderDebug.always(machine(), "mrtest lens check D: in the hand " + mc.player.getHeldItemMainhand());
            handTurned = true;
            TestBench.aim(HAND_X, HAND_Y);
            FieldLens.debugMode = 3;
            lensMark();
        }, 2500, () -> {
            lensLine("check D, the hand in front of the field", mode);
            FieldLens.debugMode = 0;
        }).after(TestRun::aimBack).shots("lens_hand" + tag, 0.5F, 0.9F).look("\u0442\u0435\u0441\u0442 \u0441\u0430\u043C \u043F\u043E\u0432\u0435\u0440\u043D\u0443\u043B \u0432\u0437\u0433\u043B\u044F\u0434: \u0440\u0443\u043A\u0430 \u043F\u0435\u0440\u0435\u0434 \u043F\u043E\u043B\u0435\u043C \u043D\u0435 \u0434\u043E\u043B\u0436\u043D\u0430 \u0438\u0441\u043A\u0430\u0436\u0430\u0442\u044C\u0441\u044F"));
        // 5н-7, порядок слоёв: стекло камеры перед полем. Тест сам встаёт наискось к машине — светлые полосы бокового
        // стекла ложатся на тело; при полной силе преломления полосы должны стоять прямо (до 14.12 гнулись с картинкой)
        s.add(new Step("lens (" + mode + "): check E - the test moves the player to look through the side glass, full strength, 3 s", () -> true, () -> {
            TestBench.aim(0, 0);
            boolean moved = viewTo(1.9, 1.6);
            RenderDebug.always(machine(), "mrtest lens check E: the player " + (moved ? "is moved 1.9 blocks to the front and 1.6 to the side of the machine (side " + viewSide + ")"
                    : "could NOT be moved (no free place), the view stays where it was"));
            FieldLens.debugMode = 3;
            lensMark();
        }, 3000, () -> lensLine("check E, the chamber glass in front of the field", mode)).shots("lens_glass_hand" + tag, 0.5F, 0.9F)
                .look("\u0442\u0435\u0441\u0442 \u0441\u0430\u043C \u0432\u0441\u0442\u0430\u043B \u043D\u0430\u0438\u0441\u043A\u043E\u0441\u044C: \u043F\u043E\u043B\u043E\u0441\u044B \u0441\u0442\u0435\u043A\u043B\u0430 \u043D\u0435 \u0434\u043E\u043B\u0436\u043D\u044B \u0433\u043D\u0443\u0442\u044C\u0441\u044F"));
        // цветное стекло перед машиной и за ней: то, что перед полем, не гнётся никогда; то, что за полем, остаётся ровным
        // (полупрозрачное за полем линза не преломляет — известная плата за правило)
        s.add(new Step("lens (" + mode + "): check F - stained glass in front of the machine and behind it, side view, full strength, 3 s", () -> true, () -> {
            boolean moved = viewTo(0, 2.8);
            RenderDebug.always(machine(), "mrtest lens check F: the player " + (moved ? "is moved 2.8 blocks to the side of the machine (side " + viewSide + ")"
                    : "could NOT be moved (no free place)"));
            scene(true);
            FieldLens.debugMode = 3;
            lensMark();
        }, 3000, () -> {
            lensLine("check F, stained glass in front of the field and behind it", mode);
            FieldLens.debugMode = 0;
        }).after(() -> {
            scene(false);
            viewBack();
        }).shots("lens_scene_hand" + tag, 0.6F, 0.9F)
                .look("\u0446\u0432\u0435\u0442\u043D\u043E\u0435 \u0441\u0442\u0435\u043A\u043B\u043E \u043F\u0435\u0440\u0435\u0434 \u043F\u043E\u043B\u0435\u043C \u0438 \u0437\u0430 \u043D\u0438\u043C \u043D\u0435 \u0434\u043E\u043B\u0436\u043D\u043E \u0433\u043D\u0443\u0442\u044C\u0441\u044F"));
        // правило 15.12 «видимая граница поля = настоящая граница модели»: вплотную к полю (запись Антона — ступенька около
        // ста пикселей по контуру оболочки). Тест сам встаёт к стеклу, контур поля у середины кадра на фоне горизонта.
        // Снимается в настоящих состояниях (рябь, срыв), не в пробнике: полная сила линзы на спокойном поле — состояние,
        // которого в игре нет, контур в нём прямой, а искажение гаснет к краю (прогон 36 — выглядело как статичная граница)
        s.add(new Step("lens (" + mode + "): check G - close to the field, its contour against the horizon, ripples, 2.5 s", () -> true, () -> {
            boolean moved = viewTo(0.85, 0.55);
            TestBench.aim(-0.3, 0);
            RenderDebug.always(machine(), "mrtest lens check G: the player " + (moved ? "is moved close to the field: 0.85 blocks to the front and 0.55 to the side of the machine (side " + viewSide + ")"
                    : "could NOT be moved (no free place), the view stays where it was"));
            FieldLens.debugMode = 0;
            MRConfig.PERFORMANCE.fieldRipple = true;
            lensMark();
        }, 2500, () -> {
            lensLine("check G, close to the field, ripples", mode);
            MRConfig.PERFORMANCE.fieldRipple = false;
        }).shots("lens_close_ripple" + tag, 0.5F, 0.9F)
                .look("\u0442\u0435\u0441\u0442 \u0441\u0430\u043C \u0432\u0441\u0442\u0430\u043B \u0432\u043F\u043B\u043E\u0442\u043D\u0443\u044E \u043A \u043F\u043E\u043B\u044E: \u0440\u044F\u0431\u044C \u043E\u0442 \u043B\u0443\u0447\u0435\u0439, \u043A\u0440\u0430\u0439 \u043F\u043E\u043B\u044F \u0436\u0438\u0432\u043E\u0439, \u0438\u0441\u043A\u0430\u0436\u0435\u043D\u0438\u0435 \u043D\u0435 \u0432\u044B\u0445\u043E\u0434\u0438\u0442 \u0437\u0430 \u043F\u043E\u043B\u0435"));
        s.add(new Step("lens (" + mode + "): check G - close to the field, power off, the field collapses with a tremor, 1.6 s", () -> true, () -> {
            lensMark();
            server("poweroff");
        }, 1600, () -> lensLine("check G, close to the field, collapsing", mode)).after(() -> {
            TestBench.aim(0, 0);
            viewBack();
            server("poweron");
        }).shots("lens_close_collapse" + tag, 0.15F, 0.5F, 0.9F)
                .look("\u0432\u043F\u043B\u043E\u0442\u043D\u0443\u044E \u043A \u043F\u043E\u043B\u044E: \u0441\u0440\u044B\u0432, \u043A\u0440\u0430\u0439 \u043F\u043E\u043B\u044F \u0434\u0440\u043E\u0436\u0438\u0442 \u0432\u043C\u0435\u0441\u0442\u0435 \u0441\u043E \u0441\u0432\u0435\u0447\u0435\u043D\u0438\u0435\u043C, \u043F\u0440\u044F\u043C\u043E\u0439 \u043B\u0438\u043D\u0438\u0438 \u043F\u043E \u043A\u043E\u043D\u0442\u0443\u0440\u0443 \u043D\u0435\u0442"));
        s.add(new Step("lens (" + mode + "): power is back, holes heal, 3.5 s", () -> true, none, 3500,
                () -> expect("holding".equals(HoldField.debugState(machine())), "holding field did not heal 3.5 s after power returned (" + mode + "): " + HoldField.debugState(machine()))));
        s.add(new Step("lens (" + mode + "): ripples refract, 3 s", () -> true, () -> {
            FieldLens.debugMode = 0;
            MRConfig.PERFORMANCE.fieldRipple = true;
            lensMark();
        }, 3000, () -> {
            lensLine("ripples", mode);
            MRConfig.PERFORMANCE.fieldRipple = false;
        }).shots("lens_ripple" + tag, 0.5F, 0.9F).look("\u0440\u044F\u0431\u044C \u043E\u0442 \u043B\u0443\u0447\u0435\u0439 \u043F\u0440\u0435\u043B\u043E\u043C\u043B\u044F\u0435\u0442 \u043A\u0430\u0440\u0442\u0438\u043D\u043A\u0443 \u0437\u0430 \u043F\u043E\u043B\u0435\u043C"));
        s.add(new Step("lens (" + mode + "): power off, the field collapses with a tremor, 1.6 s", () -> true, () -> {
            lensMark();
            server("poweroff");
        }, 1600, () -> lensLine("collapsing", mode)).shots("lens_collapse" + tag, 0.15F, 0.5F, 0.9F).look("\u0441\u0440\u044B\u0432 \u043F\u043E\u043B\u044F: \u0434\u0440\u043E\u0436\u044C \u0438 \u043F\u0440\u0435\u043B\u043E\u043C\u043B\u0435\u043D\u0438\u0435 \u0432\u0434\u043E\u043B\u044C \u0440\u0432\u0430\u043D\u043E\u0439 \u043A\u0440\u043E\u043C\u043A\u0438"));
        s.add(new Step("lens (" + mode + "): power back in the middle of the collapse, holes heal, 3.5 s", () -> true, () -> {
            lensMark();
            server("poweron");
        }, 3500, () -> lensLine("healing", mode)).shots("lens_heal" + tag, 0.1F, 0.25F));
        s.add(new Step("lens (" + mode + "): clone ready, the field lets it go, 1.8 s", () -> true, () -> {
            lensMark();
            server("ready");
        }, 1800, () -> lensLine("releasing", mode)).shots("lens_release" + tag, 0.3F, 0.55F, 0.8F).look("\u043F\u043E\u043B\u0435 \u043E\u0442\u043F\u0443\u0441\u043A\u0430\u0435\u0442 \u0433\u043E\u0442\u043E\u0432\u043E\u0433\u043E \u043A\u043B\u043E\u043D\u0430: \u043C\u044F\u0433\u043A\u043E\u0435 \u043F\u0440\u0435\u043B\u043E\u043C\u043B\u0435\u043D\u0438\u0435"));
        s.add(new Step("lens (" + mode + "): released, 1.5 s", () -> true, none, 1500, none));
        s.add(new Step("lens (" + mode + "): muscles from 40% again, growing 2.5 s", idle, () -> {
            server("poweron");
            server("grow4");
        }, 2500, none));
        s.add(new Step("lens (" + mode + "): trash in the middle of growth, the destructor waves refract, 4 s", () -> true, () -> {
            lensMark();
            server("trash");
        }, 4000, () -> lensLine("destructor", mode)).shots("lens_destructor" + tag, 0.3F, 0.57F, 0.85F).look("\u043F\u043E\u043B\u0435-\u0434\u0435\u0441\u0442\u0440\u0443\u043A\u0442\u043E\u0440: \u0432\u043E\u043B\u043D\u044B \u043F\u0440\u0435\u043B\u043E\u043C\u043B\u0435\u043D\u0438\u044F \u043F\u0435\u0440\u0435\u0434 \u0444\u0440\u043E\u043D\u0442\u043E\u043C"));
        s.add(new Step("lens (" + mode + "): the body is gone", () -> machine() != null && !machine().isDecaying(), none, 1000, () -> server("pattern")));
    }

    /** Шаги поля удержания: формирование, удержание с замером, срыв, затягивание. mode — подпись замера, tag — хвост имён снимков. */
    private static void fieldSteps(List<Step> s, String mode, String tag) {
        // 4,5 с, не 3: поле сначала затягивается (до 1 с), потом формируется 1,6 с, а снимки шага с шейдерпаком держат
        // игру ещё ~1,2 с — в прогоне 30 проверка «holding» пришла на тик раньше конца формирования (в прогоне 29 запас был 1 тик)
        s.add(new Step("field (" + mode + "): power on, muscles from 40%, the holding field forms, 4.5 s", () -> true, () -> {
            MRConfig.PERFORMANCE.hologram = true;
            MRConfig.PERFORMANCE.fieldVolume = true;
            MRConfig.PERFORMANCE.fieldRipple = false;
            server("poweron");
            server("grow4");
            HoldField.debugForm(machine());
        }, 4500, () -> expect("holding".equals(HoldField.debugState(machine())), "holding field is not holding 4.5 s after power on (" + mode + "): " + HoldField.debugState(machine())))
                .shots("field_form" + tag, 0.093F, 0.173F, 0.253F, 0.333F, 0.413F)); // те же моменты, что были при 3 с
        s.add(new Step("field (" + mode + "): holding, measuring 4 s", () -> true, () -> {
            HoldField.dbgReset();
            HoldField.dbgGpuOn = true;
            lensOn();
            spanFrames = CloneDissolve.dbgFrames;
            spanSum = CloneDissolve.dbgSumNs;
        }, 4000, () -> {
            int n = Math.max(1, HoldField.dbgFrames);
            long dn = Math.max(1, CloneDissolve.dbgFrames - spanFrames);
            RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest field holding (%s): %.3f ms per frame (vertex colours %.3f ms), worst %.2f ms over %d frames, "
                            + "%d vertices lit per frame, GPU %.3f ms per frame (%d samples, " + HoldField.dbgGpuSpread() + "); ripples %.3f ms per frame (%d hits, %d vertices in rings per frame); "
                            + "growth particles and voxels in the same frames %.3f ms per frame", mode,
                    HoldField.dbgSumNs / 1e6 / n, HoldField.dbgShadeNs / 1e6 / n, HoldField.dbgWorstNs / 1e6, HoldField.dbgFrames, HoldField.dbgSeenSum / n,
                    HoldField.dbgGpuNs / 1e6 / Math.max(1, HoldField.dbgGpuN), HoldField.dbgGpuN, HoldField.dbgRippleNs / 1e6 / n, HoldField.dbgHitSum / n,
                    HoldField.dbgRipVerts / n, (CloneDissolve.dbgSumNs - spanSum) / 1e6 / dn));
            HoldField.dbgGpuOn = false;
            // поле просто держит (ни кромки, ни ряби) — преломлять нечего, линза не должна стоить ничего
            RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest lens holding still (%s): %s; drawn in %d frames of %d frames with the field (0 is right)",
                    mode, FieldLens.status(), FieldLens.dbgFrames, HoldField.dbgFrames));
            if (FieldLens.dbgFrames != 0 && later == null) {
                later = "the lens was drawn while the field just holds, without an edge or ripples (" + mode + "): " + FieldLens.dbgFrames + " frames";
            }
            FieldLens.dbgOn = false;
            expect(HoldField.dbgFrames > 0, "holding field was not drawn while holding (" + mode + "; setting on, player near)");
            expect("holding".equals(HoldField.debugState(machine())), "holding field left the holding state (" + mode + "): " + HoldField.debugState(machine()));
        }).shots("field_hold" + tag, 0.5F, 0.75F));
        s.add(new Step("field (" + mode + "): ripples on, measuring 2 s", () -> true, () -> {
            MRConfig.PERFORMANCE.fieldRipple = true;
            HoldField.dbgReset();
            lensOn();
        }, 2000, () -> {
            lensLine("ripples", mode);
            int n = Math.max(1, HoldField.dbgFrames);
            RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest field ripples (%s): field %.3f ms per frame with ripples, of them ripples %.3f ms (%d hits, %d vertices in rings per frame), "
                    + "worst %.2f ms over %d frames", mode, HoldField.dbgSumNs / 1e6 / n, HoldField.dbgRippleNs / 1e6 / n, HoldField.dbgHitSum / n, HoldField.dbgRipVerts / n,
                    HoldField.dbgWorstNs / 1e6, HoldField.dbgFrames));
            expect(HoldField.dbgHitSum > 0, "no ripple hits on the holding field while the beams print (" + mode + ")");
            MRConfig.PERFORMANCE.fieldRipple = false;
        }).shots("field_ripple" + tag, 0.5F, 0.9F));
        s.add(new Step("field (" + mode + "): power off, the field collapses with a torn front, 1.6 s", () -> true, () -> {
            HoldField.dbgReset();
            HoldField.dbgGpuOn = true;
            lensOn();
            server("poweroff");
        }, 1600,
                () -> {
                    lensLine("collapsing", mode);
                    int n = Math.max(1, HoldField.dbgFrames);
                    RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest field collapsing (%s): %.3f ms per frame (vertex colours and edge %.3f ms), worst %.2f ms over %d frames, "
                                    + "GPU %.3f ms per frame (%d samples, " + HoldField.dbgGpuSpread() + "), frames with the edge %d, edge vertices per such frame %d", mode, HoldField.dbgSumNs / 1e6 / n, HoldField.dbgShadeNs / 1e6 / n,
                            HoldField.dbgWorstNs / 1e6, HoldField.dbgFrames, HoldField.dbgGpuNs / 1e6 / Math.max(1, HoldField.dbgGpuN), HoldField.dbgGpuN, HoldField.dbgEdgeFrames, HoldField.dbgEdgeSum / Math.max(1, HoldField.dbgEdgeFrames)));
                    HoldField.dbgGpuOn = false;
                    expect(HoldField.debugState(machine()).startsWith("collaps"), "holding field is not collapsing 1.6 s after power off (" + mode + "): " + HoldField.debugState(machine()));
                })
                .shots("field_collapse" + tag, 0.35F, 0.55F, 0.75F, 0.95F));
        s.add(new Step("field (" + mode + "): power back in the middle of the collapse, holes heal, 5 s", () -> true, () -> server("poweron"), 5000,
                () -> expect("holding".equals(HoldField.debugState(machine())), "holding field did not heal 5 s after power returned (" + mode + "): " + HoldField.debugState(machine())))
                .shots("field_heal" + tag, 0.056F, 0.14F, 0.245F)); // те же моменты, что были при 3,5 с
    }

    /** Замеры /mrtest dissolve на каждом тике клиента. */
    private static void measure() {
        TileReplicator te = machine();
        if (te == null) {
            return;
        }
        int d = dust();
        if (te.isDecaying()) {
            if (decaySpawn0 < 0) {
                decaySpawn0 = spawned();
            }
            peakDecay = Math.max(peakDecay, d);
            decayTicks++;
            if (drawn(500)) {
                decayDrawn++;
            }
        } else if (te.getLookLight() == BlockReplicator.Light.ROLLBACK) {
            peakRoll = Math.max(peakRoll, d);
        }
    }

    // путь сценария в стадиях: рост до мышц 60 % (4,6), откат до нервов 50 % (4,1, вдвое медленнее роста),
    // рост до готового (5,5); стадии по времени не равны, поэтому процент примерный
    private static final float UP1 = 4.6F, DOWN_TO = 0.5F, ROLL = 2 * (UP1 - DOWN_TO);
    private static final int ROLL_FROM = 12, UP2_FROM = 15;

    /** Пройденная доля прогона 0..1: по шагу (рост, откат, снова рост) и месту роста клона. */
    private static float progress() {
        TileReplicator te = machine();
        if (te == null || steps == null) {
            return shown;
        }
        if (dissolve) {
            float in = holding ? 0.5F : 0;
            if (te.isDecaying() && index == steps.size() - 1) {
                in = 1 - te.getDecayLeft(1);
            }
            shown = Math.max(shown, Math.min(1, (index + in) / steps.size()));
            return shown;
        }
        float p = Math.min(te.getStage(), TileReplicator.STAGES) + (te.getStage() < TileReplicator.STAGES ? te.getShownGrowth(1) : 0);
        float total = UP1 + ROLL + (TileReplicator.STAGES - DOWN_TO);
        float done;
        if (index < ROLL_FROM) {
            done = Math.min(p, UP1);
        } else if (index < UP2_FROM) {
            done = UP1 + 2 * Math.max(0, UP1 - Math.max(p, DOWN_TO));
        } else {
            done = UP1 + ROLL + Math.max(0, p - DOWN_TO);
        }
        if (index >= steps.size() - 1 && holding) {
            done = total; // клон готов, последние секунды
        }
        shown = Math.max(shown, Math.min(1, done / total));
        return shown;
    }

    private static String time(long ms) {
        long s = ms / 1000;
        return s / 60 + ":" + String.format("%02d", s % 60);
    }

    /** Полоска прогресса в правом нижнем углу экрана, пока идёт прогон. */
    @SubscribeEvent
    public static void onOverlay(RenderGameOverlayEvent.Post event) {
        if (event.getType() != RenderGameOverlayEvent.ElementType.ALL || steps == null) {
            return;
        }
        if (shotWait != null && shotWait.contains("_hand")) {
            return; // снимок с рукой: табличка теста закрыла бы руку (прогон 29) — на кадр снимка её нет
        }
        Minecraft mc = Minecraft.getMinecraft();
        FontRenderer font = mc.fontRenderer;
        float pr = progress();
        long el = System.currentTimeMillis() - runStart;
        String head = "mrtest " + Math.min(index + 1, steps.size()) + "/" + steps.size() + "  " + (int) (pr * 100) + "%  " + time(el)
                + (pr > 0.05F ? "  ~" + time((long) (el * (1 - pr) / pr)) + " left" : "");
        String name = index < steps.size() ? (holding ? "" : "waiting: ") + steps.get(index).name : "";
        // правый нижний угол (Антон 12.12: «все прогрессбары тестов пусть будут там»)
        int w = Math.max(182, font.getStringWidth(head) + 2);
        int x = event.getResolution().getScaledWidth() - w - 8, y = event.getResolution().getScaledHeight() - 28 - 6;
        String look = index < steps.size() && (holding || index > 0 && steps.get(index - 1).look != null) ? steps.get(index).look : null;
        if (look != null) { // нужен взгляд человека: жёлтая мигающая рамка и строка над полоской
            String line = "\u0421\u041C\u041E\u0422\u0420\u0418: " + look;
            w = Math.max(w, font.getStringWidth(line) + 2);
            x = event.getResolution().getScaledWidth() - w - 8;
            boolean lit = System.currentTimeMillis() / 400 % 2 == 0;
            Gui.drawRect(x - 5, y - 16, x + w + 5, y + 30, lit ? 0xFFFFD21E : 0xFFB08A00);
            Gui.drawRect(x - 3, y - 14, x + w + 3, y - 2, 0xE0000000);
            font.drawStringWithShadow(line, x + (w - font.getStringWidth(line)) / 2F, y - 12, 0xFFD21E);
        }
        Gui.drawRect(x - 3, y - 2, x + w + 3, y + 28, 0x90000000);
        font.drawStringWithShadow(head, x + (w - font.getStringWidth(head)) / 2F, y, 0xFFFFFF);
        Gui.drawRect(x, y + 11, x + w, y + 16, 0xFF404040);
        Gui.drawRect(x, y + 11, x + Math.round(w * pr), y + 16, 0xFF8C3CDC);
        if (font.getStringWidth(name) > w + 4) {
            while (name.length() > 3 && font.getStringWidth(name + "...") > w + 4) {
                name = name.substring(0, name.length() - 1);
            }
            name += "...";
        }
        font.drawStringWithShadow(name, x + (w - font.getStringWidth(name)) / 2F, y + 18, 0xC0C0C0);
        GlStateManager.color(1, 1, 1, 1);
    }

    @SubscribeEvent
    public static void onTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END || steps == null) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.world == null || mc.player == null) {
            finish("world closed");
            return;
        }
        long now = System.currentTimeMillis();
        // пауза игры (открыто меню): мир стоит, а шаги шли по часам — прогон 12.12 23:37 закончился, ничего не показав
        if (mc.isGamePaused() && !(holding && index < steps.size() && steps.get(index).ownPause)) {
            if (pausedAt == 0) {
                pausedAt = now;
                RenderDebug.always(machine(), "mrtest: the game is paused, the test waits");
            }
            return;
        }
        if (pausedAt != 0) {
            long d = now - pausedAt;
            stepStart += d;
            waitStart += d;
            runStart += d;
            lastMove += d;
            pausedAt = 0;
        }
        if (index >= steps.size()) {
            finish(later != null ? "FAILED, though the run went to the end: " + later : "done");
            return;
        }
        if (!holding && shotWait != null) {
            // конечный снимок прошлого шага ещё не снят (снимается в конце кадра, игра стоит ~250 мс, пока пишется файл):
            // следующий шаг — после него. Прогон 57: снимок роста писался в первом кадре окна «половина без питания» —
            // это и был «кадр 270–280 мс» прогонов 54, 56 и 57
            return;
        }
        if (afterShot != null) {
            afterShot.run();
            afterShot = null;
        }
        Step st = steps.get(index);
        if (dissolve) {
            measure();
        }
        String bad = fail != null ? fail : check(now);
        if (bad != null) {
            finish("FAILED at step " + (index + 1) + " (" + st.name + "): " + bad);
            return;
        }
        if (!holding) {
            if (!st.when.getAsBoolean()) {
                if (now - waitStart > STEP_TIMEOUT_MS) {
                    finish("timeout waiting for step " + (index + 1) + ": " + st.name);
                }
                return;
            }
            RenderDebug.always(machine(), "mrtest step " + (index + 1) + "/" + steps.size() + " start: " + st.name);
            st.start.run();
            holding = true;
            midDone = false;
            stepStart = now;
        }
        if (holding && st.shotAt != null && st.shotsDone < st.shotAt.length && now - stepStart >= st.holdMs * st.shotAt[st.shotsDone]) {
            shot(st.shot + "_" + (char) ('a' + st.shotsDone++)); // по ходу роста: частицы в полёте, серия — чтобы видеть траекторию
        }
        if (st.mid != null && !midDone && now - stepStart >= st.holdMs / 2) {
            midDone = true;
            st.mid.run();
        }
        if (now - stepStart >= st.holdMs) {
            st.end.run();
            if (fail != null) {
                finish("FAILED at step " + (index + 1) + " (" + st.name + "): " + fail);
                return;
            }
            if (st.shot != null) {
                shot(st.shot);
            }
            afterShot = st.after;
            RenderDebug.always(machine(), "mrtest step " + (index + 1) + "/" + steps.size() + " end: " + st.name);
            holding = false;
            index++;
            waitStart = now;
        }
    }

    /**
     * Что-то пошло не так, как задумано шагом, — причина, иначе null: машина пропала; откат или «Диапауза» до шага,
     * который их вызывает; рост не сдвигается дольше STALL_MS, хотя шаг его ждёт (не пауза кнопкой, не пауза игры).
     */
    private static String check(long now) {
        TileReplicator te = machine();
        if (te == null) {
            return "the machine is gone";
        }
        BlockReplicator.Light l = te.getLookLight();
        if (!dissolve && index < ROLL_FROM - 1 && l == BlockReplicator.Light.ROLLBACK) {
            return "unexpected rollback at stage " + te.getStage() + " " + Math.round(te.getShownGrowth(1) * 100) + "%";
        }
        float place = te.getStage() + te.getShownGrowth(1) + (dissolve ? te.getDecayLeft(1) : 0);
        Minecraft mc = Minecraft.getMinecraft();
        if (Math.abs(place - lastPlace) > 1e-4F || holding || skyOnly || mc.isGamePaused() || te.getStage() >= TileReplicator.STAGES) {
            lastPlace = place;
            lastMove = now;
            return null;
        }
        if (now - lastMove > STALL_MS) {
            return String.format("growth stands for %d s at stage %d %.0f%%, light %s", (now - lastMove) / 1000, te.getStage(),
                    te.getShownGrowth(1) * 100, l);
        }
        return null;
    }

    private static void finish(String why) {
        if (steps == null) {
            return;
        }
        if (holding && index < steps.size()) {
            steps.get(index).end.run(); // недоделанный шаг: вернуть, что он поменял
            if (steps.get(index).after != null) {
                steps.get(index).after.run();
            }
        }
        if (afterShot != null) {
            afterShot.run();
            afterShot = null;
        }
        steps = null;
        server("end");
        MRConfig.PERFORMANCE.matterParticles = wasDensity;
        CloneDissolve.dbgGpuOn = false;
        MRConfig.PERFORMANCE.ledPrint = wasLed;
        MRConfig.PERFORMANCE.hologram = wasHolo;
        MRConfig.PERFORMANCE.fieldVolume = wasFieldVolume;
        MRConfig.PERFORMANCE.fieldRipple = wasRipple;
        MRConfig.PERFORMANCE.fieldLens = wasLens;
        MRConfig.PERFORMANCE.deployAnimation = wasDeploy;
        MRConfig.PERFORMANCE.effectsQuality = wasQuality;
        qSampling = false;
        dlx.matterrebirth.mind.MRAdvancements.debugMute = false;
        loadEnd();
        if (Minecraft.getMinecraft().currentScreen instanceof net.minecraftforge.fml.client.config.GuiConfig) {
            Minecraft.getMinecraft().displayGuiScreen(null); // прогон оборвался на шаге окна настроек
        }
        aimBack(); // прогон оборвался на проверке руки — слот в руке вернуть
        viewMoved = false;
        if (scenePlaced) {
            scene(false); // …или на взгляде сбоку: блоки сцены убрать
        }
        FieldLens.debugMode = 0;
        FieldLens.dbgOn = false;
        HoldField.dbgGpuOn = false;
        if (shadersOff) { // прогон оборван посреди шагов без шейдеров: вернуть (настройка Actinium пишется в файл)
            shadersOff = false;
            RenderDebug.always(machine(), "mrtest: shaders back on at the end of the run: " + (RenderReplicator.setShaders(true) ? "done" : "FAILED - turn them on by hand"));
        }
        MRConfig.PERFORMANCE.laserProjectors = wasLasers;
        MRConfig.PERFORMANCE.cloneShadows = wasShadows;
        MRConfig.DEBUG.debugReplicatorSpeed = wasSpeed;
        if (dissolve) {
            MRConfig.PERFORMANCE.cloneDissolve = wasDissolve;
            long n = Math.max(1, CloneDissolve.dbgFrames);
            RenderDebug.always(machine(), String.format("mrtest dissolve summary: meshes built %d (background cpu %.1f ms, lists in "
                            + "%d slices, longest %.2f ms), peak dust rollback %d, decay %d, voxels broke off %d, dissolve frame "
                            + "worst %.2f ms, avg %.3f ms over %d frames (mesh list slices included)",
                    CloneDissolve.dbgBuilt - builtStart, CloneDissolve.dbgCpuNs / 1e6, CloneDissolve.dbgSlices,
                    CloneDissolve.dbgMaxSliceNs / 1e6, peakRoll, peakDecay, spawned(), CloneDissolve.dbgWorstNs / 1e6,
                    CloneDissolve.dbgSumNs / 1e6 / n, CloneDissolve.dbgFrames));
            TileReplicator tm = machine();
            RenderDebug.always(tm, "mrtest dissolve stages 0-4: voxels broke off " + stageSpawned() + ", no way out "
                    + (tm == null ? 0 : CloneDissolve.debugStageHidden(tm)) + ", dust flows built " + CloneDissolve.dbgFlows);
            int[] g = grow();
            RenderDebug.always(tm, "mrtest dissolve growth of stages 0-4: matter particles flew in " + g[0] + ", reached place " + g[1]
                    + ", printed before arrival " + g[2] + ", inside printed " + g[3] + " particle-frames, no way in " + g[4] + "; paths: as in the storyboard " + g[5]
                    + ", by grid cells " + g[6] + ", into tissue " + g[7]);
            RenderDebug.always(machine(), "mrtest dissolve worst frame: " + CloneDissolve.dbgWorstWhat);
            RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest dissolve whole clone frame: worst %.2f ms, slow frames %d "
                    + "(each one is a 'slow clone frame' line with its parts and garbage collector time)", CloneRenderer.dbgWorstNs / 1e6, CloneRenderer.dbgSlow));
            RenderDebug.always(machine(), String.format(Locale.ROOT, "mrtest dissolve worst frame in 3 s after F3+T (not in the limit): %.2f ms", CloneDissolve.dbgReloadWorstNs / 1e6));
        }
        RenderDebug.always(machine(), "mrtest finished: " + why + "; config restored");
        // машина — к базовому виду, время суток и погода — как были, игрок — на своё место (после задач сервера выше)
        TestBench.restore();
        MRConfig.DEBUG.debugLog = wasLog;
        say("finished: " + why);
    }
}
