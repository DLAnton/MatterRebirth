package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.hud.HudModes;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.item.NeuroLink;
import ic2.api.item.ElectricItem;
import ic2.api.item.IC2Items;
import ic2.api.item.IElectricItem;
import ic2.api.item.IItemHudInfo;
import ic2.api.item.IItemHudProvider;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.client.resources.I18n;
import net.minecraft.client.util.ITooltipFlag;
import net.minecraft.inventory.EntityEquipmentSlot;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.potion.Potion;
import net.minecraft.potion.PotionEffect;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.opengl.GL11;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 6д-3, общий HUD шлема (Антон 30.11 и 01.12; концепт stage6d3/hud_unified_*.png, mini_fixed.png): наш облик вместо HUD
 * IC2 для всех шлемов, которые его дают. Колонка одной ширины: сверху броня одной строкой, под ней строка «Нейросвязь»
 * (только у квантового нейрошлема), внизу карточка предмета в руках (только в полном режиме). Режим шлема: выключен —
 * ничего; базовый — броня и «Нейросвязь»; полный — плюс карточка предмета.
 * <p>
 * Переходы в едином стиле (Антон 01.12): каждый блок вылетает из-за края экрана со своей стороны и улетает за него,
 * ~420 мс, плавный разгон и торможение; при появлении броня первой, строка через 90 мс, предмет через 180 мс; при
 * исчезновении наоборот — предмет первым. Блоки, оставшиеся на месте, плавно сдвигаются, если над ними что-то исчезло.
 * <p>
 * «Объединить с HUD IC2» выключено: IC2 рисует свой HUD как раньше, а наша строка «Нейросвязь» — отдельно (справа
 * вверху под значками эффектов, справа внизу или своё место).
 * <p>
 * Удержание клавиши HUD (6д-3, шаг 4г, PLAN): с 0,3 с надпись «Нейросвязь» заливается слева направо с ускорением, ядра
 * по очереди загораются свечением; отпустил раньше — заливка уходит назад за 0,25 с. HUD выключен — на время удержания
 * из-за края на место брони вылетает одна строка; после закрытия экрана она ещё 3 с висит и улетает. Пока открыт
 * полноэкранный экран, строку рисует он сам (разворот), броня и предмет улетают за край.
 */
@SideOnly(Side.CLIENT)
@Mod.EventBusSubscriber(modid = MatterRebirth.MOD_ID, value = Side.CLIENT)
public final class HelmetHud {

    // размеры в пикселях интерфейса (концепт рисовался при масштабе 4: его пиксели / 4)
    static final int MARGIN = 7;
    static final int GAP = 3;
    private static final int ARMOR_H = 25;
    static final int STRIP_H = 16;
    /** Ширина колонки по концепту; шрифт Minecraft шире концептного, поэтому она растёт под «100%» в каждой ячейке. */
    private static final int MIN_W = 155;
    /** Minecraft: колонка — четыре ячейки панели быстрого доступа; табло — заголовок 9 и черта 1, строки по 9. */
    private static final int MC_W = 4 * HudStyle.CELL + 2;
    static final int BOARD_TITLE = 10;
    static final int BOARD_ROW = 9;
    /** Minecraft: текст справа от ячейки предмета — не шире. */
    private static final int MC_TEXT_W = 150;
    private static final float CORE_STEP = 13;
    private static final float SEP_GAP = 5.5F;
    private static final long FLY_MS = 420;

    private static final int TINT = 0x141020;
    private static final int STRIP_TINT = 0x24123A;
    private static final int WHITE = 0xF2F2F8;
    private static final int SOFT = 0xC8C8D4;
    private static final int DIM = 0x8C8C9A;
    private static final int GREEN = 0x5ADC6E;
    private static final int YELLOW = 0xFFD84A;
    private static final int RED = 0xFF5460;
    private static final int CYAN = 0x5CC8C8;
    private static final float[] GLOW = {0.30F, 0.16F, 0.08F, 0.03F};
    /** Ядро погибшего — красное ядро, затемнённое до тёмно-красного. */
    private static final float[] DEAD_TINT = {0.62F, 0.2F, 0.27F};
    private static final EntityEquipmentSlot[] ARMOR = {EntityEquipmentSlot.HEAD, EntityEquipmentSlot.CHEST,
            EntityEquipmentSlot.LEGS, EntityEquipmentSlot.FEET};
    private static final ResourceLocation[] EMPTY_SLOT = {
            new ResourceLocation("textures/items/empty_armor_slot_helmet.png"),
            new ResourceLocation("textures/items/empty_armor_slot_chestplate.png"),
            new ResourceLocation("textures/items/empty_armor_slot_leggings.png"),
            new ResourceLocation("textures/items/empty_armor_slot_boots.png")};

    /** Блок колонки: доля «на месте» 0..1, куда движется и когда можно начать (задержка очереди). */
    static final class Block {
        final String name;
        final long enterDelay;
        final long exitDelay;
        boolean target;
        float p;
        long startAt;
        /** Верх блока: плавно едет к месту в колонке. */
        float y = -1;
        /** Место блока в колонке, к которому он едет. */
        float goal = -1;

        Block(String name, long enterDelay, long exitDelay) {
            this.name = name;
            this.enterDelay = enterDelay;
            this.exitDelay = exitDelay;
        }

        void aim(boolean want, long now, long exitDelayNow) {
            if (want != target) {
                target = want;
                startAt = now + (want ? enterDelay : exitDelayNow);
            }
        }

        void advance(long now, long dt) {
            if (now < startAt) {
                return;
            }
            float step = (float) dt / FLY_MS;
            p = target ? Math.min(1, p + step) : Math.max(0, p - step);
        }

        boolean visible() {
            return p > 0;
        }

        @Override
        public String toString() {
            return name + (target ? "+" : "-") + String.format("%.2f", p);
        }
    }

    static final Block ARMOR_BLOCK = new Block("armor", 0, 70);
    static final Block STRIP_BLOCK = new Block("strip", 90, 35);
    static final Block ITEM_BLOCK = new Block("item", 180, 0);
    /** Предмет убран из рук: карточка ждёт столько, вдруг в руку тут же попадёт другой (прокрутка панели предметов). */
    private static final long ITEM_GRACE_MS = 150;

    private static long lastFrame;
    // что рисовать, пока блок улетает (данные уже пропали: шлем снят, предмет убран)
    private static final ItemStack[] armor = {ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY, ItemStack.EMPTY};
    private static ItemStack main = ItemStack.EMPTY;
    private static ItemStack off = ItemStack.EMPTY;
    /** Строка «Нейросвязь» в раздельном режиме: верх плавно едет под значки эффектов. */
    private static float stripTop = -1;

