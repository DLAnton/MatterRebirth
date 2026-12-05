package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.network.CloneListMessage;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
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
 * ядро и «0». Карточки клонов рисует полноэкранная «Нейросвязь» (NeuroScreen).
 */
@SideOnly(Side.CLIENT)
@Mod.EventBusSubscriber(modid = MatterRebirth.MOD_ID, value = Side.CLIENT)
public final class NeuroPanel {

    private static final ResourceLocation CORES = new ResourceLocation(MatterRebirth.MOD_ID, "textures/gui/core_states.png");
    /** Колонки атласа ядра (stage6d2/gen_core_atlas.py) и кадров в колонке. */
    private static final int CORE_COLS = 7;
    private static final int FRAMES = 64;
    private static final int CORE_GROW = 0;
    private static final int CORE_PAUSE = 1;
    private static final int CORE_WAIT = 2;
    static final int CORE_ROLLBACK = 3;
    private static final int CORE_RED = 4;
    private static final int CORE_READY = 5;
    private static final int CORE_OFF = 6;

    private static final int TINT = 0x141020;
    private static final int CYAN = 0x5CC8C8;
    private static final int PAUSE_GREY = 0x969696;
    private static final int RED = 0xFF5460;
    private static final int READY = 0x5ADC6E;
    private static final int OFF_GREY = 0x8A8A96;
    /** Скругление стекла. */
    private static final float R = 5;

    private static List<CloneListMessage.Entry> clones = Collections.emptyList();
    /** Список уже приходил (до первого пакета панели нет). */
    private static boolean got;
    /** Автотест (HudTest): счётчики мест вместо настоящих клонов; null — настоящие. */
    static int[] debugCounts;
    /** Автотест (HudTest): список клонов вместо присланного сервером (полноэкранная «Нейросвязь»); null — настоящий. */
    static List<CloneListMessage.Entry> debugClones;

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
        return got || debugCounts != null || debugClones != null;
    }

    /** Клоны игрока (или подставленные автотестом). */
    static List<CloneListMessage.Entry> clones() {
        return debugClones != null ? debugClones : clones;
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
        for (CloneListMessage.Entry e : clones()) {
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

    // --- рисование ---

    /** Тёмное тонированное стекло со светлым краем и плавным бликом сверху (как карточка уведомления). */
    static void glass(float x, float y, float w, float h, float a) {
        glass(x, y, w, h, a, TINT);
    }

    static void glass(float x, float y, float w, float h, float a, int tint) {
        if (HudStyle.minecraft()) { // у Minecraft стекла нет: свои детали (табло, ячейки, полосы боссов)
            return;
        }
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
            HudPerf.begin(HudPerf.TEXT);
            GlStateManager.enableTexture2D();
            fr.drawStringWithShadow(s, x, y, HudDraw.argb(rgb, a));
            HudPerf.end(HudPerf.TEXT);
        }
    }

    /**
     * Время анимации ядер (кадр 0..64, дробная часть — доля до следующего). Часы клиента, а не время мира: время мира
     * сервер раз в секунду поправляет, и ядра от этого вздрагивали; 20 кадров в секунду, как анимации текстур игры.
     */
    static float coreTime() {
        return (Minecraft.getSystemTime() % (FRAMES * 50L)) / 50F;
    }

    /** Ядро из атласа состояний: кадр по часам клиента. */
    static void drawCore(Minecraft mc, int col, float x, float y, float size, float a) {
        drawCore(mc, col, x, y, size, a, coreTime());
    }

    /** Ядро на кадре time (дробная часть отбрасывается); пустое место — неподвижный кадр. */
    static void drawCore(Minecraft mc, int col, float x, float y, float size, float a, float time) {
        drawCore(mc, col, x, y, size, a, time, null);
    }

    /**
     * tint — множитель цвета {r, g, b} (тёмно-красное ядро погибшего), null — без него. Один кадр без наложения
     * следующего: полупрозрачное ядро от наложения двух кадров светлело к концу каждого тика и мерцало 20 раз в секунду,
     * а в слое растворения краёв второй кадр ещё и отсекался порогом прозрачности.
     */
    static void drawCore(Minecraft mc, int col, float x, float y, float size, float a, float time, float[] tint) {
        int frame = ((int) time % FRAMES + FRAMES) % FRAMES;
        float r = tint == null ? 1 : tint[0];
        float g = tint == null ? 1 : tint[1];
        float bl = tint == null ? 1 : tint[2];
        GlStateManager.enableTexture2D();
        mc.getTextureManager().bindTexture(CORES);
        GlStateManager.color(r, g, bl, a);
        coreQuad(x, y, size, col, frame);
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

    /** Форма числа по-русски (1, 21 — n1; 2–4, 22–24 — n2; остальные — n5); в английском все три одинаковы. */
    static String plural(int n) {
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
}
