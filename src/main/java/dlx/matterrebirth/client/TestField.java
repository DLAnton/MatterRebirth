package dlx.matterrebirth.client;

import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.init.MRContent;
import dlx.matterrebirth.item.ItemBloodSample;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.World;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.IntFunction;

/**
 * TODO(релиз): отладка /mrtest load (5н-Т, Антон 16.12: «глобальный автоматизированный тест с десятками одновременно
 * работающих машин»). Поле машин теста: строится за машиной теста (она — середина первого ряда), каждая машина
 * получает шаблон из крови игрока; команды теста идут всем сразу; в конце поле убирается. Машины, оставшиеся от
 * оборванного прогона на тех же местах, подбираются в поле и убираются вместе с ним.
 */
@SideOnly(Side.CLIENT)
final class TestField {

    private TestField() {
    }

    /** Нижние блоки машин поля (без машины теста). Пишет поток сервера, читает поток игры. */
    private static volatile BlockPos[] built = new BlockPos[0];
    private static volatile int dim;
    private static volatile String note = "";
    private static volatile boolean done = true;

    static int count() {
        return built.length;
    }

    /**
     * Машины под землёй (окно «закрыто блоками» теста нагрузки): под местами поля, на три блока ниже — над ними остаётся
     * слой грунта, на котором стоит поле. Пишет поток сервера. buriedOld — что стояло на месте нижней и верхней части.
     */
    private static volatile BlockPos[] buried = new BlockPos[0];
    private static volatile IBlockState[] buriedOld = new IBlockState[0];

    static int buried() {
        return buried.length;
    }

    /** Закопать машины под полем: cols × rows мест с шагом step, как у поля (вместе с местом под машиной теста). */
    static void bury(int cols, int rows, int step) {
        Minecraft mc = Minecraft.getMinecraft();
        MinecraftServer server = mc.getIntegratedServer();
        BlockPos main = TestBench.pos();
        done = false;
        if (server == null || mc.player == null || main == null) {
            note = "no machines were buried: no integrated server or no test machine";
            done = true;
            return;
        }
        UUID id = mc.player.getUniqueID();
        int d = TestBench.dim();
        server.addScheduledTask(() -> {
            try {
                serverBury(server, id, d, main, cols, rows, step);
            } catch (Throwable t) {
                note = "no machines were buried: " + t;
            }
            done = true;
        });
    }

    private static void serverBury(MinecraftServer server, UUID id, int d, BlockPos main, int cols, int rows, int step) {
        EntityPlayerMP p = server.getPlayerList().getPlayerByUUID(id);
        World w = server.getWorld(d);
        IBlockState st = w.getBlockState(main);
        if (p == null || st.getBlock() != MRContent.replicator) {
            note = "no machines were buried: the player or the test machine is gone";
            return;
        }
        EnumFacing f = st.getValue(BlockReplicator.FACING), r = f.rotateY();
        ItemStack sample = ((ItemBloodSample) MRContent.bloodSample).create(p);
        IBlockState casing = MRContent.replicatorCasing.getDefaultState();
        List<BlockPos> list = new ArrayList<>();
        List<IBlockState> old = new ArrayList<>();
        int skipped = 0, adopted = 0;
        int limit = MRConfig.BALANCE.maxReplicatorsPerPlayer;
        MRConfig.BALANCE.maxReplicatorsPerPlayer = 0;
        try {
            for (int j = 0; j < rows; j++) {
                for (int c = -(cols / 2); c <= cols / 2; c++) {
                    BlockPos lower = main.offset(r, c * step).offset(f, -j * step).down(3);
                    IBlockState a = w.getBlockState(lower), b = w.getBlockState(lower.up());
                    if (a.getBlock() == MRContent.replicator && a.getValue(BlockReplicator.PART) == BlockReplicator.Part.LOWER
                            && w.getTileEntity(lower) instanceof TileReplicator) {
                        adopted++; // осталась от оборванного прогона: что стояло до неё, неизвестно — вернётся земля
                        a = b = net.minecraft.init.Blocks.DIRT.getDefaultState();
                    } else {
                        // со всех сторон должен быть сплошной грунт: сама пара блоков, слой над ней и опора под ней
                        boolean solid = lower.getY() >= 1 && a.isOpaqueCube() && b.isOpaqueCube() && w.getBlockState(lower.up(2)).isOpaqueCube()
                                && w.getBlockState(lower.down()).isOpaqueCube() && w.getTileEntity(lower) == null && w.getTileEntity(lower.up()) == null;
                        for (EnumFacing side : EnumFacing.HORIZONTALS) {
                            solid = solid && w.getBlockState(lower.offset(side)).isOpaqueCube() && w.getBlockState(lower.up().offset(side)).isOpaqueCube();
                        }
                        if (!solid) {
                            skipped++;
                            continue;
                        }
                        w.setBlockState(lower, casing, 3);
                        w.setBlockState(lower.up(), casing, 3);
                        BlockReplicator.tryForm(w, lower.up(), p);
                    }
                    TileEntity t = w.getTileEntity(lower);
                    if (!(t instanceof TileReplicator)) {
                        w.setBlockState(lower.up(), b, 3);
                        w.setBlockState(lower, a, 3);
                        skipped++;
                        continue;
                    }
                    TileReplicator te = (TileReplicator) t;
                    if (te.isDecaying() || te.isTrashing()) {
                        te.debugReset(0, 0);
                    }
                    te.debugPattern(sample);
                    list.add(lower);
                    old.add(a);
                    old.add(b);
                }
            }
        } finally {
            MRConfig.BALANCE.maxReplicatorsPerPlayer = limit;
        }
        dim = d;
        buriedOld = old.toArray(new IBlockState[0]);
        buried = list.toArray(new BlockPos[0]);
        note = list.size() + " machines buried three blocks under the field (closed by blocks on every side), places skipped " + skipped
                + ", machines left by a broken run " + adopted;
    }

