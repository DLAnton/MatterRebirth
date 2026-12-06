package dlx.matterrebirth.compat.jei;

import dlx.matterrebirth.client.GuiReplicator;
import dlx.matterrebirth.client.NeuroScreen;
import dlx.matterrebirth.init.MRContent;
import dlx.matterrebirth.inventory.ReplicatorInventory;
import dlx.matterrebirth.item.NeuroLink;
import dlx.matterrebirth.network.BalanceMessage;
import dlx.matterrebirth.tile.TileReplicator;
import mezz.jei.api.gui.IGuiFluidStackGroup;
import mezz.jei.api.gui.IGuiItemStackGroup;
import mezz.jei.api.gui.IRecipeLayout;
import mezz.jei.api.ingredients.IIngredients;
import mezz.jei.api.ingredients.VanillaTypes;
import mezz.jei.api.recipe.IRecipeWrapper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.resources.I18n;
import net.minecraft.item.ItemStack;
import net.minecraft.util.text.TextFormatting;
import net.minecraftforge.fluids.Fluid;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fluids.FluidStack;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Страница раздела «Репликатор клонов» в HEI (раскадровки jei-storyboard.html и jei-storyboard-assembly.html, Антон 06.12).
 * Числа — числа сервера (BalanceMessage): страница рисуется заново при каждом показе. Страниц пять: сборка машины
 * (вместо справочной страницы конструкционного блока — одна вкладка, Антон 06.12), выращивание, жизнь клона, перенос
 * сознания, схема работы машины (в раскадровке жизнь и перенос были одной страницей — по высоте окна HEI не влезли).
 * Слоты: на сборке — два конструкционных блока друг над другом, на выращивании — образец крови и UU-материя.
 */
public class ReplicatorPage implements IRecipeWrapper {

    public static final int COUNT = 5;
    static final int ASSEMBLY = 0, GROW = 1, LIFE = 2, TRANSFER = 3, FLOW = 4;
    public static final String[] NAMES = {"assembly", "grow", "life", "transfer", "flow"};

    // цвета на сером фоне окна HEI: текст как в окнах игры, значки — цвета ядер «Нейросвязи», притемнённые для светлого фона
    private static final int TEXT = 0x404040, MUTED = 0x5A5A5A, FRAME_DARK = 0x373737, FRAME_LIGHT = 0xFFFFFF,
            SLOT = 0x8B8B8B, RULE = 0x8B8B8B, CHIP = 0xD8D8D8;
    private static final int GREEN = 0x2E7D32, RED = 0xC62828, YELLOW = 0xB8860B, PURPLE = 0x7B1FA2, CYAN = 0x00838F,
            GRAY = 0x616161, DEAD = 0x8E0000;

    /** Слоты первой страницы: образец крови и UU (рамка 18×18 вокруг предмета или жидкости 16×16). */
    private static final int BLOOD_X = 0, UU_X = 28, SLOT_Y = 12;
    /** Слоты страницы сборки: два конструкционных блока друг над другом. */
    private static final int CASING_Y = 12;
    private static final int LINE = 9, ROW = 10, W = ReplicatorCategory.WIDTH;

    /** Ширина строки, как её нарисовал шрифт (у шрифта Юникода getStringWidth меньше нарисованного). */
    private static final Map<String, Integer> DRAWN = new HashMap<>();

    // TODO(релиз): только для автотеста /mrhud — нижний край нарисованного, наложение столбцов, текст страницы
    public static final int[] debugBottom = new int[COUNT];
    public static final boolean[] debugOverlap = new boolean[COUNT];
    public static final String[] debugText = new String[COUNT];
    /** Что наехало или вышло за край: строка и где кончилась (для журнала). */
    public static final String[] debugWhy = new String[COUNT];

    private final int page;
    private int bottom;
    private boolean overlap;
    private String why;
    private StringBuilder seen;

    ReplicatorPage(int page) {
        this.page = page;
    }

    private static FluidStack uu(int amount) {
        Fluid f = FluidRegistry.getFluid(ReplicatorInventory.UU_FLUID);
        return f == null ? null : new FluidStack(f, Math.max(1, amount));
    }