    private static ItemStack nightvisionIcon, jetpackIcon, jetpackElectricIcon;
    /** Высота карточки предмета в последнем кадре. */
    private static float itemH;
    /** Для уведомлений (6д-3): колонка общего HUD и отдельная строка «Нейросвязь» на экране (x, y, w, h); null — нет. */
    static float[] columnRect;
    static float[] stripRect;
    /** Заливка надписи «Нейросвязь» при удержании клавиши HUD, 0..1 (шаг 4г). */
    static float fill;
    /** HUD выключен: строка после закрытия экрана висит до этого времени. */
    private static long offStripUntil;
    /** Строка в последнем кадре: x, y на месте и сдвиг вылета, ширина (с неё разворачивается полноэкранный экран). */
    @Nullable
    static float[] lastStrip;
    /** Сдвиг вылета блока, который сейчас рисуется (для отсечения заливки надписи). */
    private static float flyDx;

    private HelmetHud() {
    }

    /** Строка «Нейросвязь» на экране (или почти вылетела): уведомление сначала вспыхивает в ней. */
    static boolean stripShown() {
        return STRIP_BLOCK.target && STRIP_BLOCK.p > 0.5F;
    }

    /** Для автотеста: доли блоков. */
    static String debugState() {
        return ARMOR_BLOCK + " " + STRIP_BLOCK + " " + ITEM_BLOCK;
    }

    @SubscribeEvent
    public static void onOverlayPost(RenderGameOverlayEvent.Post event) {
        if (event.getType() != RenderGameOverlayEvent.ElementType.ALL) {
            return;
        }
        HudPerf.begin(HudPerf.HUD);
        try {
            drawHud(event);
        } finally {
            HudPerf.end(HudPerf.HUD);
        }
    }

    private static void drawHud(RenderGameOverlayEvent.Post event) {
        Minecraft mc = Minecraft.getMinecraft();
        EntityPlayerSP player = mc.player;
        if (player == null || mc.world == null) {
            columnRect = stripRect = null;
            return;
        }
        long now = Minecraft.getSystemTime();
        long dt = Math.max(0, Math.min(100, now - lastFrame));
        lastFrame = now;

        ItemStack helmet = HudModes.hudHelmet(player);
        int mode = HudModes.of(helmet);
        boolean unified = MRConfig.CLIENT.unifiedHud;
        boolean on = mode != HudModes.OFF;
        ItemStack mainNow = player.getHeldItemMainhand();
        ItemStack offNow = player.getHeldItemOffhand();
        boolean hands = !mainNow.isEmpty() || !offNow.isEmpty();
        boolean full = unified && mode == HudModes.FULL;
        boolean neuro = NeuroLink.isNeuroHelmet(helmet) && NeuroPanel.ready();
        boolean screen = NeuroScreen.isOpen();
        long held = HudKey.heldMs();
        boolean holding = neuro && held > HudKey.SHORT_MS;
        float down = Math.max(0, fill - dt / 250F); // заливка уходит назад за 0,25 с
        if (screen) {
            fill = 1;
        } else if (holding) {
            float k = Math.min(1, (float) (held - HudKey.SHORT_MS) / Math.max(1, HudKey.openMs() - HudKey.SHORT_MS));
            fill = Math.max(down, k * k); // с ускорением
        } else {
            fill = down;
        }
        boolean away = NeuroScreen.hudAway(); // разворот: броня и предмет улетают за край

        ARMOR_BLOCK.aim(unified && on && !away, now, ARMOR_BLOCK.exitDelay);
        STRIP_BLOCK.aim(neuro && (on || holding || screen || now < offStripUntil), now, STRIP_BLOCK.exitDelay);
        ITEM_BLOCK.aim(full && hands && !away, now, full ? ITEM_GRACE_MS : 0);
        if (ARMOR_BLOCK.target) {
            for (int i = 0; i < 4; i++) {
                armor[i] = player.getItemStackFromSlot(ARMOR[i]);
            }
        }
        if (ITEM_BLOCK.target) {
            main = mainNow;
            off = offNow;
        }
        ARMOR_BLOCK.advance(now, dt);
        STRIP_BLOCK.advance(now, dt);
        ITEM_BLOCK.advance(now, dt);
        if (!ARMOR_BLOCK.visible() && !STRIP_BLOCK.visible() && !ITEM_BLOCK.visible()) {
            ARMOR_BLOCK.y = STRIP_BLOCK.y = ITEM_BLOCK.y = -1;
            stripTop = -1;
            columnRect = stripRect = null;
            lastStrip = null;
            return;
        }

        int sw = HudScale.width(mc); // в пикселях HUD (свой масштаб, шаг 5)
        int sh = HudScale.height(mc);
        FontRenderer fr = mc.fontRenderer;
        int w = width(fr);
        boolean right = MRConfig.CLIENT.hudSide == MRConfig.HudSide.RIGHT;
        float x0 = right ? sw - MARGIN - w - MRConfig.CLIENT.hudOffsetX : MARGIN + MRConfig.CLIENT.hudOffsetX;
        float ease = 1 - (float) Math.exp(-dt / 70.0); // сдвиг блоков к новому месту

        boolean depth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean cullWas = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        HudScale.begin(mc);
        begin2d();
        // колонка: блоки сверху вниз, место — по блокам, которые видны или появляются
        float y = MARGIN + MRConfig.CLIENT.hudOffsetY;
        float columnTop = y;
        float columnBottom = -1;
        stripRect = null;
        if (ARMOR_BLOCK.visible()) {
            place(ARMOR_BLOCK, y, ease);
            fly(ARMOR_BLOCK, x0, w, sw, right, () -> drawArmor(mc, x0, ARMOR_BLOCK.y, w, alpha(ARMOR_BLOCK)));
            columnBottom = ARMOR_BLOCK.y + armorH();
            y += armorH() + GAP;
        }
        if (STRIP_BLOCK.visible()) {
            // пока открыт полноэкранный экран, строку рисует он (разворот и сворачивание)
            Runnable draw;
            if (unified) {
                place(STRIP_BLOCK, y, ease);
                draw = () -> drawStrip(mc, x0, STRIP_BLOCK.y, w, alpha(STRIP_BLOCK));
                lastStrip = new float[]{x0, STRIP_BLOCK.y, flyShift(STRIP_BLOCK, x0, w, sw, right), w};
                fly(STRIP_BLOCK, x0, w, sw, right, screen ? () -> { } : draw);
                columnBottom = STRIP_BLOCK.y + stripH();
                y += stripH() + GAP;
            } else {
                float[] at = separatePlace(player, sw, sh, w, dt);
                boolean r = at[0] + w / 2F > sw / 2F;
                STRIP_BLOCK.y = STRIP_BLOCK.goal = at[1];
                draw = () -> drawStrip(mc, at[0], at[1], w, alpha(STRIP_BLOCK));
                lastStrip = new float[]{at[0], at[1], flyShift(STRIP_BLOCK, at[0], w, sw, r), w};
                fly(STRIP_BLOCK, at[0], w, sw, r, screen ? () -> { } : draw);
                stripRect = new float[]{at[0], at[1], w, stripH()};
            }
        } else {
            lastStrip = null;
        }
        if (ITEM_BLOCK.visible()) {
            place(ITEM_BLOCK, y, ease);
            fly(ITEM_BLOCK, x0, w, sw, right, () -> itemH = drawItem(mc, player, x0, ITEM_BLOCK.y, w, alpha(ITEM_BLOCK)));
            columnBottom = ITEM_BLOCK.y + itemH;
        }
        columnRect = columnBottom > columnTop ? new float[]{x0, columnTop, w, columnBottom - columnTop} : null;
        end2d();
        HudScale.end();
        lastStrip = HudScale.toGame(mc, lastStrip); // полноэкранный экран — в единицах игры
        if (depth) {
            GlStateManager.enableDepth();
        }
        if (cullWas) {
            GlStateManager.enableCull();
        }
    }

