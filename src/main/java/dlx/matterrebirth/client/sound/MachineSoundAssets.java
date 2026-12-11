package dlx.matterrebirth.client.sound;

import dlx.matterrebirth.MatterRebirth;
import net.minecraftforge.fml.common.Loader;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import paulscode.sound.SoundBuffer;
import paulscode.sound.codecs.CodecJOrbis;

import javax.annotation.Nullable;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.InputStream;
import java.net.URL;
import java.util.Locale;
import java.util.zip.CRC32;

/**
 * Звуки машины, собранные из звуков IC2 (Антон 06.12). Файлы IC2 в мод не кладутся: при запуске игры мод читает
 * GeneratorLoop.ogg и BatteryUse.ogg из jar IC2 и обрабатывает их (SoundDsp) в фоновом потоке. Готовое кладётся в кэш
 * config/matterrebirth/cache: при следующих запусках — чтение файла; заново, только если сменились файлы IC2 или
 * обработка (VERSION).
 * <p>
 * Уровни — как в микшере: все звуки выровнены по среднеквадратичному уровню треска лазеров (REF), гул на 2 дБ тише,
 * откат вровень; тревога (свой файл в моде) на 6 дБ громче. REF выбран так, чтобы самые острые пики (щелчки отката)
 * не выходили за полную шкалу.
 */
@SideOnly(Side.CLIENT)
public final class MachineSoundAssets {

    /** Меняется при любой правке обработки: кэш тогда собирается заново. */
    private static final int VERSION = 1;
    private static final int MAGIC = 0x4D52534E; // "MRSN"

    /** Уровень треска лазеров (RMS); тревога в моде записана на 2·REF. */
    static final double REF = 0.011;
    static final double HUM_DB = -2, ROLLBACK_DB = 0;

    /** Длина петли треска: случайная россыпь щелчков, 20 с — повтор не слышен. */
    private static final int LASER_SECONDS = 20;
    /** Петля отката: 5 волн по 3 с (как в микшере: та же россыпь кусочков и то же свечение). */
    private static final int ROLLBACK_WAVES = 5;

    private static volatile SoundPack ready;
    private static volatile String state = "not started";
    private static volatile boolean started;

    private MachineSoundAssets() {
    }

    @Nullable
    public static SoundPack get() {
        return ready;
    }

    /** Что с обработкой: для журнала и автотеста. */
    public static String state() {
        return state;
    }

