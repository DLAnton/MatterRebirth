package dlx.matterrebirth.network;

import dlx.matterrebirth.mind.CloneWatch;
import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/**
 * 6д-3, шаг 4б: полноэкранная «Нейросвязь» открыта или закрыта и какой клон выбран (машина: измерение и место). Пока
 * экран открыт, сервер раз в секунду присылает NeuroInfoMessage: сводку и сведения о выбранном клоне. Только чтение:
 * управлять машиной отсюда нельзя (Антон 04.12).
 */
public class NeuroViewMessage implements IMessage {

    private boolean open;
    private boolean selected;
    private int dim;
    private int x;
    private int y;
    private int z;

    public NeuroViewMessage() {
    }

    /** Экран закрыт. */
    public static NeuroViewMessage closed() {
        return new NeuroViewMessage();
    }

    /** Экран открыт; selected — выбран клон в машине dim, x, y, z. */
    public NeuroViewMessage(boolean selected, int dim, int x, int y, int z) {
        this.open = true;
        this.selected = selected;
        this.dim = dim;
        this.x = x;
        this.y = y;
        this.z = z;
    }

    @Override
    public void toBytes(ByteBuf buf) {
        buf.writeBoolean(open);
        buf.writeBoolean(selected);
        buf.writeInt(dim);
        buf.writeInt(x);
        buf.writeInt(y);
        buf.writeInt(z);
    }

    @Override
    public void fromBytes(ByteBuf buf) {
        open = buf.readBoolean();
        selected = buf.readBoolean();
        dim = buf.readInt();
        x = buf.readInt();
        y = buf.readInt();
        z = buf.readInt();
    }

    public static class Handler implements IMessageHandler<NeuroViewMessage, IMessage> {
        @Override
        public IMessage onMessage(NeuroViewMessage m, MessageContext ctx) {
            EntityPlayerMP player = ctx.getServerHandler().player;
            player.getServerWorld().addScheduledTask(() -> CloneWatch.setView(player, m.open, m.selected, m.dim, m.x, m.y, m.z));
            return null;
        }
    }
}
