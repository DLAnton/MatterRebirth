package dlx.matterrebirth.network;

import dlx.matterrebirth.MatterRebirth;
import net.minecraftforge.fml.common.network.NetworkRegistry;
import net.minecraftforge.fml.common.network.simpleimpl.SimpleNetworkWrapper;
import net.minecraftforge.fml.relauncher.Side;

/** Свой сетевой канал мода (6д): уведомления о беде клона (6д-1) и список клонов для панели (6д-2) с сервера игроку; переключение режима HUD (6д-3) с клиента на сервер; сводка и сведения полноэкранной «Нейросвязи» (6д-3, шаг 4б); числа «Баланса» сервера при входе. */
public final class MRNetwork {

    public static final SimpleNetworkWrapper CHANNEL = NetworkRegistry.INSTANCE.newSimpleChannel(MatterRebirth.MOD_ID);

    private MRNetwork() {
    }

    /** Регистрация пакетов (preInit, на сервере и на клиенте одинаково: номера пакетов должны совпадать). */
    public static void init() {
        CHANNEL.registerMessage(CloneAlertMessage.Handler.class, CloneAlertMessage.class, 0, Side.CLIENT);
        CHANNEL.registerMessage(CloneListMessage.Handler.class, CloneListMessage.class, 1, Side.CLIENT);
        CHANNEL.registerMessage(HudModeMessage.Handler.class, HudModeMessage.class, 2, Side.SERVER);
        CHANNEL.registerMessage(NeuroViewMessage.Handler.class, NeuroViewMessage.class, 3, Side.SERVER);
        CHANNEL.registerMessage(NeuroInfoMessage.Handler.class, NeuroInfoMessage.class, 4, Side.CLIENT);
        CHANNEL.registerMessage(BalanceMessage.Handler.class, BalanceMessage.class, 5, Side.CLIENT);
    }
}
