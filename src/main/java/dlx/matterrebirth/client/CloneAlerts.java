package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.mind.CloneWatch;
import dlx.matterrebirth.network.CloneAlertMessage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.ISound;
import net.minecraft.client.audio.PositionedSoundRecord;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.resources.I18n;
import net.minecraft.init.SoundEvents;
import net.minecraft.potion.Potion;
import net.minecraft.potion.PotionEffect;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.SoundCategory;
import net.minecraft.util.SoundEvent;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.opengl.GL11;

import javax.annotation.Nullable;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Уведомления о беде клонов (6д-1; облик 6д-3, концепт vspyshka-uvedomleniya.html, Антон 30.11 и 01.12). Карточка
 * высотой со строку брони, верх на одной линии с верхом колонки HUD; место — по настройке (вверху слева, по центру,
 * справа, внизу справа), карточки обходят колонку HUD, отдельную строку «Нейросвязь», полосы боссов, значки эффектов и
 * панель предметов. Слева ядро в тревожном переливе в круге цвета беды, справа что случилось и где, внизу полоса-таймер.
 * <p>
 * Вспышка: если строка «Нейросвязь» на экране, место группы беды (по виду беды из пакета) 0,5 с вспыхивает двумя
 * кольцами пульса, затем карточка выезжает и проявляется за 250 мс; пока она висит, свечение места пульсирует яркостью
 * раз в 0,9 с; уходит карточка за 250 мс. Строки нет — карточка сразу. Время идёт по часам, которые стоят на паузе игры.
 * До 3 карточек стопкой, остальные ждут; звук — один на пачку (временно нотный блок, свой — этап 8).
 */
@SideOnly(Side.CLIENT)
@Mod.EventBusSubscriber(modid = MatterRebirth.MOD_ID, value = Side.CLIENT)
public final class CloneAlerts {

    private static final ResourceLocation CORE = new ResourceLocation(MatterRebirth.MOD_ID, "textures/gui/core_alarm.png");
    /** Кадров в ленте ядра (16×16 друг под другом), по кадру на тик. */
    private static final int FRAMES = 64;
    private static final int MAX_SHOWN = 3;
    private static final int MAX_QUEUE = 12;

    // времена, мс (концепт: вспышка 0–0,5 с, выезд 0,5–0,75, таймер, уход 250 мс)
    static final long FLASH_MS = 500;
    private static final long MOVE_MS = 250;
    private static final long PULSE_MS = 900;
    private static final long RING_MS = 450;
    private static final long[] RING_DELAY = {0, 160};
    private static final long FLASH_FX_MS = 700;

    // карточка в пикселях интерфейса: концепт высотой 100 (= строке брони) / 4
    static final int H = 25;
    private static final int R = 6;
    private static final int GAP = 4;
    /** Отступ карточки от того, что она обходит (ореол карточки). */
    private static final int CLEAR = 4;
    private static final float CIRCLE_X = 5.5F;
    private static final float CIRCLE_Y = 3.5F;
    private static final float CIRCLE = 16;
    private static final float CORE_SIZE = 12;
    private static final float TEXT_X = 26.5F;
    private static final float TITLE_Y = 3.5F;
    private static final float DETAIL_Y = 13.5F;
    private static final float PAD_RIGHT = 13.5F;
    private static final float BAR_Y = 22.5F;
    private static final float SLIDE = 10;
    /** Minecraft: тост достижения игры — не уже 160, высота 32, значок 16 в (8, 8), заголовок с (30, 7), описание с (30, 18). */
    private static final int TOAST_W = 160;
    private static final int TOAST_H = 32;
    private static final int TOAST_TEXT_X = 30;
    private static final int TOAST_PAD = 8;
    /** Панель предметов с полосками здоровья и опыта: от центра влево, вправо и высота снизу. */
    private static final int HOTBAR_LEFT = 91 + 29;
    private static final int HOTBAR_RIGHT = 91 + 24;
    private static final int HOTBAR_HUD = 64;

    private static final int TINT = 0x141020;
    private static final int WHITE = 0xF2F2F8;
    private static final int RED = 0xFF5460;
    private static final int VIOLET = 0xC87DFF;
    private static final int GREY = 0xA0A0AF;
    /** Ореол цвета беды вокруг карточки: прозрачность колец изнутри наружу. */
    private static final float[] GLOW = {0.32F, 0.18F, 0.09F, 0.04F};

