package dlx.matterrebirth.client;

import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.init.MRContent;
import dlx.matterrebirth.item.ItemBloodSample;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.entity.EntityLiving;
import net.minecraft.entity.monster.IMob;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.storage.WorldInfo;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

import java.util.ArrayList;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Общая подготовка тестов мода (правило Антона 15.12: тест ничего не просит у игрока и не оставляет следа).
 * <ul>
 * <li>В измерении игрока есть машина — берётся ближайшая; нет — тест собирает её рядом с игроком тем же путём, что и
 * игрок (два конструкционных блока, {@link BlockReplicator#tryForm}).</li>
 * <li>У машины нет шаблона — ставится шаблон из крови игрока. Остальное (стадию, запас, бак) каждый тест задаёт своими
 * шагами.</li>
 * <li>Игрок переставляется на один и тот же ракурс (как камера раскадровки: спереди и сбоку от машины), взгляд держится
 * на машине каждый кадр — снимки разных прогонов совпадают по ракурсу.</li>
 * <li>На время теста — полдень, ход времени суток остановлен, погода ясная: свет в кадре и числа одинаковы от прогона к
 * прогону (Антон 15.12). В конце время, ход суток и погода возвращаются.</li>
 * <li>В конце (и при остановке или сбое) машина сбрасывается к базовому виду (Антон 15.12; тесты идут только в тестовом
 * плоском мире): камера пустая, рост не начат, отладочное снято, в баке и запасе — сколько было до теста. Собранная
 * тестом машина остаётся — следующий прогон возьмёт её. Игрок возвращается на место и к прежнему взгляду. Прогон
 * оборвался выходом из мира — сброс делается при закрытии мира, до его сохранения (worldClosing). Игра вылетела посреди
 * теста — что было до теста, записано в самом мире (правило мира SKY_RULE), и время суток, погода и правила возвращаются
 * при следующем входе в этот мир (worldOpened); машину сбросит следующая подготовка.</li>
 * </ul>
 * TODO(релиз): убрать вместе с тестами (PLAN «Убрать отладку»).
 */
public final class TestBench {
    /** Обычный ракурс: блоков перед машиной и вбок от её середины (азимут как у камеры раскадровки, ~34°). */
    public static final double VIEW_FWD = 2.5, VIEW_SIDE = 1.7;
    /** Куда смотрит взгляд: середина клона над полом машины, блоков. */
    private static final double AIM_UP = 1.2;
    private static final int IDLE = 0, PREPARING = 1, WAITING = 2, READY = 3, RESET = 4;
    private static final long SERVER_WAIT_MS = 10_000, CLIENT_WAIT_MS = 20_000;
    /**
     * Конец теста: после сброса машины взгляд ещё держится на ней RESET_TICKS тиков; за SHOT_LEFT тиков до конца
     * снимается камера машины (снимок bench_reset: после сброса в ней пусто, пыль и сетки клона не висят) — тест
     * проверяет свой сброс сам, а не глазами Антона.
     */
    private static final int RESET_TICKS = 50, SHOT_LEFT = 10;
    /** Враждебные мобы ближе стольких блоков от машины на время теста убираются (в кадре и между камерой и полем их быть не должно). */
    private static final int MOBS_AWAY = 48;
    /** Сервер → клиент: машина сброшена, сколько тиков ещё держать взгляд (−1 — сервер ещё не ответил). */
    private static volatile int resetTicks = -1;
    private static volatile Runnable goBack;

    private static boolean registered;
    private static volatile int state = IDLE;
    /** Сервер → клиент: подготовка не удалась, причина. */
    private static volatile String failure;
    private static volatile BlockPos pos;
    private static volatile int dim;
    private static volatile boolean placed;
    private static volatile String note = "";
    private static volatile double standX, standY, standZ;
    private static volatile int side = 1;

    // только поток сервера: что вернуть после теста
    private static BlockPos beforePos;
    private static int beforeDim, beforeUu;
    private static double beforeEu;
    private static String beforeWorld = "";
    private static long beforeTime;
    private static boolean beforeCycle, beforeRain, beforeThunder, beforeMobs;
    /** Время суток, погода и правила мира ещё не возвращены (возвращаются после снимка bench_reset — он снимается при полудне). */
    private static boolean skyPending;
    private static int beforeClean, beforeRainTime, beforeThunderTime;
    /** Полдень: солнце в зените, свет в кадре самый ровный. */
    private static final long NOON = 6000;

    // только поток игры
    private static Runnable onReady;
    private static Consumer<String> onFail;
    private static long since;
    private static double origX, origY, origZ;
    private static float origYaw, origPitch;
    private static boolean hold;
    private static double aimX, aimY;

    private TestBench() {
    }

    public static void register() {
        if (!registered) {
            registered = true;
            MinecraftForge.EVENT_BUS.register(TestBench.class);
        }
    }

    public static boolean busy() {
        return state != IDLE;
    }

    /** Тест уже кончился: машина сброшена, идёт пауза до снимка после сброса. */
    public static boolean resetting() {
        return state == RESET;
    }

    public static BlockPos pos() {
        return pos;
    }

    public static int dim() {
        return dim;
    }

    /** Место обычного ракурса (сюда тест ставит игрока в начале и возвращает после своих перестановок). */
    public static double standX() {
        return standX;
    }

    public static double standY() {
        return standY;
    }

    public static double standZ() {
        return standZ;
    }

    /** С какой стороны от машины стоит игрок после последней перестановки: 1 или −1. */
    public static int side() {
        return side;
    }

    /** Что подготовка сделала с машиной — для первой строки прогона в журнале. */
    public static String note() {
        return note;
    }

    /**
     * Начать подготовку (поток игры). ready вызывается в потоке игры, когда машина видна клиенту с шаблоном, развёрнута
     * и игрок стоит на обычном ракурсе; fail — с причиной, если подготовить не вышло (мир при этом уже возвращён).
     */
    public static void prepare(Runnable ready, Consumer<String> fail) {
        Minecraft mc = Minecraft.getMinecraft();
        MinecraftServer server = mc.getIntegratedServer();
        if (state != IDLE) {
            fail.accept("another test is running");
            return;
        }
        if (server == null || mc.player == null) {
            fail.accept("single player only");
            return;
        }
        origX = mc.player.posX;
        origY = mc.player.posY;
        origZ = mc.player.posZ;
        origYaw = mc.player.rotationYaw;
        origPitch = mc.player.rotationPitch;
        onReady = ready;
        onFail = fail;
        failure = null;
        note = "";
        hold = false;
        aimX = aimY = 0;
        since = System.currentTimeMillis();
        UUID id = mc.player.getUniqueID();
        state = PREPARING;
        server.addScheduledTask(() -> {
            try {
                serverPrepare(server, id);
            } catch (Throwable t) {
                failure = "error while preparing the machine: " + t;
            }
        });
    }

    private static void serverPrepare(MinecraftServer server, UUID id) {
        EntityPlayerMP p = server.getPlayerList().getPlayerByUUID(id);
        if (p == null) {
            failure = "the player is not on the server";
            return;
        }
        serverRestore(server, false); // остаток оборванного прогона: сбросить (тот же мир) или забыть (другой)
        skyFromRule(server); // остаток прогона, оборванного вылетом игры: «до теста» — то, что было до него, а не его полдень
        World w = p.world;
        TileReplicator te = nearest(w, p);
        boolean made = te == null;
        if (made) {
            te = build(w, p);
            if (te == null) {
                failure = "no clone replicator in this dimension, and no free place on the ground 3-6 blocks around the player to build one";
                return;
            }
        }
        beforeWorld = String.valueOf(server.getFolderName());
        beforePos = te.getPos();
        beforeDim = p.dimension;
        beforeUu = te.getTank().getFluidAmount();
        beforeEu = te.getSink().getEnergyStored();
        // время суток и погода: одни и те же на весь тест
        WorldInfo wi = w.getWorldInfo();
        beforeTime = w.getWorldTime();
        beforeCycle = w.getGameRules().getBoolean("doDaylightCycle");
        beforeRain = wi.isRaining();
        beforeThunder = wi.isThundering();
        beforeClean = wi.getCleanWeatherTime();
        beforeRainTime = wi.getRainTime();
        beforeThunderTime = wi.getThunderTime();
        w.getGameRules().setOrCreateGameRule("doDaylightCycle", "false");
        w.setWorldTime(beforeTime - Math.floorMod(beforeTime, 24000L) + NOON);
        wi.setCleanWeatherTime(1_000_000);
        wi.setRainTime(0);
        wi.setThunderTime(0);
        wi.setRaining(false);
        wi.setThundering(false);
        // мобы: слизни плоского мира заходили в кадр (прогон 34) — на время теста новых не появляется, тех, что у машины, нет
        beforeMobs = w.getGameRules().getBoolean("doMobSpawning");
        w.getGameRules().setOrCreateGameRule("doMobSpawning", "false");
        int mobs = 0;
        for (EntityLiving e : w.getEntitiesWithinAABB(EntityLiving.class, new AxisAlignedBB(te.getPos()).grow(MOBS_AWAY), e -> e instanceof IMob)) {
            e.setDead();
            mobs++;
        }
        skyPending = true;
        // то же — в сам мир: переживёт вылет игры (правила мира сохраняются вместе с миром)
        w.getGameRules().setOrCreateGameRule(SKY_RULE, beforeDim + ";" + beforeTime + ";" + beforeCycle + ";" + beforeMobs + ";" + beforeRain + ";" + beforeThunder
                + ";" + beforeClean + ";" + beforeRainTime + ";" + beforeThunderTime);
        String sky = String.format(Locale.ROOT, "; noon, the daylight cycle is stopped, clear weather for the test (before: time of day %d, cycle %s, %s); "
                        + "mob spawning is off for the test (before: %s), hostile mobs removed within %d blocks of the machine: %d",
                Math.floorMod(beforeTime, 24000L), beforeCycle ? "on" : "off", beforeThunder ? "thunder" : beforeRain ? "rain" : "clear", beforeMobs ? "on" : "off", MOBS_AWAY, mobs);
        String did = made ? "built by the test at " : "found at ";
        did += te.getPos().getX() + " " + te.getPos().getY() + " " + te.getPos().getZ();
        if (te.isDecaying() || te.isTrashing()) {
            // мёртвый или разбираемый клон: /mrtest lens ждёт машину без распада до таймаута шага (20 мин)
            te.debugReset(beforeUu, beforeEu);
            did += ", it was decaying: reset to the base state first";
        }
        double charged = te.debugFillReserve();
        if (charged >= 1) {
            did += String.format(Locale.ROOT, ", the reserve crystal is charged full (+%.0f EU)", charged);
        }
        if (te.getPattern().isEmpty()) {
            te.debugPattern(((ItemBloodSample) MRContent.bloodSample).create(p));
            did += ", it had no pattern: the pattern is set from the player's blood";
        }
        double[] st = stand(w, te.getPos(), VIEW_FWD, VIEW_SIDE, p.capabilities.isFlying);
        if (st == null) {
            st = stand(w, te.getPos(), VIEW_FWD, 0, p.capabilities.isFlying);
        }
        pos = te.getPos();
        dim = p.dimension;
        placed = st != null;
        if (st != null) {
            standX = st[0];
            standY = st[1];
            standZ = st[2];
            side = (int) st[3];
            float[] yp = lookAt(st[0], st[1] + p.getEyeHeight(), st[2], te.getPos());
            p.connection.setPlayerLocation(st[0], st[1], st[2], yp[0], yp[1]);
            did += String.format(Locale.ROOT, ", the player is moved to the usual view at %.1f %.1f %.1f (side %d)", st[0], st[1], st[2], side);
        } else {
            standX = p.posX;
            standY = p.posY;
            standZ = p.posZ;
            did += ", NO free place for the usual view in front of the machine: the player stays where he was";
        }
        note = did + sky;
        state = WAITING;
    }

    /** Ближайшая к игроку машина его измерения (нижняя, главная часть). Машина держит свой чанк загруженным. */
    private static TileReplicator nearest(World w, EntityPlayerMP p) {
        TileReplicator best = null;
        double bestD = Double.MAX_VALUE;
        for (TileEntity t : new ArrayList<>(w.loadedTileEntityList)) {
            if (!(t instanceof TileReplicator) || t.isInvalid()) {
                continue;
            }
            IBlockState s = w.getBlockState(t.getPos());
            if (s.getBlock() != MRContent.replicator || s.getValue(BlockReplicator.PART) != BlockReplicator.Part.LOWER) {
                continue;
            }
            double d = t.getPos().distanceSqToCenter(p.posX, p.posY, p.posZ);
            if (d < bestD) {
                bestD = d;
                best = (TileReplicator) t;
            }
        }
        return best;
    }

    /** Собрать машину в 3–6 блоках от игрока, на земле: два конструкционных блока и обычная сборка мода. */
    private static TileReplicator build(World w, EntityPlayerMP p) {
        BlockPos feet = new BlockPos(p.posX, p.posY + 0.01, p.posZ);
        for (int n = 0; n < 16 && w.isAirBlock(feet.down()); n++) {
            feet = feet.down(); // игрок в полёте: машина ставится на землю под ним
        }
        EnumFacing look = p.getHorizontalFacing();
        EnumFacing[] dirs = {look, look.rotateY(), look.rotateYCCW(), look.getOpposite()};
        BlockPos lower = null;
        for (int d = 3; d <= 6 && lower == null; d++) {
            for (EnumFacing f : dirs) {
                BlockPos q = feet.offset(f, d);
                if (!w.isAirBlock(q.down()) && w.isAirBlock(q) && w.isAirBlock(q.up()) && w.isAirBlock(q.up(2))) {
                    lower = q;
                    break;
                }
            }
        }
        if (lower == null) {
            return null;
        }
        IBlockState casing = MRContent.replicatorCasing.getDefaultState();
        w.setBlockState(lower, casing, 3);
        w.setBlockState(lower.up(), casing, 3);
        int limit = MRConfig.BALANCE.maxReplicatorsPerPlayer;
        MRConfig.BALANCE.maxReplicatorsPerPlayer = 0; // тест собирает и на лимите машин игрока
        try {
            BlockReplicator.tryForm(w, lower.up(), p);
        } finally {
            MRConfig.BALANCE.maxReplicatorsPerPlayer = limit;
        }
        TileEntity t = w.getTileEntity(lower);
        if (!(t instanceof TileReplicator)) {
            w.setBlockToAir(lower.up());
            w.setBlockToAir(lower);
            return null;
        }
        return (TileReplicator) t;
    }

    /**
     * Место для игрока: fwd блоков перед машиной и sd вбок (сторона — где свободно и есть на чём стоять).
     * Итог {x, y, z, сторона} или null — встать негде.
     */
    private static double[] stand(World w, BlockPos machine, double fwd, double sd, boolean flying) {
        IBlockState st = w.getBlockState(machine);
        if (st.getBlock() != MRContent.replicator) {
            return null;
        }
        EnumFacing f = st.getValue(BlockReplicator.FACING), r = f.rotateY();
        for (int sgn = 1; sgn >= -1; sgn -= 2) {
            double x = machine.getX() + 0.5 + f.getDirectionVec().getX() * fwd + r.getDirectionVec().getX() * sd * sgn;
            double z = machine.getZ() + 0.5 + f.getDirectionVec().getZ() * fwd + r.getDirectionVec().getZ() * sd * sgn;
            BlockPos feet = new BlockPos(x, machine.getY(), z);
            if (w.isAirBlock(feet) && w.isAirBlock(feet.up()) && (flying || !w.isAirBlock(feet.down()))) {
                return new double[]{x, machine.getY(), z, sgn};
            }
            if (sd == 0) {
                break;
            }
        }
        return null;
    }

    /** Углы взгляда из точки глаз на середину клона машины: {yaw, pitch} в градусах Minecraft. */
    private static float[] lookAt(double ex, double ey, double ez, BlockPos machine) {
        double dx = machine.getX() + 0.5 - ex, dz = machine.getZ() + 0.5 - ez, dy = machine.getY() + AIM_UP - ey;
        double yaw = Math.toDegrees(Math.atan2(-dx, dz));
        double pitch = Math.toDegrees(-Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
        return new float[]{(float) yaw, (float) Math.max(-89, Math.min(89, pitch))};
    }

    @SubscribeEvent
    public static void onTick(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.END && state == RESET) {
            resetTick();
            return;
        }
        if (event.phase != TickEvent.Phase.END || state != PREPARING && state != WAITING) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        long now = System.currentTimeMillis();
        String f = failure;
        if (f == null && (mc.world == null || mc.player == null)) {
            f = "world closed";
        }
        if (f == null && state == PREPARING && now - since > SERVER_WAIT_MS) {
            f = "the server did not prepare the machine in " + SERVER_WAIT_MS / 1000 + " s";
        }
        if (f == null && state == WAITING) {
            TileEntity t = mc.world.getTileEntity(pos);
            TileReplicator te = t instanceof TileReplicator ? (TileReplicator) t : null;
            double dx = mc.player.posX - standX, dy = mc.player.posY - standY, dz = mc.player.posZ - standZ;
            boolean there = !placed || dx * dx + dy * dy + dz * dz < 1;
            // дождь сервер гасит постепенно (сила −0,01 за тик, до 5 с), время клиент узнаёт раз в секунду: тест
            // начинается, когда у клиента уже ясно и полдень — иначе первые шаги снимали бы дождь и другой свет
            boolean sky = mc.world.getRainStrength(1) < 0.01F && mc.world.getThunderStrength(1) < 0.01F
                    && Math.abs(Math.floorMod(mc.world.getWorldTime(), 24000L) - NOON) < 100;
            if (te != null && there && sky && !te.getPattern().isEmpty() && te.getDeployTime(0) < 0) {
                state = READY;
                hold = true;
                RenderDebug.always(te, "mrtest bench: the machine is " + note + "; the view is held on the machine until the end of the test");
                Runnable r = onReady;
                onReady = null;
                onFail = null;
                r.run();
                return;
            }
            if (now - since > CLIENT_WAIT_MS) {
                f = "the machine is not ready on the client in " + CLIENT_WAIT_MS / 1000 + " s: " + (te == null ? "no machine at " + pos
                        : (there ? "" : "the player is not at the usual view, ") + (sky ? "" : "not clear noon yet, ") + (te.getPattern().isEmpty() ? "no pattern, " : "")
                        + "unfolding time " + te.getDeployTime(0));
            }
        }
        if (f != null) {
            Consumer<String> c = onFail;
            restore();
            if (c != null) {
                c.accept(f);
            }
        }
    }

    /** Конец теста, поток игры: машина сброшена — подождать, снять её камеру, вернуть игрока на место. */
    private static void resetTick() {
        Minecraft mc = Minecraft.getMinecraft();
        int n = resetTicks;
        if (mc.world == null || mc.player == null || n < 0 && System.currentTimeMillis() - since > SERVER_WAIT_MS) {
            endReset(); // мир закрыт или сервер не ответил: взгляд отпустить, снимка не будет
            return;
        }
        if (n < 0) {
            return; // сервер ещё не сбросил машину
        }
        if (n == SHOT_LEFT) {
            TestRun.benchShot("bench_reset");
        }
        if (n == 0) {
            endReset();
            return;
        }
        resetTicks = n - 1;
    }

    private static void endReset() {
        state = IDLE;
        hold = false;
        resetTicks = -1;
        Runnable r = goBack;
        goBack = null;
        if (r != null) {
            r.run();
        }
    }

    /** Взгляд держится на машине каждый кадр: мышь и пакеты сервера о перестановке его не сбивают. */
    @SubscribeEvent
    public static void onFrame(TickEvent.RenderTickEvent event) {
        if (event.phase == TickEvent.Phase.START && hold && (state == READY || state == RESET)) {
            aimNow();
        }
    }

    /**
     * Куда держать взгляд: середина клона уходит от центра кадра вправо на x и вниз на y (доли половины кадра).
     * 0, 0 — машина по центру.
     */
    /**
     * Время суток на время шага теста (тест «destr»: ночь, как фон раскадровки): ставит сервер, тик дня стоит.
     * В конце теста время и так возвращается к тому, что было до него.
     */
    public static void timeOfDay(long t) {
        net.minecraft.server.MinecraftServer server = Minecraft.getMinecraft().getIntegratedServer();
        if (server == null) {
            return;
        }
        server.addScheduledTask(() -> {
            for (net.minecraft.world.WorldServer w : server.worlds) {
                long now = w.getWorldTime();
                w.setWorldTime(now - Math.floorMod(now, 24000L) + t);
            }
        });
    }

    public static long noon() {
        return NOON;
    }

    public static void aim(double x, double y) {
        aimX = x;
        aimY = y;
        if (hold && state == READY) {
            aimNow();
        }
    }

    private static void aimNow() {
        Minecraft mc = Minecraft.getMinecraft();
        EntityPlayerSP p = mc.player;
        BlockPos m = pos;
        if (p == null || m == null) {
            return;
        }
        float[] yp = lookAt(p.posX, p.posY + p.getEyeHeight(), p.posZ, m);
        double t = Math.tan(Math.toRadians(mc.gameSettings.fovSetting) / 2);
        double yaw = yp[0] - Math.toDegrees(Math.atan(aimX * t * mc.displayWidth / Math.max(1, mc.displayHeight)));
        double pitch = yp[1] - Math.toDegrees(Math.atan(aimY * t));
        p.rotationYaw = p.prevRotationYaw = (float) (away ? yaw + 180 : yaw);
        p.rotationPitch = p.prevRotationPitch = (float) Math.max(-89, Math.min(89, away ? 0 : pitch));
    }

    /** /mrtest load, окно «камера отвёрнута от машин»: взгляд держится в сторону, противоположную машине. */
    private static boolean away;

    public static void away(boolean on) {
        away = on;
        if (hold && state == READY) {
            aimNow();
        }
    }

    /**
     * Переставить игрока к машине: fwd блоков перед ней и sd вбок (сторона — где свободно). Взгляд сразу на машину.
     * false — встать негде.
     */
    public static boolean view(double fwd, double sd) {
        Minecraft mc = Minecraft.getMinecraft();
        BlockPos m = pos;
        if (state != READY || mc.world == null || mc.player == null || m == null) {
            return false;
        }
        double[] st = stand(mc.world, m, fwd, sd, mc.player.capabilities.isFlying);
        if (st == null) {
            return false;
        }
        side = (int) st[3];
        teleport(st[0], st[1], st[2]);
        return true;
    }

    /** Вернуть игрока на обычный ракурс. */
    public static void viewHome() {
        if (state == READY) {
            teleport(standX, standY, standZ);
        }
    }

    /**
     * Переставить игрока (на сервере). Углы взгляда в пакете сервера — сразу на машину из НОВОЙ точки: в прогоне 32
     * пакет нёс прежние углы, приходил после возврата взгляда и разворачивал камеру от машины до конца теста.
     */
    public static void teleport(double x, double y, double z) {
        Minecraft mc = Minecraft.getMinecraft();
        MinecraftServer server = mc.getIntegratedServer();
        BlockPos m = pos;
        if (server == null || mc.player == null || m == null) {
            return;
        }
        UUID id = mc.player.getUniqueID();
        float[] yp = lookAt(x, y + mc.player.getEyeHeight(), z, m);
        server.addScheduledTask(() -> {
            EntityPlayerMP p = server.getPlayerList().getPlayerByUUID(id);
            if (p != null) {
                p.connection.setPlayerLocation(x, y, z, yp[0], yp[1]);
            }
        });
    }

    /**
     * Конец теста (поток игры): взгляд отпущен; на сервере машина сбрасывается к базовому виду, время суток и погода
     * возвращаются, игрок — на место и к прежнему взгляду. Сервера уже нет (вышли из мира) — сброс сделает следующая
     * подготовка в том же мире.
     */
    public static void restore() {
        if (state == IDLE) {
            return;
        }
        if (state == RESET) { // /mrtest stop, пока ждём снимок после сброса: машина уже сброшена — только вернуть игрока
            endReset();
            return;
        }
        boolean back = state == WAITING || state == READY;
        boolean look = state == READY; // тест шёл: после сброса снять камеру машины, потом вернуть игрока
        state = IDLE;
        hold = false;
        resetTicks = -1;
        goBack = null;
        onReady = null;
        onFail = null;
        Minecraft mc = Minecraft.getMinecraft();
        MinecraftServer server = mc.getIntegratedServer();
        if (server == null) {
            RenderDebug.always(null, "mrtest bench: no server at the end of the test - the machine, time and weather will be reset when the next test starts in this world");
            return;
        }
        UUID id = mc.player == null ? null : mc.player.getUniqueID();
        double x = origX, y = origY, z = origZ;
        float yaw = origYaw, pitch = origPitch;
        Runnable home = () -> { // поток сервера
            serverSky(server);
            EntityPlayerMP p = id == null ? null : server.getPlayerList().getPlayerByUUID(id);
            if (back && p != null) {
                p.connection.setPlayerLocation(x, y, z, yaw, pitch);
            }
        };
        if (look && mc.player != null) {
            aimX = aimY = 0;
            since = System.currentTimeMillis();
            state = RESET; // новый тест не начнётся, пока снимок после сброса не сделан
            hold = true;
        }
        server.addScheduledTask(() -> {
            boolean later = look && state == RESET; // снимок после сброса — ещё при полудне и ясной погоде теста
            try {
                serverRestore(server, later);
            } catch (Throwable t) {
                RenderDebug.always(null, "mrtest bench: the machine was NOT reset: " + t);
            }
            if (later) {
                goBack = () -> server.addScheduledTask(home);
                resetTicks = RESET_TICKS;
            } else {
                home.run();
            }
        });
    }

    /** skyLater — время суток, погоду и правила мира вернёт serverSky позже (после снимка bench_reset). */
    private static void serverRestore(MinecraftServer server, boolean skyLater) {
        BlockPos at = beforePos;
        if (at == null) {
            if (!skyLater) {
                serverSky(server);
            }
            return;
        }
        beforePos = null;
        if (!beforeWorld.equals(String.valueOf(server.getFolderName()))) {
            skyPending = false;
            RenderDebug.always(null, "mrtest bench: the test machine was in another world - nothing is touched here");
            return;
        }
        World w = server.getWorld(beforeDim);
        if (w == null) {
            skyPending = false;
            return;
        }
        if (!skyLater) {
            serverSky(server);
        }
        TileEntity t = w.getTileEntity(at);
        if (!(t instanceof TileReplicator)) {
            RenderDebug.always(null, "mrtest bench: the machine at " + at + " is gone, nothing to reset");
            return;
        }
        TileReplicator te = (TileReplicator) t;
        te.debugReset(beforeUu, beforeEu);
        boolean crystal = te.debugFillReserve() >= 0;
        RenderDebug.always(null, String.format(Locale.ROOT, "mrtest bench: the machine at %d %d %d is reset to the base state (empty chamber, growth not started, "
                + "tank %d mB and storage %.0f EU as before the test, %s)", at.getX(), at.getY(), at.getZ(), beforeUu, beforeEu,
                crystal ? "the reserve crystal full" : "no reserve crystal in the machine"));
    }

    /** Время суток, правило смены дня и ночи, погода и появление мобов — как до теста (поток сервера, один раз). */
    private static void serverSky(MinecraftServer server) {
        if (!skyPending) {
            return;
        }
        skyPending = false;
        if (!beforeWorld.equals(String.valueOf(server.getFolderName()))) {
            return;
        }
        World w = server.getWorld(beforeDim);
        if (w == null) {
            return;
        }
        WorldInfo wi = w.getWorldInfo();
        w.getGameRules().setOrCreateGameRule("doDaylightCycle", beforeCycle ? "true" : "false");
        w.getGameRules().setOrCreateGameRule("doMobSpawning", beforeMobs ? "true" : "false");
        w.setWorldTime(beforeTime);
        wi.setCleanWeatherTime(beforeClean);
        wi.setRainTime(beforeRainTime);
        wi.setThunderTime(beforeThunderTime);
        wi.setRaining(beforeRain);
        wi.setThundering(beforeThunder);
        w.getGameRules().setOrCreateGameRule(SKY_RULE, "");
        RenderDebug.always(null, "mrtest bench: time of day, daylight cycle, weather and mob spawning are back as before the test");
    }

    /**
     * Запись «до теста» в самом мире: правило мира с числами через «;» (измерение, время, смена дня, мобы, дождь, гроза и три
     * счётчика погоды). Пустое — следа теста в мире нет. Удалить правило мира нельзя, поэтому после возврата оно пустое.
     */
    private static final String SKY_RULE = "mrtestSkyBefore";

    /** В мире осталась запись «до теста» (прошлый прогон оборвался вылетом игры): вернуть по ней. Поток сервера. */
    private static void skyFromRule(MinecraftServer server) {
        World w0 = server.getWorld(0);
        if (w0 == null || !w0.getGameRules().hasRule(SKY_RULE)) {
            return;
        }
        String v = w0.getGameRules().getString(SKY_RULE);
        if (v.isEmpty()) {
            return;
        }
        w0.getGameRules().setOrCreateGameRule(SKY_RULE, "");
        try {
            String[] a = v.split(";");
            World w = server.getWorld(Integer.parseInt(a[0]));
            if (w == null) {
                w = w0;
            }
            WorldInfo wi = w.getWorldInfo();
            w.getGameRules().setOrCreateGameRule("doDaylightCycle", a[2]);
            w.getGameRules().setOrCreateGameRule("doMobSpawning", a[3]);
            w.setWorldTime(Long.parseLong(a[1]));
            wi.setCleanWeatherTime(Integer.parseInt(a[6]));
            wi.setRainTime(Integer.parseInt(a[7]));
            wi.setThunderTime(Integer.parseInt(a[8]));
            wi.setRaining(Boolean.parseBoolean(a[4]));
            wi.setThundering(Boolean.parseBoolean(a[5]));
            RenderDebug.always(null, "mrtest bench: the previous test in this world was cut short - time of day, daylight cycle, weather and mob spawning are back as before it ("
                    + v + ")");
        } catch (RuntimeException e) {
            RenderDebug.always(null, "mrtest bench: the record of the world before the test is unreadable (" + v + "): " + e);
        }
    }

    /**
     * Мир одиночной игры запущен (поток сервера): след оборванного теста убирается сразу, без нового теста — и тот, что
     * помнит этот запуск игры (сброс при закрытии мира не прошёл), и тот, что записан в самом мире (игра вылетела).
     */
    public static void worldOpened() {
        MinecraftServer server = net.minecraftforge.fml.common.FMLCommonHandler.instance().getMinecraftServerInstance();
        if (server == null) {
            return;
        }
        try {
            serverRestore(server, false); // другой мир — забыть (его запись осталась в нём самом)
            skyFromRule(server);
        } catch (Throwable t) {
            RenderDebug.always(null, "mrtest bench: the leftovers of a test cut short were NOT put back when the world opened: " + t);
        }
    }

    /**
     * Мир одиночной игры закрывается, ещё не сохранён (поток сервера): тест, который шёл или ждал снимка после сброса,
     * сбрасывает машину и возвращает время суток, погоду и правила — в сохранённом мире следа теста нет (прогон 35: выход
     * из мира за 2,5 с ожидания оставил в мире полдень без смены дня и без мобов).
     */
    public static void worldClosing() {
        MinecraftServer server = net.minecraftforge.fml.common.FMLCommonHandler.instance().getMinecraftServerInstance();
        if (server == null || beforePos == null && !skyPending) {
            return;
        }
        try {
            serverRestore(server, false);
            RenderDebug.always(null, "mrtest bench: the world is closing during a test - the machine, time of day, weather and world rules are put back before it is saved");
        } catch (Throwable t) {
            RenderDebug.always(null, "mrtest bench: the world is closing during a test, and it was NOT put back: " + t);
        }
    }
}
