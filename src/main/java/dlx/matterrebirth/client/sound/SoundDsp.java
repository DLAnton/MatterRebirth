package dlx.matterrebirth.client.sound;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Звуки машины из звуков IC2 (утверждены Антоном 06.12 в микшере sounds/v7-ic2): файлы IC2 класть в мод нельзя,
 * поэтому мод сам обрабатывает их при запуске игры теми же шагами, что и генераторы микшера (Python). Здесь только
 * арифметика над отсчётами (моно, 44100 Гц), без игры: её можно проверить отдельно от Minecraft.
 * <ul>
 * <li>гул — GeneratorLoop: бесшовная петля (точка склейки по корреляции), опущен на 38 центов в соль;</li>
 * <li>лазеры — BatteryUse: ударная часть (HPSS) без тона (узкие вырезы ряда 49,92 Гц и 131,9 Гц), щелчки выше
 * 1,5 кГц по 50 мс, опущены на 35 центов, случайно около 7 в секунду;</li>
 * <li>откат — те же щелчки, раздробленные на 6–12 мс, плотное шипение выше 3 кГц волнами по 3 с, свечение в соль
 * (G5, D6, G6, D7) и эхо цеха 1,5 с;</li>
 * <li>хвосты эха для пуска и обесточивания.</li>
 * </ul>
 */
public final class SoundDsp {

    public static final int SR = 44100;

    private SoundDsp() {
    }

    // ------------------------------------------------------------------ ДПФ

    private static int smallestFactor(int n) {
        if (n % 2 == 0) {
            return 2;
        }
        for (int d = 3; (long) d * d <= n; d += 2) {
            if (n % d == 0) {
                return d;
            }
        }
        return n;
    }

    /** Наибольший простой множитель: ДПФ считается быстро, пока он невелик. */
    static int maxPrime(int n) {
        int m = 1;
        while (n > 1) {
            int p = smallestFactor(n);
            m = Math.max(m, p);
            while (n % p == 0) {
                n /= p;
            }
        }
        return m;
    }

    /** Комплексное ДПФ на месте (обратное — без деления на n). Длина: степень двойки или с простыми множителями до 200. */
    static void fft(double[] re, double[] im, boolean inverse) {
        int n = re.length;
        if (Integer.bitCount(n) == 1) {
            radix2(re, im, inverse);
            return;
        }
        if (maxPrime(n) > 200) {
            throw new IllegalArgumentException("DFT length " + n + " has a large prime factor");
        }
        double[] cos = new double[n], sin = new double[n];
        for (int j = 0; j < n; j++) {
            double a = 2 * Math.PI * j / n;
            cos[j] = Math.cos(a);
            sin[j] = inverse ? Math.sin(a) : -Math.sin(a);
        }
        double[] or = new double[n], oi = new double[n];
        mixed(re, im, 0, 1, n, or, oi, 0, cos, sin, n);
        System.arraycopy(or, 0, re, 0, n);
        System.arraycopy(oi, 0, im, 0, n);
    }

    private static void mixed(double[] re, double[] im, int off, int stride, int n, double[] or, double[] oi, int o,
                              double[] cos, double[] sin, int total) {
        if (n == 1) {
            or[o] = re[off];
            oi[o] = im[off];
            return;
        }
        int p = smallestFactor(n), m = n / p, tw = total / n;
        for (int r = 0; r < p; r++) {
            mixed(re, im, off + r * stride, stride * p, m, or, oi, o + r * m, cos, sin, total);
        }
        double[] tr = new double[n], ti = new double[n];
        for (int k = 0; k < m; k++) {
            for (int q = 0; q < p; q++) {
                int kk = k + q * m;
                double sr = 0, si = 0;
                for (int r = 0; r < p; r++) {
                    int idx = (int) ((long) r * kk % n) * tw;
                    double c = cos[idx], s = sin[idx], xr = or[o + r * m + k], xi = oi[o + r * m + k];
                    sr += xr * c - xi * s;
                    si += xr * s + xi * c;
                }
                tr[kk] = sr;
                ti[kk] = si;
            }
        }
        System.arraycopy(tr, 0, or, o, n);
        System.arraycopy(ti, 0, oi, o, n);
    }