    private static final List<Alert> SHOWN = new ArrayList<>();
    private static final Deque<Alert> QUEUE = new ArrayDeque<>();
    /** Часы уведомлений, мс: идут, только пока игра не на паузе. */
    private static long clock;
    private static long lastFrame;
    /** Через сколько тиков второй тон звука (0 — не ждём). */
    private static int secondTone;
    /** Низ полос боссов в этом кадре (0 — полос нет). */
    private static int bossBottom;
    /** Место стопки: по X — левый край, середина или правый край (по настройке), по Y — верх или низ; плавно едет. */
    private static float anchorX, anchorY;
    private static boolean anchored;
    private static MRConfig.AlertPosition anchorPos;
    /** Подсказка другого мода поверх HUD (Hwyla): место (x, y, w, h) и когда рисовалась; держится HOLD_TOOLTIP_MS после. */
    private static float[] tooltip;
    private static long tooltipTime;
    /** Подсказка мигает, когда прицел переходит между блоками: столько мс после исчезновения стопка её ещё обходит. */
    private static final long HOLD_TOOLTIP_MS = 300;
    /** Для автотеста: стопка в последнем кадре (x, y, w, h) и сколько кадров рисовалась вспышка места. */
    static float[] stackRect;
    static int fxFrames;
    /** Для автотеста: полосы боссов и значки эффектов, которые стопка обходила в последнем кадре (пиксели HUD) или null. */
    static float[] lastBoss, lastPotions;

    private CloneAlerts() {
    }

    /** Пришла пачка уведомлений (основной поток игры). */
    public static void show(List<CloneAlertMessage.Card> cards) {
        if (Minecraft.getMinecraft().world == null || cards.isEmpty()) {
            return;
        }
        for (CloneAlertMessage.Card card : cards) {
            if (QUEUE.size() >= MAX_QUEUE) {
                QUEUE.pollFirst();
            }
            QUEUE.addLast(new Alert(card));
        }
        fill();
        tone(1.0F);
        secondTone = 3; // мягкий двойной тон: второй выше на кварту
    }

    /** Для автотеста: убрать все карточки. */
    static void clear() {
        SHOWN.clear();
        QUEUE.clear();
        anchored = false;
    }

    /** Для автотеста: карточек на экране, в очереди, задержки и сколько прошло у каждой. */
    static String debugState() {
        StringBuilder b = new StringBuilder("alerts ").append(SHOWN.size()).append('+').append(QUEUE.size());
        for (Alert a : SHOWN) {
            b.append(" [slot ").append(a.slot).append(a.flash ? " flash" : "").append(" delay ").append(a.delay)
                    .append(" t ").append(clock - a.start).append('/').append(a.end).append(']');
        }
        if (stackRect != null) {
            b.append(String.format(" stack %.1f %.1f %.1fx%.1f", stackRect[0], stackRect[1], stackRect[2], stackRect[3]));
        }
        float[] tip = tooltipRect();
        if (tip != null) {
            b.append(String.format(" tooltip %.1f %.1f %.1fx%.1f", tip[0], tip[1], tip[2], tip[3]));
        }
        return b.toString();
    }

    /** Для автотеста: часы уведомлений (стоят на паузе игры). */
    static long clock() {
        return clock;
    }

    /** Для автотеста: место в строке «Нейросвязь» последней вошедшей карточки (−1 — карточек нет). */
    static int lastSlot() {
        return SHOWN.isEmpty() ? -1 : SHOWN.get(SHOWN.size() - 1).slot;
    }

    static int shown() {
        return SHOWN.size();
    }

    static int queued() {
        return QUEUE.size();
    }

    /** Задержка карточки до выезда, мс (последняя вошедшая; −1 — карточек нет). */
    static long lastDelay() {
        return SHOWN.isEmpty() ? -1 : SHOWN.get(SHOWN.size() - 1).delay;
    }

    /** Карточка уже выехала и видна целиком (последняя вошедшая). */
    static boolean lastIn() {
        if (SHOWN.isEmpty()) {
            return false;
        }
        Alert a = SHOWN.get(SHOWN.size() - 1);
        long t = clock - a.start;
        return t >= a.delay + MOVE_MS && t < a.end - MOVE_MS;
    }

