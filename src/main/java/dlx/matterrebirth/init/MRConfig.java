package dlx.matterrebirth.init;

import dlx.matterrebirth.MatterRebirth;
import net.minecraftforge.common.config.Config;
import net.minecraftforge.common.config.ConfigCategory;
import net.minecraftforge.common.config.Configuration;
import net.minecraftforge.common.config.ConfigManager;
import net.minecraftforge.fml.client.event.ConfigChangedEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;

/**
 * Настройки мода (config/matterrebirth.cfg). Окно настроек Forge строится по этому классу само:
 * Моды → Matter Rebirth → Настроить. Подписи и подсказки берутся из lang-файлов.
 * Все числа стартовые (итоговый концепт 05.11.2026), уточняются при игре.
 */
@Config(modid = MatterRebirth.MOD_ID)
@Config.LangKey("matterrebirth.config.title")
public class MRConfig {

    @Config.Name("general")
    @Config.LangKey("matterrebirth.config.general")
    public static final General GENERAL = new General();

    @Config.Name("balance")
    @Config.LangKey("matterrebirth.config.balance")
    public static final Balance BALANCE = new Balance();

    // в игре — «HUD» (Антон 05.12: раздел только про HUD шлема); имя «client» в файле прежнее, чтобы значения не терялись
    @Config.Name("client")
    @Config.LangKey("matterrebirth.config.client")
    public static final Client CLIENT = new Client();

    // звуки машины (Антон 06.12)
    @Config.Name("sound")
    @Config.LangKey("matterrebirth.config.sound")
    public static final Sound SOUND = new Sound();

    // Антон 23.11: всё, что заметно нагружает отрисовку, в одном разделе — игрок на слабом ПК выключает сам
    @Config.Name("performance")
    @Config.LangKey("matterrebirth.config.performance")
    public static final Performance PERFORMANCE = new Performance();

    @Config.Name("debug")
    @Config.LangKey("matterrebirth.config.debug")
    public static final Debug DEBUG = new Debug();

    /**
     * 5н-11 (Антон 08.12, раскадровка v7): пресеты «Качество эффектов». POTATO — колба закрыта ламелями, внутри ничего
     * не рисуется; LOW — то же, но колба открыта; MEDIUM — воксели, четверть частиц, объёмное поле с рябью без
     * преломления; HIGH — всё; CUSTOM — пункты выставлены вручную (включается сам при правке любого пункта пресета).
     */
    public enum EffectsQuality { POTATO, LOW, MEDIUM, HIGH, CUSTOM }

    /** Пункты пресета: воксели, частицы %, объёмное поле, рябь, преломление, развёртывание. Рябь и преломление при виде «Голограмма» не действуют — пресет их не трогает. */
    private static final Object[][] PRESETS = {
            /* POTATO */ {false, 0, false, null, null, false},
            /* LOW    */ {false, 0, false, null, null, false},
            /* MEDIUM */ {true, 25, true, true, false, true},
            /* HIGH   */ {true, 100, true, true, true, true}};

    /** Значение пункта name в пресете q: Boolean, Integer или null — пресет пункт не задаёт (или q — «Своё»). */
    public static Object presetValue(EffectsQuality q, String name) {
        int i = "cloneDissolve".equals(name) ? 0 : "matterParticles".equals(name) ? 1 : "fieldVolume".equals(name) ? 2
                : "fieldRipple".equals(name) ? 3 : "fieldLens".equals(name) ? 4 : "deployAnimation".equals(name) ? 5 : -1;
        return i < 0 || q == null || q == EffectsQuality.CUSTOM ? null : PRESETS[q.ordinal()][i];
    }

    /** Входит ли пункт в пресеты (его правка вручную включает «Своё»). */
    public static boolean inPreset(String name) {
        return presetValue(EffectsQuality.HIGH, name) != null;
    }

    private static Object[] presetItems(Performance p) {
        return new Object[]{p.cloneDissolve, p.matterParticles, p.fieldVolume, p.fieldRipple, p.fieldLens, p.deployAnimation};
    }