    @Override
    public void getIngredients(IIngredients in) {
        switch (page) {
            case GROW:
                in.setInput(VanillaTypes.ITEM, new ItemStack(MRContent.bloodSample));
                FluidStack uu = uu(BalanceMessage.cloneUu);
                if (uu != null) {
                    in.setInput(VanillaTypes.FLUID, uu);
                }
                break;
            case TRANSFER: // поиск «применение» по синхронизатору, нейрошлему и якорю ведёт сюда
                List<ItemStack> heads = new ArrayList<>(Arrays.asList(new ItemStack(MRContent.neuroSynchronizer),
                        new ItemStack(MRContent.neuroSynchronizerLeather), new ItemStack(MRContent.dimensionalAnchor)));
                heads.addAll(NeuroLink.creativeStacks());
                in.setInputs(VanillaTypes.ITEM, heads);
                break;
            default:
                if (MRContent.replicatorCasing != null) {
                    in.setInput(VanillaTypes.ITEM, new ItemStack(MRContent.replicatorCasing));
                }
        }
    }

    /** Слоты страницы (HEI зовёт при каждом показе — объём UU по числу сервера). */
    void setup(IRecipeLayout layout) {
        if (page == ASSEMBLY) {
            if (MRContent.replicatorCasing != null) {
                IGuiItemStackGroup items = layout.getItemStacks();
                for (int i = 0; i < 2; i++) {
                    items.init(i, true, 0, CASING_Y + 18 * i);
                    items.set(i, new ItemStack(MRContent.replicatorCasing));
                }
            }
            return;
        }
        if (page != GROW) {
            return;
        }
        IGuiItemStackGroup items = layout.getItemStacks();
        items.init(0, true, BLOOD_X, SLOT_Y);
        items.set(0, new ItemStack(MRContent.bloodSample));
        items.addTooltipCallback((slot, input, stack, tip) -> addTip(tip, "jei.matterrebirth.tip.blood"));
        FluidStack uu = uu(BalanceMessage.cloneUu);
        if (uu != null) {
            IGuiFluidStackGroup fluids = layout.getFluidStacks();
            fluids.init(0, true, UU_X + 1, SLOT_Y + 1, 16, 16, uu.amount, false, null);
            fluids.set(0, uu);
            fluids.addTooltipCallback((slot, input, fluid, tip) -> addTip(tip, "jei.matterrebirth.tip.uu"));
        }
    }

    private static void addTip(List<String> tip, String key) {
        for (String line : I18n.format(key).split("\\\\n")) { // в lang строки разделены буквальным \n
            tip.add(TextFormatting.GRAY + line);
        }
    }

    @Override
    public void drawInfo(Minecraft mc, int width, int height, int mouseX, int mouseY) {
        FontRenderer fr = mc.fontRenderer;
        bottom = 0;
        overlap = false;
        why = null;
        seen = new StringBuilder();
        GlStateManager.color(1, 1, 1, 1);
        String title = I18n.format("jei.matterrebirth.page." + NAMES[page]);
        centered(fr, title, W / 2, 0, TEXT);
        switch (page) {
            case ASSEMBLY:
                drawAssembly(fr);
                break;
            case GROW:
                drawGrow(fr);
                break;
            case LIFE:
                drawLife(fr);
                break;
            case TRANSFER:
                drawTransfer(fr);
                break;
            default:
                drawFlow(fr);
        }
        debugBottom[page] = bottom;
        debugOverlap[page] = overlap || bottom > ReplicatorCategory.HEIGHT;
        debugText[page] = seen.toString();
        debugWhy[page] = why;
        GlStateManager.color(1, 1, 1, 1);
    }

    // --- страница 1: сборка машины ---

