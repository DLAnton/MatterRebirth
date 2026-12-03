package dlx.matterrebirth.hud;

import dlx.matterrebirth.MatterRebirth;
import ic2.api.item.HudMode;
import ic2.api.item.IItemHudProvider;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.inventory.EntityEquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraftforge.common.util.Constants;

/**
 * 6д-3: режимы HUD шлема (Антон 01.12). Круг выключен → базовый → полный: расширенный и продвинутый режимы IC2
 * совмещены в «полный» (продвинутый, если стоит у шлема со старых времён, тоже считается полным). Режим хранит сам
 * шлем, у разных модов по-разному (IC2 — short «HudMode», Advanced Solar Panels — byte «hudMode»), поэтому запись
 * проверяется чтением через getHudMode.
 */
public final class HudModes {

    /** Отметка классов IC2, в которые применились наши миксины (клавиша HUD, HUD IC2): проверяет автотест. */
    public interface Masked {
    }

    public static final int OFF = 0;
    public static final int BASIC = 1;
    public static final int FULL = 2;

    private static final String[] KEYS = {"HudMode", "hudMode"};

    private HudModes() {
    }

    /** Шлем на голове, который даёт HUD IC2, иначе пустой стек. */
    public static ItemStack hudHelmet(EntityPlayer player) {
        ItemStack head = player.getItemStackFromSlot(EntityEquipmentSlot.HEAD);
        return provides(head) ? head : ItemStack.EMPTY;
    }

    public static boolean provides(ItemStack stack) {
        return !stack.isEmpty() && stack.getItem() instanceof IItemHudProvider
                && ((IItemHudProvider) stack.getItem()).doesProvideHUD(stack);
    }

    /** Режим шлема в нашем круге: OFF, BASIC или FULL. */
    public static int of(ItemStack helmet) {
        if (!provides(helmet)) {
            return OFF;
        }
        HudMode m = ((IItemHudProvider) helmet.getItem()).getHudMode(helmet);
        return m == null || !m.shouldDisplay() ? OFF : m.hasTooltip() ? FULL : BASIC;
    }

    /** Следующий режим круга. */
    public static int next(int mode) {
        return mode == OFF ? BASIC : mode == BASIC ? FULL : OFF;
    }

    /**
     * Записать режим в шлем (сервер). Режим IC2: 0 выкл., 1 базовый, 2 расширенный. Ключ и тип берутся у уже
     * записанного; если ключа нет, пробуются по очереди, пока getHudMode не вернёт записанное. false — шлем хранит
     * режим по-своему, записать не удалось.
     */
    public static boolean set(ItemStack helmet, int mode) {
        if (!provides(helmet)) {
            return false;
        }
        int id = mode == OFF ? HudMode.DISABLED.getID() : mode == BASIC ? HudMode.BASIC.getID() : HudMode.EXTENDED.getID();
        NBTTagCompound tag = helmet.getTagCompound();
        if (tag == null) {
            tag = new NBTTagCompound();
            helmet.setTagCompound(tag);
        }
        for (String key : KEYS) {
            if (tag.hasKey(key)) {
                write(tag, key, tag.getTagId(key), id);
                if (of(helmet) == mode) {
                    return true;
                }
            }
        }
        for (String key : KEYS) {
            for (int type : new int[]{Constants.NBT.TAG_SHORT, Constants.NBT.TAG_BYTE}) {
                boolean had = tag.hasKey(key);
                write(tag, key, type, id);
                if (of(helmet) == mode) {
                    return true;
                }
                if (!had) {
                    tag.removeTag(key);
                }
            }
        }
        MatterRebirth.LOG.warn("HUD mode: {} keeps its HUD mode in an unknown way, mode not changed", helmet.getItem().getRegistryName());
        return false;
    }

    private static void write(NBTTagCompound tag, String key, int type, int id) {
        if (type == Constants.NBT.TAG_BYTE) {
            tag.setByte(key, (byte) id);
        } else if (type == Constants.NBT.TAG_INT) {
            tag.setInteger(key, id);
        } else {
            tag.setShort(key, (short) id);
        }
    }

    /** Короткое нажатие клавиши HUD (пакет с клиента): следующий режим и строка над панелью предметов. */
    public static void cycle(EntityPlayer player) {
        ItemStack helmet = hudHelmet(player);
        if (helmet.isEmpty()) {
            return;
        }
        int mode = next(of(helmet));
        if (set(helmet, mode)) {
            player.sendStatusMessage(new TextComponentTranslation("matterrebirth.hud.mode." + (mode == OFF ? "off" : mode == BASIC ? "basic" : "full")), true);
        }
    }
}
