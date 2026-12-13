package dlx.matterrebirth.client.sound;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.init.MRContent;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.SoundHandler;
import net.minecraft.client.audio.SoundManager;
import net.minecraft.entity.Entity;
import net.minecraft.util.SoundCategory;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.relauncher.ReflectionHelper;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.BufferUtils;
import org.lwjgl.openal.AL10;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Звуки машины (утверждены Антоном 06.12 в микшере sounds/v7-ic2, план prerelease/sounds/plan.md).
 * <p>
 * У каждой звучащей машины свой источник OpenAL в контексте звуковой системы игры, и мод сам кормит его отсчётами
 * (по 2048, около 0,28 с вперёд). Так всё звучит, как в микшере: гул и треск начинаются с любого места петли (у
 * каждой машины своё, повторы соседних машин не совпадают), раскрутка и остановка гула меняют высоту плавно, на
 * каждом отсчёте, без ступенек, и без шва переходят в рабочий гул той же громкости.
 * <ul>
 * <li>гул — пока машина тратит энергию на работу (бит облика 20, TileReplicator.machineHums);
 * появился — раскрутка 1,8 с с эхом цеха, лазеры вступают через 0,2 с после неё; пропал без питания — гул глохнет
 * на октаву с эхом цеха; пропал по другой причине — гаснет за 0,3 с;</li>
 * <li>треск лазеров — пока горят лучи роста (свет GROW);</li>
 * <li>откат — при свете отката (откат роста и распад погибшего клона), волны по 3 с в такт переливу: тише всего на
 * красном пике, где звучит и тревога;</li>
 * <li>тревога — обычный звук игры у машины (MRContent.replicatorAlarm), когда её шлёт машина.</li>
 * </ul>
 * Громкость — категория «Блоки» (и общая громкость игры) × настройка мода machineSoundVolume; слышно на 16 блоков,
 * как звуки блоков игры (линейно). Одновременно звучат не больше MAX_VOICES ближайших машин, и вместе они не громче,
 * чем две: каждая на 1/√n. На паузе игры — пауза. Перезагрузка звука игры (F3+T, пакет ресурсов) уничтожает
 * источники — мод создаёт новые.
 */
@SideOnly(Side.CLIENT)
@Mod.EventBusSubscriber(modid = MatterRebirth.MOD_ID, value = Side.CLIENT)
public final class MachineSounds {

    static final int SR = SoundDsp.SR;
    private static final int BUF = 2048;
    private static final int QUEUE = 6;
    static final int MAX_VOICES = 4;
    static final double RANGE = 16;
    private static final double KEEP = RANGE + 4;
    private static final int LOST_TICKS = 3;


    private static final Map<BlockPos, Voice> VOICES = new HashMap<>();
    /** Машины без голоса, замеченные молчащими (такт клиента): если такая загудит — это пуск, с раскруткой. */
    private static final Map<BlockPos, Integer> QUIET = new HashMap<>();
    private static final ByteBuffer PCM = BufferUtils.createByteBuffer(BUF * 2).order(ByteOrder.nativeOrder());
    private static final float[] MIX = new float[BUF];

    private static int clientTicks;
    private static Object system;
    private static boolean broken, paused;
    private static Field managerField, systemField, loadedField;
    private static int alarms;

    private MachineSounds() {
    }

    // ------------------------------------------------------------------ от машины

