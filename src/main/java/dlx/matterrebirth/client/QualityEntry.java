package dlx.matterrebirth.client;

import dlx.matterrebirth.init.MRConfig;
import net.minecraft.client.resources.I18n;
import net.minecraftforge.fml.client.config.GuiConfig;
import net.minecraftforge.fml.client.config.GuiConfigEntries;
import net.minecraftforge.fml.client.config.GuiUtils;
import net.minecraftforge.fml.client.config.IConfigElement;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 5н-11: пункт раздела «Производительность», связанный с пресетом «Качество эффектов» (Антон 08.12). Один класс на три
 * вида пунктов — кнопка, по щелчку перебирающая значения:
 * - сам пресет (effectsQuality): по щелчку пункты пресета в этом же окне сразу встают по нему;
 * - пункт пресета «да/нет» и «Частицы материи» (все / четверть / выкл.): по щелчку пресет в окне становится «Своё»;
 * - «Рябь поля» и «Преломление поля»: при виде поля «Голограмма» серые и недоступны, значение сохраняется.
 * То же самое при сохранении ещё раз сверяет MRConfig.settleQuality (правка файла, пункт вне окна).
 * Свой класс, а не наследник BooleanEntry / CycleValueEntry Forge: им нельзя задать значение извне.
 */
public class QualityEntry extends GuiConfigEntries.ButtonEntry {

    private static final String QUALITY = "effectsQuality", VOLUME = "fieldVolume", PARTICLES = "matterParticles";

    /** Значения по кругу (как их пишет файл настроек) и номера: до правки, по умолчанию, сейчас. */
    private final String[] values;
    private final int before, def;
    private int now;
    private final boolean bool;

    public QualityEntry(GuiConfig owningScreen, GuiConfigEntries owningEntryList, IConfigElement configElement) {
        super(owningScreen, owningEntryList, configElement);
        String name = configElement.getName();
        String cur = String.valueOf(configElement.get()), d = String.valueOf(configElement.getDefault());
        List<String> v = new ArrayList<>();
        if (QUALITY.equals(name)) {
            for (MRConfig.EffectsQuality q : MRConfig.EffectsQuality.values()) {
                v.add(q.name());
            }
            bool = false;
        } else if (PARTICLES.equals(name)) {
            v.addAll(Arrays.asList("100", "25", "0"));
            bool = false;
        } else {
            v.addAll(Arrays.asList("true", "false"));
            bool = true;
        }
        if (!v.contains(cur)) {
            v.add(0, cur); // значение вне круга (частицы 400 % из файла): остаётся, пока его не сменили
        }
        if (!v.contains(d)) {
            v.add(d);
        }
        values = v.toArray(new String[0]);
        before = now = v.indexOf(cur);
        def = v.indexOf(d);
        updateValueButtonText();
    }

    private String name() {
        return configElement.getName();
    }

    @Override
    public void updateValueButtonText() {
        if (values == null) {
            return; // вызов из конструктора родителя, значения ещё не собраны
        }
        String v = values[now];
        if (VOLUME.equals(name())) { // «Вид поля удержания»: Объёмное / Голограмма
            btnValue.displayString = I18n.format("matterrebirth.config.field." + ("true".equals(v) ? "volume" : "hologram"));
        } else if (bool) {
            btnValue.displayString = I18n.format(v);
            btnValue.packedFGColour = GuiUtils.getColorCode("true".equals(v) ? '2' : '4', true);
        } else if (QUALITY.equals(name())) {
            btnValue.displayString = I18n.format("matterrebirth.config.quality." + v.toLowerCase(java.util.Locale.ROOT));
        } else {
            String key = "matterrebirth.config.particles." + v;
            btnValue.displayString = I18n.hasKey(key) ? I18n.format(key) : v + " %";
        }
    }

    /** Недоступен: «Рябь поля» и «Преломление поля», пока в этом же окне вид поля — «Голограмма». */
    @Override
    public boolean enabled() {
        if (!super.enabled()) {
            return false;
        }
        String n = name();
        if ("fieldRipple".equals(n) || "fieldLens".equals(n)) {
            QualityEntry vol = find(VOLUME);
            return vol == null || "true".equals(vol.values[vol.now]);
        }
        return true;
    }

    private QualityEntry find(String name) {
        for (GuiConfigEntries.IConfigEntry e : owningEntryList.listEntries) {
            if (e instanceof QualityEntry && name.equals(e.getName())) {
                return (QualityEntry) e;
            }
        }
        return null;
    }

    private void show(String value) {
        for (int i = 0; i < values.length; i++) {
            if (values[i].equals(value)) {
                now = i;
                updateValueButtonText();
                return;
            }
        }
    }

    @Override
    public void valueButtonPressed(int slotIndex) {
        if (!enabled()) {
            return;
        }
        now = (now + 1) % values.length;
        changed();
    }

    /** Значение сменили в окне: пресет расставляет свои пункты, правка пункта пресета включает «Своё». */
    private void changed() {
        updateValueButtonText();
        if (QUALITY.equals(name())) {
            MRConfig.EffectsQuality q;
            try {
                q = MRConfig.EffectsQuality.valueOf(values[now]);
            } catch (IllegalArgumentException e) {
                return;
            }
            for (GuiConfigEntries.IConfigEntry e : owningEntryList.listEntries) {
                Object v = e instanceof QualityEntry ? MRConfig.presetValue(q, e.getName()) : null;
                if (v != null) {
                    ((QualityEntry) e).show(String.valueOf(v));
                }
            }
        } else if (MRConfig.inPreset(name())) {
            QualityEntry q = find(QUALITY);
            if (q != null) {
                q.show(MRConfig.EffectsQuality.CUSTOM.name());
            }
        }
    }

    @Override
    public boolean isDefault() {
        return now == def;
    }

    @Override
    public void setToDefault() {
        if (enabled() && now != def) {
            now = def;
            changed();
        }
    }

    @Override
    public boolean isChanged() {
        return now != before;
    }

    @Override
    public void undoChanges() {
        // без changed(): «Отменить» возвращает каждый пункт к значению до правки, пресет в том числе
        now = before;
        updateValueButtonText();
    }

    @Override
    public boolean saveConfigElement() {
        // и недоступный (серый) пункт пишется: его мог выставить пресет; сам игрок серый пункт сменить не может
        if (super.enabled() && isChanged()) {
            configElement.set(values[now]);
            return configElement.requiresMcRestart();
        }
        return false;
    }

    @Override
    public Object getCurrentValue() {
        return values[now];
    }

    @Override
    public Object[] getCurrentValues() {
        return new Object[]{getCurrentValue()};
    }
}