    private void drawAssembly(FontRenderer fr) {
        slotFrame(0, CASING_Y);
        slotFrame(0, CASING_Y + 18);
        centered(fr, "\u2192", 25, CASING_Y + 14, MUTED);
        int tx = 34;
        text(fr, bold(I18n.format("tile.matterrebirth.replicator.name")), tx, CASING_Y + 2, TEXT);
        int end = paragraph(fr, I18n.format("jei.matterrebirth.assembly.unfold"), tx, CASING_Y + 2 + LINE, W - tx, TEXT);
        int y = Math.max(end, CASING_Y + 36) + 3;
        y = item(fr, "\u21C6", CYAN, I18n.format("jei.matterrebirth.assembly.ports"), y);
        int tier = dlx.matterrebirth.energy.ReplicatorSink.TIER;
        y = item(fr, "\u26A1", YELLOW, I18n.format("jei.matterrebirth.assembly.power", bold(GuiReplicator.tierName(tier) + " ("
                + (int) ic2.api.energy.EnergyNet.instance.getPowerFromTier(tier) + " EU/t)")), y);
        y = item(fr, "\u25A4", PURPLE, I18n.format("jei.matterrebirth.assembly.patterns"), y);
        String chunk = I18n.format("jei.matterrebirth.assembly.chunk");
        if (BalanceMessage.maxReplicatorsPerPlayer > 0) {
            chunk += " " + I18n.format("jei.matterrebirth.assembly.limit", bold(BalanceMessage.maxReplicatorsPerPlayer));
        }
        y = item(fr, "\u25A6", GRAY, chunk, y);
        item(fr, "\u2191", GREEN, I18n.format("jei.matterrebirth.assembly.upgrades"), y);
    }

    // --- страница 2: выращивание ---

    private void drawGrow(FontRenderer fr) {
        slotFrame(BLOOD_X, SLOT_Y);
        slotFrame(UU_X, SLOT_Y);
        centered(fr, "+", (BLOOD_X + 18 + UU_X) / 2 + 1, SLOT_Y + 5, MUTED);
        int tx = UU_X + 22;
        text(fr, I18n.format("jei.matterrebirth.grow.cost", bold(BalanceMessage.cloneUu), bold(BalanceMessage.growEu)), tx, SLOT_Y + 1, TEXT);
        text(fr, I18n.format("jei.matterrebirth.grow.result"), tx, SLOT_Y + 10, TEXT);

        int[] uu = TileReplicator.split(Math.max(1, BalanceMessage.cloneUu));
        int[] ticks = TileReplicator.split(Math.max(1, BalanceMessage.cloneGrowMinutes) * 1200);
        String[] names = new String[TileReplicator.STAGES], mb = new String[TileReplicator.STAGES], time = new String[TileReplicator.STAGES];
        int nameW = 0, mbW = 0, timeW = 0;
        for (int i = 0; i < TileReplicator.STAGES; i++) {
            names[i] = I18n.format("jei.matterrebirth.stage." + GuiReplicator.STAGE_KEYS[i]);
            mb[i] = I18n.format("jei.matterrebirth.mb", uu[i]);
            time[i] = minutes(ticks[i]);
            nameW = Math.max(nameW, width(fr, names[i]));
            mbW = Math.max(mbW, width(fr, mb[i]));
            timeW = Math.max(timeW, width(fr, time[i]));
        }
        // итог: жирная только подпись — жирные числа шире и в английском наезжали бы на названия стадий
        String totalMb = I18n.format("jei.matterrebirth.mb", BalanceMessage.cloneUu);
        String totalTime = minutes(Math.max(1, BalanceMessage.cloneGrowMinutes) * 1200);
        mbW = Math.max(mbW, width(fr, totalMb));
        timeW = Math.max(timeW, width(fr, totalTime));
        int nameX = 19, timeR = W, mbR = W - timeW - 6;
        if (nameX + nameW + 4 > mbR - mbW) {
            overlap("stage names " + nameW + " px reach the mB column at " + (mbR - mbW));
        }
        int y = SLOT_Y + 22;
        for (int i = 0; i < TileReplicator.STAGES; i++) {
            int share = TileReplicator.STAGE_SHARE[i];
            int bw = Math.max(5, Math.round(share * 16F / 25F)); // самая большая доля (мышцы, 25 %) — 16 px
            Gui.drawRect(0, y + 1, bw, y + 8, 0xFF000000 | FRAME_DARK);
            Gui.drawRect(1, y + 2, bw - 1, y + 7, 0xFF000000 | GuiReplicator.STAGE_COLORS[i]);
            text(fr, names[i], nameX, y, TEXT);
            right(fr, mb[i], mbR, y, TEXT);
            right(fr, time[i], timeR, y, TEXT);
            y += ROW;
        }
        Gui.drawRect(0, y, W, y + 1, 0xFF000000 | RULE);
        y += 3;
        text(fr, bold(I18n.format("jei.matterrebirth.grow.total")), nameX, y, TEXT);
        right(fr, totalMb, mbR, y, TEXT);
        right(fr, totalTime, timeR, y, TEXT);
        y += ROW + 3;
        paragraph(fr, I18n.format("jei.matterrebirth.grow.overclock"), 0, y, W, MUTED);
    }

