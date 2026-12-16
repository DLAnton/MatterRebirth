package dlx.matterrebirth.client;

import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLContext;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 5н-Т: цвет и сдвиг вершин спокойного поля удержания считает видеокарта. Формула — FieldShell.shade и рябь
 * FieldShell.rippleRange без кромок (формирование, срыв, отпускание и деструктор считает процессор, как раньше).
 *
 * Способ — transform feedback: своя программа из одного вершинного шейдера считает для каждой вершины каждой грани
 * место и цвет и пишет их в буфер видеокарты, ничего не рисуя (растеризация выключена). Потом оболочка рисуется из
 * этого буфера ПРЕЖНИМ путём — места и цвета вершин по 16 байт, как у BufferBuilder, через программу шейдерпака или
 * обычную отрисовку. Поэтому вид тот же: в кадр идут те же числа, только посчитаны они не в Java. Своей программой
 * прямо в кадр шейдерпака рисовать нельзя: пак по-своему кодирует цвет в своих буферах.
 *
 * Поля всех машин кадра считаются одной пачкой (flush) — программа шейдерпака снимается и возвращается один раз.
 * Любая ошибка — путь выключается до перезапуска игры, поле считает процессор.
 */
@SideOnly(Side.CLIENT)
final class FieldGpu {

    private FieldGpu() {
    }

    /** Для сравнения в /mrtest load: false — поле считает процессор. */
    static volatile boolean enabled = true;

    private static final int MAX_JOBS = 64, HITS = FieldShell.HIT_MAX;

    private static final class Gpu {
        int vao, vbo, verts;
    }

    private static final class Job {
        FieldShell s;
        float cx, cy, cz, r, g, b, op, time;
        int hits, buf;
        boolean disp;
        final FloatBuffer ha = BufferUtils.createFloatBuffer(HITS * 4), hb = BufferUtils.createFloatBuffer(HITS * 4), hc = BufferUtils.createFloatBuffer(HITS * 4);
    }

    private static final Map<FieldShell, Gpu> GPU = new IdentityHashMap<>();
    private static final Job[] JOBS = new Job[MAX_JOBS];
    private static final int[] BUF = new int[MAX_JOBS], BUF_CAP = new int[MAX_JOBS];
    /** Заданий ждёт расчёта; буферов роздано в этом кадре; кадр, к которому счёт буферов. */
    private static int n, used;
    private static long frame = -1;
    private static boolean failed, capsRead, capsOk;
    private static String reason = "";
    private static int program, uCam, uCol, uTime, uHits, uDisp, uHA, uHB, uHC;

    /** Замер: расчётов и пачек с начала игры, время процессора на пачки (нс). */
    static int dbgJobs, dbgFlushes;
    static long dbgNs;

    static boolean on() {
        if (!enabled || failed) {
            return false;
        }
        if (!capsRead) {
            capsRead = true;
            try {
                capsOk = GLContext.getCapabilities().OpenGL33;
            } catch (Throwable t) {
                capsOk = false;
            }
            if (!capsOk) {
                reason = "no OpenGL 3.3";
            }
        }
        return capsOk;
    }

    static String status() {
        return failed ? "OFF: " + reason : !capsRead ? "not used yet" : !capsOk ? "OFF: " + reason : !enabled ? "switched off for comparison" : program == 0 ? "not used yet" : "ok";
    }

    private static void fail(String why) {
        failed = true;
        reason = why;
        n = 0;
        RenderDebug.always(null, "holding field on the video card is off until the game restarts, the processor computes it: " + why);
    }

