package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.hud.HudModes;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.init.MRContent;
import dlx.matterrebirth.item.ItemBloodSample;
import dlx.matterrebirth.item.NeuroLink;
import dlx.matterrebirth.mind.CloneWatch;
import dlx.matterrebirth.mind.MRAdvancements;
import dlx.matterrebirth.mind.OwnerNames;
import dlx.matterrebirth.network.CloneAlertMessage;
import dlx.matterrebirth.network.CloneListMessage;
import dlx.matterrebirth.network.BalanceMessage;
import dlx.matterrebirth.network.NeuroInfoMessage;
import dlx.matterrebirth.tile.TileReplicator;
import ic2.api.item.ElectricItem;
import ic2.api.item.IC2Items;
import ic2.core.IC2;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.resources.I18n;
import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.inventory.EntityEquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.math.BlockPos;
import dlx.matterrebirth.client.sound.MachineSoundAssets;
import dlx.matterrebirth.client.sound.MachineSounds;
import net.minecraft.util.ScreenShotHelper;
import net.minecraft.util.text.TextComponentString;
import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

import javax.annotation.Nullable;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * TODO(релиз): ОТЛАДКА — убрать перед выпуском (вместе с HudPerf и его вызовами в HelmetHud, CloneAlerts, NeuroScreen, WorldBlur, с HudKey.simulate, NeuroPanel.debugCounts и debugClones, HelmetHud.debugState, NeuroScreen.last*).
 * Автотест HUD шлема 6д-3 (Антон 02.12: «сделай тестирование автоматизированным… тестирование могло бы и скриншоты
 * делать… нужных, интересующих этапов»). /mrhud в одиночной игре сам надевает на игрока набор (квантовый нейрошлем с ночным
 * зрением, квантовые нагрудник с ранцем в режиме зависания, поножи, ботинки с разным зарядом, шахтёрский лазер и
 * электроключ в руках), проходит режимы короткими нажатиями и удержаниями той же дорогой, что настоящая клавиша, меняет
 * счётчики строки «Нейросвязь», убирает и возвращает предметы, пробует масштабы интерфейса, правую сторону, раздельный
 * режим и шлем без нейросвязи. Каждый шаг — строка «[MR-hud]» в журнале с долями блоков и проверками PASS/FAIL; в
 * ключевые моменты (середина вылета, готовый режим) — снимок в screenshots/mrhud. Шаг 3: уведомления — вспышка места в
 * строке и задержка карточки, стопка из 3, места на экране, без строки — сразу. В конце всё возвращается как было.
 * С 05.12 (Антон: «Переводи всё на автотесты») здесь и то, что раньше проверялось руками: режим при отпускании и строка над
 * панелью предметов, другие шлемы с HUD IC2, пауза игры, полоса босса, эффект зелья, время показа 2 и 15 с, «Авто» и
 * ступени масштаба, смена пресета без перезапуска, плавность строки и колеса (покадрово), порядок настроек, и настоящая
 * машина: тест собирает репликатор рядом, сверяет сведения с её числами, снимает питание и ждёт настоящего уведомления.
 */
public final class HudTest {

    private interface Act {
        /** true — шаг закончен. */
        boolean run(long sinceStepStart);
    }

    private static final class Step {
        final String name;
        final Act act;
        /** Снимок всего экрана: полоску прогресса перед ним прячем, чтобы её не было на снимке. */
        boolean wholeScreen;
        /** Снимок правого края экрана: полоска прогресса (правый нижний угол) перед ним тоже прячется. */
        boolean rightEdge;

        Step(String name, Act act) {
            this.name = name;
            this.act = act;
        }
    }

    private static List<Step> steps;
    private static int index;
    private static long stepStart;
    private static int checks, failed;
    private static File dir;
    private static int shotNo;
    private static long runStart;
    private static boolean registered;
    // как было до прогона
    private static ItemStack[] wasArmor;
    private static ItemStack wasMain, wasOff;
    private static int wasGui;
    private static boolean wasUnified;
    private static MRConfig.HudSide wasSide;
    private static MRConfig.PanelPosition wasPanel;
    private static MRConfig.AlertPosition wasAlertPos;
    private static int wasAlertSeconds;
    private static MRConfig.HudPreset wasPreset = MRConfig.HudPreset.GLASS;
    private static int wasHudScale;

    private HudTest() {
    }

    public static void register() {
        if (registered) {
            return;
        }
        registered = true;
        ClientCommandHandler.instance.registerCommand(new Command());
        MinecraftForge.EVENT_BUS.register(HudTest.class);
    }

    private static final class Command extends CommandBase {
        @Override
        public String getName() {
            return "mrhud";
        }

