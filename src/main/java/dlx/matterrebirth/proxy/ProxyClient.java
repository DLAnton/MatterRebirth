package dlx.matterrebirth.proxy;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.client.CloneAlerts;
import dlx.matterrebirth.client.FreshSkeletonTexture;
import dlx.matterrebirth.client.IC2LangPatch;
import dlx.matterrebirth.client.NeuroHelmetClient;
import dlx.matterrebirth.client.NeuroPanel;
import dlx.matterrebirth.client.NeuroScreen;
import dlx.matterrebirth.client.RenderReplicator;
import dlx.matterrebirth.client.ReplicatorBakedModel;
import dlx.matterrebirth.client.ShimmerSprite;
import dlx.matterrebirth.client.compat.HwylaCompat;
import dlx.matterrebirth.init.MRContent;
import dlx.matterrebirth.network.CloneAlertMessage;
import dlx.matterrebirth.network.CloneListMessage;
import dlx.matterrebirth.network.NeuroInfoMessage;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.model.IBakedModel;
import net.minecraft.client.renderer.block.model.ModelResourceLocation;
import net.minecraft.item.Item;
import net.minecraft.item.ItemArmor;
import net.minecraftforge.client.event.ColorHandlerEvent;
import net.minecraftforge.client.event.ModelBakeEvent;
import net.minecraftforge.client.event.ModelRegistryEvent;
import net.minecraftforge.client.event.TextureStitchEvent;
import net.minecraftforge.client.model.ModelLoader;
import net.minecraftforge.fml.client.registry.ClientRegistry;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.relauncher.Side;

import java.util.ArrayList;
import java.util.List;

/** Клиент: модели предметов и машины, отрисовщик машины и клона, переводы для IC2, уведомления о беде клонов. */
@Mod.EventBusSubscriber(modid = MatterRebirth.MOD_ID, value = Side.CLIENT)
public class ProxyClient extends Proxy {

    @Override
    public void init(FMLInitializationEvent event) {
        super.init(event);
        IC2LangPatch.register();
        ClientRegistry.bindTileEntitySpecialRenderer(TileReplicator.class, new RenderReplicator());
        // «свежий» скелет клона собирается из ванильного при загрузке и при каждой перезагрузке ресурсов
        Minecraft.getMinecraft().getTextureManager().loadTexture(FreshSkeletonTexture.LOCATION, new FreshSkeletonTexture());
        NeuroHelmetClient.init(); // фиолетовый глаз квантового нейрошлема на голове
        if (Loader.isModLoaded("waila")) {
            HwylaCompat.register(); // уведомления о беде клонов обходят подсказку Hwyla
        }
        dlx.matterrebirth.client.sound.MachineSoundAssets.load(); // звуки из IC2: обработка в фоне (или из кэша)
        dlx.matterrebirth.client.TestRun.register(); // TODO(релиз): отладка — команда /mrtest, убрать перед выпуском
        dlx.matterrebirth.client.HudTest.register(); // TODO(релиз): отладка — команда /mrhud (автотест HUD шлема), убрать перед выпуском
    }

    /** Уведомления о беде клонов: в основной поток игры, там их очередь и показ. */
    @Override
    public void onCloneAlert(List<CloneAlertMessage.Card> cards) {
        Minecraft.getMinecraft().addScheduledTask(() -> CloneAlerts.show(cards));
    }

    /** Список клонов для панели «Нейросвязь»: в основной поток игры. */
    @Override
    public void onCloneList(List<CloneListMessage.Entry> clones) {
        Minecraft.getMinecraft().addScheduledTask(() -> NeuroPanel.set(clones));
    }

    @Override
    public void onNeuroInfo(NeuroInfoMessage.Summary summary, @javax.annotation.Nullable NeuroInfoMessage.Details details) {
        Minecraft.getMinecraft().addScheduledTask(() -> NeuroScreen.setInfo(summary, details));
    }

    /** 5и: пар из швов при развёртывании машины. */
    @Override
    public void tickDeploy(dlx.matterrebirth.tile.TileReplicator te) {
        dlx.matterrebirth.client.ReplicatorDeploy.tick(te);
    }

    @Override
    public void tickMachineSound(dlx.matterrebirth.tile.TileReplicator te) {
        dlx.matterrebirth.client.sound.MachineSounds.tick(te);
    }

    @Override
    public void playMachineAlarm(dlx.matterrebirth.tile.TileReplicator te) {
        dlx.matterrebirth.client.sound.MachineSounds.alarm(te);
    }

    @Override
    public void testWorldOpened() {
        dlx.matterrebirth.client.TestBench.worldOpened();
    }

    @Override
    public void testWorldClosing() {
        dlx.matterrebirth.client.TestBench.worldClosing();
    }

