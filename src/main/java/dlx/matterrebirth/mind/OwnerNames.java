package dlx.matterrebirth.mind;

import com.mojang.authlib.GameProfile;
import dlx.matterrebirth.MatterRebirth;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraftforge.fml.common.FMLCommonHandler;

import javax.annotation.Nullable;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Текущий ник владельца по UUID (PLAN: «в названии показывать текущий ник», решения Антона 05.11 и 05.12).
 * Образец, шаблон и машина хранят ник снимком; всё сопоставление идёт по UUID, а показывать нужно ник, под которым
 * игрок известен сейчас: сменил ник — везде новый. На сервере без проверки лицензии смена ника меняет и UUID — это
 * другой игрок, связать нельзя.
 */
public final class OwnerNames {

    /** Ники, которые клиент узнал от сервера вместе с машинами (сервер обновляет их по UUID): UUID → ник. */
    private static final Map<UUID, String> LEARNED = new ConcurrentHashMap<>();

    private OwnerNames() {
    }

    /** Сервер: игрок в сети → кэш имён сервера (usercache.json, обновляется при каждом входе) → сохранённый ник. */
    @Nullable
    public static String server(@Nullable UUID id, @Nullable String stored) {
        if (id == null) {
            return stored;
        }
        MinecraftServer server = FMLCommonHandler.instance().getMinecraftServerInstance();
        if (server == null) {
            return stored;
        }
        EntityPlayerMP online = server.getPlayerList().getPlayerByUUID(id);
        if (online != null) {
            return online.getName();
        }
        GameProfile cached = server.getPlayerProfileCache().getProfileByUUID(id);
        return cached != null && cached.getName() != null && !cached.getName().isEmpty() ? cached.getName() : stored;
    }

    /** Клиент запоминает ник, присланный сервером (машина пришла пакетом). */
    public static void learn(@Nullable UUID id, @Nullable String name) {
        if (id != null && name != null && !name.isEmpty()) {
            LEARNED.put(id, name);
        }
    }

    /**
     * Ник для показа на любой стороне. Поток сервера — {@link #server}; клиент — список игроков (Tab), если владелец
     * в сети, иначе ник, который сервер прислал с машиной, иначе сохранённый.
     */
    @Nullable
    public static String display(@Nullable UUID id, @Nullable String stored) {
        if (id == null) {
            return stored;
        }
        if (FMLCommonHandler.instance().getEffectiveSide().isServer()) {
            return server(id, stored);
        }
        String online = MatterRebirth.proxy.onlineName(id);
        if (online != null) {
            return online;
        }
        String learned = LEARNED.get(id);
        return learned != null ? learned : stored;
    }
}
