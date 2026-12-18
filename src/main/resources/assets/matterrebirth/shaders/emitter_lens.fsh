#version 120
// Линза излучателя (пол и крышка капсулы — одно и то же устройство). Рисуется НЕ в кадр, а в свою текстуру: каждая точка
// плоскости плиты (vP, px модели от центра излучателя) получает цвет, который увидела бы камера vCam, глядя в эту точку.
// Плита в этом месте — выемка: ровные стенки по сетке текселя (1/4 px) до дна на глубине BOT, в ней гладкий купол линзы
// (край на глубине SAG, верх вровень с плитой), под куполом — полость с ядром: кольца дна, рёбра стенок, перелив цвета
// ядра пятнами и бликами к цвету состояния машины. Преломление — лучом внутрь полости (Снелл, три показателя — лёгкая
// радуга): картинка кадра не нужна, поэтому то, что стоит перед линзой, не искажается по построению.
// Координаты: y — от плиты внутрь камеры (у крышки ось перевёрнута), вся геометрия ниже плиты (y < 0).
// Выход по vM.w: 0 — то, что освещает мир (стенки, стекло, дно полости), 1 — то, что светится само (ядро, перелив, поле).
// Ячейка покрывает ±4 px от центра излучателя, её сторона кратна 32 точкам (тексель плиты = k точек ячейки).
// Текст обязан собираться и как GLSL ES 1.00 (проверка вне игры: tools/replicator/lens): без массивов, без неявных
// приведений, циклы с постоянной границей, у smoothstep первый край меньше второго.
uniform float uT;
varying vec2 vP;
varying vec3 vCam;
varying vec3 vSt;
varying vec3 vCore;
varying vec4 vM;

const float SAG = 0.6;    // край купола ниже плиты
const float BOT = 0.75;   // дно выемки
const float RL = 3.6;     // радиус купола
const float RS = 11.1;    // радиус его сферы: (RL*RL + SAG*SAG) / (2*SAG)
const float RC = 3.57;    // радиус полости под куполом
const float CAV = 1.5;    // глубина полости от края купола
const vec3 FC = vec3(0.361, 0.784, 0.784);   // цвет поля удержания, 5CC8C8

// половина ширины выемки (в текселях) в строке текселей j = 0..15 от центра; таблицу подставляет EmitterLens
float holeHalf(float j) {
//HW
}

bool inHole(vec2 cell) {
    vec2 a = abs(cell + 0.5);
    return a.x < holeHalf(floor(a.y));
}

// перелив ядра: пять мягких вытянутых пятен плывут под линзой; у каждого свой цвет ядра и своя фаза перехода к цвету
// состояния (64 тика на круг, как у ядра «Нейросвязи»); st = 0 — рост: только свои цвета
vec3 flow(vec2 xz, float t, vec3 st) {
    vec3 c = vec3(0.0);
    float toState = step(0.01, length(st));
    for (int i = 0; i < 5; i++) {
        float fi = float(i);
        vec2 m = vec2(sin(t * (0.37 + 0.11 * fi) + fi * 1.7), cos(t * (0.29 + 0.07 * fi) + fi * 2.9)) * (0.55 + 0.25 * sin(fi * 3.1 + t * 0.2));
        float ang = t * (0.15 + 0.05 * fi) + fi * 1.3;
        vec2 d = xz - m;
        vec2 e = vec2(cos(ang) * d.x + sin(ang) * d.y, -sin(ang) * d.x + cos(ang) * d.y);
        float g = exp(-(e.x * e.x / (0.55 + 0.35 * fract(fi * 0.37)) + e.y * e.y / 0.12));
        vec3 own = fi < 0.5 ? vec3(0.36, 0.88, 0.88) : fi < 1.5 ? vec3(0.48, 0.25, 0.82) : fi < 2.5 ? vec3(0.78, 0.32, 0.55)
                : fi < 3.5 ? vec3(0.55, 0.58, 0.62) : vec3(0.36, 0.62, 0.95);
        float ka = 0.35 + 0.65 * (0.5 - 0.5 * cos(t * 1.96 + fi * 1.26));
        c += mix(own, st, ka * toState) * g;
    }
    return c;
}

// луч r из точки купола p внутрь полости: что освещает мир (s) и что светится само (e)
void inside(vec3 p, vec3 r, float t, out vec3 s, out vec3 e) {
    vec3 q = p + vec3(0.0, SAG, 0.0);
    float tb = r.y < 0.0 ? (-CAV - q.y) / r.y : 1.0e9;
    float aa = dot(r.xz, r.xz), bb = 2.0 * dot(q.xz, r.xz), cc = dot(q.xz, q.xz) - RC * RC;
    float tw = 1.0e9;
    if (aa > 1.0e-6) {
        float dd = bb * bb - 4.0 * aa * cc;
        if (dd > 0.0) {
            float sr = (-bb + sqrt(dd)) / (2.0 * aa);
            if (sr > 0.0) {
                tw = sr;
            }
        }
    }
    if (tb < tw) {
        // дно полости: кольца ступенями по сетке текселя, ядро — перелив без рисунка, вокруг — кольцо поля
        vec3 h = q + r * tb;
        vec2 hq = (floor(h.xz / 0.25) + 0.5) * 0.25;
        float rho = length(hq);
        float k = 1.0 - smoothstep(0.6, 2.2, length(h.xz));
        vec3 base = vec3(0.16, 0.18, 0.19) * (0.8 + 0.2 * step(0.5, fract(rho * 2.0)));
        s = base * (1.0 - 0.7 * k);
        e = vCore * 0.35 * (1.0 - smoothstep(1.6, 2.6, rho)) * (1.0 - 0.7 * k);
        if (vM.w > 0.5) {
            e += flow(h.xz, t, vSt) * k * 0.6;
            float f = vM.y * (0.5 + 0.5 * sin(t * 6.0 - rho * 3.0));
            e += FC * f * (1.0 - smoothstep(2.0, 2.4, rho)) * smoothstep(1.7, 2.05, rho) * 1.2;
        }
    } else {
        // стенки полости: рёбра, темнее вглубь; к ядру светлее его цветом
        vec3 h = q + r * tw;
        float d = clamp(floor(-h.y / CAV * 6.0) / 6.0, 0.0, 1.0);
        float rib = step(0.55, fract(atan(h.z, h.x) * 16.0 / 6.2832));
        s = mix(vec3(0.30, 0.34, 0.36), vec3(0.22, 0.25, 0.27), rib) * (1.0 - 0.5 * d);
        e = vCore * 0.25 * d;
    }
}

