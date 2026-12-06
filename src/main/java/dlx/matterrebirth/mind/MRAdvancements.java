package dlx.matterrebirth.mind;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.chunk.ReplicatorRegistry;
import dlx.matterrebirth.item.NeuroLink;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.inventory.EntityEquipmentSlot;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.WorldServer;
import net.minecraftforge.common.DimensionManager;
import net.minecraftforge.common.util.FakePlayer;
import net.minecraftforge.event.entity.living.LivingEquipmentChangeEvent;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.PlayerEvent;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Вкладка достижений Matter Rebirth (PLAN стр. 88, раскадровка achievements-storyboard.html, Антон 06.12): 12 штук
 * одной цепочкой — шприц → кровь → шаблон → кристалл → машина → клон → синхронизатор → перенос и три испытания
 * переноса; «Запасной план» — ветка от «Двойника». Сами достижения — файлы assets/matterrebirth/advancements.
 * Шприц и кристалл засчитывает игра (inventory_changed), остальные — мод: у них условие minecraft:impossible,
 * и критерий выдаётся отсюда, когда событие случилось. Только серверный поток.
 */
@Mod.EventBusSubscriber(modid = MatterRebirth.MOD_ID)
public final class MRAdvancements {

    public static final String BLOOD = "blood";
    public static final String SCAN = "scan";
    public static final String CRADLE = "cradle";
    public static final String TWIN = "twin";
    public static final String SYNC = "sync";
    public static final String REBIRTH = "rebirth";
    public static final String QUANTUM = "quantum";
    public static final String ANCHOR = "anchor";
    public static final String HARDCORE = "hardcore";
    public static final String BACKUP = "backup";

    /** Все 12 по цепочке (для автотеста и журнала). */
    public static final String[] ALL = {"root", BLOOD, SCAN, "crystal", CRADLE, TWIN, SYNC, REBIRTH, QUANTUM, ANCHOR,
            HARDCORE, BACKUP};

    private MRAdvancements() {
    }

    public static ResourceLocation id(String key) {
        return new ResourceLocation(MatterRebirth.MOD_ID, key);
    }

    // TODO(релиз): только для автотеста /mrhud — пока он идёт, события мода достижений не дают (тест ставит машину,
    // надевает шлем, растит клона — это не достижения игрока); свою проверку он включает сам и потом всё снимает.
    public static volatile boolean debugMute;

    /** Засчитать достижение игроку (все оставшиеся критерии). Поддельным игрокам модов — нет. */
    public static void grant(@Nullable EntityPlayer player, String key) {
        if (!(player instanceof EntityPlayerMP) || player instanceof FakePlayer) {
            return;
        }
        if (debugMute) {
            MatterRebirth.LOG.info("Advancement {} for {} skipped: /mrhud is running", key, player.getName());
            return;
        }
        EntityPlayerMP mp = (EntityPlayerMP) player;
        MinecraftServer server = mp.getServer();
        Advancement advancement = server == null ? null : server.getAdvancementManager().getAdvancement(id(key));
        if (advancement == null) {
            MatterRebirth.LOG.warn("Advancement {} not found", id(key));
            return;
        }
        AdvancementProgress progress = mp.getAdvancements().getProgress(advancement);
        if (progress.isDone()) {
            return;
        }
        List<String> left = new ArrayList<>();
        for (String criterion : progress.getRemaningCriteria()) {
            left.add(criterion);
        }
        for (String criterion : left) {
            mp.getAdvancements().grantCriterion(advancement, criterion);
        }
        MatterRebirth.LOG.info("Advancement {} granted to {}", key, mp.getName());
    }

    /** Получено ли достижение (автотест). */
    public static boolean has(EntityPlayerMP player, String key) {
        MinecraftServer server = player.getServer();
        Advancement advancement = server == null ? null : server.getAdvancementManager().getAdvancement(id(key));
        return advancement != null && player.getAdvancements().getProgress(advancement).isDone();
    }

