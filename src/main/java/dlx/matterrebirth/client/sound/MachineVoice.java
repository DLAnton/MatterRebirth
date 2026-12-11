package dlx.matterrebirth.client.sound;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Звук одной машины как поток отсчётов (моно, 44100 Гц): гул, треск лазеров, откат, хвосты эха. Здесь только
 * арифметика, без игры и OpenAL (их делает MachineSounds), поэтому переходы проверяются отдельно от Minecraft.
 * <p>
 * Переходы гула (Антон 06.12, микшер «Пуск 3» и «Обесточить 2»):
 * <ul>
 * <li>пуск — раскрутка 1,8 с: высота 2^(−(1−x)^1,5), громкость x^0,6, вместе с ней хвост эха; лазеры вступают через
 * 0,2 с после раскрутки;</li>
 * <li>обесточивание — гул глохнет: высота 2^(−(t/1,8)^1,5), громкость (1−t/2,2)^1,6, с хвостом эха;</li>
 * <li>гул пропал не из-за питания — гаснет за 0,3 с.</li>
 * </ul>
 * Если переход начинается посреди другого (питание вернулось, пока гул глох), он подхватывает гул с той высоты и
 * громкости, на которых тот сейчас. Громкость гула дополнительно сглажена (5 мс), чтобы ни один переход не щёлкал.
 */
final class MachineVoice {

    static final int SR = SoundDsp.SR;
    static final double SPIN = SoundDsp.SPIN_SECONDS, DOWN = SoundDsp.SPIN_SECONDS + SoundDsp.DOWN_TAIL;
    static final double LASER_DELAY = 0.2, FADE = 0.3;
    private static final double SMOOTH_HUM = a(0.005), SMOOTH_LASER = a(0.015), SMOOTH_ROLL = a(0.1);

    static final int OFF = 0, UP = 1, ON = 2, DOWN_MODE = 3, FADE_MODE = 4;
    private static final String[] MODES = {"OFF", "UP", "ON", "DOWN", "FADE"};

    private static double a(double tau) {
        return 1 - Math.exp(-1 / (tau * SR));
    }

    private static final class Tail {
        final float[] d;
        int p;

        Tail(float[] d) {
            this.d = d;
        }
    }

    private final SoundPack s;
    private final Consumer<String> log;
    private boolean first;
    boolean dying;
    String last = "-"; // последний переход гула (для автотеста)

    // желаемое
    boolean hum, lasers, roll;
    // гул
    int mode = OFF;
    private long t; // отсчётов с начала режима
    double humPos, rate = 1, env, humG;
    private double envFrom = 1, envScale = 1;
    private boolean fadeIn;
    // лазеры
    private long laserWait;
    int laserPos;
    double laserG;
    // откат
    int rollPos;
    double rollG;
    private final List<Tail> tails = new ArrayList<>();

    /**
     * @param seed           своё место в петлях у каждой машины (по координатам: после загрузки сохранения то же)
     * @param alreadyRunning машина гудела ещё до того, как её услышали: гул сразу рабочий, плавно за 0,3 с
     */
    MachineVoice(SoundPack s, long seed, boolean alreadyRunning, Consumer<String> log) {
        this.s = s;
        this.log = log;
        first = alreadyRunning;
        long h = seed * 0x9E3779B97F4A7C15L;
        humPos = Math.floorMod(h >>> 20, (long) s.hum.length);
        laserPos = (int) Math.floorMod(h >>> 7, (long) s.laser.length);
    }

    /**
     * Что должно звучать (каждый тик машины).
     *
     * @param worldTime   время мира — откат идёт в такт переливу (волна тише всего на красном пике, каждые 3 с)
     * @param queued      сколько отсчётов уже отдано и ещё не сыграно: новые звучат после них
     */
    void want(boolean hum, boolean lasers, boolean roll, boolean powerLost, long worldTime, long queued) {
        if (dying) {
            return;
        }
        if (first) {
            first = false;
            if (hum) {
                setMode(ON);
                fadeIn = true;
                last = "fade-in";
            }
            log.accept("voice: " + (hum ? "already humming, fades in" : "silent hum") + (roll ? ", rollback" : ""));
        } else if (hum && !this.hum) {
            spinUp();
            log.accept("hum start: spin-up " + SPIN + " s with echo, lasers " + LASER_DELAY + " s after it");
        } else if (!hum && this.hum) {
            if (powerLost) {
                spinDown();
                log.accept("power lost: hum winds down with echo");
            } else {
                fade();
                log.accept("hum fades out in " + FADE + " s");
            }
        }
        if (lasers != this.lasers) {
            log.accept("lasers " + (lasers ? "on" : "off"));
        }
        if (roll && !this.roll) {
            long cycle = (long) (SoundDsp.ROLLBACK_WAVE * 20 * 5); // петля отката — 5 волн по 3 с
            rollPos = (int) (((worldTime % cycle) * (SR / 20) + queued) % s.rollback.length);
            log.accept("rollback sound on");
        } else if (!roll && this.roll) {
            log.accept("rollback sound off");
        }
        this.hum = hum;
        this.lasers = lasers;
        this.roll = roll;
    }

    private void setMode(int m) {
        mode = m;
        t = 0;
        fadeIn = false;
        envScale = 1;
    }

