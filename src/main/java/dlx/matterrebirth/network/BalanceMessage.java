package dlx.matterrebirth.network;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.tile.TileReplicator;
import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.PlayerEvent;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * Числа «Баланса» сервера — игроку при входе (PLAN стр. 89, Антон 06.12): подсказки окна и «Нейросвязи», страницы JEI
 * и «i» показывают числа сервера, а не своего конфига. До входа на клиенте — числа по умолчанию.
 */
@Mod.EventBusSubscriber(modid = MatterRebirth.MOD_ID)
public class BalanceMessage implements IMessage {

    // числа сервера на клиенте (пишет пакет; читает только клиент)
    public static volatile int cloneUu = 2000;
    public static volatile int cloneGrowMinutes = 20;
    public static volatile int growEu = 512;
    public static volatile int holdEu = 16;
    public static volatile int lifeEu = 32;
    public static volatile int lifeUuPerDay = 24;
    public static volatile int refundPercent = 25;
    public static volatile int cloneLifeMinutes = 20;
    public static volatile int xpKeptSynchronizer = 50;
    public static volatile int xpKeptQuantum = 100;
    public static volatile int awakeningEffects = 100;
    /** Предел репликаторов на игрока; 0 — без предела. */
    public static volatile int maxReplicatorsPerPlayer = 0;

    private int[] values = new int[0];

    public BalanceMessage() {
    }

    /** Числа, по которым сервер работает сейчас (цены и жизнь клона — прочитанные при запуске мира). */
    static BalanceMessage fromServer() {
        BalanceMessage m = new BalanceMessage();
        MRConfig.Balance b = MRConfig.BALANCE;
        m.values = new int[]{TileReplicator.getCloneUu(), TileReplicator.getCloneGrowTicks() / 1200,
                (int) Math.round(TileReplicator.getGrowEuBase()), (int) Math.round(TileReplicator.getHoldEu()),
                (int) Math.round(TileReplicator.getLifeEu()), TileReplicator.getLifeUuPerDay(),
                (int) Math.round(TileReplicator.getRefundShare() * 100), TileReplicator.getLifeSecondsWithoutPower() / 60,
                clamp(b.xpKeptSynchronizer, 0, 100), clamp(b.xpKeptQuantum, 0, 100), clamp(b.awakeningEffects, 50, 200),
                clamp(b.maxReplicatorsPerPlayer, 0, 1000)};
        return m;
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeByte(values.length);
        for (int v : values) {
            buf.writeInt(v);
        }
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        values = new int[buf.readUnsignedByte()];
        for (int i = 0; i < values.length; i++) {
            values[i] = buf.readInt();
        }
    }

    @SubscribeEvent
    public static void onLogin(PlayerEvent.PlayerLoggedInEvent event) {
        if (event.player instanceof EntityPlayerMP) {
            MRNetwork.CHANNEL.sendTo(fromServer(), (EntityPlayerMP) event.player);
        }
    }

    public static class Handler implements IMessageHandler<BalanceMessage, IMessage> {
        @Override
        public IMessage onMessage(BalanceMessage m, MessageContext ctx) {
            int[] v = m.values;
            if (v.length >= 11) { // новые числа — в конец: старый клиент читает свои
                cloneUu = v[0];
                cloneGrowMinutes = v[1];
                growEu = v[2];
                holdEu = v[3];
                lifeEu = v[4];
                lifeUuPerDay = v[5];
                refundPercent = v[6];
                cloneLifeMinutes = v[7];
                xpKeptSynchronizer = v[8];
                xpKeptQuantum = v[9];
                awakeningEffects = v[10];
            }
            if (v.length >= 12) {
                maxReplicatorsPerPlayer = v[11];
            }
            if (MRConfig.DEBUG.debugLog) {
                MatterRebirth.LOG.info("[MR-debug] balance from the server: refund {} %, life without power {} min, clone {} mB / {} min",
                        refundPercent, cloneLifeMinutes, cloneUu, cloneGrowMinutes);
            }
            return null;
        }
    }
}
