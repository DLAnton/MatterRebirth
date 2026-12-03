package dlx.matterrebirth.network;

import dlx.matterrebirth.hud.HudModes;
import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraftforge.fml.common.network.simpleimpl.IMessage;
import net.minecraftforge.fml.common.network.simpleimpl.IMessageHandler;
import net.minecraftforge.fml.common.network.simpleimpl.MessageContext;

/** 6д-3: короткое нажатие клавиши HUD — сервер переключает режим HUD шлема на голове (HudModes.cycle). */
public class HudModeMessage implements IMessage {

    @Override
    public void toBytes(ByteBuf buf) {
    }

    @Override
    public void fromBytes(ByteBuf buf) {
    }

    public static class Handler implements IMessageHandler<HudModeMessage, IMessage> {
        @Override
        public IMessage onMessage(HudModeMessage message, MessageContext ctx) {
            EntityPlayerMP player = ctx.getServerHandler().player;
            player.getServerWorld().addScheduledTask(() -> HudModes.cycle(player));
            return null;
        }
    }
}