    /** Каждый тик машины на клиенте: что сейчас должно звучать. */
    public static void tick(TileReplicator te) {
        if (broken) {
            return;
        }
        BlockPos pos = te.getPos();
        Voice v = VOICES.get(pos);
        boolean hum = te.getLookHum();
        BlockReplicator.Light light = te.getLookLight();
        boolean lasers = light == BlockReplicator.Light.GROW;
        boolean roll = light == BlockReplicator.Light.ROLLBACK;
        // без питания: откат роста или запас пуст; распад погибшего клона — не обесточивание
        boolean powerLost = !te.getLookEu() || roll && !te.isDecaying();
        if (v == null) {
            if (!te.isLookKnown()) {
                return;
            }
            if (!hum) {
                QUIET.put(pos, clientTicks);
            }
            if (!(hum || roll) || MachineSoundAssets.get() == null || volume() <= 0 || !roomFor(pos)) {
                return;
            }
            Integer quiet = QUIET.remove(pos);
            // гудела ещё до того, как мы её услышали (вход в мир, подошёл ближе) — гул сразу рабочий; при нас
            // загудела — пуск с раскруткой
            v = new Voice(pos, !(quiet != null && clientTicks - quiet <= LOST_TICKS));
            VOICES.put(pos, v);
        }
        v.seen = clientTicks;
        v.want(hum, lasers, roll, powerLost, te.getWorld().getTotalWorldTime());
    }

    /** Тревога у машины: один цикл 3 с (три импульса и эхо). */
    public static void alarm(TileReplicator te) {
        float vol = volume();
        if (vol <= 0 || MRContent.replicatorAlarm == null) {
            return;
        }
        BlockPos p = te.getPos();
        te.getWorld().playSound(p.getX() + 0.5, p.getY() + 1, p.getZ() + 0.5, MRContent.replicatorAlarm, SoundCategory.BLOCKS, vol, 1, false);
        alarms++;
        debug(p, "alarm");
    }

    private static float volume() {
        return Math.max(0, Math.min(100, MRConfig.SOUND.machineSoundVolume)) / 100F;
    }

    /** Новая машина звучит, если звучащих меньше MAX_VOICES или она ближе самой дальней из них. */
    private static boolean roomFor(BlockPos pos) {
        double d = dist(pos);
        if (d > RANGE) {
            return false;
        }
        int live = 0;
        double far = 0;
        for (Voice v : VOICES.values()) {
            if (!v.dying) {
                live++;
                far = Math.max(far, dist(v.pos));
            }
        }
        return live < MAX_VOICES || d < far;
    }

    private static double dist(BlockPos p) {
        Entity e = Minecraft.getMinecraft().getRenderViewEntity();
        if (e == null) {
            return Double.MAX_VALUE;
        }
        return e.getPositionEyes(1).distanceTo(new Vec3d(p.getX() + 0.5, p.getY() + 1, p.getZ() + 0.5));
    }