    /** Совпадают ли пункты настроек с пресетом q. */
    public static boolean matches(EffectsQuality q) {
        if (q == EffectsQuality.CUSTOM) {
            return true;
        }
        Object[] want = PRESETS[q.ordinal()], have = presetItems(PERFORMANCE);
        for (int i = 0; i < want.length; i++) {
            if (want[i] != null && !want[i].equals(have[i])) {
                return false;
            }
        }
        return true;
    }

    /** Выставить пункты по пресету q (поля; в файл — ConfigManager.sync). */
    public static void applyPreset(EffectsQuality q) {
        if (q == EffectsQuality.CUSTOM) {
            return;
        }
        Object[] v = PRESETS[q.ordinal()];
        Performance p = PERFORMANCE;
        p.cloneDissolve = (Boolean) v[0];
        p.matterParticles = (Integer) v[1];
        p.fieldVolume = (Boolean) v[2];
        if (v[3] != null) {
            p.fieldRipple = (Boolean) v[3];
        }
        if (v[4] != null) {
            p.fieldLens = (Boolean) v[4];
        }
        p.deployAnimation = (Boolean) v[5];
    }

    /** Пресет, с которым настройки сверялись в прошлый раз (null — ещё не сверялись). */
    private static EffectsQuality lastQuality;

    /**
     * Сверить пресет с пунктами (после загрузки и после каждого сохранения настроек): пресет сменили — пункты встают по
     * нему; пресет тот же, а пункты с ним расходятся (правка вручную, в окне или в файле) — пресет становится «Своё».
     * true — поля изменены, их надо записать в файл.
     */
    public static boolean settleQuality() {
        EffectsQuality q = PERFORMANCE.effectsQuality;
        boolean changed = false;
        if (q != EffectsQuality.CUSTOM && !matches(q)) {
            if (lastQuality != null && q != lastQuality) {
                applyPreset(q);
            } else {
                PERFORMANCE.effectsQuality = EffectsQuality.CUSTOM;
            }
            changed = true;
        }
        lastQuality = PERFORMANCE.effectsQuality;
        return changed;
    }

    /**
     * Записать пресет и его пункты из полей в файл настроек. Прямо в свойства файла, а не через ConfigManager.sync: тот
     * при расхождении поля и свойства, изменённого окном настроек, берёт свойство — и вернул бы поля назад.
     */
    public static void storeQuality() {
        Configuration cfg = file();
        String cat = "general.performance"; // @Config кладёт группы внутрь категории general
        if (cfg == null || !cfg.hasCategory(cat)) {
            return;
        }
        ConfigCategory c = cfg.getCategory(cat);
        Performance p = PERFORMANCE;
        String[] names = {"effectsQuality", "cloneDissolve", "matterParticles", "fieldVolume", "fieldRipple", "fieldLens", "deployAnimation"};
        Object[] values = {p.effectsQuality.name(), p.cloneDissolve, p.matterParticles, p.fieldVolume, p.fieldRipple, p.fieldLens, p.deployAnimation};
        for (int i = 0; i < names.length; i++) {
            net.minecraftforge.common.config.Property pr = c.get(names[i]);
            if (pr == null) {
                continue;
            }
            if (values[i] instanceof Boolean) {
                pr.set((Boolean) values[i]);
            } else if (values[i] instanceof Integer) {
                pr.set((Integer) values[i]);
            } else {
                pr.set(String.valueOf(values[i]));
            }
        }
        cfg.save();
    }

    /** Potato: колба закрыта ламелями, внутри машины ничего не рисуется. */
    public static boolean potato() {
        return PERFORMANCE.effectsQuality == EffectsQuality.POTATO;
    }

    public static class Performance {

        // 5н-11: пресет качества эффектов; пункты ниже, входящие в пресет, выставляются по нему
        @Config.Name("effectsQuality")
        @Config.LangKey("matterrebirth.config.performance.effectsQuality")
        @Config.Comment("Effects quality preset. POTATO: the chamber is closed with slats, nothing is drawn inside. LOW: the same effects, the chamber is open. MEDIUM: voxel growth and dissolve, a quarter of the matter particles, volumetric field with ripples, no refraction. HIGH: everything. CUSTOM: set by hand (turns on by itself when an option of the preset is changed).")
        public EffectsQuality effectsQuality = EffectsQuality.HIGH;

