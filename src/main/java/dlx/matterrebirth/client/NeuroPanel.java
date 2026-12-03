package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.network.CloneListMessage;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.resources.I18n;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.opengl.GL11;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * «Нейросвязь» (6д-2, облик 6д-3): клоны игрока в квантовом нейрошлеме. Что показывать, решает сервер (CloneWatch
 * присылает список); здесь группы, порядок и рисование. В HUD (HelmetHud) — строка «Нейросвязь»: 7 закреплённых мест-групп
 * со счётчиком (Антон 30.11), тревожные | нейтральные; места никогда не перемещаются, пустое — бледное неанимированное
 * ядро и «0». Карточки клонов (drawCard) — для полноэкранной «Нейросвязи» (шаг 4 6д-3).
 */
@SideOnly(Side.CLIENT)
@Mod.EventBusSubscriber(modid = MatterRebirth.MOD_ID, value = Side.CLIENT)
public final class NeuroPanel {

    private static final ResourceLocation CORES = new ResourceLocation(MatterRebirth.MOD_ID, "textures/gui/core_states.png");
    private static final ResourceLocation ANCHOR = new ResourceLocation(MatterRebirth.MOD_ID, "textures/items/dimensional_anchor.png");
    private static final ResourceLocation ICONS = new ResourceLocation("textures/gui/icons.png");
    /** Колонки атласа ядра (stage6d2/gen_core_atlas.py) и кадров в колонке. */
    private static final int CORE_COLS = 7;
    private static final int FRAMES = 64;
    private static final int CORE_GROW = 0;
    private static final int CORE_PAUSE = 1;
    private static final int CORE_WAIT = 2;
    private static final int CORE_ROLLBACK = 3;
    private static final int CORE_RED = 4;
    private static final int CORE_READY = 5;
    private static final int CORE_OFF = 6;

    /** Группы порядка карточек: беда, откат, нет связи, ожидание, рост, готов. */
    private static final int G_TROUBLE = 0;
    private static final int G_ROLLBACK = 1;
    private static final int G_NO_LINK = 2;
    private static final int G_WAIT = 3;
    private static final int G_GROW = 4;
    private static final int G_READY = 5;

    // карточка клона (полноэкранная «Нейросвязь», шаг 4)
    private static final int W = 168;
    private static final int CARD_H = 26;
    private static final int R = 5;

    private static final int TINT = 0x141020;
    private static final int WHITE = 0xF2F2F8;
    private static final int TEXT_DIM = 0xB4B4C0;
    private static final int SUMMARY = 0x9DB5E0;
    private static final int CYAN = 0x5CC8C8;
    private static final int YELLOW = 0xFFD84A;
    private static final int PAUSE_GREY = 0x969696;
    private static final int RED = 0xFF5460;
    private static final int READY = 0x5ADC6E;
    private static final int OFF_GREY = 0x8A8A96;
    private static final float[] GLOW = {0.30F, 0.16F, 0.08F, 0.03F};

    private static List<CloneListMessage.Entry> clones = Collections.emptyList();
    /** Список уже приходил (до первого пакета панели нет). */
    private static boolean got;
    /** Автотест (HudTest): счётчики мест вместо настоящих клонов; null — настоящие. */
    static int[] debugCounts;

    private NeuroPanel() {
    }