    private static void place(Block b, float y, float ease) {
        b.goal = y;
        if (b.y < 0 || b.p < 0.02F && b.target) {
            b.y = y; // только появляется — сразу на своём месте
        } else {
            b.y += (y - b.y) * ease;
            if (Math.abs(y - b.y) < 0.05F) {
                b.y = y;
            }
        }
    }

    private static float alpha(Block b) {
        return 1 - 0.6F * (1 - easeInOut(b.p));
    }

    /** Блок за краем экрана на долю 1 − p: левый — за левым краем, правый — за правым. */
    private static void fly(Block b, float x, int w, int sw, boolean right, Runnable draw) {
        float dx = flyShift(b, x, w, sw, right);
        if (HudStyle.minecraft()) {
            dx = Math.round(dx); // Minecraft: блоки едут целыми пикселями
        }
        flyDx = dx;
        GlStateManager.pushMatrix();
        GlStateManager.translate(dx, 0, 0);
        draw.run();
        GlStateManager.popMatrix();
        flyDx = 0;
    }

    private static float flyShift(Block b, float x, int w, int sw, boolean right) {
        float k = 1 - easeInOut(b.p);
        return right ? (sw - x + 40) * k : -(x + w + 40) * k;
    }

    /**
     * Полноэкранный экран свернулся в строку (шаг 4г): дальше её рисует HUD — сразу на месте, заливка уходит назад;
     * при выключенном HUD строка висит ещё 3 с и улетает (Антон 02.12).
     */
    static void screenClosed() {
        STRIP_BLOCK.p = 1;
        fill = 1;
        EntityPlayerSP player = Minecraft.getMinecraft().player;
        if (player != null && HudModes.of(HudModes.hudHelmet(player)) == HudModes.OFF) {
            offStripUntil = Minecraft.getSystemTime() + 3000;
        }
    }

    /** Видимые блоки колонки доехали до своих мест (после смены пресета или режима они плавно съезжаются). */
    static boolean columnSettled() {
        for (Block b : new Block[]{ARMOR_BLOCK, STRIP_BLOCK, ITEM_BLOCK}) {
            if (b.visible() && b.y != b.goal) {
                return false;
            }
        }
        return true;
    }

    /** Высота карточки предмета, как её нарисовали в последний раз. */
    static float itemH() {
        return itemH;
    }

    static float easeInOut(float t) {
        return t < 0.5F ? 4 * t * t * t : 1 - (float) Math.pow(-2 * t + 2, 3) / 2;
    }

    /** Ширина колонки: не уже концепта, и в каждой ячейке брони помещается «100%»; Minecraft — четыре ячейки. */
    static int width(FontRenderer fr) {
        if (HudStyle.minecraft()) {
            return MC_W;
        }
        int cell = 21 + fr.getStringWidth("100%") + 3;
        int strip = 6 + fr.getStringWidth(I18n.format("matterrebirth.panel.title")) + 8 + coresWidth();
        return Math.max(MIN_W, Math.max(4 * cell, strip));
    }

    /** Высота блока брони: у Minecraft — ячейки панели быстрого доступа. */
    static int armorH() {
        return HudStyle.minecraft() ? HudStyle.CELLS_H : ARMOR_H;
    }

    /** Высота строки «Нейросвязь»: у Minecraft — табло, заголовок и строки групп, где есть клоны (как у табло игры). */
    static int stripH() {
        if (!HudStyle.minecraft()) {
            return STRIP_H;
        }
        int rows = 0;
        for (int v : NeuroPanel.counts()) {
            if (v > 0) {
                rows++;
            }
        }
        return BOARD_TITLE + BOARD_ROW * rows;
    }

    private static int coresWidth() {
        return (int) Math.ceil(CORE_STEP * NeuroPanel.SLOTS + SEP_GAP + 3.5F);
    }

    /** Раздельный режим: место строки «Нейросвязь» по настройке; не уходит за край экрана. */
    private static float[] separatePlace(EntityPlayerSP player, int sw, int sh, int w, long dt) {
        MRConfig.Client c = MRConfig.CLIENT;
        float x, y;
        switch (c.panelPosition) {
            case UNDER_IC2: { // слева под HUD IC2; его высота меняется с предметом в руках — строка плавно едет за ним
                x = MARGIN;
                float[] ic2 = HudScale.fromGame(Minecraft.getMinecraft(), Ic2HudBounds.rect());
                float target = Math.min(ic2 == null ? MARGIN : ic2[1] + ic2[3] + GAP, sh - MARGIN - stripH());
                stripTop = stripTop < 0 ? target : stripTop + (target - stripTop) * (1 - (float) Math.exp(-dt / 70.0));
                y = Math.round(stripTop);
                break;
            }
            case BOTTOM_RIGHT:
                x = sw - MARGIN - w;
                y = sh - MARGIN - stripH();
                break;
            case CUSTOM:
                x = MARGIN + (sw - 2 * MARGIN - w) * Math.max(0, Math.min(100, c.panelX)) / 100F;
                y = MARGIN + (sh - 2 * MARGIN - stripH()) * Math.max(0, Math.min(100, c.panelY)) / 100F;
                break;
            default: // справа вверху, под значками эффектов (есть эффекты — плавно опускается под них)
                x = sw - MARGIN - w;
                float target = Math.max(MARGIN, potionBottom(player) / HudScale.k(Minecraft.getMinecraft()) + 3);
                stripTop = stripTop < 0 ? target : stripTop + (target - stripTop) * (1 - (float) Math.exp(-dt / 70.0));
                y = Math.round(stripTop);
                break;
        }
        return new float[]{Math.max(0, x), Math.max(0, y)};
    }

    /** Низ значков эффектов в правом верхнем углу, как их рисует игра (полезные — первый ряд, остальные — второй). */
    private static int potionBottom(EntityPlayerSP player) {
        int bottom = 0;
        for (PotionEffect effect : player.getActivePotionEffects()) {
            Potion potion = effect.getPotion();
            if (potion.shouldRenderHUD(effect) && potion.hasStatusIcon() && effect.doesShowParticles()) {
                bottom = Math.max(bottom, potion.isBeneficial() ? 1 + 24 : 1 + 26 + 24);
            }
        }
        return bottom;
    }

    // --- броня ---