    /**
     * Поле машины в этом кадре посчитает видеокарта: камера в координатах оболочки, цвет и яркость, время, удары ряби
     * (rp — числа FieldShell.hitParams, hits ударов), disp — рябь сдвигает модель. Возвращает буфер, из которого поле
     * потом рисовать (draw) после flush, или −1 — не вышло, считать процессором.
     */
    static int add(FieldShell s, float cx, float cy, float cz, FieldShell.Look k, float[] rp, int hits, boolean disp) {
        if (!on() || n >= MAX_JOBS) {
            return -1;
        }
        long f = FieldOrder.frame();
        if (f != frame) {
            frame = f;
            used = 0;
        }
        if (used >= MAX_JOBS) {
            return -1;
        }
        try {
            if (BUF[used] == 0) {
                BUF[used] = GL15.glGenBuffers();
            }
        } catch (Throwable t) {
            fail(t.toString());
            return -1;
        }
        Job j = JOBS[n];
        if (j == null) {
            JOBS[n] = j = new Job();
        }
        j.s = s;
        j.cx = cx;
        j.cy = cy;
        j.cz = cz;
        j.r = k.r;
        j.g = k.g;
        j.b = k.b;
        j.op = k.op;
        j.time = k.time;
        j.disp = disp;
        hits = Math.min(hits, HITS);
        j.hits = hits;
        j.ha.clear();
        j.hb.clear();
        j.hc.clear();
        for (int h = 0; h < hits; h++) {
            int o = h * FieldShell.HIT_PARAMS;
            float coreR = rp[o + 6], reach = rp[o + 7], lo = rp[o + 8];
            j.ha.put(rp[o]).put(rp[o + 1]).put(rp[o + 2]).put(rp[o + 3]); // место удара, радиус кольца
            j.hb.put(rp[o + 4]).put(rp[o + 5]).put(coreR * coreR).put(lo * lo); // сила кольца, сила вспышки, радиус² вспышки, ближний край²
            j.hc.put(reach * reach).put(rp[o + 9]).put(rp[o + 10]).put(0); // дальний край², 1/ширина² кольца, 1/ширина вспышки
        }
        j.ha.flip();
        j.hb.flip();
        j.hc.flip();
        j.buf = used;
        n++;
        used++;
        return BUF[j.buf];
    }

    /** Ждут ли расчёта задания (поле рисовать из буфера можно только после flush). */
    static boolean pending() {
        return n > 0;
    }