    /** Убрать закопанные машины и вернуть грунт на место. */
    static void unbury() {
        MinecraftServer server = Minecraft.getMinecraft().getIntegratedServer();
        BlockPos[] list = buried;
        IBlockState[] old = buriedOld;
        int d = dim;
        buried = new BlockPos[0];
        buriedOld = new IBlockState[0];
        if (server == null || list.length == 0) {
            done = true;
            return;
        }
        done = false;
        server.addScheduledTask(() -> {
            try {
                World w = server.getWorld(d);
                int gone = 0;
                for (int i = 0; i < list.length; i++) {
                    TileEntity t = w.getTileEntity(list[i]);
                    if (t instanceof TileReplicator) {
                        ((TileReplicator) t).debugReset(0, 0);
                        gone++;
                    }
                    w.setBlockState(list[i].up(), old[i * 2 + 1], 3);
                    w.setBlockState(list[i], old[i * 2], 3);
                    for (EntityItem e : w.getEntitiesWithinAABB(EntityItem.class, new AxisAlignedBB(list[i]).grow(2, 4, 2), it -> it.ticksExisted < 40)) {
                        e.setDead();
                    }
                }
                note = "buried machines removed: " + gone + ", the ground is back";
            } catch (Throwable t) {
                note = "the buried machines were NOT removed cleanly: " + t;
            }
            done = true;
        });
    }

    /** Постройка или уборка, начатая последней, закончена. */
    static boolean ready() {
        return done;
    }

    static String note() {
        return note;
    }

    /** Поле cols × rows (cols нечётное) с шагом step блоков: ряды уходят за машину теста, столбцы — в обе стороны. */
    static void build(int cols, int rows, int step) {
        Minecraft mc = Minecraft.getMinecraft();
        MinecraftServer server = mc.getIntegratedServer();
        BlockPos main = TestBench.pos();
        done = false;
        if (server == null || mc.player == null || main == null) {
            note = "the field was not built: no integrated server or no test machine";
            done = true;
            return;
        }
        UUID id = mc.player.getUniqueID();
        int d = TestBench.dim();
        server.addScheduledTask(() -> {
            try {
                serverBuild(server, id, d, main, cols, rows, step);
            } catch (Throwable t) {
                note = "the field was not built: " + t;
            }
            done = true;
        });
    }

    private static void serverBuild(MinecraftServer server, UUID id, int d, BlockPos main, int cols, int rows, int step) {
        EntityPlayerMP p = server.getPlayerList().getPlayerByUUID(id);
        World w = server.getWorld(d);
        IBlockState st = w.getBlockState(main);
        if (p == null || st.getBlock() != MRContent.replicator) {
            note = "the field was not built: the player or the test machine is gone";
            return;
        }
        EnumFacing f = st.getValue(BlockReplicator.FACING), r = f.rotateY();
        ItemStack sample = ((ItemBloodSample) MRContent.bloodSample).create(p);
        IBlockState casing = MRContent.replicatorCasing.getDefaultState();
        List<BlockPos> list = new ArrayList<>();
        int skipped = 0, adopted = 0;
        int limit = MRConfig.BALANCE.maxReplicatorsPerPlayer;
        MRConfig.BALANCE.maxReplicatorsPerPlayer = 0; // тест собирает и на лимите машин игрока
        try {
            for (int j = 0; j < rows; j++) {
                for (int c = -(cols / 2); c <= cols / 2; c++) {
                    if (j == 0 && c == 0) {
                        continue; // здесь стоит машина теста
                    }
                    BlockPos lower = main.offset(r, c * step).offset(f, -j * step);
                    IBlockState here = w.getBlockState(lower);
                    if (here.getBlock() == MRContent.replicator && here.getValue(BlockReplicator.PART) == BlockReplicator.Part.LOWER
                            && w.getTileEntity(lower) instanceof TileReplicator) {
                        adopted++; // осталась от оборванного прогона
                    } else {
                        if (w.isAirBlock(lower.down()) || !w.isAirBlock(lower) || !w.isAirBlock(lower.up())) {
                            skipped++;
                            continue;
                        }
                        w.setBlockState(lower, casing, 3);
                        w.setBlockState(lower.up(), casing, 3);
                        BlockReplicator.tryForm(w, lower.up(), p);
                    }
                    TileEntity t = w.getTileEntity(lower);
                    if (!(t instanceof TileReplicator)) {
                        w.setBlockToAir(lower.up());
                        w.setBlockToAir(lower);
                        skipped++;
                        continue;
                    }
                    TileReplicator te = (TileReplicator) t;
                    if (te.isDecaying() || te.isTrashing()) {
                        te.debugReset(0, 0);
                    }
                    te.debugPattern(sample);
                    list.add(lower);
                }
            }
        } finally {
            MRConfig.BALANCE.maxReplicatorsPerPlayer = limit;
        }
        dim = d;
        built = list.toArray(new BlockPos[0]);
        note = "field of " + list.size() + " machines behind the test machine (" + cols + " x " + rows + " places every " + step + " blocks, the test machine is the middle of the first row)"
                + ", places skipped " + skipped + ", machines left by a broken run and taken into the field " + adopted;
    }

