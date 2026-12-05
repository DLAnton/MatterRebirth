package dlx.matterrebirth.energy;

import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.init.MRContent;
import dlx.matterrebirth.tile.TileReplicator;
import ic2.api.energy.prefab.BasicSink;
import ic2.api.energy.tile.IEnergyEmitter;
import net.minecraft.block.state.IBlockState;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.world.World;

import javax.annotation.Nullable;

/**
 * Приёмник энергии IC2 для одной части репликатора. Энергию берёт только через порты: задняя грань каждой части,
 * нижняя грань нижней и верхняя грань верхней. Уровень 3 (HV): напряжение выше IC2 обрабатывает сама,
 * по своей настройке enableEnetExplosions (взрыв или нет).
 * Запас хранит нижняя часть; приёмник верхней части передаёт всё ей.
 * Сверх места в запасе нижняя часть просит у сети заряд для кристалла резерва: запас наполняется первым,
 * излишек идёт в кристалл (решение Антона 07.11, резерв как в машинах IC2 плюс подзарядка от излишков).
 * Рост берёт энергию только из пришедшего за тик (tickInput): её нижняя часть просит у сети первой, сверх места в запасе,
 * и машина забирает её в следующем тике (TileReplicator.tickGrowth). Запас на рост не тратится (решение Антона 07.11).
 */
public class ReplicatorSink extends BasicSink {

    public static final int TIER = 3;

    private final TileEntity owner;
    private final boolean upper;
    /** Пришло из сети на рост с прошлого тика машины (только нижняя часть). */
    private double tickInput;
    /** Принято из сети всего с прошлого замера (вход для полноэкранной «Нейросвязи», только нижняя часть). */
    private double injected;

    public ReplicatorSink(TileEntity owner, double capacity, boolean upper) {
        super(owner, capacity, TIER);
        this.owner = owner;
        this.upper = upper;
    }

    @Override
    public boolean acceptsEnergyFrom(IEnergyEmitter emitter, EnumFacing side) {
        World world = owner.getWorld();
        if (world == null) {
            return false;
        }
        IBlockState state = world.getBlockState(owner.getPos());
        if (state.getBlock() != MRContent.replicator) {
            return false;
        }
        EnumFacing back = state.getValue(BlockReplicator.FACING).getOpposite();
        return side == back || side == (upper ? EnumFacing.UP : EnumFacing.DOWN);
    }

    @Override
    public double getDemandedEnergy() {
        if (!upper) {
            if (owner instanceof TileReplicator && ((TileReplicator) owner).isDebugNoInput()) {
                return 0; // TODO(релиз): отладка /mrtest — питание отключено
            }
            double room = Math.max(0, getCapacity() - getEnergyStored());
            if (!(owner instanceof TileReplicator)) {
                return room;
            }
            TileReplicator tile = (TileReplicator) owner;
            return Math.max(0, tile.growDemand() - tickInput) + room + tile.reserveDemand();
        }
        ReplicatorSink main = lowerSink();
        return main != null ? main.getDemandedEnergy() : 0;
    }

    @Override
    public double injectEnergy(EnumFacing direction, double amount, double voltage) {
        if (!upper) {
            if (owner instanceof TileReplicator && ((TileReplicator) owner).isDebugNoInput()) {
                return amount; // TODO(релиз): отладка /mrtest — питание отключено
            }
            double offered = amount;
            // Сначала на рост этого тика, потом ровно до полного запаса, потом в кристалл; остаток возвращаем сети
            // (BasicSink IC2 принял бы пакет целиком и перелил бы запас)
            if (owner instanceof TileReplicator) {
                double toGrow = Math.min(amount, Math.max(0, ((TileReplicator) owner).growDemand() - tickInput));
                tickInput += toGrow;
                amount -= toGrow;
            }
            double accepted = Math.min(amount, Math.max(0, getCapacity() - getEnergyStored()));
            setEnergyStored(getEnergyStored() + accepted);
            double rest = amount - accepted;
            if (rest > 0 && owner instanceof TileReplicator) {
                rest -= ((TileReplicator) owner).chargeReserveFromNet(rest);
            }
            injected += offered - rest;
            return rest;
        }
        ReplicatorSink main = lowerSink();
        return main != null ? main.injectEnergy(direction, amount, voltage) : amount;
    }

    /** Сколько принято из сети с прошлого вызова (на рост, в запас и в кристалл), EU. */
    public double takeInjected() {
        double v = injected;
        injected = 0;
        return v;
    }

    /** Забрать пришедшее на рост (машина вызывает раз в тик). */
    public double takeTickInput() {
        double v = tickInput;
        tickInput = 0;
        return v;
    }

    @Nullable
    private ReplicatorSink lowerSink() {
        World world = owner.getWorld();
        if (world == null) {
            return null;
        }
        TileEntity te = world.getTileEntity(owner.getPos().down());
        return te instanceof TileReplicator ? ((TileReplicator) te).getSink() : null;
    }
}