    @Override
    @javax.annotation.Nullable
    public String onlineName(java.util.UUID id) {
        net.minecraft.client.network.NetHandlerPlayClient conn = Minecraft.getMinecraft().getConnection();
        net.minecraft.client.network.NetworkPlayerInfo info = conn != null ? conn.getPlayerInfo(id) : null;
        return info != null ? info.getGameProfile().getName() : null;
    }

    /** Кольца отката: кадр анимации по времени мира, чтобы перелив шёл вместе с окном и тревогой (Антон 14.11). */
    @SubscribeEvent
    public static void onTextureStitch(TextureStitchEvent.Pre event) {
        if ("textures".equals(event.getMap().getBasePath())) {
            event.getMap().setTextureEntry(new ShimmerSprite(ShimmerSprite.FLOOR));
            event.getMap().setTextureEntry(new ShimmerSprite(ShimmerSprite.CEILING));
            // 5н-11, Potato: закрытая колба (ламели) по цветам колец; в моделях их нет — ReplicatorBakedModel ставит вместо стекла
            event.getMap().setTextureEntry(new ShimmerSprite(ShimmerSprite.SHUTTER));
            for (String light : new String[]{"off", "idle", "grow", "wait", "alert", "ok"}) {
                event.getMap().registerSprite(new net.minecraft.util.ResourceLocation("matterrebirth", "blocks/replicator_shutter_" + light));
            }
            // 5з: белая плитка для линз и штанг лазерных проекторов (цвет — вершинами), в моделях её нет
            event.getMap().registerSprite(new net.minecraft.util.ResourceLocation("matterrebirth", "blocks/replicator_white"));
            // корпус проекторов (облик «Скошенная оправа», Антон 22.11), в моделях его тоже нет
            event.getMap().registerSprite(new net.minecraft.util.ResourceLocation("matterrebirth", "blocks/replicator_projector"));
        }
    }

    /** 5н-11: вид колбы (закрыта ламелями при Potato), с которым собраны чанки машин. */
    private static boolean potatoShown;

    /**
     * 5н-11: пресет Potato включили или выключили — модели машин пересобрать (стекло ↔ ламели). В конце тика клиента, не из
     * отрисовки; только блоки загруженных машин.
     */
    @SubscribeEvent
    public static void onClientTickQuality(net.minecraftforge.fml.common.gameevent.TickEvent.ClientTickEvent event) {
        if (event.phase != net.minecraftforge.fml.common.gameevent.TickEvent.Phase.END) {
            return;
        }
        boolean potato = dlx.matterrebirth.init.MRConfig.potato();
        if (potato == potatoShown) {
            return;
        }
        potatoShown = potato;
        net.minecraft.world.World world = Minecraft.getMinecraft().world;
        if (world == null) {
            return;
        }
        int n = 0;
        for (net.minecraft.tileentity.TileEntity t : world.loadedTileEntityList) {
            if (t instanceof TileReplicator) {
                world.markBlockRangeForRenderUpdate(t.getPos(), t.getPos().up());
                n++;
            }
        }
        MatterRebirth.LOG.info("Effects quality: Potato {} - {} machine models rebuilt", potato ? "on" : "off", n);
    }

    /** Модели машины: стекло отдельно от корпуса (корпус в непрозрачном слое, стекло в полупрозрачном). */
    @SubscribeEvent
    public static void onModelBake(ModelBakeEvent event) {
        List<ModelResourceLocation> keys = new ArrayList<>();
        for (ModelResourceLocation key : event.getModelRegistry().getKeys()) {
            if (MatterRebirth.MOD_ID.equals(key.getNamespace()) && "replicator".equals(key.getPath())) {
                keys.add(key);
            }
        }
        for (ModelResourceLocation key : keys) {
            IBakedModel model = event.getModelRegistry().getObject(key);
            if (model != null) {
                event.getModelRegistry().putObject(key, new ReplicatorBakedModel(model));
            }
        }
    }

    /**
     * Кожаный вариант синхронизатора: значок — настоящий значок кожаного шлема (слой 0 красится цветом шлема, слой 1 —
     * его некрашеная середина) и поверх синхронизатор (слой 2), как решил Антон 14.11; красится только слой 0.
     */
    @SubscribeEvent
    public static void registerItemColors(ColorHandlerEvent.Item event) {
        event.getItemColors().registerItemColorHandler((stack, tintIndex) ->
                tintIndex == 0 ? ((ItemArmor) stack.getItem()).getColor(stack) : -1, MRContent.neuroSynchronizerLeather);
    }

    @SubscribeEvent
    public static void registerModels(ModelRegistryEvent event) {
        for (Item item : MRContent.ITEMS) {
            ModelLoader.setCustomModelResourceLocation(item, 0, new ModelResourceLocation(item.getRegistryName(), "inventory"));
        }
    }
}
