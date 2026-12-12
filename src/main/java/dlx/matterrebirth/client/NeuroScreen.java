package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.hud.HudModes;
import dlx.matterrebirth.item.NeuroLink;
import dlx.matterrebirth.network.CloneListMessage;
import dlx.matterrebirth.network.MRNetwork;
import dlx.matterrebirth.network.NeuroInfoMessage;
import dlx.matterrebirth.network.NeuroViewMessage;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.resources.I18n;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.input.Mouse;
import org.lwjgl.opengl.GL11;

import javax.annotation.Nullable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Полноэкранная «Нейросвязь» (6д-3, шаг 4; решения Антона 01.12 и 04.12, раскадровка panel-svedeniy.html). Открывается
 * удержанием клавиши HUD (HudKey). Шаг 4а: шапка; список клонов в столбцах одной ширины (около 200 пикселей
 * интерфейса, сколько влезает), группы — в подписях, как в Проводнике (щелчок — свернуть, ПКМ — только эта группа, ещё
 * раз ПКМ — все); крайний правый столбец — панель сводки; прокрутка колесом. Единая сетка: зазор 5 между всеми
 * блоками, поля экрана 10. Размеры — из раскадровки (там 4 экранных пикселя на пиксель интерфейса).
 * Шаг 4б: щелчок по карточке выбирает клон (рамка цвета состояния), панель показывает «Сведения о клоне» вместо сводки;
 * снять выбор — крестик, повторный щелчок или первый Esc (второй Esc закрывает экран). Пока экран открыт, сервер раз в
 * секунду присылает сводку (энергия, UU, время до готовности) и сведения о выбранном (NeuroViewMessage, NeuroInfoMessage).
 * Влезает один столбец — сведения въезжают справа поверх притемнённого списка. Только чтение (Антон 04.12).
 * Шаг 4в: нить выбора — от правого края карточки по зазорам к дорожке между списком и панелью, оттуда ветки в цветные
 * полоски разделов, разделы прорастают слева направо, один белый импульс; другая карточка — волна нового цвета по
 * дорожке; снять выбор — всё втягивается, сводка прорастает. Панель прокручивается отдельно (шапка сведений закреплена,
 * полоса в правом поле), полоса списка видна, пока он едет; края растворяются (FadeLayer); выбранная карточка за краем —
 * метка ▲▼, щелчок возвращает к ней.
 * Шаг 4г: разворот (раскадровка otkrytie-polnoekrannogo.html, около 2 с): броня и предмет (в раздельном режиме — HUD
 * IC2) улетают за левый край, мир размывается и притемняется, стекло строки «Нейросвязь» перетекает в шапку, надпись
 * переезжает в заголовок, ядра мест по дугам летят к ядрам подписей своих групп, от них прорастают черта подписи и
 * карточки группы со светящейся кромкой, справа прорастает сводка. Esc — то же в обратном порядке в 1,5 раза быстрее,
 * потом экран закрывается и строку снова рисует HUD.
 */
@SideOnly(Side.CLIENT)
@Mod.EventBusSubscriber(modid = MatterRebirth.MOD_ID, value = Side.CLIENT)
public class NeuroScreen extends GuiScreen {

    static final float M = 10;
    static final float GAP = 5;
    static final float HEAD_H = 21;
    /** Подпись группы: строка 9 (ядро 8) и 2,5 до карточек. */
    static final float LABEL = 11.5F;
    static final float CARD_H = 26.5F;
    static final float COL_W = 203.5F;
    private static final float R = 5;
    /** Прокрутка за щелчок колеса (Антон 04.12). */
    private static final float WHEEL = 32;
    private static final float ROW = 8.5F;
    /** Яркость полоски раздела сведений без причины беды (не ниже 0,11 — порог отсечения прозрачности). */
    private static final float CALM_STRIPE = 0.35F;
    /** Совет «подайте на вход» при перегрузке — только до IV (8192 EU/t), выше трансформаторов IC2 нет. */
    private static final long OVERLOAD_INPUT_MAX = 8192;

    private static final ResourceLocation ANCHOR = new ResourceLocation(MatterRebirth.MOD_ID, "textures/items/dimensional_anchor.png");
    private static final ResourceLocation ICONS = new ResourceLocation("textures/gui/icons.png");
    private static final int WHITE = 0xF2F2F8;
    private static final int SOFT = 0xB4B4C0;
    private static final int GREY = 0x8C8C98;
    private static final int VIOLET = 0xD7B4FA;
    private static final int HEAD_TINT = 0x24123A;
    private static final int DEAD_LABEL = 0xE65A6E;
    private static final int RED = NeuroPanel.SLOT_COLOR[NeuroPanel.SLOT_TROUBLE];
    private static final int GREEN = 0x5ADC82;
    private static final int UU_BAR = 0xC864F0;
    /** Шапка сведений: ядро в кольце, состояние, плашка причины, место, крестик. */
    private static final float DHEAD_H = 37;
    /** Строка раздела с полосой под ней. */
    private static final float BAR_ROW = ROW + 5;
    private static final float STAGES_ROW = 13;
    /** Стадии в порядке роста (как в окне машины). */
    private static final String[] STAGE_KEYS = {"nerves", "vessels", "organs", "skeleton", "muscles", "skin"};
    private static final float[] DEAD_TINT = {0.62F, 0.2F, 0.27F};
    private static final float[] GLOW = {0.30F, 0.16F, 0.08F, 0.03F};
    /** Группы, которые требуют внимания: нет связи, стоит, беда, погиб. */
    private static final int ATTENTION = NeuroPanel.SEP;

    /** Свёрнутые группы помнятся до выхода из мира (Антон 04.12). */
    private static final boolean[] SHUT = new boolean[NeuroPanel.SLOTS];

    private float scroll;
    private float scrollTarget;
    private long lastFrame;
    /** Раскладка последнего кадра: подписи групп (x, y, w, h на экране) для щелчков. */
    private final List<float[]> labelHits = new ArrayList<>();
    private final List<Integer> labelGroups = new ArrayList<>();
    private float maxScroll;
    /** Карточки последнего кадра для щелчков (видимая часть) и крестик сведений. */
    private final List<float[]> cardHits = new ArrayList<>();
    private final List<Card> cardHitCards = new ArrayList<>();
    @Nullable
    private float[] crossHit;
    private int mouseX;
    private int mouseY;
    private long frameDt;

    /** Сводка и сведения от сервера (NeuroInfoMessage) и когда пришли: время до готовности тикает между присылками. */
    @Nullable
    private static NeuroInfoMessage.Summary info;
    @Nullable
    private static NeuroInfoMessage.Details details;
    private static long infoTime;
    /** Автотест подставил свои сведения: присланное сервером их не заменяет. */
    static boolean testInfo;

    /** Выбранный клон: измерение и место машины; null — выбора нет, в панели сводка. */
    @Nullable
    private int[] selected;
    /** Последняя выбранная карточка: в одном столбце сведения уезжают уже после снятия выбора. */
    @Nullable
    private Card shownCard;
    /** Выезд сведений поверх списка в одном столбце, 0..1. */
    private float slide;
    private boolean sentOpen;
    /** Полосы сведений плавно догоняют новое значение (Антон 04.12: без перерисовки панели). */
    private final Map<String, Float> bars = new HashMap<>();

    // шаг 4в: нить выбора, прокрутка панели, полосы прокрутки, метки ▲▼, растворение краёв (Антон 04.12)
    /** Скорость нити, пикс. интерфейса за мс (раскадровка: 4,2 экранных пикселя за мс при 4 на пиксель интерфейса). */
    private static final float VEL = 1.05F;
    /** Ветка от карточки доходит до дорожки не дольше этого: в широком окне путь через 5 столбцов шёл бы 0,8 с. */
    private static final float REACH_MS = 400;
    private static final float BRANCH_MS = 90;
    private static final float GROW_MS = 340;
    private static final float SHRINK_MS = 200;
    /** Снят выбор: пауза перед втягиванием и его скорость. */
    private static final float OFF_DELAY = 300;
    private static final float OFF_VEL = VEL * 1.5F;
    /** Импульс: длина и во сколько раз быстрее нити. */
    private static final float PULSE_LEN = 20;
    private static final float PULSE = 1.9F;
    /** Растворение краёв списка и панели. */
    private static final float FADE = 7;
    /** Кромка растущей сводки — нейтральный сиреневый (раскадровка). */
    private static final int NEUTRAL = 0xBE8CFF;
    /** Чьи разделы рисуются: сводка, выбранный, уходящий при смене карточки, снятый выбор, один столбец (без нити). */
    private static final int SUM = 0;
    private static final int LIVE = 1;
    private static final int SWITCH_OUT = 2;
    private static final int OFF = 3;
    private static final int STATIC = 4;

    // шаг 4г: разворот и сворачивание (времена из раскадровки открытия, мс от начала разворота)
    /** Мир размывается и притемняется. */
    private static final float BG_MS = 650;
    /** Minecraft: фон меню проявляется быстрее — открытие короче (MC_OPEN), иначе фон не дотемнялся бы и HUD игры не прятался. */
    private static final float MC_BG_MS = 300;
    private static final float MORPH_MS = 460;
    /** Ядро места g вылетает в CORE_START + g × CORE_STEP и летит CORE_FLY. */
    private static final float CORE_START = 120;
    private static final float CORE_STEP = 55;
    private static final float CORE_FLY = 560;
    /** Черта подписи прорастает от ядра. */
    private static final float LABEL_GROW = 280;
    /** Карточки: после черты, по рядам и столбцам. */
    private static final float CARD_ROW = 110;
    private static final float CARD_COL = 70;
    /** Сводка: разделы друг за другом. */
    private static final float SUM_START = 700;
    private static final float SUM_STEP = 80;
    /**
     * Сворачивание — обратный разворот, но не дольше CLOSE_MS (Антон 05.12: «закрытие стоит ускорить»; было в 1,5 раза
     * быстрее разворота — 1,6 с при 33 клонах). Короткий разворот (Esc в начале) сворачивается не медленнее, чем в CLOSE раз.
     */
    private static final float CLOSE_MS = 450;
    private static final float CLOSE = 1.5F;
    /** При сворачивании броня и предмет возвращаются, когда до конца осталось столько мс. */
    private static final float HUD_BACK = 220;

    /** Начало разворота и сворачивания (0 — нет), откуда сворачивается; время разворота u и его длина в этом кадре. */
    private long openAt;
    private long closeAt;
    private float closeFrom;
    /** Во сколько раз сворачивание быстрее разворота (время разворота за мс). */
    private float closeSpeed = CLOSE;
    /** Для автотеста: сколько длилось последнее сворачивание, мс (−1 — ещё не было). */
    static long lastCloseMs = -1;
    private float u;
    private float uLen = 2500;
    /** Строка «Нейросвязь» в HUD: x, y, ширина (с неё разворот, в неё сворачивание). */
    @Nullable
    private float[] strip;
    /** Ядра подписей групп в этом кадре (середина) — куда летят ядра строки; null — группы нет. */
    private final float[][] labelCores = new float[NeuroPanel.SLOTS][];
    /** Кончики растущих черт подписей (x, y, цвет): свечение — после слоя списка. */
    private final List<float[]> tips = new ArrayList<>();
    /** Готовые карточки кадра и их место {x, y, ширина, рамка выбора 0/1}: рисуются после цикла по группам. */
    private final List<Card> grown = new ArrayList<>();
    private final List<float[]> grownAt = new ArrayList<>();
    /** Разложенная строка места по карточке и ширине (сотни строк в кадр — раскладка раз, а не каждый кадр). */
    private final java.util.Map<String, Placed> placed = new java.util.HashMap<>();
    private int sumCount;
    /** Прозрачность карточки при прорастании (drawCard). */
    private float cardFade = 1;
    /** Автотест: время разворота заморожено (−1 — нет), для снимков середины. TODO(релиз) */
    static float debugU = -1;
    /** Автотест: время разворота и его длина в последнем кадре. */
    static float lastU;
    static float lastULen;

    /** Нить выбранного (или снятого, пока втягивается); уходящая при смене — в link.old. */
    @Nullable
    private Link link;
    /** Сводка: когда начала втягиваться (выбор) и когда начнёт прорастать снова (снят выбор), мс; 0 — нет. */
    private long sumOut;
    private long sumIn;
    private boolean sumBusy;
    private float sumScroll;
    /** Прокрутка панели — отдельно от списка; при выборе другого — сначала. */
    private float pScroll;
    private float pTarget;
    private float pMax;
    /** Когда список и панель в последний раз ехали (полосы прокрутки ярче ещё секунду). */
    private long listMoved;
    private long pMoved;
    /** Дорожка нити (x) в этом кадре; −1 — панели нет. */
    private float threadX = -1;
    /** Экранный пиксель в пикселях интерфейса. */
    private float px = 0.5F;
    private long now;
    /** Карточки этого кадра: «dim x y z» → x0, y0, x1, y1 на экране и 1, если группа свёрнута (тогда — черта подписи). */
    private final Map<String, float[]> cardRects = new HashMap<>();
    @Nullable
    private float[] markerHit;
    private final ArrayDeque<float[]> clips = new ArrayDeque<>();
    private final float[] prog = new float[2];
    private int progEdge;

    // шаг 5: пресет Minecraft (концепт minecraft-v4.html, Антон 05.12) — клоны полосами боссов шириной 182 с зазором 20,
    // столбцы по центру экрана; подписи групп и разделов — как сообщения серверов в чате; выбор — рамка списка миров; без
    // нити, свечения и стекла; открытие — табло гаснет, всё проявляется
    static final float MC_COL = 182;
    static final float MC_COL_GAP = 20;
    /** Полоса клона: строка состояния 9, полоса 5, строка места; до следующей в столбце — 31, как в концепте. */
    static final float MC_ENTRY = 25;
    static final float MC_ROW_GAP = 6;
    /** Заголовок группы и раздела: строка 13 и 1 до полос. */
    static final float MC_HEAD = 13;
    static final float MC_LABEL = 14;
    /** Шапка сведений: ядро 16, состояние и место в две строки. */
    static final float MC_DHEAD = 21;
    /** Строка текста и строка с полосой под ней. */
    static final float MC_ROW = 10;
    static final float MC_BAR_ROW = MC_ROW + HudStyle.BAR_H + 4;
    /** Открытие Minecraft: табло гаснет, затем всё проявляется; длина. */
    static final float MC_OPEN = 420;
    /** Текст кнопки игры под мышью — для полосы под мышью. */
    private static final int MC_HOVER = 0xFFFFA0;

    /** Раскладка кадра: пресет Minecraft, левое поле списка, зазор столбцов, полоса клона, зазор рядов, подпись группы, шапка сведений. */
    private boolean mcLook;
    private float lm = M;
    private float cg = GAP;
    private float cardH = CARD_H;
    private float rowGap = GAP;
    private float labelH = LABEL;
    private float dheadH = DHEAD_H;
    /** Minecraft: прозрачность содержимого при открытии и закрытии. */
    private float mcA = 1;
    /** Minecraft: цвет заголовка следующего раздела сведений (раздел с причиной беды — цветом состояния). */
    private int secTitle = 0xFFFFFF;

    /** Для автотеста: сколько столбцов (вместе с панелью) и есть ли панель в последнем кадре. */
    static int lastColumns;
    static boolean lastPanel;
    static float lastColumnWidth;
    static float lastScroll;
    static float lastMaxScroll;
    static int lastCards;
    /** Автотест: не больше стольких столбцов (0 — сколько влезает), чтобы проверить один столбец в любом окне. TODO(релиз) */
    static int debugMaxColumns;
    /** Выбранная машина «dim x y z» или null; что в панели: summary, details, overlay (поверх списка) или none. */
    static String lastSelected;
    static String lastPanelKind = "none";
    /** Разделы панели, нарисованные в последнем кадре (заголовки через «|»). */
    static String lastSections = "";
    /** Раздел сведений с причиной беды (clone, growth, uu, energy) или none — его полоска яркая, остальные приглушены. */
    static String lastCause = "none";
    /** Прокрутка панели и её предел, яркость полосы панели и списка (0 — не видна), метка (up, down, none). */
    static float lastPanelScroll;
    static float lastPanelMax;
    static float lastPanelBar;
    static float lastListBar;
    static String lastMarker = "none";
    /** Нить: none, grow (растёт), on, switch (смена карточки), off (втягивается). */
    static String lastThread = "none";
    /** Края растворяются (есть кадровый буфер). */
    static boolean lastFade;
    /** Автотест: низ экрана выше настоящего, как в окне ниже обычного (0 — нет). TODO(релиз) */
    static float debugBottom;

    /** Открыта ли полноэкранная «Нейросвязь» (HUD на это время прячется). */
    public static boolean isOpen() {
        return Minecraft.getMinecraft().currentScreen instanceof NeuroScreen;
    }

    public NeuroScreen() {
        float[] s = HelmetHud.lastStrip;
        if (s != null) {
            strip = new float[]{s[0] + s[2], s[1], s[3]}; // строка могла ещё вылетать (HUD выключен, короткое удержание)
        }
    }

    /** Время, за которое фон проявляется целиком; дальше HUD игры молчит. */
    private float bgMs() {
        return mcLook ? MC_BG_MS : BG_MS;
    }

    /** Сейчас открыт и разворачивается или сворачивается (тогда HUD игры ещё рисуется под размытием). */
    @Nullable
    private static NeuroScreen current() {
        net.minecraft.client.gui.GuiScreen g = Minecraft.getMinecraft().currentScreen;
        return g instanceof NeuroScreen ? (NeuroScreen) g : null;
    }

    /** Броня и предмет HUD за левым краем: экран открыт; при сворачивании — до последних HUD_BACK мс. */
    public static boolean hudAway() {
        NeuroScreen s = current();
        return s != null && (s.closeAt == 0 || s.u / s.closeSpeed > HUD_BACK);
    }

    /** Раздельный режим: сдвиг HUD IC2 за левый край при развороте и сворачивании (0 — на месте). */
    public static float ic2Shift() {
        NeuroScreen s = current();
        float[] r = s == null ? null : Ic2HudBounds.rect();
        if (r == null) {
            return 0;
        }
        return -(r[0] + r[2] + 40) * HelmetHud.easeInOut(clamp(s.u / 420F));
    }

    /** Для автотеста: разворот закончен и экран не сворачивается. */
    static boolean unfolded() {
        NeuroScreen s = current();
        return s != null && s.closeAt == 0 && s.u >= s.uLen;
    }

    /** Время разворота в момент t: растёт до длины разворота, при сворачивании убывает в closeSpeed раз быстрее. */
    private float unfoldAt(long t) {
        if (debugU >= 0) {
            return Math.min(debugU, uLen);
        }
        if (closeAt != 0) {
            return Math.max(0, closeFrom - (t - closeAt) * closeSpeed);
        }
        return openAt == 0 ? 0 : Math.min(uLen, t - openAt);
    }

    private boolean unfolding() {
        return closeAt != 0 || u < uLen;
    }

    private static float land(int g) {
        return CORE_START + g * CORE_STEP + CORE_FLY;
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false; // клоны живут дальше, сведения обновляются
    }

    @Override
    public void updateScreen() {
        EntityPlayerSP player = mc.player;
        if (player == null || !NeuroLink.isNeuroHelmet(HudModes.hudHelmet(player)) && NeuroPanel.debugClones == null) {
            mc.displayGuiScreen(null); // нейрошлем сняли — связи нет
            return;
        }
        if (closeAt != 0 && debugU < 0 && unfoldAt(Minecraft.getSystemTime()) <= 0) {
            finishClose();
        }
    }

    /** Свернулся в строку: экран закрывается, строку дальше рисует HUD (заливка уходит назад). */
    private void finishClose() {
        lastCloseMs = closeAt == 0 ? 0 : Minecraft.getSystemTime() - closeAt;
        MatterRebirth.LOG.info("[MR-hud] fullscreen closed ({} ms after Esc)", lastCloseMs);
        HelmetHud.screenClosed();
        mc.displayGuiScreen(null);
    }