    /** Пришёл список клонов (основной поток игры). */
    public static void set(List<CloneListMessage.Entry> list) {
        clones = new ArrayList<>(list);
        got = true;
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.END && Minecraft.getMinecraft().world == null) {
            clones = Collections.emptyList();
            got = false;
        }
    }

    /** Список клонов уже приходил (до первого пакета строки нет). */
    static boolean ready() {
        return got || debugCounts != null;
    }

    // --- строка «Нейросвязь»: места-группы (Антон 30.11) ---

    static final int SLOT_NO_LINK = 0;
    static final int SLOT_STUCK = 1;
    static final int SLOT_TROUBLE = 2;
    static final int SLOT_DEAD = 3;
    static final int SLOT_PAUSE = 4;
    static final int SLOT_GROW = 5;
    static final int SLOT_READY = 6;
    static final int SLOTS = 7;
    /** Перед этим местом — разделитель: тревожные | нейтральные. */
    static final int SEP = 4;
    static final int[] SLOT_COLOR = {OFF_GREY, 0xFFCD50, RED, 0xAA283C, PAUSE_GREY, CYAN, READY};
    static final int[] SLOT_CORE = {CORE_OFF, CORE_WAIT, CORE_RED, CORE_RED, CORE_PAUSE, CORE_GROW, CORE_READY};

    /** Сколько клонов в каждом месте. */
    static int[] counts() {
        if (debugCounts != null) {
            return debugCounts;
        }
        int[] n = new int[SLOTS];
        for (CloneListMessage.Entry e : clones) {
            n[slot(e)]++;
        }
        return n;
    }

    /**
     * Место клона: Нет связи; Стоит (Нужно UU, Мало EU, Диапауза, Перегрузка); Беда (Теряет здоровье, Откат); Погиб;
     * Пауза (кнопкой и «Ожидание» — серое, как на экране машины); Растёт; Готов.
     */
    static int slot(CloneListMessage.Entry e) {
        if (e.status == CloneListMessage.NO_LINK) {
            return SLOT_NO_LINK;
        }
        if (e.dead) {
            return SLOT_DEAD;
        }
        TileReplicator.Status[] all = TileReplicator.Status.values();
        TileReplicator.Status s = e.status >= 0 && e.status < all.length ? all[e.status] : TileReplicator.Status.IDLE;
        boolean grown = e.stage >= TileReplicator.STAGES;
        switch (s) {
            case READY:
                return SLOT_READY;
            case NEED_UU:
            case NO_POWER:
                return grown || s == TileReplicator.Status.NO_POWER ? SLOT_TROUBLE : SLOT_STUCK;
            case ROLLBACK:
                return SLOT_TROUBLE;
            case LOW_POWER:
            case CHARGING:
            case OVERLOAD:
                return SLOT_STUCK;
            case GROWING:
                return SLOT_GROW;
            default: // PAUSED, IDLE
                return SLOT_PAUSE;
        }
    }

    // --- карточка клона (полноэкранная «Нейросвязь», шаг 4) ---

    static List<View> views(Minecraft mc, EntityPlayerSP player) {
        List<View> views = new ArrayList<>(clones.size());
        for (CloneListMessage.Entry e : clones) {
            views.add(new View(e, mc, player));
        }
        views.sort((a, b) -> a.group != b.group ? Integer.compare(a.group, b.group)
                : a.sameDim != b.sameDim ? (a.sameDim ? -1 : 1) : Double.compare(a.dist, b.dist));
        return views;
    }

    private static void drawCard(Minecraft mc, View v, int x, int y) {
        FontRenderer fr = mc.fontRenderer;
        float a = v.group == G_NO_LINK ? 0.6F : 1; // без связи карточка приглушена
        if (v.group == G_TROUBLE) {
            GlStateManager.disableTexture2D();
            for (int i = 0; i < GLOW.length; i++) {
                int d = i + 1;
                HudDraw.ring(x - d, y - d, W + 2 * d, CARD_H + 2 * d, R + d, 1, HudDraw.argb(v.color, GLOW[i]));
            }
        }
        glass(x, y, W, CARD_H, a);
        GlStateManager.disableTexture2D();
        // цветная полоска слева
        HudDraw.fillRounded(x + 4, y + 5, 2, CARD_H - 10, 1, HudDraw.argb(v.color, 0.9F * a), HudDraw.argb(v.color, 0.9F * a));
        // ядро в кольце роста или здоровья
        float ccx = x + 19;
        float ccy = y + CARD_H / 2F;
        HudDraw.arc(ccx, ccy, 10, 1.5F, 0, 1, HudDraw.argb(0xFFFFFF, 0.12F * a));
        HudDraw.arc(ccx, ccy, 10, 1.5F, 0, v.ring, HudDraw.argb(v.color, 0.95F * a));
        drawCore(mc, v.core, ccx - 8, ccy - 8, 16, a);
        // справа: плашка причины и здоровье
        int right = x + W - 6;
        int badgeLeft = right;
        if (v.badge != null) {
            int bw = fr.getStringWidth(v.badge) + 12;
            badgeLeft = right - bw;
            GlStateManager.disableTexture2D();
            HudDraw.fillRounded(badgeLeft, y + 3, bw, 10, 5, HudDraw.argb(v.badgeColor, 0.22F), HudDraw.argb(v.badgeColor, 0.22F));
            HudDraw.ring(badgeLeft, y + 3, bw, 10, 5, 0.5F, HudDraw.argb(v.badgeColor, 0.7F));
            HudDraw.fillRounded(badgeLeft + 3, y + 6, 4, 4, 2, HudDraw.argb(v.badgeColor, 1), HudDraw.argb(v.badgeColor, 1));
            text(fr, v.badge, badgeLeft + 9, y + 4, WHITE, 1);
        }
        int healthLeft = right;
        if (v.hearts >= 0) {
            String h = v.hearts + "/" + TileReplicator.MAX_HEALTH;
            int hw = fr.getStringWidth(h);
            text(fr, h, right - hw, y + 15, WHITE, a);
            healthLeft = right - hw - 11;
            heart(mc, healthLeft, y + 15, a);
        }
        // текст: состояние, подробность, место
        int tx = x + 32;
        String title = fr.trimStringToWidth(v.title, badgeLeft - 4 - tx);
        text(fr, title, tx, y + 4, v.group == G_NO_LINK ? OFF_GREY : WHITE, a);
        int dx = tx + fr.getStringWidth(title) + 5;
        if (v.detail != null && dx < badgeLeft - 8) {
            text(fr, fr.trimStringToWidth(v.detail, badgeLeft - 4 - dx), dx, y + 4, v.group == G_NO_LINK ? OFF_GREY : v.color, a);
        }
        int lx = tx;
        if (v.anchor) {
            drawIcon(mc, ANCHOR, lx, y + 15, 8, a);
            lx += 10;
        }
        int placeRight = healthLeft - 4;
        String place = fr.trimStringToWidth(v.place, placeRight - lx);
        text(fr, place, lx, y + 15, TEXT_DIM, a);
        // полоса здоровья — если после места есть хотя бы 24 пикселя
        int barLeft = lx + fr.getStringWidth(place) + 6;
        int barRight = healthLeft - 4;
        if (v.hearts >= 0 && barRight - barLeft >= 24) {
            int bw = Math.min(40, barRight - barLeft);
            int bx = barRight - bw;
            GlStateManager.disableTexture2D();
            HudDraw.fillRounded(bx, y + 18, bw, 2, 1, HudDraw.argb(0xFFFFFF, 0.14F * a), HudDraw.argb(0xFFFFFF, 0.14F * a));
            HudDraw.fillRounded(bx, y + 18, bw * v.healthFraction, 2, 1, HudDraw.argb(v.healthColor, a), HudDraw.argb(v.healthColor, a));
        }
    }

    // --- рисование ---

    /** Тёмное тонированное стекло со светлым краем и плавным бликом сверху (как карточка уведомления). */
    static void glass(float x, float y, float w, float h, float a) {
        glass(x, y, w, h, a, TINT);
    }

    static void glass(float x, float y, float w, float h, float a, int tint) {
        GlStateManager.disableTexture2D();
        for (int d = 1; d <= 2; d++) {
            HudDraw.fillRounded(x - d + 1, y + d, w + 2 * d - 2, h, R + d, HudDraw.argb(0, 0.06F * a), HudDraw.argb(0, 0.06F * a));
        }
        HudDraw.fillRounded(x, y, w, h, R, HudDraw.argb(tint, 0.78F * a), HudDraw.argb(tint, 0.78F * a));
        HudDraw.fillRounded(x, y, w, h, R, HudDraw.argb(0xFFFFFF, 0.07F * a), HudDraw.argb(0xFFFFFF, 0));
        HudDraw.ring(x, y, w, h, R, 0.5F, HudDraw.argb(0xFFFFFF, 0.28F * a));
    }

    static void text(FontRenderer fr, String s, float x, float y, int rgb, float a) {
        if (a >= 0.1F && !s.isEmpty()) { // у шрифта прозрачность ниже 4/255 считается непрозрачной
            GlStateManager.enableTexture2D();
            fr.drawStringWithShadow(s, x, y, HudDraw.argb(rgb, a));
        }
    }

    /** Ядро из атласа состояний: кадр по времени игры и следующий поверх со смешиванием. */
    static void drawCore(Minecraft mc, int col, float x, float y, float size, float a) {
        drawCore(mc, col, x, y, size, a, (mc.world.getTotalWorldTime() % FRAMES) + mc.getRenderPartialTicks());
    }

    /** Ядро на кадре time (дробная часть — смешивание со следующим); пустое место — неподвижный кадр. */
    static void drawCore(Minecraft mc, int col, float x, float y, float size, float a, float time) {
        drawCore(mc, col, x, y, size, a, time, null);
    }

    /** tint — множитель цвета {r, g, b} (тёмно-красное ядро погибшего), null — без него. */
    static void drawCore(Minecraft mc, int col, float x, float y, float size, float a, float time, float[] tint) {
        int frame = (int) time % FRAMES;
        float mix = time - (int) time;
        float r = tint == null ? 1 : tint[0];
        float g = tint == null ? 1 : tint[1];
        float bl = tint == null ? 1 : tint[2];
        GlStateManager.enableTexture2D();
        mc.getTextureManager().bindTexture(CORES);
        GlStateManager.color(r, g, bl, a);
        coreQuad(x, y, size, col, frame);
        GlStateManager.color(r, g, bl, a * mix);
        coreQuad(x, y, size, col, (frame + 1) % FRAMES);
        GlStateManager.color(1, 1, 1, 1);
    }

    private static void coreQuad(float x, float y, float size, int col, int frame) {
        float u0 = (float) col / CORE_COLS;
        float u1 = (float) (col + 1) / CORE_COLS;
        float v0 = (float) frame / FRAMES;
        float v1 = (float) (frame + 1) / FRAMES;
        Tessellator t = Tessellator.getInstance();
        BufferBuilder b = t.getBuffer();
        b.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);
        b.pos(x, y + size, 0).tex(u0, v1).endVertex();
        b.pos(x + size, y + size, 0).tex(u1, v1).endVertex();
        b.pos(x + size, y, 0).tex(u1, v0).endVertex();
        b.pos(x, y, 0).tex(u0, v0).endVertex();
        t.draw();
    }

    /** Значок предмета 16×16 (якорь) уменьшенным до size. */
    private static void drawIcon(Minecraft mc, ResourceLocation tex, float x, float y, float size, float a) {
        GlStateManager.enableTexture2D();
        mc.getTextureManager().bindTexture(tex);
        GlStateManager.color(1, 1, 1, a);
        Tessellator t = Tessellator.getInstance();
        BufferBuilder b = t.getBuffer();
        b.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);
        b.pos(x, y + size, 0).tex(0, 1).endVertex();
        b.pos(x + size, y + size, 0).tex(1, 1).endVertex();
        b.pos(x + size, y, 0).tex(1, 0).endVertex();
        b.pos(x, y, 0).tex(0, 0).endVertex();
        t.draw();
        GlStateManager.color(1, 1, 1, 1);
    }

    /** Сердце из значков игры (полное красное, 9×9). */
    private static void heart(Minecraft mc, int x, int y, float a) {
        GlStateManager.enableTexture2D();
        mc.getTextureManager().bindTexture(ICONS);
        GlStateManager.color(1, 1, 1, a);
        Gui.drawModalRectWithCustomSizedTexture(x, y - 1, 52, 0, 9, 9, 256, 256);
        GlStateManager.color(1, 1, 1, 1);
    }

    /** Форма числа по-русски (1, 21 — n1; 2–4, 22–24 — n2; остальные — n5); в английском все три одинаковы. */
    private static String plural(int n) {
        int m10 = n % 10;
        int m100 = n % 100;
        if (m10 == 1 && m100 != 11) {
            return "n1";
        }
        if (m10 >= 2 && m10 <= 4 && (m100 < 12 || m100 > 14)) {
            return "n2";
        }
        return "n5";
    }

    /** Одна строка панели: тексты, цвета и порядок из присланного состояния. */
    private static final class View {
        int group;
        String title;
        String detail;
        String badge;
        int badgeColor;
        int color;
        int core;
        float ring;
        /** Здоровье готового клона в единицах, как на экране машины (0..20), или −1. */
        int hearts = -1;
        float healthFraction;
        int healthColor;
        final String place;
        final boolean sameDim;
        /** В машине стоит якорь (значок у места, в любом измерении). */
        final boolean anchor;
        final double dist;

        View(CloneListMessage.Entry e, Minecraft mc, EntityPlayerSP player) {
            sameDim = e.dim == player.dimension;
            anchor = e.anchor;
            dist = sameDim ? player.getDistanceSq(e.x + 0.5, e.y + 0.5, e.z + 0.5) : 0;
            String dimKey = "matterrebirth.dim." + e.dimName;
            place = (I18n.hasKey(dimKey) ? I18n.format(dimKey) : e.dimName) + "  " + e.x + " " + e.y + " " + e.z;
            if (e.status == CloneListMessage.NO_LINK) {
                set(G_NO_LINK, "no_link", OFF_GREY, CORE_OFF, 0);
                detail = I18n.format("matterrebirth.panel.no_power");
                return;
            }
            if (e.dead) {
                set(G_TROUBLE, "dead", RED, CORE_RED, 0);
                return;
            }
            TileReplicator.Status[] all = TileReplicator.Status.values();
            TileReplicator.Status s = e.status >= 0 && e.status < all.length ? all[e.status] : TileReplicator.Status.IDLE;
            float growth = Math.max(0, Math.min(1, e.growth / 1000F));
            if (e.stage >= TileReplicator.STAGES) {
                float health = Math.max(0, Math.min(1, e.health / (float) TileReplicator.MAX_HEALTH));
                if (s == TileReplicator.Status.NEED_UU || s == TileReplicator.Status.NO_POWER) {
                    set(G_TROUBLE, "health", RED, CORE_RED, health);
                    badge(s == TileReplicator.Status.NEED_UU ? "uu_none" : "eu_none", RED);
                } else if (s == TileReplicator.Status.READY) {
                    set(G_READY, "ready", READY, CORE_READY, health);
                } else {
                    stateOf(s, health);
                }
                hearts = e.health;
                healthFraction = health;
                healthColor = color == READY ? READY : RED;
                return;
            }
            stateOf(s, growth);
            String stage = I18n.format("matterrebirth.panel.stage", Math.min(e.stage + 1, TileReplicator.STAGES), TileReplicator.STAGES);
            detail = s == TileReplicator.Status.GROWING ? stage + " · " + e.stagePercent + "%" : stage;
        }

        /** Состояния роста и прочие — как строка состояния на экране машины. */
        private void stateOf(TileReplicator.Status s, float ring) {
            switch (s) {
                case GROWING:
                    set(G_GROW, "growing", CYAN, CORE_GROW, ring);
                    break;
                case NEED_UU:
                    set(G_WAIT, "need_uu", YELLOW, CORE_WAIT, ring);
                    break;
                case LOW_POWER:
                    set(G_WAIT, "low_power", YELLOW, CORE_WAIT, ring);
                    break;
                case CHARGING:
                    set(G_WAIT, "charging", YELLOW, CORE_WAIT, ring);
                    break;
                case OVERLOAD:
                    set(G_WAIT, "overload", RED, CORE_RED, ring);
                    break;
                case PAUSED:
                    set(G_WAIT, "paused", PAUSE_GREY, CORE_PAUSE, ring);
                    break;
                case ROLLBACK:
                    set(G_ROLLBACK, "rollback", Shimmer.color(Minecraft.getMinecraft().world), CORE_ROLLBACK, ring);
                    badge("eu_low", YELLOW);
                    break;
                case NO_POWER:
                    set(G_TROUBLE, "health", RED, CORE_RED, ring);
                    break;
                default:
                    set(G_WAIT, "idle", PAUSE_GREY, CORE_PAUSE, ring);
                    break;
            }
        }

        private void set(int group, String state, int color, int core, float ring) {
            this.group = group;
            this.title = I18n.format("matterrebirth.panel.state." + state);
            this.color = color;
            this.core = core;
            this.ring = ring;
        }

        private void badge(String key, int color) {
            badge = I18n.format("matterrebirth.panel." + key);
            badgeColor = color;
        }
    }
}