    // --- страницы 3 и 4: жизнь клона и перенос сознания — список со значками ---

    private void drawLife(FontRenderer fr) {
        int y = 13;
        y = item(fr, "♥", GREEN, I18n.format("jei.matterrebirth.life.upkeep", bold(BalanceMessage.lifeEu), bold(BalanceMessage.lifeUuPerDay)), y);
        y = item(fr, "♥", RED, I18n.format("jei.matterrebirth.life.loss",
                bold(NeuroScreen.duration(Math.max(1, BalanceMessage.cloneLifeMinutes) * 60))), y);
        y = item(fr, "❚❚", YELLOW, I18n.format("jei.matterrebirth.life.hold", bold(BalanceMessage.holdEu)), y);
        y = item(fr, "↓", RED, I18n.format("jei.matterrebirth.life.rollback"), y);
        item(fr, "↺", PURPLE, BalanceMessage.refundPercent > 0
                ? I18n.format("jei.matterrebirth.life.refund", bold(BalanceMessage.refundPercent))
                : I18n.format("jei.matterrebirth.life.refund_none"), y);
    }

    private void drawTransfer(FontRenderer fr) {
        int y = 13;
        y = item(fr, "◉", CYAN, I18n.format("jei.matterrebirth.transfer.link"), y);
        y = item(fr, "★", GREEN, I18n.format("jei.matterrebirth.transfer.xp",
                bold(BalanceMessage.xpKeptSynchronizer), bold(BalanceMessage.xpKeptQuantum)), y);
        y = item(fr, "◐", YELLOW, I18n.format("jei.matterrebirth.transfer.awake", bold(BalanceMessage.awakeningEffects)), y);
        y = item(fr, "▣", GRAY, I18n.format("jei.matterrebirth.transfer.items"), y);
        item(fr, "⚓", CYAN, I18n.format("jei.matterrebirth.transfer.anchor"), y);
    }

    /** Строка списка: значок в столбце 10 px, текст с переносом; вернуть верх следующей строки. */
    private int item(FontRenderer fr, String icon, int color, String body, int y) {
        centered(fr, icon, 5, y, color);
        int end = paragraph(fr, body, 13, y, W - 13, TEXT);
        return end + 3;
    }

    // --- страница 5: схема работы машины ---

    /** Схема: ряды «плашка — подпись перехода — плашка», как в раскадровке. */
    private static final String[][] FLOW_ROWS = {
            {"pattern", "a0", "grow"},
            {"stall", "a1", "rollback"},
            {"ready", "a2", "trouble"},
            {"transfer", "a3", "dead"}};
    private static final Map<String, Integer> FLOW_COLOR = new HashMap<>();

    static {
        FLOW_COLOR.put("pattern", GRAY);
        FLOW_COLOR.put("grow", CYAN);
        FLOW_COLOR.put("stall", YELLOW);
        FLOW_COLOR.put("rollback", RED);
        FLOW_COLOR.put("ready", GREEN);
        FLOW_COLOR.put("trouble", RED);
        FLOW_COLOR.put("transfer", CYAN);
        FLOW_COLOR.put("dead", DEAD);
    }

    private void drawFlow(FontRenderer fr) {
        int chipW = 66, midX = chipW, midW = W - 2 * chipW;
        int y = 13;
        for (String[] row : FLOW_ROWS) {
            List<String> a = wrap(fr, I18n.format("jei.matterrebirth.flow." + row[0] + ".d"), chipW - 9);
            List<String> b = wrap(fr, I18n.format("jei.matterrebirth.flow." + row[2] + ".d"), chipW - 9);
            List<String> mid = wrap(fr, I18n.format("jei.matterrebirth.flow." + row[1]), midW - 4);
            int h = 4 + LINE + LINE * Math.max(a.size(), b.size());
            h = Math.max(h, LINE * mid.size() + 4);
            chip(fr, row[0], a, 0, y, chipW, h);
            chip(fr, row[2], b, W - chipW, y, chipW, h);
            int my = y + (h - LINE * mid.size()) / 2 + 1;
            for (String m : mid) {
                centered(fr, m, midX + midW / 2, my, MUTED);
                my += LINE;
            }
            y += h + 3;
        }
    }