    private static void drawArmor(Minecraft mc, float x0, float y0, int w, float a) {
        if (HudStyle.minecraft()) {
            drawArmorMc(mc, x0, y0, a);
            return;
        }
        FontRenderer fr = mc.fontRenderer;
        NeuroPanel.glass(x0, y0, w, ARMOR_H, a, TINT);
        float cw = w / 4F;
        GlStateManager.disableTexture2D();
        for (int i = 1; i < 4; i++) {
            float x = x0 + i * cw;
            HudDraw.fillRounded(x - 0.25F, y0 + 5.5F, 0.5F, ARMOR_H - 11, 0, HudDraw.argb(0xFFFFFF, 0.12F * a), HudDraw.argb(0xFFFFFF, 0.12F * a));
        }
        int[] charge = new int[4];
        for (int i = 0; i < 4; i++) {
            ItemStack s = armor[i];
            charge[i] = s.isEmpty() ? -1 : charge(s, i == 0);
            if (charge[i] < 0) {
                continue;
            }
            float x = x0 + i * cw;
            float bw = cw - 24;
            int col = charge[i] > 50 ? GREEN : charge[i] > 20 ? YELLOW : RED;
            GlStateManager.disableTexture2D();
            HudDraw.fillRounded(x + 21, y0 + 16.5F, bw, 2, 1, HudDraw.argb(0xFFFFFF, 0.16F * a), HudDraw.argb(0xFFFFFF, 0.16F * a));
            if (charge[i] > 0) {
                HudDraw.fillRounded(x + 21, y0 + 16.5F, Math.max(2, bw * charge[i] / 100F), 2, 1, HudDraw.argb(col, a), HudDraw.argb(col, a));
            }
            NeuroPanel.text(fr, charge[i] + "%", Math.round(x + 21), Math.round(y0 + 5), WHITE, a);
        }
        // значки поверх иконок: ночное зрение у шлема, ранец у нагрудника (как у HUD IC2)
        ItemStack badge0 = nbt(armor[0], "Nightvision") ? icon(0) : null;
        ItemStack badge1 = null;
        int badge1Col = YELLOW;
        if (nbt(armor[1], "jetpack")) {
            boolean hover = nbt(armor[1], "hoverMode");
            badge1 = icon(hover ? 2 : 1);
            badge1Col = hover ? YELLOW : SOFT;
        }
        for (int i = 0; i < 4; i++) {
            float x = x0 + i * cw;
            if (armor[i].isEmpty()) {
                emptySlot(mc, i, Math.round(x + 3), Math.round(y0 + 4), a);
            } else {
                item(mc, armor[i], Math.round(x + 3), Math.round(y0 + 4), 16);
            }
        }
        if (badge0 != null) {
            badge(mc, badge0, x0 + 15.5F, y0 + 19, CYAN, a);
        }
        if (badge1 != null) {
            badge(mc, badge1, x0 + cw + 15.5F, y0 + 19, badge1Col, a);
        }
    }

    /**
     * Minecraft: броня в четырёх ячейках, как панель быстрого доступа; заряд — числом на месте количества в стопке (правый
     * нижний угол ячейки, с тенью), цветом чата по заряду, без полоски прочности (концепт v4, Антон 05.12).
     */
    private static void drawArmorMc(Minecraft mc, float x0, float y0, float a) {
        FontRenderer fr = mc.fontRenderer;
        int x = Math.round(x0), y = Math.round(y0);
        HudStyle.cells(x, y, 4, a);
        for (int i = 0; i < 4; i++) {
            int ix = x + 3 + HudStyle.CELL * i;
            if (armor[i].isEmpty()) {
                emptySlot(mc, i, ix, y + 3, a / 0.35F * 0.9F); // силуэт пустого слота, как в инвентаре
            } else {
                item(mc, armor[i], ix, y + 3, 16);
            }
        }
        for (int i = 0; i < 4; i++) {
            int c = armor[i].isEmpty() ? -1 : charge(armor[i], i == 0);
            if (c < 0) {
                continue;
            }
            stackCount(mc, fr, c + "%", x + 3 + HudStyle.CELL * i, y + 3, HudStyle.chargeColor(c), a);
        }
    }

    /**
     * Число в ячейке как число стопки игры: шрифт игры (обычный или Юникода — по настройке игрока, как у «64»), с тенью,
     * прижат к правому нижнему углу значка. Не влезает в ячейку («100%» обычным шрифтом шире на 7 пикселей) — мельче,
     * около 3/4, с округлением вниз до целых экранных пикселей на точку шрифта (буквы чёткие).
     */
    private static void stackCount(Minecraft mc, FontRenderer fr, String t, int x, int y, int rgb, float a) {
        if (a < 0.1F) {
            return;
        }
        int f = guiFactor(mc);
        int w = fr.getStringWidth(t);
        float s = w <= 19 ? 1 : Math.max(1, (int) (0.75F * f)) / (float) f;
        float tx = x + 17 - w * s, ty = y + 17 - 8 * s; // низ тени — там же, где у «64»
        GlStateManager.enableTexture2D();
        GlStateManager.pushMatrix();
        GlStateManager.translate(Math.round(tx * f) / (float) f, Math.round(ty * f) / (float) f, 0);
        GlStateManager.scale(s, s, 1);
        fr.drawString(t, 0, 0, HudDraw.argb(rgb, a), true);
        GlStateManager.popMatrix();
    }

    /** Заряд в процентах как у HUD IC2: полоса предмета, заряд EU или прочность; −1 — показывать нечего. */
    private static int charge(ItemStack s, boolean head) {
        if (s.getItem() instanceof IItemHudProvider.IItemHudBarProvider) {
            return clampPercent(((IItemHudProvider.IItemHudBarProvider) s.getItem()).getBarPercent(s));
        }
        if (s.getItem() instanceof IElectricItem || head) {
            double max = ElectricItem.manager.getMaxCharge(s);
            return max > 0 ? clampPercent((int) Math.round(ElectricItem.manager.getCharge(s) * 100 / max)) : head ? 0 : -1;
        }
        if (s.isItemStackDamageable()) {
            return clampPercent((int) Math.round((1 - s.getItem().getDurabilityForDisplay(s)) * 100));
        }
        return -1;
    }

    private static int clampPercent(int p) {
        return Math.max(0, Math.min(100, p));
    }

    private static boolean nbt(ItemStack s, String key) {
        NBTTagCompound tag = s.getTagCompound();
        return tag != null && tag.getBoolean(key);
    }

    /** Значки IC2: 0 ночное зрение, 1 ранец, 2 электрический ранец (режим зависания). */
    private static ItemStack icon(int which) {
        if (nightvisionIcon == null) {
            nightvisionIcon = IC2Items.getItem("nightvision_goggles");
            jetpackIcon = IC2Items.getItem("jetpack");
            jetpackElectricIcon = IC2Items.getItem("jetpack_electric");
        }
        ItemStack s = which == 0 ? nightvisionIcon : which == 1 ? jetpackIcon : jetpackElectricIcon;
        return s == null || s.isEmpty() ? null : s;
    }