        // без неё клон, проекторы и лучи в проход теней шейдера не рисуются (RenderReplicator); машина и колба отбрасывают тень всегда
        @Config.Name("cloneShadows")
        @Config.LangKey("matterrebirth.config.performance.cloneShadows")
        @Config.Comment("With a shader pack, the clone and the laser projectors also cast shadows (drawn into the shadow pass, about twice the render time of the machine). Only for machines within 12 blocks.")
        public boolean cloneShadows = false;

        // 5з: лазерные проекторы в камере (Антон 21.11); выключены — проекторы стоят в гнёздах, лучей нет
        @Config.Name("laserProjectors")
        @Config.LangKey("matterrebirth.config.performance.laserProjectors")
        @Config.Comment("Laser projectors in the clone replicator chamber: they slide out while the clone grows and trace the growth line. Turn off to keep them docked.")
        public boolean laserProjectors = true;

        // выключена — слой открывается ровным срезом волны, без светодиодов печати и свечения кромки (CloneRenderer.lite)
        @Config.Name("ledPrint")
        @Config.LangKey("matterrebirth.config.performance.ledPrint")
        @Config.Comment("The growing layer is printed with glowing LEDs and a lit edge. Off: the layer appears with a plain moving cut.")
        public boolean ledPrint = true;

        // 5к–5м: голограмма-контур во время печати и сетчатая волна по фронту (Антон 30.11: в «Производительность»);
        // дальше detailDistance — контур без сетки
        @Config.Name("hologram")
        @Config.LangKey("matterrebirth.config.performance.hologram")
        @Config.Comment("While the clone is printed, a faint hologram outline of the body in the color of the rings, with a grid wave following the print front (the grid is drawn up to detailDistance). Off: no hologram.")
        public boolean hologram = true;

        // 5н-5: поле удержания — цельная оболочка вокруг тела (Антон 07.12 «Отлично!»); выкл. — прежний контур с сеткой
        // (в пресетах качества 5н-12 — вид поля «Голограмма»)
        @Config.Name("fieldVolume")
        @Config.LangKey("matterrebirth.config.performance.fieldVolume")
        @Config.Comment("The holding field around the growing body is drawn as a volumetric shell: almost invisible head-on, with an iridescent rim; it forms from the emitters, collapses with a torn front when the power is lost and lets the finished clone go. Off: the plain outline with a grid wave. Needs 'Holding field while printing' on; not drawn beyond the detail distance.")
        public boolean fieldVolume = true;

        @Config.Name("fieldRipple")
        @Config.LangKey("matterrebirth.config.performance.fieldRipple")
        @Config.Comment("Volumetric holding field only: rings of ripples run over the field from the points where the laser beams and matter particles pierce it. Off: the field is calm.")
        public boolean fieldRipple = true;

        // 5н-7 (пробник): преломление рисуется по готовому кадру после мира — см. client/FieldLens
        @Config.Name("fieldLens")
        @Config.LangKey("matterrebirth.config.performance.fieldLens")
        @Config.Comment("Volumetric holding field only: the field bends the picture behind it like a lens - along the edge while it forms, collapses or lets the clone go, in the waves of the destructor field and in the ripples. Off: the field only glows.")
        public boolean fieldLens = true;

        // дальше этого расстояния: готовая часть ровным срезом, без светодиодов и лучей; 0 — подробно всегда
        @Config.Name("detailDistance")
        @Config.LangKey("matterrebirth.config.performance.detailDistance")
        @Config.Comment("Distance in blocks up to which the clone print is drawn in full detail (LEDs, lit edge, laser beams). Farther away only the plain cut is drawn. 0 = always in full detail.")
        @Config.RangeInt(min = 0, max = 256)
        public int detailDistance = 32;

