package dlx.matterrebirth.proxy;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.chunk.ReplicatorChunks;
import dlx.matterrebirth.compat.BogoSorterCompat;
import dlx.matterrebirth.inventory.MRGuiHandler;
import dlx.matterrebirth.network.CloneAlertMessage;
import dlx.matterrebirth.network.CloneListMessage;
import dlx.matterrebirth.network.MRNetwork;
import dlx.matterrebirth.network.NeuroInfoMessage;
import dlx.matterrebirth.recipe.MRRecipes;
import net.minecraftforge.fml.common.network.NetworkRegistry;

import java.util.List;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLPostInitializationEvent;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;

/** Общая часть (сервер и клиент). */
public class Proxy {

    public void preInit(FMLPreInitializationEvent event) {
        MRNetwork.init();
    }

    public void init(FMLInitializationEvent event) {
        MRRecipes.init();
        ReplicatorChunks.init(); // до загрузки миров: Forge вернёт сохранённые билеты машин
        NetworkRegistry.INSTANCE.registerGuiHandler(MatterRebirth.instance, new MRGuiHandler());
    }

    public void postInit(FMLPostInitializationEvent event) {
        BogoSorterCompat.init();
    }

    /** Пришли уведомления о беде клонов (поток сети; только клиент, на сервере ничего). */
    public void onCloneAlert(List<CloneAlertMessage.Card> cards) {
    }

    /** Пришёл список клонов для панели «Нейросвязь» (поток сети; только клиент, на сервере ничего). */
    public void onCloneList(List<CloneListMessage.Entry> clones) {
    }

    /** Сводка и сведения полноэкранной «Нейросвязи» (только клиент). */
    public void onNeuroInfo(NeuroInfoMessage.Summary summary, @javax.annotation.Nullable NeuroInfoMessage.Details details) {
    }

    /** 5и: пар из швов при развёртывании машины (только клиент). */
    public void tickDeploy(dlx.matterrebirth.tile.TileReplicator te) {
    }

    /** Звуки машины: гул, треск лазеров, откат (только клиент, каждый тик машины). */
    public void tickMachineSound(dlx.matterrebirth.tile.TileReplicator te) {
    }

    /** Тревога у машины (только клиент). */
    public void playMachineAlarm(dlx.matterrebirth.tile.TileReplicator te) {
    }

    /** Тесты /mrtest (только клиент): мир одиночной игры запущен. TODO(релиз): убрать вместе с тестами. */
    public void testWorldOpened() {
    }

    /** Тесты /mrtest (только клиент): мир одиночной игры закрывается, ещё не сохранён. TODO(релиз): убрать вместе с тестами. */
    public void testWorldClosing() {
    }

    /** Ник игрока из списка игроков клиента (Tab), если он в сети; на сервере null. */
    @javax.annotation.Nullable
    public String onlineName(java.util.UUID id) {
        return null;
    }
}