        @Override
        public String getUsage(ICommandSender sender) {
            return "/mrhud | /mrhud stop";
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
            } else {
                start();
            }
        }
    }

    private static void log(String text) {
        MatterRebirth.LOG.info("[MR-hud] {}", text);
    }

    private static void say(String text) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.player != null) {
            mc.player.sendMessage(new TextComponentString("[mrhud] " + text));
        }
    }

    private static void start() {
        Minecraft mc = Minecraft.getMinecraft();
        if (steps != null) {
            say("already running, /mrhud stop to stop");
            return;
        }
        if (!mc.isIntegratedServerRunning() || mc.getIntegratedServer() == null) {
            say("single player only");
            return;
        }
        dir = new File(new File(mc.gameDir, "screenshots"), "mrhud");
        if (!dir.isDirectory() && !dir.mkdirs()) {
            say("cannot create " + dir);
            return;
        }
        File[] old = dir.listFiles((d, n) -> n.endsWith(".png"));
        if (old != null) {
            for (File f : old) {
                if (!f.delete()) {
                    log("cannot delete old " + f.getName());
                }
            }
        }
        wasArmor = new ItemStack[4];
        EntityEquipmentSlot[] slots = armorSlots();
        for (int i = 0; i < 4; i++) {
            wasArmor[i] = mc.player.getItemStackFromSlot(slots[i]).copy();
        }
        wasMain = mc.player.getHeldItemMainhand().copy();
        wasOff = mc.player.getHeldItemOffhand().copy();
        wasGui = mc.gameSettings.guiScale;
        wasUnified = MRConfig.CLIENT.unifiedHud;
        wasSide = MRConfig.CLIENT.hudSide;
        wasPanel = MRConfig.CLIENT.panelPosition;
        wasAlertPos = MRConfig.CLIENT.alertPosition;
        wasAlertSeconds = MRConfig.CLIENT.alertSeconds;
        wasPreset = MRConfig.CLIENT.hudPreset;
        MRConfig.CLIENT.hudPreset = MRConfig.HudPreset.GLASS; // проверки и снимки — в Glass, Minecraft — отдельными снимками
        wasHudScale = MRConfig.CLIENT.hudScale;
        MRConfig.CLIENT.hudScale = 0; // «Авто»; свой масштаб HUD — отдельной сценой
        MRConfig.CLIENT.unifiedHud = true;
        MRConfig.CLIENT.hudSide = MRConfig.HudSide.LEFT;
        MRConfig.CLIENT.panelPosition = MRConfig.PanelPosition.TOP_RIGHT;
        MRConfig.CLIENT.alertPosition = MRConfig.AlertPosition.TOP_CENTER;
        MRConfig.CLIENT.alertSeconds = 2; // короче прогон: карточка живёт 0,5 + 0,25 + 2 + 0,25 с
        CloneAlerts.clear();
        MRAdvancements.debugMute = true; // машина, шлем и клон теста — не достижения игрока
        lastActionBar = "";
        checks = failed = shotNo = 0;
        steps = plan();
        index = 0;
        stepStart = runStart = Minecraft.getSystemTime();
        HudPerf.startRun();
        ScaledResolution res = new ScaledResolution(mc);
        log("started: " + steps.size() + " steps, window " + mc.displayWidth + "x" + mc.displayHeight + ", GUI scale "
                + res.getScaleFactor() + " (setting " + wasGui + "), column width " + HelmetHud.width(mc.fontRenderer)
                + ", small text scale " + HelmetHud.smallScale(mc) + ", screenshots in " + dir);
        say("started; do not press keys, takes a few minutes (a test clone replicator is built nearby and removed)");
    }

    private static EntityEquipmentSlot[] armorSlots() {
        return new EntityEquipmentSlot[]{EntityEquipmentSlot.HEAD, EntityEquipmentSlot.CHEST, EntityEquipmentSlot.LEGS, EntityEquipmentSlot.FEET};
    }

    /** Действие с игроком на сервере (в его потоке). */
    private static void server(Consumer<EntityPlayerMP> what) {
        Minecraft mc = Minecraft.getMinecraft();
        MinecraftServer server = mc.getIntegratedServer();
        UUID id = mc.player.getUniqueID();
        if (server != null) {
            server.addScheduledTask(() -> {
                EntityPlayerMP p = server.getPlayerList().getPlayerByUUID(id);
                if (p != null) {
                    what.accept(p);
                }
            });
        }
    }

    private static ItemStack ic2(String name, double charge) {
        ItemStack s = IC2Items.getItem(name);
        if (s == null || s.isEmpty()) {
            log("IC2 item " + name + " not found");
            return ItemStack.EMPTY;
        }
        s = s.copy();
        double max = ElectricItem.manager.getMaxCharge(s);
        if (max > 0) {
            ElectricItem.manager.charge(s, max * charge, Integer.MAX_VALUE, true, false);
        }
        return s;
    }

    private static ItemStack helmet(boolean neuro) {
        ItemStack h = ic2("quantum_helmet", 0.92);
        if (neuro) {
            NeuroLink.mark(h);
        }
        h.setTagInfo("Nightvision", new net.minecraft.nbt.NBTTagByte((byte) 1));
        return h;
    }

    private static void equip(EntityPlayerMP p) {
        p.setItemStackToSlot(EntityEquipmentSlot.HEAD, helmet(true));
        ItemStack chest = ic2("quantum_chestplate", 0.64);
        chest.setTagInfo("jetpack", new net.minecraft.nbt.NBTTagByte((byte) 1));
        chest.setTagInfo("hoverMode", new net.minecraft.nbt.NBTTagByte((byte) 1));
        p.setItemStackToSlot(EntityEquipmentSlot.CHEST, chest);
        p.setItemStackToSlot(EntityEquipmentSlot.LEGS, ic2("quantum_leggings", 0.37));
        p.setItemStackToSlot(EntityEquipmentSlot.FEET, ic2("quantum_boots", 0.12));
        hands(p, true, true);
        HudModes.set(p.getItemStackFromSlot(EntityEquipmentSlot.HEAD), HudModes.OFF);
    }

    private static void hands(EntityPlayerMP p, boolean main, boolean off) {
        p.setItemStackToSlot(EntityEquipmentSlot.MAINHAND, main ? ic2("mining_laser", 0.62) : ItemStack.EMPTY);
        p.setItemStackToSlot(EntityEquipmentSlot.OFFHAND, off ? ic2("electric_wrench", 0.7) : ItemStack.EMPTY);
    }

    private static int mode() {
        return HudModes.of(HudModes.hudHelmet(Minecraft.getMinecraft().player));
    }

    // --- шаги ---

    private static Step act(String name, Runnable r) {
        return new Step(name, t -> {
            r.run();
            return true;
        });
    }

    private static Step pause(long ms) {
        return new Step("wait " + ms + " ms", t -> t >= ms);
    }

    private static Step until(String name, BooleanSupplier c, long timeoutMs) {
        return new Step(name, t -> {
            if (c.getAsBoolean()) {
                log(name + ": after " + t + " ms");
                return true;
            }
            if (t > timeoutMs) {
                fail(name + ": timeout " + timeoutMs + " ms");
                return true;
            }
            return false;
        });
    }

    /**
     * Проверка места стопки уведомлений рядом с подсказкой Hwyla. Подсказка зависит от того, что под прицелом (мимо
     * прошёл моб — подсказка сменилась или пропала), и стопка за ней плавно переезжает; поэтому до 1 с ждём, пока
     * стопка доедет, и пишем в журнал, если ждать пришлось.
     */
    private static Step settled(String name, BooleanSupplier c) {
        return new Step("check " + name, t -> {
            if (c.getAsBoolean()) {
                checks++;
                log("PASS " + name + (t > 0 ? " (stack settled after " + t + " ms: Hwyla tooltip changed)" : "")
                        + " [" + HelmetHud.debugState() + ", " + CloneAlerts.debugState() + "]");
                return true;
            }
            if (t > 1000) {
                checks++;
                fail(name);
                return true;
            }
            return false;
        });
    }

    /** Проверка звука машины: ждёт до timeoutMs (звук идёт с запасом ~0,3 с и переходами), в журнал — что звучит. */
    private static Step soundCheck(String name, BooleanSupplier c, long timeoutMs) {
        return new Step("check " + name, t -> {
            String st = machinePos == null ? "no machine" : MachineSounds.debugState(machinePos);
            if (c.getAsBoolean()) {
                checks++;
                log("PASS " + name + " after " + t + " ms [sound: " + st + ", alarms " + MachineSounds.debugAlarms() + ", assets "
                        + MachineSoundAssets.state() + "]");
                return true;
            }
            if (t > timeoutMs) {
                checks++;
                log("sound: " + st + ", alarms " + MachineSounds.debugAlarms() + ", assets " + MachineSoundAssets.state());
                fail(name);
                return true;
            }
            return false;
        });
    }

    private static String sound() {
        return machinePos == null ? "none" : MachineSounds.debugState(machinePos);
    }

    private static Step check(String name, BooleanSupplier c) {
        return act("check " + name, () -> {
            checks++;
            if (c.getAsBoolean()) {
                log("PASS " + name + " [" + HelmetHud.debugState() + ", " + CloneAlerts.debugState() + "]");
            } else {
                fail(name);
            }
        });
    }

    private static void fail(String what) {
        failed++;
        log("FAIL " + what + " [" + HelmetHud.debugState() + ", mode " + mode() + ", " + CloneAlerts.debugState() + "]");
    }

    /** Замер: ms миллисекунд без действий, потом строка «perf steady …» за это время (проход оптимизации). */
    /** Шаг 5: тот же кадр в пресете Minecraft — снимок для сравнения с Glass, затем обратно в Glass. */
    private static void minecraftShot(List<Step> s, String name, String area) {
        minecraftShot(s, name, area, null);
    }

    /**
     * Снимок в облике MINECRAFT. Колонка после смены пресета плавно съезжается (блоки другой высоты), поэтому снимок —
     * когда она доехала (иначе предмет на снимке наезжает на табло, Антон 06.12); кроме снимка удержания, где важно время,
     * и снимков всего экрана (уведомления, полноэкранный).
     * check — проверка раскладки, пока пресет MINECRAFT.
     */
    private static void minecraftShot(List<Step> s, String name, String area, Step check) {
        s.add(act("preset Minecraft", () -> MRConfig.CLIENT.hudPreset = MRConfig.HudPreset.MINECRAFT));
        s.add(pause(120));
        if (!"full".equals(area) && !name.equals("mc_hold_fill")) {
            s.add(until("Minecraft column settled", HelmetHud::columnSettled, 1500));
        }
        if (check != null) {
            s.add(check);
        }
        s.add(shot(name, area));
        s.add(act("preset Glass", () -> MRConfig.CLIENT.hudPreset = MRConfig.HudPreset.GLASS));
    }

    private static void steady(List<Step> s, String name, long ms) {
        s.add(act("perf window reset", HudPerf::discard));
        s.add(pause(ms));
        s.add(act("perf " + name, () -> log("perf steady " + name + ": " + HudPerf.window("steady " + name))));
    }

    /** Снимок: area — часть экрана (left/right — колонка HUD у своего края, full — весь экран). */
    private static Step shot(String name, String area) {
        Step st = act("shot " + name, () -> {
            long t0 = System.nanoTime();
            Minecraft mc = Minecraft.getMinecraft();
            String file = String.format("%02d_%s.png", ++shotNo, name);
            try {
                BufferedImage img = ScreenShotHelper.createScreenshot(mc.displayWidth, mc.displayHeight, mc.getFramebuffer());
                int f = new ScaledResolution(mc).getScaleFactor();
                int hf = HudScale.hud(mc); // колонку HUD вырезаем по его масштабу
                int w = img.getWidth(), h = img.getHeight();
                int cw = Math.min(w, (HelmetHud.width(mc.fontRenderer) + 2 * HelmetHud.MARGIN + 30) * hf);
                int ch = Math.min(h, Math.max(h / 2, 150 * hf));
                if ("left".equals(area)) {
                    img = img.getSubimage(0, 0, cw, ch);
                } else if ("right".equals(area)) {
                    img = img.getSubimage(w - cw, 0, cw, ch);
                }
                ImageIO.write(img, "png", new File(dir, file));
                log("shot " + file + ": " + HelmetHud.debugState() + ", mode " + mode() + ", GUI scale " + f
                        + (hf != f ? ", HUD scale " + hf : "") + ", " + CloneAlerts.debugState());
                // время кадра с прошлого снимка, мс среднее/худшее (процессор; gpu — видеокарта), ×кадров
                log("perf " + name + ": " + HudPerf.window(name));
            } catch (Exception e) {
                fail("shot " + file + ": " + e);
            }
            shotMs += (System.nanoTime() - t0) / 1_000_000L; // игра стоит, пока пишется снимок: замеры времени это вычитают
        });
        st.wholeScreen = "full".equals(area);
        st.rightEdge = "right".equals(area);
        return st;
    }

    private static Step press(String name, long ms) {
        return act("key " + name + " " + ms + " ms", () -> HudKey.simulate(ms));
    }

    private static Step counts(int... n) {
        return act("counts " + java.util.Arrays.toString(n), () -> NeuroPanel.debugCounts = n);
    }

    private static Step gui(int scale) {
        return act("GUI scale " + scale, () -> Minecraft.getMinecraft().gameSettings.guiScale = scale);
    }

    /** Пришло уведомление (как из пакета сервера): вид беды, причина, число клонов. */
    private static Step alert(String name, int... kinds) {
        return act("alert " + name, () -> {
            List<CloneAlertMessage.Card> cards = new ArrayList<>();
            for (int k : kinds) {
                cards.add(new CloneAlertMessage.Card(k, CloneWatch.NO_UU, k == CloneWatch.HEALTH ? 3 : 1, "overworld", 112, 64, -305));
            }
            CloneAlerts.show(cards);
        });
    }

    private static Step alertPlace(MRConfig.AlertPosition pos) {
        return act("alerts " + pos, () -> {
            CloneAlerts.clear();
            MRConfig.CLIENT.alertPosition = pos;
        });
    }

    private static boolean near(float a, float b) {
        return Math.abs(a - b) < 0.6F;
    }

    /** Строка «Нейросвязь» слева (отступ 7) и на 3 ниже HUD IC2; items — ниже строк предметов в руках (низ больше фона 69). */
    private static boolean stripUnderIc2(boolean items) {
        float[] st = HelmetHud.stripRect, ic2 = Ic2HudBounds.rect(); // строка — в пикселях HUD, HUD IC2 — в единицах игры
        float k = HudScale.k(Minecraft.getMinecraft());
        return st != null && ic2 != null && near(st[0], HelmetHud.MARGIN) && near(st[1], (ic2[1] + ic2[3]) / k + 3)
                && (items ? ic2[3] > 69 : near(ic2[3], 69));
    }

    /** Стопка уведомлений не заходит под подсказку Hwyla (её рисуют поверх HUD); без подсказки — да. */
    private static boolean clearOfTooltip() {
        float[] r = CloneAlerts.stackRect, t = tooltipHud();
        return r != null && (t == null || r[0] >= t[0] + t[2] || r[0] + r[2] <= t[0] || r[1] >= t[1] + t[3] || r[1] + r[3] <= t[1]);
    }

    /** Верх стопки на уровне y, а если там подсказка Hwyla — сразу под ней (зазор 4). */
    private static boolean topAt(float[] r, float y) {
        float[] t = tooltipHud();
        return near(r[1], y) || t != null && near(r[1], t[1] + t[3] + 4);
    }

    /**
     * Подсказка Hwyla в точках HUD, как стопка уведомлений: Hwyla рисует в точках игры, и при своём масштабе HUD (1 точка
     * экрана на точку HUD при игре на 4) без перевода сравнение шло бы с подсказкой вчетверо меньше настоящей.
     */
    private static float[] tooltipHud() {
        return HudScale.fromGame(Minecraft.getMinecraft(), CloneAlerts.tooltipRect());
    }

    private static boolean at(HelmetHud.Block b, float p) {
        return Math.abs(b.p - p) < 1e-3F;
    }

    private static List<Step> plan() {
        List<Step> s = new ArrayList<>();
        MRConfig.Client c = MRConfig.CLIENT;
        s.add(act("equip test set, HUD off", () -> server(HudTest::equip)));
        s.add(counts(0, 0, 0, 0, 0, 2, 1));
        s.add(pause(1500));
        s.add(check("IC2 HUD key masked (mixin applied)", () -> HudModes.Masked.class.isAssignableFrom(ic2.core.util.Keyboard.class)));
        s.add(check("IC2 HUD hidden (mixin applied)", () -> HudModes.Masked.class.isAssignableFrom(ic2.core.GuiOverlayer.class)));
        boolean[] keys = new boolean[2];
        s.add(act("server: all IC2 keys down for a moment", () -> server(p -> {
            IC2.keyboard.processKeyUpdate(p, 0xFF);
            keys[0] = IC2.keyboard.isAltKeyDown(p);
            keys[1] = IC2.keyboard.isHudModeKeyDown(p);
            IC2.keyboard.processKeyUpdate(p, 0);
        })));
        s.add(pause(300));
        s.add(check("server sees Alt but not the HUD key", () -> keys[0] && !keys[1]));
        s.add(check("mode off, nothing shown", () -> mode() == HudModes.OFF && at(HelmetHud.ARMOR_BLOCK, 0) && at(HelmetHud.STRIP_BLOCK, 0)));
        s.add(shot("off", "left"));
        s.add(check("settings: sections General, Balance, HUD, Sound, Performance, Debug; only Soul Print in General; every line named, with a tooltip (ru, en)",
                HudTest::settingsInOrder));
        s.add(check("balance: concept numbers in the settings with narrow ranges; the machine took them (refund, life without power)",
                HudTest::balanceRanges));

        // выкл → базовый; режим меняется при отпускании, над панелью предметов — строка о режиме
        s.add(press("short", 220));
        s.add(pause(100));
        s.add(check("key still down: mode not switched yet (switch on release)", () -> HudKey.heldMs() > 0 && mode() == HudModes.OFF));
        s.add(until("mode basic", () -> mode() == HudModes.BASIC, 3000));
        s.add(check("action bar: 'helmet HUD: basic'", () -> actionBar("matterrebirth.hud.mode.basic")));
        s.add(pause(200));
        s.add(shot("basic_fly_in", "left"));
        s.add(pause(700));
        s.add(check("basic: armor and strip in, no item", () -> at(HelmetHud.ARMOR_BLOCK, 1) && at(HelmetHud.STRIP_BLOCK, 1) && at(HelmetHud.ITEM_BLOCK, 0)));
        s.add(shot("basic", "left"));
        steady(s, "basic HUD", 1500);
        s.add(press("hold", 1200));
        s.add(until("fullscreen open", NeuroScreen::isOpen, 2500));
        s.add(check("hold 1 s in basic: fullscreen open, mode kept", () -> NeuroScreen.isOpen() && mode() == HudModes.BASIC));
        s.add(esc());
        s.add(until("folded back and closed", () -> !NeuroScreen.isOpen(), 3000));
        s.add(pause(700));
        s.add(check("closed: basic HUD back", () -> mode() == HudModes.BASIC && at(HelmetHud.ARMOR_BLOCK, 1) && at(HelmetHud.STRIP_BLOCK, 1)));
        s.add(counts(0, 1, 1, 0, 1, 2, 1));
        s.add(pause(400));
        s.add(shot("basic_trouble", "left"));
        minecraftShot(s, "mc_basic_trouble", "left");
        s.add(act("preset Minecraft (live)", () -> MRConfig.CLIENT.hudPreset = MRConfig.HudPreset.MINECRAFT));
        s.add(pause(200));
        s.add(check("preset switched without restart: armor in 4 hotbar cells", () -> {
            float[] col = HelmetHud.columnRect;
            return col != null && near(col[2], 4 * HudStyle.CELL + 2) && near(HelmetHud.armorH(), HudStyle.CELLS_H);
        }));
        s.add(act("preset Glass (live)", () -> MRConfig.CLIENT.hudPreset = MRConfig.HudPreset.GLASS));
        s.add(pause(200));
        s.add(check("preset back without restart: Glass column", () -> {
            float[] col = HelmetHud.columnRect;
            return col != null && near(col[2], HelmetHud.width(Minecraft.getMinecraft().fontRenderer)) && HelmetHud.armorH() != HudStyle.CELLS_H;
        }));
        s.add(counts(1, 4, 2, 1, 2, 12, 11));
        s.add(pause(400));
        s.add(shot("basic_33_clones", "left"));
        s.add(counts(3, 0, 0, 0, 0, 128, 0));
        s.add(pause(400));
        s.add(shot("basic_wide_counter", "left"));
        s.add(counts(1, 4, 2, 1, 2, 12, 11));

        // уведомления (шаг 3): строка на экране — сначала вспышка места, через 0,5 с карточка
        s.add(alert("health", CloneWatch.HEALTH));
        s.add(check("alert with strip: card waits 500 ms for the flash", () -> CloneAlerts.lastDelay() == CloneAlerts.FLASH_MS && !CloneAlerts.lastIn()));
        s.add(pause(200));
        s.add(shot("alert_flash", "full"));
        s.add(check("flash drawn in the strip slot", () -> CloneAlerts.fxFrames > 0));
        s.add(until("alert card in", CloneAlerts::lastIn, 1500));
        s.add(pause(150));
        s.add(shot("alert_card", "full"));
        minecraftShot(s, "mc_alert_card", "full");
        s.add(settled("alert top level with the HUD column, clear of it", () -> {
            float[] r = CloneAlerts.stackRect, col = HelmetHud.columnRect;
            return r != null && col != null && topAt(r, HelmetHud.MARGIN) && r[0] >= col[0] + col[2];
        }));
        s.add(settled("alert clear of the Hwyla tooltip", HudTest::clearOfTooltip));
        s.add(until("alert gone", () -> CloneAlerts.shown() == 0, 4500));
        s.add(alert("three kinds + one queued", CloneWatch.HEALTH, CloneWatch.DEAD, CloneWatch.LINK_LOST, CloneWatch.ROLLBACK));
        s.add(check("3 shown, 1 queued", () -> CloneAlerts.shown() == 3 && CloneAlerts.queued() == 1));
        s.add(pause(900));
        s.add(shot("alert_stack3", "full"));
        minecraftShot(s, "mc_alert_stack3", "full");
        s.add(settled("stack of 3 clear of the Hwyla tooltip", HudTest::clearOfTooltip));
        s.add(alertPlace(MRConfig.AlertPosition.TOP_LEFT));
        s.add(alert("top left", CloneWatch.DEAD));
        s.add(until("alert card in", CloneAlerts::lastIn, 1500));
        s.add(pause(100));
        s.add(shot("alert_top_left", "full"));
        s.add(settled("top left: beside the column, same top", () -> {
            float[] r = CloneAlerts.stackRect, col = HelmetHud.columnRect;
            return r != null && col != null && near(r[0], col[0] + col[2] + 4) && topAt(r, col[1]);
        }));
        s.add(settled("top left: clear of the Hwyla tooltip", HudTest::clearOfTooltip));
        s.add(alertPlace(MRConfig.AlertPosition.TOP_RIGHT));
        s.add(alert("top right", CloneWatch.LINK_LOST));
        s.add(until("alert card in", CloneAlerts::lastIn, 1500));
        s.add(pause(100));
        s.add(shot("alert_top_right", "full"));
        minecraftShot(s, "mc_alert_top_right", "full");
        s.add(check("top right: at the right edge", () -> {
            float[] r = CloneAlerts.stackRect;
            int sw = new ScaledResolution(Minecraft.getMinecraft()).getScaledWidth();
            return r != null && near(r[0] + r[2], sw - HelmetHud.MARGIN) && r[1] >= HelmetHud.MARGIN - 0.6F;
        }));
        s.add(alertPlace(MRConfig.AlertPosition.BOTTOM_RIGHT));
        s.add(alert("bottom right", CloneWatch.ROLLBACK));
        s.add(until("alert card in", CloneAlerts::lastIn, 1500));
        s.add(pause(100));
        s.add(shot("alert_bottom_right", "full"));
        s.add(check("bottom right: above the bottom edge, clear of the hotbar", () -> {
            float[] r = CloneAlerts.stackRect;
            ScaledResolution res = new ScaledResolution(Minecraft.getMinecraft());
            int sw = res.getScaledWidth(), sh = res.getScaledHeight();
            boolean overHotbar = r != null && r[0] < sw / 2F + 91 + 24 + 4;
            return r != null && near(r[0] + r[2], sw - HelmetHud.MARGIN)
                    && (overHotbar ? r[1] + r[3] <= sh - 64 - 4 + 0.6F : near(r[1] + r[3], sh - HelmetHud.MARGIN));
        }));
        s.add(alertPlace(MRConfig.AlertPosition.TOP_CENTER));
        alertsMore(s);

        // базовый → полный
        s.add(press("short", 100));
        s.add(until("mode full", () -> mode() == HudModes.FULL, 3000));
        s.add(pause(390));
        s.add(shot("full_fly_in", "left"));
        s.add(pause(600));
        s.add(check("full: item card in", () -> at(HelmetHud.ITEM_BLOCK, 1)));
        s.add(shot("full", "left"));
        minecraftShot(s, "mc_full", "left", check("Minecraft: board, gap, two item cells joined like the hotbar", () -> {
            float itemTop = HelmetHud.STRIP_BLOCK.y + HelmetHud.stripH() + HelmetHud.GAP;
            return near(HelmetHud.ITEM_BLOCK.y, itemTop) && near(HelmetHud.itemH(), 2 * HudStyle.CELL + 2);
        }));
        steady(s, "full HUD", 1500);
        s.add(act("main hand empty", () -> server(p -> hands(p, false, true))));
        s.add(pause(800));
        s.add(shot("full_offhand_only", "left"));
        minecraftShot(s, "mc_full_offhand_only", "left");
        s.add(act("both hands empty", () -> server(p -> hands(p, false, false))));
        s.add(until("item card leaving", () -> !HelmetHud.ITEM_BLOCK.target, 2000));
        s.add(pause(360));
        s.add(shot("item_fly_out", "left"));
        s.add(pause(700));
        s.add(check("full, empty hands: no item card", () -> at(HelmetHud.ITEM_BLOCK, 0) && at(HelmetHud.ARMOR_BLOCK, 1)));
        s.add(act("items back", () -> server(p -> hands(p, true, true))));
        s.add(pause(900));
        s.add(check("items back: card in", () -> at(HelmetHud.ITEM_BLOCK, 1)));
        s.add(press("hold", 1200));
        // шаг 4г: с 0,3 с надпись заливается слева направо, ядра загораются
        s.add(pause(700));
        s.add(check("hold 0.7 s: label filling, cores lighting up", () -> HelmetHud.fill > 0.1F && HelmetHud.fill < 0.95F));
        s.add(shot("hold_fill", "left"));
        minecraftShot(s, "mc_hold_fill", "left");
        s.add(until("fullscreen open", NeuroScreen::isOpen, 2500));
        s.add(check("hold 1 s in full: fullscreen open, mode kept", () -> NeuroScreen.isOpen() && mode() == HudModes.FULL));
        s.add(esc());
        s.add(until("folded back and closed", () -> !NeuroScreen.isOpen(), 3000));
        s.add(pause(300));
        s.add(check("Esc: fullscreen closed, no reopen while the key is held, mode kept", () -> !NeuroScreen.isOpen() && mode() == HudModes.FULL));
        s.add(press("short hold", 600));
        s.add(pause(1000));
        s.add(check("released at 0.6 s: nothing opened, fill gone back, mode kept", () -> !NeuroScreen.isOpen() && HelmetHud.fill == 0
                && mode() == HudModes.FULL));

        // полный → выкл
        s.add(press("short", 100));
        s.add(until("mode off", () -> mode() == HudModes.OFF, 3000));
        s.add(pause(150));
        s.add(shot("off_fly_out", "left"));
        s.add(pause(800));
        s.add(check("off: all gone", () -> at(HelmetHud.ARMOR_BLOCK, 0) && at(HelmetHud.STRIP_BLOCK, 0) && at(HelmetHud.ITEM_BLOCK, 0)));
        s.add(alert("HUD off", CloneWatch.HEALTH));
        s.add(check("alert without strip: no delay", () -> CloneAlerts.lastDelay() == 0));
        s.add(pause(300));
        s.add(check("alert without strip: card in after 300 ms", CloneAlerts::lastIn));
        s.add(shot("alert_hud_off", "full"));
        s.add(settled("HUD off: alert clear of the Hwyla tooltip", HudTest::clearOfTooltip));
        s.add(act("alerts cleared", CloneAlerts::clear));
        s.add(press("hold", 1200));
        // шаг 4г: HUD выключен — на место брони вылетает одна строка и заливается
        s.add(pause(700));
        s.add(check("HUD off, hold: the row flies in and fills", () -> HelmetHud.STRIP_BLOCK.target && HelmetHud.fill > 0.1F));
        s.add(shot("off_hold_row", "left"));
        s.add(until("fullscreen open", NeuroScreen::isOpen, 2500));
        s.add(check("hold 1 s while off: fullscreen open, mode kept", () -> NeuroScreen.isOpen() && mode() == HudModes.OFF));
        s.add(until("unfolded", NeuroScreen::unfolded, 4000));
        s.add(esc());
        s.add(until("folded back and closed", () -> !NeuroScreen.isOpen(), 3000));
        s.add(pause(1000));
        s.add(check("Esc while off: closed, mode kept, the row stays for 3 s", () -> !NeuroScreen.isOpen() && mode() == HudModes.OFF
                && at(HelmetHud.STRIP_BLOCK, 1)));
        s.add(shot("off_row_stays", "left"));
        s.add(until("the row flies away", () -> !HelmetHud.STRIP_BLOCK.target, 3500));
        s.add(pause(800));
        s.add(check("HUD off: row gone, HUD still off", () -> at(HelmetHud.STRIP_BLOCK, 0) && mode() == HudModes.OFF));

        // масштабы интерфейса: полный режим при 2, 3, 4
        s.add(press("short", 100));
        s.add(until("mode basic", () -> mode() == HudModes.BASIC, 3000));
        s.add(press("short", 100));
        s.add(until("mode full", () -> mode() == HudModes.FULL, 3000));
        s.add(pause(900));
        for (int g : new int[]{2, 3, 4}) {
            s.add(gui(g));
            s.add(pause(400));
            s.add(check("GUI " + g + ", HUD scale Auto: HUD follows the game", () -> {
                Minecraft m = Minecraft.getMinecraft();
                return HudScale.hud(m) == HelmetHud.gameFactor(m) && HelmetHud.gameFactor(m) == new ScaledResolution(m).getScaleFactor();
            }));
            s.add(shot("full_gui" + g, "left"));
        }
        // ступень не зависит от игры: HUD 2 при масштабе игры 2, 3, 4 — колонка и карточка того же размера на экране
        float[] onScreen = {-1, -1, -1};
        s.add(act("HUD scale 2", () -> c.hudScale = 2));
        for (int g : new int[]{2, 3, 4}) {
            s.add(gui(g));
            s.add(pause(400));
            s.add(alert("HUD scale 2, GUI " + g, CloneWatch.HEALTH));
            s.add(until("alert card in", CloneAlerts::lastIn, 1500));
            s.add(pause(150));
            s.add(check("HUD scale 2 at game GUI " + g + ": HUD and alert keep their size on screen", () -> {
                Minecraft m = Minecraft.getMinecraft();
                int hf = HudScale.hud(m);
                float[] col = HelmetHud.columnRect, r = CloneAlerts.stackRect;
                if (col == null || r == null) {
                    return false;
                }
                float colH = col[3] * hf, cardH = r[3] * hf;
                log("HUD scale 2 at GUI " + g + ": HUD " + hf + " px, game " + HelmetHud.gameFactor(m) + " px, column " + colH
                        + " screen px high, alert " + cardH);
                if (onScreen[0] < 0) {
                    onScreen[0] = hf;
                    onScreen[1] = colH;
                    onScreen[2] = cardH;
                    return true;
                }
                return hf == onScreen[0] && Math.abs(colH - onScreen[1]) < 1 && Math.abs(cardH - onScreen[2]) < 1;
            }));
            s.add(until("alert gone", () -> CloneAlerts.shown() == 0, 4500));
        }
        s.add(act("HUD scale auto", () -> c.hudScale = 0));
        s.add(act("GUI scale back", () -> Minecraft.getMinecraft().gameSettings.guiScale = wasGui));
        s.add(pause(300));

        // шаг 5: свой масштаб HUD — игра на своём, HUD и уведомления на 1 и 3 пикселя экрана на пиксель HUD
        for (int hs : new int[]{1, 3}) {
            s.add(act("HUD scale " + hs, () -> {
                c.hudScale = hs;
                Minecraft m = Minecraft.getMinecraft();
                log("HUD scale setting " + hs + ": HUD " + HudScale.hud(m) + " px, game " + HelmetHud.gameFactor(m)
                        + " px, HUD screen " + HudScale.width(m) + "x" + HudScale.height(m));
            }));
            s.add(pause(400));
            s.add(check("HUD scale " + hs + ": own factor, column at the margin", () -> {
                Minecraft m = Minecraft.getMinecraft();
                float[] col = HelmetHud.columnRect;
                return (hs == 1 ? HudScale.hud(m) == 1 : HudScale.hud(m) >= 2) && col != null
                        && near(col[0], HelmetHud.MARGIN) && near(col[1], HelmetHud.MARGIN);
            }));
            s.add(alert("scaled", CloneWatch.HEALTH));
            s.add(until("alert card in", CloneAlerts::lastIn, 1500));
            s.add(pause(150));
            s.add(shot("hud_scale" + hs, "full"));
            s.add(settled("HUD scale " + hs + ": alert beside the column, same top", () -> {
                float[] r = CloneAlerts.stackRect, col = HelmetHud.columnRect;
                return r != null && col != null && topAt(r, HelmetHud.MARGIN) && r[0] >= col[0] + col[2];
            }));
            s.add(until("alert gone", () -> CloneAlerts.shown() == 0, 4500));
        }
        // разворот из строки своего масштаба: стекло, ядра и надпись — от её размера к шапке
        s.add(press("hold", 1200));
        s.add(until("fullscreen open", NeuroScreen::isOpen, 2500));
        s.add(act("unfold frozen at 150 ms", () -> NeuroScreen.debugU = 150));
        s.add(pause(250));
        s.add(shot("hud_scale3_unfold", "full"));
        s.add(act("unfold runs on", () -> NeuroScreen.debugU = -1));
        s.add(until("unfolded", NeuroScreen::unfolded, 4000));
        s.add(esc());
        s.add(until("folded back and closed", () -> !NeuroScreen.isOpen(), 3000));
        s.add(pause(500));
        s.add(check("HUD scale 3: strip back after closing", () -> at(HelmetHud.STRIP_BLOCK, 1)));
        s.add(act("HUD scale auto", () -> c.hudScale = 0));
        s.add(pause(300));

        // правая сторона
        s.add(act("column on the right", () -> c.hudSide = MRConfig.HudSide.RIGHT));
        s.add(pause(400));
        s.add(shot("full_right", "right"));
        minecraftShot(s, "mc_full_right", "right");
        s.add(act("column on the left", () -> c.hudSide = MRConfig.HudSide.LEFT));

        // раздельный режим: HUD IC2 + наша строка
        s.add(act("unified off, strip under the IC2 HUD", () -> {
            c.unifiedHud = false;
            c.panelPosition = MRConfig.PanelPosition.UNDER_IC2;
        }));
        s.add(pause(900));
        s.add(check("separate: armor and item gone, strip kept", () -> at(HelmetHud.ARMOR_BLOCK, 0) && at(HelmetHud.ITEM_BLOCK, 0) && at(HelmetHud.STRIP_BLOCK, 1)));
        s.add(check("separate: strip on the left under the IC2 HUD (items in hands)", () -> stripUnderIc2(true)));
        s.add(shot("separate_under_ic2", "full"));
        s.add(alertPlace(MRConfig.AlertPosition.TOP_LEFT));
        s.add(alert("top left, separate", CloneWatch.DEAD));
        s.add(until("alert card in", CloneAlerts::lastIn, 1500));
        s.add(pause(100));
        s.add(shot("separate_alert_top_left", "full"));
        s.add(settled("separate, top left: beside the IC2 HUD and the strip", () -> {
            float[] r = CloneAlerts.stackRect, ic2 = Ic2HudBounds.rect(), st = HelmetHud.stripRect;
            return r != null && ic2 != null && st != null && near(r[0], Math.max(ic2[0] + ic2[2], st[0] + st[2]) + 4)
                    && topAt(r, HelmetHud.MARGIN) && clearOfTooltip();
        }));
        s.add(alertPlace(MRConfig.AlertPosition.TOP_CENTER));
        s.add(track("strip top", () -> HelmetHud.stripRect == null ? -1 : HelmetHud.stripRect[1]));
        s.add(act("both hands empty", () -> server(p -> hands(p, false, false))));
        s.add(pause(700));
        s.add(smooth("separate, items gone: strip glides up, no jump", 3));
        s.add(check("separate: strip follows the IC2 HUD up (empty hands)", () -> stripUnderIc2(false)));
        s.add(shot("separate_under_ic2_empty_hands", "full"));
        s.add(track("strip top", () -> HelmetHud.stripRect == null ? -1 : HelmetHud.stripRect[1]));
        s.add(act("items back", () -> server(p -> hands(p, true, true))));
        s.add(pause(700));
        s.add(smooth("separate, items back: strip glides down, no jump", 3));
        s.add(check("separate: strip back under the item lines", () -> stripUnderIc2(true)));
        s.add(act("HUD scale 3", () -> c.hudScale = 3));
        s.add(pause(500));
        s.add(check("separate, HUD scale 3: strip still under the IC2 HUD", () -> stripUnderIc2(true)));
        s.add(shot("separate_hud_scale3", "full"));
        s.add(act("HUD scale auto", () -> c.hudScale = 0));
        s.add(pause(500));
        s.add(act("strip top right", () -> c.panelPosition = MRConfig.PanelPosition.TOP_RIGHT));
        s.add(pause(300));
        s.add(shot("separate_top_right", "full"));
        s.add(act("strip bottom right", () -> c.panelPosition = MRConfig.PanelPosition.BOTTOM_RIGHT));
        s.add(pause(300));
        s.add(shot("separate_bottom_right", "full"));
        // шаг 4г: разворот в раздельном режиме — HUD IC2 улетает за левый край, строка перетекает в шапку снизу справа
        s.add(press("hold", 1200));
        s.add(until("fullscreen open", NeuroScreen::isOpen, 2500));
        s.add(act("unfold frozen at 300 ms", () -> NeuroScreen.debugU = 300));
        s.add(pause(250));
        s.add(check("separate, unfold: IC2 HUD flying off to the left", () -> NeuroScreen.ic2Shift() < -5));
        s.add(shot("separate_unfold", "full"));
        s.add(act("unfold runs on", () -> NeuroScreen.debugU = -1));
        s.add(until("unfolded", NeuroScreen::unfolded, 4000));
        s.add(esc());
        s.add(until("folded back and closed", () -> !NeuroScreen.isOpen(), 3000));
        s.add(pause(500));
        s.add(check("separate, closed: IC2 HUD and the row back", () -> NeuroScreen.ic2Shift() == 0 && at(HelmetHud.STRIP_BLOCK, 1)));
        s.add(act("unified on", () -> {
            c.unifiedHud = true;
            c.panelPosition = MRConfig.PanelPosition.TOP_RIGHT;
        }));
        s.add(pause(900));

        fullscreen(s);
        realMachine(s);

        // шлем без нейросвязи: строка улетает, броня и предмет остаются
        s.add(act("plain quantum helmet, full mode", () -> server(p -> {
            ItemStack h = helmet(false);
            HudModes.set(h, HudModes.FULL);
            p.setItemStackToSlot(EntityEquipmentSlot.HEAD, h);
        })));
        s.add(pause(1000));
        s.add(check("plain helmet: no strip, armor and item kept", () -> at(HelmetHud.STRIP_BLOCK, 0) && at(HelmetHud.ARMOR_BLOCK, 1) && at(HelmetHud.ITEM_BLOCK, 1)));
        s.add(shot("plain_helmet_full", "left"));
        s.add(press("hold", 1200));
        s.add(pause(1700));
        s.add(check("plain helmet: hold opens nothing, mode kept", () -> !NeuroScreen.isOpen() && mode() == HudModes.FULL));
        otherHelmets(s);
        return s;
    }

    /**
     * Полноэкранная «Нейросвязь» (шаг 4а): 33 клона, как в раскадровке panel-svedeniy.html (1 нет связи, 4 стоят, 2 в
     * беде, 1 погиб, 2 на паузе, 12 растут, 11 готовы); столбцы при масштабах 2, 3, 4, сворачивание групп, колесо, Esc.
     */
    private static void fullscreen(List<Step> s) {
        s.add(act("33 clones", () -> NeuroPanel.debugClones = sampleClones()));
        s.add(gui(2)); // разворот — в окне с несколькими столбцами, как в раскадровке
        s.add(pause(300));
        s.add(press("hold", 1200));
        s.add(until("fullscreen open", NeuroScreen::isOpen, 2500));
        s.add(act("summary from the 'server' (4б)", () -> {
            NeuroScreen.testInfo = true;
            NeuroScreen.putInfo(sampleSummary(screen().bestGrowKey()), null);
        }));
        // шаг 4г: разворот по кадрам (время разворота заморожено, броня и предмет улетают по-настоящему)
        for (int ms : new int[]{250, 600, 900, 1300}) {
            s.add(act("unfold frozen at " + ms + " ms", () -> NeuroScreen.debugU = ms));
            s.add(pause(ms == 250 ? 250 : 120));
            s.add(shot("unfold_" + ms, "full"));
        }
        s.add(check("unfold: armor and item away, length about 2 s", () -> !HelmetHud.ARMOR_BLOCK.target && !HelmetHud.ITEM_BLOCK.target
                && NeuroScreen.lastULen > 1500 && NeuroScreen.lastULen < 3000));
        s.add(act("unfold runs on", () -> NeuroScreen.debugU = -1));
        s.add(until("unfolded", NeuroScreen::unfolded, 4000));
        steady(s, "fullscreen GUI 2, 33 clones", 2000);
        s.add(screenGui(wasGui));
        s.add(pause(300));
        s.add(check("fullscreen: 33 clones, list and summary panel", () -> NeuroScreen.isOpen() && NeuroScreen.lastCards == 33
                && NeuroScreen.lastPanel == NeuroScreen.lastColumns > 1));
        s.add(shot("fullscreen", "full"));
        minecraftShot(s, "mc_fullscreen", "full");
        s.add(check("header hint: width as drawn is known (right edge 7 from the frame)", () -> {
            FontRenderer fr = Minecraft.getMinecraft().fontRenderer;
            String hint = I18n.format("matterrebirth.fs.hint");
            float drawn = HelmetHud.width(fr, hint, 1);
            MatterRebirth.LOG.info("[MR-hud] header hint width: getStringWidth {}, drawn {}, unicode {}", fr.getStringWidth(hint), drawn,
                    Minecraft.getMinecraft().isUnicode());
            return HelmetHud.measured(hint);
        }));
        for (int g : new int[]{2, 3, 4}) {
            s.add(screenGui(g));
            s.add(pause(400));
            s.add(check("fullscreen GUI " + g + ": columns fit the width", HudTest::columnsFit));
            s.add(shot("fullscreen_gui" + g, "full"));
        }
        s.add(screenGui(3));
        s.add(pause(300));
        s.add(act("collapse 'Growing'", () -> NeuroScreen.clickGroup(NeuroPanel.SLOT_GROW, 0)));
        s.add(pause(300));
        s.add(check("collapsed: only 'Growing' shut", () -> shutOnly(NeuroPanel.SLOT_GROW)));
        s.add(shot("fullscreen_growing_shut", "full"));
        minecraftShot(s, "mc_fullscreen_growing_shut", "full");
        s.add(act("expand 'Growing'", () -> NeuroScreen.clickGroup(NeuroPanel.SLOT_GROW, 0)));
        s.add(act("right click 'Trouble'", () -> NeuroScreen.clickGroup(NeuroPanel.SLOT_TROUBLE, 1)));
        s.add(pause(300));
        s.add(check("right click: only 'Trouble' open", () -> {
            for (int g = 0; g < NeuroPanel.SLOTS; g++) {
                if (NeuroScreen.shut(g) == (g == NeuroPanel.SLOT_TROUBLE)) {
                    return false;
                }
            }
            return true;
        }));
        s.add(shot("fullscreen_only_trouble", "full"));
        s.add(act("right click 'Trouble' again", () -> NeuroScreen.clickGroup(NeuroPanel.SLOT_TROUBLE, 1)));
        s.add(pause(300));
        s.add(check("right click again: all open", () -> shutOnly(-1)));
        s.add(track("list scroll", () -> NeuroScreen.lastScroll));
        s.add(act("wheel down x3", () -> {
            NeuroScreen screen = (NeuroScreen) Minecraft.getMinecraft().currentScreen;
            for (int i = 0; i < 3; i++) {
                screen.wheel(1);
            }
        }));
        s.add(pause(600));
        s.add(smooth("wheel: list glides, no jump", 20));
        s.add(check("wheel: list scrolled 96 (or to the end)", () -> NeuroScreen.lastMaxScroll > 0
                && Math.abs(NeuroScreen.lastScroll - Math.min(96, NeuroScreen.lastMaxScroll)) < 0.5F));
        s.add(shot("fullscreen_scrolled", "full"));
        details4b(s);
        thread4v(s);
        s.add(screenGui(wasGui));
        s.add(act("no clones", () -> NeuroPanel.debugClones = new ArrayList<>()));
        s.add(pause(400));
        s.add(check("no clones: empty list", () -> NeuroScreen.lastCards == 0));
        s.add(shot("fullscreen_empty", "full"));
        s.add(act("33 clones back", () -> NeuroPanel.debugClones = sampleClones()));
        s.add(screenGui(2));
        s.add(act("wheel to the top", () -> {
            for (int i = 0; i < 20; i++) {
                screen().wheel(-1);
            }
        }));
        // смена масштаба пересобирает конвейер шейдерпака (Actinium) и чанки — время сворачивания замеряем, когда кадры
        // успокоились (прогон 05.12 23:46: через 2,5 с чанки ещё строились, сворачивание 679 мс)
        s.add(act("frame calm counter reset", () -> calmFrames = 0));
        s.add(until("frames steady after the scale change (" + CALM_FRAMES + " frames under 50 ms)", () -> calmFrames >= CALM_FRAMES, 15000));
        // шаг 4г: Esc — сворачивание в обратном порядке
        s.add(act("screenshot time noted", () -> shotMsAtEsc = shotMs));
        s.add(esc());
        s.add(check("Esc: folding back, screen still open", () -> NeuroScreen.isOpen() && !NeuroScreen.unfolded()));
        s.add(pause(120));
        s.add(shot("fold_cards", "full"));
        s.add(pause(150));
        s.add(shot("fold_row", "full"));
        s.add(until("folded back and closed", () -> !NeuroScreen.isOpen(), 3000));
        // два снимка посреди сворачивания пишутся синхронно (прогон 05.12 23:54: 685 мс, из них ~235 — снимки; без снимков
        // сворачивание 450–468 мс) — их время вычитается
        s.add(check("Esc: folding took at most 0.6 s (unfold about 2.4 s)", () -> {
            long shots = shotMs - shotMsAtEsc;
            long fold = NeuroScreen.lastCloseMs - shots;
            MatterRebirth.LOG.info("[MR-hud] fold took {} ms ({} ms with the screenshots taken during it)", fold, NeuroScreen.lastCloseMs);
            return NeuroScreen.lastCloseMs > 0 && fold <= 600;
        }));
        s.add(pause(700));
        s.add(check("Esc: closed, HUD back", () -> !NeuroScreen.isOpen() && mode() == HudModes.FULL && at(HelmetHud.ARMOR_BLOCK, 1)
                && at(HelmetHud.STRIP_BLOCK, 1)));
        s.add(gui(wasGui));
        s.add(act("clones from the server again", () -> NeuroPanel.debugClones = null));
    }

    /**
     * Шаг 4б: выбор карточки и «Сведения о клоне». Сервер для подставных клонов ничего не знает, поэтому сводку и сведения
     * подставляет тест (числа как в раскадровках panel_summary.png и panel_details.png). Щелчки — тем же путём, что мышь.
     */
    private static void details4b(List<Step> s) {
        s.add(screenGui(2)); // при масштабе 2 влезают все разделы; прокрутка панели — в сценах 4в
        s.add(act("wheel back to the top", () -> {
            NeuroScreen screen = screen();
            for (int i = 0; i < 20; i++) {
                screen.wheel(-1);
            }
        }));
        s.add(pause(700));
        s.add(check("summary: energy, UU-matter and closest to ready drawn", () -> "summary".equals(NeuroScreen.lastPanelKind)
                && NeuroScreen.lastSections.startsWith(I18n.format("matterrebirth.fs.energy") + "|" + I18n.format("matterrebirth.fs.uu") + "|best")));
        s.add(shot("fullscreen_summary", "full"));
        minecraftShot(s, "mc_fullscreen_summary", "full");
        // готовый клон теряет здоровье (как в раскадровке): щелчок мышью по карточке «Беда»
        s.add(click("click a 'Trouble' card", () -> screen().cardPoint(NeuroPanel.SLOT_TROUBLE)));
        s.add(details("ready, losing health", 0));
        s.add(pause(1400)); // нить дошла, разделы проросли (4в)
        s.add(check("losing health: details with Clone, UU-matter, Energy, Replicator", () -> "details".equals(NeuroScreen.lastPanelKind)
                && sections("clone", "uu", "energy", "replicator")));
        s.add(check("losing health without UU: only UU-matter stripe bright", () -> cause("uu")));
        s.add(shot("fullscreen_details_losing", "full"));
        // растущий
        s.add(act("select a growing clone", () -> screen().selectGroup(NeuroPanel.SLOT_GROW)));
        s.add(details("growing", 1));
        s.add(pause(1400)); // нить дошла, разделы проросли (4в)
        s.add(check("growing: details with Growth first", () -> "details".equals(NeuroScreen.lastPanelKind)
                && sections("growth", "uu", "energy", "replicator")));
        s.add(check("growing: no trouble, all stripes bright", () -> cause("none")));
        s.add(shot("fullscreen_details_growing", "full"));
        minecraftShot(s, "mc_fullscreen_details_growing", "full");
        // стоит: нужно UU — пояснение из подсказки окна машины
        s.add(act("select 'Need UU' (growing)", () -> screen().selectStatus(TileReplicator.Status.NEED_UU)));
        s.add(details("need UU", 2));
        s.add(pause(1400)); // нить дошла, разделы проросли (4в)
        s.add(check("need UU: Growth with the reason", () -> sections("growth", "uu", "energy", "replicator")));
        s.add(check("need UU: only UU-matter stripe bright", () -> cause("uu")));
        s.add(shot("fullscreen_details_need_uu", "full"));
        // перегрузка: шаг роста против половины запаса и совет — в «Энергии»
        s.add(act("select 'Overload'", () -> screen().selectStatus(TileReplicator.Status.OVERLOAD)));
        s.add(details("overload", 3));
        s.add(pause(1400)); // нить дошла, разделы проросли (4в)
        s.add(check("overload: details drawn (sections that fit)", () -> "details".equals(NeuroScreen.lastPanelKind)
                && NeuroScreen.lastSections.startsWith(I18n.format("matterrebirth.fs.growth"))));
        s.add(check("overload: only Energy stripe bright", () -> cause("energy")));
        // «подайте на вход» — только если такой вход бывает: 16 ускорителей (сотни тысяч EU/t) — без него, 2048 — с ним
        s.add(check("overload hint: input advice only when feasible", () -> {
            String big = NeuroScreen.overloadHint(Math.round(TileReplicator.growEu(16)));
            String small = NeuroScreen.overloadHint(2048);
            log("fullscreen: overload hint 16 overclockers '" + big + "', 2048 EU/t '" + small + "'");
            return big.equals(I18n.format("matterrebirth.fs.d.overload_hint")) && (small.contains("2 048") || small.contains("2,048"));
        }));
        s.add(shot("fullscreen_details_overload", "full"));
        minecraftShot(s, "mc_fullscreen_details_overload", "full");
        // погиб и нет связи
        s.add(act("select the dead clone", () -> screen().selectGroup(NeuroPanel.SLOT_DEAD)));
        s.add(details("dead", 4));
        s.add(pause(1400)); // нить дошла, разделы проросли (прогон 06.12 00:33: через 0,5 с снимок ловил смену с «Перегрузки»)
        s.add(check("dead: Clone section with the reason", () -> sections("clone", "uu", "energy", "replicator")));
        s.add(check("dead: only Clone stripe bright", () -> cause("clone")));
        s.add(shot("fullscreen_details_dead", "full"));
        minecraftShot(s, "mc_fullscreen_details_dead", "full");
        s.add(act("select 'No link'", () -> screen().selectGroup(NeuroPanel.SLOT_NO_LINK)));
        s.add(pause(500));
        s.add(check("no link: only the explanation", () -> sections("replicator")));
        // снять выбор: повторный щелчок, крестик, первый Esc (второй закрывает экран — в конце сцены)
        s.add(click("click a 'Trouble' card", () -> screen().cardPoint(NeuroPanel.SLOT_TROUBLE)));
        s.add(pause(200));
        s.add(check("click selects", () -> screen().hasSelection()));
        s.add(click("click the same card again", () -> screen().cardPoint(NeuroPanel.SLOT_TROUBLE)));
        s.add(pause(300));
        s.add(check("second click: selection cleared, summary back", () -> !screen().hasSelection() && "summary".equals(NeuroScreen.lastPanelKind)));
        s.add(click("click a 'Trouble' card", () -> screen().cardPoint(NeuroPanel.SLOT_TROUBLE)));
        s.add(pause(1400)); // крестик щёлкается, когда шапка проросла (4в)
        s.add(click("click the cross", () -> screen().crossPoint()));
        s.add(pause(300));
        s.add(check("cross: selection cleared", () -> !screen().hasSelection() && "summary".equals(NeuroScreen.lastPanelKind)));
        s.add(click("click a 'Trouble' card", () -> screen().cardPoint(NeuroPanel.SLOT_TROUBLE)));
        s.add(esc());
        s.add(pause(300));
        s.add(check("first Esc: selection cleared, screen still open", () -> NeuroScreen.isOpen() && !screen().hasSelection()));
        // один столбец: сведения въезжают поверх притемнённого списка, список под ними не щёлкается
        s.add(act("one column", () -> NeuroScreen.debugMaxColumns = 1));
        s.add(pause(300));
        s.add(act("select a 'Trouble' card", () -> screen().selectGroup(NeuroPanel.SLOT_TROUBLE)));
        s.add(details("ready, losing health", 0));
        s.add(pause(150));
        s.add(shot("fullscreen_one_column_sliding", "full"));
        s.add(pause(600));
        s.add(check("one column: details over the list", () -> "overlay".equals(NeuroScreen.lastPanelKind) && NeuroScreen.lastColumns == 1));
        s.add(shot("fullscreen_one_column_details", "full"));
        minecraftShot(s, "mc_fullscreen_one_column_details", "full");
        s.add(act("click the list under the details (must do nothing)", () -> {
            int[] before = screen().selectedKey();
            float sw = new ScaledResolution(Minecraft.getMinecraft()).getScaledWidth();
            mouse(sw / 2, NeuroScreen.M + NeuroScreen.HEAD_H + 40);
            if (!java.util.Arrays.equals(before, screen().selectedKey())) {
                fail("click under the details changed the selection");
            }
        }));
        s.add(click("click the cross", () -> screen().crossPoint()));
        s.add(pause(1400)); // нить дошла, разделы проросли (4в)
        s.add(check("one column: details slid away, list back", () -> !screen().hasSelection() && "none".equals(NeuroScreen.lastPanelKind)));
        s.add(act("columns as the window allows", () -> NeuroScreen.debugMaxColumns = 0));
        s.add(screenGui(3));
        s.add(act("select a 'Trouble' card", () -> screen().selectGroup(NeuroPanel.SLOT_TROUBLE)));
        s.add(details("ready, losing health", 0));
        s.add(pause(500));
        s.add(check("GUI 3: details header and the sections that fit", () -> "details".equals(NeuroScreen.lastPanelKind)
                && NeuroScreen.lastSections.startsWith(I18n.format("matterrebirth.fs.clone"))));
        s.add(shot("fullscreen_details_gui3", "full"));
        s.add(esc());
        s.add(act("info from the server again", () -> {
            NeuroScreen.testInfo = false;
            NeuroScreen.putInfo(null, null);
        }));
    }

    /**
     * Шаг 4в: нить выбора (рост, импульс, смена карточки волной, снятие), прокрутка панели с закреплённой шапкой и
     * полосой в правом поле, полоса списка (видна, пока едет), метки ▲▼ и возврат к карточке, растворение краёв.
     * Снимки — в моменты раскадровки panel-svedeniy.html.
     */
    private static void thread4v(List<Step> s) {
        s.add(act("sample summary again", () -> {
            NeuroScreen.testInfo = true;
            NeuroScreen.putInfo(sampleSummary(screen().bestGrowKey()), null);
        }));
        s.add(screenGui(2)); // несколько столбцов: ветка идёт по зазору столбцов вниз и по зазору под рядом
        s.add(act("wheel back to the top", () -> {
            for (int i = 0; i < 20; i++) {
                screen().wheel(-1);
            }
        }));
        s.add(pause(1500));
        s.add(check("no selection: no thread", () -> "none".equals(NeuroScreen.lastThread) && "summary".equals(NeuroScreen.lastPanelKind)));
        s.add(check("edge fade works (frame buffer available)", () -> NeuroScreen.lastFade));
        // выбор: рамка, ветка от карточки левого столбца, дорожка, разделы прорастают, импульс
        s.add(click("click a 'Trouble' card", () -> screen().cardPoint(NeuroPanel.SLOT_TROUBLE)));
        s.add(details("ready, losing health", 0));
        s.add(pause(150));
        s.add(check("thread grows", () -> "grow".equals(NeuroScreen.lastThread)));
        s.add(shot("thread_branch", "full"));
        s.add(pause(350));
        s.add(shot("thread_sections_growing", "full"));
        s.add(pause(1300));
        s.add(check("thread on: all sections grown", () -> "on".equals(NeuroScreen.lastThread) && sections("clone", "uu", "energy", "replicator")));
        s.add(shot("thread_on", "full"));
        minecraftShot(s, "mc_thread_on", "full");
        steady(s, "thread on, details open", 1500);
        // другая карточка: старая ветка втягивается, по дорожке бежит волна нового цвета
        s.add(click("click a 'Growing' card", () -> screen().cardPoint(NeuroPanel.SLOT_GROW)));
        s.add(details("growing", 1));
        s.add(pause(250));
        s.add(check("switch: wave of the new colour", () -> "switch".equals(NeuroScreen.lastThread)));
        s.add(shot("thread_switch_wave", "full"));
        s.add(pause(300));
        s.add(shot("thread_switch_sections", "full"));
        s.add(pause(1500));
        s.add(check("switched: thread on, Growth first", () -> "on".equals(NeuroScreen.lastThread) && sections("growth", "uu", "energy", "replicator")));
        s.add(shot("thread_switched", "full"));
        // снять выбор: разделы втягиваются в дорожку, нить уходит в карточку, сводка прорастает
        s.add(click("click the cross", () -> screen().crossPoint()));
        s.add(pause(450));
        s.add(check("cleared: thread retracts", () -> "off".equals(NeuroScreen.lastThread)));
        s.add(shot("thread_off", "full"));
        s.add(pause(1800));
        s.add(check("thread gone, summary back", () -> "none".equals(NeuroScreen.lastThread)
                && NeuroScreen.lastSections.startsWith(I18n.format("matterrebirth.fs.energy"))));
        s.add(shot("thread_off_summary", "full"));
        // окно ниже обычного: панель и список не влезают
        s.add(act("low window", () -> NeuroScreen.debugBottom = NeuroScreen.M + NeuroScreen.HEAD_H + NeuroScreen.GAP + 150));
        s.add(act("select 'Overload'", () -> screen().selectStatus(TileReplicator.Status.OVERLOAD)));
        s.add(details("overload", 3));
        s.add(pause(1500));
        s.add(check("details overflow: panel scroll bar shown all the time", () -> NeuroScreen.lastPanelMax > 0 && NeuroScreen.lastPanelBar > 0));
        s.add(shot("panel_overflow", "full"));
        s.add(act("wheel over the panel x3", () -> {
            for (int i = 0; i < 3; i++) {
                screen().wheelPanel(1);
            }
        }));
        s.add(pause(400));
        s.add(check("panel scrolled, header stays", () -> NeuroScreen.lastPanelScroll > 0 && screen().crossPoint() != null));
        s.add(shot("panel_scrolled", "full"));
        s.add(pause(1600));
        s.add(check("panel bar dims but stays", () -> NeuroScreen.lastPanelBar > 0 && NeuroScreen.lastPanelBar < 0.5F));
        // список: выбранная уехала за верхний край — нить на метке ▲; полоса списка видна, пока едет
        s.add(act("scroll the list past the selected card", () -> screen().scrollPastSelected()));
        s.add(pause(120));
        s.add(check("list bar shown while the list moves", () -> NeuroScreen.lastListBar > 0.9F));
        s.add(pause(500));
        s.add(check("card off the top: marker up", () -> "up".equals(NeuroScreen.lastMarker) && !screen().selectedInView()));
        s.add(shot("marker_up", "full"));
        s.add(pause(1500));
        s.add(check("list bar faded 1 s after the list stopped", () -> NeuroScreen.lastListBar == 0));
        s.add(click("click the marker", () -> screen().markerPoint()));
        s.add(pause(900));
        s.add(check("marker click: back to the card", () -> screen().selectedInView() && "none".equals(NeuroScreen.lastMarker)));
        s.add(shot("marker_back", "full"));
        // карточка ниже края: метка ▼
        s.add(act("select the last card", () -> screen().selectIndex(NeuroScreen.lastCards - 1)));
        s.add(details("ready", 0));
        s.add(act("wheel back to the top", () -> {
            for (int i = 0; i < 20; i++) {
                screen().wheel(-1);
            }
        }));
        s.add(pause(1500));
        s.add(check("card below the bottom: marker down", () -> "down".equals(NeuroScreen.lastMarker)));
        s.add(shot("marker_down", "full"));
        s.add(click("click the marker", () -> screen().markerPoint()));
        s.add(pause(900));
        s.add(check("marker click: list scrolled down to the card", () -> screen().selectedInView()));
        s.add(esc());
        s.add(act("normal window", () -> NeuroScreen.debugBottom = 0));
        // масштаб 3: один столбец списка — нить прямо от края карточки
        s.add(screenGui(3));
        s.add(act("wheel to the top", () -> {
            for (int i = 0; i < 20; i++) {
                screen().wheel(-1);
            }
        }));
        s.add(pause(1500));
        s.add(click("click a 'Trouble' card", () -> screen().cardPoint(NeuroPanel.SLOT_TROUBLE)));
        s.add(details("ready, losing health", 0));
        s.add(pause(1500));
        s.add(check("GUI 3: thread on", () -> "on".equals(NeuroScreen.lastThread)));
        s.add(shot("thread_gui3", "full"));
        s.add(esc());
        s.add(act("info from the server again", () -> {
            NeuroScreen.testInfo = false;
            NeuroScreen.putInfo(null, null);
        }));
    }

    // --- переведённые с ручной проверки (Антон 05.12: «Переводи всё на автотесты») ---

    /** Последняя строка над панелью предметов (сообщение «игровая информация» с сервера) за прогон. */
    private static String lastActionBar = "";

    @SubscribeEvent
    public static void onChat(net.minecraftforge.client.event.ClientChatReceivedEvent event) {
        if (steps != null && event.getType() == net.minecraft.util.text.ChatType.GAME_INFO) {
            String t = net.minecraft.util.text.TextFormatting.getTextWithoutFormattingCodes(event.getMessage().getUnformattedText());
            lastActionBar = t == null ? "" : t;
        }
    }

    /** Над панелью предметов пришла строка с переводом ключа key (после проверки строка забывается). */
    private static boolean actionBar(String key) {
        String text = lastActionBar;
        lastActionBar = "";
        log("action bar: '" + text + "'");
        return I18n.format(key).equals(text);
    }

    /**
     * Настройки мода: разделы по порядку Общие, Баланс, HUD, Производительность, Отладка; в «Общих» только «Печать души»;
     * у каждого раздела и строки есть название и подсказка в обоих языках мода.
     */
    private static boolean settingsInOrder() {
        List<net.minecraftforge.fml.client.config.IConfigElement> cats = ConfigGuiFactory.elements();
        StringBuilder order = new StringBuilder();
        List<String> missing = new ArrayList<>();
        java.util.Set<String> ru = langKeys("ru_ru"), en = langKeys("en_us");
        boolean general = false;
        for (net.minecraftforge.fml.client.config.IConfigElement cat : cats) {
            order.append(order.length() == 0 ? "" : ",").append(cat.getName());
            List<net.minecraftforge.fml.client.config.IConfigElement> all = new ArrayList<>(cat.getChildElements());
            if ("general".equals(cat.getName())) {
                general = all.size() == 1 && "soulboundEnchantments".equals(all.get(0).getName());
            }
            all.add(cat);
            for (net.minecraftforge.fml.client.config.IConfigElement e : all) {
                for (String k : new String[]{e.getLanguageKey(), e.getLanguageKey() + ".tooltip"}) {
                    if (!ru.contains(k) || !en.contains(k)) {
                        missing.add(k + (ru.contains(k) ? "" : " ru") + (en.contains(k) ? "" : " en"));
                    }
                }
            }
        }
        log("settings: sections " + order + ", only Soul Print in General " + general + ", missing names and tooltips " + missing
                + " (ru " + ru.size() + " keys, en " + en.size() + ")");
        return "general,balance,client,sound,performance,debug".equals(order.toString()) && general && missing.isEmpty() && !ru.isEmpty()
                && !en.isEmpty();
    }

    /**
     * Числа концепта в «Балансе» (PLAN стр. 89, Антон 06.12): новые строки с узкими пределами — крайние значения остаются
     * игрой («Press X to win»), и машина взяла числа по умолчанию (возврат 25 %, жизнь без питания 20 мин).
     */
    private static boolean balanceRanges() {
        java.util.Map<String, int[]> want = new java.util.LinkedHashMap<>(); // имя → {по умолчанию, от, до}
        want.put("cloneUu", new int[]{2000, 500, 16000});
        want.put("cloneGrowMinutes", new int[]{20, 5, 120});
        want.put("growEu", new int[]{512, 128, 2048});
        want.put("holdEu", new int[]{16, 4, 512});
        want.put("lifeEu", new int[]{32, 8, 2048});
        want.put("lifeUuPerDay", new int[]{24, 6, 1000});
        want.put("refundPercent", new int[]{25, 0, 50});
        want.put("cloneLifeMinutes", new int[]{20, 5, 60});
        want.put("xpKeptSynchronizer", new int[]{50, 0, 100});
        want.put("xpKeptQuantum", new int[]{100, 0, 100});
        want.put("awakeningEffects", new int[]{100, 50, 200});
        List<String> wrong = new ArrayList<>();
        for (net.minecraftforge.fml.client.config.IConfigElement cat : net.minecraftforge.common.config.ConfigElement.from(MRConfig.class).getChildElements()) {
            if (!"balance".equals(cat.getName())) {
                continue;
            }
            for (net.minecraftforge.fml.client.config.IConfigElement e : cat.getChildElements()) {
                int[] w = want.remove(e.getName());
                if (w != null && (Integer.parseInt(String.valueOf(e.getDefault())) != w[0]
                        || Integer.parseInt(String.valueOf(e.getMinValue())) != w[1] || Integer.parseInt(String.valueOf(e.getMaxValue())) != w[2])) {
                    wrong.add(e.getName() + " " + e.getDefault() + " " + e.getMinValue() + ".." + e.getMaxValue());
                }
            }
        }
        double refund = TileReplicator.getRefundShare();
        int life = TileReplicator.getLifeSecondsWithoutPower();
        int sentRefund = dlx.matterrebirth.network.BalanceMessage.refundPercent;
        int sentLife = dlx.matterrebirth.network.BalanceMessage.cloneLifeMinutes;
        log("balance: wrong " + wrong + ", missing " + want.keySet() + ", machine refund " + refund + ", life without power " + life
                + " s; sent at login: refund " + sentRefund + " %, life " + sentLife + " min; tip line '" + GuiReplicator.refundLine() + "'");
        return wrong.isEmpty() && want.isEmpty() && Math.abs(refund - MRConfig.BALANCE.refundPercent / 100.0) < 1e-9
                && life == MRConfig.BALANCE.cloneLifeMinutes * 60 && sentRefund == Math.round(refund * 100) && sentLife * 60 == life
                && GuiReplicator.refundLine().contains(String.valueOf(sentRefund));
    }

    private static java.util.Set<String> langKeys(String locale) {
        java.util.Set<String> keys = new java.util.HashSet<>();
        net.minecraft.util.ResourceLocation loc = new net.minecraft.util.ResourceLocation(MatterRebirth.MOD_ID, "lang/" + locale + ".lang");
        try (java.io.InputStream in = Minecraft.getMinecraft().getResourceManager().getResource(loc).getInputStream();
             java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))) {
            for (String line = r.readLine(); line != null; line = r.readLine()) {
                int eq = line.indexOf('=');
                if (eq > 0 && !line.startsWith("#")) {
                    keys.add(line.substring(0, eq).trim());
                }
            }
        } catch (java.io.IOException e) {
            log("cannot read " + loc + ": " + e);
        }
        return keys;
    }

    /** Покадровая запись величины для проверки плавности: что записывать (null — ничего) и записанное. */
    private static java.util.function.DoubleSupplier tracked;
    private static final List<Float> TRACK = new ArrayList<>();

    private static Step track(String name, java.util.function.DoubleSupplier what) {
        return act("track " + name + " every frame", () -> {
            TRACK.clear();
            tracked = what;
        });
    }

    /** Записанное ехало плавно: путь не меньше minPath, не меньше 4 кадров в движении, ни один кадр не больше половины пути. */
    private static Step smooth(String name, float minPath) {
        return check(name, () -> {
            tracked = null;
            float path = 0, largest = 0;
            int moving = 0;
            for (int i = 1; i < TRACK.size(); i++) {
                float d = Math.abs(TRACK.get(i) - TRACK.get(i - 1));
                if (d > 0.01F) {
                    moving++;
                    largest = Math.max(largest, d);
                }
                path += d;
            }
            log(name + ": " + TRACK.size() + " frames, path " + path + ", moving " + moving + " frames, largest step " + largest
                    + (TRACK.isEmpty() ? "" : ", from " + TRACK.get(0) + " to " + TRACK.get(TRACK.size() - 1)));
            return path >= minPath && moving >= 4 && largest <= path / 2;
        });
    }

    /**
     * Шаг 3, остальное из ручной проверки: пауза игры (часы уведомлений стоят), полоса босса (карточка вверху по центру
     * под ней), эффект зелья (карточка вверху справа под значками), время показа 2 и 15 с.
     */
    private static void alertsMore(List<Step> s) {
        MRConfig.Client c = MRConfig.CLIENT;
        // пауза (Esc): карточка и её время стоят, после паузы продолжают
        long[] clk = new long[1];
        s.add(alert("before the pause", CloneWatch.HEALTH));
        s.add(until("alert card in", CloneAlerts::lastIn, 1500));
        s.add(act("pause menu (Esc)", () -> Minecraft.getMinecraft().displayGuiScreen(new net.minecraft.client.gui.GuiIngameMenu())));
        s.add(pause(300));
        s.add(act("alert clock noted", () -> clk[0] = CloneAlerts.clock()));
        s.add(pause(1500));
        s.add(check("game paused 1.5 s: alert clock stands, card kept", () -> {
            log("paused: game paused " + Minecraft.getMinecraft().isGamePaused() + ", alert clock moved " + (CloneAlerts.clock() - clk[0]) + " ms");
            return Minecraft.getMinecraft().isGamePaused() && CloneAlerts.clock() - clk[0] < 60 && CloneAlerts.shown() == 1;
        }));
        s.add(act("pause menu closed", () -> Minecraft.getMinecraft().displayGuiScreen(null)));
        s.add(pause(500));
        s.add(check("game on: alert clock runs again, card still shown", () -> CloneAlerts.clock() - clk[0] >= 300 && CloneAlerts.shown() == 1));
        s.add(until("alert gone", () -> CloneAlerts.shown() == 0, 4500));
        // полоса босса — настоящая, с сервера
        net.minecraft.world.BossInfoServer[] boss = new net.minecraft.world.BossInfoServer[1];
        s.add(act("boss bar on (from the server)", () -> server(p -> {
            boss[0] = new net.minecraft.world.BossInfoServer(new TextComponentString("mrhud"), net.minecraft.world.BossInfo.Color.PURPLE,
                    net.minecraft.world.BossInfo.Overlay.PROGRESS);
            boss[0].addPlayer(p);
        })));
        s.add(pause(500));
        s.add(alert("under the boss bar", CloneWatch.HEALTH));
        s.add(until("alert card in", CloneAlerts::lastIn, 1500));
        s.add(pause(400));
        s.add(shot("alert_boss_bar", "full"));
        s.add(check("top center: card below the boss bar", () -> {
            float[] r = CloneAlerts.stackRect, b = CloneAlerts.lastBoss;
            return r != null && b != null && r[1] >= b[1] + b[3] - 0.6F;
        }));
        s.add(act("boss bar off", () -> server(p -> {
            if (boss[0] != null) {
                boss[0].removePlayer(p);
            }
        })));
        s.add(until("alert gone", () -> CloneAlerts.shown() == 0, 4500));
        // эффект зелья (удача — без влияния на игру): значок справа вверху
        s.add(alertPlace(MRConfig.AlertPosition.TOP_RIGHT));
        s.add(act("potion effect on (luck)", () -> server(p -> p.addPotionEffect(new net.minecraft.potion.PotionEffect(
                net.minecraft.init.MobEffects.LUCK, 20 * 60, 0)))));
        s.add(pause(500));
        s.add(alert("under the effect icons", CloneWatch.DEAD));
        s.add(until("alert card in", CloneAlerts::lastIn, 1500));
        s.add(pause(400));
        s.add(shot("alert_potion", "full"));
        s.add(check("top right: card below the effect icons", () -> {
            float[] r = CloneAlerts.stackRect, e = CloneAlerts.lastPotions;
            return r != null && e != null && r[1] >= e[1] + e[3] - 0.6F;
        }));
        s.add(act("potion effect off", () -> server(p -> p.removePotionEffect(net.minecraft.init.MobEffects.LUCK))));
        s.add(until("alert gone", () -> CloneAlerts.shown() == 0, 4500));
        s.add(alertPlace(MRConfig.AlertPosition.TOP_CENTER));
        // время показа: 2 с — карточка уходит через 3 с (0,5 вспышка + 0,25 выезд + 2 + 0,25 уезд); 15 с — ещё на месте через 6 с
        s.add(alert("show time 2 s", CloneWatch.HEALTH));
        s.add(pause(3400));
        s.add(check("show time 2 s: card gone after 3.4 s", () -> CloneAlerts.shown() == 0));
        s.add(act("show time 15 s", () -> c.alertSeconds = 15));
        s.add(alert("show time 15 s", CloneWatch.HEALTH));
        s.add(pause(6000));
        s.add(check("show time 15 s: card still in after 6 s", () -> CloneAlerts.shown() == 1 && CloneAlerts.lastIn()));
        s.add(act("show time 2 s, alerts cleared", () -> {
            c.alertSeconds = 2;
            CloneAlerts.clear();
        }));
    }

    // настоящая машина рядом с игроком (нижняя часть) и её числа на сервере в момент прихода сведений
    private static volatile BlockPos machinePos;
    private static volatile int machineDim;
    private static volatile int[] tileNow;
    /** Кадров подряд короче 50 мс (ожидание, пока игра успокоится после смены масштаба). */
    private static int calmFrames;
    /** Сколько мс ушло на запись снимков (замер сворачивания вычитает снимки, сделанные посреди него). */
    private static long shotMs;
    private static long shotMsAtEsc;
    private static long lastFrameNs;
    private static final int CALM_FRAMES = 60;
    /** Ники на сервере: сохранённый в шаблоне машины, поиск по UUID для игрока и для незнакомого UUID. */
    private static volatile String[] namesNow;
    /** Старый ник в шаблоне тестовой машины: машина должна заменить его текущим (PLAN стр. 84). */
    private static final String OLD_NICK = "OldNick";
    private static final UUID GHOST = UUID.nameUUIDFromBytes("matterrebirth:test-ghost".getBytes(java.nio.charset.StandardCharsets.UTF_8));

    @Nullable
    private static TileReplicator testMachine(net.minecraft.world.World w) {
        BlockPos p = machinePos;
        net.minecraft.tileentity.TileEntity t = p == null ? null : w.getTileEntity(p);
        return t instanceof TileReplicator ? (TileReplicator) t : null;
    }

    private static int[] machineKey() {
        BlockPos p = machinePos;
        return p == null ? null : new int[]{machineDim, p.getX(), p.getY(), p.getZ()};
    }

    /** Строка нашей машины в списке «Нейросвязи» (с сервера) или null. */
    @Nullable
    private static CloneListMessage.Entry machineEntry() {
        int[] k = machineKey();
        if (k == null) {
            return null;
        }
        for (CloneListMessage.Entry e : NeuroPanel.clones()) {
            if (e.dim == k[0] && e.x == k[1] && e.y == k[2] && e.z == k[3]) {
                return e;
            }
        }
        return null;
    }

    /** Сервер: собрать репликатор из двух конструкционных блоков в 3–6 блоках от игрока, шаблон — кровь игрока. */
    private static void buildMachine(EntityPlayerMP p) {
        net.minecraft.world.World w = p.world;
        BlockPos feet = new BlockPos(p.posX, p.posY, p.posZ);
        net.minecraft.util.EnumFacing look = p.getHorizontalFacing();
        net.minecraft.util.EnumFacing[] dirs = {look, look.rotateY(), look.rotateYCCW(), look.getOpposite()};
        BlockPos lower = null;
        for (int d = 3; d <= 6 && lower == null; d++) {
            for (net.minecraft.util.EnumFacing f : dirs) {
                BlockPos q = feet.offset(f, d);
                if (w.isAirBlock(q) && w.isAirBlock(q.up()) && w.isAirBlock(q.up(2))) {
                    lower = q;
                    break;
                }
            }
        }
        if (lower == null) {
            log("real machine: no free place 3-6 blocks around the player");
            return;
        }
        net.minecraft.block.state.IBlockState casing = MRContent.replicatorCasing.getDefaultState();
        w.setBlockState(lower, casing, 3);
        w.setBlockState(lower.up(), casing, 3);
        int limit = MRConfig.BALANCE.maxReplicatorsPerPlayer;
        MRConfig.BALANCE.maxReplicatorsPerPlayer = 0; // тест собирает и на лимите
        try {
            dlx.matterrebirth.block.BlockReplicator.tryForm(w, lower.up(), p);
        } finally {
            MRConfig.BALANCE.maxReplicatorsPerPlayer = limit;
        }
        net.minecraft.tileentity.TileEntity t = w.getTileEntity(lower);
        if (!(t instanceof TileReplicator)) {
            log("real machine: not formed at " + lower);
            w.setBlockToAir(lower.up());
            w.setBlockToAir(lower);
            return;
        }
        TileReplicator m = (TileReplicator) t;
        ItemStack blood = ((ItemBloodSample) MRContent.bloodSample).create(p);
        ItemBloodSample.setOwnerName(blood, OLD_NICK); // кровь «взята до смены ника»: машина обновит ник по UUID
        m.debugPattern(blood);
        m.debugTest("restart");
        machineDim = p.dimension;
        machinePos = lower;
        log("real machine: built at " + lower + " in dimension " + p.dimension + ", pattern of " + p.getName());
    }

    /** Сервер: убрать машину (оба блока), если тест её собирал. */
    private static void removeMachine() {
        BlockPos lower = machinePos;
        if (lower == null) {
            return;
        }
        machinePos = null;
        int dim = machineDim;
        MinecraftServer server = Minecraft.getMinecraft().getIntegratedServer();
        if (server == null) {
            return;
        }
        server.addScheduledTask(() -> {
            net.minecraft.world.World w = server.getWorld(dim);
            net.minecraft.tileentity.TileEntity t = w.getTileEntity(lower);
            if (t instanceof TileReplicator) {
                ((TileReplicator) t).debugTest("end");
            }
            w.setBlockToAir(lower.up()); // верхняя часть: нижняя становится конструкционным блоком
            w.setBlockToAir(lower);
            log("real machine: removed at " + lower);
        });
    }

    /** Сервер: числа машины, как в её окне (бак, запас, вход, до готовности, здоровье ×10, до гибели). */
    private static Step snapshot() {
        return act("machine numbers on the server", () -> {
            tileNow = null;
            server(p -> {
                TileReplicator t = testMachine(p.world);
                if (t != null) {
                    tileNow = new int[]{t.getTank().getFluidAmount(), (int) Math.min(Integer.MAX_VALUE, t.getSink().getEnergyStored()),
                            (int) Math.round(t.getInputEu()), t.secondsToReady(), (int) Math.round(t.getHealthExact() * 10), t.secondsToDeath()};
                }
            });
        });
    }

    /** Сведения о нашей машине пришли и сходятся с её числами на сервере (разница — не больше тика между ними). */
    private static boolean detailsMatch() {
        NeuroInfoMessage.Details d = NeuroScreen.debugDetails();
        int[] t = tileNow;
        if (d == null || t == null || !java.util.Arrays.equals(new int[]{d.dim, d.x, d.y, d.z}, machineKey())) {
            log("real machine: details " + (d == null ? "none" : "of " + d.x + " " + d.y + " " + d.z) + ", numbers " + (t == null ? "none" : "read"));
            return false;
        }
        log("real machine: details tank " + d.tank + "/" + t[0] + ", stored " + d.stored + "/" + t[1] + ", input " + d.inputEu + "/" + t[2]
                + ", ready in " + d.secondsReady + "/" + t[3] + " s, health " + d.healthTenths + "/" + t[4] + ", death in "
                + d.secondsToDeath + "/" + t[5] + " s (details/machine)");
        return Math.abs(d.tank - t[0]) <= d.tankCapacity / 50 && Math.abs(d.stored - t[1]) <= d.capacity / 50 + 1
                && Math.abs(d.inputEu - t[2]) <= Math.max(2, Math.abs(t[2]) / 10) && Math.abs(d.secondsReady - t[3]) <= 2
                && Math.abs(d.healthTenths - t[4]) <= 2 && Math.abs(d.secondsToDeath - t[5]) <= 2;
    }

    /** Открыть полноэкранную, выбрать нашу машину и дождаться свежих сведений о ней; потом сверить числа. */
    private static void openOnMachine(List<Step> s, String what) {
        s.add(press("hold", 1200));
        s.add(until("fullscreen open", NeuroScreen::isOpen, 2500));
        s.add(until("unfolded", NeuroScreen::unfolded, 4000));
        s.add(check("real machine: its card is in the list", () -> screen() != null && screen().selectAt(machineKey())));
        NeuroInfoMessage.Details[] prev = new NeuroInfoMessage.Details[1];
        s.add(until("details of the machine from the server", () -> {
            NeuroInfoMessage.Details d = NeuroScreen.debugDetails();
            return d != null && java.util.Arrays.equals(new int[]{d.dim, d.x, d.y, d.z}, machineKey());
        }, 3000));
        s.add(act("details noted", () -> prev[0] = NeuroScreen.debugDetails()));
        s.add(until("fresh details", () -> NeuroScreen.debugDetails() != prev[0], 2500));
        s.add(snapshot());
        s.add(pause(150));
        s.add(check("real machine, " + what + ": details match the machine (tank, stored, input, times, health)", HudTest::detailsMatch));
    }

    /**
     * Шаги 3 и 4б на настоящей машине (вместо ручной проверки): тест сам собирает репликатор рядом, шаблон — кровь
     * игрока, запас и бак — отладочным источником. Сведения о клоне сходятся с числами машины, время до готовности и до
     * гибели убывает; без питания у готового клона приходит настоящее уведомление — в нейрошлеме сначала вспышка места
     * «Беда», с синхронизатором карточка сразу. Hwyla и колёсико мыши. В конце машина убирается.
     */
    private static void realMachine(List<Step> s) {
        s.add(act("real counts in the strip", () -> NeuroPanel.debugCounts = null));
        s.add(act("build a clone replicator nearby (server)", () -> server(HudTest::buildMachine)));
        s.add(until("machine growing, in the Neural Link list", () -> {
            CloneListMessage.Entry e = machineEntry();
            return e != null && e.status == TileReplicator.Status.GROWING.ordinal();
        }, 15000));
        // звуки (Антон 06.12): гул и треск лазеров у самой машины. Пуск с раскруткой — если клиент застал машину тихой;
        // новая машина может прийти сразу растущей — тогда гул появляется плавно (раскрутку проверяет «power back»)
        s.add(soundCheck("sound, growing: hum and laser crackle from the machine itself",
                () -> sound().startsWith("hum ON") && sound().contains("crackling") && MachineSounds.debugPlaying(machinePos), 8000));
        ownerNames(s);
        s.add(check("Hwyla and pick block: 'Clone Replicator' shown, pick gives the construction block", () -> {
            Minecraft mc = Minecraft.getMinecraft();
            BlockPos p = machinePos;
            if (p == null) {
                return false;
            }
            net.minecraft.block.state.IBlockState st = mc.world.getBlockState(p);
            ItemStack pick = st.getBlock().getPickBlock(st, null, mc.world, p, mc.player);
            boolean pickOk = pick.getItem() == net.minecraft.item.Item.getItemFromBlock(MRContent.replicatorCasing);
            String hwyla = "no Hwyla";
            boolean hwylaOk = true;
            if (net.minecraftforge.fml.common.Loader.isModLoaded("waila")) {
                hwyla = new dlx.matterrebirth.compat.HwylaPlugin().getWailaStack(null, null).getDisplayName();
                hwylaOk = hwyla.equals(I18n.format("tile.matterrebirth.replicator.name"))
                        && !I18n.format("tile.matterrebirth.replicator.name").equals(I18n.format("tile.matterrebirth.replicator_casing.name"));
            }
            log("real machine: pick block " + pick.getDisplayName() + ", Hwyla name " + hwyla);
            return pickOk && hwylaOk;
        }));
        s.add(shot("real_machine_hud", "full"));
        // растёт: сведения = числа машины, время до готовности убывает; снять выбор — первый Esc, второй закрывает
        openOnMachine(s, "growing");
        s.add(check("real machine: details show the current nick as donor and operator", () -> {
            NeuroInfoMessage.Details d = NeuroScreen.debugDetails();
            String me = Minecraft.getMinecraft().player.getName();
            log("owner nick: details donor " + d.blood + ", operator " + d.builder + ", player " + me);
            return me.equals(d.blood) && me.equals(d.builder);
        }));
        int[] was = new int[1];
        s.add(act("ready time noted", () -> was[0] = NeuroScreen.debugDetails().secondsReady));
        s.add(pause(3000));
        s.add(check("real machine, growing: time to ready goes down", () -> {
            log("real machine: ready in " + was[0] + " s, 3 s later " + NeuroScreen.debugDetails().secondsReady + " s");
            return NeuroScreen.debugDetails().secondsReady < was[0];
        }));
        s.add(shot("real_details_growing", "full"));
        s.add(esc());
        s.add(pause(300));
        s.add(check("first Esc: selection cleared, screen open", () -> NeuroScreen.isOpen() && !screen().hasSelection()));
        s.add(esc());
        s.add(until("second Esc: folded back and closed", () -> !NeuroScreen.isOpen(), 3000));
        // готовый клон без питания: настоящее уведомление — вспышка места «Беда», через 0,5 с карточка
        s.add(act("clone ready (server)", () -> server(p -> {
            TileReplicator t = testMachine(p.world);
            if (t != null) {
                t.debugTest("ready");
            }
        })));
        s.add(until("machine ready in the list", () -> {
            CloneListMessage.Entry e = machineEntry();
            return e != null && e.stage >= TileReplicator.STAGES && e.status == TileReplicator.Status.READY.ordinal();
        }, 5000));
        s.add(soundCheck("sound, ready: hum goes on, no laser crackle",
                () -> sound().startsWith("hum ON") && !sound().contains("lasers") && !sound().contains("crackling"), 3000));
        advancements(s); // готовый клон своей крови — для «Двойника»
        s.add(pause(1500));
        int[] alarmsWere = new int[1];
        s.add(act("alerts cleared, power off (server)", () -> {
            alarmsWere[0] = MachineSounds.debugAlarms();
            CloneAlerts.clear();
            server(p -> {
                TileReplicator t = testMachine(p.world);
                if (t != null) {
                    t.debugTest("poweroff");
                }
            });
        }));
        s.add(until("real alert came", () -> CloneAlerts.shown() > 0, 6000));
        s.add(soundCheck("sound, power off: the hum winds down with echo, the machine sounds its alarm",
                () -> sound().contains("last power-off") && MachineSounds.debugAlarms() > alarmsWere[0], 6000));
        s.add(check("real alert, neuro helmet: 'Trouble' slot, card waits 0.5 s for the flash", () -> CloneAlerts.lastSlot() == NeuroPanel.SLOT_TROUBLE
                && CloneAlerts.lastDelay() == CloneAlerts.FLASH_MS && !CloneAlerts.lastIn()));
        s.add(pause(200));
        s.add(shot("real_alert_flash", "full"));
        s.add(until("alert card in", CloneAlerts::lastIn, 1500));
        s.add(shot("real_alert_card", "full"));
        // без питания: здоровье падает, время до гибели убывает
        openOnMachine(s, "losing health");
        s.add(act("death time noted", () -> was[0] = NeuroScreen.debugDetails().secondsToDeath));
        s.add(pause(3000));
        s.add(check("real machine, no power: time to death goes down", () -> {
            int now = NeuroScreen.debugDetails().secondsToDeath;
            log("real machine: death in " + was[0] + " s, 3 s later " + now + " s, health " + NeuroScreen.debugDetails().healthTenths / 10F);
            return was[0] > 0 && now < was[0];
        }));
        s.add(shot("real_details_losing", "full"));
        s.add(esc());
        s.add(esc());
        s.add(until("folded back and closed", () -> !NeuroScreen.isOpen(), 3000));
        // беда кончилась (питание вернули), синхронизатор: строки «Нейросвязь» нет — карточка сразу
        s.add(act("power on (server)", () -> server(p -> {
            TileReplicator t = testMachine(p.world);
            if (t != null) {
                t.debugTest("poweron");
            }
        })));
        s.add(soundCheck("sound, power back: spin-up again", () -> sound().contains("last spin-up"), 5000));
        s.add(pause(7500)); // беда гаснет после 5 спокойных проверок по секунде
        s.add(act("neuro synchronizer on the head", () -> server(p -> p.setItemStackToSlot(EntityEquipmentSlot.HEAD,
                new ItemStack(MRContent.neuroSynchronizer)))));
        s.add(until("strip gone", () -> !HelmetHud.stripShown(), 3000));
        s.add(act("alerts cleared, power off again (server)", () -> {
            CloneAlerts.clear();
            server(p -> {
                TileReplicator t = testMachine(p.world);
                if (t != null) {
                    t.debugTest("poweroff");
                }
            });
        }));
        s.add(until("real alert came", () -> CloneAlerts.shown() > 0, 6000));
        s.add(check("real alert, synchronizer: no strip, card at once", () -> CloneAlerts.lastSlot() == NeuroPanel.SLOT_TROUBLE
                && CloneAlerts.lastDelay() == 0));
        s.add(pause(300));
        s.add(shot("real_alert_synchronizer", "full"));
        jeiPages(s);
        BlockPos[] removedAt = new BlockPos[1];
        s.add(act("machine removed, neuro helmet back (full mode)", () -> {
            removedAt[0] = machinePos;
            removeMachine();
            CloneAlerts.clear();
            server(p -> {
                ItemStack h = helmet(true);
                HudModes.set(h, HudModes.FULL);
                p.setItemStackToSlot(EntityEquipmentSlot.HEAD, h);
            });
        }));
        s.add(pause(1500));
        s.add(check("machine gone from the list", () -> machineEntry() == null));
        s.add(check("sound: machine broken, its sound faded and the source is freed",
                () -> removedAt[0] != null && "none".equals(MachineSounds.debugState(removedAt[0]))));
    }

    /**
     * Текущий ник по UUID (PLAN стр. 84, Антон 05.12): шаблон машины собран с кровью «OldNick» (тот же UUID) — машина
     * сама заменяет сохранённый ник текущим и шлёт клиентам; образец со старым ником в подсказке показывает текущий;
     * незнакомый UUID — сохранённый ник; ник, присланный сервером, клиент показывает, когда владельца нет в сети.
     */

    // --- достижения (PLAN стр. 88, Антон 06.12) ---

    /** Какие из 12 были у игрока до проверки (null — проверка не начиналась или уже вернула всё). */
    private static java.util.Set<String> advHad;
    private static Boolean advAnnounce;
    private static volatile boolean advDone;
    private static volatile boolean advFlag;
    private static volatile String advTree;
    private static volatile boolean advTreeOk;
    private static volatile int advReady;
    private static volatile String advGot;

    /** Ожидаемое дерево: ключ → родитель, рамка (раскадровка achievements-storyboard.html). */
    private static final String[][] ADV_TREE = {
            {"root", null, "TASK"}, {"blood", "root", "TASK"}, {"scan", "blood", "TASK"}, {"crystal", "scan", "TASK"},
            {"cradle", "crystal", "TASK"}, {"twin", "cradle", "GOAL"}, {"sync", "twin", "TASK"},
            {"rebirth", "sync", "GOAL"}, {"quantum", "rebirth", "GOAL"}, {"anchor", "rebirth", "CHALLENGE"},
            {"hardcore", "rebirth", "CHALLENGE"}, {"backup", "twin", "TASK"}};

    /**
     * Достижения: дерево и значки на сервере, выдача из событий мода (готовый клон, перенос, шлем на голову), вкладка
     * в окне достижений (снимок). Прогресс игрока до проверки запоминается и в конце возвращается как был; сообщения
     * в чат на время проверки выключены, всплывашки убираются.
     */
    private static void advancements(List<Step> s) {
        s.add(act("advancements: progress noted, chat announcements off, test grants on (server)", () -> {
            advDone = false;
            server(p -> {
                java.util.Set<String> had = new java.util.HashSet<>();
                for (String k : MRAdvancements.ALL) {
                    if (MRAdvancements.has(p, k)) {
                        had.add(k);
                    }
                }
                advHad = had;
                net.minecraft.world.GameRules rules = p.world.getGameRules();
                advAnnounce = rules.getBoolean("announceAdvancements");
                rules.setOrCreateGameRule("announceAdvancements", "false");
                advTree = advTree(p);
                MRAdvancements.debugMute = false;
                for (String k : MRAdvancements.ALL) {
                    MRAdvancements.revoke(p, k);
                }
                advReady = MRAdvancements.readyClones(p.getUniqueID());
                MRAdvancements.cloneReady(p.getUniqueID());
                MRAdvancements.transferred(p, true, true);
                advGot = advGot(p);
                advHead = p.getItemStackFromSlot(EntityEquipmentSlot.HEAD).copy(); // свой режим HUD у шлема в NBT
                p.setItemStackToSlot(EntityEquipmentSlot.HEAD, ItemStack.EMPTY); // «На связи» — через смену шлема
                advDone = true;
            });
        }));
        s.add(until("advancements: server part done", () -> advDone, 3000));
        s.add(check("advancements: 12 in one chain (syringe ... transfer, three transfer challenges, 'Plan B' after 'Double'), "
                + "frames and item icons as in the storyboard, only 'Hardcore' hidden, background found", () -> {
            log("advancements tree: " + advTree);
            boolean bg = false;
            try {
                Minecraft.getMinecraft().getResourceManager().getResource(new net.minecraft.util.ResourceLocation(
                        MatterRebirth.MOD_ID, "textures/gui/advancements/backgrounds/replicator.png"));
                bg = true;
            } catch (java.io.IOException e) {
                log("advancements: background not found: " + e);
            }
            return advTreeOk && bg;
        }));
        s.add(check("advancements: title and description of all 12 in ru and en", () -> {
            java.util.Set<String> ru = langKeys("ru_ru"), en = langKeys("en_us");
            List<String> missing = new ArrayList<>();
            for (String k : MRAdvancements.ALL) {
                for (String part : new String[]{"title", "description"}) {
                    String key = "advancements.matterrebirth." + k + "." + part;
                    if (!ru.contains(key)) {
                        missing.add("ru " + key);
                    }
                    if (!en.contains(key)) {
                        missing.add("en " + key);
                    }
                }
            }
            log("advancements: missing texts " + missing);
            return missing.isEmpty();
        }));
        s.add(check("advancements: a ready clone of your blood gives 'Double', one clone is not 'Plan B'; a transfer gives "
                + "'Not Today', with the quantum neuro helmet 'Quantum Mind', into another dimension 'Across Dimensions', "
                + "'Hardcore' only in a Hardcore world", () -> {
            boolean hardcore = Minecraft.getMinecraft().world.getWorldInfo().isHardcoreModeEnabled();
            log("advancements: ready clones " + advReady + ", granted " + advGot + ", hardcore world " + hardcore);
            String want = "twin rebirth quantum anchor" + (hardcore ? " hardcore" : "");
            return advReady == 1 && want.equals(advGot);
        }));
        s.add(pause(300)); // тик с пустой головой: игра сравнивает снаряжение раз в тик
        s.add(act("the same neuro helmet back on the head (server)", () -> server(p -> p.setItemStackToSlot(EntityEquipmentSlot.HEAD,
                advHead.isEmpty() ? helmet(true) : advHead))));
        s.add(until("advancements: putting on the neuro helmet gives 'Linked'", () -> {
            server(p -> advFlag = MRAdvancements.has(p, MRAdvancements.SYNC));
            return advFlag;
        }, 3000));
        s.add(act("all 12 for the tab picture (server)", () -> server(p -> {
            for (String k : MRAdvancements.ALL) {
                MRAdvancements.grant(p, k);
            }
        })));
        s.add(pause(700));
        s.add(act("advancements screen, Matter Rebirth tab", () -> {
            Minecraft mc = Minecraft.getMinecraft();
            net.minecraft.client.multiplayer.ClientAdvancementManager m = mc.player.connection.getAdvancementManager();
            mc.displayGuiScreen(new net.minecraft.client.gui.advancements.GuiScreenAdvancements(m));
            net.minecraft.advancements.Advancement root = m.getAdvancementList().getAdvancement(MRAdvancements.id("root"));
            if (root != null) {
                m.setSelectedTab(root, true);
            }
        }));
        s.add(pause(500));
        s.add(check("advancements screen: the client has all 12 with translated titles, our tab is open", () -> {
            Minecraft mc = Minecraft.getMinecraft();
            net.minecraft.advancements.AdvancementList list = mc.player.connection.getAdvancementManager().getAdvancementList();
            List<String> bad = new ArrayList<>();
            for (String k : MRAdvancements.ALL) {
                net.minecraft.advancements.Advancement a = list.getAdvancement(MRAdvancements.id(k));
                String title = a == null || a.getDisplay() == null ? null : a.getDisplay().getTitle().getUnformattedText();
                if (title == null || title.startsWith("advancements.")) {
                    bad.add(k + "=" + title);
                }
            }
            log("advancements screen: " + mc.currentScreen + ", untranslated or missing " + bad);
            mc.getToastGui().clear();
            return bad.isEmpty() && mc.currentScreen instanceof net.minecraft.client.gui.advancements.GuiScreenAdvancements;
        }));
        s.add(pause(100));
        s.add(shot("advancements_tab", "full"));
        s.add(act("advancements screen closed, progress as before the test (server)", () -> {
            Minecraft.getMinecraft().displayGuiScreen(null);
            restoreAdvancements();
        }));
        s.add(pause(700));
        s.add(act("toasts cleared", () -> Minecraft.getMinecraft().getToastGui().clear()));
        s.add(until("advancements: progress as before the test", () -> {
            server(p -> advFlag = advHad == null && advGot(p).equals(advExpect));
            return advFlag;
        }, 3000));
    }

    /** Шлем с головы на время проверки «На связи» — возвращается он же (в нём режим HUD). */
    private static volatile ItemStack advHead = ItemStack.EMPTY;

    /** Что должно быть получено после возврата (как до проверки), по порядку ALL. */
    private static volatile String advExpect = "";

    /** Вернуть игроку прогресс, как до проверки, и правило чата (сервер); проверка не начиналась — ничего. */
    private static void restoreAdvancements() {
        java.util.Set<String> had = advHad;
        Boolean announce = advAnnounce;
        if (had == null) {
            return;
        }
        StringBuilder expect = new StringBuilder();
        for (String k : MRAdvancements.ALL) {
            if (had.contains(k)) {
                expect.append(expect.length() > 0 ? " " : "").append(k);
            }
        }
        advExpect = expect.toString();
        server(p -> {
            MRAdvancements.debugMute = false;
            for (String k : MRAdvancements.ALL) {
                if (had.contains(k)) {
                    MRAdvancements.grant(p, k);
                } else {
                    MRAdvancements.revoke(p, k);
                }
            }
            MRAdvancements.debugMute = steps != null;
            if (announce != null) {
                p.world.getGameRules().setOrCreateGameRule("announceAdvancements", String.valueOf(announce));
            }
            log("advancements restored: had " + had + ", now " + advGot(p));
            advHad = null;
            advAnnounce = null;
        });
    }

    /** Полученные из 12, через пробел, по порядку ALL. */
    private static String advGot(EntityPlayerMP p) {
        StringBuilder b = new StringBuilder();
        for (String k : MRAdvancements.ALL) {
            if (MRAdvancements.has(p, k)) {
                b.append(b.length() > 0 ? " " : "").append(k);
            }
        }
        return b.toString();
    }

    /** Сверка дерева достижений на сервере с ADV_TREE; итог — в advTreeOk, отчёт — строкой. */
    private static String advTree(EntityPlayerMP p) {
        net.minecraft.advancements.AdvancementManager mgr = p.getServer().getAdvancementManager();
        List<String> bad = new ArrayList<>();
        StringBuilder b = new StringBuilder();
        for (String[] row : ADV_TREE) {
            net.minecraft.advancements.Advancement a = mgr.getAdvancement(MRAdvancements.id(row[0]));
            if (a == null || a.getDisplay() == null) {
                bad.add(row[0] + " missing");
                continue;
            }
            net.minecraft.advancements.DisplayInfo d = a.getDisplay();
            String parent = a.getParent() == null ? null : a.getParent().getId().getPath();
            ItemStack icon = d.getIcon();
            b.append(row[0]).append('<').append(parent).append(' ').append(d.getFrame()).append(d.isHidden() ? " hidden" : "")
                    .append(' ').append(icon.getItem().getRegistryName()).append(':').append(icon.getMetadata()).append("; ");
            if (!java.util.Objects.equals(parent, row[1])) {
                bad.add(row[0] + " parent " + parent);
            }
            if (!d.getFrame().name().equals(row[2])) {
                bad.add(row[0] + " frame " + d.getFrame());
            }
            if (d.isHidden() != "hardcore".equals(row[0])) {
                bad.add(row[0] + " hidden " + d.isHidden());
            }
            if (!advIcon(row[0], icon)) {
                bad.add(row[0] + " icon " + icon);
            }
            if (row[1] == null && d.getBackground() == null) {
                bad.add("root without background");
            }
            if (("root".equals(row[0]) || "crystal".equals(row[0])) != a.getCriteria().values().stream()
                    .anyMatch(c -> c.getCriterionInstance().getId().getPath().equals("inventory_changed"))) {
                bad.add(row[0] + " criteria " + a.getCriteria().keySet());
            }
        }
        advTreeOk = bad.isEmpty();
        return b + "problems " + bad;
    }

    private static boolean advIcon(String key, ItemStack icon) {
        switch (key) {
            case "root":
                return icon.getItem() == MRContent.vacuumSyringe;
            case "blood":
                return icon.getItem() == MRContent.bloodSample;
            case "scan":
                return ItemStack.areItemsEqual(icon, IC2Items.getItem("te", "scanner"));
            case "crystal":
                return icon.getItem() == MRContent.resonantCrystal;
            case "cradle":
                return icon.getItem() == net.minecraft.item.Item.getItemFromBlock(MRContent.replicatorCasing);
            case "twin": {
                net.minecraftforge.fluids.FluidStack f = net.minecraftforge.fluids.FluidUtil.getFluidContained(icon);
                return f != null && f.getFluid() != null && "ic2uu_matter".equals(f.getFluid().getName());
            }
            case "sync":
                return icon.getItem() == MRContent.neuroSynchronizer;
            case "rebirth":
                return icon.getItem() == net.minecraft.init.Items.SKULL && icon.getMetadata() == 3;
            case "quantum":
                return NeuroLink.isNeuroHelmet(icon);
            case "anchor":
                return icon.getItem() == MRContent.dimensionalAnchor;
            case "hardcore":
                return icon.getItem() == net.minecraft.init.Items.SKULL && icon.getMetadata() == 1;
            case "backup":
                return ItemStack.areItemsEqual(icon, IC2Items.getItem("te", "pattern_storage"));
            default:
                return false;
        }
    }

    /**
     * Страницы HEI (PLAN стр. 87, раскадровки jei-storyboard*.html): кнопка «i» в окне настоящей машины открывает раздел
     * «Репликатор клонов» на второй странице (выращивание; первая — сборка машины); на страницах числа сервера, ничего
     * не наезжает и не выходит за окно HEI; снимок каждой страницы. Скорость здоровья в подсказках окна — по настройке жизни без питания.
     */
    private static void jeiPages(List<Step> s) {
        s.add(check("health rate in the window tips follows 'life without power': 20 min — 1 per minute, 5 min — 1 per 15 s, 25 min — 1 per 1 min 15 s", () -> {
            int was = BalanceMessage.cloneLifeMinutes;
            try {
                BalanceMessage.cloneLifeMinutes = 20;
                String m20 = GuiReplicator.healthRate();
                BalanceMessage.cloneLifeMinutes = 5;
                String m5 = GuiReplicator.healthRate();
                BalanceMessage.cloneLifeMinutes = 25;
                String m25 = GuiReplicator.healthRate();
                log("health rate: 20 min '" + m20 + "', 5 min '" + m5 + "', 25 min '" + m25 + "'");
                return m20.equals(I18n.format("matterrebirth.fs.d.heal_rate"))
                        && m5.equals(I18n.format("matterrebirth.fs.d.loss_rate", I18n.format("matterrebirth.fs.time.s", 15)))
                        && m25.equals(I18n.format("matterrebirth.fs.d.loss_rate", I18n.format("matterrebirth.fs.time.ms", 1, 15)));
            } finally {
                BalanceMessage.cloneLifeMinutes = was;
            }
        }));
        if (!net.minecraftforge.fml.common.Loader.isModLoaded("jei")) {
            s.add(act("HEI not installed", () -> log("HEI not installed: JEI pages not checked")));
            return;
        }
        s.add(act("open the machine window (server)", () -> server(p -> {
            BlockPos pos = machinePos;
            if (pos != null) {
                p.openGui(MatterRebirth.instance, dlx.matterrebirth.inventory.MRGuiHandler.REPLICATOR, p.world, pos.getX(), pos.getY(), pos.getZ());
            }
        })));
        s.add(until("machine window open", () -> Minecraft.getMinecraft().currentScreen instanceof GuiReplicator, 3000));
        s.add(pause(300));
        s.add(act("click 'i' in the machine window", () -> {
            if (Minecraft.getMinecraft().currentScreen instanceof GuiReplicator) {
                ((GuiReplicator) Minecraft.getMinecraft().currentScreen).debugClickInfo();
            }
        }));
        s.add(until("HEI opened the Clone Replicator section", () ->
                dlx.matterrebirth.compat.jei.MRJeiPlugin.REPLICATOR.equals(dlx.matterrebirth.compat.jei.MRJeiPlugin.debugCategory()), 3000));
        s.add(check("'i' opened page 2 (growing) of " + dlx.matterrebirth.compat.jei.ReplicatorPage.COUNT + ", one page per screen", () -> {
            String pg = dlx.matterrebirth.compat.jei.MRJeiPlugin.debugPage();
            log("HEI page " + pg);
            return ("2/" + dlx.matterrebirth.compat.jei.ReplicatorPage.COUNT).equals(pg);
        }));
        s.add(act("HEI previous page (assembly)", dlx.matterrebirth.compat.jei.MRJeiPlugin::debugPreviousPage));
        String[] names = dlx.matterrebirth.compat.jei.ReplicatorPage.NAMES;
        for (int i = 0; i < dlx.matterrebirth.compat.jei.ReplicatorPage.COUNT; i++) {
            final int page = i;
            if (i > 0) {
                s.add(act("HEI next page", dlx.matterrebirth.compat.jei.MRJeiPlugin::debugNextPage));
            }
            s.add(act("page " + (i + 1) + " not drawn yet", () -> dlx.matterrebirth.compat.jei.ReplicatorPage.debugText[page] = null));
            s.add(until("page " + (i + 1) + " drawn", () -> dlx.matterrebirth.compat.jei.ReplicatorPage.debugText[page] != null, 2000));
            s.add(pause(200));
            s.add(check("HEI page " + (i + 1) + " (" + names[i] + "): server numbers shown, nothing overlaps, fits the HEI window", () -> {
                String t = dlx.matterrebirth.compat.jei.ReplicatorPage.debugText[page];
                int bottom = dlx.matterrebirth.compat.jei.ReplicatorPage.debugBottom[page];
                boolean over = dlx.matterrebirth.compat.jei.ReplicatorPage.debugOverlap[page];
                log("HEI page " + (page + 1) + ": bottom " + bottom + " of 148, overlap " + over + (over ? " (" + dlx.matterrebirth.compat.jei.ReplicatorPage.debugWhy[page] + ")" : "") + ", text: " + (t == null ? null : t.replace('\n', '|')));
                if (t == null || over || bottom > 148) {
                    return false;
                }
                switch (names[page]) {
                    case "assembly":
                        return t.contains(I18n.format("tile.matterrebirth.replicator.name")) && t.contains("HV")
                                && (BalanceMessage.maxReplicatorsPerPlayer == 0 || t.contains(String.valueOf(BalanceMessage.maxReplicatorsPerPlayer)));
                    case "grow":
                        return t.contains(BalanceMessage.cloneUu + " mB") && t.contains(String.valueOf(BalanceMessage.growEu))
                                && t.contains(dlx.matterrebirth.compat.jei.ReplicatorPage.minutes(BalanceMessage.cloneGrowMinutes * 1200));
                    case "life":
                        return t.contains(String.valueOf(BalanceMessage.lifeEu)) && t.contains(String.valueOf(BalanceMessage.lifeUuPerDay))
                                && t.contains(String.valueOf(BalanceMessage.holdEu)) && t.contains(NeuroScreen.duration(BalanceMessage.cloneLifeMinutes * 60))
                                && (BalanceMessage.refundPercent == 0 || t.contains(BalanceMessage.refundPercent + " %"));
                    case "transfer":
                        return t.contains(BalanceMessage.xpKeptSynchronizer + " %") && t.contains(BalanceMessage.xpKeptQuantum + " %")
                                && t.contains(BalanceMessage.awakeningEffects + " %");
                    default:
                        return t.contains(I18n.format("jei.matterrebirth.flow.dead"));
                }
            }));
            s.add(shot("jei_" + (i + 1) + "_" + names[i], "full"));
        }
        s.add(act("close HEI and the machine window", () -> {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc.player != null) {
                mc.player.closeScreen();
            }
            mc.displayGuiScreen(null);
        }));
        s.add(pause(300));
    }

    private static void ownerNames(List<Step> s) {
        s.add(act("names on the server", () -> server(p -> {
            TileReplicator t = testMachine(p.world);
            namesNow = new String[]{t != null ? ItemBloodSample.getOwnerName(t.getPattern()) : null,
                    OwnerNames.server(p.getUniqueID(), OLD_NICK), OwnerNames.server(GHOST, "Ghost")};
        })));
        s.add(pause(300));
        s.add(check("owner nick, server: machine replaced OldNick with the current nick; lookup by UUID, unknown UUID keeps its nick", () -> {
            String me = Minecraft.getMinecraft().player.getName();
            String[] n = namesNow;
            log("owner nick: server pattern " + (n == null ? "?" : n[0] + ", lookup " + n[1] + ", unknown " + n[2]) + ", player " + me);
            return n != null && me.equals(n[0]) && me.equals(n[1]) && "Ghost".equals(n[2]);
        }));
        s.add(check("owner nick, client: machine came with the current nick, window shows it", () -> {
            Minecraft mc = Minecraft.getMinecraft();
            BlockPos p = machinePos;
            net.minecraft.tileentity.TileEntity t = p != null ? mc.world.getTileEntity(p) : null;
            if (!(t instanceof TileReplicator)) {
                return false;
            }
            TileReplicator m = (TileReplicator) t;
            log("owner nick: client pattern stored " + ItemBloodSample.getOwnerName(m.getPattern()) + ", shown " + m.getPatternName()
                    + ", operator " + m.getOwnerName());
            String me = mc.player.getName();
            return me.equals(ItemBloodSample.getOwnerName(m.getPattern())) && me.equals(m.getPatternName()) && me.equals(m.getOwnerName());
        }));
        s.add(check("owner nick, item: sample taken as OldNick shows the current nick in its name and tooltip", () -> {
            Minecraft mc = Minecraft.getMinecraft();
            ItemStack old = ((ItemBloodSample) MRContent.bloodSample).create(mc.player);
            ItemBloodSample.setOwnerName(old, OLD_NICK);
            String name = old.getDisplayName();
            List<String> tip = old.getTooltip(mc.player, net.minecraft.client.util.ITooltipFlag.TooltipFlags.NORMAL);
            String all = String.join(" | ", tip);
            log("owner nick: sample name '" + name + "', tooltip " + all);
            String me = mc.player.getName();
            return name.contains(me) && !name.contains(OLD_NICK) && all.contains(me) && !all.contains(OLD_NICK);
        }));
        s.add(check("owner nick, client: owner not online — nick sent by the server, else the stored one", () -> {
            UUID away = UUID.randomUUID(); // каждый прогон новый: клиент его ещё не знает
            String before = OwnerNames.display(away, "Ghost");
            OwnerNames.learn(away, "NewGhost");
            String after = OwnerNames.display(away, "Ghost");
            log("owner nick: unknown UUID " + before + ", after the server sent a nick " + after);
            return "Ghost".equals(before) && "NewGhost".equals(after);
        }));
    }

    /** Шаги 1–2: клавиша HUD с другими шлемами, у которых есть HUD IC2 (нано, солнечные Advanced Solar Panels…), — если есть. */
    private static void otherHelmets(List<Step> s) {
        List<ItemStack> found = new ArrayList<>();
        for (net.minecraft.item.Item item : net.minecraft.item.Item.REGISTRY) {
            if (!(item instanceof net.minecraft.item.ItemArmor) || ((net.minecraft.item.ItemArmor) item).armorType != EntityEquipmentSlot.HEAD
                    || item == NeuroLink.quantumHelmet()) {
                continue;
            }
            ItemStack h = new ItemStack(item);
            double max = ElectricItem.manager.getMaxCharge(h);
            if (max > 0) {
                ElectricItem.manager.charge(h, max, Integer.MAX_VALUE, true, false);
            }
            if (HudModes.provides(h)) {
                found.add(h);
            }
        }
        StringBuilder names = new StringBuilder();
        for (ItemStack h : found) {
            names.append(names.length() == 0 ? "" : ", ").append(h.getItem().getRegistryName());
        }
        s.add(act("other HUD helmets", () -> log("other helmets with the IC2 HUD: " + (found.isEmpty() ? "none" : names)
                + "; Advanced Solar Panels " + (net.minecraftforge.fml.common.Loader.isModLoaded("advanced_solar_panels") ? "loaded" : "not loaded"))));
        for (ItemStack h : found) {
            String name = String.valueOf(h.getItem().getRegistryName());
            s.add(act(name + ", HUD off", () -> server(p -> {
                ItemStack copy = h.copy();
                HudModes.set(copy, HudModes.OFF);
                p.setItemStackToSlot(EntityEquipmentSlot.HEAD, copy);
            })));
            s.add(until(name + " on the head, mode off", () -> HudModes.hudHelmet(Minecraft.getMinecraft().player).getItem() == h.getItem()
                    && mode() == HudModes.OFF, 3000));
            s.add(press("short", 100));
            s.add(until(name + ": mode basic", () -> mode() == HudModes.BASIC, 3000));
            s.add(check(name + ": short press switches, action bar says so", () -> actionBar("matterrebirth.hud.mode.basic")));
            s.add(press("hold", 800));
            s.add(pause(1100));
            s.add(check(name + ": hold keeps the mode, opens nothing", () -> mode() == HudModes.BASIC && !NeuroScreen.isOpen()));
            s.add(shot("helmet_" + name.replace(':', '_'), "left"));
        }
    }

    private static NeuroScreen screen() {
        return (NeuroScreen) Minecraft.getMinecraft().currentScreen;
    }

    /** Разделы панели в последнем кадре — ровно эти (ключи fs.*). */
    private static boolean cause(String want) {
        log("fullscreen: cause " + NeuroScreen.lastCause);
        return want.equals(NeuroScreen.lastCause);
    }

    private static boolean sections(String... keys) {
        StringBuilder b = new StringBuilder();
        for (String k : keys) {
            b.append(b.length() == 0 ? "" : "|").append(I18n.format("matterrebirth.fs." + k));
        }
        log("fullscreen: sections " + NeuroScreen.lastSections);
        return b.toString().equals(NeuroScreen.lastSections);
    }

    /** Щелчок ЛКМ в точке экрана (пиксели интерфейса) — тем же путём, что мышь. */
    private static Step click(String name, java.util.function.Supplier<float[]> where) {
        return act(name, () -> {
            float[] p = where.get();
            if (p == null) {
                fail(name + ": nothing to click");
                return;
            }
            mouse(p[0], p[1]);
        });
    }

    private static void mouse(float x, float y) {
        try {
            screen().mouseClicked((int) x, (int) y, 0);
        } catch (java.io.IOException e) {
            fail("click: " + e);
        }
    }

    /** Сервер прислал сведения о выбранной машине: 0 теряет здоровье, 1 растёт, 2 нужно UU, 3 перегрузка, 4 погиб. */
    private static Step details(String name, int kind) {
        return act("details from the 'server': " + name, () -> {
            int[] key = screen().selectedKey();
            if (key == null) {
                fail("details " + name + ": nothing selected");
                return;
            }
            NeuroScreen.putInfo(sampleSummary(screen().bestGrowKey()), sampleDetails(key, kind));
        });
    }

    /** Сводка как в раскадровке panel_summary.png. */
    private static NeuroInfoMessage.Summary sampleSummary(int[] best) {
        NeuroInfoMessage.Summary m = new NeuroInfoMessage.Summary();
        m.growCount = 12;
        m.growEach = 512;
        m.growEu = 12 * 512;
        m.lifeCount = 11;
        m.lifeEach = 32;
        m.lifeEu = 11 * 32;
        m.holdCount = 6;
        m.holdEach = 16;
        m.holdEu = 6 * 16;
        m.lifeUuDay = 264;
        m.growUuNeed = 13941;
        m.noUu = 2;
        if (best != null) {
            m.best = true;
            m.bestDim = best[0];
            m.bestX = best[1];
            m.bestY = best[2];
            m.bestZ = best[3];
            m.bestSeconds = 160;
        }
        return m;
    }

    private static NeuroInfoMessage.Details sampleDetails(int[] key, int kind) {
        NeuroInfoMessage.Details d = new NeuroInfoMessage.Details();
        d.dim = key[0];
        d.x = key[1];
        d.y = key[2];
        d.z = key[3];
        d.secondsToDeath = -1;
        d.tankCapacity = 16000;
        d.lifeUuDay = 24;
        d.capacity = 1000000;
        d.holdEu = 16;
        d.overclockers = 2;
        d.growEu = (int) Math.round(TileReplicator.growEu(2));
        d.builder = Minecraft.getMinecraft().player.getName();
        d.blood = d.builder;
        switch (kind) {
            case 0: // готовый, без UU теряет здоровье: 7 ед., 1 ед. в минуту
                d.healthTenths = 70;
                d.secondsToDeath = 7 * 60;
                d.uuDays = 0;
                d.inputEu = 512;
                d.useKind = TileReplicator.EU_USE_LIFE;
                d.useEu = 32;
                d.stored = 960000;
                break;
            case 1: // растёт
                d.secondsStage = 150;
                d.secondsReady = 760;
                d.uuToReady = 9400;
                d.tank = 12000;
                d.inputEu = d.growEu;
                d.useKind = TileReplicator.EU_USE_GROW;
                d.useEu = d.growEu;
                d.stored = 1000000;
                d.anchor = true;
                d.anchorWorking = true;
                break;
            case 2: // нужно UU на стадию
                d.uuShort = 1950;
                d.uuToReady = 13950;
                d.tank = 450;
                d.inputEu = 16;
                d.useKind = TileReplicator.EU_USE_HOLD;
                d.useEu = 16;
                d.stored = 1000000;
                break;
            case 3: // перегрузка: 16 ускорителей, шаг дороже половины запаса
                d.overclockers = 16;
                d.growEu = (int) Math.round(TileReplicator.growEu(16));
                d.uuToReady = 6200;
                d.tank = 8000;
                d.inputEu = 2048;
                d.useKind = TileReplicator.EU_USE_HOLD;
                d.useEu = 16;
                d.stored = 520000;
                break;
            default: // погиб
                d.tank = 3000;
                d.inputEu = 0;
                d.useKind = TileReplicator.EU_USE_NONE;
                d.stored = 1000000;
                break;
        }
        return d;
    }

    /**
     * Масштаб интерфейса при открытом экране: игра сама пересчитывает размер экрана только при смене размера окна (в
     * настройках масштаба экран другой), поэтому — тем же путём, что при смене размера окна.
     */
    private static Step screenGui(int scale) {
        return act("GUI scale " + scale + " (screen resized)", () -> {
            Minecraft mc = Minecraft.getMinecraft();
            mc.gameSettings.guiScale = scale;
            ScaledResolution r = new ScaledResolution(mc);
            if (mc.currentScreen != null) {
                mc.currentScreen.onResize(mc, r.getScaledWidth(), r.getScaledHeight());
            }
        });
    }

    /** Esc на открытом экране — тем же путём, что настоящая клавиша. */
    private static Step esc() {
        return act("Esc", () -> {
            net.minecraft.client.gui.GuiScreen g = Minecraft.getMinecraft().currentScreen;
            if (g instanceof NeuroScreen) {
                try {
                    ((NeuroScreen) g).keyTyped((char) 0, org.lwjgl.input.Keyboard.KEY_ESCAPE);
                } catch (java.io.IOException e) {
                    fail("Esc: " + e);
                }
            }
        });
    }

    /** Свёрнута только группа g (−1 — ни одной). */
    private static boolean shutOnly(int g) {
        for (int q = 0; q < NeuroPanel.SLOTS; q++) {
            if (NeuroScreen.shut(q) != (q == g)) {
                return false;
            }
        }
        return true;
    }

    /** Столбцы: сколько влезает по ширине ~200, ещё один уже не влез бы; при одном столбце панели нет. */
    private static boolean columnsFit() {
        Minecraft mc = Minecraft.getMinecraft();
        float sw = new ScaledResolution(mc).getScaledWidth();
        int n = NeuroScreen.lastColumns;
        float need = 2 * NeuroScreen.M + n * NeuroScreen.COL_W + (n - 1) * NeuroScreen.GAP;
        float more = need + NeuroScreen.COL_W + NeuroScreen.GAP;
        log("fullscreen: width " + sw + ", columns " + n + ", panel " + NeuroScreen.lastPanel + ", column width "
                + NeuroScreen.lastColumnWidth);
        return n >= 1 && (need <= sw || n == 1) && more > sw && NeuroScreen.lastPanel == n > 1
                && NeuroScreen.lastColumnWidth >= NeuroScreen.COL_W - 0.01F;
    }

    /** Список как в раскадровке: состояния по группам, рост и места — постоянные (одинаковые снимки от прогона к прогону). */
    static List<CloneListMessage.Entry> sampleClones() {
        Minecraft mc = Minecraft.getMinecraft();
        int px = (int) Math.floor(mc.player.posX);
        int pz = (int) Math.floor(mc.player.posZ);
        java.util.Random r = new java.util.Random(4122);
        List<CloneListMessage.Entry> out = new ArrayList<>();
        int[][] spec = { // статус (−1 нет связи, −2 погиб), стадия, сколько
                {CloneListMessage.NO_LINK, 3, 1},
                {TileReplicator.Status.NEED_UU.ordinal(), 2, 1}, {TileReplicator.Status.LOW_POWER.ordinal(), 3, 1},
                {TileReplicator.Status.CHARGING.ordinal(), 1, 1}, {TileReplicator.Status.OVERLOAD.ordinal(), 4, 1},
                {TileReplicator.Status.NEED_UU.ordinal(), 6, 1}, {TileReplicator.Status.ROLLBACK.ordinal(), 3, 1},
                {-2, 6, 1},
                {TileReplicator.Status.PAUSED.ordinal(), 2, 2},
                {TileReplicator.Status.GROWING.ordinal(), -1, 12},
                {TileReplicator.Status.READY.ordinal(), 6, 11}};
        int[] share = {200, 150, 150, 150, 250, 100};
        for (int[] k : spec) {
            for (int i = 0; i < k[2]; i++) {
                int stage = k[1] >= 0 ? k[1] : r.nextInt(6);
                int pct = stage >= 6 ? 0 : 5 + r.nextInt(90);
                int growth = 0;
                for (int st = 0; st < Math.min(stage, 6); st++) {
                    growth += share[st];
                }
                if (stage < 6) {
                    growth += share[stage] * pct / 100;
                }
                int far = r.nextInt(10);
                int dim = far < 7 ? 0 : far < 9 ? -1 : 1;
                String dimName = dim == 0 ? "overworld" : dim == -1 ? "the_nether" : "the_end";
                int x = dim == 0 ? px + r.nextInt(600) - 300 : r.nextInt(800) - 400;
                int z = dim == 0 ? pz + r.nextInt(600) - 300 : r.nextInt(800) - 400;
                boolean dead = k[0] == -2;
                int status = dead ? TileReplicator.Status.READY.ordinal() : k[0];
                int health = stage >= 6 ? (dead ? 0 : k[0] == TileReplicator.Status.NEED_UU.ordinal() ? 7 : 12 + r.nextInt(9)) : 0;
                out.add(new CloneListMessage.Entry(status, dead, stage, pct, growth, health, r.nextInt(4) == 0, dim, dimName,
                        x, 40 + r.nextInt(50), z));
            }
        }
        return out;
    }

    /**
     * Полоска прогресса в правом нижнем углу (Антон 12.12: «все прогрессбары тестов пусть будут там»), как у /mrtest.
     * Снимки левой колонки HUD её не захватывают; незадолго до снимка всего экрана или правого края (за 3 шага) она прячется.
     */
    @SubscribeEvent
    public static void onOverlay(RenderGameOverlayEvent.Post event) {
        if (event.getType() != RenderGameOverlayEvent.ElementType.ALL || steps == null) {
            return;
        }
        for (int i = index; i < steps.size() && i <= index + 3; i++) { // прячем только незадолго до снимка
            if (steps.get(i).name.startsWith("shot ")) {
                if (steps.get(i).wholeScreen || steps.get(i).rightEdge) {
                    return;
                }
                break;
            }
        }
        Minecraft mc = Minecraft.getMinecraft();
        FontRenderer font = mc.fontRenderer;
        int n = steps.size();
        float pr = Math.min(1, (float) index / n);
        String head = "mrhud " + Math.min(index + 1, n) + "/" + n + "  " + (int) (pr * 100) + "%  "
                + (Minecraft.getSystemTime() - runStart) / 1000 + " s";
        String name = index < n ? steps.get(index).name : "";
        int w = Math.max(182, font.getStringWidth(head) + 2);
        int x = event.getResolution().getScaledWidth() - w - 8, y = event.getResolution().getScaledHeight() - 28 - 6;
        Gui.drawRect(x - 3, y - 2, x + w + 3, y + 28, 0x90000000);
        font.drawStringWithShadow(head, x + (w - font.getStringWidth(head)) / 2F, y, 0xFFFFFF);
        Gui.drawRect(x, y + 11, x + w, y + 16, 0xFF404040);
        Gui.drawRect(x, y + 11, x + Math.round(w * pr), y + 16, 0xFF8C3CDC);
        name = font.trimStringToWidth(name, w + 4);
        font.drawStringWithShadow(name, x + (w - font.getStringWidth(name)) / 2F, y + 18, 0xC0C0C0);
        GlStateManager.color(1, 1, 1, 1);
    }

    @SubscribeEvent
    public static void onRenderTick(TickEvent.RenderTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            HudPerf.frame();
            long t = System.nanoTime();
            calmFrames = lastFrameNs > 0 && t - lastFrameNs < 50_000_000L ? calmFrames + 1 : 0;
            lastFrameNs = t;
        } else if (tracked != null && steps != null) {
            TRACK.add((float) tracked.getAsDouble());
        }
    }

    @SubscribeEvent
    public static void onTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.START || steps == null) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.world == null || mc.player == null) {
            finish("world closed");
            return;
        }
        long now = Minecraft.getSystemTime();
        // несколько мгновенных шагов за тик, ожидания — по времени
        for (int guard = 0; guard < 20 && steps != null && index < steps.size(); guard++) {
            Step st = steps.get(index);
            if (!st.act.run(now - stepStart)) {
                return;
            }
            index++;
            stepStart = now;
            if (st.name.startsWith("shot ") || st.name.startsWith("wait ")) {
                return; // после снимка и паузы — следующий кадр
            }
        }
        if (steps != null && index >= steps.size()) {
            finish("done");
        }
    }

    private static void finish(String why) {
        if (steps == null) {
            return;
        }
        steps = null;
        Minecraft mc = Minecraft.getMinecraft();
        NeuroPanel.debugCounts = null;
        NeuroPanel.debugClones = null;
        NeuroScreen.debugMaxColumns = 0;
        NeuroScreen.debugBottom = 0;
        NeuroScreen.debugU = -1;
        NeuroScreen.testInfo = false;
        tracked = null;
        removeMachine(); // прогон остановили посреди сцены настоящей машины
        restoreAdvancements(); // и посреди проверки достижений — тоже
        MRAdvancements.debugMute = false;
        if (mc.currentScreen instanceof net.minecraft.client.gui.GuiIngameMenu) {
            mc.displayGuiScreen(null);
        }
        if (NeuroScreen.isOpen()) {
            mc.displayGuiScreen(null);
        }
        NeuroScreen.openAll();
        mc.gameSettings.guiScale = wasGui;
        MRConfig.CLIENT.unifiedHud = wasUnified;
        MRConfig.CLIENT.hudSide = wasSide;
        MRConfig.CLIENT.panelPosition = wasPanel;
        MRConfig.CLIENT.alertPosition = wasAlertPos;
        MRConfig.CLIENT.alertSeconds = wasAlertSeconds;
        MRConfig.CLIENT.hudPreset = wasPreset;
        MRConfig.CLIENT.hudScale = wasHudScale;
        CloneAlerts.clear();
        if (mc.player != null) {
            ItemStack[] armor = wasArmor;
            ItemStack main = wasMain, off = wasOff;
            server(p -> {
                EntityEquipmentSlot[] slots = armorSlots();
                for (int i = 0; i < 4; i++) {
                    p.setItemStackToSlot(slots[i], armor[i]);
                }
                p.setItemStackToSlot(EntityEquipmentSlot.MAINHAND, main);
                p.setItemStackToSlot(EntityEquipmentSlot.OFFHAND, off);
            });
        }
        log("perf total: " + HudPerf.total());
        log("finished: " + why + "; " + checks + " checks, " + failed + " failed, " + shotNo + " screenshots; equipment and settings restored");
        say("finished: " + why + "; " + checks + " checks, " + failed + " failed, " + shotNo + " screenshots");
    }
}