    // ------------------------------------------------------------------ события игры

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.END) {
            clientTicks++;
            if (clientTicks % 200 == 0) {
                QUIET.values().removeIf(t -> clientTicks - t > LOST_TICKS);
            }
            frame(1);
        }
    }

    @SubscribeEvent
    public static void onRenderTick(TickEvent.RenderTickEvent event) {
        if (event.phase == TickEvent.Phase.START) {
            frame(event.renderTickTime);
        }
    }

    @SubscribeEvent
    public static void onWorldUnload(WorldEvent.Unload event) {
        if (event.getWorld().isRemote) {
            releaseAll();
        }
    }

    /** Кадр: проверить звуковую систему, громкость, место, накормить источники. */
    private static void frame(float partial) {
        if (broken || VOICES.isEmpty()) {
            return;
        }
        try {
            Minecraft mc = Minecraft.getMinecraft();
            if (!soundSystemReady(mc)) {
                return;
            }
            boolean pause = mc.isGamePaused();
            if (pause != paused) {
                paused = pause;
                for (Voice v : VOICES.values()) {
                    v.pause(pause);
                }
            }
            if (pause) {
                return;
            }
            Entity e = mc.getRenderViewEntity();
            Vec3d eye = e == null ? null : e.getPositionEyes(partial);
            float cat = mc.gameSettings.getSoundLevel(SoundCategory.BLOCKS) * volume();
            // дальние и пропавшие (машину сломали, чанк выгружен) — гаснут; лишние сверх MAX_VOICES — тоже
            List<Voice> live = new ArrayList<>();
            for (Voice v : VOICES.values()) {
                v.distance = eye == null ? Double.MAX_VALUE : eye.distanceTo(new Vec3d(v.x, v.y, v.z));
                if (!v.dying && (clientTicks - v.seen > LOST_TICKS || v.distance > KEEP || cat <= 0)) {
                    v.fadeAway();
                }
                if (!v.dying) {
                    live.add(v);
                }
            }
            live.sort((p, q) -> Double.compare(p.distance, q.distance));
            for (int i = MAX_VOICES; i < live.size(); i++) {
                live.get(i).fadeAway();
            }
            int audible = 0;
            for (Voice v : VOICES.values()) {
                if (v.distance < RANGE && !v.silent()) {
                    audible++;
                }
            }
            float norm = audible > 1 ? (float) (1 / Math.sqrt(audible)) : 1;
            Iterator<Voice> it = VOICES.values().iterator();
            while (it.hasNext()) {
                Voice v = it.next();
                float att = (float) Math.max(0, 1 - v.distance / RANGE);
                if (!v.feed(att * cat * norm)) {
                    v.release();
                    it.remove();
                }
            }
        } catch (Throwable t) {
            broken = true;
            MatterRebirth.LOG.error("[MR-sound] machine sounds stopped after an error; they stay off until restart", t);
            for (Voice v : VOICES.values()) {
                v.src = 0; // не трогать OpenAL после сбоя
            }
            VOICES.clear();
        }
    }

    /**
     * Звуковая система игры загружена, и источники принадлежат ей. После перезагрузки звука (новая система) старые
     * источники уничтожены вместе с контекстом OpenAL — их номера забываются, машины получат новые.
     */
    private static boolean soundSystemReady(Minecraft mc) throws Exception {
        if (managerField == null) {
            managerField = ReflectionHelper.findField(SoundHandler.class, "sndManager", "field_147694_f");
            systemField = ReflectionHelper.findField(SoundManager.class, "sndSystem", "field_148620_e");
            loadedField = ReflectionHelper.findField(SoundManager.class, "loaded", "field_148617_f");
        }
        SoundManager mgr = (SoundManager) managerField.get(mc.getSoundHandler());
        boolean loaded = mgr != null && loadedField.getBoolean(mgr);
        Object sys = loaded ? systemField.get(mgr) : null;
        if (sys != null && !openAlLive(sys)) {
            sys = null; // игра без звука: к OpenAL не обращаться вовсе
        }
        if (sys != system) {
            if (system != null) {
                MatterRebirth.LOG.info("[MR-sound] game sound system reloaded: machine sound sources made anew");
            }
            system = sys;
            for (Voice v : VOICES.values()) {
                v.src = 0;
            }
        }
        return sys != null;
    }

    /** То же вне кадра (тик машины, тест): можно ли сейчас обращаться к OpenAL. */
    private static boolean ready() {
        try {
            return !broken && soundSystemReady(Minecraft.getMinecraft());
        } catch (Throwable t) {
            return false;
        }
    }

    private static Object liveFor;
    private static boolean live;

    /**
     * У звуковой системы игры есть настоящий OpenAL. Без звукового устройства игра стартует в «тихом режиме»: система
     * «загружена», а контекста OpenAL нет. Любой вызов AL10 без контекста в LWJGL 3 (Cleanroom) навсегда ломает
     * инициализацию его класса, и следующая перезагрузка звука (F3+T, устройство появилось) роняет игру — вылет 14.12.
     * Поэтому до первого вызова AL10: библиотека звуковой системы — OpenAL, и контекст создан. Ответ запоминается на
     * звуковую систему: с новой (перезагрузка звука) проверяется заново — появилось устройство, звук машин вернётся.
     */
    private static boolean openAlLive(Object sys) {
        if (sys == liveFor) {
            return live;
        }
        liveFor = sys;
        live = false;
        String why;
        try {
            // библиотека звуковой системы — в её поле soundLibrary (SoundSystem.currentLibrary() всегда отдаёт null):
            // в тихом режиме там базовая paulscode.sound.Library, со звуком — LibraryLWJGLOpenAL
            String name = "unknown";
            try {
                Field f = Class.forName("paulscode.sound.SoundSystem").getDeclaredField("soundLibrary");
                f.setAccessible(true);
                Object lib = f.get(sys);
                name = lib == null ? "none" : lib.getClass().getName();
            } catch (Throwable t) {
                // поля нет или оно закрыто: решает проверка контекста ниже
            }
            if ("none".equals(name) || "paulscode.sound.Library".equals(name)) {
                why = "the game runs without a sound device (sound library " + name + ")";
            } else {
                Class<?> al = Class.forName("org.lwjgl.openal.AL");
                Boolean created = null;
                try {
                    created = (Boolean) al.getMethod("isCreated").invoke(null);
                } catch (NoSuchMethodException e) {
                    try {
                        created = al.getMethod("getCapabilities").invoke(null) != null;
                    } catch (NoSuchMethodException e2) {
                        // ни того ни другого: остаётся имя библиотеки
                    } catch (java.lang.reflect.InvocationTargetException e2) {
                        created = false; // «No ALCapabilities instance» — контекста нет
                    }
                }
                // ни одной проверки контекста нет — верить только явному имени библиотеки OpenAL
                live = created != null ? created : name.contains("OpenAL");
                why = live ? null : created != null ? "OpenAL has no context (sound library " + name + ")" : "cannot tell whether OpenAL is there (sound library " + name + ")";
                if (live) {
                    MatterRebirth.LOG.info("[MR-sound] OpenAL is there (sound library {}, context {}): machine sounds are on", name, created);
                }
            }
        } catch (Throwable t) {
            why = "cannot tell whether OpenAL is there: " + t;
        }
        if (!live) {
            MatterRebirth.LOG.info("[MR-sound] machine sounds are silent: {}; they come back when the game reloads its sound", why);
        }
        return live;
    }

    private static void releaseAll() {
        Minecraft mc = Minecraft.getMinecraft();
        boolean ok;
        try {
            ok = !broken && soundSystemReady(mc);
        } catch (Throwable t) {
            ok = false;
        }
        for (Voice v : VOICES.values()) {
            if (ok) {
                v.release();
            } else {
                v.src = 0;
            }
        }
        VOICES.clear();
        QUIET.clear();
    }

    private static void debug(BlockPos p, String what) {
        if (MRConfig.DEBUG.debugLog) {
            MatterRebirth.LOG.info("[MR-sound {} {} {}] {}", p.getX(), p.getY(), p.getZ(), what);
        }
    }

    // ------------------------------------------------------------------ для автотеста

    /** Что звучит у машины: «none» или «hum ON lasers roll tails 1». */
    public static String debugState(BlockPos p) {
        Voice v = VOICES.get(p);
        return v == null ? "none" : v.describe();
    }

    public static int debugAlarms() {
        return alarms;
    }

    /** Источник машины играет (OpenAL). */
    public static boolean debugPlaying(BlockPos p) {
        Voice v = VOICES.get(p);
        return v != null && ready() && v.src != 0 && AL10.alGetSourcei(v.src, AL10.AL_SOURCE_STATE) == AL10.AL_PLAYING;
    }

    // ------------------------------------------------------------------ голос одной машины

    /** Голос машины: её поток отсчётов (MachineVoice) и источник OpenAL, которому он отдаётся. */
    private static final class Voice {
        final BlockPos pos;
        final double x, y, z;
        final MachineVoice mix;
        int src;
        final ArrayDeque<Integer> free = new ArrayDeque<>();
        final List<Integer> all = new ArrayList<>();
        int seen;
        double distance;
        boolean dying;

        Voice(BlockPos pos, boolean alreadyRunning) {
            this.pos = pos;
            x = pos.getX() + 0.5;
            y = pos.getY() + 1;
            z = pos.getZ() + 0.5;
            mix = new MachineVoice(MachineSoundAssets.get(), pos.toLong(), alreadyRunning, what -> debug(pos, what));
        }

        void want(boolean hum, boolean lasers, boolean roll, boolean powerLost, long worldTime) {
            // ready() первым: после перезагрузки звука он обнуляет устаревший номер источника
            long queued = !ready() || src == 0 ? 0
                    : (long) (AL10.alGetSourcei(src, AL10.AL_BUFFERS_QUEUED) - AL10.alGetSourcei(src, AL10.AL_BUFFERS_PROCESSED)) * BUF;
            mix.want(hum, lasers, roll, powerLost, worldTime, queued);
        }

        void fadeAway() {
            dying = true;
            mix.fadeAway();
        }

        boolean silent() {
            return mix.silent();
        }

        String describe() {
            return mix.describe() + (src != 0 ? " source" : " no source");
        }

        /** Накормить источник; false — голос отзвучал и больше не нужен. */
        boolean feed(float gain) {
            if (src == 0) {
                if (dying && silent()) {
                    return false;
                }
                create();
            }
            AL10.alSourcef(src, AL10.AL_GAIN, gain);
            int processed = AL10.alGetSourcei(src, AL10.AL_BUFFERS_PROCESSED);
            for (int i = 0; i < processed; i++) {
                free.add(AL10.alSourceUnqueueBuffers(src));
            }
            int queued = AL10.alGetSourcei(src, AL10.AL_BUFFERS_QUEUED);
            if (dying && silent()) {
                return queued > 0; // доигрывает уже отданное
            }
            while (queued < QUEUE && !free.isEmpty()) {
                mix.render(MIX);
                PCM.clear();
                ShortBuffer sb = PCM.asShortBuffer();
                for (int i = 0; i < BUF; i++) {
                    sb.put((short) Math.max(-32768, Math.min(32767, Math.round(MIX[i] * 32767.0))));
                }
                PCM.position(0);
                PCM.limit(BUF * 2);
                int b = free.poll();
                AL10.alBufferData(b, AL10.AL_FORMAT_MONO16, PCM, SR);
                AL10.alSourceQueueBuffers(src, b);
                queued++;
            }
            if (queued > 0 && AL10.alGetSourcei(src, AL10.AL_SOURCE_STATE) != AL10.AL_PLAYING) {
                AL10.alSourcePlay(src); // начало, или кадры шли дольше запаса (загрузка)
            }
            return true;
        }

        void create() {
            AL10.alGetError();
            src = AL10.alGenSources();
            if (AL10.alGetError() != AL10.AL_NO_ERROR) {
                src = 0;
                throw new IllegalStateException("no OpenAL source");
            }
            AL10.alSourcef(src, AL10.AL_ROLLOFF_FACTOR, 0); // затухание с расстоянием — сами, линейно, как игра
            AL10.alSourcei(src, AL10.AL_SOURCE_RELATIVE, AL10.AL_FALSE);
            AL10.alSourcei(src, AL10.AL_LOOPING, AL10.AL_FALSE);
            AL10.alSource3f(src, AL10.AL_POSITION, (float) x, (float) y, (float) z);
            free.clear();
            all.clear();
            for (int i = 0; i < QUEUE; i++) {
                int b = AL10.alGenBuffers();
                free.add(b);
                all.add(b);
            }
            if (AL10.alGetError() != AL10.AL_NO_ERROR) {
                throw new IllegalStateException("OpenAL source setup failed");
            }
        }

        void pause(boolean on) {
            if (src == 0) {
                return;
            }
            if (on) {
                AL10.alSourcePause(src);
            } else if (AL10.alGetSourcei(src, AL10.AL_BUFFERS_QUEUED) > 0) {
                AL10.alSourcePlay(src);
            }
        }

        void release() {
            if (src == 0) {
                return;
            }
            AL10.alSourceStop(src);
            AL10.alSourcei(src, AL10.AL_BUFFER, 0);
            AL10.alDeleteSources(src);
            for (int b : all) {
                AL10.alDeleteBuffers(b);
            }
            src = 0;
            all.clear();
            free.clear();
        }
    }
}
