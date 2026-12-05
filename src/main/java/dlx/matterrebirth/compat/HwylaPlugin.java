package dlx.matterrebirth.compat;

import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.init.MRContent;
import mcp.mobius.waila.api.IWailaConfigHandler;
import mcp.mobius.waila.api.IWailaDataAccessor;
import mcp.mobius.waila.api.IWailaDataProvider;
import mcp.mobius.waila.api.IWailaPlugin;
import mcp.mobius.waila.api.IWailaRegistrar;
import mcp.mobius.waila.api.WailaPlugin;
import net.minecraft.item.ItemStack;
import net.minecraft.util.text.TextComponentTranslation;

/**
 * Подсказка Hwyla над собранной машиной (Антон 05.12): «Репликатор клонов», а не «Конструкционный блок репликатора».
 * Своего предмета у машины нет (её собирают из двух конструкционных блоков, и колёсико мыши в творческом режиме даёт
 * конструкционный блок — getPickBlock), поэтому Hwyla показывала имя этого блока. Здесь для подсказки — тот же значок, но
 * с именем машины. Класс находит и загружает сама Hwyla (аннотация WailaPlugin), без неё он не загружается.
 */
@WailaPlugin
public class HwylaPlugin implements IWailaPlugin, IWailaDataProvider {

    @Override
    public void register(IWailaRegistrar registrar) {
        registrar.registerStackProvider(this, BlockReplicator.class);
    }

    @Override
    public ItemStack getWailaStack(IWailaDataAccessor accessor, IWailaConfigHandler config) {
        ItemStack stack = new ItemStack(MRContent.replicatorCasing);
        // перевод — на стороне клиента, на языке игрока
        stack.setStackDisplayName(new TextComponentTranslation("tile.matterrebirth.replicator.name").getUnformattedText());
        return stack;
    }
}