        // 5и: развёртывание машины при сборке (раскадровка «Рождение клона», Антон 29.11); выключена — сразу собранная
        @Config.Name("deployAnimation")
        @Config.LangKey("matterrebirth.config.performance.deployAnimation")
        @Config.Comment("When the clone replicator is assembled, it unfolds for 6 seconds: slats fold into the casing and uncover the glass, contacts and lamps light up. Off: the machine appears assembled at once.")
        public boolean deployAnimation = true;

        // 5н (Антон 06.12): откат и распад погибшего вокселями рельефным фронтом, снятое уходит светящейся пылью в излучатели;
        // ресурсоёмко — в «Производительность»; выключено — как раньше: ровный срез с переливом, без пыли
        @Config.Name("cloneDissolve")
        @Config.LangKey("matterrebirth.config.performance.cloneDissolve")
        @Config.Comment("When the clone loses its layers (rollback without power) or a dead clone decays, the body leaves voxel by voxel along an uneven front, and the voxels fly as glowing dust into the emitters (drawn up to detailDistance). Off: a plain shimmering cut, no dust.")
        public boolean cloneDissolve = true;

        // 5н-4 (12.12): сколько частиц материи летит при росте клона; 100 % — число частиц раскадровки v7 на стадию
        @Config.Name("matterParticles")
        @Config.LangKey("matterrebirth.config.performance.matterParticles")
        @Config.Comment("How many matter particles fly from the emitters while the clone grows, in percent (needs cloneDissolve). 100 = the designed amount, 25 = a quarter, 0 = none; more than 100 gives a denser cloud and costs more frame time.")
        @Config.RangeInt(min = 0, max = 800)
        public int matterParticles = 100;

        // ореол колец рисует отрисовщик машины; с шейдерами может выглядеть иначе — тогда выключить (Антон 08.11);
        // из «Внешнего вида» в «Производительность» (Антон 05.12)
        @Config.Name("ringGlow")
        @Config.LangKey("matterrebirth.config.performance.ringGlow")
        @Config.Comment("Soft colored glow around the clone replicator's floor and emitter rings. Turn it off if it looks wrong with a shader pack; the rings keep their color.")
        public boolean ringGlow = true;

        // линзы излучателей пола и потолка (Антон 18.12): живая линза — client/EmitterLens; выключено или дальше
        // detailDistance — неподвижная картинка линзы в текстуре плиты
        @Config.Name("emitterLens")
        @Config.LangKey("matterrebirth.config.performance.emitterLens")
        @Config.Comment("The emitters on the floor and the ceiling of the clone replicator's chamber are living lenses: the light inside flows and the lens refracts what is under it as the camera moves. Off: a still picture of the lens.")
        public boolean emitterLens = true;

        // не рисовать нутро машины, которого камера не видит (Антон 18.12): за глухой задней стенкой и закрытое блоками
        // (запрос видимости видеокартой) — client/MachineCull
        @Config.Name("skipHidden")
        @Config.LangKey("matterrebirth.config.performance.skipHidden")
        @Config.Comment("Do not draw the inside of a clone replicator the camera cannot see: from behind its blind back wall, or when the machine is covered by blocks (checked by the video card, the answer comes a frame later).")
        public boolean skipHidden = true;
    }

    public static class Client {

        // 6д-3 общий HUD шлема (Антон 30.11): выкл. — IC2 рисует свой HUD, наша строка «Нейросвязь» отдельно
        @Config.Name("unifiedHud")
        @Config.LangKey("matterrebirth.config.client.unifiedHud")
        @Config.Comment("Draw the helmet HUD (armor, Neural Link row, item in hand) in the Matter Rebirth style instead of the IC2 HUD. Off: IC2 draws its own HUD and the Neural Link row is placed separately.")
        public boolean unifiedHud = true;

        // шаг 5 (Антон 05.12): к релизу два пресета облика — Glass и Minecraft
        @Config.Name("hudPreset")
        @Config.LangKey("matterrebirth.config.client.hudPreset")
        @Config.Comment("Look of the helmet HUD, clone alerts and the full-screen Neural Link: GLASS (tinted glass, rounded) or MINECRAFT (made of the game's own parts: hotbar slots, scoreboard, boss bars, advancement toasts).")
        public HudPreset hudPreset = HudPreset.GLASS;