void main() {
    float t = uT + vM.z;
    vec3 o = vec3(vP.x, 0.0, vP.y);
    vec3 v = normalize(o - vCam);
    if (v.y > -1.0e-4) {
        v = normalize(vec3(v.x, -1.0e-4, v.z)); // камера не выше плиты: такой излучатель не рисуется, это только защита от деления
    }
    // купол: ближняя точка сферы с центром (0, −RS, 0), если она на шапке (выше края)
    float tDome = 1.0e9;
    vec3 oc = o + vec3(0.0, RS, 0.0);
    float b = dot(oc, v), c = dot(oc, oc) - RS * RS;
    float disc = b * b - c;
    if (disc > 0.0) {
        float t0 = max(-b - sqrt(disc), 0.0);
        if (v.y * t0 > -SAG) {
            tDome = t0;
        }
    }
    float tLim = min(tDome, BOT / -v.y);
    // стенки выемки: шаг по клеткам текселя, пока луч не выйдет из выемки или не дойдёт до купола или дна
    vec2 p = vP * 4.0, dir = v.xz * 4.0;
    vec2 cell = floor(p);
    vec2 stp = vec2(dir.x < 0.0 ? -1.0 : 1.0, dir.y < 0.0 ? -1.0 : 1.0);
    vec2 inv = 1.0 / max(abs(dir), vec2(1.0e-6));
    vec2 tMax = (cell + max(stp, 0.0) - p) * stp * inv;
    float tWall = 1.0e9;
    float wallX = 0.0;
    if (!inHole(cell)) {
        tWall = 0.0; // точка на самой кромке выемки (погрешность): верх стенки
        wallX = abs(p.x) > abs(p.y) ? 1.0 : 0.0;
    } else {
        for (int i = 0; i < 40; i++) {
            float tn = min(tMax.x, tMax.y);
            if (tn >= tLim) {
                break;
            }
            vec2 ax = tMax.x < tMax.y ? vec2(1.0, 0.0) : vec2(0.0, 1.0);
            cell += stp * ax;
            tMax += inv * ax;
            if (!inHole(cell)) {
                tWall = tn;
                wallX = ax.x;
                break;
            }
        }
    }
    vec3 s, e;
    if (tWall < tLim) {
        // стенка: цвет шва корпуса, затенение граней как у блоков (вдоль x — 0,6, вдоль z — 0,8)
        s = vec3(0.753, 0.784, 0.788) * (wallX > 0.5 ? 0.6 : 0.8);
        e = vec3(0.0);
    } else if (tDome > 1.0e8) {
        // дно выемки вокруг купола: в тени стенок
        s = vec3(0.753, 0.784, 0.788) * 0.7;
        e = vec3(0.0);
    } else {
        vec3 h = o + v * tDome;
        vec3 n = normalize(h + vec3(0.0, RS, 0.0));
        vec3 sr, er, sg, eg, sb, eb;
        inside(h, refract(v, n, 1.0 / 1.50), t, sr, er);
        inside(h, refract(v, n, 1.0 / 1.52), t, sg, eg);
        inside(h, refract(v, n, 1.0 / 1.54), t, sb, eb);
        float fr = 0.04 + 0.6 * pow(1.0 - abs(dot(v, n)), 5.0);
        float sp = pow(max(dot(reflect(v, n), normalize(vec3(0.35, 0.8, 0.45))), 0.0), 90.0) * 0.55;
        vec3 tint = vec3(0.92, 1.0, 1.0) * (1.0 - fr);
        s = vec3(sr.r, sg.g, sb.b) * tint + vec3(0.55, 0.60, 0.62) * fr + sp;
        e = vec3(er.r, eg.g, eb.b) * tint + FC * vM.y * 0.08 * (0.6 + 0.4 * sin(t * 6.0));
    }
    // прозрачность «освещаемого»: 1 в выемке, 0 вокруг — по ней отрисовщик обрезает грань ровно по ступеням выемки
    // (сетка ячейки кратна сетке текселя, граница приходится между точками ячейки)
    float inA = inHole(floor(vP * 4.0)) ? 1.0 : 0.0;
    gl_FragColor = vM.w > 0.5 ? vec4(e * vM.x * inA, 1.0) : vec4(s, inA);
}