    /** Значок в кружке у правого нижнего угла иконки; правый край левее полосы заряда (она с x + 21). */
    private static void badge(Minecraft mc, ItemStack s, float cx, float cy, int col, float a) {
        GlStateManager.disableTexture2D();
        HudDraw.fillRounded(cx - 4.5F, cy - 4.5F, 9, 9, 4.5F, HudDraw.argb(0x0E0C16, 0.9F * a), HudDraw.argb(0x0E0C16, 0.9F * a));
        // подложка цвета значка: тёмные очки ночного зрения иначе сливаются с тёмным кружком (снимок /mrhud 03.12)
        HudDraw.fillRounded(cx - 4.5F, cy - 4.5F, 9, 9, 4.5F, HudDraw.argb(col, 0.38F * a), HudDraw.argb(col, 0.38F * a));
        HudDraw.ring(cx - 4.5F, cy - 4.5F, 9, 9, 4.5F, 0.5F, HudDraw.argb(col, 0.9F * a));
        item(mc, s, cx - 3.5F, cy - 3.5F, 7);
    }

    private static void emptySlot(Minecraft mc, int i, int x, int y, float a) {
        GlStateManager.enableTexture2D();
        mc.getTextureManager().bindTexture(EMPTY_SLOT[i]);
        GlStateManager.color(1, 1, 1, 0.35F * a);
        net.minecraft.client.gui.Gui.drawModalRectWithCustomSizedTexture(x, y, 0, 0, 16, 16, 16, 16);
        GlStateManager.color(1, 1, 1, 1);
    }

    /** Значок предмета размером size (16 — как в инвентаре). */
    private static void item(Minecraft mc, ItemStack s, float x, float y, float size) {
        GlStateManager.pushMatrix();
        GlStateManager.translate(x, y, 0);
        GlStateManager.scale(size / 16, size / 16, 1);
        GlStateManager.enableTexture2D();
        GlStateManager.color(1, 1, 1, 1);
        GlStateManager.enableDepth(); // объёмные блоки в руке рисуются с глубиной (буфер глубины перед HUD очищен)
        RenderHelper.enableGUIStandardItemLighting();
        mc.getRenderItem().renderItemAndEffectIntoGUI(mc.player, s, 0, 0);
        RenderHelper.disableStandardItemLighting();
        GlStateManager.popMatrix();
        begin2d();
    }

    // --- строка «Нейросвязь» ---

    /** Части строки для разворота полноэкранного экрана (шаг 4г): стекло, надпись, ядра, остальное (кольца, счётчики). */
    static final int GLASS = 1;
    static final int LABEL = 2;
    static final int CORES = 4;
    static final int REST = 8;
    static final int ALL = GLASS | LABEL | CORES | REST;
    /** Цвет залитой надписи (раскадровка открытия). */
    static final int FILL = 0xCD96FF;

    static void drawStrip(Minecraft mc, float x0, float y0, int w, float a) {
        drawStrip(mc, x0, y0, w, a, ALL, fill);
    }

    /** Строка по частям parts; f — заливка надписи и свечение ядер при удержании клавиши HUD. */
    static void drawStrip(Minecraft mc, float x0, float y0, int w, float a, int parts, float f) {
        if (HudStyle.minecraft()) {
            drawStripMc(mc, x0, y0, w, a, parts, f);
            return;
        }
        FontRenderer fr = mc.fontRenderer;
        int[] n = NeuroPanel.counts();
        boolean alarm = n[NeuroPanel.SLOT_TROUBLE] > 0;
        if (alarm && (parts & REST) != 0) { // беда — строка светится красным
            GlStateManager.disableTexture2D();
            for (int i = 0; i < GLOW.length; i++) {
                int d = i + 1;
                HudDraw.ring(x0 - d, y0 - d, w + 2 * d, STRIP_H + 2 * d, 5 + d, 1, HudDraw.argb(RED, GLOW[i] * a));
            }
        }
        if ((parts & GLASS) != 0) {
            NeuroPanel.glass(x0, y0, w, STRIP_H, a, STRIP_TINT);
        }
        if ((parts & LABEL) != 0) {
            drawLabel(mc, fr, x0, y0, a, f, WHITE, FILL);
        }
        float small = smallScale(mc);
        float ccy = y0 + STRIP_H / 2F;
        float time = NeuroPanel.coreTime();
        for (int i = 0; i < NeuroPanel.SLOTS; i++) {
            float ccx = slotX(x0, w, i);
            if (i == NeuroPanel.SEP && (parts & REST) != 0) {
                GlStateManager.disableTexture2D();
                float sx = ccx - CORE_STEP / 2 - SEP_GAP / 2 - 0.25F;
                HudDraw.fillRounded(sx, y0 + 4, 0.5F, STRIP_H - 8, 0, HudDraw.argb(0xFFFFFF, 0.18F * a), HudDraw.argb(0xFFFFFF, 0.18F * a));
            }
            int col = NeuroPanel.SLOT_COLOR[i];
            boolean empty = n[i] == 0;
            GlStateManager.disableTexture2D();
            if ((parts & REST) != 0) {
                if (i == NeuroPanel.SLOT_TROUBLE && !empty) { // свечение места беды
                    for (int k = 0; k < GLOW.length; k++) {
                        float r = 5.5F + k * 1.2F;
                        HudDraw.fillRounded(ccx - r, ccy - r, 2 * r, 2 * r, r, HudDraw.argb(col, GLOW[k] * 1.6F * a), HudDraw.argb(col, GLOW[k] * 1.6F * a));
                    }
                }
                HudDraw.arc(ccx, ccy, 5.25F, 0.75F, 0, 1, HudDraw.argb(0xFFFFFF, 0.16F * a));
                if (!empty && i != NeuroPanel.SLOT_NO_LINK) {
                    HudDraw.arc(ccx, ccy, 5.25F, 0.75F, 0, 1, HudDraw.argb(col, a));
                }
            }
            if ((parts & CORES) != 0) {
                // при удержании ядра загораются по очереди слева направо вместе с заливкой
                float k = Math.max(0, Math.min(1, (f - i / 8F) * 4));
                if (k > 0 && !empty) {
                    HudDraw.glow(ccx, ccy, 10, col, 0.6F * k * pulse() * a);
                }
                // ядро: пустое место — бледное и неподвижное, «Нет связи» всегда приглушено
                float ca = (empty ? 80 / 255F : i == NeuroPanel.SLOT_NO_LINK ? 100 / 255F : 1) * a;
                float frame = empty ? (26 + i * 3) % 64 : (time + i * 3) % 64;
                NeuroPanel.drawCore(mc, NeuroPanel.SLOT_CORE[i], ccx - 6, ccy - 6, 12, ca, frame, i == NeuroPanel.SLOT_DEAD ? DEAD_TINT : null);
            }
            if ((parts & REST) != 0) {
                if (i == NeuroPanel.SLOT_PAUSE) { // значок паузы отличает место от «Нет связи»
                    float pa = (empty ? 110 : 240) / 255F * a;
                    GlStateManager.disableTexture2D();
                    HudDraw.fillRounded(ccx - 2.25F, ccy - 2.5F, 1.5F, 5, 0.5F, HudDraw.argb(0xFFFFFF, pa), HudDraw.argb(0xFFFFFF, pa));
                    HudDraw.fillRounded(ccx + 0.75F, ccy - 2.5F, 1.5F, 5, 0.5F, HudDraw.argb(0xFFFFFF, pa), HudDraw.argb(0xFFFFFF, pa));
                }
                CloneAlerts.drawSlotFx(i, ccx, ccy, a); // вспышка и пульс уведомления — под счётчиком
                counter(mc, fr, String.valueOf(n[i]), ccx + 6.5F, ccy + 6.5F, col, empty, small, a);
            }
        }
    }