    private static void radix2(double[] re, double[] im, boolean inverse) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) {
                j ^= bit;
            }
            j ^= bit;
            if (i < j) {
                double t = re[i];
                re[i] = re[j];
                re[j] = t;
                t = im[i];
                im[i] = im[j];
                im[j] = t;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double a = 2 * Math.PI / len * (inverse ? 1 : -1);
            double wr = Math.cos(a), wi = Math.sin(a);
            for (int i = 0; i < n; i += len) {
                double cr = 1, ci = 0;
                for (int k = 0; k < len / 2; k++) {
                    int u = i + k, v = i + k + len / 2;
                    double xr = re[v] * cr - im[v] * ci, xi = re[v] * ci + im[v] * cr;
                    re[v] = re[u] - xr;
                    im[v] = im[u] - xi;
                    re[u] += xr;
                    im[u] += xi;
                    double ncr = cr * wr - ci * wi;
                    ci = cr * wi + ci * wr;
                    cr = ncr;
                }
            }
        }
    }

    /** Наименьшая длина не меньше n, удобная для ДПФ (степень двойки). */
    static int pow2(int n) {
        int m = 1;
        while (m < n) {
            m <<= 1;
        }
        return m;
    }

    /** Спектр сигнала x, дополненного нулями до n: {re, im} длины n. */
    static double[][] spectrum(double[] x, int n) {
        double[] re = new double[n], im = new double[n];
        System.arraycopy(x, 0, re, 0, Math.min(n, x.length));
        fft(re, im, false);
        return new double[][]{re, im};
    }

    /** Обратно во время: вещественная часть / n, первые len отсчётов. */
    static double[] signal(double[][] s, int len) {
        double[] re = s[0].clone(), im = s[1].clone();
        int n = re.length;
        fft(re, im, true);
        double[] out = new double[len];
        for (int i = 0; i < len && i < n; i++) {
            out[i] = re[i] / n;
        }
        return out;
    }

    /** Частота бина k при длине n (для k выше n/2 — отрицательная частота по модулю). */
    static double binHz(int k, int n) {
        return (double) Math.min(k, n - k) * SR / n;
    }

    /** Умножить спектр на вещественную функцию частоты |f| (сохраняет вещественность сигнала). */
    interface Gain {
        double at(double hz);
    }

    static double[] filter(double[] x, int n, Gain g) {
        double[][] s = spectrum(x, n);
        for (int k = 0; k < n; k++) {
            double v = g.at(binHz(k, n));
            s[0][k] *= v;
            s[1][k] *= v;
        }
        return signal(s, x.length);
    }

    // ------------------------------------------------------------------ мелочи

    static double rms(double[] x) {
        double e = 0;
        for (double v : x) {
            e += v * v;
        }
        return Math.sqrt(e / Math.max(1, x.length)) + 1e-12;
    }

    static double[] hann(int n) { // как numpy.hanning: симметричное окно
        double[] w = new double[n];
        for (int i = 0; i < n; i++) {
            w[i] = n == 1 ? 1 : 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (n - 1));
        }
        return w;
    }

    static double[] linspace(double a, double b, int n) {
        double[] v = new double[n];
        for (int i = 0; i < n; i++) {
            v[i] = n == 1 ? a : a + (b - a) * i / (n - 1);
        }
        return v;
    }

    private static double median(double[] tmp, int len) {
        java.util.Arrays.sort(tmp, 0, len);
        return len % 2 == 1 ? tmp[len / 2] : (tmp[len / 2 - 1] + tmp[len / 2]) / 2;
    }

    // ------------------------------------------------------------------ передискретизация

    private static final int SINC_HALF = 32;

    private static final int KAISER_STEPS = 1024; // точек таблицы на один отсчёт
    private static final double[] KAISER = kaiserTable();

    /** Окно Кайзера (бета 8) на [0, SINC_HALF], таблицей: функция Бесселя на каждый отсчёт слишком дорога. */
    private static double[] kaiserTable() {
        double[] t = new double[SINC_HALF * KAISER_STEPS + 2];
        double norm = bessel0(8);
        for (int i = 0; i < t.length; i++) {
            double u = (double) i / KAISER_STEPS / SINC_HALF;
            t[i] = u >= 1 ? 0 : bessel0(8 * Math.sqrt(1 - u * u)) / norm;
        }
        return t;
    }

    private static double kaiser(double x) {
        double a = Math.abs(x) * KAISER_STEPS;
        int i = (int) a;
        if (i >= SINC_HALF * KAISER_STEPS) {
            return 0;
        }
        double f = a - i;
        return KAISER[i] + (KAISER[i + 1] - KAISER[i]) * f;
    }

    private static double bessel0(double x) {
        double s = 1, term = 1;
        for (int k = 1; k < 40; k++) {
            term *= (x / (2 * k)) * (x / (2 * k));
            s += term;
        }
        return s;
    }

    /**
     * Значение сигнала в дробной точке pos (окно sinc; за краями нули, а при circular — по кругу).
     * sin(pi*c*(pos-i)) для соседних i считается поворотом, без Math.sin на каждый отсчёт.
     */
    static double interp(double[] x, double pos, boolean circular, double cutoff) {
        int c = (int) Math.floor(pos);
        int n = x.length;
        int i0 = c - SINC_HALF + 1;
        double w = Math.PI * cutoff;
        double a = w * (pos - i0);
        double sa = Math.sin(a), ca = Math.cos(a);
        double sw = Math.sin(w), cw = Math.cos(w);
        double s = 0;
        for (int i = i0; i <= c + SINC_HALF; i++) {
            double d = pos - i;
            int j = i;
            boolean use = true;
            if (circular) {
                j = ((i % n) + n) % n;
            } else if (i < 0 || i >= n) {
                use = false;
            }
            if (use) {
                double arg = w * d;
                double sinc = Math.abs(arg) < 1e-9 ? 1 : sa / arg;
                s += x[j] * cutoff * sinc * kaiser(d);
            }
            // a -> a - w
            double ns = sa * cw - ca * sw;
            ca = ca * cw + sa * sw;
            sa = ns;
        }
        return s;
    }

    /**
     * Сдвиг высоты на cents изменением скорости, как asetrate + передискретизация (так игра меняет pitch):
     * ниже — длиннее. Отрезок с краями-нулями.
     */
    static double[] rerate(double[] x, double cents) {
        double r = Math.pow(2, cents / 1200); // шаг чтения
        int len = (int) Math.round(x.length / r);
        double cutoff = Math.min(1, 1 / r) * 0.97;
        double[] out = new double[len];
        for (int j = 0; j < len; j++) {
            out[j] = interp(x, j * r, false, cutoff);
        }
        return out;
    }

    /** Петля (один период) в другой длине: точная полосовая передискретизация через ДПФ — новая петля тоже без шва. */
    static double[] resamplePeriodic(double[] x, int newLen) {
        int n = x.length;
        double[][] s = spectrum(x, n);
        int m = Math.min(n / 2 + 1, newLen / 2 + 1);
        double[] re = new double[newLen], im = new double[newLen];
        for (int k = 0; k < m; k++) {
            re[k] = s[0][k];
            im[k] = s[1][k];
            if (k > 0 && newLen - k != k) {
                re[newLen - k] = s[0][k];
                im[newLen - k] = -s[1][k];
            }
        }
        fft(re, im, true);
        double[] out = new double[newLen];
        for (int i = 0; i < newLen; i++) {
            out[i] = re[i] / n; // re / newLen * newLen / n
        }
        return out;
    }

    // ------------------------------------------------------------------ гул

    /** Бесшовная петля: склейка там, где волна больше всего похожа на начало (окно F отсчётов). Возвращает период. */
    static double[] seamless(double[] x, int f) {
        int n = x.length, size = pow2(n + f);
        double[] a = java.util.Arrays.copyOf(x, f);
        // c[L] = sum a[j] x[L+j]: через ДПФ корреляции
        double[][] sa = spectrum(a, size), sx = spectrum(x, size);
        double[] re = new double[size], im = new double[size];
        for (int k = 0; k < size; k++) {
            double ar = sa[0][k], ai = -sa[1][k]; // сопряжённый
            re[k] = ar * sx[0][k] - ai * sx[1][k];
            im[k] = ar * sx[1][k] + ai * sx[0][k];
        }
        fft(re, im, true);
        double[] pre = new double[n + 1];
        for (int i = 0; i < n; i++) {
            pre[i + 1] = pre[i] + x[i] * x[i];
        }
        double ea = pre[f];
        double best = -2;
        int bestL = n / 2;
        for (int l = n / 2; l <= n - f; l++) {
            double c = re[l] / size / Math.sqrt(ea * (pre[l + f] - pre[l]) + 1e-30);
            if (c > best) {
                best = c;
                bestL = l;
            }
        }
        double[] y = java.util.Arrays.copyOf(x, bestL);
        double[] u = linspace(0, 1, f);
        for (int i = 0; i < f; i++) {
            double wi = best > 0.8 ? u[i] : Math.sin(u[i] * Math.PI / 2), wo = best > 0.8 ? 1 - u[i] : Math.cos(u[i] * Math.PI / 2);
            y[i] = x[i] * wi + x[bestL + i] * wo;
        }
        lastCorrelation = best;
        return y;
    }

    static double lastCorrelation;

    /** Гул машины: GeneratorLoop → бесшовный период → в соль (−38 центов, длина периода — целое число отсчётов). */
    public static double[] hum(double[] generatorLoop) {
        double[] seam = seamless(generatorLoop, (int) (0.5 * SR));
        int lp = (int) Math.round(seam.length * Math.pow(2, 38 / 1200.0));
        return resamplePeriodic(seam, lp);
    }

    // ------------------------------------------------------------------ лазеры

    /** HPSS: ударная (шумовая, щелчки) часть сигнала, медианы 31 по времени и по частоте (окно 2048, шаг 512). */
    static double[] percussive(double[] x) {
        int n = 2048, h = 512, bins = n / 2 + 1;
        double[] w = hann(n);
        double[] xp = new double[x.length + 2 * n];
        System.arraycopy(x, 0, xp, n, x.length);
        int frames = 0;
        for (int i = 0; i < x.length + n; i += h) {
            frames++;
        }
        double[][] sre = new double[frames][], sim = new double[frames][];
        double[][] mag = new double[frames][bins];
        for (int j = 0; j < frames; j++) {
            double[] re = new double[n], im = new double[n];
            int i0 = j * h;
            for (int k = 0; k < n; k++) {
                re[k] = (i0 + k < xp.length ? xp[i0 + k] : 0) * w[k];
            }
            fft(re, im, false);
            sre[j] = re;
            sim[j] = im;
            for (int k = 0; k < bins; k++) {
                mag[j][k] = Math.hypot(re[k], im[k]);
            }
        }
        int kt = 31, kf = 31;
        double[] tmp = new double[31];
        double[][] hm = new double[frames][bins], pm = new double[frames][bins];
        for (int k = 0; k < bins; k++) { // по времени — гармоническая
            for (int j = 0; j < frames; j++) {
                for (int d = -kt / 2, c = 0; d <= kt / 2; d++, c++) {
                    tmp[c] = mag[Math.max(0, Math.min(frames - 1, j + d))][k];
                }
                hm[j][k] = median(tmp, kt);
            }
        }
        for (int j = 0; j < frames; j++) { // по частоте — ударная
            for (int k = 0; k < bins; k++) {
                for (int d = -kf / 2, c = 0; d <= kf / 2; d++, c++) {
                    tmp[c] = mag[j][Math.max(0, Math.min(bins - 1, k + d))];
                }
                pm[j][k] = median(tmp, kf);
            }
        }
        double[] out = new double[h * frames + n], ws = new double[h * frames + n];
        for (int j = 0; j < frames; j++) {
            double[] re = new double[n], im = new double[n];
            for (int k = 0; k < bins; k++) {
                double H = hm[j][k] * hm[j][k], P = pm[j][k] * pm[j][k];
                double mp = 1 - H / (H + P + 1e-12);
                re[k] = sre[j][k] * mp;
                im[k] = sim[j][k] * mp;
                if (k > 0 && k < n - k) {
                    re[n - k] = re[k];
                    im[n - k] = -im[k];
                }
            }
            if (bins - 1 == n / 2) {
                im[n / 2] = 0;
            }
            im[0] = 0;
            fft(re, im, true);
            for (int k = 0; k < n; k++) {
                out[j * h + k] += re[k] / n * w[k];
                ws[j * h + k] += w[k] * w[k];
            }
        }
        double[] y = new double[x.length];
        for (int i = 0; i < x.length; i++) {
            y[i] = out[n + i] / Math.max(ws[n + i], 1e-8);
        }
        return y;
    }

    /** Линии тона BatteryUse: ряд 49,92 Гц до 9 кГц и 131,9 Гц с гармониками — точные пики спектра около них. */
    static double[] toneLines(double[] x) {
        int n = x.length;
        double[] w = hann(n), xw = new double[n];
        for (int i = 0; i < n; i++) {
            xw[i] = x[i] * w[i];
        }
        double[][] s = spectrum(xw, n);
        List<Double> out = new ArrayList<>();
        int top = (int) (9000 / 49.92);
        for (int k = 1; k < top; k++) {
            double c = k * 49.92;
            out.add(peak(s, n, c - 2 - 0.0008 * c, c + 2 + 0.0008 * c));
        }
        for (double c : new double[]{131.9, 263.8, 395.7, 527.6}) {
            out.add(peak(s, n, c - 3, c + 3));
        }
        double[] r = new double[out.size()];
        for (int i = 0; i < r.length; i++) {
            r[i] = out.get(i);
        }
        return r;
    }

    private static double peak(double[][] s, int n, double lo, double hi) {
        double best = -1, at = (lo + hi) / 2;
        for (int k = 0; k <= n / 2; k++) {
            double f = (double) k * SR / n;
            if (f > lo && f < hi) {
                double p = s[0][k] * s[0][k] + s[1][k] * s[1][k];
                if (p > best) {
                    best = p;
                    at = f;
                }
            }
        }
        return at;
    }

    /** Узкие вырезы (ширина bw Гц) на частотах lines, по всей длине сигнала. */
    static double[] notch(double[] v, double[] lines, double bw) {
        return filter(v, v.length, hz -> {
            double g = 1;
            for (double l : lines) {
                double d = Math.min(1, Math.abs(hz - l) / bw);
                g = Math.min(g, d * d);
            }
            return g;
        });
    }

    /** Щелчок без низа: всё ниже fc гасится как (f/fc)^8 (ДПФ двойной длины). */
    static double[] highPass(double[] v, double fc) {
        int n = v.length * 2;
        if (maxPrime(n) > 200) {
            n = pow2(n);
        }
        return filter(v, n, hz -> hz < fc ? Math.pow(hz / fc, 8) : 1);
    }

    /** Отдельные щелчки лазера из BatteryUse (уже без тона): выше 1,5 кГц, 50 мс с затуханием 12 мс. */
    public static final class Grains {
        public final List<double[]> grains = new ArrayList<>();
        public double ratePerSecond;
    }

    public static Grains laserGrains(double[] batteryUse) {
        double[] p = notch(percussive(batteryUse), toneLines(batteryUse), 6);
        int k = 221;
        int count = 0;
        for (int i = 0; i < p.length - k; i += k) {
            count++;
        }
        double[] env = new double[count];
        for (int i = 0; i < count; i++) {
            double e = 0;
            for (int j = 0; j < k; j++) {
                e += p[i * k + j] * p[i * k + j];
            }
            env[i] = Math.sqrt(e / k);
        }
        double[] sorted = env.clone();
        double thr = median(sorted, sorted.length) * 3;
        List<Integer> merged = new ArrayList<>();
        for (int i = 1; i < count - 1; i++) {
            if (env[i] > thr && env[i] >= env[i - 1] && env[i] >= env[i + 1]) {
                int e = i * k;
                if (merged.isEmpty() || e - merged.get(merged.size() - 1) > (int) (0.04 * SR)) {
                    merged.add(e);
                }
            }
        }
        Grains out = new Grains();
        int fi = (int) (0.003 * SR), fo = (int) (0.025 * SR), keep = (int) (0.05 * SR), tail = (int) (0.012 * SR);
        for (int e : merged) {
            int a = Math.max(0, e - (int) (0.01 * SR)), b = Math.min(p.length, e + (int) (0.07 * SR));
            double[] g = java.util.Arrays.copyOfRange(p, a, b);
            for (int i = 0; i < fi && i < g.length; i++) {
                g[i] *= (double) i / (fi - 1);
            }
            for (int i = 0; i < fo && i < g.length; i++) {
                g[g.length - fo + i] *= 1 - (double) i / (fo - 1);
            }
            g = java.util.Arrays.copyOf(highPass(g, 1500), Math.min(keep, g.length));
            for (int i = 0; i < tail && i < g.length; i++) {
                g[g.length - tail + i] *= 1 - (double) i / (tail - 1);
            }
            out.grains.add(g);
        }
        out.ratePerSecond = merged.size() / (batteryUse.length / (double) SR);
        return out;
    }

    /** Петля треска лазеров seconds секунд: щелчки (в соль, −35 центов) случайно, ~7 в секунду, −4..+2 дБ; по кругу. */
    public static double[] laserLoop(Grains g, double seconds, long seed) {
        List<double[]> tuned = new ArrayList<>();
        for (double[] x : g.grains) {
            tuned.add(rerate(x, -35));
        }
        return scatter(tuned, g.ratePerSecond, seconds, new Random(seed), -4, 2);
    }

    /** Случайная россыпь кусочков по петле длиной seconds: интервалы показательные, громкость в [lo, hi] дБ, по кругу. */
    static double[] scatter(List<double[]> parts, double rate, double seconds, Random rnd, double loDb, double hiDb) {
        int n = (int) Math.round(seconds * SR);
        double[] out = new double[n];
        double t = expo(rnd, rate);
        while (t < seconds) {
            double[] p = parts.get(rnd.nextInt(parts.size()));
            double gain = Math.pow(10, (loDb + (hiDb - loDb) * rnd.nextDouble()) / 20);
            int i = (int) (t * SR);
            for (int j = 0; j < p.length; j++) {
                out[(i + j) % n] += p[j] * gain;
            }
            t += expo(rnd, rate);
        }
        return out;
    }

    /**
     * Генератор как random.Random(seed) в Python (MT19937, init_by_array): та же последовательность, что в
     * микшере, где звуки утверждались на слух, — значит те же микрогранулы и те же места в петле.
     * Используются только nextDouble() = random() и nextInt(n) = randrange(n).
     */
    static final class PyRandom extends Random {
        private final int[] mt = new int[624];
        private int idx = 625;

        PyRandom(int seed) {
            initGenrand(19650218);
            int i = 1, j = 0;
            for (int k = 624; k > 0; k--) {
                mt[i] = (int) (((mt[i] & 0xffffffffL) ^ (((mt[i - 1] ^ (mt[i - 1] >>> 30)) & 0xffffffffL) * 1664525L))
                        + (seed & 0xffffffffL) + j);
                i++;
                j++;
                if (i >= 624) {
                    mt[0] = mt[623];
                    i = 1;
                }
                if (j >= 1) {
                    j = 0;
                }
            }
            for (int k = 623; k > 0; k--) {
                mt[i] = (int) (((mt[i] & 0xffffffffL) ^ (((mt[i - 1] ^ (mt[i - 1] >>> 30)) & 0xffffffffL) * 1566083941L))
                        - i);
                i++;
                if (i >= 624) {
                    mt[0] = mt[623];
                    i = 1;
                }
            }
            mt[0] = 0x80000000;
        }

        private void initGenrand(int s) {
            mt[0] = s;
            for (int i = 1; i < 624; i++) {
                mt[i] = 1812433253 * (mt[i - 1] ^ (mt[i - 1] >>> 30)) + i;
            }
            idx = 624;
        }

        private int genrand() {
            if (idx >= 624) {
                for (int k = 0; k < 624; k++) {
                    int y = (mt[k] & 0x80000000) | (mt[(k + 1) % 624] & 0x7fffffff);
                    mt[k] = mt[(k + 397) % 624] ^ (y >>> 1) ^ ((y & 1) != 0 ? 0x9908b0df : 0);
                }
                idx = 0;
            }
            int y = mt[idx++];
            y ^= y >>> 11;
            y ^= (y << 7) & 0x9d2c5680;
            y ^= (y << 15) & 0xefc60000;
            y ^= y >>> 18;
            return y;
        }

        @Override
        public double nextDouble() {
            long a = (genrand() >>> 5) & 0xffffffffL, b = (genrand() >>> 6) & 0xffffffffL;
            return (a * 67108864.0 + b) * (1.0 / 9007199254740992.0);
        }

        @Override
        public int nextInt(int n) {
            int k = 32 - Integer.numberOfLeadingZeros(n);
            int r;
            do {
                r = genrand() >>> (32 - k);
            } while (r >= n);
            return r;
        }

        /** Как getrandbits(32) — только для сверки с Python. */
        long bits32() {
            return genrand() & 0xffffffffL;
        }
    }

    private static double expo(Random rnd, double rate) {
        return -Math.log(1 - rnd.nextDouble()) / rate;
    }

    // ------------------------------------------------------------------ эхо цеха

    /** Отклик «цеха»: шумовой хвост rt секунд, высокие гаснут быстрее (как в микшере), задержка 20 мс, энергия 1. */
    static double[] hallIr(double rt, long seed) {
        int len = (int) (rt * 1.2 * SR), pre = (int) (0.02 * SR);
        Random r = new Random(seed);
        double[] nz = new double[len];
        for (int i = 0; i < len; i++) {
            nz[i] = r.nextGaussian();
        }
        double[] lo = filter(nz, pow2(len), hz -> 1 / Math.sqrt(1 + (hz / 4000) * (hz / 4000)));
        double[] ir = new double[pre + len];
        double e = 0;
        for (int i = 0; i < len; i++) {
            double t = (double) i / SR;
            double v = lo[i] * Math.pow(10, -3 * t / rt) + (nz[i] - lo[i]) * Math.pow(10, -3 * t / (rt * 0.4));
            ir[pre + i] = v;
            e += v * v;
        }
        double k = 1 / Math.sqrt(e);
        for (int i = 0; i < ir.length; i++) {
            ir[i] *= k;
        }
        return ir;
    }

    /** Свёртка по кругу (петля остаётся петлёй): длина x должна подходить для ДПФ. */
    static double[] convolveCircular(double[] x, double[] ir) {
        int n = x.length;
        double[][] sx = spectrum(x, n), sh = spectrum(java.util.Arrays.copyOf(ir, n), n);
        double[] re = new double[n], im = new double[n];
        for (int k = 0; k < n; k++) {
            re[k] = sx[0][k] * sh[0][k] - sx[1][k] * sh[1][k];
            im[k] = sx[0][k] * sh[1][k] + sx[1][k] * sh[0][k];
        }
        return signal(new double[][]{re, im}, n);
    }

    /** Обычная свёртка: результат длиной x.length + ir.length − 1. */
    static double[] convolve(double[] x, double[] ir) {
        int len = x.length + ir.length - 1, n = pow2(len);
        double[][] sx = spectrum(x, n), sh = spectrum(ir, n);
        double[] re = new double[n], im = new double[n];
        for (int k = 0; k < n; k++) {
            re[k] = sx[0][k] * sh[0][k] - sx[1][k] * sh[1][k];
            im[k] = sx[0][k] * sh[1][k] + sx[1][k] * sh[0][k];
        }
        return signal(new double[][]{re, im}, len);
    }

    /** Эхо как в микшере: сухой × (1 − wet) + мокрый × wet, мокрый подогнан по громкости к сухому. */
    static double[] hallCircular(double[] x, double rt, double wet, long seed) {
        double[] w = convolveCircular(x, hallIr(rt, seed));
        double k = wet * rms(x) / rms(w);
        double[] out = new double[x.length];
        for (int i = 0; i < x.length; i++) {
            out[i] = x[i] * (1 - wet) + w[i] * k;
        }
        return out;
    }

    // ------------------------------------------------------------------ откат

    /** Волна отката 3 с (= перелив цвета отката, SHIMMER_TICKS); петля — 5 волн, 15 с, как в микшере. */
    public static final double ROLLBACK_WAVE = 3.0;

    /**
     * Случайный отклик зала неровен по частоте, и узкие линии свечения могут попасть в его провал (с seed 5 D7
     * терял 5 дБ). С seed 30 все четыре линии в пределах 0,7 дБ от сухого звука (замер RS, 06.12).
     */
    static final long ROLLBACK_IR_SEED = 30;

    /**
     * Откат «распад со свечением» (утверждён 06.12): щелчки лазера, раздробленные на 6–12 мс, ~35 в секунду, выше
     * 3 кГц, и мягкий шум 2,5–9 кГц волнами по 3 с; те же кусочки звенят в узких резонансах G5, D6, G6, D7; эхо цеха.
     * Волна тише всего в начале периода (красный пик перелива) и громче в середине (фиолетовый).
     */
    public static double[] rollback(Grains g, int waves) {
        return hallCircular(rollbackDry(g, waves), 1.5, 0.35, ROLLBACK_IR_SEED);
    }

    /** Откат без эха: распад (микрогранулы выше 3 кГц + шипение) и свечение в соль, по волнам плотности. */
    static double[] rollbackDry(Grains g, int waves) {
        double seconds = ROLLBACK_WAVE * waves;
        int n = (int) Math.round(seconds * SR);
        Random r0 = new PyRandom(2);
        List<double[]> micro = new ArrayList<>();
        for (double[] x : g.grains) {
            for (int c = 0; c < 3; c++) {
                int len = (int) ((0.006 + 0.006 * r0.nextDouble()) * SR);
                int o = r0.nextInt(Math.max(1, x.length - len));
                double[] w = hann(len), m = new double[len];
                for (int i = 0; i < len && o + i < x.length; i++) {
                    m[i] = x[o + i] * w[i];
                }
                micro.add(m);
            }
        }
        double[] base = scatter(micro, 35, seconds, new PyRandom(21), -12, 0);
        double[] fz = filter(base, n, hz -> 1 / Math.sqrt(1 + Math.pow(3000 / Math.max(hz, 1e-3), 8)));
        Random rn = new Random(3);
        double[] noise = new double[n];
        for (int i = 0; i < n; i++) {
            noise[i] = rn.nextGaussian();
        }
        double[] hiss = filter(noise, n, hz -> 1 / Math.sqrt(1 + Math.pow(hz / 9000, 4)) / Math.sqrt(1 + Math.pow(2500 / Math.max(hz, 1e-3), 4)));
        double[] dens = new double[n];
        for (int i = 0; i < n; i++) {
            double ph = (i / (double) SR % ROLLBACK_WAVE) / ROLLBACK_WAVE, s = Math.sin(Math.PI * ph);
            dens[i] = 0.35 + 0.65 * s * s;
        }
        double kh = rms(fz) / rms(hiss) * 0.7;
        double[] dry = new double[n], lit = new double[n];
        for (int i = 0; i < n; i++) {
            dry[i] = (fz[i] + hiss[i] * kh) * dens[i];
            lit[i] = base[i] * dens[i];
        }
        final double[] f0 = {784.0, 1174.66, 1568.0, 2349.32}, a = {1.0, 0.8, 0.6, 0.4};
        double[] glow = filter(lit, n, hz -> {
            double s = 0;
            for (int i = 0; i < 4; i++) {
                double d = (hz - f0[i]) / 3.0;
                s += Math.exp(-0.5 * d * d) * a[i];
            }
            return s;
        });
        double kg = rms(dry) / rms(glow) * 0.45;
        for (int i = 0; i < n; i++) {
            dry[i] += glow[i] * kg;
        }
        return dry;
    }

    // ------------------------------------------------------------------ пуск и обесточивание

    public static final double SPIN_SECONDS = 1.8, DOWN_TAIL = 0.4, SEND = 0.35;

    /** Высота пуска в доле x ∈ [0, 1] раскрутки: 2^(−(1−x)^1,5) — от октавы ниже до рабочей. */
    public static double upPitch(double x) {
        return Math.pow(2, -Math.pow(1 - Math.min(1, Math.max(0, x)), 1.5));
    }

    /** Громкость пуска: x^0,6. */
    public static double upGain(double x) {
        return Math.pow(Math.min(1, Math.max(0, x)), 0.6);
    }

    /** Высота обесточивания через t секунд: 2^(−(t/1,8)^1,5), дальше октава ниже. */
    public static double downPitch(double t) {
        return Math.pow(2, -Math.pow(Math.min(1, Math.max(0, t) / SPIN_SECONDS), 1.5));
    }

    /** Громкость обесточивания: (1 − t/2,2)^1,6. */
    public static double downGain(double t) {
        double x = Math.min(1, Math.max(0, t) / (SPIN_SECONDS + DOWN_TAIL));
        return Math.pow(1 - x, 1.6);
    }

    /** Петля, прочитанная со скоростью rate(t) и громкостью gain(t), seconds секунд от начала петли. */
    static double[] glide(double[] loop, double seconds, java.util.function.DoubleUnaryOperator rate,
                          java.util.function.DoubleUnaryOperator gain) {
        int n = (int) Math.round(seconds * SR);
        double[] out = new double[n];
        double pos = 0;
        for (int i = 0; i < n; i++) {
            double t = (double) i / SR, r = rate.applyAsDouble(t);
            out[i] = interp(loop, pos, true, Math.min(1, r) * 0.97 / Math.max(1, r)) * gain.applyAsDouble(t);
            pos += r;
        }
        return out;
    }

    /** Хвост эха обесточивания: только «мокрая» часть (отправка 0,35 в отклик цеха 1,5 с). */
    public static double[] downEcho(double[] hum) {
        double d = SPIN_SECONDS + DOWN_TAIL;
        double[] dry = glide(hum, d, SoundDsp::downPitch, SoundDsp::downGain);
        return scale(convolve(dry, hallIr(1.5, 5)), SEND);
    }

    /** Хвост эха пуска: отправка 0,35 во время раскрутки, после неё гаснет за ~0,4 с. */
    public static double[] upEcho(double[] hum) {
        double s = SPIN_SECONDS, total = s + 2.5;
        double[] dry = glide(hum, total, t -> t < s ? upPitch(t / s) : 1, t -> t < s ? upGain(t / s) * SEND : SEND * Math.exp(-(t - s) / 0.4));
        return convolve(dry, hallIr(1.5, 5));
    }

    static double[] scale(double[] x, double k) {
        for (int i = 0; i < x.length; i++) {
            x[i] *= k;
        }
        return x;
    }
}