    private void chip(FontRenderer fr, String key, List<String> desc, int x, int y, int w, int h) {
        int c = 0xFF000000 | FLOW_COLOR.get(key);
        Gui.drawRect(x, y, x + w, y + h, c);
        Gui.drawRect(x + 1, y + 1, x + w - 1, y + h - 1, 0xFF000000 | CHIP);
        // текст не ближе 2 точек к рамке справа — как слева (3 от края, рамка 1)
        text(fr, bold(I18n.format("jei.matterrebirth.flow." + key)), x + 3, y + 2, FLOW_COLOR.get(key), x + w - 3);
        int ly = y + 2 + LINE;
        for (String d : desc) {
            text(fr, d, x + 3, ly, TEXT, x + w - 3);
            ly += LINE;
        }
        mark(y + h);
    }

    // --- рисование ---

    private void slotFrame(int x, int y) {
        Gui.drawRect(x, y, x + 18, y + 18, 0xFF000000 | FRAME_DARK);
        Gui.drawRect(x + 1, y + 1, x + 18, y + 18, 0xFF000000 | FRAME_LIGHT);
        Gui.drawRect(x + 1, y + 1, x + 17, y + 17, 0xFF000000 | SLOT);
        mark(y + 18);
    }

    /** Перенос по ширине; пробел в конце строки срезан — иначе он считается в ширину нарисованной строки. */
    private static List<String> wrap(FontRenderer fr, String s, int w) {
        List<String> out = new ArrayList<>();
        for (String line : fr.listFormattedStringToWidth(s, w)) {
            out.add(line.replaceAll("\\s+$", ""));
        }
        return out;
    }

    /**
     * Абзац с переносом по ширине; вернуть низ последней строки. Перенос — с запасом 3 точки: игра переносит по
     * getStringWidth, а нарисованная строка бывает шире; за край окна строка не выходит — это проверяет text().
     */
    private int paragraph(FontRenderer fr, String s, int x, int y, int w, int color) {
        for (String line : wrap(fr, s, w - 3)) {
            text(fr, line, x, y, color);
            y += LINE;
        }
        return y;
    }

    private void text(FontRenderer fr, String s, int x, int y, int color) {
        text(fr, s, x, y, color, W);
    }

    /** Строка текста; дальше limit (край окна или рамки) — наложение. */
    private void text(FontRenderer fr, String s, int x, int y, int color, int limit) {
        int end = fr.drawString(s, x, y, 0xFF000000 | color);
        DRAWN.put(s, end - x);
        if (end > limit) {
            overlap("'" + s + "' ends at " + end + " of " + limit);
        }
        mark(y + LINE);
        seen.append(TextFormatting.getTextWithoutFormattingCodes(s)).append('\n');
    }

    private void right(FontRenderer fr, String s, int r, int y, int color) {
        text(fr, s, r - width(fr, s), y, color);
    }

    private void centered(FontRenderer fr, String s, int cx, int y, int color) {
        text(fr, s, cx - width(fr, s) / 2, y, color);
    }

    private static int width(FontRenderer fr, String s) {
        Integer w = DRAWN.get(s);
        return w != null ? w : fr.getStringWidth(s);
    }

    private void overlap(String where) {
        overlap = true;
        if (why == null) {
            why = TextFormatting.getTextWithoutFormattingCodes(where);
        }
    }

    private void mark(int y) {
        bottom = Math.max(bottom, y);
    }

    private static String bold(Object v) {
        return TextFormatting.BOLD + String.valueOf(v) + TextFormatting.RESET;
    }

    /** Время в минутах: целое — «4 мин», иначе до сотых — «1,05 мин» (доли стадий дают не больше двух знаков). */
    public static String minutes(int ticks) {
        String n;
        if (ticks % 1200 == 0) {
            n = String.valueOf(ticks / 1200);
        } else {
            n = new java.math.BigDecimal(ticks).divide(java.math.BigDecimal.valueOf(1200), 2, java.math.RoundingMode.HALF_UP)
                    .stripTrailingZeros().toPlainString().replace(".", I18n.format("jei.matterrebirth.decimal"));
        }
        return I18n.format("jei.matterrebirth.min", n);
    }
}