    /** Надпись «Нейросвязь»; f — заливка слева направо цветом fillCol (удержание клавиши HUD), отсечённая по доле f. */
    private static void drawLabel(Minecraft mc, FontRenderer fr, float x0, float y0, float a, float f, int col, int fillCol) {
        String title = I18n.format("matterrebirth.panel.title");
        int lx = Math.round(x0 + 6);
        int ly = stripTitleY(mc, y0);
        NeuroPanel.text(fr, title, lx, ly, col, a);
        if (f > 0) {
            float tw = fr.getStringWidth(title) + 1;
            int scale = guiFactor(mc); // экранных пикселей на пиксель HUD
            int sx = Math.round((lx + flyDx) * scale);
            int sxe = Math.round((lx + flyDx + tw * Math.min(1, f)) * scale);
            if (sxe > sx) {
                GL11.glEnable(GL11.GL_SCISSOR_TEST);
                GL11.glScissor(sx, mc.displayHeight - Math.round((ly + 10) * scale), sxe - sx, 11 * scale);
                NeuroPanel.text(fr, title, lx, ly, fillCol, a);
                GL11.glDisable(GL11.GL_SCISSOR_TEST);
            }
        }
    }

    /**
     * Minecraft: табло, как у игры (концепт v4): заголовок «Нейросвязь» на полосе 0x60 по центру, строки только у групп,
     * где есть клоны, на подложке 0x50, название цветом чата, число справа красным, текст без тени; «Нет связи» —
     * шифрованными буквами, как §k. Удержание (вариант А): полоса заголовка заливается белым слева направо, надпись желтеет.
     * Уведомление подсвечивает строку своей группы.
     */
    private static void drawStripMc(Minecraft mc, float fx, float fy, int w, float a, int parts, float f) {
        FontRenderer fr = mc.fontRenderer;
        int[] n = NeuroPanel.counts();
        int x = Math.round(fx), y = Math.round(fy);
        float k = Math.min(1, f);
        if ((parts & GLASS) != 0) {
            GlStateManager.disableTexture2D();
            HudStyle.px(x, y, w, 9, HudDraw.argb(0x000000, 0x60 / 255F * a));
            HudStyle.px(x, y + 9, w, 1, HudDraw.argb(0x000000, 0x50 / 255F * a));
            if (k > 0) {
                HudStyle.px(x, y, Math.round(w * k), 9, HudDraw.argb(0xFFFFFF, 0.3F * a));
            }
        }
        if ((parts & LABEL) != 0) {
            String title = I18n.format("matterrebirth.panel.title");
            int tx = Math.round(x + w / 2F - width(fr, title, 1) / 2);
            int ty = boardTextY(mc, y);
            smallText(mc, fr, title, tx, ty, 0xFFFFFF, 1, a, false);
            if (k > 0) {
                clipX(mc, x, x + w * k, ty, () -> smallText(mc, fr, title, tx, ty, HudStyle.TOAST_YELLOW, 1, a, false));
            }
        }
        int yy = y + BOARD_TITLE;
        for (int g : HudStyle.BOARD_ORDER) {
            if (n[g] == 0) {
                continue;
            }
            if ((parts & GLASS) != 0) {
                GlStateManager.disableTexture2D();
                HudStyle.px(x, yy, w, BOARD_ROW, HudDraw.argb(0x000000, 0x50 / 255F * a));
            }
            if ((parts & REST) != 0) {
                CloneAlerts.drawRowFx(g, x, yy, w, BOARD_ROW, a);
                String name = I18n.format("matterrebirth.fs.group." + g);
                if (g == NeuroPanel.SLOT_NO_LINK) {
                    name = obfuscated(name);
                }
                int ty = boardTextY(mc, yy);
                smallText(mc, fr, name, x + 2, ty, HudStyle.GROUP_CHAT[g], 1, a, false);
                String v = String.valueOf(n[g]);
                smallText(mc, fr, v, x + w - 1 - width(fr, v, 1), ty, HudStyle.CHAT_RED, 1, a, false);
            }
            yy += BOARD_ROW;
        }
    }

    /** y строки текста табло с верхом y: середина букв — на середине строки 9 (у шрифта Юникода буквы ниже). */
    static int boardTextY(Minecraft mc, float y) {
        return Math.round(y + BOARD_ROW / 2F - textMid(mc, 1));
    }

    private static final java.util.Random OBF = new java.util.Random();
    private static final String OBF_CYR = "абвгдежзиклмнопрстуфхцчшщыэюя";
    private static final String OBF_LAT = "abcdefghijklmnopqrstuvwxyz";