    public static synchronized void load() {
        if (started) {
            return;
        }
        started = true;
        Thread t = new Thread(MachineSoundAssets::build, "MR machine sounds");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private static void build() {
        long t0 = System.currentTimeMillis();
        try {
            state = "reading IC2 sounds";
            URL genUrl = url("ic2/sounds/Generators/GeneratorLoop.ogg"), batUrl = url("ic2/sounds/Tools/BatteryUse.ogg");
            if (genUrl == null || batUrl == null) {
                state = "IC2 sounds not found";
                MatterRebirth.LOG.warn("[MR-sound] IC2 sounds not found (GeneratorLoop {}, BatteryUse {}): machine sounds off",
                        genUrl != null, batUrl != null);
                return;
            }
            byte[] genOgg = bytes(genUrl), batOgg = bytes(batUrl);
            CRC32 crc = new CRC32();
            crc.update(genOgg);
            crc.update(batOgg);
            long key = crc.getValue() ^ ((long) genOgg.length << 32) ^ ((long) batOgg.length << 40);
            File file = new File(new File(new File(Loader.instance().getConfigDir(), "matterrebirth"), "cache"), "machine_sounds.bin");
            SoundPack cached = readCache(file, key);
            if (cached != null) {
                ready = cached;
                state = "ready (cache)";
                MatterRebirth.LOG.info("[MR-sound] machine sounds from cache in {} ms: {}", System.currentTimeMillis() - t0, describe(cached));
                return;
            }
            state = "processing IC2 sounds";
            double[] gen = decode(genUrl, "GeneratorLoop"), bat = decode(batUrl, "BatteryUse");
            long t1 = System.currentTimeMillis();
            double[] hum = SoundDsp.hum(gen);
            SoundDsp.Grains grains = SoundDsp.laserGrains(bat);
            double[] laser = SoundDsp.laserLoop(grains, LASER_SECONDS, 1);
            double[] rollback = SoundDsp.rollback(grains, ROLLBACK_WAVES);
            double[] up = SoundDsp.upEcho(hum), down = SoundDsp.downEcho(hum);
            double kLaser = REF / SoundDsp.rms(laser);
            double kHum = REF * Math.pow(10, HUM_DB / 20) / SoundDsp.rms(hum); // хвосты эха — в уровне гула, как в микшере
            double kRoll = REF * Math.pow(10, ROLLBACK_DB / 20) / SoundDsp.rms(rollback);
            SoundPack set = new SoundPack(floats(hum, kHum), floats(laser, kLaser), floats(rollback, kRoll), floats(up, kHum), floats(down, kHum));
            MatterRebirth.LOG.info(String.format(Locale.ROOT, "[MR-sound] machine sounds built from IC2 in %d ms (decode %d ms): "
                    + "GeneratorLoop %d samples, BatteryUse %d samples, laser grains %d at %.2f/s; %s",
                    System.currentTimeMillis() - t0, t1 - t0, gen.length, bat.length, grains.grains.size(), grains.ratePerSecond, describe(set)));
            ready = set;
            state = "ready (built)";
            writeCache(file, key, set);
        } catch (Throwable e) {
            state = "failed: " + e;
            MatterRebirth.LOG.error("[MR-sound] machine sounds could not be built, they stay off", e);
        }
    }

    static String describe(SoundPack s) {
        return String.format(Locale.ROOT, "hum %d (%.2f s, peak %.3f), laser %d (peak %.3f), rollback %d (peak %.3f), up echo %d, down echo %d",
                s.hum.length, s.hum.length / (double) SoundDsp.SR, peak(s.hum), s.laser.length, peak(s.laser), s.rollback.length,
                peak(s.rollback), s.upEcho.length, s.downEcho.length);
    }

    private static double peak(float[] x) {
        double p = 0;
        for (float v : x) {
            p = Math.max(p, Math.abs(v));
        }
        return p;
    }

    @Nullable
    private static URL url(String path) {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        try {
            cl = Class.forName("ic2.core.IC2").getClassLoader(); // как сам IC2 (AudioManagerClient)
        } catch (ClassNotFoundException ignored) {
            // без IC2 мод не запускается; на всякий случай — общий загрузчик
        }
        return cl == null ? null : cl.getResource(path);
    }

    private static byte[] bytes(URL url) throws Exception {
        try (InputStream in = url.openStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[16384];
            for (int n; (n = in.read(b)) > 0; ) {
                out.write(b, 0, n);
            }
            return out.toByteArray();
        }
    }

    /** Ogg → моно, числа −1..1 (декодер Vorbis самой игры, paulscode CodecJOrbis). */
    private static double[] decode(URL url, String name) {
        CodecJOrbis codec = new CodecJOrbis();
        if (!codec.initialize(url)) {
            throw new IllegalStateException("cannot open " + name);
        }
        SoundBuffer buf = codec.readAll();
        codec.cleanup();
        if (buf == null || buf.audioData == null) {
            throw new IllegalStateException("cannot decode " + name);
        }
        javax.sound.sampled.AudioFormat f = buf.audioFormat;
        if (f.getSampleSizeInBits() != 16 || (int) f.getSampleRate() != SoundDsp.SR) {
            throw new IllegalStateException(name + ": unexpected format " + f);
        }
        int ch = f.getChannels(), frames = buf.audioData.length / 2 / ch;
        boolean big = f.isBigEndian();
        byte[] d = buf.audioData;
        double[] x = new double[frames];
        for (int i = 0; i < frames; i++) {
            double s = 0;
            for (int c = 0; c < ch; c++) {
                int j = (i * ch + c) * 2;
                int v = big ? (d[j] << 8) | (d[j + 1] & 0xff) : (d[j + 1] << 8) | (d[j] & 0xff);
                s += (short) v / 32768.0;
            }
            x[i] = s / ch;
        }
        return x;
    }

    private static float[] floats(double[] x, double k) {
        float[] f = new float[x.length];
        for (int i = 0; i < x.length; i++) {
            f[i] = (float) (x[i] * k);
        }
        return f;
    }

    @Nullable
    private static SoundPack readCache(File file, long key) {
        if (!file.isFile()) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(new FileInputStream(file)))) {
            if (in.readInt() != MAGIC || in.readInt() != VERSION || in.readLong() != key) {
                return null;
            }
            float[][] a = new float[5][];
            for (int k = 0; k < a.length; k++) {
                int n = in.readInt();
                if (n <= 0 || n > 60 * SoundDsp.SR) {
                    return null;
                }
                a[k] = new float[n];
                for (int i = 0; i < n; i++) {
                    a[k][i] = in.readFloat();
                }
            }
            return new SoundPack(a[0], a[1], a[2], a[3], a[4]);
        } catch (Exception e) {
            MatterRebirth.LOG.warn("[MR-sound] sound cache unreadable, building again: {}", e.toString());
            return null;
        }
    }

    private static void writeCache(File file, long key, SoundPack s) {
        try {
            File dir = file.getParentFile();
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return;
            }
            File tmp = new File(dir, file.getName() + ".tmp");
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(tmp)))) {
                out.writeInt(MAGIC);
                out.writeInt(VERSION);
                out.writeLong(key);
                for (float[] a : new float[][]{s.hum, s.laser, s.rollback, s.upEcho, s.downEcho}) {
                    out.writeInt(a.length);
                    for (float v : a) {
                        out.writeFloat(v);
                    }
                }
            }
            if (file.exists() && !file.delete()) {
                return;
            }
            if (!tmp.renameTo(file)) {
                MatterRebirth.LOG.warn("[MR-sound] sound cache not saved: rename failed");
            }
        } catch (Exception e) {
            MatterRebirth.LOG.warn("[MR-sound] sound cache not saved: {}", e.toString());
        }
    }
}
