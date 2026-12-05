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

    /** Открыта ли полноэкранная «Нейросвязь» (HUD на это время прячется). */
    public static boolean isOpen() {
        return Minecraft.getMinecraft().currentScreen instanceof NeuroScreen;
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
        }
    }

    /**
     * На время экрана весь HUD игры молчит: свой и IC2, панель предметов, прицел, значки эффектов, уведомления (иначе
     * просвечивают сквозь стекло карточек). Разлёт HUD за левый край — шаг 4г.
     */
    @SubscribeEvent
    public static void onOverlayPre(RenderGameOverlayEvent.Pre event) {
        if (event.getType() == RenderGameOverlayEvent.ElementType.ALL && isOpen()) {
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
        if (d != 0) {
            wheel(d > 0 ? -1 : 1);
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
            MatterRebirth.LOG.info("[MR-hud] fullscreen closed by Esc");
        }
        super.keyTyped(typedChar, keyCode);
    }

    /** Колесо: dir 1 — вниз по списку. */
    void wheel(int dir) {
        scrollTarget = Math.max(0, Math.min(maxScroll, scrollTarget + dir * WHEEL));
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int button) throws java.io.IOException {
        super.mouseClicked(mouseX, mouseY, button);
        if (button == 0 && inside(crossHit, mouseX, mouseY)) {
            select(null, "cross");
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
        long now = Minecraft.getSystemTime();
        long dt = lastFrame == 0 ? 0 : Math.max(0, Math.min(100, now - lastFrame));
        lastFrame = now;
        frameDt = dt;
        this.mouseX = mouseX;
        this.mouseY = mouseY;
        crossHit = null;
        scroll += (scrollTarget - scroll) * (1 - (float) Math.exp(-dt / 70.0));
        if (Math.abs(scrollTarget - scroll) < 0.05F) {
            scroll = scrollTarget;
        }
        lastScroll = scroll;

        FontRenderer fr = mc.fontRenderer;
        float sw = width;
        float sh = height;
        GlStateManager.disableLighting();
        GlStateManager.disableDepth();
        GlStateManager.disableCull();
        GlStateManager.disableAlpha();
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA,
                GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.shadeModel(GL11.GL_SMOOTH);
        GlStateManager.disableTexture2D();
        HudDraw.fillRounded(0, 0, sw, sh, 0, HudDraw.argb(0x0A0812, 0.67F), HudDraw.argb(0x0A0812, 0.67F));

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
            for (Card c : cards) {
                if (Arrays.equals(c.key(), selected)) {
                    sel = c;
                    break;
                }
            }
            if (sel == null) {
                select(null, "clone gone"); // машину сломали или шаблон забрали
            } else {
                shownCard = sel;
            }
        }
        lastSelected = selected == null ? null : selected[0] + " " + selected[1] + " " + selected[2] + " " + selected[3];

        // столбцы одной ширины, сколько влезает; крайний правый — панель (Антон 04.12)
        int n = Math.max(1, (int) ((sw - 2 * M + GAP) / (COL_W + GAP)));
        if (debugMaxColumns > 0) {
            n = Math.min(n, debugMaxColumns);
        }
        float cw = (sw - 2 * M - (n - 1) * GAP) / n;
        boolean panel = n > 1;
        int listCols = panel ? n - 1 : 1;
        float listR = M + listCols * cw + (listCols - 1) * GAP;
        lastColumns = n;
        lastPanel = panel;
        lastColumnWidth = cw;
        lastCards = cards.size();

        drawHeader(fr, sw, cards.size(), attention);

        float top = M + HEAD_H + GAP;
        float bottom = sh - M;
        // список
        labelHits.clear();
        labelGroups.clear();
        cardHits.clear();
        cardHitCards.clear();
        float contentH = 0;
        scissor(M - 4, top, listR - M + 8, bottom - top); // по высоте — ровно до шапки и поля: зазор 5 не занят
        float y = top - scroll;
        int index = 0;
        for (int g = 0; g < NeuroPanel.SLOTS; g++) {
            if (counts[g] == 0) {
                continue; // пустые группы не показываются
            }
            if (y + LABEL > top - 4 && y < bottom + 4) {
                drawGroupLabel(fr, g, counts[g], M, listR, y);
            }
            labelHits.add(new float[]{M, Math.max(top, y), listR - M, Math.min(y + LABEL - 2.5F, bottom) - Math.max(top, y)});
            labelGroups.add(g);
            y += LABEL;
            if (!SHUT[g]) {
                int k = 0;
                for (int i = index; i < cards.size() && cards.get(i).slot == g; i++, k++) {
                    int row = k / listCols;
                    int col = k % listCols;
                    float cx = M + col * (cw + GAP);
                    float cy = y + row * (CARD_H + GAP);
                    if (cy + CARD_H > top - 6 && cy < bottom + 6) {
                        Card c = cards.get(i);
                        drawCard(fr, c, cx, cy, cw);
                        if (c == sel) { // рамка цвета состояния вокруг выбранной (нить к панели — шаг 4в)
                            GlStateManager.disableTexture2D();
                            HudDraw.ring(cx - 1, cy - 1, cw + 2, CARD_H + 2, R + 1, 1, HudDraw.argb(c.color, 0.95F));
                        }
                        float hy = Math.max(top, cy);
                        float hb = Math.min(bottom, cy + CARD_H);
                        if (hb > hy) {
                            cardHits.add(new float[]{cx, hy, cw, hb - hy});
                            cardHitCards.add(c);
                        }
                    }
                }
                y += (k + listCols - 1) / listCols * (CARD_H + GAP);
            }
            index += counts[g];
            contentH = y + scroll - top;
        }
        noScissor();
        if (cards.isEmpty()) {
            String none = I18n.format("matterrebirth.fs.none");
            float s = HelmetHud.smallScale(mc);
            HelmetHud.smallText(mc, fr, none, M + 1.5F, top + 1.75F, SOFT, s, 1, false);
        }
        maxScroll = Math.max(0, contentH - GAP - (bottom - top));
        scrollTarget = Math.min(scrollTarget, maxScroll);
        lastMaxScroll = maxScroll;

        lastSections = "";
        if (panel) {
            slide = sel != null ? 1 : 0;
            if (sel != null) {
                drawDetails(fr, sel, listR + GAP, sw - M, top, bottom);
                lastPanelKind = "details";
            } else {
                drawSummary(fr, cards, counts, attention, listR + GAP, sw - M, top, bottom);
                lastPanelKind = "summary";
            }
        } else {
            // один столбец: экран под шапкой притемняется, сведения въезжают справа поверх списка (Антон 04.12)
            float target = sel != null ? 1 : 0;
            slide += (target - slide) * (1 - (float) Math.exp(-dt / 60.0));
            if (Math.abs(target - slide) < 0.01F) {
                slide = target;
            }
            lastPanelKind = "none";
            if (slide > 0 && shownCard != null) {
                GlStateManager.disableTexture2D();
                // притемнение плотное: сквозь стекло разделов не должен читаться список (05.12)
                int dark = HudDraw.argb(0x0A0812, 0.88F * slide);
                HudDraw.fillRounded(0, M + HEAD_H, sw, sh - M - HEAD_H, 0, dark, dark);
                float pw = Math.min(sw - 2 * M, 2 * COL_W + GAP); // один столбец — окно и так не шире
                float off = (1 - slide) * (pw + M);
                drawDetails(fr, shownCard, sw - M - pw + off, sw - M + off, top, bottom);
                lastPanelKind = "overlay";
            }
        }
        GlStateManager.enableTexture2D();
        GlStateManager.enableAlpha();
        GlStateManager.enableDepth();
        GlStateManager.color(1, 1, 1, 1);
    }

    private void drawHeader(FontRenderer fr, float sw, int total, int attention) {
        NeuroPanel.glass(M, M, sw - 2 * M, HEAD_H, 1, HEAD_TINT);
        String title = I18n.format("matterrebirth.panel.title");
        NeuroPanel.text(fr, title, M + 7, M + 6.5F, WHITE, 1);
        float s = HelmetHud.smallScale(mc);
        float cx = M + 7 + fr.getStringWidth(title) + 7.5F;
        String cnt = clones(total) + " · " + attentionText(attention);
        float right = sw - M - 7;
        if (cx + fr.getStringWidth(cnt) * s < right) {
            HelmetHud.smallText(mc, fr, cnt, cx, M + 7.75F, VIOLET, s, 1, false);
            String hint = I18n.format("matterrebirth.fs.hint");
            float hw = fr.getStringWidth(hint) * s;
            if (cx + fr.getStringWidth(cnt) * s + 15 + hw < right) { // подсказка — только если влезает
                HelmetHud.smallText(mc, fr, hint, right - hw, M + 7.75F, GREY, s, 1, false);
            }
        }
    }

    /** Подпись как в Проводнике: [ядро] текст, тонкая черта до правого края, стрелка свернуть (▾ / ▸). */
    private void drawGroupLabel(FontRenderer fr, int g, int count, float x0, float x1, float y) {
        boolean shut = SHUT[g];
        int col = g == NeuroPanel.SLOT_DEAD ? DEAD_LABEL : NeuroPanel.SLOT_COLOR[g];
        int tc = shut ? SOFT : col;
        NeuroPanel.drawCore(mc, NeuroPanel.SLOT_CORE[g], x0 + 1.5F, y + 0.5F, 8, g == NeuroPanel.SLOT_NO_LINK ? 0.63F : 1,
                coreTime(), g == NeuroPanel.SLOT_DEAD ? DEAD_TINT : null);
        String text = I18n.format("matterrebirth.fs.group." + g) + " · " + count;
        label(fr, text, tc, x0 + 12, x1, y, true, shut);
    }

    /** Текст подписи от tx, черта до x1 и стрелка (arrow). */
    private void label(FontRenderer fr, String text, int tc, float tx, float x1, float y, boolean arrow, boolean shut) {
        float s = HelmetHud.smallScale(mc);
        HelmetHud.smallText(mc, fr, text, tx, y + 1.75F, tc, s, 1, false);
        float px = 1F / new ScaledResolution(mc).getScaleFactor();
        float lx = tx + fr.getStringWidth(text) * s + 4.5F;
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

    private void drawCard(FontRenderer fr, Card v, float x, float y, float w) {
        boolean off = v.slot == NeuroPanel.SLOT_NO_LINK;
        float a = off ? 0.77F : 1;
        GlStateManager.disableTexture2D();
        if (v.slot == NeuroPanel.SLOT_TROUBLE) {
            for (int i = 0; i < GLOW.length; i++) {
                int d = i + 1;
                HudDraw.ring(x - d, y - d, w + 2 * d, CARD_H + 2 * d, R + d, 1, HudDraw.argb(v.color, GLOW[i]));
            }
        }
        NeuroPanel.glass(x, y, w, CARD_H, a);
        GlStateManager.disableTexture2D();
        int stripe = HudDraw.argb(v.color, off ? 0.43F : 1);
        HudDraw.fillRounded(x + 2.5F, y + 4.5F, 1.75F, CARD_H - 9, 0.875F, stripe, stripe);
        float ccx = x + 18.5F;
        float ccy = y + CARD_H / 2;
        HudDraw.arc(ccx, ccy, 7.5F, 2, 0, 1, HudDraw.argb(0xFFFFFF, 0.12F * a));
        HudDraw.arc(ccx, ccy, 7.5F, 2, 0, v.ring, HudDraw.argb(v.color, off ? 0.45F : 0.95F));
        NeuroPanel.drawCore(mc, v.core, ccx - 8, ccy - 8, 16, off ? 0.4F : 1, coreTime(), v.slot == NeuroPanel.SLOT_DEAD ? DEAD_TINT : null);

        float s = HelmetHud.smallScale(mc);
        float tx = x + 31.5F;
        float right = x + w - 4.5F;
        // здоровье справа внизу
        float lineRight = right;
        if (v.hearts >= 0) {
            String h = v.hearts + "/" + TileReplicator.MAX_HEALTH;
            float hw = fr.getStringWidth(h) * s;
            HelmetHud.smallText(mc, fr, h, right - hw, y + 15.5F, WHITE, s, a, false);
            heart(right - hw - 8.5F, y + 15.25F, 6, a);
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
            icon(ANCHOR, px, y + 15.25F, 6, off ? 0.47F : a);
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
        List<Object[]> units = null;
        String[][] variants = {{"   ", "d"}, {"  ", "d"}, {"  ", ""}, {" ", ""}};
        for (String[] var : variants) {
            units = placeUnits(v, var[0], !var[1].isEmpty() && v.dist >= 0, base, axisColor);
            if (x + width(fr, units, s) <= right) {
                break;
            }
        }
        float px = x;
        for (int i = 0; i < units.size(); i += 2) {
            Object[] head = units.get(i);
            Object[] tail = units.get(i + 1);
            float w = (fr.getStringWidth((String) head[0]) + fr.getStringWidth((String) tail[0])) * s;
            if (px + w > right) {
                break; // осталось только то, что влезло целиком
            }
            HelmetHud.smallText(mc, fr, (String) head[0], px, y, (Integer) head[1], s, a, false);
            px += fr.getStringWidth((String) head[0]) * s;
            HelmetHud.smallText(mc, fr, (String) tail[0], px, y, (Integer) tail[1], s, a, false);
            px += fr.getStringWidth((String) tail[0]) * s;
        }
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

    // --- панель сводки (шаг 4а — из списка; 4б — энергия, UU и время от сервера) ---

    private void drawSummary(FontRenderer fr, List<Card> cards, int[] counts, int attention, float x0, float x1, float top, float bottom) {
        label(fr, I18n.format("matterrebirth.fs.summary"), VIOLET, x0 + 1.5F, x1, top, false, false);
        float y = top + LABEL;
        float s = HelmetHud.smallScale(mc);
        // число клонов
        // подсказка переносится по словам, а не обрезается (05.12: в узкой панели обрывалась на полуслове)
        List<String> hint = cards.isEmpty() ? new ArrayList<>() // без клонов выбирать и сворачивать нечего
                : fr.listFormattedStringToWidth(I18n.format("matterrebirth.fs.summary_hint"), Math.max(1, (int) ((x1 - x0 - 17) / s)));
        float h = hint.isEmpty() ? 19 : 16.5F + hint.size() * ROW + 2.5F;
        section(x0, y, x1, h, null);
        String head = clones(cards.size()) + " · " + attentionText(attention);
        NeuroPanel.text(fr, fr.trimStringToWidth(head, (int) (x1 - x0 - 17)), x0 + 10, y + 4.5F, WHITE, 1);
        for (int i = 0; i < hint.size(); i++) {
            HelmetHud.smallText(mc, fr, hint.get(i), x0 + 10, y + 16.5F + i * ROW, GREY, s, 1, false);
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
            float done = drawSection(fr, I18n.format("matterrebirth.fs.energy"), rows, x0, y, x1, bottom, -1, null);
            y += done > 0 ? done + GAP : 0;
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
            if (!rows.isEmpty() && done > 0) {
                done = drawSection(fr, I18n.format("matterrebirth.fs.uu"), rows, x0, y, x1, bottom, -1, null);
                y += done > 0 ? done + GAP : 0;
            }
        }
        // ближе всех к готовности: машина и время — от сервера; пока сводки нет — по росту из списка, без времени
        Card best = null;
        int bestSeconds = -1;
        if (sum != null && sum.best) {
            int[] key = {sum.bestDim, sum.bestX, sum.bestY, sum.bestZ};
            for (Card c : cards) {
                if (Arrays.equals(c.key(), key)) {
                    best = c;
                    bestSeconds = Math.max(0, sum.bestSeconds - elapsed());
                    break;
                }
            }
        }
        if (best == null) {
            for (Card c : cards) {
                if (c.slot == NeuroPanel.SLOT_GROW && (best == null || c.growth > best.growth)) {
                    best = c;
                }
            }
        }
        if (best != null && y + 33 <= bottom) {
            h = 33;
            section(x0, y, x1, h, I18n.format("matterrebirth.fs.best"));
            lastSections += (lastSections.isEmpty() ? "" : "|") + "best";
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
                float tw = fr.getStringWidth(t) * s;
                if (right - tw > tx + 30) {
                    HelmetHud.smallText(mc, fr, t, right - tw, by + 1, WHITE, s, 1, false);
                    right -= tw + 4;
                }
            }
            HelmetHud.smallText(mc, fr, trim(fr, best.title + " · " + best.sub, right - tx, s), tx, by + 1, best.color, s, 1, false);
            drawPlace(fr, best, tx, by + 9, x1 - 7, SOFT, WHITE, s, 1);
            y += h + GAP;
        }
        // требуют внимания
        List<Card> bad = new ArrayList<>();
        for (Card c : cards) {
            if (c.slot < ATTENTION) {
                bad.add(c);
            }
        }
        if (!bad.isEmpty() && y + 13 + ROW + 2.5F <= bottom) {
            int fit = Math.max(1, (int) ((bottom - y - 13 - 2.5F) / ROW));
            int shown = bad.size() <= fit ? bad.size() : fit - 1;
            int rows = shown + (shown < bad.size() ? 1 : 0);
            h = 13 + rows * ROW + 2.5F;
            section(x0, y, x1, h, I18n.format("matterrebirth.fs.attention"));
            lastSections += (lastSections.isEmpty() ? "" : "|") + "attention";
            float bx = x0 + 10;
            for (int i = 0; i < shown; i++) {
                Card c = bad.get(i);
                float ry = y + 13 + i * ROW;
                GlStateManager.disableTexture2D();
                HudDraw.fillRounded(bx, ry + 1.75F, 3, 3, 1.5F, HudDraw.argb(c.color, 1), HudDraw.argb(c.color, 1));
                String d = c.dist >= 0 ? I18n.format("matterrebirth.fs.dist_short", c.dist) : c.dim;
                float dw = fr.getStringWidth(d) * s;
                HelmetHud.smallText(mc, fr, d, x1 - 7 - dw, ry, SOFT, s, 1, false);
                float tx = bx + 5.5F;
                String t = trim(fr, c.title, x1 - 7 - dw - 4 - tx, s);
                HelmetHud.smallText(mc, fr, t, tx, ry, WHITE, s, 1, false);
                float sx = tx + fr.getStringWidth(t) * s + 3.5F;
                if (c.sub != null && sx < x1 - 7 - dw - 8) {
                    HelmetHud.smallText(mc, fr, trim(fr, c.sub, x1 - 7 - dw - 4 - sx, s), sx, ry, c.color, s, 1, false);
                }
            }
            if (shown < bad.size()) {
                HelmetHud.smallText(mc, fr, I18n.format("matterrebirth.panel.more", bad.size() - shown), bx, y + 13 + shown * ROW, GREY, s, 1, false);
            }
        }
    }

    // --- сведения о клоне (шаг 4б) ---

    /** Последние сведения о показанной машине: панель не мигает, пока приходят новые и пока уезжает (один столбец). */
    @Nullable
    private NeuroInfoMessage.Details lastDetails;

    private void drawDetails(FontRenderer fr, Card c, float x0, float x1, float top, float bottom) {
        label(fr, I18n.format("matterrebirth.fs.details"), VIOLET, x0 + 1.5F, x1, top, false, false);
        float y = top + LABEL;
        drawDetailsHead(fr, c, x0, y, x1);
        y += DHEAD_H + GAP;
        NeuroInfoMessage.Details d = details;
        if (d != null && c.is(d)) {
            lastDetails = d;
        } else {
            d = lastDetails != null && c.is(lastDetails) ? lastDetails : null;
        }
        if (c.slot == NeuroPanel.SLOT_NO_LINK || d == null) {
            // без связи о клоне ничего не известно; иначе — ответ сервера ещё в пути
            List<Row> rows = hints(I18n.format(c.slot == NeuroPanel.SLOT_NO_LINK ? "matterrebirth.fs.d.no_link" : "matterrebirth.fs.d.wait"));
            drawSection(fr, I18n.format("matterrebirth.fs.replicator"), rows, x0, y, x1, bottom, c.color, c);
            return;
        }
        for (Object[] sec : detailSections(c, d)) {
            @SuppressWarnings("unchecked")
            List<Row> rows = (List<Row>) sec[1];
            float h = drawSection(fr, (String) sec[0], rows, x0, y, x1, bottom, c.color, c);
            if (h < 0) {
                break; // не влезло: прокрутка панели — шаг 4в
            }
            y += h + GAP;
        }
    }

    /** Шапка сведений: полоска и ядро в кольце цвета состояния, состояние, плашка причины, место, крестик. */
    private void drawDetailsHead(FontRenderer fr, Card c, float x0, float y, float x1) {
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
        boolean hover = Math.abs(mouseX - kx) <= 6 && Math.abs(mouseY - ky) <= 6;
        GlStateManager.disableTexture2D();
        int disc = HudDraw.argb(0xFFFFFF, hover ? 0.16F : 0.07F);
        HudDraw.fillRounded(kx - 5, ky - 5, 10, 10, 5, disc, disc);
        int xc = HudDraw.argb(hover ? WHITE : SOFT, 1);
        HudDraw.line(kx - 2, ky - 2, kx + 2, ky + 2, 0.75F, xc);
        HudDraw.line(kx - 2, ky + 2, kx + 2, ky - 2, 0.75F, xc);
        crossHit = new float[]{kx - 6, ky - 6, 12, 12};

        float s = HelmetHud.smallScale(mc);
        float tx = x0 + 37;
        float right = kx - 8;
        String title = fr.trimStringToWidth(c.title, (int) (right - tx));
        NeuroPanel.text(fr, title, tx, y + 8, off ? GREY : WHITE, a);
        float sx = tx + fr.getStringWidth(title) + 4.5F;
        if (c.reason != null) { // плашка причины: точка и текст цвета состояния (раскадровка «●UU нет»)
            // размер от мелкого шрифта: при масштабе 2 он равен обычному и не помещался в плашку (05.12)
            float tw = fr.getStringWidth(c.reason) * s;
            float pw = tw + 10.5F;
            float ph = 7 * s + 3;
            float mid = y + 11.5F; // середина заглавных букв состояния
            if (sx + pw <= right) {
                GlStateManager.disableTexture2D();
                int fill = HudDraw.argb(c.color, 0.16F);
                HudDraw.fillRounded(sx, mid - ph / 2, pw, ph, ph / 2, fill, fill);
                HudDraw.ring(sx, mid - ph / 2, pw, ph, ph / 2, 0.5F, HudDraw.argb(c.color, 0.45F));
                int dot = HudDraw.argb(c.color, 1);
                HudDraw.fillRounded(sx + 3, mid - 1.25F, 2.5F, 2.5F, 1.25F, dot, dot);
                HelmetHud.smallText(mc, fr, c.reason, sx + 7, mid - 3.5F * s, c.color, s, a, false);
            }
        } else if (c.sub != null && sx < right - 8) { // по одной строке букв с состоянием
            HelmetHud.smallText(mc, fr, trim(fr, c.sub, right - sx, s), sx, y + 15 - 7 * s, c.color, s, a, false);
        }
        float px = tx;
        if (c.anchor) {
            icon(ANCHOR, px, y + 22.25F, 6, off ? 0.47F : a);
            px += 8;
        }
        drawPlace(fr, c, px, y + 22.5F, x1 - 7, off ? GREY : SOFT, off ? SOFT : WHITE, s, a);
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
            rows.addAll(hints(I18n.format("gui.matterrebirth.replicator.dead_tip")));
            out.add(new Object[]{I18n.format("matterrebirth.fs.clone"), rows});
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
                rows.add(row(I18n.format("matterrebirth.fs.d.heal"), I18n.format("matterrebirth.fs.d.heal_rate")));
            }
            rows.add(row(I18n.format("matterrebirth.fs.d.grown"),
                    I18n.format("matterrebirth.fs.d.grown_value", TileReplicator.STAGES, TileReplicator.STAGES)));
            out.add(new Object[]{I18n.format("matterrebirth.fs.clone"), rows});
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
            out.add(new Object[]{I18n.format("matterrebirth.fs.growth"), rows});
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
            rows.add(row(I18n.format("matterrebirth.fs.d.uu_for"), d.uuDays == TileReplicator.UU_DAYS_LESS_THAN_ONE
                    ? I18n.format("gui.matterrebirth.replicator.uu_days_less")
                    : I18n.format("gui.matterrebirth.replicator.uu_days", d.uuDays), d.uuDays == 0 ? RED : WHITE));
            if (d.uuDays == 0) {
                rows.addAll(hints(I18n.format("matterrebirth.fs.d.uu_hint_ready")));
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
        out.add(new Object[]{I18n.format("matterrebirth.fs.uu"), rows});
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
            rows.addAll(hints(I18n.format("matterrebirth.fs.d.overload_hint", num(d.growEu))));
        }
        out.add(new Object[]{I18n.format("matterrebirth.fs.energy"), rows});
        // Репликатор: якорь, ускорители, кто собрал · чья кровь
        rows = new ArrayList<>();
        rows.add(row(I18n.format("matterrebirth.fs.d.anchor"), I18n.format("matterrebirth.fs.d.anchor."
                + (!d.anchor ? "none" : d.anchorWorking ? "on" : "off"))));
        rows.add(row(I18n.format("matterrebirth.fs.d.overclockers"), String.valueOf(d.overclockers)));
        rows.add(row(I18n.format("matterrebirth.fs.d.builder"), (d.builder.isEmpty() ? "—" : d.builder) + " · " + (d.blood.isEmpty() ? "—" : d.blood)));
        out.add(new Object[]{I18n.format("matterrebirth.fs.replicator"), rows});
        return out;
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
                return I18n.format("gui.matterrebirth.replicator.rollback_tip");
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

    private static void bar(Row r, float fraction, int color, String key) {
        r.bar = Math.max(0, Math.min(1, fraction));
        r.barColor = color;
        r.barKey = key;
    }

    /** Подсказка серым; строки lang разделены буквальным \n, длинные переносятся по ширине раздела. */
    private static List<Row> hints(String text) {
        List<Row> out = new ArrayList<>();
        for (String line : text.split("\\\\n")) {
            out.add(new Row(Row.HINT, line, "", GREY));
        }
        return out;
    }

    /**
     * Раздел панели со строками: стекло, заголовок, полоска цвета состояния слева (stripe −1 — без неё). Не влезает до
     * bottom — не рисуется, ответ −1; иначе высота.
     */
    private float drawSection(FontRenderer fr, String title, List<Row> rows, float x0, float y, float x1, float bottom, int stripe, @Nullable Card c) {
        float s = HelmetHud.smallScale(mc);
        float bx = x0 + 10;
        float right = x1 - 7;
        float h = 13 + 2.5F;
        for (Row r : rows) {
            h += rowHeight(fr, r, right - bx, s);
        }
        if (y + h > bottom) {
            return -1;
        }
        section(x0, y, x1, h, title);
        lastSections += (lastSections.isEmpty() ? "" : "|") + title;
        if (stripe != -1) {
            GlStateManager.disableTexture2D();
            int sc = HudDraw.argb(stripe, 1);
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
            float vw = fr.getStringWidth(r.value) * s;
            float vx = right - vw;
            HelmetHud.smallText(mc, fr, r.value, vx, ry, r.color, s, 1, false);
            if (r.heart) {
                heart(vx - 8.5F, ry - 0.25F, 6, 1);
                vx -= 8.5F;
            }
            HelmetHud.smallText(mc, fr, trim(fr, r.label, vx - 4 - bx, s), bx, ry, SOFT, s, 1, false);
            if (r.bar >= 0) {
                drawBar(r.barKey, r.bar, bx, ry + 8 * s + 1, right, r.barColor); // под буквами при любом масштабе
            }
            ry += r.bar >= 0 ? BAR_ROW : ROW;
        }
        return h;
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
    static String duration(int sec) {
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
        EntityPlayerSP player = mc.player;
        List<Card> out = new ArrayList<>();
        for (CloneListMessage.Entry e : NeuroPanel.clones()) {
            out.add(new Card(e, player));
        }
        out.sort(Comparator.comparingInt((Card c) -> c.slot).thenComparing(c -> c.dist < 0)
                .thenComparingDouble(c -> c.dist).thenComparingInt(c -> c.dimId));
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
        return mc.world == null ? 0 : (mc.world.getTotalWorldTime() % 64) + mc.getRenderPartialTicks();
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

    /** Обрезка рисования прямоугольником в пикселях интерфейса. */
    private void scissor(float x, float y, float w, float h) {
        int f = new ScaledResolution(mc).getScaleFactor();
        GL11.glEnable(GL11.GL_SCISSOR_TEST);
        GL11.glScissor(Math.round(x * f), Math.round(mc.displayHeight - (y + h) * f), Math.round(w * f), Math.round(h * f));
    }

    private static void noScissor() {
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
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
                default:
                    return "idle";
            }
        }

        private static String state(String key) {
            return I18n.format("matterrebirth.panel.state." + key);
        }
    }
}