        // шаг 5 (Антон 05.12): свой масштаб HUD обязателен, плюс «Авто» по масштабу интерфейса игры
        @Config.Name("hudScale")
        @Config.LangKey("matterrebirth.config.client.hudScale")
        @Config.Comment("Scale of the helmet HUD and clone alerts: 0 = Auto (same as the game's GUI scale); 1, 2, 3, 4... = screen pixels per HUD pixel, independent of the game (capped at what fits the screen, as the game does). The full-screen Neural Link uses the game's GUI scale.")
        @Config.RangeInt(min = 0, max = 10)
        public int hudScale = 0;

        @Config.Name("hudSide")
        @Config.LangKey("matterrebirth.config.client.hudSide")
        @Config.Comment("Screen side of the helmet HUD column.")
        public HudSide hudSide = HudSide.LEFT;

        @Config.Name("hudOffsetX")
        @Config.LangKey("matterrebirth.config.client.hudOffsetX")
        @Config.Comment("Shift of the helmet HUD column from its screen edge, HUD pixels (to make room for other mods).")
        @Config.RangeInt(min = 0, max = 400)
        public int hudOffsetX = 0;

        @Config.Name("hudOffsetY")
        @Config.LangKey("matterrebirth.config.client.hudOffsetY")
        @Config.Comment("Shift of the helmet HUD column down from the top of the screen, HUD pixels.")
        @Config.RangeInt(min = 0, max = 400)
        public int hudOffsetY = 0;

        @Config.Name("panelPosition")
        @Config.LangKey("matterrebirth.config.client.panelPosition")
        @Config.Comment("Where the Neural Link row goes when the HUD is not unified with IC2: left under the IC2 HUD (follows its height), top right (under the potion icons), bottom right, or a custom place (panelX, panelY).")
        public PanelPosition panelPosition = PanelPosition.UNDER_IC2;

        @Config.Name("panelX")
        @Config.LangKey("matterrebirth.config.client.panelX")
        @Config.Comment("Custom place of the Neural Link row across the screen, %: 0 at the left edge, 100 at the right edge. The row never leaves the screen.")
        @Config.RangeInt(min = 0, max = 100)
        public int panelX = 100;

        @Config.Name("panelY")
        @Config.LangKey("matterrebirth.config.client.panelY")
        @Config.Comment("Custom place of the Neural Link row down the screen, %: 0 at the top, 100 at the bottom.")
        @Config.RangeInt(min = 0, max = 100)
        public int panelY = 30;

        // 6д-3 уведомления (Антон 17.11 и 30.11): место по углам («внизу слева» убрано — там чат), время показа
        @Config.Name("alertPosition")
        @Config.LangKey("matterrebirth.config.client.alertPosition")
        @Config.Comment("Where clone alerts appear: top left, top center, top right or bottom right. The cards keep clear of the helmet HUD, boss bars, potion icons, the hotbar and the Hwyla tooltip.")
        public AlertPosition alertPosition = AlertPosition.TOP_CENTER;

        @Config.Name("alertSeconds")
        @Config.LangKey("matterrebirth.config.client.alertSeconds")
        @Config.Comment("How long a clone alert stays on screen, seconds.")
        @Config.RangeInt(min = 2, max = 15)
        public int alertSeconds = 4;

        // 6д-3, шаг 4г (Антон 02.12): удержание клавиши HUD до полноэкранной «Нейросвязи», 0,5–2 с
        @Config.Name("fullscreenHold")
        @Config.LangKey("matterrebirth.config.client.fullscreenHold")
        @Config.Comment("How long to hold the HUD key (in the quantum neural helmet) to open the full-screen Neural Link, seconds. A press shorter than 0.3 s switches the HUD mode as before.")
        @Config.RangeDouble(min = 0.5, max = 2)
        public double fullscreenHold = 1.0;
    }

    public static class Sound {

        // громкость своих звуков машины поверх «Блоков» в настройках звука игры; 0 — звуки машины выключены
        @Config.Name("machineSoundVolume")
        @Config.LangKey("matterrebirth.config.sound.machineSoundVolume")
        @Config.Comment("Volume of the clone replicator sounds (hum, laser crackle, rollback, alarm), %, on top of the game's Blocks volume. 0 turns them off.")
        @Config.RangeInt(min = 0, max = 100)
        public int machineSoundVolume = 100;
    }

