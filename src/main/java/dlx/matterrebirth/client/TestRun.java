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
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.RayTraceResult;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.world.World;
import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

import java.util.ArrayList;
import java.util.List;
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
 */
public final class TestRun {

    private static final class Step {
        final String name;
        /** Когда начать шаг (по облику машины на клиенте). */
        final BooleanSupplier when;
        final Runnable start;
        /** Сколько держать шаг, мс (0 — сразу дальше), и что сделать в конце. */
        final long holdMs;
        final Runnable end;

        Step(String name, BooleanSupplier when, Runnable start, long holdMs, Runnable end) {
            this.name = name;
            this.when = when;
            this.start = start;
            this.holdMs = holdMs;
            this.end = end;
        }
    }

    private static final long STEP_TIMEOUT_MS = 20 * 60 * 1000;

    private static List<Step> steps;
    private static int index;
    private static long stepStart, waitStart, runStart;
    /** Полоска прогресса (Антон 25.11): сколько пройдено, не убывает от дрожания роста. */
    private static float shown;
    /**
     * Самопроверка (Антон 25.11: «команда не самодостаточна и не выполняет проверку сама?»): место роста клона и когда
     * оно последний раз сдвигалось; рост стоит дольше STALL_MS без причины от шага — прогон останавливается с причиной.
     */
    private static float lastPlace = -1;
    private static long lastMove;
    private static final long STALL_MS = 30 * 1000;
    private static boolean holding;
    private static BlockPos pos;
    private static int dim;
    private static double homeX, homeY, homeZ;
    // настройки до прогона
    private static boolean wasLog, wasLed, wasLasers, wasShadows;
    private static int wasSpeed;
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
    }

    private static final class Command extends CommandBase {
        @Override
        public String getName() {
            return "mrtest";
        }

        @Override
        public String getUsage(ICommandSender sender) {
            return "/mrtest [speed 1-16] | /mrtest stop";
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
                finish("stopped by command");
                return;
            }
            int speed = 4;
            if (args.length > 0) {
                try {
                    speed = Math.max(1, Math.min(16, Integer.parseInt(args[0])));
                } catch (NumberFormatException e) {
                    say(getUsage(sender));
                    return;
                }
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

    private static void start(int speed) {
        Minecraft mc = Minecraft.getMinecraft();
        if (steps != null) {
            say("already running, /mrtest stop to stop");
            return;
        }
        if (!mc.isIntegratedServerRunning() || mc.getIntegratedServer() == null) {
            say("single player only");
            return;
        }
        TileReplicator te = findMachine();
        if (te == null) {
            say("no clone replicator in sight or within 16 blocks");
            return;
        }
        if (te.getPattern().isEmpty()) {
            say("the replicator has no pattern: put a blood sample in first");
            return;
        }
        pos = te.getPos();
        dim = mc.player.dimension;
        homeX = mc.player.posX;
        homeY = mc.player.posY;
        homeZ = mc.player.posZ;
        wasLog = MRConfig.GENERAL.debugLog;
        wasSpeed = MRConfig.GENERAL.debugReplicatorSpeed;
        wasLed = MRConfig.PERFORMANCE.ledPrint;
        wasLasers = MRConfig.PERFORMANCE.laserProjectors;
        wasShadows = MRConfig.PERFORMANCE.cloneShadows;
        MRConfig.GENERAL.debugLog = true;
        MRConfig.GENERAL.debugReplicatorSpeed = speed;
        steps = plan();
        index = 0;
        holding = false;
        waitStart = runStart = lastMove = System.currentTimeMillis();
        shown = 0;
        lastPlace = -1;
        RenderDebug.always(te, "mrtest started: speed x" + speed + ", " + steps.size() + " steps, player at "
                + String.format("%.1f %.1f %.1f", homeX, homeY, homeZ) + ", config before: debugLog " + wasLog
                + ", ledPrint " + wasLed + ", laserProjectors " + wasLasers + ", cloneShadows " + wasShadows
                + ", detailDistance " + MRConfig.PERFORMANCE.detailDistance);
        say("started on " + pos.getX() + " " + pos.getY() + " " + pos.getZ() + ", speed x" + speed
                + ". Do not touch the machine; the run takes several minutes.");
    }

    /** Машина под взглядом (нижняя часть) или ближайшая в 16 блоках. */
    private static TileReplicator findMachine() {
        Minecraft mc = Minecraft.getMinecraft();
        World w = mc.world;
        RayTraceResult hit = mc.objectMouseOver;
        if (hit != null && hit.typeOfHit == RayTraceResult.Type.BLOCK) {
            TileReplicator te = lower(w, hit.getBlockPos());
            if (te != null) {
                return te;
            }
        }
        TileReplicator best = null;
        double bestD = 16 * 16;
        for (TileEntity t : w.loadedTileEntityList) {
            if (t instanceof TileReplicator && lower(w, t.getPos()) == t) {
                double d = t.getPos().distanceSqToCenter(mc.player.posX, mc.player.posY, mc.player.posZ);
                if (d < bestD) {
                    bestD = d;
                    best = (TileReplicator) t;
                }
            }
        }
        return best;
    }

    private static TileReplicator lower(World w, BlockPos p) {
        IBlockState s = w.getBlockState(p);
        if (s.getBlock() != MRContent.replicator) {
            return null;
        }
        BlockPos q = s.getValue(BlockReplicator.PART) == BlockReplicator.Part.LOWER ? p : p.down();
        TileEntity t = w.getTileEntity(q);
        return t instanceof TileReplicator ? (TileReplicator) t : null;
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

    /** Переставить игрока (на сервере): отход дальше подробной отрисовки и обратно. */
    private static void teleport(double x, double y, double z) {
        Minecraft mc = Minecraft.getMinecraft();
        MinecraftServer server = mc.getIntegratedServer();
        java.util.UUID id = mc.player.getUniqueID();
        float yaw = mc.player.rotationYaw, pitch = mc.player.rotationPitch;
        if (server != null) {
            server.addScheduledTask(() -> {
                EntityPlayerMP p = server.getPlayerList().getPlayerByUUID(id);
                if (p != null) {
                    p.connection.setPlayerLocation(x, y, z, yaw, pitch);
                }
            });
        }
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

    /** Полоска прогресса вверху экрана, пока идёт прогон. */
    @SubscribeEvent
    public static void onOverlay(RenderGameOverlayEvent.Post event) {
        if (event.getType() != RenderGameOverlayEvent.ElementType.ALL || steps == null) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        FontRenderer font = mc.fontRenderer;
        float pr = progress();
        long el = System.currentTimeMillis() - runStart;
        String head = "mrtest " + Math.min(index + 1, steps.size()) + "/" + steps.size() + "  " + (int) (pr * 100) + "%  " + time(el)
                + (pr > 0.05F ? "  ~" + time((long) (el * (1 - pr) / pr)) + " left" : "");
        String name = index < steps.size() ? (holding ? "" : "waiting: ") + steps.get(index).name : "";
        int w = 182, x = (event.getResolution().getScaledWidth() - w) / 2, y = 4;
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
        if (index >= steps.size()) {
            finish("done");
            return;
        }
        Step st = steps.get(index);
        String bad = check(now);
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
            stepStart = now;
        }
        if (now - stepStart >= st.holdMs) {
            st.end.run();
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
        if (index < ROLL_FROM - 1 && l == BlockReplicator.Light.ROLLBACK) {
            return "unexpected rollback at stage " + te.getStage() + " " + Math.round(te.getShownGrowth(1) * 100) + "%";
        }
        float place = te.getStage() + te.getShownGrowth(1);
        Minecraft mc = Minecraft.getMinecraft();
        if (Math.abs(place - lastPlace) > 1e-4F || holding || mc.isGamePaused() || te.getStage() >= TileReplicator.STAGES) {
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
        }
        steps = null;
        server("end");
        MRConfig.PERFORMANCE.ledPrint = wasLed;
        MRConfig.PERFORMANCE.laserProjectors = wasLasers;
        MRConfig.PERFORMANCE.cloneShadows = wasShadows;
        MRConfig.GENERAL.debugReplicatorSpeed = wasSpeed;
        RenderDebug.always(machine(), "mrtest finished: " + why + "; config restored");
        MRConfig.GENERAL.debugLog = wasLog;
        say("finished: " + why);
    }
}
