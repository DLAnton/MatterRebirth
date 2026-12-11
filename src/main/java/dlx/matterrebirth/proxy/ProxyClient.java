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
import dlx.matterrebirth.client.UuChamberSprite;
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
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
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
import java.util.Iterator;
import java.util.List;

/** Клиент: модели предметов и машины, отрисовщик машины и клона, пузырьки, переводы для IC2, уведомления о беде клонов. */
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
    @javax.annotation.Nullable
    public String onlineName(java.util.UUID id) {
        net.minecraft.client.network.NetHandlerPlayClient conn = Minecraft.getMinecraft().getConnection();
        net.minecraft.client.network.NetworkPlayerInfo info = conn != null ? conn.getPlayerInfo(id) : null;
        return info != null ? info.getGameProfile().getName() : null;
    }

    /**
     * Пузырьки в камере (идея Антона 08.11, как у песка душ под водой). Свои, а не частицы Minecraft: частицы рисуются
     * поверх стекла (с шейдерами — после полупрозрачного слоя), а эти рисует отрисовщик машины до стекла и UU, и они видны
     * сквозь них. Чаще при «Все частицы», реже при «Меньше», нет при «Минимум»; далеко от игрока новые не появляются.
     * Пузырёк: x, y, z, прежние x, y, z (для плавности), скорость x, y, z, размер, возраст; координаты в блоках от нижней части.
     */
    @Override
    public void tickBubbles(World world, BlockPos pos, List<float[]> bubbles, boolean spawn) {
        float top = 1 + 14F / 16 - 0.05F; // под излучателем в нише крышки
        for (Iterator<float[]> it = bubbles.iterator(); it.hasNext(); ) {
            float[] b = it.next();
            b[3] = b[0];
            b[4] = b[1];
            b[5] = b[2];
            // как ванильный пузырь: всплывает с ускорением и сопротивлением, слегка покачивается
            b[7] += 0.002F;
            b[6] += (world.rand.nextFloat() - 0.5F) * 0.002F;
            b[8] += (world.rand.nextFloat() - 0.5F) * 0.002F;
            b[0] = Math.max(0.12F, Math.min(0.88F, b[0] + b[6])); // не дальше стёкол и задней стенки при любом повороте
            b[1] += b[7];
            b[2] = Math.max(0.12F, Math.min(0.88F, b[2] + b[8]));
            b[6] *= 0.85F;
            b[7] *= 0.85F;
            b[8] *= 0.85F;
            if (++b[10] > 300 || b[1] >= top) {
                it.remove();
            }
        }
        Minecraft mc = Minecraft.getMinecraft();
        int setting = mc.gameSettings.particleSetting;
        if (!spawn || setting >= 2 || mc.player == null || bubbles.size() >= 40
                || world.rand.nextInt(setting == 0 ? 2 : 6) != 0 || mc.player.getDistanceSq(pos) > 32 * 32) {
            return;
        }
        double a = world.rand.nextDouble() * Math.PI * 2;
        double r = Math.sqrt(world.rand.nextDouble()) * 0.2; // по кругу площадки, равномерно
        float x = (float) (0.5 + Math.cos(a) * r), z = (float) (0.5 + Math.sin(a) * r), y = 2 / 16F + 0.02F; // со дна колодца
        float size = 0.025F + world.rand.nextFloat() * 0.025F; // половина стороны, блоки (поперёк 0,8–1,6 пикселя блока)
        bubbles.add(new float[]{x, y, z, x, y, z, 0, 0.01F + world.rand.nextFloat() * 0.01F, 0, size, 0});
    }

    /**
     * Почти прозрачная UU для камеры машины: собирается из картинки IC2 при загрузке текстур блоков.
     * Кольца отката: кадр анимации по времени мира, чтобы перелив шёл вместе с окном и тревогой (Антон 14.11).
     */
    @SubscribeEvent
    public static void onTextureStitch(TextureStitchEvent.Pre event) {
        if ("textures".equals(event.getMap().getBasePath())) {
            event.getMap().setTextureEntry(new UuChamberSprite(UuChamberSprite.LOWER, "replicator_glass_lower"));
            event.getMap().setTextureEntry(new UuChamberSprite(UuChamberSprite.UPPER, "replicator_glass_upper"));
            event.getMap().setTextureEntry(new ShimmerSprite(ShimmerSprite.FLOOR));
            event.getMap().setTextureEntry(new ShimmerSprite(ShimmerSprite.CEILING));
            // 5з: белая плитка для линз и штанг лазерных проекторов (цвет — вершинами), в моделях её нет
            event.getMap().registerSprite(new net.minecraft.util.ResourceLocation("matterrebirth", "blocks/replicator_white"));
            // корпус проекторов (облик «Скошенная оправа», Антон 22.11), в моделях его тоже нет
            event.getMap().registerSprite(new net.minecraft.util.ResourceLocation("matterrebirth", "blocks/replicator_projector"));
        }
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
