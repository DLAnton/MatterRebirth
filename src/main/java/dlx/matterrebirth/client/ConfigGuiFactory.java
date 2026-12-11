package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.init.MRConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraftforge.common.config.ConfigElement;
import net.minecraftforge.fml.client.IModGuiFactory;
import net.minecraftforge.fml.client.config.GuiConfig;
import net.minecraftforge.fml.client.config.IConfigElement;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * Экран настроек мода со своим порядком разделов (Антон 05.12: «Отладку в самый конец списка»). Стандартный экран Forge
 * для @Config сортирует разделы по алфавиту перевода, поэтому собираем те же элементы сами: Общие, Баланс, HUD,
 * Производительность, Отладка. Сохранение то же — событие изменения настроек, MRConfig.Events синхронизирует.
 */
public class ConfigGuiFactory implements IModGuiFactory {

    /** Порядок разделов по именам категорий в файле; незнакомый раздел — перед отладкой. */
    private static final List<String> ORDER = Arrays.asList("general", "balance", "client", "sound", "performance");
    private static final String LAST = "debug";

    @Override
    public void initialize(Minecraft mc) {
    }

    @Override
    public boolean hasConfigGui() {
        return true;
    }

    @Override
    public GuiScreen createConfigGui(GuiScreen parent) {
        return new GuiConfig(parent, elements(), MatterRebirth.MOD_ID, false, false, MatterRebirth.MOD_NAME);
    }

    /** Разделы в нашем порядке (и для автотеста HudTest). */
    static List<IConfigElement> elements() {
        List<IConfigElement> elements = new ArrayList<>(ConfigElement.from(MRConfig.class).getChildElements());
        elements.sort(Comparator.comparingInt(ConfigGuiFactory::rank));
        return elements;
    }

    private static int rank(IConfigElement e) {
        if (LAST.equals(e.getName())) {
            return ORDER.size() + 1;
        }
        int i = ORDER.indexOf(e.getName());
        return i < 0 ? ORDER.size() : i;
    }

    @Override
    public Set<RuntimeOptionCategoryElement> runtimeGuiCategories() {
        return null;
    }
}