    /** Раскрутка: с той высоты, на которой гул сейчас (если он ещё глохнет), иначе с октавы ниже. */
    private void spinUp() {
        double from = mode == OFF ? 0.5 : Math.min(1, rate);
        double cur = mode == OFF ? 0 : env;
        setMode(UP);
        double lg = Math.max(0, Math.min(1, -Math.log(from) / Math.log(2)));
        double x0 = 1 - Math.pow(lg, 2.0 / 3);
        t = (long) (x0 * SPIN * SR);
        double g0 = SoundDsp.upGain(x0);
        envScale = g0 > 1e-3 && cur > 0 ? Math.min(1, cur / g0) : 1;
        tails.add(new Tail(s.upEcho));
        last = "spin-up";
        laserWait = (long) ((SPIN + LASER_DELAY) * SR) - t;
    }

    /** Обесточивание: гул глохнет с той высоты, на которой он сейчас. */
    private void spinDown() {
        if (mode == OFF) {
            return;
        }
        double from = Math.min(1, rate), cur = env;
        setMode(DOWN_MODE);
        double lg = Math.max(0, -Math.log(from) / Math.log(2));
        double t0 = SPIN * Math.pow(lg, 2.0 / 3);
        t = (long) (Math.min(t0, DOWN) * SR);
        double g0 = SoundDsp.downGain(t / (double) SR);
        envScale = g0 > 1e-3 ? Math.min(1.5, cur / g0) : 1;
        tails.add(new Tail(s.downEcho));
        last = "power-off";
    }

    private void fade() {
        if (mode == OFF) {
            return;
        }
        envFrom = env;
        setMode(FADE_MODE);
        last = "fade";
    }

    /** Машина пропала или далеко: всё гаснет за 0,3 с. */
    void fadeAway() {
        if (dying) {
            return;
        }
        dying = true;
        fade();
        lasers = false;
        roll = false;
        log.accept("voice fades away");
    }

    boolean silent() {
        return mode == OFF && humG < 1e-5 && laserG < 1e-5 && rollG < 1e-5 && tails.isEmpty();
    }

    String describe() {
        return "hum " + MODES[mode] + " last " + last + (lasers ? " lasers" : "") + (laserG > 0.5 ? " crackling" : "")
                + (roll ? " roll" : "") + " tails " + tails.size() + (dying ? " dying" : "");
    }

    /** Следующие out.length отсчётов. */
    void render(float[] out) {
        float[] hum = s.hum, laser = s.laser, rb = s.rollback;
        int hn = hum.length;
        for (int i = 0; i < out.length; i++) {
            double target;
            switch (mode) {
                case UP: {
                    double x = t / (SPIN * SR);
                    if (x >= 1) {
                        setMode(ON);
                        humPos = Math.rint(humPos) % hn; // дальше ровно по отсчётам петли
                        rate = 1;
                        target = 1;
                    } else {
                        rate = SoundDsp.upPitch(x);
                        target = SoundDsp.upGain(x) * envScale;
                    }
                    break;
                }
                case ON:
                    rate = 1;
                    target = fadeIn ? Math.min(1, t / (FADE * SR)) : 1;
                    break;
                case DOWN_MODE: {
                    double sec = t / (double) SR;
                    if (sec >= DOWN) {
                        setMode(OFF);
                        target = 0;
                    } else {
                        rate = SoundDsp.downPitch(sec);
                        target = SoundDsp.downGain(sec) * envScale;
                    }
                    break;
                }
                case FADE_MODE: {
                    double k = 1 - t / (FADE * SR);
                    if (k <= 0) {
                        setMode(OFF);
                        target = 0;
                    } else {
                        target = envFrom * k;
                    }
                    break;
                }
                default:
                    target = 0;
            }
            env = target;
            t++;
            humG += (target - humG) * SMOOTH_HUM;
            double v = 0;
            if (humG > 1e-6 || mode != OFF) {
                v += sampleAt(hum, humPos) * humG;
                humPos += rate;
                if (humPos >= hn) {
                    humPos -= hn;
                }
            }
            // лазеры: только при рабочем гуле и после вступления; петля идёт своим ходом и в тишине
            if (laserWait > 0) {
                laserWait--;
            }
            boolean lasersOn = lasers && mode == ON && laserWait <= 0;
            laserG += ((lasersOn ? 1 : 0) - laserG) * SMOOTH_LASER;
            if (laserG > 1e-5) {
                v += laser[laserPos] * laserG;
            }
            if (++laserPos >= laser.length) {
                laserPos = 0;
            }
            rollG += ((roll ? 1 : 0) - rollG) * SMOOTH_ROLL;
            if (rollG > 1e-5) {
                v += rb[rollPos] * rollG;
            }
            if (++rollPos >= rb.length) {
                rollPos = 0;
            }
            for (int k = tails.size() - 1; k >= 0; k--) {
                Tail tl = tails.get(k);
                v += tl.d[tl.p++];
                if (tl.p >= tl.d.length) {
                    tails.remove(k);
                }
            }
            out[i] = (float) v;
        }
    }

    /** Отсчёт петли в дробной точке (кубическая интерполяция; при целой точке — сам отсчёт). */
    static double sampleAt(float[] x, double pos) {
        int n = x.length;
        int i = (int) pos;
        double f = pos - i;
        if (f == 0) {
            return x[i];
        }
        double y0 = x[(i - 1 + n) % n], y1 = x[i], y2 = x[(i + 1) % n], y3 = x[(i + 2) % n];
        double c1 = 0.5 * (y2 - y0), c2 = y0 - 2.5 * y1 + 2 * y2 - 0.5 * y3, c3 = 0.5 * (y3 - y0) + 1.5 * (y1 - y2);
        return ((c3 * f + c2) * f + c1) * f + y1;
    }
}