    /**
     * На время экрана весь HUD игры молчит: свой и IC2, панель предметов, прицел, значки эффектов, уведомления (иначе
     * просвечивают сквозь стекло карточек). Пока экран разворачивается, HUD ещё рисуется: броня и предмет улетают за
     * край, остальное уходит под размытие; молчит, когда мир размыт целиком. При сворачивании HUD снова рисуется сразу.
     */
    @SubscribeEvent
    public static void onOverlayPre(RenderGameOverlayEvent.Pre event) {
        NeuroScreen s = current();
        if (event.getType() == RenderGameOverlayEvent.ElementType.ALL && s != null && s.closeAt == 0 && s.u >= s.bgMs()) {
            event.setCanceled(true);
        }
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.END && Minecraft.getMinecraft().world == null) {
            Arrays.fill(SHUT, false);
            info = null;
            details = null;
            testInfo = false;
        }
    }

    /** Сервер прислал сводку и сведения (основной поток игры, см. ProxyClient). */
    public static void setInfo(NeuroInfoMessage.Summary summary, @Nullable NeuroInfoMessage.Details d) {
        if (!testInfo) {
            putInfo(summary, d);
        }
    }

    static void putInfo(@Nullable NeuroInfoMessage.Summary summary, @Nullable NeuroInfoMessage.Details d) {
        info = summary;
        details = d;
        infoTime = Minecraft.getSystemTime();
    }

    /** Экран открыт: сервер начинает присылать сводку. initGui зовётся и при смене размера окна — сообщаем один раз. */
    @Override
    public void initGui() {
        super.initGui();
        if (!sentOpen) {
            sentOpen = true;
            details = null;
            sendView();
        }
    }

    @Override
    public void onGuiClosed() {
        MRNetwork.CHANNEL.sendToServer(NeuroViewMessage.closed());
        details = null;
    }

    private void sendView() {
        MRNetwork.CHANNEL.sendToServer(selected == null ? new NeuroViewMessage(false, 0, 0, 0, 0)
                : new NeuroViewMessage(true, selected[0], selected[1], selected[2], selected[3]));
    }

    /** Выбрать клон (null — снять выбор, в панели снова сводка). */
    void select(@Nullable Card c, String why) {
        int[] key = c == null ? null : c.key();
        if (Arrays.equals(key, selected)) {
            return;
        }
        long t = Minecraft.getSystemTime();
        Link was = link;
        if (was != null && was.tEnd == 0) { // уходящий выбор помнит сведения и прокрутку, чтобы втянуться как был
            NeuroInfoMessage.Details d = lastDetails;
            if (d != null && d.dim == was.key[0] && d.x == was.key[1] && d.y == was.key[2] && d.z == was.key[3]) {
                was.det = d;
            }
            was.scroll = pScroll;
        }
        if (key == null) {
            if (was != null) { // нить втягивается, потом прорастает сводка
                was.tEnd = t;
                was.old = null;
                sumOut = 0;
                sumIn = t + 100000; // точное время — когда станет известно, сколько втягиваться
            }
        } else {
            Link n = new Link(key, t, c.color);
            if (was == null || was.tEnd != 0) { // из сводки (или прошлый выбор ещё втягивается): сводка уходит
                n.from = 330;
                if (selected == null) {
                    sumScroll = pScroll;
                }
                sumOut = t;
                if (was != null) {
                    was.old = null;
                }
            } else {
                was.old = null; // третья карточка подряд: самый старый выбор пропадает сразу
            }
            n.old = was;
            link = n;
        }
        pScroll = 0;
        pTarget = 0;
        selected = key;
        if (c != null) {
            shownCard = c;
        }
        bars.clear();
        sendView();
        MatterRebirth.LOG.info("[MR-hud] fullscreen: {} ({})", c == null ? "selection cleared"
                : "selected " + key[1] + " " + key[2] + " " + key[3] + " (dim " + key[0] + ")", why);
    }

    /** Для автотеста: выбрать карточку по номеру в порядке списка (−1 — снять выбор). */
    void selectIndex(int i) {
        List<Card> cards = cards();
        select(i >= 0 && i < cards.size() ? cards.get(i) : null, "test");
    }

    /** Для автотеста: выбрать первую карточку группы g. */
    boolean selectGroup(int g) {
        for (Card c : cards()) {
            if (c.slot == g) {
                select(c, "test");
                return true;
            }
        }
        return false;
    }

    /** Для автотеста: выбрать карточку машины key (измерение, x, y, z); false — такой нет. */
    boolean selectAt(int[] key) {
        for (Card c : cards()) {
            if (java.util.Arrays.equals(c.key(), key)) {
                select(c, "test");
                return true;
            }
        }
        return false;
    }

    /** Для автотеста: последние сведения о выбранном клоне от сервера или null. */
    @Nullable
    static NeuroInfoMessage.Details debugDetails() {
        return details;
    }

    boolean hasSelection() {
        return selected != null;
    }

    /** Для автотеста: выбрать первый живой клон в состоянии st. */
    boolean selectStatus(TileReplicator.Status st) {
        for (Card c : cards()) {
            if (c.status == st && !c.dead && c.slot != NeuroPanel.SLOT_NO_LINK) {
                select(c, "test");
                return true;
            }
        }
        return false;
    }

    /** Для автотеста: середина видимой карточки группы g в последнем кадре или null. */
    @Nullable
    float[] cardPoint(int g) {
        for (int i = 0; i < cardHits.size(); i++) {
            if (cardHitCards.get(i).slot == g) {
                float[] r = cardHits.get(i);
                return new float[]{r[0] + r[2] / 2, r[1] + r[3] / 2};
            }
        }
        return null;
    }

    /** Для автотеста: середина крестика сведений в последнем кадре или null. */
    @Nullable
    float[] crossPoint() {
        return crossHit == null ? null : new float[]{crossHit[0] + crossHit[2] / 2, crossHit[1] + crossHit[3] / 2};
    }

    /** Для автотеста: растущий клон с наибольшим ростом (машина) или null. */
    @Nullable
    int[] bestGrowKey() {
        Card best = null;
        for (Card c : cards()) {
            if (c.slot == NeuroPanel.SLOT_GROW && (best == null || c.growth > best.growth)) {
                best = c;
            }
        }
        return best == null ? null : best.key();
    }

    /** Для автотеста: место выбранной машины или null. */
    @Nullable
    int[] selectedKey() {
        return selected == null ? null : selected.clone();
    }

    // --- ввод ---

    @Override
    public void handleMouseInput() throws java.io.IOException {
        super.handleMouseInput();
        int d = Mouse.getEventDWheel();
        if (d != 0 && closeAt == 0) {
            // над панелью — панель, иначе список; в одном столбце при сведениях — сведения
            int mx = Mouse.getEventX() * width / mc.displayWidth;
            boolean overPanel = lastPanel ? threadX >= 0 && mx >= threadX : selected != null;
            if (overPanel) {
                wheelPanel(d > 0 ? -1 : 1);
            } else {
                wheel(d > 0 ? -1 : 1);
            }
        }
    }

    /** Первый Esc снимает выбор, второй закрывает экран (Антон 04.12). */
    @Override
    protected void keyTyped(char typedChar, int keyCode) throws java.io.IOException {
        if (keyCode == org.lwjgl.input.Keyboard.KEY_ESCAPE) {
            if (selected != null) {
                select(null, "Esc");
                return;
            }
            if (closeAt == 0) { // сворачивается в строку в обратном порядке (шаг 4г)
                closeFrom = u;
                closeSpeed = Math.max(CLOSE, u / CLOSE_MS);
                closeAt = Minecraft.getSystemTime();
                MatterRebirth.LOG.info("[MR-hud] fullscreen: Esc, folding back into the row (from {} of {} ms)", Math.round(u), Math.round(uLen));
            } else {
                finishClose(); // ещё раз Esc — сразу
            }
            return;
        }
        super.keyTyped(typedChar, keyCode);
    }

    /** Колесо: dir 1 — вниз по списку. */
    void wheel(int dir) {
        scrollTarget = Math.max(0, Math.min(maxScroll, scrollTarget + dir * WHEEL));
    }

    /** Колесо над панелью: dir 1 — вниз. */
    void wheelPanel(int dir) {
        pTarget = Math.max(0, Math.min(pMax, pTarget + dir * WHEEL));
    }

    /** Щелчок по метке ▲▼: список плавно возвращается к выбранной карточке (Антон 04.12). */
    void backToCard() {
        float[] r = selected == null ? null : cardRects.get(id(selected));
        if (r == null) {
            return;
        }
        float top = M + HEAD_H + GAP;
        float from = scrollTarget;
        scrollTarget = Math.max(0, Math.min(maxScroll, r[1] + scroll - top - labelH - FADE));
        MatterRebirth.LOG.info("[MR-hud] fullscreen: marker {} -> back to the card (scroll {} -> {})", lastMarker,
                Math.round(from), Math.round(scrollTarget));
    }

    /** Для автотеста: середина метки ▲▼ в последнем кадре или null. */
    @Nullable
    float[] markerPoint() {
        return markerHit == null ? null : new float[]{markerHit[0] + markerHit[2] / 2, markerHit[1] + markerHit[3] / 2};
    }

    /** Для автотеста: выбранная карточка целиком видна в списке. */
    boolean selectedInView() {
        float[] r = selected == null ? null : cardRects.get(id(selected));
        float bottom = debugBottom > 0 ? Math.min(height - M, debugBottom) : height - M;
        return r != null && r[1] >= M + HEAD_H + GAP - 0.5F && r[3] <= bottom + 0.5F;
    }

    /** Для автотеста: прокрутить список так, чтобы выбранная карточка ушла за верхний край. */
    void scrollPastSelected() {
        float[] r = selected == null ? null : cardRects.get(id(selected));
        if (r != null) {
            scrollTarget = Math.max(0, Math.min(maxScroll, r[3] + scroll - (M + HEAD_H + GAP) + 20));
        }
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int button) throws java.io.IOException {
        super.mouseClicked(mouseX, mouseY, button);
        if (closeAt != 0) {
            return; // сворачивается
        }
        if (button == 0 && inside(crossHit, mouseX, mouseY)) {
            select(null, "cross");
            return;
        }
        if (button == 0 && inside(markerHit, mouseX, mouseY)) {
            backToCard();
            return;
        }
        if (!lastPanel && (selected != null || slide > 0.01F)) {
            return; // в одном столбце сведения закрывают список: снять выбор — крестик или Esc
        }
        for (int i = 0; i < labelHits.size(); i++) {
            if (inside(labelHits.get(i), mouseX, mouseY)) {
                clickGroup(labelGroups.get(i), button);
                return;
            }
        }
        for (int i = 0; i < cardHits.size() && button == 0; i++) {
            if (inside(cardHits.get(i), mouseX, mouseY)) {
                clickCard(cardHitCards.get(i));
                return;
            }
        }
    }

    /** Щелчок по карточке: выбрать; по уже выбранной — снять выбор. */
    void clickCard(Card c) {
        select(Arrays.equals(c.key(), selected) ? null : c, "click");
    }

    private static boolean inside(@Nullable float[] r, int x, int y) {
        return r != null && x >= r[0] && x < r[0] + r[2] && y >= r[1] && y < r[1] + r[3];
    }

    /** Щелчок по подписи группы: ЛКМ — свернуть или развернуть; ПКМ — только эта группа, ещё раз ПКМ — все. */
    static void clickGroup(int q, int button) {
        if (button == 0) {
            SHUT[q] = !SHUT[q];
        } else if (button == 1) {
            boolean only = !SHUT[q];
            for (int g = 0; g < SHUT.length && only; g++) {
                only = g == q || SHUT[g] || count(g) == 0;
            }
            for (int g = 0; g < SHUT.length; g++) {
                SHUT[g] = !only && g != q;
            }
        }
        MatterRebirth.LOG.info("[MR-hud] fullscreen: group {} {} -> shut {}", q, button == 0 ? "click" : "right click", Arrays.toString(SHUT));
    }

    private static int count(int g) {
        int n = 0;
        for (CloneListMessage.Entry e : NeuroPanel.clones()) {
            if (NeuroPanel.slot(e) == g) {
                n++;
            }
        }
        return n;
    }

    static boolean shut(int g) {
        return SHUT[g];
    }

    static void openAll() {
        Arrays.fill(SHUT, false);
    }

    // --- рисование ---

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        HudPerf.begin(HudPerf.SCREEN);
        try {
            drawAll(mouseX, mouseY);
        } finally {
            HudPerf.end(HudPerf.SCREEN);
        }
    }

    private void drawAll(int mouseX, int mouseY) {
        now = Minecraft.getSystemTime();
        long dt = lastFrame == 0 ? 0 : Math.max(0, Math.min(100, now - lastFrame));
        lastFrame = now;
        frameDt = dt;
        this.mouseX = mouseX;
        this.mouseY = mouseY;
        crossHit = null;
        markerHit = null;
        float ease = 1 - (float) Math.exp(-dt / 70.0);
        if (Math.abs(scrollTarget - scroll) >= 0.05F) {
            scroll += (scrollTarget - scroll) * ease;
            listMoved = now;
        } else {
            scroll = scrollTarget;
        }
        if (Math.abs(pTarget - pScroll) >= 0.05F) {
            pScroll += (pTarget - pScroll) * ease;
            pMoved = now;
        } else {
            pScroll = pTarget;
        }
        lastScroll = scroll;
        int scale = new ScaledResolution(mc).getScaleFactor();
        px = 1F / scale;
        clips.clear();
        if (openAt == 0) {
            openAt = now;
        }
        u = unfoldAt(now);
        boolean unf = unfolding();
        float[] hs = HelmetHud.lastStrip; // HUD ещё рисуется (разворот, сворачивание) — строка там, где он её держит
        if (hs != null) {
            strip = new float[]{hs[0] + hs[2], hs[1], hs[3]};
        }
        Arrays.fill(labelCores, null);
        tips.clear();
        float len = 0;

        FontRenderer fr = mc.fontRenderer;
        float sw = width;
        float sh = height;
        mcLook = HudStyle.minecraft();
        cardH = mcLook ? MC_ENTRY : CARD_H;
        rowGap = mcLook ? MC_ROW_GAP : GAP;
        labelH = mcLook ? MC_LABEL : LABEL;
        dheadH = mcLook ? MC_DHEAD : DHEAD_H;
        mcA = mcLook && unf ? clamp((u - 120) / 220) : 1;
        GlStateManager.disableLighting();
        GlStateManager.disableDepth();
        GlStateManager.disableCull();
        GlStateManager.disableAlpha();
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.shadeModel(GL11.GL_SMOOTH);
        GlStateManager.disableTexture2D();
        // мир плавно размывается и притемняется (шаг 4г)
        float bg = easeOut(Math.min(1, u / bgMs()));
        if (mcLook) { // как фон меню игры (drawDefaultBackground): без размытия, тёмный градиент сверху вниз
            HudDraw.fillRounded(0, 0, sw, sh, 0, HudDraw.argb(0x101010, 0xC0 / 255F * bg), HudDraw.argb(0x101010, 0xD0 / 255F * bg));
        } else {
            WorldBlur.draw(mc, bg);
            HudDraw.fillRounded(0, 0, sw, sh, 0, HudDraw.argb(0x0A0812, 0.67F * bg), HudDraw.argb(0x0A0812, 0.67F * bg));
        }
        float[] st = stripPlace(fr);
        if (unf && u < MORPH_MS + 200) {
            drawMorph(st, sw);
        }
        cardFade = mcLook ? mcA : 1;

        List<Card> cards = cards();
        int[] counts = new int[NeuroPanel.SLOTS];
        for (Card c : cards) {
            counts[c.slot]++;
        }
        int attention = 0;
        for (int g = 0; g < ATTENTION; g++) {
            attention += counts[g];
        }
        Card sel = null;
        if (selected != null) {
            sel = find(cards, selected);
            if (sel == null) {
                select(null, "clone gone"); // машину сломали или шаблон забрали
            } else {
                shownCard = sel;
            }
        }
        lastSelected = selected == null ? null : id(selected);
        tidyLinks();

        // столбцы одной ширины, сколько влезает; крайний правый — панель (Антон 04.12)
        // Minecraft: полосы боссов шириной 182 и зазор 20, столбцы по центру экрана (концепт v4)
        float colW = mcLook ? MC_COL : COL_W;
        cg = mcLook ? MC_COL_GAP : GAP;
        int n = Math.max(1, (int) ((sw - 2 * M + cg) / (colW + cg)));
        if (debugMaxColumns > 0) {
            n = Math.min(n, debugMaxColumns);
        }
        float cw = mcLook ? MC_COL : (sw - 2 * M - (n - 1) * GAP) / n;
        lm = mcLook ? Math.max(M, Math.round((sw - n * cw - (n - 1) * cg) / 2)) : M;
        boolean panel = n > 1;
        int listCols = panel ? n - 1 : 1;
        float listR = lm + listCols * cw + (listCols - 1) * cg;
        lastColumns = n;
        lastPanel = panel;
        lastColumnWidth = cw;
        lastCards = cards.size();
        threadX = panel ? listR + cg / 2 : -1; // дорожка нити — посередине зазора между списком и панелью

        float ha = mcLook ? mcA : unf ? clamp((u - 380) / 160) : 1;
        float wa = mcLook ? 1 : unf ? clamp((u - 420) / 160) : 1;
        if (ha > 0) {
            drawHeader(fr, sw, cards.size(), attention, ha, wa);
        }
        if (unf && wa < 1 && !mcLook) { // надпись переезжает из строки в заголовок и белеет
            float k2 = easeOut((u - 40) / MORPH_MS);
            float kh = HudScale.k(mc); // у строки HUD свой масштаб (шаг 5) — надпись растёт или сжимается до заголовка
            float tx = lerp(Math.round(st[0] / kh + 6) * kh, M + 7, k2);
            float ty = lerp(HelmetHud.stripTitleY(mc, st[1] / kh) * kh, headTitleY(), k2);
            String title = I18n.format("matterrebirth.panel.title");
            if (kh == 1) {
                NeuroPanel.text(fr, title, tx, ty, HelmetHud.FILL, 1 - wa);
            } else {
                GlStateManager.pushMatrix();
                GlStateManager.translate(tx, ty, 0);
                float ts = lerp(kh, 1, k2);
                GlStateManager.scale(ts, ts, 1);
                NeuroPanel.text(fr, title, 0, 0, HelmetHud.FILL, 1 - wa);
                GlStateManager.popMatrix();
            }
        }

        float top = M + HEAD_H + GAP;
        float bottom = sh - M - (mcLook ? 12 : 0); // Minecraft: внизу строка подсказки, как у экранов игры
        if (debugBottom > 0) {
            bottom = Math.min(bottom, debugBottom);
        }
        // список — в слое: его края растворяются, если там есть ещё (Антон 04.12)
        labelHits.clear();
        labelGroups.clear();
        cardHits.clear();
        cardHitCards.clear();
        cardRects.clear();
        if (link != null) {
            link.busy = false;
            if (link.old != null) {
                link.old.busy = false;
            }
        }
        boolean layer = FadeLayer.begin(mc);
        lastFade = layer;
        float contentH = 0;
        pushClip(lm - 4, top, listR - lm + 8, bottom - top); // по высоте — ровно до шапки и поля: зазор 5 не занят
        float y = top - scroll;
        int index = 0;
        for (int g = 0; g < NeuroPanel.SLOTS; g++) {
            if (counts[g] == 0) {
                continue; // пустые группы не показываются
            }
            labelCores[g] = mcLook ? null : new float[]{lm + 5.5F, y + 4.5F};
            float le = unf && !mcLook ? (u - land(g)) / LABEL_GROW : 1;
            if (y + labelH > top - 4 && y < bottom + 4 && le > 0) {
                if (le < 1) { // черта подписи прорастает от прилетевшего ядра
                    float tx = lm + 10 + (listR - lm - 10) * easeOut(le);
                    pushClip(lm - 4, y - 3, tx - lm + 4, labelH + 3);
                    drawGroupLabel(fr, g, counts[g], lm, listR, y, !unf);
                    popClip();
                    tips.add(new float[]{tx, y + 4.5F, labelColor(g)});
                } else {
                    drawGroupLabel(fr, g, counts[g], lm, listR, y, !unf);
                }
            }
            labelHits.add(new float[]{lm, Math.max(top, y), listR - lm, Math.min(y + labelH - 2.5F, bottom) - Math.max(top, y)});
            labelGroups.add(g);
            if (SHUT[g]) {
                // свёрнутая группа: нить выбранного в ней клона идёт от черты подписи
                for (int i = index; i < index + counts[g]; i++) {
                    cardRects.put(id(cards.get(i).key()), new float[]{lm, y, listR, y + 9, 1});
                }
            }
            y += labelH;
            if (!SHUT[g]) {
                int k = 0;
                for (int i = index; i < cards.size() && cards.get(i).slot == g; i++, k++) {
                    int row = k / listCols;
                    int col = k % listCols;
                    float cx = lm + col * (cw + cg);
                    float cy = y + row * (cardH + rowGap);
                    Card c = cards.get(i);
                    cardRects.put(id(c.key()), new float[]{cx, cy, cx + cw, cy + cardH, 0});
                    float ct = land(g) + LABEL_GROW * 0.6F + row * CARD_ROW + col * CARD_COL;
                    float cp = unf && !mcLook ? (u - ct) / GROW_MS : 1; // Minecraft: всё проявляется разом (mcA)
                    if (cy + cardH > top - 6 && cy < bottom + 6) {
                        if (cy < bottom) {
                            len = Math.max(len, ct + GROW_MS);
                        }
                        if (cp >= 1) {
                            // готовая карточка — после цикла, стекло всех карточек одной пачкой (проход оптимизации)
                            grown.add(c);
                            grownAt.add(new float[]{cx, cy, cw, c == sel && (!panel || mcLook) ? 1 : 0});
                        } else if (cp > 0) {
                            // карточка прорастает слева направо со светящейся кромкой цвета группы (шаг 4г)
                            float ex = cx + (cw + 4) * (1 - (1 - cp) * (1 - cp) * (1 - cp));
                            pushClip(cx - 4, cy - 4, ex - cx + 4, CARD_H + 8);
                            cardFade = Math.min(1, 0.35F + cp);
                            drawCardShapes(c, cx, cy, cw);
                            drawCardContent(fr, c, cx, cy, cw);
                            cardFade = 1;
                            if (c == sel && !panel) {
                                GlStateManager.disableTexture2D();
                                HudDraw.ring(cx - 1, cy - 1, cw + 2, CARD_H + 2, R + 1, 1, HudDraw.argb(c.color, 0.95F));
                            }
                            popClip();
                            edge(ex, cy, CARD_H, labelColor(g), 1 - cp);
                        }
                        if (cp > 0) {
                            float hy = Math.max(top, cy);
                            float hb = Math.min(bottom, cy + cardH);
                            if (hb > hy) {
                                cardHits.add(new float[]{cx, hy, cw, hb - hy});
                                cardHitCards.add(c);
                            }
                        }
                    }
                }
                y += (k + listCols - 1) / listCols * (cardH + rowGap);
            }
            index += counts[g];
            contentH = y + scroll - top;
        }
        // готовые карточки: стекло, полоски и кольца всех одной пачкой, потом ядра и текст (карточки не перекрываются)
        HudPerf.begin(HudPerf.LIST);
        HudDraw.batchBegin();
        for (int i = 0; i < grown.size(); i++) {
            float[] at = grownAt.get(i);
            Card c = grown.get(i);
            if (mcLook) {
                if (at[3] > 0) {
                    selectBox(at[0], at[1], at[2]);
                }
                drawCardShapes(c, at[0], at[1], at[2]);
                continue;
            }
            drawCardShapes(c, at[0], at[1], at[2]);
            if (at[3] > 0) { // в одном столбце нити нет — только рамка цвета состояния
                HudDraw.ring(at[0] - 1, at[1] - 1, at[2] + 2, CARD_H + 2, R + 1, 1, HudDraw.argb(c.color, 0.95F));
            }
        }
        HudDraw.batchEnd();
        for (int i = 0; i < grown.size(); i++) {
            float[] at = grownAt.get(i);
            drawCardContent(fr, grown.get(i), at[0], at[1], at[2]);
        }
        grown.clear();
        grownAt.clear();
        HudPerf.end(HudPerf.LIST);
        if (panel && !mcLook) {
            drawCardThreads(cards, top, bottom); // рамка и ветка нити — в слое списка, растворяются вместе с ним
        }
        popClip();
        maxScroll = Math.max(0, contentH - rowGap - (bottom - top));
        scrollTarget = Math.min(scrollTarget, maxScroll);
        lastMaxScroll = maxScroll;
        FadeLayer.end(mc, scale, lm - 4, top, listR - lm + 8, bottom - top, top, FADE,
                clamp(scroll / FADE), clamp((maxScroll - scroll) / FADE));
        for (float[] t : tips) { // свечение кончика растущей черты — на экране, не в слое
            if (t[1] > top && t[1] < bottom) {
                HudDraw.glow(t[0], t[1], 4, (int) t[2], 0.6F);
            }
        }
        if (cards.isEmpty()) {
            String none = I18n.format("matterrebirth.fs.none");
            float s = HelmetHud.smallScale(mc);
            if (mcLook) {
                HelmetHud.smallText(mc, fr, none, lm, top, HudStyle.CHAT_GREY, 1, mcA, true);
            } else {
                HelmetHud.smallText(mc, fr, none, M + 1.5F, top + 4.5F - HelmetHud.textMid(mc, s), SOFT, s, unf ? clamp((u - SUM_START) / GROW_MS) : 1, false);
            }
        }
        // полоса прокрутки списка: тонкая, поверх правого края списка (зазор у панели занят нитью), только пока
        // список едет, через 1 с гаснет; в одном столбце — в правом поле экрана (Антон 04.12)
        float lb = maxScroll > 0 ? busy(listMoved) : 0;
        lastListBar = lb;
        if (lb > 0 && !unf) {
            vbar(panel ? listR + (mcLook ? 6 : -2.25F) : sw - M / 2, top, bottom, (bottom - top) / Math.max(1, contentH - rowGap), scroll / maxScroll,
                    0.12F * lb, 0.75F * lb);
        }

        lastSections = "";
        lastCause = "none";
        lastMarker = "none";
        lastPanelBar = 0;
        if (panel) {
            slide = sel != null ? 1 : 0;
            HudPerf.begin(HudPerf.PANEL);
            if (mcLook) {
                drawPanelMc(fr, cards, attention, listR, sw, top, bottom, scale);
            } else {
                drawPanel(fr, cards, attention, listR, sw, top, bottom, scale);
            }
            HudPerf.end(HudPerf.PANEL);
            lastPanelKind = sel != null ? "details" : "summary";
        } else {
            // один столбец: экран под шапкой притемняется, сведения въезжают справа поверх списка (Антон 04.12)
            float target = sel != null ? 1 : 0;
            slide += (target - slide) * (1 - (float) Math.exp(-dt / 60.0));
            if (Math.abs(target - slide) < 0.01F) {
                slide = target;
            }
            lastPanelKind = "none";
            pMax = 0;
            if (slide > 0 && shownCard != null) {
                GlStateManager.disableTexture2D();
                // притемнение плотное: сквозь стекло разделов не должен читаться список (05.12)
                int dark = HudDraw.argb(0x0A0812, 0.88F * slide);
                HudDraw.fillRounded(0, M + HEAD_H, sw, sh - M - HEAD_H, 0, dark, dark);
                float pw = Math.min(sw - 2 * M, 2 * COL_W + GAP); // один столбец — окно и так не шире
                float off = (1 - slide) * (pw + M);
                drawOverlay(fr, shownCard, sw - M - pw + off, sw - M + off, sw, top, bottom, scale);
                lastPanelKind = "overlay";
            }
        }
        lastPanelScroll = pScroll;
        lastPanelMax = pMax;
        if (unf && !mcLook) {
            drawCores(counts, st, top, bottom);
        }
        if (mcLook) { // подсказка внизу по центру, как у экранов игры (если влезает)
            String hint = I18n.format("matterrebirth.fs.hint_mc");
            float hw = HelmetHud.width(fr, hint, 1);
            if (hw <= sw - 2 * M) {
                HelmetHud.smallText(mc, fr, hint, Math.round(sw / 2 - hw / 2), sh - M - 8, HudStyle.CHAT_GREY, 1, mcA, true);
            }
        }
        uLen = mcLook ? MC_OPEN : Math.max(len, SUM_START + sumCount * SUM_STEP + GROW_MS) + 150;
        lastU = u;
        lastULen = uLen;
        finishLinks();
        Link L = link;
        lastThread = L == null ? "none" : L.tEnd != 0 ? "off" : L.old != null ? "switch" : L.busy ? "grow" : "on";
        GlStateManager.enableTexture2D();
        GlStateManager.enableAlpha();
        GlStateManager.enableDepth();
        GlStateManager.color(1, 1, 1, 1);
    }

    /**
     * Панель справа (Антон 04.12): без выбора — сводка, при выборе — сведения о клоне. Прокручивается отдельно от списка:
     * шапка сведений закреплена, разделы под ней едут, края растворяются; полоса — в правом поле экрана, видна всё
     * время, пока не влезает, при прокрутке ярче. Нить: ветки от дорожки входят в цветные полоски разделов.
     */
    private void drawPanel(FontRenderer fr, List<Card> cards, int attention, float listR, float sw, float top, float bottom, int scale) {
        float x0 = listR + GAP;
        float x1 = sw - M;
        float headY = top + LABEL;
        float sTop = top + LABEL - GAP / 2;       // окно сводки: всё под подписью
        float dTop = headY + DHEAD_H + GAP / 2;    // окно сведений: под закреплённой шапкой
        float body = headY + DHEAD_H + GAP;
        Link live = link;
        Link old = live == null ? null : live.old;
        Card liveCard = live == null ? null : find(cards, live.key);
        Card oldCard = old == null ? null : find(cards, old.key);
        if (live != null) {
            live.oldSecs.clear();
            if (old != null && old.tEnd != 0) {
                live.from = Math.max(330, old.tEnd + old.gone - live.t0); // новые разделы — когда прошлые втянулись
            }
        }
        sumBusy = false;
        FadeLayer.begin(mc);
        Pass po = null;
        Pass ps = null;
        Pass pl = null;
        if (old != null && oldCard != null) { // уходящие сведения
            po = new Pass(old, old.tEnd != 0 ? OFF : SWITCH_OUT, old.scroll);
            po.k = 1;
            pushClip(listR, dTop, sw - listR, bottom - dTop);
            drawDetailsBody(fr, oldCard, old.det, x0, x1, body - po.scroll, po);
            popClip();
        }
        if (live == null || live.tEnd != 0 || sumOut > 0 && now - sumOut < 600) { // сводка (и пока втягивается)
            ps = new Pass(null, SUM, selected == null ? pScroll : sumScroll);
            ps.record = selected == null;
            pushClip(listR, sTop, sw - listR, bottom - sTop);
            drawSummary(fr, cards, attention, x0, x1, top + LABEL - ps.scroll, ps);
            popClip();
            sumCount = ps.k;
        }
        if (live != null && liveCard != null) {
            boolean on = live.tEnd == 0;
            pl = new Pass(live, on ? LIVE : OFF, on ? pScroll : live.scroll);
            pl.record = on;
            pl.k = 1;
            pushClip(listR, dTop, sw - listR, bottom - dTop);
            drawDetailsBody(fr, liveCard, on ? liveDetails(liveCard) : live.det, x0, x1, body - pl.scroll, pl);
            popClip();
        }
        Pass act = selected != null ? pl : ps;
        float actTop = selected != null ? dTop : sTop;
        pMax = act == null || Float.isNaN(act.contentBottom) ? 0 : Math.max(0, act.contentBottom - bottom);
        pTarget = Math.min(pTarget, pMax);
        float lt = Math.min(sTop, dTop);
        FadeLayer.end(mc, scale, listR, lt, sw - listR, bottom - lt, actTop, FADE, clamp(pScroll / FADE), clamp((pMax - pScroll) / FADE));

        float sl = unfolding() && selected == null ? clamp((u - SUM_START) / GROW_MS) : 1;
        if (sl > 0) { // при развороте подпись «Сводка» прорастает вместе с первым разделом
            pushClip(x0 - 2, top - 3, (x1 - x0 + 4) * easeOut(sl), LABEL + 3);
            label(fr, I18n.format(selected != null ? "matterrebirth.fs.details" : "matterrebirth.fs.summary"), VIOLET, x0 + 1.5F, x1, top, false, false);
            popClip();
        }
        // шапки сведений закреплены; уходящая — первой, новая прорастает, когда та втянулась
        if (po != null) {
            po.k = 0;
            drawDetailsHead(fr, oldCard, x0, headY, x1, po, false);
        }
        if (pl != null) {
            pl.k = 0;
            drawDetailsHead(fr, liveCard, x0, headY, x1, pl, live.tEnd == 0);
        }
        // дорожка нити
        if (pl != null) {
            span(live, pl, bottom);
        }
        if (po != null && old.cum != null) {
            track(old, old.tEnd == 0 ? live : null, bottom); // снятый раньше втягивается сам по себе
        }
        if (pl != null && live.cum != null) {
            track(live, null, bottom);
            if (live.tEnd == 0) {
                marker(live);
            }
        }
        // полоса прокрутки панели
        float pb = busy(pMoved);
        lastPanelBar = pMax > 0 ? 0.34F + 0.46F * pb : 0;
        if (pMax > 0 && !unfolding()) {
            vbar(sw - M / 2, actTop, bottom, (bottom - actTop) / (bottom - actTop + pMax), pScroll / pMax, 0.11F + 0.05F * pb, 0.34F + 0.46F * pb);
        }
    }

    /**
     * Minecraft: панель без нити и прорастания — без выбора сводка, при выборе сведения; заголовок панели — как сообщение
     * сервера, у сведений справа «×» снимает выбор; шапка сведений закреплена, разделы прокручиваются.
     */
    private void drawPanelMc(FontRenderer fr, List<Card> cards, int attention, float listR, float sw, float top, float bottom, int scale) {
        float x0 = listR + cg;
        float x1 = sw - lm;
        Card sc = selected == null ? null : find(cards, selected);
        float headY = top + labelH;
        float winTop = sc != null ? headY + dheadH + GAP / 2 : top + labelH - GAP / 2;
        Pass p = new Pass(null, sc != null ? STATIC : SUM, pScroll);
        p.record = true;
        FadeLayer.begin(mc);
        pushClip(listR, winTop, sw - listR, bottom - winTop);
        if (sc != null) {
            p.k = 1;
            drawDetailsBody(fr, sc, liveDetails(sc), x0, x1, headY + dheadH + GAP - pScroll, p);
        } else {
            drawSummary(fr, cards, attention, x0, x1, top + labelH - pScroll, p);
            sumCount = p.k;
        }
        popClip();
        pMax = Float.isNaN(p.contentBottom) ? 0 : Math.max(0, p.contentBottom - bottom);
        pTarget = Math.min(pTarget, pMax);
        FadeLayer.end(mc, scale, listR, winTop, sw - listR, bottom - winTop, winTop, FADE, clamp(pScroll / FADE), clamp((pMax - pScroll) / FADE));
        panelLabelMc(fr, I18n.format(sc != null ? "matterrebirth.fs.details" : "matterrebirth.fs.summary"), x0, x1, top, sc != null);
        if (sc != null) {
            p.k = 0;
            drawDetailsHead(fr, sc, x0, headY, x1, p, true);
        }
        float pb = busy(pMoved);
        lastPanelBar = pMax > 0 ? 0.34F + 0.46F * pb : 0;
        if (pMax > 0 && !unfolding()) {
            vbar(Math.min(sw - M / 2, x1 + 6), winTop, bottom, (bottom - winTop) / (bottom - winTop + pMax), pScroll / pMax,
                    0.11F + 0.05F * pb, 0.34F + 0.46F * pb);
        }
    }

    /** Minecraft: заголовок панели — как сообщение сервера; cross — справа «×», снять выбор (под мышью — жёлтый, как кнопка игры). */
    private void panelLabelMc(FontRenderer fr, String text, float x0, float x1, float y, boolean cross) {
        float right = x1;
        if (cross) {
            String x = "×";
            float w = HelmetHud.width(fr, x, 1);
            float cx = x1 - w - 1;
            int ty = Math.round(y + MC_HEAD / 2 - HelmetHud.textMid(mc, 1));
            boolean hover = mouseX >= cx - 4 && mouseX < cx + w + 4 && mouseY >= y && mouseY < y + MC_HEAD;
            HelmetHud.smallText(mc, fr, x, cx, ty, hover ? MC_HOVER : HudStyle.CHAT_GREY, 1, mcA, true);
            crossHit = new float[]{cx - 4, y, w + 8, MC_HEAD};
            right = cx - 2;
        }
        chatHeader(fr, text, 0xFFFFFF, null, x0, right, y, null, false);
    }

    /**
     * Minecraft: заголовок как сообщение сервера в чате (концепт v4, «chat2»): «[» тёмно-серым, название жирным цветом
     * группы, «]», число серым, тёмно-серая черта до края (зачёркнутые пробелы, как разделители в чате серверов) и справа
     * toggle («[-]» / «[+]» — свернуть, у свёрнутой белым). Высота строки MC_HEAD.
     */
    private void chatHeader(FontRenderer fr, String name, int col, @Nullable String count, float x0, float x1, float y,
                            @Nullable String toggle, boolean on) {
        float a = mcA;
        int ty = Math.round(y + MC_HEAD / 2 - HelmetHud.textMid(mc, 1));
        float x = Math.round(x0);
        HelmetHud.smallText(mc, fr, "[", x, ty, HudStyle.CHAT_DARK_GREY, 1, a, true);
        x += HelmetHud.width(fr, "[", 1) + 1;
        String bold = "\u00a7l" + name;
        HelmetHud.smallText(mc, fr, bold, x, ty, col, 1, a, true);
        x += HelmetHud.width(fr, bold, 1) + 1;
        HelmetHud.smallText(mc, fr, "]", x, ty, HudStyle.CHAT_DARK_GREY, 1, a, true);
        x += HelmetHud.width(fr, "]", 1);
        if (count != null) {
            String c = " " + count;
            HelmetHud.smallText(mc, fr, c, x, ty, HudStyle.CHAT_GREY, 1, a, true);
            x += HelmetHud.width(fr, c, 1);
        }
        float end = x1;
        if (toggle != null) {
            float tw = HelmetHud.width(fr, toggle, 1);
            end = Math.round(x1 - tw - 1);
            HelmetHud.smallText(mc, fr, toggle, end, ty, on ? 0xFFFFFF : HudStyle.CHAT_GREY, 1, a, true);
        }
        int l0 = Math.round(x + 5);
        int l1 = Math.round(end - 6);
        if (l1 > l0 + 4) {
            GlStateManager.disableTexture2D();
            HudStyle.px(l0, ty + 4, l1 - l0, 1, HudDraw.argb(HudStyle.CHAT_DARK_GREY, a));
        }
    }

    /** Minecraft: выбор, как в списке миров игры — серая рамка в пиксель и чёрное поле под полосой. */
    private void selectBox(float x, float y, float w) {
        int bx = Math.round(x) - 3, by = Math.round(y) - 2, bw = Math.round(w) + 6, bh = Math.round(cardH) + 4;
        GlStateManager.disableTexture2D();
        HudStyle.px(bx, by, bw, bh, HudDraw.argb(0x808080, mcA));
        HudStyle.px(bx + 1, by + 1, bw - 2, bh - 2, HudDraw.argb(0x000000, mcA));
    }

    /** Один столбец: сведения поверх списка; разделы под шапкой прокручиваются, полоса — в правом поле. */
    private void drawOverlay(FontRenderer fr, Card c, float x0, float x1, float sw, float top, float bottom, int scale) {
        float headY = top + labelH;
        float dTop = headY + dheadH + GAP / 2;
        Pass p = new Pass(null, STATIC, pScroll);
        p.record = true;
        p.k = 1;
        FadeLayer.begin(mc);
        pushClip(0, dTop, sw, bottom - dTop);
        drawDetailsBody(fr, c, liveDetails(c), x0, x1, headY + dheadH + GAP - pScroll, p);
        popClip();
        pMax = Float.isNaN(p.contentBottom) ? 0 : Math.max(0, p.contentBottom - bottom);
        pTarget = Math.min(pTarget, pMax);
        FadeLayer.end(mc, scale, 0, dTop, sw, bottom - dTop, dTop, FADE, clamp(pScroll / FADE), clamp((pMax - pScroll) / FADE));
        if (mcLook) {
            panelLabelMc(fr, I18n.format("matterrebirth.fs.details"), x0, x1, top, selected != null);
        } else {
            label(fr, I18n.format("matterrebirth.fs.details"), VIOLET, x0 + 1.5F, x1, top, false, false);
        }
        p.k = 0;
        drawDetailsHead(fr, c, x0, headY, x1, p, selected != null);
        float pb = busy(pMoved);
        lastPanelBar = pMax > 0 ? 0.34F + 0.46F * pb : 0;
        if (pMax > 0 && x1 >= sw - M - 0.5F) { // пока сведения въезжают — без полосы
            vbar(sw - M / 2, dTop, bottom, (bottom - dTop) / (bottom - dTop + pMax), pScroll / pMax, 0.11F + 0.05F * pb, 0.34F + 0.46F * pb);
        }
    }

    /** Сведения о машине выбранной карточки: свежие или последние присланные (панель не мигает, пока приходят новые). */
    @Nullable
    private NeuroInfoMessage.Details liveDetails(Card c) {
        NeuroInfoMessage.Details d = details;
        if (d != null && c.is(d)) {
            lastDetails = d;
            return d;
        }
        return lastDetails != null && c.is(lastDetails) ? lastDetails : null;
    }

    // --- нить выбора (шаг 4в; Антон 04.12, раскадровка panel-svedeniy.html) ---

    @Nullable
    private static Card find(List<Card> cards, int[] key) {
        for (Card c : cards) {
            if (Arrays.equals(c.key(), key)) {
                return c;
            }
        }
        return null;
    }

    /** Машина «dim x y z». */
    static String id(int[] key) {
        return key[0] + " " + key[1] + " " + key[2] + " " + key[3];
    }

    /** Запасной выход: нить, которая почему-то не закончилась, через 4 с убирается. */
    private void tidyLinks() {
        Link L = link;
        if (L == null) {
            return;
        }
        if (L.old != null && now - L.t0 > 4000) {
            L.old = null;
        }
        if (L.tEnd != 0 && now - L.tEnd > 4000) {
            link = null;
        }
    }

    /** Конец кадра: ушедшая нить убирается; сводка прорастает, когда разделы сведений втянулись. */
    private void finishLinks() {
        Link L = link;
        if (L != null && L.old != null && !L.old.busy && now - L.t0 > 250) {
            L.old = null;
        }
        if (L != null && L.tEnd != 0) {
            sumIn = L.tEnd + (long) L.gone;
            if (!L.busy && now - L.tEnd > 250) {
                link = null;
            }
        } else if (L != null && sumOut > 0 && now - sumOut > 600) {
            sumIn = 0; // сводка втянулась, пока выбран клон
        }
        if (link == null) {
            sumOut = 0;
            if (sumIn > 0 && !sumBusy && now > sumIn) {
                sumIn = 0;
            }
        }
    }

    /** Рамки выбранной (и уходящей) карточки и ветки нити от них к дорожке — в слое списка. */
    private void drawCardThreads(List<Card> cards, float top, float bottom) {
        Link L = link;
        if (L == null) {
            return;
        }
        Link old = L.old;
        if (old != null) {
            place(old, cards, top, bottom);
        }
        place(L, cards, top, bottom);
        if (old != null) {
            drawCardThread(old, old.tEnd == 0 ? L : null);
        }
        drawCardThread(L, null);
    }

    /** Путь ветки и место встречи с дорожкой по раскладке этого кадра; карточка за краем списка — к метке. */
    private void place(Link x, List<Card> cards, float top, float bottom) {
        float[] r = cardRects.get(x.id);
        x.path = null;
        x.cum = null;
        x.rect = r;
        if (r == null) {
            return;
        }
        Card c = find(cards, x.key);
        if (c != null) {
            x.color = c.color;
        }
        float my = (r[1] + r[3]) / 2;
        x.vis = Math.min(clamp((my - top - 5) / 12.5F), clamp((bottom - 5 - my) / 12.5F));
        x.path = path(r, threadX);
        x.cum = cum(x.path);
        x.len = x.cum[x.cum.length - 1];
        x.v = Math.max(VEL, x.len / REACH_MS);
        x.reach = 60 + x.len / x.v;
        x.up = my < (top + bottom) / 2;
        x.kx = Math.max(M + 7, r[2] - 15);
        x.ky = x.up ? top - GAP / 2 : bottom + GAP;
        x.jy = x.vis >= 0.5F ? x.path[x.path.length - 1] : x.ky;
    }

    private void drawCardThread(Link x, @Nullable Link newer) {
        if (x.cum == null) {
            return;
        }
        float e = now - x.t0;
        float a = 0;
        float b = Math.min(x.len, (e - 60) * x.v);
        float fa = clamp(e / 200);
        boolean live = x.tEnd == 0 && newer == null;
        if (newer != null) { // смена карточки: старая ветка втягивается в дорожку
            float eN = now - newer.t0;
            a = eN * x.v * 1.5F;
            fa *= 1 - clamp(eN / 200);
        } else if (x.tEnd != 0) { // снят выбор: после разделов и дорожки нить уходит в карточку
            float e2 = now - x.tEnd;
            float tG = offReach(x);
            float v = x.v * 1.5F; // как по дорожке, но длинная ветка — не дольше REACH_MS / 1,5
            b = Math.min(b, x.len - Math.max(0, e2 - tG) * v);
            fa = Math.min(fa, 1 - clamp((e2 - tG - x.len / v) / 200));
        }
        float[] r = x.rect;
        GlStateManager.disableTexture2D();
        if (fa > 0 && r[4] == 0) { // рамка цвета состояния вокруг карточки
            HudDraw.ring(r[0] - 1, r[1] - 1, r[2] - r[0] + 2, r[3] - r[1] + 2, R + 1, 1, HudDraw.argb(x.color, 0.95F * fa));
        }
        if (b > a && x.vis > 0) {
            cable(cut(x.path, x.cum, a, b), x.color, x.vis);
        }
        if (live) {
            if (b < x.len) {
                x.busy = true;
                if (b > 0 && x.vis > 0) {
                    float[] p = at(x.path, x.cum, b);
                    tip(p[0], p[1], x.vis);
                }
            }
            // один белый импульс от карточки
            float ip = (e - 200) * PULSE * x.v;
            if (ip > 0 && ip - PULSE_LEN < x.len && x.vis > 0) {
                pulse(cut(x.path, x.cum, ip - PULSE_LEN, Math.min(ip, x.len)), x.vis);
            }
        } else if (fa > 0 || b > a) {
            x.busy = true;
        }
    }

    /** Снят выбор: через сколько мс дорожка втянется до места встречи. */
    private static float offReach(Link x) {
        float d = Float.isNaN(x.top) ? 0 : Math.max(x.jy - x.top, x.bot - x.jy);
        return OFF_DELAY + Math.max(0, d) / OFF_VEL;
    }

    /** Дорожка выбранного: от шапки (или места встречи, если оно выше) до нижней видимой ветки (или места встречи). */
    private void span(Link x, Pass p, float bottom) {
        if (x.tEnd != 0 || x.cum == null || Float.isNaN(p.headMid)) {
            return; // снятый держит прежнюю
        }
        float lm = Float.isNaN(p.lastMid) ? p.headMid : Math.max(p.headMid, Math.min(bottom, p.lastMid));
        x.top = Math.min(p.headMid, x.jy);
        x.bot = Math.max(lm, x.jy);
    }

    /**
     * Дорожка между списком и панелью: растёт от места встречи вверх и вниз, по ней бежит импульс. Смена карточки —
     * старый цвет остаётся только там, куда волна нового ещё не дошла (newer — новый выбор). Снят выбор — концы
     * втягиваются к месту встречи.
     */
    private void track(Link x, @Nullable Link newer, float bottom) {
        if (Float.isNaN(x.top)) {
            return;
        }
        float gx = threadX;
        float j = x.jy;
        float top = x.top;
        float bot = x.bot;
        float e = now - x.t0;
        float ex = e >= x.reach ? (e - x.reach) * VEL : -1;
        if (newer != null) {
            if (ex < 0) {
                return;
            }
            float eN = now - newer.t0;
            float jn = newer.jy;
            if (!Float.isNaN(newer.top)) { // лишнее за пределами новой дорожки уходит, когда волна дошла до её края
                if (top < newer.top) {
                    top = Math.min(newer.top, top + Math.max(0, eN - newer.reach - (jn - newer.top) / VEL) * VEL);
                }
                if (bot > newer.bot) {
                    bot = Math.max(newer.bot, bot - Math.max(0, eN - newer.reach - (newer.bot - jn) / VEL) * VEL);
                }
            }
            top = Math.max(top, j - ex);
            bot = Math.min(bot, j + ex);
            float w = eN >= newer.reach ? (eN - newer.reach) * VEL : -1;
            if (w < 0) {
                seg(gx, top, gx, bot, x.color, 1);
                x.busy = true;
                return;
            }
            float fu = jn - w;
            float fd = jn + w;
            if (fu > top) {
                seg(gx, top, gx, Math.min(bot, fu), x.color, 1);
            }
            if (fd < bot) {
                seg(gx, Math.max(top, fd), gx, bot, x.color, 1);
            }
            if (fu > top && Math.min(bot, fu) > top || fd < bot && Math.max(top, fd) < bot) {
                x.busy = true;
            }
            return;
        }
        if (ex < 0) {
            return;
        }
        float yu = Math.max(top, j - ex);
        float yd = Math.min(bot, j + ex);
        if (x.tEnd != 0) {
            float r = Math.max(0, now - x.tEnd - OFF_DELAY) * OFF_VEL;
            yu = Math.max(yu, Math.min(j, top + r));
            yd = Math.min(yd, Math.max(j, bot - r));
            seg(gx, yu, gx, j, x.color, 1);
            seg(gx, j, gx, yd, x.color, 1);
            if (yd - yu > 0.5F) {
                x.busy = true;
            }
            return;
        }
        seg(gx, yu, gx, j, x.color, 1);
        seg(gx, j, gx, yd, x.color, 1);
        if (yu > top) {
            tip(gx, yu, 1);
        }
        if (yd < bot) {
            tip(gx, yd, 1);
        }
        if (yu > top || yd < bot) {
            x.busy = true;
        }
        // карточка у самого края: дорожка тянется и к ней, и к метке — каждая со своей прозрачностью
        if (x.vis > 0 && x.vis < 1 && yu <= top && yd >= bot) {
            float other = x.vis >= 0.5F ? x.ky : x.path[x.path.length - 1];
            float a = x.vis >= 0.5F ? 1 - x.vis : x.vis;
            if (other < top) {
                seg(gx, other, gx, top, x.color, a);
            } else if (other > bot) {
                seg(gx, bot, gx, other, x.color, a);
            }
        }
        // импульс: с ветки на дорожку, от места встречи вверх и вниз
        float ie = (e - 200) * PULSE * x.v - x.len;
        if (ie > 0) {
            for (int s = -1; s <= 1; s += 2) {
                float lim = s < 0 ? top : bot;
                float ya = j + s * Math.max(0, ie - PULSE_LEN);
                float yb = j + s * ie;
                ya = s < 0 ? Math.max(lim, ya) : Math.min(lim, ya);
                yb = s < 0 ? Math.max(lim, yb) : Math.min(lim, yb);
                if (Math.abs(yb - ya) > 0.5F) {
                    pulse(new float[]{gx, ya, gx, yb}, 1);
                }
            }
        }
        if (ie - PULSE_LEN < Math.max(j - top, bot - j)) {
            x.busy = true;
        }
    }

    /** Метка ▲ над списком (▼ под ним): выбранная карточка уехала за край — нить перецепляется на неё (Антон 04.12). */
    private void marker(Link x) {
        float a = (1 - x.vis) * clamp((now - x.t0) / 200F);
        if (a <= 0.01F) {
            return;
        }
        lastMarker = x.up ? "up" : "down";
        float kx = x.kx;
        float ky = x.ky;
        markerHit = new float[]{kx - 7, ky - 3.5F, 14, 7};
        boolean hover = inside(markerHit, mouseX, mouseY);
        seg(kx + 5.5F, ky, threadX, ky, x.color, a);
        GlStateManager.disableTexture2D();
        int fill = HudDraw.argb(hover ? 0x2A2140 : 0x141020, 0.85F * a);
        HudDraw.fillRounded(kx - 5.5F, ky - 2, 11, 4, 2, fill, fill);
        HudDraw.ring(kx - 5.5F, ky - 2, 11, 4, 2, hover ? 0.5F : 0.375F, HudDraw.argb(x.color, a));
        int c = HudDraw.argb(x.color, a);
        float d = x.up ? -1 : 1;
        HudDraw.line(kx - 2, ky - d, kx, ky + d, 0.625F, c);
        HudDraw.line(kx, ky + d, kx + 2, ky - d, 0.625F, c);
    }

    /**
     * Начало раздела панели: ветка нити от дорожки к его полоске, рост слева направо со светящейся кромкой (или
     * втягивание справа налево). name — имя для автотеста (null — не записывать). false — раздела в этом кадре не
     * видно; иначе нарисовать его и вызвать secEnd.
     */
    private boolean secBegin(Pass p, @Nullable String name, float x0, float y, float x1, float h) {
        int k = p.k++;
        if (p.record && name != null) {
            lastSections += (lastSections.isEmpty() ? "" : "|") + name;
        }
        float mid = y + h / 2;
        if (k == 0 && p.kind != SUM) {
            p.headMid = mid;
        } else {
            if (Float.isNaN(p.firstTop)) {
                p.firstTop = y;
            }
            p.lastMid = mid;
            float b = y + h + p.scroll;
            p.contentBottom = Float.isNaN(p.contentBottom) ? b : Math.max(p.contentBottom, b);
        }
        progress(p, k, name == null ? "#" + k : name, y, y + h);
        float sp = prog[0];
        float bp = prog[1];
        p.clipped = false;
        if (p.link != null && bp > 0 && threadX >= 0) {
            float bx = x0 + 3.4F; // в цветную полоску раздела
            seg(threadX, mid, threadX + (bx - threadX) * bp, mid, p.link.color, p.branchA);
        }
        float[] clip = clips.peek();
        if (sp <= 0 || clip != null && (y + h + 4 < clip[1] || y - 4 > clip[3])) {
            return false;
        }
        if (sp < 1) {
            float q = 1 - (1 - sp) * (1 - sp) * (1 - sp);
            p.edgeX = x0 + (x1 - x0 + 1) * q;
            p.edgeY = y;
            p.edgeH = h;
            p.edgeP = sp;
            p.edgeColor = progEdge;
            pushClip(x0 - 4, y - 4, p.edgeX - x0 + 4, h + 8);
            p.clipped = true;
        }
        return true;
    }

    /** Конец раздела: светящаяся кромка, пока раздел растёт или втягивается. */
    private void secEnd(Pass p) {
        if (!p.clipped) {
            return;
        }
        popClip();
        p.clipped = false;
        float a = 1 - p.edgeP;
        GlStateManager.disableTexture2D();
        HudDraw.line(p.edgeX, p.edgeY + 1.5F, p.edgeX, p.edgeY + p.edgeH - 1.5F, 3, HudDraw.argb(p.edgeColor, 0.22F * a));
        HudDraw.line(p.edgeX, p.edgeY + 1.5F, p.edgeX, p.edgeY + p.edgeH - 1.5F, 1, HudDraw.argb(p.edgeColor, a));
    }

    /**
     * Сколько видно раздела k (prog[0], ≤0 — нет, ≥1 — целиком) и его ветки (prog[1]) и цвет кромки (progEdge).
     * Выбран — ветка от дорожки и рост, когда дорожка от места встречи дошла до раздела; снят — втягивание к месту
     * встречи; смена — волна нового цвета от места встречи новой ветки; сводка — втягивается при выборе, прорастает,
     * когда разделы сведений втянулись (раскадровка, времена — оттуда же).
     */
    private void progress(Pass p, int k, String key, float y0, float y1) {
        if (mcLook) { // Minecraft: без нити и прорастания — разделы сразу на месте (проявляются вместе со всем, mcA)
            prog[0] = 1;
            prog[1] = 0;
            progEdge = NEUTRAL;
            return;
        }
        float sp = 1;
        float bp = 1;
        int edge = NEUTRAL;
        float mid = (y0 + y1) / 2;
        Link x = p.link;
        if (p.kind == SUM) {
            if (unfolding()) { // разворот и сворачивание: разделы сводки друг за другом (шаг 4г)
                sp = Math.min(sp, (u - SUM_START - k * SUM_STEP) / GROW_MS);
            }
            if (sumIn > 0) {
                sp = Math.min(sp, (now - sumIn - k * 60) / GROW_MS);
            }
            if (sumOut > 0) {
                sp = Math.min(sp, 1 - (now - sumOut - k * 20) / SHRINK_MS);
            }
            if (sp < 1) {
                sumBusy = true;
            }
            bp = 0;
        } else if (x != null) {
            edge = x.color;
            float e = now - x.t0;
            float tk = Math.max(x.reach + Math.abs(mid - x.jy) / VEL, x.from);
            Float seen = x.seen.get(key);
            if (seen == null) { // раздел появился позже (сведения пришли) — растёт с этого мгновения
                seen = e;
                x.seen.put(key, seen);
            }
            tk = Math.max(tk, seen);
            for (float[] o : x.oldSecs) {
                if (o[0] < y1 && o[1] > y0) {
                    tk = Math.max(tk, o[2]); // на этом месте ещё уходит раздел прошлого выбора
                }
            }
            sp = (e - tk - BRANCH_MS) / GROW_MS;
            bp = easeOut((e - tk) / BRANCH_MS);
            if (p.kind == LIVE) {
                if (sp < 1) {
                    x.busy = true;
                }
            } else if (p.kind == OFF) {
                float e2 = now - x.tEnd;
                float d = Float.isNaN(x.top) ? 0 : mid < x.jy ? mid - x.top : x.bot - mid;
                float tq = OFF_DELAY + Math.max(0, d) / OFF_VEL;
                x.gone = Math.max(x.gone, tq);
                sp = Math.min(sp, 1 - (e2 - (tq - 290)) / SHRINK_MS);
                bp = Math.min(bp, 1 - (e2 - (tq - 90)) / BRANCH_MS);
            } else if (p.kind == SWITCH_OUT && link != null) {
                Link n = link;
                float eN = now - n.t0;
                float near = Math.max(y0, Math.min(y1, n.jy));
                float rk = n.reach + Math.abs(near - n.jy) / VEL;
                n.oldSecs.add(new float[]{y0, y1, rk + SHRINK_MS});
                sp = Math.min(sp, 1 - (eN - rk) / SHRINK_MS);
                bp = Math.min(bp, 1 - (eN - rk - SHRINK_MS) / BRANCH_MS);
                edge = n.color;
            }
            if (p.kind != LIVE && (sp > 0 || bp > 0)) {
                x.busy = true;
            }
        }
        prog[0] = sp;
        prog[1] = clamp(bp);
        progEdge = edge;
    }

    /** Путь ветки от правого края карточки r (x0, y0, x1, y1) к дорожке gx; не у дорожки — по зазору столбцов вниз в зазор под рядом. */
    private static float[] path(float[] r, float gx) {
        float my = (r[1] + r[3]) / 2;
        float[] p = new float[32];
        int n = 0;
        p[n++] = r[2];
        p[n++] = my;
        if (gx - r[2] > 10) {
            float x1 = r[2] + GAP / 2;
            float yy = r[3] + GAP / 2;
            float rr = 1.75F;
            p[n++] = x1 - rr;
            p[n++] = my;
            n = corner(p, n, x1, my, x1 - rr, my, x1, my + rr);
            p[n++] = x1;
            p[n++] = yy - rr;
            n = corner(p, n, x1, yy, x1, yy - rr, x1 + rr, yy);
            p[n++] = gx;
            p[n++] = yy;
        } else {
            p[n++] = gx;
            p[n++] = my;
        }
        return Arrays.copyOf(p, n);
    }

    /** Скругление угла: кривая от (ax, ay) к (bx, by) с вершиной (cx, cy), 6 точек. */
    private static int corner(float[] p, int n, float cx, float cy, float ax, float ay, float bx, float by) {
        for (int i = 1; i <= 6; i++) {
            float q = i / 6F;
            float a = 1 - q;
            p[n++] = a * a * ax + 2 * a * q * cx + q * q * bx;
            p[n++] = a * a * ay + 2 * a * q * cy + q * q * by;
        }
        return n;
    }

    /** Длина пути до каждой точки. */
    private static float[] cum(float[] p) {
        float[] c = new float[p.length / 2];
        for (int i = 1; i < c.length; i++) {
            c[i] = c[i - 1] + (float) Math.hypot(p[2 * i] - p[2 * i - 2], p[2 * i + 1] - p[2 * i - 1]);
        }
        return c;
    }

    /** Часть пути от длины a до длины b или null. */
    @Nullable
    private static float[] cut(float[] p, float[] c, float a, float b) {
        a = Math.max(0, a);
        b = Math.min(c[c.length - 1], b);
        if (b - a < 0.05F) {
            return null;
        }
        float[] out = new float[p.length + 4];
        int n = 0;
        for (int i = 1; i < c.length; i++) {
            float s0 = c[i - 1];
            float s1 = c[i];
            if (s1 < a) {
                continue;
            }
            if (s0 > b) {
                break;
            }
            float sg = s1 - s0 > 1e-5F ? s1 - s0 : 1;
            if (n == 0) {
                float t = clamp((a - s0) / sg);
                out[n++] = p[2 * i - 2] + (p[2 * i] - p[2 * i - 2]) * t;
                out[n++] = p[2 * i - 1] + (p[2 * i + 1] - p[2 * i - 1]) * t;
            }
            float t = clamp((b - s0) / sg);
            float x = p[2 * i - 2] + (p[2 * i] - p[2 * i - 2]) * t;
            float y = p[2 * i - 1] + (p[2 * i + 1] - p[2 * i - 1]) * t;
            if (Math.abs(x - out[n - 2]) + Math.abs(y - out[n - 1]) > 1e-4F) {
                out[n++] = x;
                out[n++] = y;
            }
        }
        return n >= 4 ? Arrays.copyOf(out, n) : null;
    }

    /** Точка пути на длине s. */
    private static float[] at(float[] p, float[] c, float s) {
        for (int i = 1; i < c.length; i++) {
            if (c[i] >= s) {
                float t = clamp((s - c[i - 1]) / Math.max(1e-5F, c[i] - c[i - 1]));
                return new float[]{p[2 * i - 2] + (p[2 * i] - p[2 * i - 2]) * t, p[2 * i - 1] + (p[2 * i + 1] - p[2 * i - 1]) * t};
            }
        }
        return new float[]{p[p.length - 2], p[p.length - 1]};
    }

    /** Нить: тёмная оболочка, ореол и тонкая светящаяся жила (как нити групп в раскадровке). */
    private void cable(@Nullable float[] p, int color, float a) {
        if (p == null || a <= 0.01F) {
            return;
        }
        GlStateManager.disableTexture2D();
        HudDraw.polyline(p, 0.9F, HudDraw.argb(0x08060E, 0.6F * a));
        HudDraw.polyline(p, 2.05F, HudDraw.argb(color, 0.13F * a));
        HudDraw.polyline(p, 1.05F, HudDraw.argb(color, 0.3F * a));
        HudDraw.polyline(p, Math.max(0.3F, 1.2F * px), HudDraw.argb(color, a)); // не тоньше экранного пикселя
    }

    private void seg(float x0, float y0, float x1, float y1, int color, float a) {
        if (Math.abs(x1 - x0) + Math.abs(y1 - y0) >= 0.1F) {
            cable(new float[]{x0, y0, x1, y1}, color, a);
        }
    }

    /** Белый импульс по нити. */
    private void pulse(@Nullable float[] p, float a) {
        if (p == null) {
            return;
        }
        GlStateManager.disableTexture2D();
        HudDraw.polyline(p, 2.4F, HudDraw.argb(0xFFFFFF, 0.16F * a));
        HudDraw.polyline(p, 1.2F, HudDraw.argb(0xFFFFFF, 0.4F * a));
        HudDraw.polyline(p, Math.max(0.4F, 1.2F * px), HudDraw.argb(0xFFFFFF, 0.95F * a));
    }

    /** Светящийся кончик растущей нити. */
    private void tip(float x, float y, float a) {
        GlStateManager.disableTexture2D();
        HudDraw.radial(x, y, 0.6F, 3, HudDraw.argb(0xFFFFFF, a), HudDraw.argb(0xFFFFFF, 0));
    }

    // --- прокрутка ---

    /** Тонкая полоса прокрутки: дорожка и ползунок (доля видимого frac, положение pos 0..1). */
    private void vbar(float xc, float y0, float y1, float frac, float pos, float trackA, float handleA) {
        float w = 1.5F;
        float len = y1 - y0;
        if (len <= 0 || handleA <= 0) {
            return;
        }
        float h = Math.max(12, len * Math.min(1, frac));
        float y = y0 + (len - h) * clamp(pos);
        GlStateManager.disableTexture2D();
        int t = HudDraw.argb(0xFFFFFF, trackA);
        HudDraw.fillRounded(xc - w / 2, y0, w, len, w / 2, t, t);
        int c = HudDraw.argb(0xFFFFFF, handleA);
        HudDraw.fillRounded(xc - w / 2, y, w, h, w / 2, c, c);
    }

    /** 1, пока едет и ещё секунду после, затем за 0,3 с гаснет до 0 (Антон 04.12). */
    private float busy(long moved) {
        return 1 - clamp((now - moved - 1000) / 300F);
    }

    private static float clamp(float v) {
        return v < 0 ? 0 : v > 1 ? 1 : v;
    }

    private static float easeOut(float v) {
        float q = 1 - clamp(v);
        return 1 - q * q * q;
    }

    /** Обрезка рисования прямоугольником (пиксели интерфейса), внутри текущей. */
    private void pushClip(float x, float y, float w, float h) {
        float[] r = {x, y, x + Math.max(0, w), y + Math.max(0, h)};
        float[] o = clips.peek();
        if (o != null) {
            r[0] = Math.max(r[0], o[0]);
            r[1] = Math.max(r[1], o[1]);
            r[2] = Math.min(r[2], o[2]);
            r[3] = Math.min(r[3], o[3]);
        }
        clips.push(r);
        applyClip(r);
    }

    private void popClip() {
        clips.pop();
        float[] o = clips.peek();
        if (o == null) {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
        } else {
            applyClip(o);
        }
    }

    private void applyClip(float[] r) {
        float f = 1 / px;
        int x0 = Math.round(r[0] * f);
        int x1 = Math.round(r[2] * f);
        int y0 = Math.round(r[1] * f);
        int y1 = Math.round(r[3] * f);
        GL11.glEnable(GL11.GL_SCISSOR_TEST);
        GL11.glScissor(x0, mc.displayHeight - y1, Math.max(0, x1 - x0), Math.max(0, y1 - y0));
    }

    /** Нить выбора (Антон 04.12): ветка от карточки к дорожке между списком и панелью, по дорожке — ветки в разделы. */
    private static final class Link {
        final int[] key;
        final String id;
        final long t0;
        int color;
        /** Когда сняли выбор (0 — выбран). */
        long tEnd;
        /** Уходящий выбор: при смене карточки или ещё втягивающийся после снятия. */
        @Nullable
        Link old;
        /** Сведения и прокрутка панели на момент ухода. */
        @Nullable
        NeuroInfoMessage.Details det;
        float scroll;
        /** Раньше этого (мс от t0) разделы не растут: сводка ещё втягивается или прошлые сведения уходят. */
        float from;
        /** Раскладка кадра: карточка, путь ветки, длины, место встречи, видимость карточки, метка. */
        @Nullable
        float[] rect;
        @Nullable
        float[] path;
        @Nullable
        float[] cum;
        float len;
        float v = VEL;
        float reach;
        float jy;
        float vis = 1;
        float kx;
        float ky;
        boolean up;
        /** Дорожка: верх и низ (у снятого — какой была). */
        float top = Float.NaN;
        float bot = Float.NaN;
        /** Снят выбор: через сколько мс втянулся последний раздел. */
        float gone;
        /** В этом кадре что-то ещё растёт или уходит. */
        boolean busy;
        final Map<String, Float> seen = new HashMap<>();
        /** Разделы прошлого выбора в этом кадре: верх, низ, когда уйдут (мс от t0). */
        final List<float[]> oldSecs = new ArrayList<>();

        Link(int[] key, long t0, int color) {
            this.key = key;
            this.id = id(key);
            this.t0 = t0;
            this.color = color;
        }
    }

    /** Разделы панели в этом кадре: чьи, как, с какой прокруткой; что нарисовано (для дорожки и предела прокрутки). */
    private static final class Pass {
        @Nullable
        final Link link;
        final int kind;
        final float scroll;
        /** Приставка имён полос (у уходящих свои значения). */
        final String bars;
        boolean record;
        int k;
        float headMid = Float.NaN;
        float lastMid = Float.NaN;
        float firstTop = Float.NaN;
        float contentBottom = Float.NaN;
        boolean clipped;
        float edgeX;
        float edgeY;
        float edgeH;
        float edgeP;
        int edgeColor;
        /** Яркость ветки нити в следующий раздел: у разделов не с причиной беды приглушена, как их полоска. */
        float branchA = 1;

        Pass(@Nullable Link link, int kind, float scroll) {
            this.link = link;
            this.kind = kind;
            this.scroll = scroll;
            this.bars = link == null ? "" : link.id + ":";
        }
    }

    /** y заголовка шапки: середина строки — на середине шапки. */
    private float headTitleY() {
        return HelmetHud.snap(mc, M + HEAD_H / 2 - HelmetHud.textMid(mc, 1));
    }

    /** Шапка: a — стекло и подписи, ta — заголовок (при развороте в него переезжает надпись строки). */
    private void drawHeader(FontRenderer fr, float sw, int total, int attention, float a, float ta) {
        if (mcLook) { // как заголовки экранов игры: по центру, ниже серым число клонов и сколько требуют внимания
            String title = I18n.format("matterrebirth.panel.title");
            HelmetHud.smallText(mc, fr, title, Math.round(sw / 2 - HelmetHud.width(fr, title, 1) / 2), M - 2, 0xFFFFFF, 1, a, true);
            String cnt = clones(total) + " · " + attentionText(attention);
            HelmetHud.smallText(mc, fr, cnt, Math.round(sw / 2 - HelmetHud.width(fr, cnt, 1) / 2), M + 9, HudStyle.CHAT_GREY, 1, a, true);
            return;
        }
        NeuroPanel.glass(M, M, sw - 2 * M, HEAD_H, a, HEAD_TINT);
        String title = I18n.format("matterrebirth.panel.title");
        NeuroPanel.text(fr, title, M + 7, headTitleY(), WHITE, ta);
        float s = HelmetHud.smallScale(mc);
        float cx = M + 7 + fr.getStringWidth(title) + 7.5F;
        String cnt = clones(total) + " · " + attentionText(attention);
        float right = sw - M - 7;
        float ty = M + HEAD_H / 2 - HelmetHud.textMid(mc, s); // середина строки — на середине шапки, как у заголовка
        if (cx + HelmetHud.width(fr, cnt, s) < right) {
            HelmetHud.smallText(mc, fr, cnt, cx, ty, VIOLET, s, a, false);
            String hint = I18n.format("matterrebirth.fs.hint");
            float hw = HelmetHud.width(fr, hint, s);
            if (cx + HelmetHud.width(fr, cnt, s) + 15 + hw < right) { // подсказка — только если влезает
                HelmetHud.smallText(mc, fr, hint, right - hw, ty, GREY, s, a, false);
            }
        }
    }

    /** Стекло строки «Нейросвязь» перетекает в шапку; кольца и счётчики мест гаснут (шаг 4г). */
    private void drawMorph(float[] st, float sw) {
        if (mcLook) { // Minecraft: табло просто гаснет, на его месте ничего не перетекает
            float ra = 1 - clamp(u / 200);
            if (ra > 0.01F) {
                float kh = HudScale.k(mc);
                HudScale.begin(mc);
                HelmetHud.drawStrip(mc, st[0] / kh, st[1] / kh, Math.round(st[2] / kh), ra, HelmetHud.ALL, 1);
                HudScale.end();
            }
            return;
        }
        float k = easeOut(u / MORPH_MS);
        float ga = 1 - clamp((u - 500) / 160);
        if (ga > 0) {
            float kh = HudScale.k(mc);
            NeuroPanel.glass(lerp(st[0], M, k), lerp(st[1], M, k), lerp(st[2], sw - 2 * M, k), lerp(HelmetHud.STRIP_H * kh, HEAD_H, k), ga, HEAD_TINT);
        }
        float ra = 1 - clamp(u / 140);
        if (ra > 0.01F) { // кольца и счётчики строки — в масштабе HUD, там, где их держал HUD
            float kh = HudScale.k(mc);
            HudScale.begin(mc);
            HelmetHud.drawStrip(mc, st[0] / kh, st[1] / kh, Math.round(st[2] / kh), ra, HelmetHud.REST, 1);
            HudScale.end();
        }
    }

    /**
     * Ядра мест строки летят по дугам к ядрам подписей своих групп, мягко пульсируя; уменьшаются до размера ядра
     * подписи. Подпись за краем списка — ядро долетает до края и растворяется (Антон 04.12: вылет за край выглядел бы
     * недоработкой). Пустые места гаснут вместе со строкой. Рисуется поверх всего, на экране (свечение — не в слое).
     */
    private void drawCores(int[] counts, float[] st, float top, float bottom) {
        float pul = HelmetHud.pulse();
        float time = coreTime();
        float kh = HudScale.k(mc); // ядра вылетают из строки HUD её размера (свой масштаб HUD, шаг 5)
        for (int g = 0; g < NeuroPanel.SLOTS; g++) {
            float fx = HelmetHud.slotX(st[0] / kh, Math.round(st[2] / kh), g) * kh;
            float fy = st[1] + HelmetHud.STRIP_H / 2F * kh;
            int col = NeuroPanel.SLOT_COLOR[g];
            float[] tint = g == NeuroPanel.SLOT_DEAD ? DEAD_TINT : null;
            float[] to = labelCores[g];
            if (counts[g] == 0 || to == null) {
                float a = (1 - clamp(u / 140)) * 80 / 255F;
                if (a > 0.01F) {
                    NeuroPanel.drawCore(mc, NeuroPanel.SLOT_CORE[g], fx - 6 * kh, fy - 6 * kh, 12 * kh, a, (26 + g * 3) % 64, tint);
                }
                continue;
            }
            float a0 = g == NeuroPanel.SLOT_NO_LINK ? 100 / 255F : 1;
            float a1 = g == NeuroPanel.SLOT_NO_LINK ? 0.63F : 1;
            float p = (u - CORE_START - g * CORE_STEP) / CORE_FLY;
            if (p <= 0) {
                HudDraw.glow(fx, fy, 10 * kh, col, 0.6F * pul);
                NeuroPanel.drawCore(mc, NeuroPanel.SLOT_CORE[g], fx - 6 * kh, fy - 6 * kh, 12 * kh, a0, time, tint);
                continue;
            }
            float ex = to[0];
            float ey = Math.max(top + 4, Math.min(bottom - 4, to[1]));
            boolean hid = ey != to[1];
            float q = HelmetHud.easeInOut(Math.min(1, p));
            float cx = Math.max(fx, ex) + 65;
            float cy = Math.min(fy, ey) + 15;
            float b = 1 - q;
            float x = b * b * fx + 2 * b * q * cx + q * q * ex;
            float y = b * b * fy + 2 * b * q * cy + q * q * ey;
            float fade = hid ? 1 - clamp((p - 0.5F) / 0.5F) : 1;
            float after = p < 1 ? 1 : 0.55F * (1 - clamp((u - land(g)) / 500));
            HudDraw.glow(x, y, lerp(10 * kh, 7.5F, q), col, 0.6F * pul * after * fade);
            float sz = lerp(12 * kh, 8, q);
            if (fade > 0.01F) {
                NeuroPanel.drawCore(mc, NeuroPanel.SLOT_CORE[g], x - sz / 2, y - sz / 2, sz, lerp(a0, a1, q) * fade, time, tint);
            }
        }
    }

    /** Строка «Нейросвязь» в HUD: x, y, ширина; HUD её не рисовал — на обычном месте под бронёй. */
    private float[] stripPlace(FontRenderer fr) {
        if (strip != null) {
            return strip;
        }
        float kh = HudScale.k(mc); // в единицах игры; у HUD свой масштаб (шаг 5)
        return new float[]{HelmetHud.MARGIN * kh, (HelmetHud.MARGIN + HelmetHud.armorH() + 3) * kh, HelmetHud.width(fr) * kh};
    }

    /** Светящаяся кромка прорастающей карточки. */
    private static void edge(float x, float y, float h, int color, float a) {
        GlStateManager.disableTexture2D();
        HudDraw.line(x, y + 1.5F, x, y + h - 1.5F, 3, HudDraw.argb(color, 0.22F * a));
        HudDraw.line(x, y + 1.5F, x, y + h - 1.5F, 1, HudDraw.argb(color, a));
    }

    private static int labelColor(int g) {
        return g == NeuroPanel.SLOT_DEAD ? DEAD_LABEL : NeuroPanel.SLOT_COLOR[g];
    }

    private static float lerp(float a, float b, float k) {
        return a + (b - a) * k;
    }

    /** Подпись как в Проводнике: [ядро] текст, тонкая черта до правого края, стрелка свернуть (▾ / ▸). */
    /** core — рисовать ядро (при развороте и сворачивании его рисует drawCores: оно прилетает из строки). */
    private void drawGroupLabel(FontRenderer fr, int g, int count, float x0, float x1, float y, boolean core) {
        boolean shut = SHUT[g];
        if (mcLook) {
            int col = g == NeuroPanel.SLOT_NO_LINK ? HudStyle.CHAT_GREY : HudStyle.GROUP_CHAT[g];
            chatHeader(fr, I18n.format("matterrebirth.fs.group." + g), col, String.valueOf(count), x0, x1, y, shut ? "[+]" : "[-]", shut);
            return;
        }
        int col = labelColor(g);
        int tc = shut ? SOFT : col;
        if (core) {
            NeuroPanel.drawCore(mc, NeuroPanel.SLOT_CORE[g], x0 + 1.5F, y + 0.5F, 8, g == NeuroPanel.SLOT_NO_LINK ? 0.63F : 1,
                    coreTime(), g == NeuroPanel.SLOT_DEAD ? DEAD_TINT : null);
        }
        String text = I18n.format("matterrebirth.fs.group." + g) + " · " + count;
        label(fr, text, tc, x0 + 12, x1, y, true, shut);
    }

    /** Текст подписи от tx, черта до x1 и стрелка (arrow). */
    private void label(FontRenderer fr, String text, int tc, float tx, float x1, float y, boolean arrow, boolean shut) {
        float s = HelmetHud.smallScale(mc);
        HelmetHud.smallText(mc, fr, text, tx, y + 4.5F - HelmetHud.textMid(mc, s), tc, s, 1, false); // на одной линии с ядром и чертой
        float px = 1F / new ScaledResolution(mc).getScaleFactor();
        float lx = tx + HelmetHud.width(fr, text, s) + 4.5F;
        GlStateManager.disableTexture2D();
        HudDraw.line(lx, y + 4.5F, x1 - (arrow ? 10 : 1.5F), y + 4.5F, px, HudDraw.argb(tc, shut ? 0.14F : 0.27F));
        if (arrow) {
            float ax = x1 - 4.5F;
            float ay = y + 4.5F;
            int c = HudDraw.argb(tc, 1);
            if (shut) {
                HudDraw.line(ax - 0.75F, ay - 1.75F, ax + 1, ay, 0.75F, c);
                HudDraw.line(ax + 1, ay, ax - 0.75F, ay + 1.75F, 0.75F, c);
            } else {
                HudDraw.line(ax - 1.75F, ay - 1, ax, ay + 0.75F, 0.75F, c);
                HudDraw.line(ax, ay + 0.75F, ax + 1.75F, ay - 1, 0.75F, c);
            }
        }
    }

    /** Фигуры карточки (свечение беды, стекло, полоска, кольцо): только HudDraw, годится для пачки. */
    private void drawCardShapes(Card v, float x, float y, float w) {
        boolean off = v.slot == NeuroPanel.SLOT_NO_LINK;
        if (mcLook) {
            drawEntryBarMc(v, x, y, w);
            return;
        }
        float f = cardFade; // прорастание при развороте
        float a = (off ? 0.77F : 1) * f;
        GlStateManager.disableTexture2D();
        if (v.slot == NeuroPanel.SLOT_TROUBLE) {
            for (int i = 0; i < GLOW.length; i++) {
                int d = i + 1;
                HudDraw.ring(x - d, y - d, w + 2 * d, CARD_H + 2 * d, R + d, 1, HudDraw.argb(v.color, GLOW[i] * f));
            }
        }
        NeuroPanel.glass(x, y, w, CARD_H, a);
        int stripe = HudDraw.argb(v.color, (off ? 0.43F : 1) * f);
        HudDraw.fillRounded(x + 2.5F, y + 4.5F, 1.75F, CARD_H - 9, 0.875F, stripe, stripe);
        float ccx = x + 18.5F;
        float ccy = y + CARD_H / 2;
        HudDraw.arc(ccx, ccy, 7.5F, 2, 0, 1, HudDraw.argb(0xFFFFFF, 0.12F * a));
        HudDraw.arc(ccx, ccy, 7.5F, 2, 0, v.ring, HudDraw.argb(v.color, (off ? 0.45F : 0.95F) * f));
    }

    /**
     * Minecraft: полоса клона, как у босса — цветом состояния; у растущих — весь рост с 6 делениями (стадии), у готовых и
     * теряющих здоровье — здоровье с 20 делениями; без связи — тусклая.
     */
    private void drawEntryBarMc(Card v, float x, float y, float w) {
        boolean off = v.slot == NeuroPanel.SLOT_NO_LINK;
        boolean health = v.hearts >= 0 || v.dead;
        float frac = v.dead ? 0 : v.hearts >= 0 ? v.hearts / (float) TileReplicator.MAX_HEALTH : v.ring;
        HudStyle.bossBar(x, y + 9, Math.round(w), HudStyle.GROUP_BAR[v.slot], frac, health ? 20 : TileReplicator.STAGES,
                (off ? 0.45F : 1) * mcA);
    }

    /**
     * Minecraft: над полосой состояние (под мышью — жёлтым, как текст кнопки игры) и причина цветом группы; на правом конце
     * полосы — число, как уровень опыта, с чёрной обводкой: стадия роста или здоровье с сердцем; под полосой — место и
     * расстояние.
     */
    private void drawEntryTextMc(FontRenderer fr, Card v, float x, float y, float w) {
        boolean off = v.slot == NeuroPanel.SLOT_NO_LINK;
        float a = mcA;
        int col = off ? HudStyle.CHAT_GREY : HudStyle.GROUP_CHAT[v.slot];
        boolean hover = mouseX >= x - 3 && mouseX < x + w + 3 && mouseY >= y - 2 && mouseY < y + cardH + 2 && closeAt == 0;
        String title = HelmetHud.width(fr, v.title, 1) > w ? fr.trimStringToWidth(v.title, (int) w) : v.title;
        HelmetHud.smallText(mc, fr, title, x, y, hover ? MC_HOVER : off ? HudStyle.CHAT_GREY : 0xFFFFFF, 1, a, true);
        if (v.reason != null) {
            float rx = x + HelmetHud.width(fr, title + " ", 1);
            if (rx < x + w - 8) {
                HelmetHud.smallText(mc, fr, trim(fr, v.reason, x + w - rx, 1), rx, y, col, 1, a, true);
            }
        }
        String num = v.hearts >= 0 ? String.valueOf(v.hearts)
                : v.dead || off ? null : String.valueOf(Math.min(v.stage + 1, TileReplicator.STAGES));
        if (num != null) {
            float nw = HelmetHud.width(fr, num, 1);
            int nx = Math.round(x + w - nw - 1);
            if (v.hearts >= 0) {
                heart(nx - 10, Math.round(y + 7), 9, a);
            }
            HudStyle.outlined(fr, num, nx, Math.round(y + 7), v.slot == NeuroPanel.SLOT_READY ? HudStyle.XP_GREEN : col, a);
        }
        String place = v.dim + "  " + v.pos[0] + " " + v.pos[1] + " " + v.pos[2];
        float right = x + w;
        if (v.dist >= 0) {
            String d = I18n.format("matterrebirth.fs.dist", v.dist);
            float dw = HelmetHud.width(fr, d, 1);
            HelmetHud.smallText(mc, fr, d, right - dw, y + 16, HudStyle.CHAT_GREY, 1, a, true);
            right -= dw + 6;
        }
        HelmetHud.smallText(mc, fr, trim(fr, place, right - x, 1), x, y + 16, off ? HudStyle.CHAT_DARK_GREY : HudStyle.CHAT_GREY, 1, a, true);
    }

    /** Ядро и текст карточки — поверх её фигур. */
    private void drawCardContent(FontRenderer fr, Card v, float x, float y, float w) {
        if (mcLook) {
            drawEntryTextMc(fr, v, x, y, w);
            return;
        }
        boolean off = v.slot == NeuroPanel.SLOT_NO_LINK;
        float f = cardFade;
        float a = (off ? 0.77F : 1) * f;
        float ccx = x + 18.5F;
        float ccy = y + CARD_H / 2;
        NeuroPanel.drawCore(mc, v.core, ccx - 8, ccy - 8, 16, (off ? 0.4F : 1) * f, coreTime(), v.slot == NeuroPanel.SLOT_DEAD ? DEAD_TINT : null);

        float s = HelmetHud.smallScale(mc);
        float tx = x + 31.5F;
        float right = x + w - 4.5F;
        // здоровье справа внизу
        float lineRight = right;
        float iy = y + 15.5F + HelmetHud.textMid(mc, s) - 3; // значки 6×6 — серединой на середину строки места
        if (v.hearts >= 0) {
            String h = v.hearts + "/" + TileReplicator.MAX_HEALTH;
            float hw = HelmetHud.width(fr, h, s);
            HelmetHud.smallText(mc, fr, h, right - hw, y + 15.5F, WHITE, s, a, false);
            heart(right - hw - 8.5F, iy, 6, a);
            lineRight = right - hw - 11;
        }
        // состояние и подробность
        String title = fr.trimStringToWidth(v.title, (int) (right - tx));
        NeuroPanel.text(fr, title, tx, y + 3, off ? GREY : WHITE, a);
        float sx = tx + fr.getStringWidth(title) + 3.5F;
        if (v.sub != null && sx < right - 8) {
            String sub = fr.trimStringToWidth(v.sub, (int) ((right - sx) / s));
            HelmetHud.smallText(mc, fr, sub, sx, y + 10 - 7 * s, off ? GREY : v.color, s, a, false); // по одной строке букв с состоянием
        }
        // место: измерение, координаты с подписью осей жирной белой буквой (Антон 01.12), расстояние
        float px = tx;
        if (v.anchor) {
            icon(ANCHOR, px, iy, 6, off ? 0.47F * f : a);
            px += 8;
        }
        int base = off ? GREY : SOFT;
        drawPlace(fr, v, px, y + 15.5F, lineRight, base, off ? SOFT : WHITE, s, a);
    }

    /**
     * Место клона одной строкой: измерение, X Y Z (буквы осей жирные, axisColor), расстояние. Если не влезает до right —
     * сначала уже промежутки, потом без расстояния; буква оси никогда не остаётся без числа, текст не обрезается на
     * полуслове (Антон 04.12: при масштабе 2 рядом с сердцем пропадало число Z).
     */
    private void drawPlace(FontRenderer fr, Card v, float x, float y, float right, int base, int axisColor, float s, float a) {
        String key = v.dim + '|' + v.pos[0] + '|' + v.pos[1] + '|' + v.pos[2] + '|' + v.dist + '|' + base + '|' + axisColor + '|'
                + Float.floatToIntBits(right - x) + '|' + Float.floatToIntBits(s);
        Placed pl = placed.get(key);
        if (pl == null) {
            if (placed.size() > 256) {
                placed.clear();
            }
            pl = place(fr, v, right - x, base, axisColor, s);
            placed.put(key, pl);
        }
        for (int i = 0; i < pl.text.length; i++) {
            HelmetHud.smallText(mc, fr, pl.text[i], x + pl.dx[i], y, pl.color[i], s, a, false);
        }
    }

    /** Строка места, разложенная по ширине room: тексты, их цвета и сдвиги от начала. */
    private static final class Placed {
        final String[] text;
        final int[] color;
        final float[] dx;

        Placed(List<String> t, List<Integer> c, List<Float> d) {
            text = t.toArray(new String[0]);
            color = new int[c.size()];
            dx = new float[d.size()];
            for (int i = 0; i < color.length; i++) {
                color[i] = c.get(i);
                dx[i] = d.get(i);
            }
        }
    }

    private static Placed place(FontRenderer fr, Card v, float room, int base, int axisColor, float s) {
        List<Object[]> units = null;
        String[][] variants = {{"   ", "d"}, {"  ", "d"}, {"  ", ""}, {" ", ""}};
        for (String[] var : variants) {
            units = placeUnits(v, var[0], !var[1].isEmpty() && v.dist >= 0, base, axisColor);
            if (width(fr, units, s) <= room) {
                break;
            }
        }
        List<String> t = new ArrayList<>();
        List<Integer> c = new ArrayList<>();
        List<Float> d = new ArrayList<>();
        float px = 0;
        for (int i = 0; i < units.size(); i += 2) {
            Object[] head = units.get(i);
            Object[] tail = units.get(i + 1);
            float w = (fr.getStringWidth((String) head[0]) + fr.getStringWidth((String) tail[0])) * s;
            if (px + w > room) {
                break; // осталось только то, что влезло целиком
            }
            t.add((String) head[0]);
            c.add((Integer) head[1]);
            d.add(px);
            px += fr.getStringWidth((String) head[0]) * s;
            t.add((String) tail[0]);
            c.add((Integer) tail[1]);
            d.add(px);
            px += fr.getStringWidth((String) tail[0]) * s;
        }
        return new Placed(t, c, d);
    }

    /** Пары «заголовок + значение»: (измерение, ""), (X, число), (Y, число), (Z, число), (расстояние, ""). */
    private static List<Object[]> placeUnits(Card v, String sp, boolean dist, int base, int axisColor) {
        List<Object[]> u = new ArrayList<>();
        u.add(new Object[]{v.dim, base});
        u.add(new Object[]{"", base});
        String[] axes = {"X", "Y", "Z"};
        for (int i = 0; i < 3; i++) {
            u.add(new Object[]{sp + "§l" + axes[i], axisColor});
            u.add(new Object[]{" " + v.pos[i], base});
        }
        if (dist) {
            u.add(new Object[]{sp + I18n.format("matterrebirth.fs.dist", v.dist), base});
            u.add(new Object[]{"", base});
        }
        return u;
    }

    private static float width(FontRenderer fr, List<Object[]> units, float s) {
        float w = 0;
        for (Object[] o : units) {
            w += fr.getStringWidth((String) o[0]);
        }
        return w * s;
    }

    // --- панель сводки (шаг 4а — из списка; 4б — энергия, UU и время от сервера; 4в — прокрутка, все разделы) ---

    /** Сводка под подписью: y — верх первого раздела с учётом прокрутки; что не влезло — видно прокруткой. */
    private void drawSummary(FontRenderer fr, List<Card> cards, int attention, float x0, float x1, float y, Pass p) {
        if (mcLook) {
            drawSummaryMc(fr, cards, attention, x0, x1, y, p);
            return;
        }
        float s = HelmetHud.smallScale(mc);
        // число клонов; подсказка переносится по словам, а не обрезается (05.12: в узкой панели обрывалась на полуслове)
        List<String> hint = cards.isEmpty() ? new ArrayList<>() // без клонов выбирать и сворачивать нечего
                : fr.listFormattedStringToWidth(I18n.format("matterrebirth.fs.summary_hint"), Math.max(1, (int) ((x1 - x0 - 17) / s)));
        float h = hint.isEmpty() ? 19 : 16.5F + hint.size() * ROW + 2.5F;
        if (secBegin(p, null, x0, y, x1, h)) {
            section(x0, y, x1, h, null);
            String head = clones(cards.size()) + " · " + attentionText(attention);
            NeuroPanel.text(fr, fr.trimStringToWidth(head, (int) (x1 - x0 - 17)), x0 + 10, y + 4.5F, WHITE, 1);
            for (int i = 0; i < hint.size(); i++) {
                HelmetHud.smallText(mc, fr, hint.get(i), x0 + 10, y + 16.5F + i * ROW, GREY, s, 1, false);
            }
            secEnd(p);
        }
        y += h + GAP;
        NeuroInfoMessage.Summary sum = info;
        if (sum != null && !cards.isEmpty()) {
            // энергия: рост N × 512, жизнь готовых N × 32, слои держатся N × 16, всего
            List<Row> rows = new ArrayList<>();
            if (sum.growCount > 0) {
                rows.add(row(sum.growEach >= 0 ? I18n.format("matterrebirth.fs.sum.grow_each", clones(sum.growCount), num(sum.growEach))
                        : I18n.format("matterrebirth.fs.sum.grow", clones(sum.growCount)), eut(sum.growEu)));
            }
            if (sum.lifeCount > 0) {
                rows.add(row(I18n.format("matterrebirth.fs.sum.life", sum.lifeCount, num(sum.lifeEach)), eut(sum.lifeEu)));
            }
            if (sum.holdCount > 0) {
                rows.add(row(I18n.format("matterrebirth.fs.sum.hold", sum.holdCount, num(sum.holdEach)), eut(sum.holdEu)));
            }
            rows.add(row(I18n.format("matterrebirth.fs.sum.total"), eut(sum.growEu + sum.lifeEu + sum.holdEu)));
            y += drawSection(fr, I18n.format("matterrebirth.fs.energy"), rows, x0, y, x1, -1, 1, null, p) + GAP;
            // UU-материя: жизнь готовых в игровой день, растущим ещё нужно, сколько машин без UU
            rows = new ArrayList<>();
            if (sum.lifeUuDay > 0) {
                rows.add(row(I18n.format("matterrebirth.fs.sum.life_uu"), I18n.format("matterrebirth.fs.uu_day", num(sum.lifeUuDay))));
            }
            if (sum.growUuNeed > 0) {
                rows.add(row(I18n.format("matterrebirth.fs.sum.grow_uu"), mb(sum.growUuNeed)));
            }
            if (sum.noUu > 0) {
                rows.add(row(I18n.format("matterrebirth.fs.sum.no_uu"),
                        I18n.format("matterrebirth.fs.machines." + NeuroPanel.plural(sum.noUu), sum.noUu), RED));
            }
            if (!rows.isEmpty()) {
                y += drawSection(fr, I18n.format("matterrebirth.fs.uu"), rows, x0, y, x1, -1, 1, null, p) + GAP;
            }
        }
        // ближе всех к готовности: машина и время — от сервера; пока сводки нет — по росту из списка, без времени
        Card best = null;
        int bestSeconds = -1;
        if (sum != null && sum.best) {
            int[] key = {sum.bestDim, sum.bestX, sum.bestY, sum.bestZ};
            best = find(cards, key);
            if (best != null) {
                bestSeconds = Math.max(0, sum.bestSeconds - elapsed());
            }
        }
        if (best == null) {
            for (Card c : cards) {
                if (c.slot == NeuroPanel.SLOT_GROW && (best == null || c.growth > best.growth)) {
                    best = c;
                }
            }
        }
        if (best != null) {
            h = 33;
            if (secBegin(p, "best", x0, y, x1, h)) {
                section(x0, y, x1, h, I18n.format("matterrebirth.fs.best"));
                float bx = x0 + 10;
                float by = y + 13;
                float cx = bx + 6.5F;
                float cy = by + 7.5F;
                GlStateManager.disableTexture2D();
                HudDraw.arc(cx, cy, 6.25F, 1.5F, 0, 1, HudDraw.argb(0xFFFFFF, 0.12F));
                HudDraw.arc(cx, cy, 6.25F, 1.5F, 0, best.ring, HudDraw.argb(best.color, 0.95F));
                NeuroPanel.drawCore(mc, best.core, cx - 5.5F, cy - 5.5F, 11, 1, coreTime(), null);
                float tx = bx + 17.5F;
                float right = x1 - 7;
                // время — справа в строке состояния, место — на всю ширину ниже (05.12: время крупным шрифтом съедало Z)
                if (bestSeconds >= 0) {
                    String t = about(bestSeconds);
                    float tw = HelmetHud.width(fr, t, s);
                    if (right - tw > tx + 30) {
                        HelmetHud.smallText(mc, fr, t, right - tw, by + 1, WHITE, s, 1, false);
                        right -= tw + 4;
                    }
                }
                HelmetHud.smallText(mc, fr, trim(fr, best.title + " · " + best.sub, right - tx, s), tx, by + 1, best.color, s, 1, false);
                drawPlace(fr, best, tx, by + 9, x1 - 7, SOFT, WHITE, s, 1);
                secEnd(p);
            }
            y += h + GAP;
        }
        // требуют внимания: все (что не влезло — прокруткой)
        List<Card> bad = new ArrayList<>();
        for (Card c : cards) {
            if (c.slot < ATTENTION) {
                bad.add(c);
            }
        }
        if (!bad.isEmpty()) {
            h = 13 + bad.size() * ROW + 2.5F;
            if (secBegin(p, "attention", x0, y, x1, h)) {
                section(x0, y, x1, h, I18n.format("matterrebirth.fs.attention"));
                float bx = x0 + 10;
                float[] clip = clips.peek();
                for (int i = 0; i < bad.size(); i++) {
                    float ry = y + 13 + i * ROW;
                    if (clip != null && (ry + ROW < clip[1] || ry > clip[3])) {
                        continue; // за краем окна панели
                    }
                    Card c = bad.get(i);
                    GlStateManager.disableTexture2D();
                    float dy = ry + HelmetHud.textMid(mc, s) - 1.5F; // точка — на середине строки
                    HudDraw.fillRounded(bx, dy, 3, 3, 1.5F, HudDraw.argb(c.color, 1), HudDraw.argb(c.color, 1));
                    String d = c.dist >= 0 ? I18n.format("matterrebirth.fs.dist_short", c.dist) : c.dim;
                    float dw = HelmetHud.width(fr, d, s);
                    HelmetHud.smallText(mc, fr, d, x1 - 7 - dw, ry, SOFT, s, 1, false);
                    float tx = bx + 5.5F;
                    String t = trim(fr, c.title, x1 - 7 - dw - 4 - tx, s);
                    HelmetHud.smallText(mc, fr, t, tx, ry, WHITE, s, 1, false);
                    float sx = tx + HelmetHud.width(fr, t, s) + 3.5F;
                    if (c.sub != null && sx < x1 - 7 - dw - 8) {
                        HelmetHud.smallText(mc, fr, trim(fr, c.sub, x1 - 7 - dw - 4 - sx, s), sx, ry, c.color, s, 1, false);
                    }
                }
                secEnd(p);
            }
        }
    }

    /**
     * Minecraft: сводка теми же разделами, что у Glass (концепт v4): число клонов и сколько требуют внимания, энергия,
     * UU-материя, ближе всех к готовности — полосой, как в списке, требуют внимания — строками.
     */
    private void drawSummaryMc(FontRenderer fr, List<Card> cards, int attention, float x0, float x1, float y, Pass p) {
        List<Row> rows = new ArrayList<>();
        rows.add(row(I18n.format("matterrebirth.fs.sum.count"), String.valueOf(cards.size())));
        if (attention > 0) {
            rows.add(row(I18n.format("matterrebirth.fs.attention"), String.valueOf(attention), RED));
        }
        if (!cards.isEmpty()) { // без клонов выбирать нечего
            for (String line : lines(I18n.format("matterrebirth.fs.summary_hint_mc"))) {
                rows.add(new Row(Row.HINT, line, "", GREY));
            }
        }
        y += drawSectionMc(fr, null, rows, x0, y, x1, null, p) + 3;
        NeuroInfoMessage.Summary sum = info;
        if (sum != null && !cards.isEmpty()) {
            rows = new ArrayList<>();
            if (sum.growCount > 0) {
                rows.add(row(sum.growEach >= 0 ? I18n.format("matterrebirth.fs.sum.grow_each", clones(sum.growCount), num(sum.growEach))
                        : I18n.format("matterrebirth.fs.sum.grow", clones(sum.growCount)), eut(sum.growEu)));
            }
            if (sum.lifeCount > 0) {
                rows.add(row(I18n.format("matterrebirth.fs.sum.life", sum.lifeCount, num(sum.lifeEach)), eut(sum.lifeEu)));
            }
            if (sum.holdCount > 0) {
                rows.add(row(I18n.format("matterrebirth.fs.sum.hold", sum.holdCount, num(sum.holdEach)), eut(sum.holdEu)));
            }
            rows.add(row(I18n.format("matterrebirth.fs.sum.total"), eut(sum.growEu + sum.lifeEu + sum.holdEu)));
            y += drawSectionMc(fr, I18n.format("matterrebirth.fs.energy"), rows, x0, y, x1, null, p) + 3;
            rows = new ArrayList<>();
            if (sum.lifeUuDay > 0) {
                rows.add(row(I18n.format("matterrebirth.fs.sum.life_uu"), I18n.format("matterrebirth.fs.uu_day", num(sum.lifeUuDay))));
            }
            if (sum.growUuNeed > 0) {
                rows.add(row(I18n.format("matterrebirth.fs.sum.grow_uu"), mb(sum.growUuNeed)));
            }
            if (sum.noUu > 0) {
                rows.add(row(I18n.format("matterrebirth.fs.sum.no_uu"),
                        I18n.format("matterrebirth.fs.machines." + NeuroPanel.plural(sum.noUu), sum.noUu), RED));
            }
            if (!rows.isEmpty()) {
                y += drawSectionMc(fr, I18n.format("matterrebirth.fs.uu"), rows, x0, y, x1, null, p) + 3;
            }
        }
        // ближе всех к готовности: время строкой, клон — полосой, как в списке
        Card best = null;
        int bestSeconds = -1;
        if (sum != null && sum.best) {
            best = find(cards, new int[]{sum.bestDim, sum.bestX, sum.bestY, sum.bestZ});
            if (best != null) {
                bestSeconds = Math.max(0, sum.bestSeconds - elapsed());
            }
        }
        if (best == null) {
            for (Card c : cards) {
                if (c.slot == NeuroPanel.SLOT_GROW && (best == null || c.growth > best.growth)) {
                    best = c;
                }
            }
        }
        if (best != null) {
            float h = MC_LABEL + (bestSeconds >= 0 ? MC_ROW : 0) + MC_ENTRY;
            if (secBegin(p, "best", x0, y, x1, h)) {
                chatHeader(fr, I18n.format("matterrebirth.fs.best"), 0xFFFFFF, null, x0, x1, y, null, false);
                float by = y + MC_LABEL;
                if (bestSeconds >= 0) {
                    String t = about(bestSeconds);
                    HelmetHud.smallText(mc, fr, I18n.format("matterrebirth.fs.d.ready_in"), x0, by, HudStyle.CHAT_GREY, 1, mcA, true);
                    HelmetHud.smallText(mc, fr, t, x1 - HelmetHud.width(fr, t, 1), by, 0xFFFFFF, 1, mcA, true);
                    by += MC_ROW;
                }
                drawEntryBarMc(best, x0, by, x1 - x0);
                drawEntryTextMc(fr, best, x0, by, x1 - x0);
                secEnd(p);
            }
            y += h + 3;
        }
        // требуют внимания: строкой на клон — состояние и причина цветом группы, расстояние справа
        List<Card> bad = new ArrayList<>();
        for (Card c : cards) {
            if (c.slot < ATTENTION) {
                bad.add(c);
            }
        }
        if (!bad.isEmpty()) {
            float h = MC_LABEL + bad.size() * MC_ROW;
            if (secBegin(p, "attention", x0, y, x1, h)) {
                chatHeader(fr, I18n.format("matterrebirth.fs.attention"), 0xFFFFFF, String.valueOf(bad.size()), x0, x1, y, null, false);
                float[] clip = clips.peek();
                for (int i = 0; i < bad.size(); i++) {
                    float ry = y + MC_LABEL + i * MC_ROW;
                    if (clip != null && (ry + MC_ROW < clip[1] || ry > clip[3])) {
                        continue; // за краем окна панели
                    }
                    Card c = bad.get(i);
                    int col = c.slot == NeuroPanel.SLOT_NO_LINK ? HudStyle.CHAT_GREY : HudStyle.GROUP_CHAT[c.slot];
                    String d = c.dist >= 0 ? I18n.format("matterrebirth.fs.dist_short", c.dist) : c.dim;
                    float dw = HelmetHud.width(fr, d, 1);
                    HelmetHud.smallText(mc, fr, d, x1 - dw, ry, HudStyle.CHAT_GREY, 1, mcA, true);
                    String t = c.reason != null ? c.title + " · " + c.reason : c.title;
                    HelmetHud.smallText(mc, fr, trim(fr, t, x1 - dw - 6 - x0, 1), x0, ry, col, 1, mcA, true);
                }
                secEnd(p);
            }
        }
    }

    // --- сведения о клоне (шаг 4б; 4в — шапка закреплена, разделы прокручиваются) ---

    /** Последние сведения о показанной машине: панель не мигает, пока приходят новые и пока уезжает (один столбец). */
    @Nullable
    private NeuroInfoMessage.Details lastDetails;

    /** Разделы сведений под шапкой; y — верх первого с учётом прокрутки. d == null — ответ сервера ещё в пути. */
    private void drawDetailsBody(FontRenderer fr, Card c, @Nullable NeuroInfoMessage.Details d, float x0, float x1, float y, Pass p) {
        if (c.slot == NeuroPanel.SLOT_NO_LINK || d == null) {
            // без связи о клоне ничего не известно; иначе — ответ сервера ещё в пути
            List<Row> rows = hints(I18n.format(c.slot == NeuroPanel.SLOT_NO_LINK ? "matterrebirth.fs.d.no_link" : "matterrebirth.fs.d.wait"));
            drawSection(fr, I18n.format("matterrebirth.fs.replicator"), rows, x0, y, x1, c.color, 1, c, p);
            return;
        }
        String cause = cause(c, d);
        if (p.record) {
            lastCause = cause == null ? "none" : cause;
        }
        for (Object[] sec : detailSections(c, d)) {
            @SuppressWarnings("unchecked")
            List<Row> rows = (List<Row>) sec[1];
            // у беды яркая полоска только у раздела с причиной, у остальных приглушена (Антон 05.12)
            float sa = cause == null || cause.equals(sec[2]) ? 1 : CALM_STRIPE;
            // Minecraft: вместо яркой полоски — заголовок раздела с причиной цветом состояния, остальные белые
            secTitle = cause != null && cause.equals(sec[2]) ? HudStyle.GROUP_CHAT[c.slot] : 0xFFFFFF;
            y += drawSection(fr, (String) sec[0], rows, x0, y, x1, c.color, sa, c, p) + (mcLook ? 3 : GAP);
            secTitle = 0xFFFFFF;
        }
    }

    /** Шапка сведений: полоска и ядро в кольце цвета состояния, состояние, плашка причины, место, крестик (live — щёлкается). */
    private void drawDetailsHead(FontRenderer fr, Card c, float x0, float y, float x1, Pass p, boolean live) {
        if (!secBegin(p, null, x0, y, x1, dheadH)) {
            return;
        }
        if (mcLook) { // ядро 16, рядом состояние цветом группы (и причина), ниже место серым; крестик — в заголовке панели
            boolean off = c.slot == NeuroPanel.SLOT_NO_LINK;
            NeuroPanel.drawCore(mc, c.core, Math.round(x0), Math.round(y), 16, (off ? 0.4F : 1) * mcA, coreTime(),
                    c.slot == NeuroPanel.SLOT_DEAD ? DEAD_TINT : null);
            int col = off ? HudStyle.CHAT_GREY : HudStyle.GROUP_CHAT[c.slot];
            float tx = x0 + 20;
            String t = c.reason != null ? c.title + " · " + c.reason : c.title;
            HelmetHud.smallText(mc, fr, trim(fr, t, x1 - tx, 1), tx, y, col, 1, mcA, true);
            String place = c.dim + "  " + c.pos[0] + " " + c.pos[1] + " " + c.pos[2]
                    + (c.dist >= 0 ? " · " + I18n.format("matterrebirth.fs.dist", c.dist) : "");
            HelmetHud.smallText(mc, fr, trim(fr, place, x1 - tx, 1), tx, y + 10, HudStyle.CHAT_GREY, 1, mcA, true);
            secEnd(p);
            return;
        }
        boolean off = c.slot == NeuroPanel.SLOT_NO_LINK;
        float a = off ? 0.77F : 1;
        NeuroPanel.glass(x0, y, x1 - x0, DHEAD_H, a);
        GlStateManager.disableTexture2D();
        int stripe = HudDraw.argb(c.color, off ? 0.43F : 1);
        HudDraw.fillRounded(x0 + 2.5F, y + 4.5F, 1.75F, DHEAD_H - 9, 0.875F, stripe, stripe);
        float ccx = x0 + 20.5F;
        float ccy = y + DHEAD_H / 2;
        HudDraw.arc(ccx, ccy, 10.5F, 2, 0, 1, HudDraw.argb(0xFFFFFF, 0.12F * a));
        HudDraw.arc(ccx, ccy, 10.5F, 2, 0, c.ring, HudDraw.argb(c.color, off ? 0.45F : 0.95F));
        NeuroPanel.drawCore(mc, c.core, ccx - 9, ccy - 9, 18, off ? 0.4F : 1, coreTime(), c.slot == NeuroPanel.SLOT_DEAD ? DEAD_TINT : null);
        // крестик: снять выбор
        float kx = x1 - 10;
        float ky = y + 10;
        boolean hover = live && Math.abs(mouseX - kx) <= 6 && Math.abs(mouseY - ky) <= 6;
        GlStateManager.disableTexture2D();
        int disc = HudDraw.argb(0xFFFFFF, hover ? 0.16F : 0.07F);
        HudDraw.fillRounded(kx - 5, ky - 5, 10, 10, 5, disc, disc);
        int xc = HudDraw.argb(hover ? WHITE : SOFT, 1);
        HudDraw.line(kx - 2, ky - 2, kx + 2, ky + 2, 0.75F, xc);
        HudDraw.line(kx - 2, ky + 2, kx + 2, ky - 2, 0.75F, xc);
        if (live) {
            crossHit = new float[]{kx - 6, ky - 6, 12, 12};
        }

        float s = HelmetHud.smallScale(mc);
        float tx = x0 + 37;
        float right = kx - 8;
        String title = fr.trimStringToWidth(c.title, (int) (right - tx));
        NeuroPanel.text(fr, title, tx, y + 7, off ? GREY : WHITE, a);
        float sx = tx + fr.getStringWidth(title) + 4.5F;
        if (c.reason != null) { // плашка причины: точка и текст цвета состояния (раскадровка «●UU нет»)
            // размер от мелкого шрифта: при масштабе 2 он равен обычному и не помещался в плашку (05.12)
            float tw = HelmetHud.width(fr, c.reason, s);
            float pw = tw + 10.5F;
            float ph = 7 * s - HelmetHud.capTop(mc, s) + 3; // высота заглавных и по 1,5 сверху и снизу
            float mid = y + 7 + HelmetHud.textMid(mc, 1); // середина строки состояния
            if (sx + pw <= right) {
                GlStateManager.disableTexture2D();
                int fill = HudDraw.argb(c.color, 0.16F);
                HudDraw.fillRounded(sx, mid - ph / 2, pw, ph, ph / 2, fill, fill);
                HudDraw.ring(sx, mid - ph / 2, pw, ph, ph / 2, 0.5F, HudDraw.argb(c.color, 0.45F));
                int dot = HudDraw.argb(c.color, 1);
                HudDraw.fillRounded(sx + 3, mid - 1.25F, 2.5F, 2.5F, 1.25F, dot, dot);
                HelmetHud.smallText(mc, fr, c.reason, sx + 7, mid - HelmetHud.textMid(mc, s), c.color, s, a, false);
            }
        } else if (c.sub != null && sx < right - 8) { // по одной строке букв с состоянием
            HelmetHud.smallText(mc, fr, trim(fr, c.sub, right - sx, s), sx, y + 14 - 7 * s, c.color, s, a, false);
        }
        float px = tx;
        if (c.anchor) {
            icon(ANCHOR, px, y + 21.5F + HelmetHud.textMid(mc, s) - 3, 6, off ? 0.47F : a);
            px += 8;
        }
        drawPlace(fr, c, px, y + 21.5F, x1 - 7, off ? GREY : SOFT, off ? SOFT : WHITE, s, a);
        secEnd(p);
    }

    /** Разделы сведений по состоянию: {заголовок, строки}. */
    private List<Object[]> detailSections(Card c, NeuroInfoMessage.Details d) {
        List<Object[]> out = new ArrayList<>();
        TileReplicator.Status st = c.status;
        boolean ready = c.stage >= TileReplicator.STAGES && !c.dead;
        List<Row> rows = new ArrayList<>();
        // Клон (готовый или погибший) или Рост
        if (c.dead) {
            Row r = row(I18n.format("matterrebirth.fs.d.health"), "0/" + TileReplicator.MAX_HEALTH, RED);
            r.heart = true;
            rows.add(r);
            rows.addAll(hints(I18n.format("gui.matterrebirth.replicator.dead_tip", GuiReplicator.refundLine())));
            out.add(new Object[]{I18n.format("matterrebirth.fs.clone"), rows, "clone"});
        } else if (ready) {
            Row r = row(I18n.format("matterrebirth.fs.d.health"), Math.max(0, c.hearts) + "/" + TileReplicator.MAX_HEALTH);
            r.heart = true;
            bar(r, d.healthTenths / (TileReplicator.MAX_HEALTH * 10F), RED, "health");
            rows.add(r);
            if (d.secondsToDeath >= 0 && d.healthTenths > 0) {
                int left = Math.max(0, d.secondsToDeath - elapsed());
                int perUnit = Math.round(d.secondsToDeath * 10F / d.healthTenths);
                rows.add(row(I18n.format("matterrebirth.fs.d.loss"), I18n.format("matterrebirth.fs.d.loss_rate", duration(perUnit))));
                rows.add(row(I18n.format(st == TileReplicator.Status.NO_POWER ? "matterrebirth.fs.d.death_eu" : "matterrebirth.fs.d.death_uu"),
                        about(left), RED));
            } else if (c.hearts < TileReplicator.MAX_HEALTH) {
                rows.add(row(I18n.format("matterrebirth.fs.d.heal"), GuiReplicator.healthRate()));
            }
            out.add(new Object[]{I18n.format("matterrebirth.fs.clone"), rows, "clone"});
        } else {
            rows.add(new Row(Row.STAGES, "", "", WHITE));
            int k = Math.max(0, Math.min(STAGE_KEYS.length - 1, c.stage));
            rows.add(row(I18n.format("matterrebirth.fs.d.stage"), I18n.format("matterrebirth.fs.d.stage_value",
                    I18n.format("gui.matterrebirth.replicator.stage." + STAGE_KEYS[k]), c.stagePercent), c.color));
            if (st == TileReplicator.Status.GROWING) {
                int e = elapsed();
                rows.add(row(I18n.format("matterrebirth.fs.d.stage_end"), about(Math.max(0, d.secondsStage - e))));
                rows.add(row(I18n.format("matterrebirth.fs.d.ready_in"), about(Math.max(0, d.secondsReady - e))));
            } else {
                String why = why(st, d);
                if (why != null) {
                    rows.addAll(hints(why));
                }
            }
            out.add(new Object[]{I18n.format("matterrebirth.fs.growth"), rows, "growth"});
        }
        // UU-материя: бак с полосой, расход или сколько ещё нужно, подсказка
        rows = new ArrayList<>();
        boolean starving = ready && d.uuDays == 0 || !ready && !c.dead && st == TileReplicator.Status.NEED_UU;
        Row tank = row(I18n.format("matterrebirth.fs.d.tank"), I18n.format("matterrebirth.fs.mb", num(d.tank) + " / " + num(d.tankCapacity)),
                starving ? RED : WHITE);
        bar(tank, d.tankCapacity > 0 ? d.tank / (float) d.tankCapacity : 0, UU_BAR, "tank");
        rows.add(tank);
        if (ready) {
            rows.add(row(I18n.format("matterrebirth.fs.d.life_uu"), I18n.format("matterrebirth.fs.uu_day", num(d.lifeUuDay))));
            if (d.uuDays == 0) { // «Хватит на 0 дн.» повторяло бы «Без UU погибнет через» из «Клона» (Антон 05.12)
                rows.addAll(hints(I18n.format("matterrebirth.fs.d.uu_hint_ready")));
            } else {
                rows.add(row(I18n.format("matterrebirth.fs.d.uu_for"), d.uuDays == TileReplicator.UU_DAYS_LESS_THAN_ONE
                        ? I18n.format("gui.matterrebirth.replicator.uu_days_less")
                        : I18n.format("gui.matterrebirth.replicator.uu_days", d.uuDays)));
            }
        } else if (!c.dead) {
            if (st == TileReplicator.Status.NEED_UU) {
                rows.add(row(I18n.format("matterrebirth.fs.d.uu_short"), mb(d.uuShort), RED));
            }
            rows.add(row(I18n.format("matterrebirth.fs.d.uu_ready"), mb(d.uuToReady)));
            if (st == TileReplicator.Status.NEED_UU) {
                rows.addAll(hints(I18n.format("matterrebirth.fs.d.uu_hint_grow")));
            }
        }
        out.add(new Object[]{I18n.format("matterrebirth.fs.uu"), rows, "uu"});
        // Энергия: вход, расход, запас с полосой; у перегрузки — шаг роста против половины запаса и совет
        rows = new ArrayList<>();
        rows.add(row(I18n.format("matterrebirth.fs.d.input"), eut(d.inputEu)));
        int kind = d.useKind >= 0 && d.useKind <= 3 ? d.useKind : 0;
        rows.add(row(I18n.format("matterrebirth.fs.d.use." + kind), eut(d.useEu)));
        Row stored = row(I18n.format("matterrebirth.fs.d.stored"), I18n.format("matterrebirth.fs.eu", num(d.stored) + " / " + num(d.capacity)));
        bar(stored, d.capacity > 0 ? d.stored / (float) d.capacity : 0, GREEN, "stored");
        rows.add(stored);
        if (!ready && !c.dead && st == TileReplicator.Status.OVERLOAD) {
            rows.add(row(I18n.format("matterrebirth.fs.d.step"), eut(d.growEu), RED));
            rows.add(row(I18n.format("matterrebirth.fs.d.half"), I18n.format("matterrebirth.fs.eu", num(d.capacity / 2))));
            rows.addAll(hints(overloadHint(d.growEu)));
        }
        out.add(new Object[]{I18n.format("matterrebirth.fs.energy"), rows, "energy"});
        // Репликатор: якорь, ускорители, оператор (кто собрал) и донор (чья кровь) — профессиональные слова, как «Диапауза»
        rows = new ArrayList<>();
        rows.add(row(I18n.format("matterrebirth.fs.d.anchor"), I18n.format("matterrebirth.fs.d.anchor."
                + (!d.anchor ? "none" : d.anchorWorking ? "on" : "off"))));
        rows.add(row(I18n.format("matterrebirth.fs.d.overclockers"), String.valueOf(d.overclockers)));
        rows.add(row(I18n.format("matterrebirth.fs.d.operator"), d.builder.isEmpty() ? "—" : d.builder));
        rows.add(row(I18n.format("matterrebirth.fs.d.donor"), d.blood.isEmpty() ? "—" : d.blood));
        out.add(new Object[]{I18n.format("matterrebirth.fs.replicator"), rows, "replicator"});
        return out;
    }

    /**
     * Раздел с причиной беды (его полоска и ветка нити яркие) или null — беды нет, все разделы одинаковые. Готовый клон
     * теряет здоровье без UU или без EU; рост стоит без UU или из-за энергии (мало, копит, перегрузка, нет, откат).
     */
    @Nullable
    static String cause(Card c, NeuroInfoMessage.Details d) {
        if (c.dead) {
            return "clone";
        }
        TileReplicator.Status st = c.status;
        if (c.stage >= TileReplicator.STAGES) {
            return d.secondsToDeath < 0 ? null : st == TileReplicator.Status.NO_POWER ? "energy" : "uu";
        }
        switch (st) {
            case NEED_UU:
                return "uu";
            case LOW_POWER:
            case CHARGING:
            case OVERLOAD:
            case NO_POWER:
            case ROLLBACK:
                return "energy";
            default:
                return null;
        }
    }

    /**
     * Совет при перегрузке. Подать больше на вход — только если это реально: до 8192 EU/t (IV, предел трансформаторов
     * IC2; выше обычного входа машины — с улучшениями трансформатора). С десятком ускорителей шаг стоит сотни тысяч EU/t —
     * тогда совет только снять ускорители или добавить хранение (Антон 05.12).
     */
    static String overloadHint(long growEu) {
        return growEu <= OVERLOAD_INPUT_MAX ? I18n.format("matterrebirth.fs.d.overload_hint_input", num(growEu))
                : I18n.format("matterrebirth.fs.d.overload_hint");
    }

    /** Почему рост стоит — те же пояснения, что в подсказке окна машины (GuiReplicator.statusTip). */
    @Nullable
    private static String why(TileReplicator.Status st, NeuroInfoMessage.Details d) {
        switch (st) {
            case NEED_UU:
                return I18n.format("matterrebirth.fs.d.why_need_uu"); // сколько не хватает — в разделе «UU-материя»
            case LOW_POWER:
                return I18n.format("gui.matterrebirth.replicator.low_power_tip", num(d.growEu));
            case CHARGING:
                return d.paused ? I18n.format("gui.matterrebirth.replicator.charging_paused_tip", d.holdEu)
                        : I18n.format("gui.matterrebirth.replicator.charging_tip", d.holdEu, num(d.growEu));
            case OVERLOAD:
                return I18n.format("matterrebirth.fs.d.why_overload", d.holdEu); // числа и совет — в разделе «Энергия»
            case ROLLBACK:
                return I18n.format("gui.matterrebirth.replicator.rollback_tip", GuiReplicator.refundLine());
            case PAUSED:
                return d.useKind == TileReplicator.EU_USE_HOLD ? I18n.format("gui.matterrebirth.replicator.paused_tip", d.holdEu)
                        : I18n.format("gui.matterrebirth.replicator.paused_idle_tip");
            case NO_POWER:
                return I18n.format("matterrebirth.fs.d.why_no_power");
            default:
                return null;
        }
    }

    // --- разделы панели ---

    /** Строка раздела: подпись слева и значение справа (с полосой под ними), подсказка или кружки стадий. */
    private static final class Row {
        static final int TEXT = 0;
        static final int HINT = 1;
        static final int STAGES = 2;
        final int kind;
        final String label;
        final String value;
        final int color;
        boolean heart;
        /** Полоса под строкой: доля 0..1 (−1 — без полосы), цвет и имя для плавности. */
        float bar = -1;
        int barColor;
        String barKey;

        Row(int kind, String label, String value, int color) {
            this.kind = kind;
            this.label = label;
            this.value = value;
            this.color = color;
        }
    }

    private static Row row(String label, String value) {
        return new Row(Row.TEXT, label, value, WHITE);
    }

    private static Row row(String label, String value, int color) {
        return new Row(Row.TEXT, label, value, color);
    }

    /** Строки lang по буквальному \n; перенос перед строчной буквой — продолжение фразы, он становится пробелом. */
    private static String[] lines(String text) {
        return text.replaceAll("\\\\n(?=\\p{Ll})", " ").split("\\\\n");
    }

    private static void bar(Row r, float fraction, int color, String key) {
        r.bar = Math.max(0, Math.min(1, fraction));
        r.barColor = color;
        r.barKey = key;
    }

    /**
     * Подсказка серым; строки lang разделены буквальным \n, длинные переносятся по ширине раздела. Те же строки — во
     * всплывающей подсказке окна машины, где перенос внутри фразы ставит ширину («после распада,\nиначе — …»); здесь
     * ширину задаёт раздел, поэтому перенос перед строчной буквой (продолжение фразы) становится пробелом.
     */
    private static List<Row> hints(String text) {
        List<Row> out = new ArrayList<>();
        for (String line : lines(text)) {
            out.add(new Row(Row.HINT, line, "", GREY));
        }
        return out;
    }

    /**
     * Раздел панели со строками: стекло, заголовок, полоска цвета состояния слева (stripe −1 — без неё); растёт и
     * втягивается по нити (secBegin). Ответ — высота.
     */
    private float drawSection(FontRenderer fr, String title, List<Row> rows, float x0, float y, float x1, int stripe, float stripeA,
                              @Nullable Card c, Pass p) {
        if (mcLook) {
            return drawSectionMc(fr, title, rows, x0, y, x1, c, p);
        }
        float s = HelmetHud.smallScale(mc);
        float bx = x0 + 10;
        float right = x1 - 7;
        float h = 13 + 2.5F;
        for (Row r : rows) {
            h += rowHeight(fr, r, right - bx, s);
        }
        p.branchA = stripeA;
        boolean drawn = secBegin(p, title, x0, y, x1, h);
        p.branchA = 1;
        if (!drawn) {
            return h;
        }
        section(x0, y, x1, h, title);
        if (stripe != -1) {
            GlStateManager.disableTexture2D();
            int sc = HudDraw.argb(stripe, stripeA);
            HudDraw.fillRounded(x0 + 2.5F, y + 4.5F, 1.75F, h - 9, 0.875F, sc, sc);
        }
        float ry = y + 13;
        for (Row r : rows) {
            if (r.kind == Row.HINT) {
                for (String line : fr.listFormattedStringToWidth(r.label, Math.max(1, (int) ((right - bx) / s)))) {
                    HelmetHud.smallText(mc, fr, line, bx, ry, r.color, s, 1, false);
                    ry += ROW;
                }
                continue;
            }
            if (r.kind == Row.STAGES) {
                if (c != null) {
                    drawStages(c, bx, ry, right);
                }
                ry += STAGES_ROW;
                continue;
            }
            float vw = HelmetHud.width(fr, r.value, s);
            float vx = right - vw;
            HelmetHud.smallText(mc, fr, r.value, vx, ry, r.color, s, 1, false);
            if (r.heart) {
                heart(vx - 8.5F, ry + HelmetHud.textMid(mc, s) - 3, 6, 1);
                vx -= 8.5F;
            }
            HelmetHud.smallText(mc, fr, trim(fr, r.label, vx - 4 - bx, s), bx, ry, SOFT, s, 1, false);
            if (r.bar >= 0) {
                drawBar(p.bars + r.barKey, r.bar, bx, ry + 8 * s + 1, right, r.barColor); // под буквами при любом масштабе
            }
            ry += r.bar >= 0 ? BAR_ROW : ROW;
        }
        secEnd(p);
        return h;
    }

    /**
     * Minecraft: раздел без стекла — заголовок как сообщение сервера (title null — без заголовка), строки обычным шрифтом:
     * подпись серым, значение справа, полосы значений — полосы боссов на всю ширину; подсказки — жёлтым, как советы игры.
     */
    private float drawSectionMc(FontRenderer fr, @Nullable String title, List<Row> rows, float x0, float y, float x1,
                                @Nullable Card c, Pass p) {
        float w = x1 - x0;
        float h = title != null ? MC_LABEL : 0;
        for (Row r : rows) {
            h += rowHeightMc(fr, r, w);
        }
        if (!secBegin(p, title, x0, y, x1, h)) {
            return h;
        }
        if (title != null) {
            chatHeader(fr, title, secTitle, null, x0, x1, y, null, false);
        }
        float a = mcA;
        float ry = y + (title != null ? MC_LABEL : 0);
        for (Row r : rows) {
            if (r.kind == Row.HINT) {
                for (String line : fr.listFormattedStringToWidth(r.label, Math.max(1, (int) w))) {
                    HelmetHud.smallText(mc, fr, line, x0, ry, HudStyle.CHAT_YELLOW, 1, a, true);
                    ry += MC_ROW;
                }
                continue;
            }
            if (r.kind == Row.STAGES) {
                if (c != null) { // весь рост полосой с делениями стадий
                    float grown = (Math.min(c.stage, TileReplicator.STAGES) + c.stagePercent / 100F) / TileReplicator.STAGES;
                    HudStyle.bossBar(x0, ry, Math.round(w), HudStyle.GROUP_BAR[c.slot], barValue(p.bars + "stages", grown),
                            TileReplicator.STAGES, a);
                }
                ry += HudStyle.BAR_H + 4;
                continue;
            }
            int vc = r.color == WHITE ? 0xFFFFFF : r.color == RED ? HudStyle.CHAT_RED
                    : c != null ? HudStyle.GROUP_CHAT[c.slot] : 0xFFFFFF;
            float vw = HelmetHud.width(fr, r.value, 1);
            float vx = x1 - vw;
            HelmetHud.smallText(mc, fr, r.value, vx, ry, vc, 1, a, true);
            if (r.heart) {
                heart(vx - 10, ry, 9, a);
                vx -= 10;
            }
            HelmetHud.smallText(mc, fr, trim(fr, r.label, vx - 4 - x0, 1), x0, ry, HudStyle.CHAT_GREY, 1, a, true);
            if (r.bar >= 0) {
                boolean health = "health".equals(r.barKey);
                int bc = health ? HudStyle.BAR_RED : "tank".equals(r.barKey) ? HudStyle.BAR_PURPLE : HudStyle.BAR_YELLOW;
                HudStyle.bossBar(x0, ry + MC_ROW, Math.round(w), bc, barValue(p.bars + r.barKey, r.bar), health ? 20 : 0, a);
            }
            ry += r.bar >= 0 ? MC_BAR_ROW : MC_ROW;
        }
        secEnd(p);
        return h;
    }

    private static float rowHeightMc(FontRenderer fr, Row r, float width) {
        switch (r.kind) {
            case Row.HINT:
                return fr.listFormattedStringToWidth(r.label, Math.max(1, (int) width)).size() * MC_ROW;
            case Row.STAGES:
                return HudStyle.BAR_H + 4;
            default:
                return r.bar >= 0 ? MC_BAR_ROW : MC_ROW;
        }
    }

    /** Значение полосы key плавно догоняет присланное (за ~0,25 с), как у полос Glass. */
    private float barValue(String key, float target) {
        Float cur = bars.get(key);
        float v = cur == null ? target : cur + (target - cur) * (1 - (float) Math.exp(-frameDt / 250.0));
        bars.put(key, v);
        return v;
    }

    private static float rowHeight(FontRenderer fr, Row r, float width, float s) {
        switch (r.kind) {
            case Row.HINT:
                return fr.listFormattedStringToWidth(r.label, Math.max(1, (int) (width / s))).size() * ROW;
            case Row.STAGES:
                return STAGES_ROW;
            default:
                return r.bar >= 0 ? BAR_ROW : ROW;
        }
    }

    /** Полоса под строкой; значение плавно догоняет присланное (за ~0,25 с). */
    private void drawBar(String key, float target, float x0, float y, float x1, int color) {
        Float cur = bars.get(key);
        float v = cur == null ? target : cur + (target - cur) * (1 - (float) Math.exp(-frameDt / 250.0));
        bars.put(key, v);
        GlStateManager.disableTexture2D();
        int track = HudDraw.argb(0xFFFFFF, 0.1F);
        HudDraw.fillRounded(x0, y, x1 - x0, 1.5F, 0.75F, track, track);
        if (v > 0.002F) {
            int fill = HudDraw.argb(color, 1);
            HudDraw.fillRounded(x0, y, Math.max(1.5F, (x1 - x0) * v), 1.5F, 0.75F, fill, fill);
        }
    }

    /** Шесть стадий кружками: выращенные — зелёные с галочкой, текущая — кольцо процента цвета состояния, будущие — тёмные. */
    private void drawStages(Card c, float x0, float y, float x1) {
        int n = TileReplicator.STAGES;
        float sp = (x1 - x0) / n;
        float cy = y + 4.5F;
        GlStateManager.disableTexture2D();
        int track = HudDraw.argb(0xFFFFFF, 0.14F);
        for (int i = 0; i < n; i++) {
            float cx = x0 + sp * (i + 0.5F);
            if (i + 1 < n) {
                HudDraw.line(cx + 5.5F, cy, cx + sp - 5.5F, cy, 0.5F, HudDraw.argb(i < c.stage ? GREEN : 0xFFFFFF, i < c.stage ? 0.5F : 0.12F));
            }
            if (i < c.stage) {
                int g = HudDraw.argb(GREEN, 0.9F);
                HudDraw.fillRounded(cx - 4, cy - 4, 8, 8, 4, g, g);
                int dark = HudDraw.argb(0x10141A, 1);
                HudDraw.line(cx - 2, cy + 0.1F, cx - 0.6F, cy + 1.5F, 0.9F, dark);
                HudDraw.line(cx - 0.6F, cy + 1.5F, cx + 2.1F, cy - 1.4F, 0.9F, dark);
            } else if (i == c.stage) {
                HudDraw.arc(cx, cy, 3.5F, 1.25F, 0, 1, track);
                HudDraw.arc(cx, cy, 3.5F, 1.25F, 0, Math.max(0.02F, c.stagePercent / 100F), HudDraw.argb(c.color, 1));
            } else {
                HudDraw.arc(cx, cy, 3.5F, 1, 0, 1, track);
            }
        }
    }

    /** Раздел панели: стекло на всю ширину панели, заголовок мелким сиреневым. */
    private void section(float x0, float y, float x1, float h, String title) {
        NeuroPanel.glass(x0, y, x1 - x0, h, 1);
        if (title != null) {
            HelmetHud.smallText(mc, Minecraft.getMinecraft().fontRenderer, title, x0 + 10, y + 4, VIOLET, HelmetHud.smallScale(mc), 1, false);
        }
    }

    // --- числа и время ---

    /** Секунд прошло с прихода сведений: время до готовности и до гибели тикает между присылками. */
    private static int elapsed() {
        return (int) ((Minecraft.getSystemTime() - infoTime) / 1000);
    }

    /** Число с разрядами: «6 144» по-русски, «6,144» по-английски. */
    static String num(long v) {
        String code = Minecraft.getMinecraft().getLanguageManager().getCurrentLanguage().getLanguageCode();
        char sep = code.startsWith("ru") || code.startsWith("uk") || code.startsWith("be") ? ' ' : ',';
        String t = Long.toString(Math.abs(v));
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < t.length(); i++) {
            if (i > 0 && (t.length() - i) % 3 == 0) {
                b.append(sep);
            }
            b.append(t.charAt(i));
        }
        return (v < 0 ? "-" : "") + b;
    }

    private static String eut(long v) {
        return I18n.format("matterrebirth.fs.eut", num(v));
    }

    private static String mb(long v) {
        return I18n.format("matterrebirth.fs.mb", num(v));
    }

    /** Длительность: «40 с», «2 мин 40 с» (до 10 мин, секунды десятками), «12 мин», «1 ч 20 мин». */
    public static String duration(int sec) {
        if (sec < 60) {
            return I18n.format("matterrebirth.fs.time.s", Math.max(1, sec));
        }
        if (sec < 600) {
            int m = sec / 60;
            int s = sec % 60 / 10 * 10;
            return s == 0 ? I18n.format("matterrebirth.fs.time.m", m) : I18n.format("matterrebirth.fs.time.ms", m, s);
        }
        int m = (sec + 30) / 60;
        if (m < 60) {
            return I18n.format("matterrebirth.fs.time.m", m);
        }
        int h = m / 60;
        m %= 60;
        return m == 0 ? I18n.format("matterrebirth.fs.time.h", h) : I18n.format("matterrebirth.fs.time.hm", h, m);
    }

    static String about(int sec) {
        return I18n.format("matterrebirth.fs.about", duration(sec));
    }

    // --- данные ---

    /** Карточки по группам (порядок мест строки), внутри — сначала своё измерение по расстоянию. */
    private List<Card> cards() {
        HudPerf.begin(HudPerf.CARDS);
        EntityPlayerSP player = mc.player;
        List<Card> out = new ArrayList<>();
        for (CloneListMessage.Entry e : NeuroPanel.clones()) {
            out.add(new Card(e, player));
        }
        out.sort(Comparator.comparingInt((Card c) -> c.slot).thenComparing(c -> c.dist < 0)
                .thenComparingDouble(c -> c.dist).thenComparingInt(c -> c.dimId));
        HudPerf.end(HudPerf.CARDS);
        return out;
    }

    private static String clones(int n) {
        return I18n.format("matterrebirth.panel.clones." + NeuroPanel.plural(n), n);
    }

    private static String attentionText(int n) {
        return I18n.format("matterrebirth.fs.attention_count." + NeuroPanel.plural(n), n);
    }

    private static String trim(FontRenderer fr, String t, float width, float s) {
        return width <= 0 ? "" : fr.trimStringToWidth(t, (int) (width / s));
    }

    private float coreTime() {
        return NeuroPanel.coreTime();
    }

    private void heart(float x, float y, float size, float a) {
        GlStateManager.enableTexture2D();
        mc.getTextureManager().bindTexture(ICONS);
        GlStateManager.color(1, 1, 1, a);
        quad(x, y, size, 52 / 256F, 0, 61 / 256F, 9 / 256F);
        GlStateManager.color(1, 1, 1, 1);
    }

    private void icon(ResourceLocation tex, float x, float y, float size, float a) {
        GlStateManager.enableTexture2D();
        mc.getTextureManager().bindTexture(tex);
        GlStateManager.color(1, 1, 1, a);
        quad(x, y, size, 0, 0, 1, 1);
        GlStateManager.color(1, 1, 1, 1);
    }

    private static void quad(float x, float y, float size, float u0, float v0, float u1, float v1) {
        Tessellator t = Tessellator.getInstance();
        BufferBuilder b = t.getBuffer();
        b.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);
        b.pos(x, y + size, 0).tex(u0, v1).endVertex();
        b.pos(x + size, y + size, 0).tex(u1, v1).endVertex();
        b.pos(x + size, y, 0).tex(u1, v0).endVertex();
        b.pos(x, y, 0).tex(u0, v0).endVertex();
        t.draw();
    }

    /** Карточка клона: тексты, цвета и кольцо из присланного состояния. */
    private static final class Card {
        final int slot;
        final int color;
        int core;
        String title;
        String sub;
        /** Доля кольца вокруг ядра: рост (растёт, стоит, пауза, откат) или здоровье (беда, готов). */
        float ring;
        /** Общий рост, ‰ — кто ближе к готовности. */
        final int growth;
        /** Здоровье готового клона (0..20) или −1. */
        int hearts = -1;
        final boolean anchor;
        final String dim;
        final int dimId;
        final int[] pos;
        /** Расстояние в блоках в том же измерении; −1 — другое измерение. */
        final int dist;
        /** Состояние машины (у «нет связи» — IDLE), выращено стадий и процент текущей, погиб. */
        final TileReplicator.Status status;
        final int stage;
        final int stagePercent;
        final boolean dead;
        /** Причина для плашки в шапке сведений («UU нет», «EU мало», …) или null. */
        String reason;

        Card(CloneListMessage.Entry e, EntityPlayerSP player) {
            slot = NeuroPanel.slot(e);
            color = NeuroPanel.SLOT_COLOR[slot];
            core = NeuroPanel.SLOT_CORE[slot];
            growth = e.growth;
            anchor = e.anchor;
            dimId = e.dim;
            String dimKey = "matterrebirth.dim." + e.dimName;
            dim = I18n.hasKey(dimKey) ? I18n.format(dimKey) : e.dimName;
            pos = new int[]{e.x, e.y, e.z};
            dist = player != null && e.dim == player.dimension
                    ? (int) Math.round(Math.sqrt(player.getDistanceSq(e.x + 0.5, e.y + 0.5, e.z + 0.5))) : -1;
            TileReplicator.Status[] all = TileReplicator.Status.values();
            TileReplicator.Status s = e.status >= 0 && e.status < all.length ? all[e.status] : TileReplicator.Status.IDLE;
            status = s;
            stage = e.stage;
            stagePercent = e.stagePercent;
            dead = e.dead && e.status != CloneListMessage.NO_LINK;
            if (e.status == CloneListMessage.NO_LINK) {
                title = state("no_link");
                sub = I18n.format("matterrebirth.panel.no_power");
                reason = sub;
                return;
            }
            if (e.dead) {
                title = state("dead");
                return;
            }
            float grown = Math.max(0, Math.min(1, e.growth / 1000F));
            String stageText = I18n.format("matterrebirth.panel.stage", Math.min(e.stage + 1, TileReplicator.STAGES), TileReplicator.STAGES);
            if (e.stage >= TileReplicator.STAGES) {
                hearts = e.health;
                ring = Math.max(0, Math.min(1, e.health / (float) TileReplicator.MAX_HEALTH));
                if (s == TileReplicator.Status.READY) {
                    title = state("ready");
                } else if (s == TileReplicator.Status.NEED_UU || s == TileReplicator.Status.NO_POWER) {
                    title = state("health");
                    sub = I18n.format(s == TileReplicator.Status.NEED_UU ? "matterrebirth.panel.uu_none" : "matterrebirth.panel.eu_none");
                    reason = sub;
                } else {
                    title = state(stateKey(s));
                }
                return;
            }
            ring = grown;
            title = state(stateKey(s));
            if (s == TileReplicator.Status.ROLLBACK) {
                core = NeuroPanel.CORE_ROLLBACK;
                reason = I18n.format("matterrebirth.panel.eu_low");
                sub = reason + " · " + stageText;
            } else if (s == TileReplicator.Status.NO_POWER) {
                reason = I18n.format("matterrebirth.panel.eu_none");
                sub = reason + " · " + stageText;
            } else {
                sub = stageText + " · " + e.stagePercent + "%";
            }
        }

        /** Машина: измерение и место. */
        int[] key() {
            return new int[]{dimId, pos[0], pos[1], pos[2]};
        }

        /** Сведения — об этой машине. */
        boolean is(NeuroInfoMessage.Details d) {
            return d.dim == dimId && d.x == pos[0] && d.y == pos[1] && d.z == pos[2];
        }

        private static String stateKey(TileReplicator.Status s) {
            switch (s) {
                case GROWING:
                    return "growing";
                case NEED_UU:
                    return "need_uu";
                case LOW_POWER:
                    return "low_power";
                case CHARGING:
                    return "charging";
                case OVERLOAD:
                    return "overload";
                case PAUSED:
                    return "paused";
                case ROLLBACK:
                    return "rollback";
                case NO_POWER:
                    return "low_power"; // запаса нет, а откатывать нечего — как «Мало EU», в подробности «EU нет»
                case READY:
                    return "ready";
                case DISASSEMBLY:
                    return "disassembly"; // 5н-8: тело разбирает поле-деструктор
                case DECAY:
                    return "decay"; // тело рассыпается само: деструктору не хватает энергии
                default:
                    return "idle";
            }
        }

        private static String state(String key) {
            return I18n.format("matterrebirth.panel.state." + key);
        }
    }
}