    /** Все задания кадра — одной пачкой. false — не вышло: буферы не готовы, рисовать из них нельзя. */
    static boolean flush() {
        if (n == 0) {
            return !failed;
        }
        if (failed) {
            n = 0;
            return false;
        }
        long t0 = System.nanoTime();
        int wasProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int wasVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int wasArray = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        boolean inFeedback = false;
        try {
            if (program == 0) {
                build();
            }
            // буферы и оболочки — до программы: дальше только счёт
            for (int i = 0; i < n; i++) {
                Job j = JOBS[i];
                Gpu g = GPU.get(j.s);
                if (g == null) {
                    GPU.put(j.s, g = upload(j.s));
                }
                int need = g.verts * 16;
                if (BUF_CAP[j.buf] < need) {
                    GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, BUF[j.buf]);
                    GL15.glBufferData(GL15.GL_ARRAY_BUFFER, (long) need, GL15.GL_DYNAMIC_COPY);
                    BUF_CAP[j.buf] = need;
                }
            }
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GL11.glEnable(GL30.GL_RASTERIZER_DISCARD);
            GL20.glUseProgram(program);
            for (int i = 0; i < n; i++) {
                Job j = JOBS[i];
                Gpu g = GPU.get(j.s);
                GL30.glBindVertexArray(g.vao);
                GL20.glUniform3f(uCam, j.cx, j.cy, j.cz);
                GL20.glUniform4f(uCol, j.r, j.g, j.b, j.op);
                GL20.glUniform1f(uTime, j.time);
                GL20.glUniform1f(uDisp, j.disp ? 1 : 0);
                GL20.glUniform1i(uHits, j.hits);
                if (j.hits > 0) {
                    OpenGlHelper.glUniform4(uHA, j.ha);
                    OpenGlHelper.glUniform4(uHB, j.hb);
                    OpenGlHelper.glUniform4(uHC, j.hc);
                }
                GL30.glBindBufferBase(GL30.GL_TRANSFORM_FEEDBACK_BUFFER, 0, BUF[j.buf]);
                GL30.glBeginTransformFeedback(GL11.GL_POINTS);
                inFeedback = true;
                GL11.glDrawArrays(GL11.GL_POINTS, 0, g.verts);
                GL30.glEndTransformFeedback();
                inFeedback = false;
                j.s = null;
            }
            dbgJobs += n;
            dbgFlushes++;
        } catch (Throwable t) {
            fail(t.toString());
        } finally {
            try {
                if (inFeedback) {
                    GL30.glEndTransformFeedback();
                }
                GL30.glBindBufferBase(GL30.GL_TRANSFORM_FEEDBACK_BUFFER, 0, 0);
                GL11.glDisable(GL30.GL_RASTERIZER_DISCARD); // больше никто в кадре его не включает
                // порядок выхода как у линзы: программа (Actinium по ней сам вернёт проход шейдерпака), затем привязки
                GL20.glUseProgram(wasProgram);
                GL30.glBindVertexArray(wasVao);
                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, wasArray);
            } catch (Throwable t) {
                if (!failed) {
                    fail("state was not restored: " + t);
                }
            }
        }
        n = 0;
        dbgNs += System.nanoTime() - t0;
        return !failed;
    }

    /**
     * Оболочка из буфера buf (ответ add; после flush): verts вершин по 16 байт — место (3 числа) и цвет (4 байта), по 4
     * вершины на грань. Тот же вид вызовов, что у неба и чанков Minecraft из буферов видеокарты. Состояние смешивания
     * и прочее ставит вызывающий — как для массивов из памяти.
     */
    static void draw(int buf, int verts) {
        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, buf);
        GlStateManager.glVertexPointer(3, GL11.GL_FLOAT, 16, 0);
        GlStateManager.glEnableClientState(GL11.GL_VERTEX_ARRAY);
        GlStateManager.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, 16, 12);
        GlStateManager.glEnableClientState(GL11.GL_COLOR_ARRAY);
        GlStateManager.glDrawArrays(GL11.GL_QUADS, 0, verts);
        RenderDebug.drew();
        GlStateManager.glDisableClientState(GL11.GL_COLOR_ARRAY);
        GlStateManager.glDisableClientState(GL11.GL_VERTEX_ARRAY);
        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
    }

    /** Вершины граней оболочки для расчёта: место и нормаль, по 4 на грань, в том же порядке, что рисует процессор. */
    private static Gpu upload(FieldShell s) {
        Gpu g = new Gpu();
        g.verts = s.quads.length;
        FloatBuffer st = BufferUtils.createFloatBuffer(g.verts * 6);
        for (int q : s.quads) {
            st.put(s.pos[q * 3]).put(s.pos[q * 3 + 1]).put(s.pos[q * 3 + 2]).put(s.nor[q * 3]).put(s.nor[q * 3 + 1]).put(s.nor[q * 3 + 2]);
        }
        st.flip();
        g.vao = GL30.glGenVertexArrays();
        GL30.glBindVertexArray(g.vao);
        g.vbo = GL15.glGenBuffers();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, g.vbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, st, GL15.GL_STATIC_DRAW);
        GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, 24, 0L);
        GL20.glVertexAttribPointer(1, 3, GL11.GL_FLOAT, false, 24, 12L);
        GL20.glEnableVertexAttribArray(0);
        GL20.glEnableVertexAttribArray(1);
        return g;
    }

    // --- программа ---

    // Формулы — FieldShell.shade (спокойное поле: кайма Френеля, спектр, мелкая рябь по высоте), rippleRange (кольца от
    // ударов), ripForce и dispOf (сдвиг вершины). cosT и expN повторяют таблицы FieldShell.cosTurns и expNeg: 1024 ячейки
    // косинуса без сглаживания и exp(−x) с шагом 1/64 по прямым — чтобы цвет сходился с процессорным до единицы из 255.
    // uHA = (место удара, радиус кольца), uHB = (сила кольца, сила вспышки, радиус² вспышки, ближний край² кольца),
    // uHC = (дальний край², 1/ширина² кольца, 1/ширина вспышки). Цвет — как у процессора: целые 0..255 с отбрасыванием
    // дроби, байты R G B A подряд.
    static final String VS = "#version 330 core\n"
            + "in vec3 aPos;\nin vec3 aNor;\n"
            + "uniform vec3 uCam;\nuniform vec4 uCol;\nuniform float uTime;\nuniform float uDisp;\nuniform int uHits;\n"
            + "uniform vec4 uHA[" + HITS + "];\nuniform vec4 uHB[" + HITS + "];\nuniform vec4 uHC[" + HITS + "];\n"
            + "out vec3 oPos;\nflat out uint oCol;\n"
            + "float cosT(float t){\n float q=floor(t*1024.);\n return cos(6.283185307179586*(q-1024.*floor(q/1024.))/1024.);\n}\n"
            + "float expN(float x){\n if(x>=4.)return 0.;\n float f=x*64.;\n float i=floor(f);\n return mix(exp(-i/64.),exp(-(i+1.)/64.),f-i);\n}\n"
            + "void main(){\n"
            + " float rip=0.;\n"
            + " for(int h=0;h<uHits;h++){\n"
            + "  vec3 d=aPos-uHA[h].xyz;\n  float d2=dot(d,d);\n  float add=0.;\n"
            + "  if(d2>=uHB[h].w&&d2<=uHC[h].x){\n   float e=sqrt(d2)-uHA[h].w;\n   add=expN(e*e*uHC[h].y)*uHB[h].x;\n  }\n"
            + "  if(d2<uHB[h].z)add+=expN(d2*uHC[h].z)*uHB[h].y;\n"
            + "  if(add>.004)rip+=add;\n"
            + " }\n"
            + " float hd=0.;\n"
            + " if(uDisp>.5&&rip>0.){\n  float sv=(1.-expN(rip*.9))*.7;\n  if(sv>0.)hd=1.2*(1.-expN(sv*.5));\n }\n"
            + " vec3 v=uCam-aPos;\n"
            + " float fr=1.-abs(dot(aNor,v))/sqrt(dot(v,v)+1e-9);\n"
            + " float y=aPos.y;\n"
            + " float hue=fr*.7+y*.025+uTime*.04;\n"
            + " vec3 sp=.5+.5*vec3(cosT(hue),cosT(hue+.33),cosT(hue+.67));\n"
            + " float f3=fr*fr*fr;\n float rim=.02+1.15*f3;\n float white=f3*f3*f3*.45;\n"
            + " float wave=.8+.4*(.5+.5*cosT((y*6.+uTime*2.5+fr*4.)*.15915494-.25));\n"
            + " vec3 c=((uCol.rgb+(sp-uCol.rgb)*.55)*rim+white)*wave;\n"
            + " if(rip>0.){\n  float rp=(1.-exp(-rip*.9))*(.3+.4*fr);\n  c+=((uCol.rgb+(sp-uCol.rgb)*.5)*.8+.1)*rp;\n }\n"
            + " vec3 b=min(floor(c*uCol.a*255.),vec3(255.));\n"
            + " oCol=4278190080u|(uint(b.b)<<16)|(uint(b.g)<<8)|uint(b.r);\n"
            + " oPos=aPos+aNor*hd;\n"
            + " gl_Position=vec4(0.,0.,0.,1.);\n}\n";

    private static final String FS = "#version 330 core\nout vec4 c;\nvoid main(){\n c=vec4(0.);\n}\n";

    private static int shader(int type, String src) {
        int sh = GL20.glCreateShader(type);
        GL20.glShaderSource(sh, src);
        GL20.glCompileShader(sh);
        if (GL20.glGetShaderi(sh, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            String log = GL20.glGetShaderInfoLog(sh, 2048);
            GL20.glDeleteShader(sh);
            throw new IllegalStateException((type == GL20.GL_VERTEX_SHADER ? "vertex" : "fragment") + " shader did not compile: " + log.trim());
        }
        return sh;
    }

    private static void build() {
        int v = shader(GL20.GL_VERTEX_SHADER, VS), f;
        try {
            f = shader(GL20.GL_FRAGMENT_SHADER, FS);
        } catch (RuntimeException e) {
            GL20.glDeleteShader(v);
            throw e;
        }
        int p = GL20.glCreateProgram();
        GL20.glAttachShader(p, v);
        GL20.glAttachShader(p, f);
        GL20.glBindAttribLocation(p, 0, "aPos");
        GL20.glBindAttribLocation(p, 1, "aNor");
        GL30.glTransformFeedbackVaryings(p, new CharSequence[]{"oPos", "oCol"}, GL30.GL_INTERLEAVED_ATTRIBS);
        GL20.glLinkProgram(p);
        GL20.glDeleteShader(v);
        GL20.glDeleteShader(f);
        if (GL20.glGetProgrami(p, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
            String log = GL20.glGetProgramInfoLog(p, 2048);
            GL20.glDeleteProgram(p);
            throw new IllegalStateException("program did not link: " + log.trim());
        }
        uCam = GL20.glGetUniformLocation(p, "uCam");
        uCol = GL20.glGetUniformLocation(p, "uCol");
        uTime = GL20.glGetUniformLocation(p, "uTime");
        uDisp = GL20.glGetUniformLocation(p, "uDisp");
        uHits = GL20.glGetUniformLocation(p, "uHits");
        uHA = GL20.glGetUniformLocation(p, "uHA");
        uHB = GL20.glGetUniformLocation(p, "uHB");
        uHC = GL20.glGetUniformLocation(p, "uHC");
        program = p;
        RenderDebug.always(null, "holding field on the video card: program built, uniforms " + uCam + " " + uCol + " " + uTime + " " + uDisp + " " + uHits + " " + uHA + " " + uHB + " " + uHC);
    }

    // --- сверка с процессором (/mrtest load) ---

    private static ByteBuffer back;

    /**
     * Сверка: буфер buf (ответ add; после flush) с тем, что посчитал процессор — места вершин at (по 3 числа на вершину
     * оболочки) и цвета vcol (как кладёт FieldShell.shade). Читает буфер с видеокарты (медленно — только для теста).
     */
    static String check(FieldShell s, int buf, float[] at, int[] vcol) {
        try {
            int verts = s.quads.length, bytes = verts * 16;
            if (back == null || back.capacity() < bytes) {
                back = BufferUtils.createByteBuffer(bytes);
            }
            back.clear();
            back.limit(bytes);
            int wasArray = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, buf);
            GL15.glGetBufferSubData(GL15.GL_ARRAY_BUFFER, 0L, back);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, wasArray);
            int worst = 0, differ = 0, lit = 0;
            float far = 0;
            for (int i = 0; i < verts; i++) {
                int q = s.quads[i], o = i * 16;
                for (int a = 0; a < 3; a++) {
                    far = Math.max(far, Math.abs(back.getFloat(o + a * 4) - at[q * 3 + a]));
                }
                int c = vcol[q], d = 0;
                for (int ch = 0; ch < 4; ch++) {
                    d = Math.max(d, Math.abs((back.get(o + 12 + ch) & 255) - (c >> ch * 8 & 255)));
                }
                worst = Math.max(worst, d);
                if (d > 0) {
                    differ++;
                }
                if ((c & 0xFFFFFF) != 0) {
                    lit++;
                }
            }
            return String.format(Locale.ROOT, "%d vertices (%d lit): colour differs from the processor's by at most %d of 255 (%d vertices differ), place by at most %.5f px", verts, lit, worst, differ, far);
        } catch (Throwable t) {
            return "check failed: " + t;
        }
    }
}