    public enum HudPreset { GLASS, MINECRAFT }

    public enum HudSide { LEFT, RIGHT }

    public enum PanelPosition { UNDER_IC2, TOP_RIGHT, BOTTOM_RIGHT, CUSTOM }

    public enum AlertPosition { TOP_LEFT, TOP_CENTER, TOP_RIGHT, BOTTOM_RIGHT }

    public static class General {

        @Config.Name("soulboundEnchantments")
        @Config.LangKey("matterrebirth.config.general.soulboundEnchantments")
        @Config.Comment("Enchantment ids that keep an item with the player on clone transfer.")
        public String[] soulboundEnchantments = {"cofhcore:soulbound"};
    }

    /** Отладка — отдельной группой (Антон 05.12). */
    public static class Debug {

        // отладочный лог для проверок (Антон 14.11): машина пишет в лог игры, что с ней происходит; Claude читает лог
        @Config.Name("debugLog")
        @Config.LangKey("matterrebirth.config.debug.debugLog")
        @Config.Comment("Write what clone replicators do to the game log: state changes, stages, rollback, returned UU-matter, decay, buttons, alarms. Lines start with [MR-debug]. The client also writes [MR-render] lines: what is drawn for the clone, projectors (modes, jerks, beams through the body), the small screen, window layout, draw time. Off for normal play.")
        public boolean debugLog = false;

        // TODO(релиз): ОТЛАДКА — убрать перед выпуском (просьба Антона 07.11). Ускоряет репликатор для проверок отката и т.п.
        @Config.Name("debugReplicatorSpeed")
        @Config.LangKey("matterrebirth.config.debug.debugReplicatorSpeed")
        @Config.Comment("DEBUG, will be removed before release: replicator runs this many of its own ticks per game tick (growth, keeping, rollback). 1 = normal.")
        @Config.RangeInt(min = 1, max = 100)
        public int debugReplicatorSpeed = 1;
    }

    /**
     * Цены клона (5в+, Антон 11.11). Числа сервера; читаются при запуске мира (TileReplicator.loadBalance), поэтому
     * новые значения действуют после перезахода в мир. UU и время делятся по стадиям в постоянной пропорции
     * 20 / 15 / 15 / 15 / 25 / 10 % (нервы, сосуды, органы, скелет, мышцы, кожа).
     */
    public static class Balance {

        // в «Балансе», а не в «Общих» (Антон 05.12); проверяется при сборке машины, уже собранные не трогает
        @Config.Name("maxReplicatorsPerPlayer")
        @Config.LangKey("matterrebirth.config.balance.maxReplicatorsPerPlayer")
        @Config.Comment("Maximum clone replicators per player (each keeps its chunk loaded). 0 = no limit. Checked when a replicator is assembled; machines already built stay.")
        @Config.RangeInt(min = 0, max = 1000)
        public int maxReplicatorsPerPlayer = 0;

        @Config.Name("cloneUu")
        @Config.LangKey("matterrebirth.config.balance.cloneUu")
        @Config.Comment("UU-matter for growing one clone, in mB. Split between the stages 20/15/15/15/25/10 % (nerves, vessels, organs, skeleton, muscles, skin). 16000 is a full replicator tank. Applies after re-entering the world.")
        @Config.RangeInt(min = 500, max = 16000)
        @Config.RequiresWorldRestart
        public int cloneUu = 2000;

        @Config.Name("cloneGrowMinutes")
        @Config.LangKey("matterrebirth.config.balance.cloneGrowMinutes")
        @Config.Comment("Time to grow one clone without overclockers, in minutes. Split between the stages in the same proportion as the UU-matter. Applies after re-entering the world.")
        @Config.RangeInt(min = 5, max = 120)
        @Config.RequiresWorldRestart
        public int cloneGrowMinutes = 20;

