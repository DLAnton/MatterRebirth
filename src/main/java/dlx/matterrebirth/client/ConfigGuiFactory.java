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
        quality();
        List<IConfigElement> elements = new ArrayList<>(ConfigElement.from(MRConfig.class).getChildElements());
        elements.sort(Comparator.comparingInt(ConfigGuiFactory::rank));
        return elements;
    }

    /**
     * 5н-11: порядок пунктов «Производительности» (пресет первым, за ним его пункты, потом остальные — иначе Forge ставит
     * по алфавиту имён) и свой элемент окна QualityEntry для пресета и его пунктов. Ставится на свойства файла настроек
     * перед каждым открытием окна; не вышло — окно остаётся обычным, пресет сверяется при сохранении.
     */
    private static final List<String> PERFORMANCE_ORDER = Arrays.asList("effectsQuality", "cloneDissolve", "matterParticles",
            "hologram", "fieldVolume", "fieldRipple", "fieldLens", "deployAnimation", "laserProjectors", "ledPrint",
            "ringGlow", "emitterLens", "cloneShadows", "skipHidden", "detailDistance");
    private static final List<String> QUALITY_ENTRIES = Arrays.asList("effectsQuality", "cloneDissolve", "matterParticles",
            "fieldVolume", "fieldRipple", "fieldLens", "deployAnimation");

    private static void quality() {
        try {
            net.minecraftforge.common.config.Configuration cfg = MRConfig.file();
            String cat = "general.performance";
            if (cfg == null || !cfg.hasCategory(cat)) {
                return;
            }
            net.minecraftforge.common.config.ConfigCategory c = cfg.getCategory(cat);
            List<String> order = new ArrayList<>();
            for (String n : PERFORMANCE_ORDER) {
                if (c.containsKey(n)) {
                    order.add(n);
                }
            }
            for (String n : c.keySet()) { // пункт, которого нет в списке порядка, — в конец
                if (!order.contains(n)) {
                    order.add(n);
                }
            }
            c.setPropertyOrder(order);
            for (String n : QUALITY_ENTRIES) {
                net.minecraftforge.common.config.Property p = c.get(n);
                if (p != null) {
                    p.setConfigEntryClass(QualityEntry.class);
                }
            }
        } catch (Throwable t) {
            MatterRebirth.LOG.warn("Config screen: could not set up the effects quality entries ({})", t.toString());
        }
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