    /** Команда теста (TileReplicator.debugTest) машинам поля: what.apply(номер машины); null — эту пропустить. */
    static void each(IntFunction<String> what) {
        MinecraftServer server = Minecraft.getMinecraft().getIntegratedServer();
        BlockPos[] top = built, under = buried;
        // закопанные машины (если есть) получают команды вместе с полем, их номера идут следом
        BlockPos[] list = under.length == 0 ? top : java.util.Arrays.copyOf(top, top.length + under.length);
        if (under.length > 0) {
            System.arraycopy(under, 0, list, top.length, under.length);
        }
        int d = dim;
        if (server == null || list.length == 0) {
            return;
        }
        server.addScheduledTask(() -> {
            World w = server.getWorld(d);
            for (int i = 0; i < list.length; i++) {
                String s = what.apply(i);
                TileEntity t = s == null ? null : w.getTileEntity(list[i]);
                if (t instanceof TileReplicator) {
                    ((TileReplicator) t).debugTest(s);
                }
            }
        });
    }

    /** Сколько машин поля у клиента сейчас разбирается или распадается. */
    static int decaying() {
        World w = Minecraft.getMinecraft().world;
        int n = 0;
        if (w != null) {
            for (BlockPos q : built) {
                TileEntity t = w.getTileEntity(q);
                if (t instanceof TileReplicator && ((TileReplicator) t).isDecaying()) {
                    n++;
                }
            }
        }
        return n;
    }

    /** Сколько машин поля есть у клиента (блочная сущность на месте). */
    static int seen() {
        World w = Minecraft.getMinecraft().world;
        int n = 0;
        if (w != null) {
            for (BlockPos q : built) {
                if (w.getTileEntity(q) instanceof TileReplicator) {
                    n++;
                }
            }
        }
        return n;
    }

    /** Убрать поле: машины к базовому виду и блоки долой; выпавшие при этом предметы — тоже. */
    static void remove() {
        MinecraftServer server = Minecraft.getMinecraft().getIntegratedServer();
        BlockPos[] list = built;
        int d = dim;
        built = new BlockPos[0];
        if (server == null || list.length == 0) {
            done = true;
            return;
        }
        done = false;
        server.addScheduledTask(() -> {
            try {
                World w = server.getWorld(d);
                AxisAlignedBB box = null;
                int gone = 0;
                for (BlockPos lower : list) {
                    TileEntity t = w.getTileEntity(lower);
                    if (!(t instanceof TileReplicator)) {
                        continue;
                    }
                    ((TileReplicator) t).debugReset(0, 0);
                    w.setBlockToAir(lower); // верхняя часть при этом снова становится блоком корпуса
                    w.setBlockToAir(lower.up());
                    AxisAlignedBB b = new AxisAlignedBB(lower).grow(2, 3, 2);
                    box = box == null ? b : box.union(b);
                    gone++;
                }
                int items = 0;
                if (box != null) {
                    for (EntityItem e : w.getEntitiesWithinAABB(EntityItem.class, box, e -> e.ticksExisted < 40)) {
                        e.setDead();
                        items++;
                    }
                }
                note = "field removed: " + gone + " machines, dropped items removed " + items;
            } catch (Throwable t) {
                note = "the field was NOT removed cleanly: " + t;
            }
            done = true;
        });
    }

    /** Среднее время тика сервера за последние 100 тиков, мс. */
    static double serverTickMs() {
        MinecraftServer server = Minecraft.getMinecraft().getIntegratedServer();
        return server == null ? 0 : MathHelper.average(server.tickTimeArray) * 1.0E-6D;
    }
}