    /**
     * Шифрованный текст, как §k игры: каждая буква в каждом кадре — случайная. Свой, потому что §k игры не трогает кириллицу
     * (ищет букву в таблице ASCII). Пробелы остаются.
     */
    static String obfuscated(String t) {
        StringBuilder b = new StringBuilder(t.length());
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            boolean cyr = Character.UnicodeBlock.of(c) == Character.UnicodeBlock.CYRILLIC;
            String from = cyr ? OBF_CYR : OBF_LAT;
            b.append(Character.isLetter(c) ? from.charAt(OBF.nextInt(from.length())) : c);
        }
        return b.toString();
    }

    /** Рисовать только между x0 и x1 (пиксели HUD) в строке текста с верхом ty: заливка надписи при удержании. */
    private static void clipX(Minecraft mc, float x0, float x1, float ty, Runnable draw) {
        int scale = guiFactor(mc); // экранных пикселей на пиксель HUD
        int sx = Math.round((x0 + flyDx) * scale);
        int sxe = Math.round((x1 + flyDx) * scale);
        if (sxe <= sx) {
            return;
        }
        GL11.glEnable(GL11.GL_SCISSOR_TEST);
        GL11.glScissor(sx, mc.displayHeight - Math.round((ty + 10) * scale), sxe - sx, 12 * scale);
        draw.run();
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
    }

    /** Середина места i в строке шириной w от x0 (между тревожными и нейтральными — разделитель). */
    static float slotX(float x0, int w, int i) {
        float x = x0 + w - 3.5F - CORE_STEP * NeuroPanel.SLOTS - SEP_GAP;
        return x + CORE_STEP * i + (i >= NeuroPanel.SEP ? SEP_GAP : 0) + CORE_STEP / 2;
    }

    /** Мягкая пульсация свечения ядер (1,1 с), как в раскадровке открытия. */
    static float pulse() {
        return 0.78F + 0.22F * (float) Math.sin(Minecraft.getSystemTime() * 2 * Math.PI / 1100);
    }

    /** Счётчик места: плашка в правом нижнем углу ядра, как число у стопки предметов, поверх кольца и свечения. */
    private static void counter(Minecraft mc, FontRenderer fr, String t, float right, float bottom, int col, boolean empty, float s, float a) {
        float tw = width(fr, t, s);
        float top = capTop(mc, s);
        float th = 7 * s - top; // высота цифр
        float bw = tw + 2.5F;
        float bh = th + 1.5F;
        float bx = right - bw;
        float by = bottom - bh;
        GlStateManager.disableTexture2D();
        HudDraw.fillRounded(bx, by, bw, bh, Math.min(bh / 2, 2.5F), HudDraw.argb(0x0E0C16, 0.92F * a), HudDraw.argb(0x0E0C16, 0.92F * a));
        HudDraw.ring(bx, by, bw, bh, Math.min(bh / 2, 2.5F), 0.5F, HudDraw.argb(col, (empty ? 60 : 200) / 255F * a));
        smallText(mc, fr, t, bx + 1.25F, by + 0.75F - top, empty ? DIM : WHITE, s, a, false);
    }

    // --- предмет в руках ---

    /** Карточка предмета; возвращает её высоту. */
    private static float drawItem(Minecraft mc, EntityPlayerSP player, float x0, float y0, int w, float a) {
        if (HudStyle.minecraft()) {
            return drawItemMc(mc, player, x0, y0, w, a);
        }
        FontRenderer fr = mc.fontRenderer;
        float s = smallScale(mc);
        float ls = 8 * s + 2.5F;
        List<String> lines = main.isEmpty() ? new ArrayList<>() : info(player, main, 4);
        float mainH = main.isEmpty() ? 0 : Math.max(25, 15 + lines.size() * ls + 3);
        List<String> offLines = off.isEmpty() ? new ArrayList<>() : info(player, off, 1);
        float offH = off.isEmpty() ? 0 : 4 + Math.max(12, ls * (1 + offLines.size())) + 4;
        float h = Math.max(1, mainH + offH);
        NeuroPanel.glass(x0, y0, w, h, a, TINT);
        int textW = w - 25 - 4;
        if (!main.isEmpty()) {
            item(mc, main, Math.round(x0 + 5), Math.round(y0 + 5), 16);
            NeuroPanel.text(fr, fr.trimStringToWidth(main.getDisplayName(), textW), Math.round(x0 + 25), Math.round(y0 + 5), WHITE, a);
            for (int i = 0; i < lines.size(); i++) {
                smallText(mc, fr, trim(fr, lines.get(i), textW / s), x0 + 25, y0 + 15 + i * ls, SOFT, s, a, true);
            }
        }
        if (!off.isEmpty()) {
            float yy = y0 + mainH;
            if (mainH > 0) {
                GlStateManager.disableTexture2D();
                HudDraw.fillRounded(x0 + 5, yy - 0.25F, w - 10, 0.5F, 0, HudDraw.argb(0xFFFFFF, 0.12F * a), HudDraw.argb(0xFFFFFF, 0.12F * a));
            }
            item(mc, off, Math.round(x0 + 7), Math.round(yy + 4), 12);
            String name = I18n.format("matterrebirth.hud.offhand", off.getDisplayName());
            smallText(mc, fr, trim(fr, name, textW / s), x0 + 25, yy + 4, SOFT, s, a, true);
            for (int i = 0; i < offLines.size(); i++) {
                smallText(mc, fr, trim(fr, offLines.get(i), textW / s), x0 + 25, yy + 4 + (i + 1) * ls, DIM, s, a, true);
            }
        }
        return h;
    }

    /**
     * Minecraft (концепт v4): предмет — в ячейке панели быстрого доступа, с полоской прочности и числом стопки, как рисует
     * игра; рядом название (цветом редкости, как в подсказке) и строка описания серым; вторая рука — так же ниже, ячейки
     * вплотную, как в панели быстрого доступа: шаг CELL, рамки общие (Антон 06.12). Справа от колонки текст — слева от
     * ячейки, по правому краю.
     */
    private static float drawItemMc(Minecraft mc, EntityPlayerSP player, float x0, float y0, int w, float a) {
        boolean right = MRConfig.CLIENT.hudSide == MRConfig.HudSide.RIGHT;
        int x = Math.round(x0), y = Math.round(y0);
        int h = 0;
        if (!main.isEmpty()) {
            List<String> lines = info(player, main, 2);
            // над второй рукой: без нижнего чёрного контура, грань между ячейками — серая, как в панели быстрого доступа
            itemRowMc(mc, main, tooltipName(player, main), String.join(" · ", lines), x, y, w, right, a, 0, off.isEmpty() ? 22 : 21);
            h = HudStyle.CELLS_H;
        }
        if (!off.isEmpty()) {
            int yy = y + (h > 0 ? HudStyle.CELL : 0); // ячейки вплотную: шаг CELL, как в панели быстрого доступа
            List<String> lines = info(player, off, 1);
            lines.add(0, I18n.format("matterrebirth.hud.offhand_short"));
            itemRowMc(mc, off, tooltipName(player, off), String.join(" · ", lines), x, yy, w, right, a, h > 0 ? 1 : 0, h > 0 ? 21 : 22);
            h = yy - y + HudStyle.CELLS_H;
        }
        return Math.max(1, h);
    }

    /** v0, rows — какие строки текстуры ячейки рисовать (HudStyle.cellRows): вся ячейка — 0 и 22. */
    private static void itemRowMc(Minecraft mc, ItemStack st, String name, String line, int x, int y, int w, boolean right, float a,
                                  int v0, int rows) {
        FontRenderer fr = mc.fontRenderer;
        float s = smallScale(mc);
        int cx = right ? x + w - HudStyle.CELL - 2 : x;
        HudStyle.cellRows(cx, y, v0, rows, a);
        item(mc, st, cx + 3, y + 3, 16);
        GlStateManager.enableTexture2D();
        mc.getRenderItem().renderItemOverlayIntoGUI(fr, st, cx + 3, y + 3, null); // прочность и число стопки — как у игры
        begin2d();
        name = trim(fr, name, MC_TEXT_W);
        line = trim(fr, line, MC_TEXT_W / s);
        float nw = width(fr, name, 1);
        float lw = width(fr, line, s);
        int tx = right ? cx - 3 : cx + HudStyle.CELL + 5;
        smallText(mc, fr, name, right ? tx - nw : tx, y + 2, 0xFFFFFF, 1, a, true);
        if (!line.isEmpty()) {
            smallText(mc, fr, line, right ? tx - lw : tx, y + 12, HudStyle.CHAT_GREY, s, a, true);
        }
    }

    /**
     * Строки описания как у HUD IC2: у предметов IC2 — их строки для HUD, у остальных — обычная подсказка без названия.
     * Подробность — по F3+H (Антон 01.12: продвинутый режим IC2 совмещён с полным).
     */
    private static List<String> info(EntityPlayerSP player, ItemStack s, int max) {
        boolean advanced = Minecraft.getMinecraft().gameSettings.advancedItemTooltips;
        List<String> out = new ArrayList<>();
        try {
            if (s.getItem() instanceof IItemHudInfo) {
                out.addAll(((IItemHudInfo) s.getItem()).getHudInfo(s, advanced));
            } else {
                List<String> tip = s.getTooltip(player, advanced ? ITooltipFlag.TooltipFlags.ADVANCED : ITooltipFlag.TooltipFlags.NORMAL);
                out.addAll(tip.subList(Math.min(1, tip.size()), tip.size()));
            }
        } catch (RuntimeException e) { // чужая подсказка упала — карточка остаётся с названием
            MatterRebirth.LOG.debug("HUD: tooltip of {} failed", s.getItem().getRegistryName(), e);
        }
        out.removeIf(l -> l == null || l.trim().isEmpty());
        if (out.size() > max && max <= 1) {
            out = new ArrayList<>(out.subList(0, max));
        } else if (out.size() > max) {
            int more = out.size() - max + 1;
            out = new ArrayList<>(out.subList(0, max - 1));
            out.add(I18n.format("matterrebirth.panel.more", more));
        }
        return out;
    }

    /** Название, как в первой строке подсказки игры (цветом редкости предмета). */
    private static String tooltipName(EntityPlayerSP player, ItemStack s) {
        try {
            List<String> tip = s.getTooltip(player, ITooltipFlag.TooltipFlags.NORMAL);
            if (!tip.isEmpty() && !tip.get(0).isEmpty()) {
                return tip.get(0);
            }
        } catch (RuntimeException e) { // чужая подсказка упала — обычное название
            MatterRebirth.LOG.debug("HUD: tooltip of {} failed", s.getItem().getRegistryName(), e);
        }
        return s.getDisplayName();
    }

    private static String trim(FontRenderer fr, String s, float width) {
        if (fr.getStringWidth(s) <= width) {
            return s;
        }
        return fr.trimStringToWidth(s, (int) width - fr.getStringWidth("…")) + "…";
    }

    // --- текст и состояние рисования ---

    /**
     * Мелкий текст (≈3/4 шрифта чата, Антон 01.12): масштаб только целыми экранными пикселями на пиксель шрифта, чтобы
     * буквы не расплывались, и не мельче одного; при масштабе интерфейса 2 он равен обычному.
     */
    static float smallScale(Minecraft mc) {
        int f = guiFactor(mc);
        return Math.max(1, Math.round(0.75F * f)) / (float) f;
    }

    /**
     * Середина строки ниже её y при масштабе s — между серединами заглавных и строчных букв: по ней выравниваются значки,
     * ядра и черты рядом с текстом. Шрифт Юникода (его включает и русский язык) рисует буквы ниже обычного: заглавные с 2
     * до 7, строчные с 3 до 7; обычный — заглавные с 0 до 7, строчные с 2 до 7 (замер снимков /mrhud 05.12).
     */
    static float textMid(Minecraft mc, float s) {
        return (mc.isUnicode() ? 4.75F : 4) * s;
    }

    /** Верх заглавных букв ниже y строки при масштабе s (низ у обоих шрифтов — 7·s), см. textMid. */
    static float capTop(Minecraft mc, float s) {
        return (mc.isUnicode() ? 2 : 0) * s;
    }

    /** y надписи «Нейросвязь» в строке с верхом y0: середина строки — на середине стекла, как у ядер. */
    static int stripTitleY(Minecraft mc, float y0) {
        return Math.round(y0 + STRIP_H / 2F - textMid(mc, 1));
    }

    /** y, привязанный к экранным пикселям (как в smallText): буквы не расплываются. */
    static float snap(Minecraft mc, float y) {
        int f = guiFactor(mc);
        return Math.round(y * f) / (float) f;
    }

    /**
     * Ширины строк, какими их на самом деле нарисовал шрифт. getStringWidth у шрифта Юникода (русский язык) считает
     * буквы чуть уже, чем рисует: длинная подсказка в шапке доставала до рамки (Антон 05.12). Справа выравниваем по
     * замеру: строка один раз нарисована — ширина известна; до этого — по getStringWidth.
     */
    private static final Map<String, Integer> WIDTHS = new LinkedHashMap<String, Integer>(256, 0.75F, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
            return size() > 2048; // давно не рисованные; строка, что рисуется каждый кадр, не теряется (замена целиком давала скачки)
        }
    };

    /** Ширина строки t в масштабе s, как её рисует smallText. */
    static float width(FontRenderer fr, String t, float s) {
        Integer w = WIDTHS.get(t);
        return (w != null ? w : fr.getStringWidth(t)) * s;
    }

    /** Для автотеста: строка уже нарисована и её ширина замерена. */
    static boolean measured(String t) {
        return WIDTHS.containsKey(t);
    }

    /** Текст в масштабе s, привязанный к экранным пикселям. */
    static void smallText(Minecraft mc, FontRenderer fr, String t, float x, float y, int rgb, float s, float a, boolean shadow) {
        if (a < 0.1F || t.isEmpty()) {
            return;
        }
        int f = guiFactor(mc);
        HudPerf.begin(HudPerf.TEXT);
        GlStateManager.enableTexture2D();
        GlStateManager.pushMatrix();
        GlStateManager.translate(Math.round(x * f) / (float) f, Math.round(y * f) / (float) f, 0);
        GlStateManager.scale(s, s, 1);
        boolean sh = shadow;
        int end = fr.drawString(t, 0, 0, HudDraw.argb(rgb, a), sh);
        WIDTHS.put(t, sh ? end - 1 : end); // с тенью конец строки дальше на пиксель тени
        GlStateManager.popMatrix();
        HudPerf.end(HudPerf.TEXT);
    }

    private static int gfW = -1, gfH, gfScale, gfFactor;
    private static boolean gfUnicode;

    /** Экранных пикселей на пиксель рисунка: пока рисуется HUD или уведомления — масштаб HUD (HudScale), иначе — игры. */
    static int guiFactor(Minecraft mc) {
        return HudScale.active() ? HudScale.hud(mc) : gameFactor(mc);
    }

    /** Масштаб интерфейса игры, как у ScaledResolution, без нового объекта на каждую строку (их сотни в кадр). */
    static int gameFactor(Minecraft mc) {
        boolean uni = mc.isUnicode();
        if (mc.displayWidth != gfW || mc.displayHeight != gfH || mc.gameSettings.guiScale != gfScale || uni != gfUnicode) {
            gfW = mc.displayWidth;
            gfH = mc.displayHeight;
            gfScale = mc.gameSettings.guiScale;
            if (uni != gfUnicode) {
                WIDTHS.clear(); // другой шрифт — другие ширины
            }
            gfUnicode = uni;
            gfFactor = new ScaledResolution(mc).getScaleFactor();
        }
        return gfFactor;
    }

    private static void begin2d() {
        GlStateManager.disableLighting();
        GlStateManager.disableDepth();
        GlStateManager.disableCull();
        GlStateManager.disableAlpha();
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA, GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.shadeModel(GL11.GL_SMOOTH);
        GlStateManager.color(1, 1, 1, 1);
    }

    private static void end2d() {
        GlStateManager.shadeModel(GL11.GL_FLAT);
        GlStateManager.enableTexture2D();
        GlStateManager.enableAlpha();
        GlStateManager.disableBlend();
        GlStateManager.color(1, 1, 1, 1);
    }
}
