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
     * Машины в закрытой комнате (окно «закрыто блоками» теста нагрузки; для отрисовки то же, что подземная база): за
     * полем тест сам строит глухую коробку из камня и ставит в неё машины в шаге 2 блока. Глубина грунта мира не важна
     * (прогон 68: в плоском мире из двух слоёв закопать машины было некуда). Пишет поток сервера.
     * buriedAt, buriedOld — каждый изменённый блок и что стояло на его месте (возвращается в обратном порядке).
     */
    private static volatile BlockPos[] buried = new BlockPos[0];
    private static volatile BlockPos[] buriedAt = new BlockPos[0];
    private static volatile IBlockState[] buriedOld = new IBlockState[0];

    /** Участки чанков с машинами комнаты собрать заново (клиент; только из тика, не из отрисовки). */
    static void remeshRoom() {
        World w = Minecraft.getMinecraft().world;
        for (BlockPos q : buried) {
            if (w != null) {
                w.markBlockRangeForRenderUpdate(q, q.up());
            }
        }
    }

    static int buried() {
        return buried.length;
    }

    /** Комната стоит (в мире есть изменённые тестом блоки), даже если ни одна машина в ней не собралась. */
    static boolean room() {
        return buriedAt.length > 0;
    }

    /** Комната с машинами за полем: cols × rows машин; поле — cols × rows мест с шагом step (комната начинается за ним). */
    static void bury(int cols, int rows, int step) {
        bury(cols, rows, step, true, true);
    }

    /** То же; stone, machines — /mrtest sky: одна каменная коробка без машин или машины на тех же местах без коробки. */
    static void bury(int cols, int rows, int step, boolean stone, boolean machines) {
        Minecraft mc = Minecraft.getMinecraft();
        MinecraftServer server = mc.getIntegratedServer();
        BlockPos main = TestBench.pos();
        done = false;
        if (server == null || mc.player == null || main == null) {
            note = "no closed room was built: no integrated server or no test machine";
            done = true;
            return;
        }
        UUID id = mc.player.getUniqueID();
        int d = TestBench.dim();
        server.addScheduledTask(() -> {
            try {
                serverBury(server, id, d, main, cols, rows, step, stone, machines);
            } catch (Throwable t) {
                note = "no closed room was built: " + t;
            }
            done = true;
        });
    }

    private static void serverBury(MinecraftServer server, UUID id, int d, BlockPos main, int cols, int rows, int step,
                                   boolean withStone, boolean withMachines) {
        EntityPlayerMP p = server.getPlayerList().getPlayerByUUID(id);
        World w = server.getWorld(d);
        IBlockState st = w.getBlockState(main);
        if (p == null || st.getBlock() != MRContent.replicator) {
            note = "no closed room was built: the player or the test machine is gone";
            return;
        }
        EnumFacing f = st.getValue(BlockReplicator.FACING), r = f.rotateY();
        ItemStack sample = ((ItemBloodSample) MRContent.bloodSample).create(p);
        IBlockState casing = MRContent.replicatorCasing.getDefaultState();
        IBlockState stone = net.minecraft.init.Blocks.STONE.getDefaultState(), air = net.minecraft.init.Blocks.AIR.getDefaultState();
        // нутро комнаты: поперёк −half·2..half·2, вглубь start..start + (rows − 1)·2 за машиной теста, высота 2 блока;
        // вокруг — стены, сверху крыша, снизу пол (грунт мира; где он не сплошной — камень). Между полем и стеной 3 блока
        int half = cols / 2, side = half * 2 + 1, start = (rows - 1) * step + 5, deep = (rows - 1) * 2;
        List<BlockPos> places = new ArrayList<>();
        for (int j = 0; j < rows; j++) {
            for (int c = -half; c <= half; c++) {
                places.add(main.offset(r, c * 2).offset(f, -(start + j * 2)));
            }
        }
        int left = 0;
        for (BlockPos lower : places) {
            IBlockState a = w.getBlockState(lower);
            if (a.getBlock() == MRContent.replicator && a.getValue(BlockReplicator.PART) == BlockReplicator.Part.LOWER && w.getTileEntity(lower) instanceof TileReplicator) {
                left++;
            }
        }
        // осталась от оборванного прогона (в ней стоят машины): её камень и машины — тоже тестовые, после окна уберутся
        boolean adopt = left > 0;
        List<BlockPos> at = new ArrayList<>();
        List<IBlockState> old = new ArrayList<>();
        // сначала проверка всего места (чужие постройки не трогаем), потом постройка
        for (int pass = 0; pass < 2; pass++) {
            for (int dy = -1; dy <= 2; dy++) {
                for (int dz = -1; dz <= deep + 1; dz++) {
                    for (int dx = -side; dx <= side; dx++) {
                        BlockPos q = main.offset(r, dx).offset(f, -(start + dz)).up(dy);
                        IBlockState now = w.getBlockState(q);
                        boolean shell = dy == -1 || dy == 2 || dz == -1 || dz == deep + 1 || dx == -side || dx == side;
                        boolean machine = !shell && (dx + side) % 2 == 1 && dz % 2 == 0;
                        boolean ours = adopt && (now.getBlock() == net.minecraft.init.Blocks.STONE || now.getBlock() == MRContent.replicator
                                || now.getBlock() == MRContent.replicatorCasing);
                        boolean free = w.isAirBlock(q) || now.getBlock().isReplaceable(w, q) && w.getTileEntity(q) == null;
                        if (pass == 0) {
                            boolean ok = shell ? free || ours || now.isOpaqueCube() && w.getTileEntity(q) == null : free || ours;
                            if (!ok || q.getY() < 0 || q.getY() > 255) {
                                note = "no closed room was built: the place behind the field is taken at " + q.getX() + " " + q.getY() + " " + q.getZ()
                                        + " (" + now.getBlock().getRegistryName() + ")";
                                return;
                            }
                            continue;
                        }
                        if (shell) {
                            if (ours && now.getBlock() == net.minecraft.init.Blocks.STONE) {
                                at.add(q);
                                old.add(dy == -1 ? now : air); // пол прежней комнаты мог быть грунтом мира из камня — он остаётся
                            } else if (withStone && !now.isOpaqueCube()) {
                                at.add(q);
                                old.add(ours ? air : now);
                                w.setBlockState(q, stone, 3);
                            }
                        } else if (!machine && !w.isAirBlock(q)) {
                            at.add(q);
                            old.add(ours ? air : now);
                            w.setBlockState(q, air, 3);
                        }
                    }
                }
            }
        }
        List<BlockPos> list = new ArrayList<>();
        int skipped = 0;
        int limit = MRConfig.BALANCE.maxReplicatorsPerPlayer;
        MRConfig.BALANCE.maxReplicatorsPerPlayer = 0;
        try {
            for (BlockPos lower : withMachines ? places : new ArrayList<BlockPos>()) {
                IBlockState a = w.getBlockState(lower), b = w.getBlockState(lower.up());
                boolean has = a.getBlock() == MRContent.replicator && a.getValue(BlockReplicator.PART) == BlockReplicator.Part.LOWER
                        && w.getTileEntity(lower) instanceof TileReplicator;
                at.add(lower);
                old.add(adopt ? air : a);
                at.add(lower.up());
                old.add(adopt ? air : b);
                if (!has) {
                    w.setBlockState(lower, casing, 3);
                    w.setBlockState(lower.up(), casing, 3);
                    BlockReplicator.tryForm(w, lower.up(), p);
                }
                TileEntity t = w.getTileEntity(lower);
                if (!(t instanceof TileReplicator)) {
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
        } finally {
            MRConfig.BALANCE.maxReplicatorsPerPlayer = limit;
        }
        dim = d;
        buriedAt = at.toArray(new BlockPos[0]);
        buriedOld = old.toArray(new IBlockState[0]);
        buried = list.toArray(new BlockPos[0]);
        note = list.size() + " machines stand in a closed stone room behind the field (blocks changed " + at.size() + "), machines that did not form " + skipped
                + ", machines left by a broken run " + left;
    }

    /** Убрать комнату с машинами: всё изменённое возвращается как было. */
    static void unbury() {
        MinecraftServer server = Minecraft.getMinecraft().getIntegratedServer();
        BlockPos[] list = buried, at = buriedAt;
        IBlockState[] old = buriedOld;
        int d = dim;
        buried = new BlockPos[0];
        buriedAt = new BlockPos[0];
        buriedOld = new IBlockState[0];
        if (server == null || at.length == 0) {
            done = true;
            return;
        }
        done = false;
        server.addScheduledTask(() -> {
            try {
                World w = server.getWorld(d);
                int gone = 0;
                for (BlockPos q : list) {
                    TileEntity t = w.getTileEntity(q);
                    if (t instanceof TileReplicator) {
                        ((TileReplicator) t).debugReset(0, 0);
                        gone++;
                    }
                }
                AxisAlignedBB box = null;
                for (int i = at.length - 1; i >= 0; i--) {
                    w.setBlockState(at[i], old[i], 3);
                    box = box == null ? new AxisAlignedBB(at[i]) : box.union(new AxisAlignedBB(at[i]));
                }
                if (box != null) {
                    for (EntityItem e : w.getEntitiesWithinAABB(EntityItem.class, box.grow(2, 2, 2), it -> it.ticksExisted < 600)) {
                        e.setDead();
                    }
                }
                note = "the closed room is removed: machines " + gone + ", blocks put back " + at.length;
            } catch (Throwable t) {
                note = "the closed room was NOT removed cleanly: " + t;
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
