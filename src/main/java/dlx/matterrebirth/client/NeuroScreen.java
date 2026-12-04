package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.hud.HudModes;
import dlx.matterrebirth.item.NeuroLink;
import dlx.matterrebirth.network.CloneListMessage;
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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Полноэкранная «Нейросвязь» (6д-3, шаг 4; решения Антона 01.12 и 04.12, раскадровка panel-svedeniy.html). Открывается
 * удержанием клавиши HUD (HudKey). Шаг 4а: шапка; список клонов в столбцах одной ширины (около 200 пикселей
 * интерфейса, сколько влезает), группы — в подписях, как в Проводнике (щелчок — свернуть, ПКМ — только эта группа, ещё
 * раз ПКМ — все); крайний правый столбец — панель сводки; прокрутка колесом. Единая сетка: зазор 5 между всеми
 * блоками, поля экрана 10. Размеры — из раскадровки (там 4 экранных пикселя на пиксель интерфейса).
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

    /** Для автотеста: сколько столбцов (вместе с панелью) и есть ли панель в последнем кадре. */
    static int lastColumns;
    static boolean lastPanel;
    static float lastColumnWidth;
    static float lastScroll;
    static float lastMaxScroll;
    static int lastCards;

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
        }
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

    /** Esc закрывает экран (шаг 4б: первый Esc снимает выбор, второй закрывает). */
    @Override
    protected void keyTyped(char typedChar, int keyCode) throws java.io.IOException {
        if (keyCode == org.lwjgl.input.Keyboard.KEY_ESCAPE) {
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
        for (int i = 0; i < labelHits.size(); i++) {
            float[] r = labelHits.get(i);
            if (mouseX >= r[0] && mouseX < r[0] + r[2] && mouseY >= r[1] && mouseY < r[1] + r[3]) {
                clickGroup(labelGroups.get(i), button);
                return;
            }
        }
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

        // столбцы одной ширины, сколько влезает; крайний правый — панель (Антон 04.12)
        int n = Math.max(1, (int) ((sw - 2 * M + GAP) / (COL_W + GAP)));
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
                        drawCard(fr, cards.get(i), cx, cy, cw);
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

        if (panel) {
            drawSummary(fr, cards, counts, attention, listR + GAP, sw - M, top, bottom);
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
            HelmetHud.smallText(mc, fr, sub, sx, y + 4.5F, off ? GREY : v.color, s, a, false);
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

    // --- панель сводки (шаг 4а: то, что известно из списка; энергия и UU — шаг 4б) ---

    private void drawSummary(FontRenderer fr, List<Card> cards, int[] counts, int attention, float x0, float x1, float top, float bottom) {
        label(fr, I18n.format("matterrebirth.fs.summary"), VIOLET, x0 + 1.5F, x1, top, false, false);
        float y = top + LABEL;
        float s = HelmetHud.smallScale(mc);
        // число клонов
        float h = 27.5F;
        section(x0, y, x1, h, null);
        String head = clones(cards.size()) + " · " + attentionText(attention);
        NeuroPanel.text(fr, fr.trimStringToWidth(head, (int) (x1 - x0 - 17)), x0 + 10, y + 4.5F, WHITE, 1);
        if (!cards.isEmpty()) { // без клонов сворачивать нечего
            HelmetHud.smallText(mc, fr, trim(fr, I18n.format("matterrebirth.fs.summary_hint"), x1 - x0 - 17, s), x0 + 10, y + 16.5F, GREY, s, 1, false);
        }
        y += h + GAP;
        // ближе всех к готовности
        Card best = null;
        for (Card c : cards) {
            if (c.slot == NeuroPanel.SLOT_GROW && (best == null || c.growth > best.growth)) {
                best = c;
            }
        }
        if (best != null && y + 33 <= bottom) {
            h = 33;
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
            HelmetHud.smallText(mc, fr, trim(fr, best.title + " · " + best.sub, x1 - 7 - tx, s), tx, by + 1, best.color, s, 1, false);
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

    /** Раздел панели: стекло на всю ширину панели, заголовок мелким сиреневым. */
    private void section(float x0, float y, float x1, float h, String title) {
        NeuroPanel.glass(x0, y, x1 - x0, h, 1);
        if (title != null) {
            HelmetHud.smallText(mc, Minecraft.getMinecraft().fontRenderer, title, x0 + 10, y + 4, VIOLET, HelmetHud.smallScale(mc), 1, false);
        }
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
            if (e.status == CloneListMessage.NO_LINK) {
                title = state("no_link");
                sub = I18n.format("matterrebirth.panel.no_power");
                return;
            }
            if (e.dead) {
                title = state("dead");
                return;
            }
            TileReplicator.Status[] all = TileReplicator.Status.values();
            TileReplicator.Status s = e.status >= 0 && e.status < all.length ? all[e.status] : TileReplicator.Status.IDLE;
            float grown = Math.max(0, Math.min(1, e.growth / 1000F));
            String stage = I18n.format("matterrebirth.panel.stage", Math.min(e.stage + 1, TileReplicator.STAGES), TileReplicator.STAGES);
            if (e.stage >= TileReplicator.STAGES) {
                hearts = e.health;
                ring = Math.max(0, Math.min(1, e.health / (float) TileReplicator.MAX_HEALTH));
                if (s == TileReplicator.Status.READY) {
                    title = state("ready");
                } else if (s == TileReplicator.Status.NEED_UU || s == TileReplicator.Status.NO_POWER) {
                    title = state("health");
                    sub = I18n.format(s == TileReplicator.Status.NEED_UU ? "matterrebirth.panel.uu_none" : "matterrebirth.panel.eu_none");
                } else {
                    title = state(stateKey(s));
                }
                return;
            }
            ring = grown;
            title = state(stateKey(s));
            if (s == TileReplicator.Status.ROLLBACK) {
                core = NeuroPanel.CORE_ROLLBACK;
                sub = I18n.format("matterrebirth.panel.eu_low") + " · " + stage;
            } else if (s == TileReplicator.Status.NO_POWER) {
                sub = I18n.format("matterrebirth.panel.eu_none") + " · " + stage;
            } else {
                sub = stage + " · " + e.stagePercent + "%";
            }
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