        @Config.Name("growEu")
        @Config.LangKey("matterrebirth.config.balance.growEu")
        @Config.Comment("Energy for growth without overclockers, EU/t. The machine takes high voltage (HV, packets up to 512 EU); IC2 transformers raise it. Applies after re-entering the world.")
        @Config.RangeInt(min = 128, max = 2048)
        @Config.RequiresWorldRestart
        public int growEu = 512;

        @Config.Name("holdEu")
        @Config.LangKey("matterrebirth.config.balance.holdEu")
        @Config.Comment("Energy that keeps the grown layers from rolling back while growth stops (pause, no UU-matter, low energy), EU/t. Applies after re-entering the world.")
        @Config.RangeInt(min = 4, max = 512)
        @Config.RequiresWorldRestart
        public int holdEu = 16;

        @Config.Name("lifeEu")
        @Config.LangKey("matterrebirth.config.balance.lifeEu")
        @Config.Comment("Energy that keeps a grown clone alive, EU/t. Applies after re-entering the world.")
        @Config.RangeInt(min = 8, max = 2048)
        @Config.RequiresWorldRestart
        public int lifeEu = 32;

        @Config.Name("lifeUuPerDay")
        @Config.LangKey("matterrebirth.config.balance.lifeUuPerDay")
        @Config.Comment("UU-matter that keeps a grown clone alive, mB per in-game day. Pipes leave 10 days of it in the tank. Applies after re-entering the world.")
        @Config.RangeInt(min = 6, max = 1000)
        @Config.RequiresWorldRestart
        public int lifeUuPerDay = 24;

        // числа концепта в настройках (PLAN стр. 89, Антон 06.12: 1–4 да); пределы узкие — крайние значения остаются игрой
        @Config.Name("refundPercent")
        @Config.LangKey("matterrebirth.config.balance.refundPercent")
        @Config.Comment("Share of the grown clone's UU-matter that returns to the tank when the clone dies, rolls back or is thrown away, %. Applies after re-entering the world.")
        @Config.RangeInt(min = 0, max = 50)
        @Config.RequiresWorldRestart
        public int refundPercent = 25;

        @Config.Name("cloneLifeMinutes")
        @Config.LangKey("matterrebirth.config.balance.cloneLifeMinutes")
        @Config.Comment("How long a grown clone lives without energy or UU-matter, in minutes: its health falls from full to zero in this time (and recovers at the same rate). Applies after re-entering the world.")
        @Config.RangeInt(min = 5, max = 60)
        @Config.RequiresWorldRestart
        public int cloneLifeMinutes = 20;

        @Config.Name("xpKeptSynchronizer")
        @Config.LangKey("matterrebirth.config.balance.xpKeptSynchronizer")
        @Config.Comment("Experience kept on mind transfer with the neuro synchronizer, %. Part of the rest drops as orbs, as on a normal death.")
        @Config.RangeInt(min = 0, max = 100)
        public int xpKeptSynchronizer = 50;

        @Config.Name("xpKeptQuantum")
        @Config.LangKey("matterrebirth.config.balance.xpKeptQuantum")
        @Config.Comment("Experience kept on mind transfer with the quantum neuro helmet, %.")
        @Config.RangeInt(min = 0, max = 100)
        public int xpKeptQuantum = 100;

        @Config.Name("awakeningEffects")
        @Config.LangKey("matterrebirth.config.balance.awakeningEffects")
        @Config.Comment("Length of the awakening effects after mind transfer (blindness, nausea, weakness, slowness, mining fatigue), % of the normal. The quantum neuro helmet halves them.")
        @Config.RangeInt(min = 50, max = 200)
        public int awakeningEffects = 100;

        // в «Балансе», а не в «Общих» (Антон 05.12); действует сразу, без перезахода
        @Config.Name("bloodSampleUu")
        @Config.LangKey("matterrebirth.config.balance.bloodSampleUu")
        @Config.Comment("UU-matter value of a blood sample pattern, in mB. The IC2 Scanner needs it, and the IC2 Replicator charges it for a copy of the sample.")
        @Config.RangeInt(min = 1, max = 1000)
        public int bloodSampleUu = 10;
    }