    /** Снять достижение (автотест возвращает игроку его прогресс). */
    public static void revoke(EntityPlayerMP player, String key) {
        MinecraftServer server = player.getServer();
        Advancement advancement = server == null ? null : server.getAdvancementManager().getAdvancement(id(key));
        if (advancement == null) {
            return;
        }
        AdvancementProgress progress = player.getAdvancements().getProgress(advancement);
        List<String> got = new ArrayList<>();
        for (String criterion : progress.getCompletedCriteria()) {
            got.add(criterion);
        }
        for (String criterion : got) {
            player.getAdvancements().revokeCriterion(advancement, criterion);
        }
    }

    /** Засчитать игроку по UUID, если он в сети. */
    public static void grantOnline(@Nullable UUID owner, String key) {
        EntityPlayerMP player = online(owner);
        if (player != null) {
            grant(player, key);
        }
    }

    /**
     * Клон стал готовым: владельцу крови — «Двойник», и при двух готовых клонах сразу — «Запасной план». Владельца нет
     * в сети — засчитается при входе (onLogin).
     */
    public static void cloneReady(@Nullable UUID owner) {
        EntityPlayerMP player = online(owner);
        if (player != null) {
            checkClones(player);
        }
    }

    @Nullable
    private static EntityPlayerMP online(@Nullable UUID id) {
        MinecraftServer server = FMLCommonHandler.instance().getMinecraftServerInstance();
        return id == null || server == null ? null : server.getPlayerList().getPlayerByUUID(id);
    }

    /** Сколько готовых клонов из крови игрока сейчас в машинах (машина держит свой чанк — её плитка загружена). */
    public static int readyClones(UUID owner) {
        int n = 0;
        for (WorldServer world : DimensionManager.getWorlds()) {
            for (TileEntity te : world.loadedTileEntityList) {
                if (te instanceof TileReplicator && !te.isInvalid() && ((TileReplicator) te).hasReadyCloneOf(owner)) {
                    n++;
                }
            }
        }
        return n;
    }

    private static void checkClones(EntityPlayerMP player) {
        int ready = readyClones(player.getUniqueID());
        if (ready >= 1) {
            grant(player, TWIN);
        }
        if (ready >= 2) {
            grant(player, BACKUP);
        }
    }

    /** Перенос сознания состоялся (MindTransfer): «Не сегодня» и испытания по обстоятельствам. */
    public static void transferred(EntityPlayerMP player, boolean quantum, boolean otherDimension) {
        grant(player, REBIRTH);
        if (quantum) {
            grant(player, QUANTUM);
        }
        if (otherDimension) {
            grant(player, ANCHOR);
        }
        if (player.world.getWorldInfo().isHardcoreModeEnabled()) {
            grant(player, HARDCORE);
        }
    }

    /** «На связи»: на голову надет нейросинхронизатор (любой) или квантовый нейрошлем. */
    @SubscribeEvent
    public static void onEquipment(LivingEquipmentChangeEvent event) {
        if (event.getSlot() == EntityEquipmentSlot.HEAD && event.getEntityLiving() instanceof EntityPlayerMP
                && NeuroLink.linksMind(event.getTo())) {
            grant((EntityPlayerMP) event.getEntityLiving(), SYNC);
        }
    }

    /** При входе: то, что могло случиться без игрока или до этой версии мода (клоны готовы, шлем уже надет). */
    @SubscribeEvent
    public static void onLogin(PlayerEvent.PlayerLoggedInEvent event) {
        if (!(event.player instanceof EntityPlayerMP)) {
            return;
        }
        EntityPlayerMP player = (EntityPlayerMP) event.player;
        if (NeuroLink.linksMind(player.getItemStackFromSlot(EntityEquipmentSlot.HEAD))) {
            grant(player, SYNC);
        }
        if (ReplicatorRegistry.get(player.world).count(player.getUniqueID()) > 0) {
            grant(player, CRADLE); // машина собрана до этой версии мода
        }
        checkClones(player);
    }
}