    @SubscribeEvent
    public static void onRenderTick(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.START) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        long now = Minecraft.getSystemTime();
        long dt = Math.max(0, Math.min(250, now - lastFrame));
        lastFrame = now;
        if (mc.world == null) {
            clear();
            secondTone = 0;
            return;
        }
        if (mc.isGamePaused()) {
            return;
        }
        clock += dt;
        SHOWN.removeIf(a -> clock - a.start >= a.end);
        fill();
        float ease = 1 - (float) Math.exp(-dt / 50.0);
        for (int i = 0; i < SHOWN.size(); i++) {
            Alert a = SHOWN.get(i);
            float target = i * step();
            a.y += (target - a.y) * ease; // ушла верхняя — остальные плавно подтягиваются
            if (Math.abs(target - a.y) < 0.05F) {
                a.y = target;
            }
        }
        if (SHOWN.isEmpty() && QUEUE.isEmpty()) {
            anchored = false;
        }
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.END && secondTone > 0 && !Minecraft.getMinecraft().isGamePaused()
                && --secondTone == 0) {
            tone(1.335F);
        }
    }

    /** Свободные места стопки — из очереди. Вспышка — только если строка «Нейросвязь» сейчас на экране. */
    private static void fill() {
        while (SHOWN.size() < MAX_SHOWN && !QUEUE.isEmpty()) {
            Alert a = QUEUE.pollFirst();
            a.start = clock;
            a.flash = HelmetHud.stripShown();
            a.delay = a.flash ? FLASH_MS : 0;
            a.seconds = Math.max(2, Math.min(15, MRConfig.CLIENT.alertSeconds)) * 1000L;
            a.end = a.delay + MOVE_MS + a.seconds + MOVE_MS;
            a.y = SHOWN.size() * step();
            SHOWN.add(a);
        }
    }

    private static void tone(float pitch) {
        SoundEvent sound = SoundEvent.REGISTRY.getObject(new ResourceLocation("block.note.chime"));
        if (sound == null) {
            sound = SoundEvents.BLOCK_NOTE_PLING;
        }
        Minecraft.getMinecraft().getSoundHandler().playSound(new PositionedSoundRecord(sound.getSoundName(),
                SoundCategory.PLAYERS, 0.6F, pitch, false, 0, ISound.AttenuationType.NONE, 0, 0, 0));
    }

    /** Подсказка другого мода нарисована в этом кадре (её рисуют после HUD, поэтому обходим место прошлого кадра). */
    public static void foreignTooltip(float x, float y, float w, float h) {
        tooltip = new float[]{x, y, w, h};
        tooltipTime = Minecraft.getSystemTime();
    }

    /** Место подсказки другого мода, если она на экране или пропала меньше HOLD_TOOLTIP_MS назад; иначе null. */
    static float[] tooltipRect() {
        return tooltip != null && Minecraft.getSystemTime() - tooltipTime <= HOLD_TOOLTIP_MS ? tooltip : null;
    }

    @SubscribeEvent
    public static void onOverlayPre(RenderGameOverlayEvent.Pre event) {
        if (event.getType() == RenderGameOverlayEvent.ElementType.ALL) {
            bossBottom = 0;
        }
    }

    /** Полосы боссов идут сверху по одной; запоминаем низ последней (и отменённые другими модами — место занято). */
    @SubscribeEvent(priority = EventPriority.LOWEST, receiveCanceled = true)
    public static void onBossBar(RenderGameOverlayEvent.BossInfo event) {
        bossBottom = Math.max(bossBottom, event.getY() + event.getIncrement());
    }

    // --- вспышка места в строке «Нейросвязь» ---

    /**
     * Вспышка и пульс места slot строки «Нейросвязь» (вызывает HelmetHud.drawStrip после ядра и до счётчика, чтобы счётчик
     * был поверх свечения). a — прозрачность строки.
     */
    /** Строка табло (Minecraft), которую подсвечивает drawRowFx: x, y, ширина, высота. */
    @Nullable
    private static float[] row;

    /** Minecraft: вспышка и пульс места slot — подсветкой строки табло (x, y, w, h). */
    static void drawRowFx(int slot, float x, float y, float w, float h, float a) {
        row = new float[]{x, y, w, h};
        try {
            drawSlotFx(slot, x + w / 2, y + h / 2, a);
        } finally {
            row = null;
        }
    }

    static void drawSlotFx(int slot, float cx, float cy, float a) {
        if (SHOWN.isEmpty() || a <= 0) {
            return;
        }
        boolean any = false;
        float on = 0;
        float pulse = 0;
        for (Alert al : SHOWN) {
            if (al.slot != slot) {
                continue;
            }
            long t = clock - al.start;
            float o = clamp((t - al.delay) / (float) MOVE_MS) * clamp((al.end - t) / 300F);
            if (o > on) {
                on = o;
                pulse = 0.5F - 0.5F * (float) Math.cos(Math.max(0, t - al.delay) * 2 * Math.PI / PULSE_MS);
            }
            any |= al.flash && t <= FLASH_FX_MS || o > 0;
        }
        if (!any) {
            return;
        }
        if (HudStyle.minecraft()) { // как подсветка слота под мышью: строка табло светлеет с пульсом, без свечения
            float level = on * (0.25F + 0.6F * pulse);
            for (Alert al : SHOWN) {
                long t = clock - al.start;
                if (al.slot == slot && al.flash && t <= FLASH_FX_MS) {
                    fxFrames++;
                    level = Math.max(level, Math.max(0, 1 - Math.abs(t - 200) / 400F));
                }
            }
            if (level > 0.02F) {
                GlStateManager.disableTexture2D();
                int c = HudDraw.argb(0xFFFFFF, Math.max(0.11F, 0.35F * level) * a);
                float[] r = row != null ? row : new float[]{Math.round(cx) - 6, Math.round(cy) - 6, 12, 12};
                HudDraw.fillRounded(r[0], r[1], r[2], r[3], 0, c, c);
            }
            return;
        }
        int col = slot == NeuroPanel.SLOT_NO_LINK ? GREY : RED;
        GlStateManager.disableTexture2D();
        // светлое сложение, как «lighter» концепта
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE,
                GlStateManager.SourceFactor.ZERO, GlStateManager.DestFactor.ONE);
        if (on > 0) { // пульс яркостью, размер не меняется
            float g = on * (0.25F + 0.6F * pulse) * a;
            HudDraw.radial(cx, cy, 2, 9.5F, HudDraw.argb(col, g), HudDraw.argb(col, 0));
            float ra = on * (0.35F + 0.6F * pulse) * a;
            HudDraw.arc(cx, cy, 5.75F, 2, 0, 1, HudDraw.argb(col, 0.25F * ra));
            HudDraw.arc(cx, cy, 5.75F, 0.75F, 0, 1, HudDraw.argb(HudDraw.lerp(col, 0xFFFFFF, 0.25F), ra));
        }
        for (Alert al : SHOWN) {
            long t = clock - al.start;
            if (al.slot != slot || !al.flash || t > FLASH_FX_MS) {
                continue;
            }
            fxFrames++;
            float gp = Math.max(0, 1 - Math.abs(t - 200) / 400F); // вспышка ядра
            HudDraw.radial(cx, cy, 1, 10, HudDraw.argb(HudDraw.lerp(col, 0xFFFFFF, 0.3F), 0.8F * gp * a), HudDraw.argb(col, 0));
            for (long d : RING_DELAY) { // два кольца пульса
                float p = (t - d) / (float) RING_MS;
                if (p < 0 || p > 1) {
                    continue;
                }
                float r = 5.5F + 7.5F * p;
                float w = 1.5F - 0.75F * p;
                float ra = (float) Math.pow(1 - p, 1.5) * a;
                HudDraw.arc(cx, cy, r, w + 2, 0, 1, HudDraw.argb(col, 0.25F * ra));
                HudDraw.arc(cx, cy, r, w, 0, 1, HudDraw.argb(col, ra));
            }
        }
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA, GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
    }

    private static float clamp(float v) {
        return Math.max(0, Math.min(1, v));
    }

    private static float ease(float p) {
        return 1 - (float) Math.pow(1 - clamp(p), 3);
    }

    // --- карточки ---

    @SubscribeEvent
    public static void onOverlayPost(RenderGameOverlayEvent.Post event) {
        if (event.getType() != RenderGameOverlayEvent.ElementType.ALL) {
            return;
        }
        HudPerf.begin(HudPerf.ALERTS);
        try {
            drawCards(event);
        } finally {
            HudPerf.end(HudPerf.ALERTS);
        }
    }

    private static void drawCards(RenderGameOverlayEvent.Post event) {
        if (SHOWN.isEmpty()) {
            stackRect = null;
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        FontRenderer fr = mc.fontRenderer;
        ScaledResolution res = event.getResolution();
        HudScale.begin(mc); // свой масштаб HUD (шаг 5): дальше всё в пикселях HUD
        try {
            drawCards(mc, fr, res);
        } finally {
            HudScale.end();
        }
    }

    private static void drawCards(Minecraft mc, FontRenderer fr, ScaledResolution res) {
        int sw = HudScale.width(mc);
        int sh = HudScale.height(mc);
        MRConfig.AlertPosition pos = MRConfig.CLIENT.alertPosition != null ? MRConfig.CLIENT.alertPosition
                : MRConfig.AlertPosition.TOP_CENTER;
        boolean bottom = pos == MRConfig.AlertPosition.BOTTOM_RIGHT;
        float stackW = 0;
        float stackH = 0;
        for (Alert a : SHOWN) {
            stackW = Math.max(stackW, width(mc, fr, a));
            stackH = Math.max(stackH, a.y + h());
        }
        layout(mc, pos, sw, sh, res, stackW, stackH);
        float left = left(pos, anchorX, stackW);
        stackRect = new float[]{left, bottom ? anchorY - stackH : anchorY, stackW, stackH};

        boolean cull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        GlStateManager.disableCull();
        GlStateManager.disableAlpha(); // иначе слабые блики и тени отсекаются
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(GlStateManager.SourceFactor.SRC_ALPHA,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA, GlStateManager.SourceFactor.ONE,
                GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.shadeModel(GL11.GL_SMOOTH);
        for (Alert a : SHOWN) {
            long t = clock - a.start;
            if (t < a.delay) {
                continue; // место ещё вспыхивает
            }
            float pin = ease((t - a.delay) / (float) MOVE_MS);
            float pout = t > a.end - MOVE_MS ? ease((t - (a.end - MOVE_MS)) / (float) MOVE_MS) : 0;
            float alpha = pin * (1 - pout);
            if (alpha <= 0) {
                continue;
            }
            // сверху выезжает сверху и уходит вверх; снизу — наоборот, первая карточка всегда у края
            float slide = -SLIDE * (1 - pin) - SLIDE * pout;
            float y = bottom ? anchorY - h() - a.y - slide : anchorY + a.y + slide;
            float w = width(mc, fr, a);
            float x = pos == MRConfig.AlertPosition.TOP_CENTER ? Math.round(anchorX - w / 2)
                    : pos == MRConfig.AlertPosition.TOP_LEFT ? left : left + stackW - w;
            if (HudStyle.minecraft()) { // тост игры не гаснет, а выезжает целиком из-за края и уезжает обратно
                float out = 1 - pin + pout;
                y = bottom ? anchorY - h() - a.y : anchorY + a.y;
                if (pos == MRConfig.AlertPosition.TOP_CENTER) {
                    y -= (y + h() + 2) * out;
                } else if (pos == MRConfig.AlertPosition.TOP_LEFT) {
                    x -= (x + w + 2) * out;
                } else {
                    x += (sw - x + 2) * out;
                }
                x = Math.round(x);
                y = Math.round(y);
                alpha = 1;
            }
            long run = t - a.delay - MOVE_MS;
            float spent = run <= 0 ? 0 : Math.min(1, run / (float) a.seconds);
            draw(mc, fr, a, x, y, w, alpha, spent);
        }
        GlStateManager.shadeModel(GL11.GL_FLAT);
        GlStateManager.enableTexture2D();
        GlStateManager.enableAlpha();
        GlStateManager.disableBlend();
        GlStateManager.color(1, 1, 1, 1);
        if (cull) {
            GlStateManager.enableCull();
        }
    }

    /** Высота карточки и шаг стопки: у Minecraft тосты стоят вплотную, как у игры. */
    static int h() {
        return HudStyle.minecraft() ? TOAST_H : H;
    }

    private static float step() {
        return HudStyle.minecraft() ? TOAST_H : H + GAP;
    }

    private static float width(Minecraft mc, FontRenderer fr, Alert a) {
        if (HudStyle.minecraft()) {
            float tw = Math.max(HelmetHud.width(fr, a.title, 1), HelmetHud.width(fr, a.detail, 1));
            return Math.max(TOAST_W, (float) Math.ceil(TOAST_TEXT_X + tw + TOAST_PAD));
        }
        float s = HelmetHud.smallScale(mc);
        return (float) Math.ceil(TEXT_X + Math.max(fr.getStringWidth(a.title), fr.getStringWidth(a.detail) * s) + PAD_RIGHT);
    }

    /** Левый край стопки шириной w по месту X (левый край, середина или правый край). */
    private static float left(MRConfig.AlertPosition pos, float ax, float w) {
        switch (pos) {
            case TOP_LEFT:
                return ax;
            case TOP_CENTER:
                return ax - w / 2;
            default:
                return ax - w;
        }
    }

    /**
     * Место стопки: от края по настройке; колонку HUD — обойти сбоку; полосы боссов, значки эффектов и отдельную строку
     * «Нейросвязь» вверху — опуститься под них; панель предметов и строку внизу — подняться над ними. Плавно едет к месту.
     */
    private static void layout(Minecraft mc, MRConfig.AlertPosition pos, int sw, int sh, ScaledResolution res, float w, float h) {
        int gsw = res.getScaledWidth(); // помехи игры и других модов — в единицах игры, переводим в пиксели HUD
        int gsh = res.getScaledHeight();
        boolean bottom = pos == MRConfig.AlertPosition.BOTTOM_RIGHT;
        float m = HelmetHud.MARGIN;
        float ax = pos == MRConfig.AlertPosition.TOP_LEFT ? m : pos == MRConfig.AlertPosition.TOP_CENTER ? sw / 2F : sw - m;
        float x = left(pos, ax, w);
        float top = bottom ? sh - m - h : m;
        float[] col = HelmetHud.columnRect;
        float[] ic2 = HudScale.fromGame(mc, Ic2HudBounds.rect());
        if (ic2 != null) { // раздельный режим: HUD IC2 в углу (и строка «Нейросвязь» под ним) — такая же колонка
            col = union(col, ic2);
            if (MRConfig.CLIENT.panelPosition == MRConfig.PanelPosition.UNDER_IC2) {
                col = union(col, HelmetHud.stripRect);
            }
        }
        if (col != null && hits(x, top, w, h, col)) {
            boolean colLeft = col[0] + col[2] / 2 < sw / 2F;
            float edge = ax - x; // где край-якорь относительно левого края стопки
            x = colLeft ? col[0] + col[2] + CLEAR : col[0] - CLEAR - w;
            ax = x + edge;
            if (!bottom) {
                top = Math.max(m, col[1]); // рядом с колонкой — верх на одной линии с ней (и со сдвигом HUD вниз)
            }
        }
        List<float[]> obstacles = new ArrayList<>();
        lastBoss = null;
        lastPotions = null;
        if (bottom) {
            obstacles.add(HudScale.fromGame(mc, new float[]{gsw / 2F - HOTBAR_LEFT, gsh - HOTBAR_HUD, HOTBAR_LEFT + HOTBAR_RIGHT, HOTBAR_HUD}));
        } else {
            if (bossBottom > 0) { // полосы боссов шириной 182 по центру
                lastBoss = HudScale.fromGame(mc, new float[]{gsw / 2F - 91, 0, 182, bossBottom});
                obstacles.add(lastBoss);
            }
            float[] potions = HudScale.fromGame(mc, potionRect(mc, gsw));
            if (potions != null) {
                obstacles.add(potions);
            }
            lastPotions = potions;
        }
        if (HelmetHud.stripRect != null) {
            obstacles.add(HelmetHud.stripRect);
        }
        float[] tip = HudScale.fromGame(mc, tooltipRect());
        if (tip != null) {
            obstacles.add(tip);
        }
        for (int pass = 0; pass <= obstacles.size(); pass++) { // сдвиг под одну помеху может навести на другую
            for (float[] o : obstacles) {
                if (hits(x, top, w, h, o)) {
                    top = bottom ? o[1] - CLEAR - h : o[1] + o[3] + CLEAR;
                }
            }
        }
        float ay = bottom ? top + h : top;
        if (!anchored || anchorPos != pos) {
            anchorX = ax;
            anchorY = ay;
            anchored = true;
            anchorPos = pos;
        } else {
            float e = 1 - (float) Math.exp(-Math.min(100, Math.max(1, Minecraft.getSystemTime() - lastLayout)) / 70.0);
            anchorX += (ax - anchorX) * e;
            anchorY += (ay - anchorY) * e;
            if (Math.abs(ax - anchorX) < 0.05F) {
                anchorX = ax;
            }
            if (Math.abs(ay - anchorY) < 0.05F) {
                anchorY = ay;
            }
        }
        lastLayout = Minecraft.getSystemTime();
    }

    private static long lastLayout;

    /** Общий прямоугольник двух (x, y, w, h); null — нет прямоугольника. */
    private static float[] union(float[] a, float[] b) {
        if (a == null || b == null) {
            return a == null ? b : a;
        }
        float x = Math.min(a[0], b[0]);
        float y = Math.min(a[1], b[1]);
        return new float[]{x, y, Math.max(a[0] + a[2], b[0] + b[2]) - x, Math.max(a[1] + a[3], b[1] + b[3]) - y};
    }

    /** Пересекается ли стопка (с отступом ореола) с прямоугольником o (x, y, w, h). */
    private static boolean hits(float x, float y, float w, float h, float[] o) {
        return x - CLEAR < o[0] + o[2] && x + w + CLEAR > o[0] && y - CLEAR < o[1] + o[3] && y + h + CLEAR > o[1];
    }

    /** Значки эффектов в правом верхнем углу, как их рисует игра (полезные — первый ряд, остальные — второй). */
    private static float[] potionRect(Minecraft mc, int sw) {
        if (mc.player == null) {
            return null;
        }
        int good = 0;
        int bad = 0;
        for (PotionEffect effect : mc.player.getActivePotionEffects()) {
            Potion potion = effect.getPotion();
            if (potion.shouldRenderHUD(effect) && potion.hasStatusIcon() && effect.doesShowParticles()) {
                if (potion.isBeneficial()) {
                    good++;
                } else {
                    bad++;
                }
            }
        }
        if (good + bad == 0) {
            return null;
        }
        int n = Math.max(good, bad);
        int bottom = bad > 0 ? 1 + 26 + 24 : 1 + 24;
        return new float[]{sw - 25 * n - 1, 0, 25 * n + 1, bottom};
    }

    /**
     * Minecraft: тост достижения игры (концепт v4, Антон 05.12: все уведомления — как «Клон выращен»): плашка тоста, ядро
     * 16 в (8, 8), заголовок цветом события с (30, 7), описание белым с (30, 18), оба без тени и обычным шрифтом, как у
     * игры; погибший — ядро тёмно-красное.
     */
    private static void drawToast(Minecraft mc, FontRenderer fr, Alert a, float fx, float fy, float w, float alpha) {
        int x = Math.round(fx), y = Math.round(fy);
        HudStyle.plate(x, y, w, TOAST_H, 2, alpha, HudStyle.PLATE_FRAME);
        drawCore(mc, x + 8, y + 8, 16, alpha, a.slot == NeuroPanel.SLOT_DEAD);
        HelmetHud.smallText(mc, fr, a.title, x + TOAST_TEXT_X, y + 7, a.mcColor, 1, alpha, false);
        HelmetHud.smallText(mc, fr, a.detail, x + TOAST_TEXT_X, y + 18, 0xFFFFFF, 1, alpha, false);
    }

    /** Glass: ореол цвета беды, мягкая тень, тёмное тонированное стекло, блик сверху плавно гаснет, светлый край. */
    private static void drawGlass(float x, float y, float w, int color, float alpha) {
        for (int i = 0; i < GLOW.length; i++) {
            int d = i + 1;
            HudDraw.ring(x - d, y - d, w + 2 * d, H + 2 * d, R + d, 1, HudDraw.argb(color, GLOW[i] * alpha));
        }
        for (int d = 1; d <= 3; d++) {
            HudDraw.fillRounded(x - d + 1, y + 1 + d, w + 2 * d - 2, H, R + d, HudDraw.argb(0, 0.07F * alpha),
                    HudDraw.argb(0, 0.07F * alpha));
        }
        HudDraw.fillRounded(x, y, w, H, R, HudDraw.argb(TINT, 0.82F * alpha), HudDraw.argb(TINT, 0.82F * alpha));
        HudDraw.fillRounded(x, y, w, H, R, HudDraw.argb(0xFFFFFF, 0.07F * alpha), HudDraw.argb(0xFFFFFF, 0));
        HudDraw.ring(x, y, w, H, R, 0.5F, HudDraw.argb(0xFFFFFF, 0.31F * alpha));
    }

    private static void draw(Minecraft mc, FontRenderer fr, Alert a, float x, float y, float w, float alpha, float spent) {
        GlStateManager.disableTexture2D();
        if (HudStyle.minecraft()) {
            drawToast(mc, fr, a, x, y, w, alpha);
            return;
        }
        drawGlass(x, y, w, a.color, alpha);
        // круг цвета беды под ядром
        float r = CIRCLE / 2;
        HudDraw.fillRounded(x + CIRCLE_X, y + CIRCLE_Y, CIRCLE, CIRCLE, r, HudDraw.argb(a.color, 0.22F * alpha), HudDraw.argb(a.color, 0.22F * alpha));
        HudDraw.ring(x + CIRCLE_X, y + CIRCLE_Y, CIRCLE, CIRCLE, r, 0.75F, HudDraw.argb(a.color, 0.78F * alpha));
        // полоса-таймер: сколько осталось
        float barW = w - 12;
        HudDraw.fillRounded(x + 6, y + BAR_Y, barW, 1.25F, 0.6F, HudDraw.argb(0xFFFFFF, 0.14F * alpha), HudDraw.argb(0xFFFFFF, 0.14F * alpha));
        if (spent < 1) {
            HudDraw.fillRounded(x + 6, y + BAR_Y, barW * (1 - spent), 1.25F, 0.6F, HudDraw.argb(a.color, 0.92F * alpha), HudDraw.argb(a.color, 0.92F * alpha));
        }
        float c = (CIRCLE - CORE_SIZE) / 2;
        drawCore(mc, x + CIRCLE_X + c, y + CIRCLE_Y + c, alpha);
        HelmetHud.smallText(mc, fr, a.title, x + TEXT_X, y + TITLE_Y, WHITE, 1, alpha, true);
        HelmetHud.smallText(mc, fr, a.detail, x + TEXT_X, y + DETAIL_Y, a.color, HelmetHud.smallScale(mc), alpha, false);
    }

    /** Ядро в тревожном переливе: кадр по часам клиента, по кадру на тик, как у текстур игры. */
    private static void drawCore(Minecraft mc, float x, float y, float alpha) {
        drawCore(mc, x, y, CORE_SIZE, alpha, false);
    }

    /** Ядро размера size; dead — тёмно-красное, как ядро погибшего в строке «Нейросвязь». */
    private static void drawCore(Minecraft mc, float x, float y, float size, float alpha, boolean dead) {
        // один кадр по часам клиента, как ядра HUD (наложение двух кадров давало мерцание полупрозрачного ядра)
        int frame = (int) NeuroPanel.coreTime() % FRAMES;
        GlStateManager.enableTexture2D();
        mc.getTextureManager().bindTexture(CORE);
        if (dead) {
            GlStateManager.color(0.62F, 0.2F, 0.27F, alpha);
        } else {
            GlStateManager.color(1, 1, 1, alpha);
        }
        quad(x, y, size, frame);
        GlStateManager.color(1, 1, 1, 1);
        GlStateManager.disableTexture2D();
    }

    private static void quad(float x, float y, float s, int frame) {
        float v0 = (float) frame / FRAMES;
        float v1 = (float) (frame + 1) / FRAMES;
        Tessellator t = Tessellator.getInstance();
        BufferBuilder b = t.getBuffer();
        b.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);
        b.pos(x, y + s, 0).tex(0, v1).endVertex();
        b.pos(x + s, y + s, 0).tex(1, v1).endVertex();
        b.pos(x + s, y, 0).tex(1, v0).endVertex();
        b.pos(x, y, 0).tex(0, v0).endVertex();
        t.draw();
    }

    /** Одна карточка: тексты собираются сразу, на языке игры. */
    private static final class Alert {
        final String title;
        final String detail;
        final int color;
        /** Minecraft: цвет заголовка тоста — цвет чата события. */
        final int mcColor;
        /** Место группы в строке «Нейросвязь» — по виду беды из пакета. */
        final int slot;
        long start;
        boolean flash;
        long delay;
        long seconds;
        /** Сколько живёт от входа в стопку, мс. */
        long end;
        float y;

        Alert(CloneAlertMessage.Card card) {
            String kind;
            switch (card.kind) {
                case CloneWatch.HEALTH:
                    kind = "health";
                    color = RED;
                    mcColor = HudStyle.CHAT_RED;
                    slot = NeuroPanel.SLOT_TROUBLE;
                    break;
                case CloneWatch.ROLLBACK:
                    kind = "rollback";
                    color = VIOLET;
                    mcColor = 0xFF55FF;
                    slot = NeuroPanel.SLOT_TROUBLE;
                    break;
                case CloneWatch.DEAD:
                    kind = "dead";
                    color = RED;
                    mcColor = HudStyle.DEAD_RED;
                    slot = NeuroPanel.SLOT_DEAD;
                    break;
                default:
                    kind = "link";
                    color = GREY;
                    mcColor = HudStyle.CHAT_GREY;
                    slot = NeuroPanel.SLOT_NO_LINK;
                    break;
            }
            String key = "matterrebirth.alert." + kind + "." + (card.count <= 1 ? "one" : plural(card.count));
            title = I18n.format(key, card.count);
            StringBuilder d = new StringBuilder();
            if (card.kind == CloneWatch.HEALTH) {
                String reason = card.reason == CloneWatch.NO_UU ? "uu" : card.reason == CloneWatch.NO_EU ? "eu" : "uu_eu";
                d.append(I18n.format("matterrebirth.alert.reason." + reason)).append(" · ");
            } else if (card.kind == CloneWatch.LINK_LOST) {
                d.append(I18n.format("matterrebirth.alert.reason.power")).append(" · ");
            }
            String dimKey = "matterrebirth.dim." + card.dim;
            d.append(I18n.hasKey(dimKey) ? I18n.format(dimKey) : card.dim)
                    .append("  ").append(card.x).append(' ').append(card.y).append(' ').append(card.z);
            if (card.count > 1) {
                d.append(" · ").append(I18n.format("matterrebirth.alert.more", card.count - 1));
            }
            detail = d.toString();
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
    }
}