    /**
     * Убрать из файла настроек строки, которых в моде больше нет (05.12, Антон: в «Внешнем виде» висели laserProjectors и
     * debugCloneShadows без перевода — их давно перенесли в «Производительность», а старые строки Forge сам не удаляет
     * и показывает в окне настроек, хотя они ничего не меняют). Только в своём файле и только неизвестные имена.
     */
    /** Файл настроек мода, как его держит Forge (ConfigManager), или null. Нужен окну настроек: порядок пунктов и свои элементы. */
    public static Configuration file() {
        try {
            java.lang.reflect.Field f = ConfigManager.class.getDeclaredField("CONFIGS");
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.Map<String, Configuration> all = (java.util.Map<String, Configuration>) f.get(null);
            Configuration cfg = null;
            for (Configuration c : all.values()) {
                if (c.getConfigFile() != null && (MatterRebirth.MOD_ID + ".cfg").equals(c.getConfigFile().getName())) {
                    cfg = c;
                }
            }
            return cfg;
        } catch (Throwable e) {
            return null;
        }
    }

    public static void dropStale() {
        try {
            Configuration cfg = file();
            if (cfg == null) {
                return;
            }
            // перенесённые настройки: значение игрока — на новое место (05.12: отладка — в свою группу)
            String[][] moved = {{"general", "debugLog", "debug"}, {"general", "debugReplicatorSpeed", "debug"},
                    {"general", "bloodSampleUu", "balance"},
                    {"client", "ringGlow", "performance"},
                    {"general", "maxReplicatorsPerPlayer", "balance"}};
            java.util.List<String> kept = new java.util.ArrayList<>();
            for (String[] m : moved) {
                String from = "general." + m[0];
                String to = "general." + m[2];
                if (cfg.hasCategory(from) && cfg.getCategory(from).containsKey(m[1]) && cfg.hasCategory(to)
                        && cfg.getCategory(to).containsKey(m[1])) {
                    cfg.getCategory(to).get(m[1]).set(cfg.getCategory(from).get(m[1]).getString());
                    kept.add(m[1] + " = " + cfg.getCategory(from).get(m[1]).getString());
                }
            }
            java.util.List<String> gone = new java.util.ArrayList<>();
            for (java.lang.reflect.Field group : MRConfig.class.getFields()) {
                Config.Name gn = group.getAnnotation(Config.Name.class);
                if (gn == null) {
                    continue;
                }
                String cat = "general." + gn.value(); // @Config кладёт группы внутрь категории general
                if (!cfg.hasCategory(cat)) {
                    continue;
                }
                java.util.Set<String> known = new java.util.HashSet<>();
                for (java.lang.reflect.Field opt : group.getType().getFields()) {
                    Config.Name on = opt.getAnnotation(Config.Name.class);
                    known.add(on != null ? on.value() : opt.getName());
                }
                ConfigCategory c = cfg.getCategory(cat);
                for (String key : new java.util.ArrayList<>(c.keySet())) {
                    if (!known.contains(key)) {
                        c.remove(key);
                        gone.add(gn.value() + "." + key);
                    }
                }
            }
            if (!gone.isEmpty()) {
                cfg.save();
                MatterRebirth.LOG.info("Config: removed entries the mod no longer has: {}; moved with their values: {}", gone, kept);
                ConfigManager.sync(MatterRebirth.MOD_ID, Config.Type.INSTANCE); // перенесённые значения — в поля
            }
        } catch (Throwable e) {
            MatterRebirth.LOG.warn("Config: could not check for stale entries ({})", e.toString());
        }
    }

    @Mod.EventBusSubscriber(modid = MatterRebirth.MOD_ID)
    public static class Events {

        @SubscribeEvent
        public static void onConfigChanged(ConfigChangedEvent.OnConfigChangedEvent event) {
            if (MatterRebirth.MOD_ID.equals(event.getModID())) {
                ConfigManager.sync(MatterRebirth.MOD_ID, Config.Type.INSTANCE);
                if (settleQuality()) { // 5н-11: пресет ↔ пункты; изменённые поля — в файл
                    storeQuality();
                }
            }
        }
    }
}
