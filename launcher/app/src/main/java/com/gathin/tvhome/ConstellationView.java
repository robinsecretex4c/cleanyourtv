package com.gathin.tvhome;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.SystemClock;
import android.view.TextureView;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Random;

/**
 * La constellation du Compagnon, en OpenGL ES 2.0 sur un TextureView transparent (posé dans la carte de verre,
 * au-dessus de la vidéo de fond). Un réseau de fibres en 3D dans un décor de schéma (sphère en fil de fer, plan
 * gradué, anneaux, spirales, courbes), une caméra qui tourne et change de plan, et quatre états :
 * repos (respire et tourne), écoute (ondes depuis le cœur), réflexion (des fils sortent du réseau et tissent un
 * œil, avec un viseur), parole (le réseau s'illumine au rythme de la voix ; pas de bouche).
 *
 * Tout est calculé sur le fil de rendu, 30 images/s au plus ; pause() arrête le fil quand l'accueil n'est plus
 * au premier plan. Aucun texte n'est dessiné.
 */
final class ConstellationView extends TextureView implements TextureView.SurfaceTextureListener {
    static final int IDLE = 0, LISTEN = 1, THINK = 2, SPEAK = 3;

    private volatile int mode = IDLE;
    private volatile boolean paused;
    private volatile long wordAt;
    private volatile int width, height;
    private RenderThread thread;
    private final int nodeCount;
    final float[] fps = new float[1];

    ConstellationView(Context ctx, int nodeCount) {
        super(ctx);
        this.nodeCount = nodeCount;
        setOpaque(false);
        setSurfaceTextureListener(this);
        setFocusable(false);
    }

    void setMode(int m) { mode = m; }

    /** The listener's voice (SpeechRecognizer.onRmsChanged, in dB): each rise sends a magenta wave outwards. */
    private volatile float micDb;
    private volatile long micAt;
    void setVoiceLevel(float rmsDb) { micDb = rmsDb; micAt = SystemClock.uptimeMillis(); }

    /** Projected nodes for the texts' fibres: x, y, depth for ANCHORS nodes (view coordinates), and the camera. */
    static final int ANCHORS = 16;
    private final float[] published = new float[ANCHORS * 3 + 3];
    private volatile boolean hasAnchors;
    /** Copies the latest nodes into out (ANCHORS * 3 + 3: then yaw, dive 0..1, diving 0/1); false before the first frame. */
    boolean anchors(float[] out) {
        if (!hasAnchors) return false;
        synchronized (published) { System.arraycopy(published, 0, out, 0, published.length); }
        return true;
    }

    /**
     * The part of the view the constellation lives in (the card, while the view itself stays full size so its
     * surface never has to be made again): it is centred and sized on this rectangle. Empty = the whole view.
     * fast: while the card grows or shrinks, frames at 60/s instead of 30/s.
     */
    private volatile float frameL, frameT, frameR, frameB;
    private volatile long fastUntil;
    void setFrame(float l, float t, float r, float b, long fastMs) {
        frameL = l; frameT = t; frameR = r; frameB = b;
        if (fastMs > 0) fastUntil = SystemClock.uptimeMillis() + fastMs;
    }
    /** A word is being spoken now (TextToSpeech onRangeStart): a flash runs through the network. */
    void onWord() { wordAt = SystemClock.uptimeMillis(); }
    void pause() { paused = true; }
    void resume() {
        paused = false;
        RenderThread t = thread;
        if (t != null) synchronized (t) { t.notifyAll(); }
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
        width = w; height = h;
        thread = new RenderThread(st);
        thread.start();
    }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) { width = w; height = h; }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        RenderThread t = thread;
        thread = null;
        if (t != null) {
            t.quit = true;
            synchronized (t) { t.notifyAll(); }
            try { t.join(1500); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        return true;
    }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture st) {}

    // ------------------------------------------------------------------ rendering thread

    private final class RenderThread extends Thread {
        private final SurfaceTexture st;
        volatile boolean quit;
        RenderThread(SurfaceTexture st) { super("constellation"); this.st = st; }

        @Override public void run() {
            EGLDisplay dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            int[] v = new int[2];
            if (!EGL14.eglInitialize(dpy, v, 0, v, 1)) return;
            int[] attrs = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_NONE};
            EGLConfig[] cfg = new EGLConfig[1];
            int[] n = new int[1];
            if (!EGL14.eglChooseConfig(dpy, attrs, 0, cfg, 0, 1, n, 0) || n[0] == 0) { EGL14.eglTerminate(dpy); return; }
            EGLContext ctx = EGL14.eglCreateContext(dpy, cfg[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
            EGLSurface surf = EGL14.eglCreateWindowSurface(dpy, cfg[0], st, new int[]{EGL14.EGL_NONE}, 0);
            if (ctx == EGL14.EGL_NO_CONTEXT || surf == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) {
                EGL14.eglTerminate(dpy);
                return;
            }
            Scene scene = new Scene(nodeCount);
            long last = SystemClock.uptimeMillis(), fpsT = last, propT = 0;
            int forced = -1;
            int frames = 0;
            while (!quit) {
                if (paused) {
                    synchronized (this) {
                        while (paused && !quit) {
                            try { wait(); } catch (InterruptedException e) { quit = true; }
                        }
                    }
                    last = SystemClock.uptimeMillis();
                    continue;
                }
                long now = SystemClock.uptimeMillis();
                float dt = Math.min(0.05f, (now - last) / 1000f);
                last = now;
                if (now - propT > 1000) { propT = now; forced = debugMode(); scene.forceDive = debugDive(); }   // adb: setprop debug.compagnon.mode 0..3, to test the states
                scene.setFrame(frameL, frameT, frameR, frameB);
                scene.mic = now - micAt < 700 ? clamp((micDb + 2f) / 10f, 0, 1) : -1;
                if (forced == LISTEN && scene.mic < 0) scene.mic = 0.85f * voice(scene.t);   // test (adb): a voice that talks
                scene.frame(dt, forced >= 0 ? forced : mode, now - wordAt < 220, width, height);
                synchronized (published) { scene.publish(published); }
                hasAnchors = true;
                EGL14.eglSwapBuffers(dpy, surf);
                frames++;
                if (now - fpsT >= 5000) {
                    fps[0] = frames * 1000f / (now - fpsT); frames = 0; fpsT = now;
                    android.util.Log.i("Constellation", String.format(java.util.Locale.ROOT, "%.1f fps", fps[0]));
                }
                long spent = SystemClock.uptimeMillis() - now;
                int budget = now < fastUntil ? 16 : 33;
                if (spent < budget) SystemClock.sleep(budget - spent);
            }
            scene.release();
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            EGL14.eglDestroySurface(dpy, surf);
            EGL14.eglDestroyContext(dpy, ctx);
            EGL14.eglTerminate(dpy);
        }
    }

    /** adb: setprop debug.compagnon.dive 1 (dive now) / 0 (back out) / "" (on its own): to test the dives. */
    private static int debugDive() {
        try {
            Object o = Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, "debug.compagnon.dive");
            String v = o == null ? "" : o.toString().trim();
            return v.isEmpty() ? -1 : Integer.parseInt(v);
        } catch (Exception e) {
            return -1;
        }
    }

    private static int debugMode() {
        try {
            Object v = Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, "debug.compagnon.mode");
            String s = v == null ? "" : v.toString().trim();
            return s.length() == 1 && s.charAt(0) >= '0' && s.charAt(0) <= '3' ? s.charAt(0) - '0' : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    // ------------------------------------------------------------------ the scene

    private static final float[] WHITE = {0.957f, 0.965f, 1f}, MAG = {1f, 0.24f, 0.6f}, ICE = {0.62f, 0.86f, 1f}, PINK = {1f, .48f, .75f};
    private static final float[][] PAL = {WHITE, WHITE, WHITE, MAG, MAG, ICE};

    private static float noise(float x, float s) {
        return (float) (Math.sin(x * 1.7 + s) * .5 + Math.sin(x * 2.9 + s * 1.3) * .3 + Math.sin(x * 5.3 + s * .7) * .2);
    }
    private static float clamp(float v, float a, float b) { return v < a ? a : v > b ? b : v; }
    private static float mix(float a, float b, float k) { return a + (b - a) * k; }
    private static float ease(float t) { return t < .5f ? 2 * t * t : 1 - (float) Math.pow(-2 * t + 2, 2) / 2; }
    /** Simulated voice: syllables and short pauses. */
    private static float voice(float t) {
        float syl = (float) (Math.max(0, Math.sin(t * 9.5)) * (0.55 + 0.45 * Math.sin(t * 2.3)));
        float gap = Math.sin(t * 0.9) > -.7 ? 1 : 0.1f;
        return clamp(syl * gap + 0.08f * (float) Math.sin(t * 31), 0, 1);
    }

    // camera shots per mode: yaw, pitch, zoom, roll, close-up
    private static final float[][][] SHOTS = {
            {{0, .35f, 1, 0, 0}, {1.2f, 1.05f, .9f, .2f, 0}, {-.6f, -.35f, 1.15f, -.12f, 0}, {2.4f, .15f, 1.4f, .05f, 0}},
            {{0, .12f, 1.15f, 0, 0}, {.5f, .5f, 1.25f, .1f, 0}},
            {{0, -.2f, .92f, 0, 0}, {.3f, .1f, 1, -.06f, 1}},
            {{0, .3f, 1.05f, 0, 0}, {-.5f, .6f, 1.2f, .08f, 0}, {.9f, -.2f, .95f, -.05f, 0}}
    };

    private static final class Scene {
        final Random rnd = new Random();
        final int N, K = 150;
        final float[] bx, by, bz, sz, hair, hl, px, py, pk;
        final int[] col;
        final int[] ea, eb;
        final float[] es;
        final int E;
        // shape threads
        final int[] src = new int[K], slot = new int[K];
        final float[] sw = new float[K], sdelay = new float[K], sx = new float[K], sy = new float[K], stx = new float[K], sty = new float[K];
        final boolean[] hasT = new boolean[K];
        int[] sea = new int[0], seb = new int[0];
        // eye
        final float[] ex = new float[K], ey = new float[K];
        final int[] eg = new int[K];
        final float[] eu = new float[K];
        float sac, ri;
        // loose fibres and sparks
        final float[][] loose = new float[24][6];   // a, b, life, dx, dy, seed ; life<0 = free
        final float[][] sparks = new float[48][5];  // shape?, a, b, p, speed ; p<0 = free
        float t, since, wave, flash, cutT = 5, v;
        // « Onde de ta voix » (listening): one magenta wave per rise of the voice, from the core to the edge,
        // stronger and further when louder. vw: radius (<0 = free), strength, reach
        float mic = -1, ml, trough, sinceWave;
        final float[][] vw = new float[10][3];
        float[] rn;
        int state = -1, shot;
        final float[] cam = {0, .35f, 1, 0, 0};
        // dives (idle only): every minute or two the camera goes into the network for ~25 s, and the second
        // ring of fibres and a few mathematical curves (torus knot, rose, spiral) show up inside
        float dive, diveT = 20;
        boolean diveOn;
        int forceDive = -1;
        int[] ea2 = new int[0], eb2 = new int[0];
        // GL
        int lineProg, pointProg, lPos, lCol, pPos, pCol, pSize;
        final FloatBuffer lines, points;
        int lineCount, pointCount;
        float W, H, U, cx, cy, cY, sY, cP, sP, cR, sR;
        /** The card's rectangle in the view (see ConstellationView.setFrame); FW <= 0: the whole view. */
        float FX, FY, FW, FH;
        void setFrame(float l, float t, float r, float b) {
            FX = l; FY = t; FW = r - l; FH = b - t;
        }
        float fw() { return FW > 0 ? FW : W; }
        float fh() { return FH > 0 ? FH : H; }
        float fx() { return FW > 0 ? FX : 0; }
        float fy() { return FH > 0 ? FY : 0; }
        final float[] tmp = new float[3];
        /** How far the camera is from the core (2.67 = outside, as always; less = flying into the network), and
         *  how visible the last projected point is (0 = behind or right against the camera). */
        static final float FAR = 2.6667f;
        float camD = FAR, camX, camY, near = 1;
        float[] nf;
        // idle camera: slow, smooth changes of angle (ease in and out), a pause between two
        float yawA, yawB, pitA, pitB, zoomA = 1, zoomB = 1, moveT, moveDur = 1, holdT = 3;
        boolean idleCam;

        Scene(int n) {
            N = n;
            bx = new float[N]; by = new float[N]; bz = new float[N]; sz = new float[N]; hair = new float[N]; hl = new float[N];
            px = new float[N]; py = new float[N]; pk = new float[N]; col = new int[N]; nf = new float[N]; rn = new float[N];
            for (float[] w : vw) w[0] = -1;
            int[][] shells = {{20, Math.round(N * .12f)}, {55, Math.round(N * .33f)}, {93, 0}};
            shells[2][1] = N - shells[0][1] - shells[1][1];
            int i = 0;
            for (int[] sh : shells) {
                float shell = sh[0] / 100f;
                for (int q = 0; q < sh[1]; q++, i++) {
                    double k = q + 0.5, phi = Math.acos(1 - 2 * k / sh[1]), th = Math.PI * (1 + Math.sqrt(5)) * k + shell * 7;
                    float r = shell * (0.85f + rnd.nextFloat() * 0.27f);
                    bx[i] = (float) (Math.cos(th) * Math.sin(phi)) * r;
                    by[i] = (float) Math.cos(phi) * r * 0.92f;
                    bz[i] = (float) (Math.sin(th) * Math.sin(phi)) * r;
                    col[i] = i % PAL.length; sz[i] = 0.45f + rnd.nextFloat() * 0.65f; hair[i] = rnd.nextFloat() * 7; hl[i] = 0.03f + rnd.nextFloat() * 0.06f;
                }
            }
            for (int q = 0; q < N; q++) rn[q] = (float) Math.sqrt(bx[q] * bx[q] + by[q] * by[q] + bz[q] * bz[q]);
            // 3 nearest neighbours each, plus long fibres from the core
            int max = N * 3 + 16, c = 0, c2 = 0;
            int[] a = new int[max], b = new int[max], a2 = new int[N * 3], b2 = new int[N * 3];
            java.util.HashSet<Long> seen = new java.util.HashSet<>();
            float[] dist = new float[N];
            for (i = 0; i < N; i++) {
                for (int j = 0; j < N; j++) dist[j] = j == i ? Float.MAX_VALUE : sq(bx[i] - bx[j]) + sq(by[i] - by[j]) + sq(bz[i] - bz[j]);
                for (int k = 0; k < 6; k++) {
                    int best = 0;
                    for (int j = 1; j < N; j++) if (dist[j] < dist[best]) best = j;
                    dist[best] = Float.MAX_VALUE;
                    long key = Math.min(i, best) * 100000L + Math.max(i, best);
                    if (!seen.add(key)) continue;
                    if (k < 3) { a[c] = i; b[c] = best; c++; }
                    else if (c2 < a2.length) { a2[c2] = i; b2[c2] = best; c2++; }   // revealed by the dives
                }
            }
            for (int k = 0; k < 16 && c < max; k++) { a[c] = k % shells[0][1]; b[c] = N - 1 - k * 3; c++; }
            E = c; ea = a; eb = b; es = new float[E];
            ea2 = java.util.Arrays.copyOf(a2, c2); eb2 = java.util.Arrays.copyOf(b2, c2);
            for (i = 0; i < E; i++) es[i] = rnd.nextFloat() * 100;
            for (i = 0; i < K; i++) { src[i] = rnd.nextInt(N); slot[i] = -1; }
            for (float[] l : loose) l[2] = -1;
            for (float[] s : sparks) s[3] = -1;
            lines = ByteBuffer.allocateDirect(4 * 6 * 26000).order(ByteOrder.nativeOrder()).asFloatBuffer();
            points = ByteBuffer.allocateDirect(4 * 7 * (N + K + 80)).order(ByteOrder.nativeOrder()).asFloatBuffer();
            lineProg = program(
                    "attribute vec2 p; attribute vec4 c; varying vec4 vc; void main(){ vc=c; gl_Position=vec4(p,0.,1.); }",
                    "precision mediump float; varying vec4 vc; void main(){ gl_FragColor=vc; }");
            lPos = GLES20.glGetAttribLocation(lineProg, "p"); lCol = GLES20.glGetAttribLocation(lineProg, "c");
            pointProg = program(
                    "attribute vec2 p; attribute vec4 c; attribute float s; varying vec4 vc; void main(){ vc=c; gl_PointSize=s; gl_Position=vec4(p,0.,1.); }",
                    "precision mediump float; varying vec4 vc; void main(){ float d=length(gl_PointCoord-vec2(.5))*2.;"
                            + " float k=smoothstep(1.,.0,d)*.35+smoothstep(.45,.0,d); gl_FragColor=vc*k; }");
            pPos = GLES20.glGetAttribLocation(pointProg, "p"); pCol = GLES20.glGetAttribLocation(pointProg, "c"); pSize = GLES20.glGetAttribLocation(pointProg, "s");
        }

        static float sq(float x) { return x * x; }

        static int program(String vs, String fs) {
            int p = GLES20.glCreateProgram();
            GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs));
            GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs));
            GLES20.glLinkProgram(p);
            return p;
        }
        static int shader(int type, String src) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            return s;
        }
        void release() { GLES20.glDeleteProgram(lineProg); GLES20.glDeleteProgram(pointProg); }

        // ---- geometry helpers (pixel space in, clip space out)

        void line(float x0, float y0, float x1, float y1, float[] c, float a) {
            if (a <= 0.004f || lines.remaining() < 12) return;
            a = Math.min(a, 1);
            float a0 = a * fade(x0, y0), a1 = a * fade(x1, y1);
            if (a0 <= 0.004f && a1 <= 0.004f) return;
            lines.put(x0 / W * 2 - 1).put(1 - y0 / H * 2).put(c[0] * a0).put(c[1] * a0).put(c[2] * a0).put(a0 * 0.85f);
            lines.put(x1 / W * 2 - 1).put(1 - y1 / H * 2).put(c[0] * a1).put(c[1] * a1).put(c[2] * a1).put(a1 * 0.85f);
            lineCount += 2;
        }
        void point(float x, float y, float size, float[] c, float a) {
            if (a <= 0.004f || points.remaining() < 7) return;
            a = Math.min(a, 1) * fade(x, y);
            if (a <= 0.004f) return;
            points.put(x / W * 2 - 1).put(1 - y / H * 2).put(c[0] * a).put(c[1] * a).put(c[2] * a).put(a * 0.8f).put(size);
            pointCount++;
        }
        /** 1 inside, melting to 0 towards the frame's edge (an ellipse): the network never shows a cut edge. */
        float fade(float x, float y) {
            float dx = (x - cx) / (fw() * 0.5f), dy = (y - cy) / (fh() * 0.5f);
            float d = (float) Math.sqrt(dx * dx + dy * dy);
            if (d <= 0.72f) return 1;
            if (d >= 1.08f) return 0;
            float k = (d - 0.72f) / 0.36f;
            return 1 - k * k * (3 - 2 * k);
        }

        /** Nodes for the texts' fibres (outer shell, spread round), then the camera's yaw, the dive and its target. */
        void publish(float[] out) {
            int step = Math.max(1, N / ConstellationView.ANCHORS);
            for (int j = 0; j < ConstellationView.ANCHORS; j++) {
                int i = (j * step + step / 2) % N;
                out[3 * j] = px[i]; out[3 * j + 1] = py[i]; out[3 * j + 2] = pk[i] * fade(px[i], py[i]);
            }
            int o = ConstellationView.ANCHORS * 3;
            out[o] = cam[0]; out[o + 1] = ease(clamp(dive, 0, 1)); out[o + 2] = diveOn ? 1 : 0;
        }

        /** A bundle of fibres between two points: quadratic curves that wave and spread apart. */
        void strand(float ax, float ay, float bx2, float by2, float seed, float amp, float a, float[] c, int n) {
            float mx = (ax + bx2) / 2, my = (ay + by2) / 2, dx = bx2 - ax, dy = by2 - ay, L = (float) Math.hypot(dx, dy);
            if (L < 0.5f) return;
            for (int k = 0; k < n; k++) {
                float o = noise(t * (state == IDLE ? 0.3f : 0.8f) + k * 2.1f, seed + k * 13) * amp * L + (k - (n - 1) / 2f) * 1.5f;
                float qx = mx - dy / L * o, qy = my + dx / L * o, alpha = a * (k == 0 ? 1 : 0.5f);
                float lx = ax, ly = ay;
                for (int s = 1; s <= 4; s++) {
                    float u = s / 4f, iu = 1 - u;
                    float x = iu * iu * ax + 2 * iu * u * qx + u * u * bx2, y = iu * iu * ay + 2 * iu * u * qy + u * u * by2;
                    line(lx, ly, x, y, c, alpha);
                    lx = x; ly = y;
                }
            }
        }
        /** World (x,y,z) through the camera; tmp = screen x, y, depth factor. */
        void proj(float x, float y, float z) {
            float X = x * cY + z * sY, Z = -x * sY + z * cY, Y = y * cP - Z * sP;
            Z = y * sP + Z * cP;
            X -= camX; Y -= camY;
            // perspective from a camera at camD in front of the core: the same picture as before at FAR; closer,
            // the network comes up round the camera and what passes behind it fades out
            float depth = camD + Z;
            near = clamp((depth - 0.16f) / 0.5f, 0, 1);
            float k = FAR / Math.max(0.16f, depth), qx = X * k, qy = Y * k;
            k = Math.min(k, 3.2f);
            tmp[0] = cx + (qx * cR - qy * sR) * U;
            tmp[1] = cy + (qx * sR + qy * cR) * U;
            tmp[2] = k;
        }
        float lx0, ly0; boolean pen;
        void polyStart() { pen = false; }
        float nearPrev = 1;
        void polyTo(float x, float y, float z, float[] c, float a) {
            proj(x, y, z);
            if (pen) line(lx0, ly0, tmp[0], tmp[1], c, a * Math.min(near, nearPrev));
            lx0 = tmp[0]; ly0 = tmp[1]; pen = true; nearPrev = near;
        }

        // ---- the eye (screen units, x -1..1)

        void eye(float tt) {
            sac = Math.round(Math.sin(tt * 0.7) * 1.2 + Math.sin(tt * 1.9) * 0.6) * 0.11f;
            float blink = (float) Math.pow(Math.max(0, Math.sin(tt * 0.55)), 60), open = 1 - blink * 0.95f;
            float focus = 0.55f + 0.45f * sq((float) Math.sin(tt * 1.3));
            int nO = Math.round(K * .36f), nO2 = Math.round(K * .14f), nI = Math.round(K * .26f), nP = K - nO - nO2 - nI, i = 0;
            for (int q = 0; q < nO; q++, i++) { double a = q * Math.PI * 2 / nO; float x = (float) Math.cos(a) * 0.84f;
                float h = (float) Math.pow(1 - Math.min(1, sq(x / 0.84f)), 0.85) * 0.37f; ex[i] = x; ey[i] = Math.sin(a) < 0 ? -h * open : h * 0.92f; eg[i] = 0; eu[i] = q / (float) nO; }
            for (int q = 0; q < nO2; q++, i++) { double a = q * Math.PI * 2 / nO2; float x = (float) Math.cos(a) * 0.95f;
                float h = (float) Math.pow(1 - Math.min(1, sq(x / 0.95f)), 0.8) * 0.47f; ex[i] = x; ey[i] = Math.sin(a) < 0 ? -h * open : h * 0.9f; eg[i] = 1; eu[i] = q / (float) nO2; }
            ri = 0.25f * (0.92f + 0.08f * focus);
            float rp = 0.11f * (1.25f - focus * 0.6f);
            for (int q = 0; q < nI; q++, i++) { double a = q * Math.PI * 2 / nI; ex[i] = sac + (float) Math.cos(a) * ri; ey[i] = (float) Math.sin(a) * ri * Math.min(1, open * 1.3f); eg[i] = 2; eu[i] = q / (float) nI; }
            for (int q = 0; q < nP; q++, i++) { double a = q * Math.PI * 2 / nP; ex[i] = sac + (float) Math.cos(a) * rp; ey[i] = (float) Math.sin(a) * rp * Math.min(1, open * 1.4f); eg[i] = 3; eu[i] = q / (float) nP; }
        }
        void eyeEdges() {
            int[] first = new int[4], count = new int[4];
            for (int g = 3; g >= 0; g--) for (int i = 0; i < K; i++) if (eg[i] == g) { if (count[g]++ == 0) first[g] = i; }
            java.util.ArrayList<int[]> e = new java.util.ArrayList<>();
            for (int g = 0; g < 4; g++) for (int q = 0; q < count[g]; q++) e.add(new int[]{first[g] + q, first[g] + (q + 1) % count[g]});
            for (int q = 0; q < count[2]; q++) e.add(new int[]{first[2] + q, first[3] + Math.round(q / (float) count[2] * count[3]) % count[3]});
            for (int q = 0; q < count[0]; q += 3) e.add(new int[]{first[0] + q, first[1] + Math.round(q / (float) count[0] * count[1]) % count[1]});
            for (int q = 0; q < count[0]; q += 4) e.add(new int[]{first[0] + q, first[2] + Math.round(q / (float) count[0] * count[2]) % count[2]});
            // slot -> thread
            int[] threadOf = new int[K];
            for (int i = 0; i < K; i++) if (slot[i] >= 0) threadOf[slot[i]] = i;
            sea = new int[e.size()]; seb = new int[e.size()];
            for (int i = 0; i < e.size(); i++) { sea[i] = threadOf[e.get(i)[0]]; seb[i] = threadOf[e.get(i)[1]]; }
        }
        void enterThink() {
            eye(t);
            // threads sorted by the angle of their source node, slots by their angle: the eye is woven without crossings
            Integer[] th = new Integer[K], sl = new Integer[K];
            for (int i = 0; i < K; i++) { th[i] = i; sl[i] = i; }
            java.util.Arrays.sort(th, (p, q) -> Float.compare((float) Math.atan2(py[src[p]] - cy, px[src[p]] - cx), (float) Math.atan2(py[src[q]] - cy, px[src[q]] - cx)));
            java.util.Arrays.sort(sl, (p, q) -> Float.compare((float) Math.atan2(ey[p], ex[p]), (float) Math.atan2(ey[q], ex[q])));
            for (int m = 0; m < K; m++) { int i = th[m]; slot[i] = sl[m]; sdelay[i] = eu[sl[m]] * 0.8f + (eg[sl[m]] == 3 ? 0.3f : 0) + rnd.nextFloat() * 0.15f; }
            eyeEdges();
        }

        /** The real voice level, smoothed (quick up, slow down); a new wave on each rise (a syllable, a peak). */
        void listenVoice(float dt) {
            float lvl = mic >= 0 ? mic : 0.22f * voice(t);   // no level from the recogniser: soft, regular waves
            ml += (lvl - ml) * Math.min(1, dt * (lvl > ml ? 16 : 4));
            v = ml;
            trough = Math.min(trough, ml);
            sinceWave += dt;
            if (ml > 0.06f && ml - trough > (mic >= 0 ? 0.1f : 0.05f) && sinceWave > 0.13f) {
                for (float[] w : vw) {
                    if (w[0] >= 0) continue;
                    w[0] = 0; w[1] = clamp(0.35f + ml * 0.9f, 0, 1); w[2] = 0.55f + 0.7f * ml;
                    break;
                }
                trough = ml; sinceWave = 0;
            }
        }
        /** How lit a point at radius r (world units) is by the voice waves, 0..~1.5. */
        float voiceGlow(float r, float width) {
            float g = 0;
            for (float[] w : vw) {
                if (w[0] < 0) continue;
                float life = w[0] / w[2], f = (float) Math.pow(1 - life, 1.6) * Math.min(1, w[0] / 0.06f);
                g += (float) Math.exp(-sq(r - w[0]) / width) * w[1] * f;
            }
            return g;
        }

        // ---- one frame

        void frame(float dt, int mode, boolean word, int w, int h) {
            if (w <= 0 || h <= 0) return;
            W = w; H = h;
            if (mode != state) {
                state = mode; since = 0; shot = 0; cutT = 4 + rnd.nextFloat() * 2;
                if (mode == THINK) enterThink();
            }
            t += dt; since += dt;
            v = mode == SPEAK ? voice(t) : 0;
            if (mode == LISTEN) listenVoice(dt); else ml = trough = 0;
            for (float[] vwave : vw) {
                if (vwave[0] < 0) continue;
                vwave[0] += dt * (0.5f + 0.45f * vwave[1]);
                if (vwave[0] > vwave[2]) vwave[0] = -1;
            }
            if (mode == SPEAK && word) v = Math.max(v, 0.9f);
            float[][] shots = SHOTS[mode];
            if (mode == IDLE) {
                idleCamera(dt);
            } else {
                idleCam = false;
            }
            cutT -= dt;
            if (mode != IDLE && cutT <= 0) {
                shot = (shot + 1) % shots.length; cutT = mode == IDLE ? 4 + rnd.nextFloat() * 3 : 3 + rnd.nextFloat() * 2; flash = 1;
                float[] s = shots[shot]; cam[0] = s[0] + t * 0.08f; cam[1] = s[1]; cam[2] = s[2] * 0.9f; cam[3] = s[3];
            }
            if (mode == IDLE) {
                diveT -= dt;
                if (diveT <= 0) { diveOn = !diveOn; diveT = diveOn ? 22 + rnd.nextFloat() * 10 : 70 + rnd.nextFloat() * 60; }
            } else if (diveOn) {
                diveOn = false; diveT = 40;
            }
            if (forceDive >= 0 && (forceDive == 1) != diveOn) { diveOn = forceDive == 1; diveT = diveOn ? 30 : 90; }
            // into the network in about 10 s, out again the same way
            dive = clamp(dive + (diveOn ? dt : -dt) / 10f, 0, 1);
            float dvv = ease(dive);
            camD = mix(FAR, 0.42f, dvv);
            camX = 0.14f * dvv; camY = -0.08f * dvv;   // beside the core, between the nodes
            float[] s = shots[shot];
            if (mode != IDLE) {
                float k = Math.min(1, dt * 1.4f), spin = mode == LISTEN ? .05f : mode == THINK ? .16f : .1f;
                cam[0] = mix(cam[0], s[0] + t * spin, k); cam[1] = mix(cam[1], s[1], k);
                cam[2] = mix(cam[2], s[2] + v * 0.05f, k * 0.8f); cam[3] = mix(cam[3], s[3], k); cam[4] = mix(cam[4], s[4], k);
            }
            flash = Math.max(0, flash - dt * 3);
            if (mode == LISTEN || mode == SPEAK) { wave += dt * (mode == SPEAK ? 1.4f : 0.9f); if (wave > 1.4f) wave = 0; }
            for (int i = 0; i < K; i++) {
                float want = mode == THINK && slot[i] >= 0 && since > sdelay[i] ? 1 : 0;
                sw[i] += (want - sw[i]) * Math.min(1, dt * (want > 0 ? 2.6f : 2f));
            }
            if (rnd.nextFloat() < dt * (mode == IDLE ? 2 : mode == LISTEN ? .7f : 1.2f)) spawnLoose();
            float rate = mode == IDLE ? 3 : mode == LISTEN ? 6 : mode == THINK ? 16 : 8 + v * 26;
            if (rnd.nextFloat() < dt * rate) spawnSpark(mode == THINK && sea.length > 0 && rnd.nextFloat() < .6f);
            for (float[] l : loose) if (l[2] >= 0 && (l[2] += dt) > 3.2f) l[2] = -1;
            for (float[] p : sparks) if (p[3] >= 0 && (p[3] += dt * p[4]) >= 1) p[3] = -1;
            build(mode);
            draw();
        }
        /**
         * At rest (home widget, night screen): the camera only changes its angle now and then, slowly and
         * smoothly (eased in and out over 9 to 14 s, then a pause of 4 to 8 s); no cuts, no shaking. While it
         * is inside the network it holds still and only drifts.
         */
        void idleCamera(float dt) {
            if (!idleCam) {   // just came back to rest: start from where the camera is
                idleCam = true;
                yawA = yawB = cam[0]; pitA = pitB = cam[1]; zoomA = zoomB = cam[2];
                moveT = moveDur = 1; holdT = 2;
            }
            if (moveT < moveDur) {
                moveT = Math.min(moveDur, moveT + dt);
            } else if (!diveOn && (holdT -= dt) <= 0) {
                yawA = yawB; pitA = pitB; zoomA = zoomB;
                yawB = yawA + (rnd.nextBoolean() ? 1 : -1) * (0.45f + rnd.nextFloat() * 0.6f);
                pitB = -0.12f + rnd.nextFloat() * 0.6f;
                zoomB = 0.96f + rnd.nextFloat() * 0.14f;
                moveT = 0; moveDur = 9 + rnd.nextFloat() * 5; holdT = 4 + rnd.nextFloat() * 4;
            }
            float k = moveT / moveDur;
            k = k * k * k * (k * (k * 6 - 15) + 10);   // smootherstep: no jolt at either end
            cam[0] = mix(yawA, yawB, k) + (diveOn ? 0 : 0);
            cam[1] = mix(pitA, pitB, k);
            cam[2] = mix(zoomA, zoomB, k);
            cam[3] = mix(cam[3], 0, Math.min(1, dt));
            cam[4] = mix(cam[4], 0, Math.min(1, dt));
            flash = 0;
        }

        /** Inside the network: the second ring of fibres, and slow mathematical curves through the core. */
        void dive(float dv, float baseA) {
            for (int e = 0; e < ea2.length; e++) {
                int a = ea2[e], b = eb2[e];
                float depth = (pk[a] + pk[b]) / 2;
                strand(px[a], py[a], px[b], py[b], e * 3.7f, 0.05f, baseA * 0.75f * dv * (0.4f + 0.6f * Math.min(depth, 1.6f)) * Math.min(nf[a], nf[b]), e % 3 == 0 ? MAG : e % 3 == 1 ? ICE : WHITE, 1);
            }
            float rot = t * 0.07f;
            // torus knot (2, 3)
            float lx = 0, ly = 0;
            for (int i = 0; i <= 150; i++) {
                double u = i / 150.0 * Math.PI * 2;
                float r = 0.42f + 0.14f * (float) Math.cos(3 * u);
                float x = r * (float) Math.cos(2 * u + rot), z = r * (float) Math.sin(2 * u + rot), y = 0.16f * (float) Math.sin(3 * u);
                proj(x, y, z);
                if (i > 0) line(lx, ly, tmp[0], tmp[1], ICE, 0.32f * dv * Math.min(tmp[2], 1.5f) * near);
                lx = tmp[0]; ly = tmp[1];
            }
            // a rose of seven petals, tilted
            for (int i = 0; i <= 180; i++) {
                double u = i / 180.0 * Math.PI * 2;
                float r = 0.16f + 0.4f * (float) Math.abs(Math.cos(3.5 * u + t * 0.05f));
                float x = r * (float) Math.cos(u - rot), y = r * (float) Math.sin(u - rot) * 0.35f, z = r * (float) Math.sin(u - rot) * 0.9f;
                proj(x, y, z);
                if (i > 0) line(lx, ly, tmp[0], tmp[1], MAG, 0.24f * dv * Math.min(tmp[2], 1.5f) * near);
                lx = tmp[0]; ly = tmp[1];
            }
            // golden spiral out of the core
            for (int i = 0; i <= 120; i++) {
                float u = i / 120f, ang = u * 12.5f + rot * 2, r = 0.03f + 0.62f * u * u;
                proj(r * (float) Math.cos(ang), (u - 0.5f) * 0.25f, r * (float) Math.sin(ang));
                if (i > 0) line(lx, ly, tmp[0], tmp[1], WHITE, 0.2f * dv * (1 - u * 0.6f) * Math.min(tmp[2], 1.5f) * near);
                lx = tmp[0]; ly = tmp[1];
            }
        }

        void spawnLoose() {
            for (float[] l : loose) if (l[2] < 0) { int e = rnd.nextInt(E); l[0] = ea[e]; l[1] = eb[e]; l[2] = 0; l[3] = rnd.nextFloat() * .5f - .25f; l[4] = -.05f - rnd.nextFloat() * .25f; l[5] = rnd.nextFloat() * 100; return; }
        }
        void spawnSpark(boolean shape) {
            for (float[] p : sparks) if (p[3] < 0) {
                if (shape) { int e = rnd.nextInt(sea.length); p[0] = 1; p[1] = sea[e]; p[2] = seb[e]; }
                else { int e = rnd.nextInt(E); p[0] = 0; p[1] = ea[e]; p[2] = eb[e]; }
                p[3] = 0; p[4] = 0.6f + rnd.nextFloat(); return;
            }
        }

        void build(int mode) {
            lines.clear(); points.clear(); lineCount = 0; pointCount = 0;
            float close = cam[4];
            // a wide card (unfolded while talking): the camera steps back a little to keep the whole network in
            float wide = clamp((fw() / fh() - 0.65f) / 1.2f, 0, 1);
            float dv = ease(clamp(dive, 0, 1));
            U = Math.min(fw(), fh()) * 0.44f * (1 - 0.22f * wide) * cam[2] * (1 + close * 0.55f);
            cx = fx() + fw() / 2; cy = fy() + fh() / 2;
            cY = (float) Math.cos(cam[0]); sY = (float) Math.sin(cam[0]); cP = (float) Math.cos(cam[1]); sP = (float) Math.sin(cam[1]);
            cR = (float) Math.cos(cam[3]); sR = (float) Math.sin(cam[3]);
            float breathe = 1 + 0.03f * (float) Math.sin(t * 1.1) + (mode == LISTEN ? -0.1f + v * 0.06f : 0) + (mode == SPEAK ? v * 0.04f : 0);
            boolean waves = mode == LISTEN || mode == SPEAK;
            for (int i = 0; i < N; i++) {
                float x = bx[i] * breathe, y = by[i] * breathe, z = bz[i] * breathe;
                if (waves) {
                    float r = (float) Math.sqrt(x * x + y * y + z * z) + 1e-4f, push = mode == SPEAK
                            ? (float) Math.exp(-sq(r - wave) / 0.012f) * (0.05f + v * 0.06f)
                            : voiceGlow(rn[i], 0.008f) * 0.035f;
                    x += x / r * push; y += y / r * push; z += z / r * push;
                    x += noise(t * 6, bx[i] * 9) * v * 0.015f; y += noise(t * 6, by[i] * 9) * v * 0.015f;
                }
                proj(x, y, z); px[i] = tmp[0]; py[i] = tmp[1]; pk[i] = tmp[2]; nf[i] = near;
            }
            float SU = Math.min(U * (0.78f + close * 0.35f) / (1 + close * 0.55f) * (1 + close * 0.4f), fw() * 0.43f);
            if (mode == THINK) eye(t);
            float active = 0;
            for (int i = 0; i < K; i++) {
                if (mode == THINK && slot[i] >= 0) { stx[i] = cx + ex[slot[i]] * SU; sty[i] = cy + ey[slot[i]] * SU; hasT[i] = true; }
                float e = ease(clamp(sw[i], 0, 1));
                sx[i] = hasT[i] ? mix(px[src[i]], stx[i], e) : px[src[i]];
                sy[i] = hasT[i] ? mix(py[src[i]], sty[i], e) : py[src[i]];
                active += sw[i];
            }
            active /= K;
            decor(mode, active, SU);
            // network fibres, with depth: far = paler
            float baseA = ((mode == IDLE ? .24f : mode == LISTEN ? .3f : mode == THINK ? .17f : .24f) + v * 0.18f) * (1 - active * 0.35f) + flash * 0.15f;
            int strands = 2;
            for (int e = 0; e < E; e++) {
                int a = ea[e], b = eb[e];
                float depth = (pk[a] + pk[b]) / 2, blur = clamp((1.05f - depth) * 3, 0, 1);
                float al = baseA * (0.45f + 0.55f * Math.min(depth, 1.6f)) * (1 - blur * 0.45f) * Math.min(nf[a], nf[b]);
                float g = 0;
                if (mode == SPEAK) {
                    float r = (rn[a] + rn[b]) / 2;
                    al += (float) Math.exp(-sq(r - wave) / 0.02f) * (0.3f + v * 0.5f);
                } else if (mode == LISTEN) {
                    g = voiceGlow((rn[a] + rn[b]) / 2, 0.016f) * 1.3f;
                }
                strand(px[a], py[a], px[b], py[b], es[e], (mode == IDLE ? 0.035f : 0.06f) + active * (1 - active) * 1.2f, al, PAL[col[a]], blur > .6f ? 1 : strands);
                // the wave runs along the fibre in magenta, then the fibre falls back to its colour
                if (g > 0.03f) strand(px[a], py[a], px[b], py[b], es[e] + 3, 0.03f, Math.min(0.95f, g * 0.9f) * Math.min(nf[a], nf[b]), MAG, 1);
            }
            if (dv > 0.02f) dive(dv, baseA);
            // the eye's threads
            for (int e = 0; e < sea.length; e++) {
                int a = sea[e], b = seb[e];
                float w = Math.min(sw[a], sw[b]);
                if (w < 0.02f) continue;
                float[] c = PAL[col[src[a]]];
                strand(sx[a], sy[a], sx[b], sy[b], a * 7.3f, 0.03f + 4 * w * (1 - w) * 0.6f, (0.7f + 0.15f * (float) Math.sin(t * 3)) * w, c == MAG ? PINK : c, 2);
            }
            // threads leaving the network while the eye is woven
            for (int i = 0; i < K; i += 2) {
                float w = clamp(sw[i], 0, 1), f = 4 * w * (1 - w);
                if (f < 0.05f) continue;
                float ax = px[src[i]], ay = py[src[i]], c1x = ax + noise(t, i) * 40, c1y = ay - 30, c2x = sx[i], c2y = sy[i] + 30, lx = ax, ly = ay;
                for (int q = 1; q <= 6; q++) { float u = q / 6f, iu = 1 - u;
                    float x = iu * iu * iu * ax + 3 * iu * iu * u * c1x + 3 * iu * u * u * c2x + u * u * u * sx[i];
                    float y = iu * iu * iu * ay + 3 * iu * iu * u * c1y + 3 * iu * u * u * c2y + u * u * u * sy[i];
                    line(lx, ly, x, y, PAL[col[src[i]]], 0.35f * f); lx = x; ly = y; }
            }
            // loose fibres drifting off
            for (float[] l : loose) {
                if (l[2] < 0) continue;
                int a = (int) l[0], b = (int) l[1];
                float kk = l[2] / 3.2f, off = ease(Math.min(1, kk * 1.4f)), ox = l[3] * U * off, oy = l[4] * U * off;
                strand(px[a] + ox * 0.4f, py[a] + oy * 0.4f, px[b] + ox * 0.6f, py[b] + oy * 0.6f, l[5], 0.4f, 0.5f * (float) Math.sin(Math.PI * kk), PAL[col[a]], 1);
            }
            // filaments
            for (int i = 0; i < N; i++) {
                float a = hair[i] + noise(t * (mode == IDLE ? 0.2f : 0.6f), bx[i] * 30) * 0.8f, L = hl[i] * U * Math.min(pk[i], 1.6f) * (1 + (waves ? v : 0));
                line(px[i], py[i], px[i] + (float) Math.cos(a) * L, py[i] + (float) Math.sin(a) * L, PAL[col[i]], 0.24f * Math.min(pk[i], 1.4f) * nf[i]);
            }
            // nodes
            for (int i = 0; i < N; i++) {
                float blur = clamp((1.05f - pk[i]) * 3, 0, 1), r = (sz[i] + (mode == SPEAK ? v * 0.8f : 0)) * Math.min(pk[i], 2.2f) * 2.6f * (1 + blur * 1.6f);
                float a = clamp((0.35f + 0.65f * pk[i] * (0.6f + 0.4f * (float) Math.sin(t * 2 + bx[i] * 20))) * (1 - blur * 0.55f) * (1 - active * 0.3f), 0, 1);
                point(px[i], py[i], r * 3, PAL[col[i]], a * nf[i]);
                if (mode == LISTEN) {
                    float g = voiceGlow(rn[i], 0.008f);
                    if (g > 0.04f) point(px[i], py[i], r * 3 * (1.6f + g), MAG, Math.min(0.9f, g * 0.8f) * nf[i]);
                }
            }
            for (int i = 0; i < K; i++) if (sw[i] > 0.05f) point(sx[i], sy[i], 6, PAL[col[src[i]]], sw[i]);
            for (float[] p : sparks) {
                if (p[3] < 0) continue;
                int a = (int) p[1], b = (int) p[2];
                float ax = p[0] > 0 ? sx[a] : px[a], ay = p[0] > 0 ? sy[a] : py[a], bx2 = p[0] > 0 ? sx[b] : px[b], by2 = p[0] > 0 ? sy[b] : py[b];
                float al = (float) Math.sin(Math.PI * p[3]) * Math.min(nf[a], nf[b]);
                point(mix(ax, bx2, p[3]), mix(ay, by2, p[3]), 16, ICE, al * 0.6f);
                point(mix(ax, bx2, p[3]), mix(ay, by2, p[3]), 6, WHITE, al);
            }
            // the core, which pulses with the voice
            float core = (1 - active) * (mode == THINK ? 0.6f : 1) * (1 - 0.75f * ease(dive));
            if (core > 0.02f) { proj(0, 0, 0); float r = U * (0.07f + v * 0.07f + 0.01f * (float) Math.sin(t * 2));
                point(tmp[0], tmp[1], r * 6, ICE, 0.5f * core); point(tmp[0], tmp[1], r * 2.4f, WHITE, 0.95f * core); }
            if (flash > 0) line(fx(), fy() + fh() * (1 - flash), fx() + fw(), fy() + fh() * (1 - flash), WHITE, flash * 0.8f);
        }

        /** The diagram around the network: wire sphere, graded plane, rings, angle, spirals, curves, scope, sight. */
        void decor(int mode, float active, float SU) {
            float A = 0.13f * (1 - active * 0.4f);
            float R = 1.12f;
            for (int m = 0; m < 10; m++) { double ph = m / 10.0 * Math.PI; polyStart();
                for (int i = 0; i <= 24; i++) { double a = i / 24.0 * Math.PI * 2; polyTo((float) (Math.cos(a) * Math.cos(ph)) * R, (float) Math.sin(a) * R, (float) (Math.cos(a) * Math.sin(ph)) * R, ICE, A * 0.6f); } }
            for (int p = 1; p < 6; p++) { double la = (p / 6.0 - 0.5) * Math.PI; polyStart();
                for (int i = 0; i <= 32; i++) { double a = i / 32.0 * Math.PI * 2; polyTo((float) (Math.cos(a) * Math.cos(la)) * R, (float) Math.sin(la) * R, (float) (Math.sin(a) * Math.cos(la)) * R, ICE, A * 0.6f); } }
            for (int i = -6; i <= 6; i++) { float f = 1 - Math.abs(i) / 7f;
                polyStart(); polyTo(i * 0.3f, 1.35f, -1.8f, ICE, 0); polyTo(i * 0.3f, 1.35f, 1.8f, ICE, A * 0.9f * f);
                polyStart(); polyTo(-1.8f, 1.35f, i * 0.3f, ICE, 0); polyTo(1.8f, 1.35f, i * 0.3f, ICE, A * 0.9f * f); }
            float[][] rings = {{1.32f, 0.45f, 0}, {1.5f, -0.3f, 1}};
            for (float[] rg : rings) {
                float rr = rg[0], st = (float) Math.sin(rg[1]), ct = (float) Math.cos(rg[1]);
                float[] c = rg[2] > 0 ? MAG : ICE;
                polyStart();
                for (int i = 0; i <= 56; i++) { double a = i / 56.0 * Math.PI * 2; polyTo((float) Math.cos(a) * rr, (float) Math.sin(a) * rr * st, (float) Math.sin(a) * rr * ct, c, A * 1.4f); }
                for (int i = 0; i < 36; i++) { double a = i / 36.0 * Math.PI * 2; float L = i % 9 == 0 ? 0.08f : 0.035f, ca = (float) Math.cos(a), sa = (float) Math.sin(a);
                    polyStart(); polyTo(ca * rr, sa * rr * st, sa * rr * ct, c, 0); polyTo(ca * (rr + L), sa * (rr + L) * st, sa * (rr + L) * ct, c, A * 1.6f); }
            }
            float a0 = t * 0.6f, a1 = a0 + 1 + 0.6f * (float) Math.sin(t * .7);
            polyStart();
            for (int i = 0; i <= 20; i++) { float a = mix(a0, a1, i / 20f); polyTo((float) Math.cos(a) * 0.4f, 0, (float) Math.sin(a) * 0.4f, WHITE, A * 3); }
            polyStart(); polyTo(0, 0, 0, WHITE, 0); polyTo((float) Math.cos(a0) * 0.55f, 0, (float) Math.sin(a0) * 0.55f, WHITE, A * 2.5f);
            polyStart(); polyTo(0, 0, 0, WHITE, 0); polyTo((float) Math.cos(a1) * 0.55f, 0, (float) Math.sin(a1) * 0.55f, WHITE, A * 2.5f);
            for (int k = 0; k < 6; k++) { polyStart();
                for (int i = 0; i <= 32; i++) { float u = i / 32f; double a = k / 6.0 * Math.PI * 2 + u * 4 + t * 0.3; float r = 0.12f + u * 1.05f;
                    polyTo((float) Math.cos(a) * r, (float) Math.sin(u * Math.PI * 2 + k) * 0.15f, (float) Math.sin(a) * r, k % 2 == 1 ? MAG : ICE, A * 0.9f); } }
            if (mode == THINK || mode == IDLE) {
                float span = mode == THINK ? Math.min(1, since / 4) : 0.5f + 0.5f * (float) Math.sin(t * .25);
                int n = (int) (180 * span);
                polyStart();
                for (int i = 0; i <= n; i++) { double u = i / 180.0 * Math.PI * 2;
                    polyTo((float) Math.sin(3 * u + t * .2) * 0.95f, (float) Math.sin(4 * u) * 0.95f, (float) Math.sin(5 * u + 1) * 0.95f, mode == THINK ? MAG : ICE, mode == THINK ? 0.35f : A * 1.4f); }
                if (n > 1) point(lx0, ly0, 8, WHITE, 0.9f);
            }
            if (mode == LISTEN || mode == SPEAK) {
                polyStart();
                for (int i = 0; i <= 160; i++) { double a = i / 160.0 * Math.PI * 2; float r = 0.5f + 0.35f * (float) Math.abs(Math.cos((mode == SPEAK ? 7 : 5) * a + t)) * (0.3f + v);
                    polyTo((float) Math.cos(a) * r, 0, (float) Math.sin(a) * r, mode == SPEAK ? MAG : ICE, 0.32f); }
                // oscilloscope under the network
                float y0 = cy + U * (mode == SPEAK ? 0.95f : 1.05f), w = SU * 0.9f, lx = cx - w, ly = y0;
                for (int i = 1; i <= 100; i++) { float x = i / 100f, amp = v * (float) Math.sin(x * Math.PI) * SU * 0.12f;
                    float X = cx - w + x * 2 * w, Y = y0 + (float) (Math.sin(x * 40 + t * 18) * Math.sin(x * 7 + t * 3)) * amp;
                    line(lx, ly, X, Y, mode == SPEAK ? MAG : ICE, 0.55f); lx = X; ly = Y; }
                line(cx - w, y0, cx + w, y0, WHITE, 0.15f);
                for (int i = 0; i <= 10; i++) { float X = cx - w + i / 10f * 2 * w; line(X, y0 - 3, X, y0 + 3, WHITE, 0.25f); }
            }
            if (mode == THINK) {
                float e = active, bxx = SU * 1.08f, byy = SU * 0.6f, c = 24;
                for (int sxs = -1; sxs <= 1; sxs += 2) for (int sys = -1; sys <= 1; sys += 2) {
                    float X = cx + sxs * bxx, Y = cy + sys * byy;
                    line(X, Y - sys * c, X, Y, WHITE, 0.6f * e); line(X, Y, X - sxs * c, Y, WHITE, 0.6f * e); }
                float pxx = cx + sac * SU, rr = ri * SU * 1.35f, lx = pxx + rr, ly = cy;
                for (int i = 1; i <= 40; i++) { double a = i / 40.0 * Math.PI * 2; float X = pxx + (float) Math.cos(a) * rr, Y = cy + (float) Math.sin(a) * rr; line(lx, ly, X, Y, ICE, 0.35f * e); lx = X; ly = Y; }
                for (int i = 0; i < 24; i++) { double a = i / 24.0 * Math.PI * 2 + t * 0.5; float L = i % 6 == 0 ? 7 : 3.5f, ca = (float) Math.cos(a), sa = (float) Math.sin(a);
                    line(pxx + ca * rr, cy + sa * rr, pxx + ca * (rr + L), cy + sa * (rr + L), ICE, 0.45f * e); }
                line(cx - bxx, cy, pxx - rr, cy, WHITE, 0.2f * e); line(pxx + rr, cy, cx + bxx, cy, WHITE, 0.2f * e);
            }
        }

        void draw() {
            GLES20.glViewport(0, 0, (int) W, (int) H);
            GLES20.glClearColor(0, 0, 0, 0);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE);   // additive light, premultiplied
            GLES20.glUseProgram(lineProg);
            lines.position(0);
            GLES20.glVertexAttribPointer(lPos, 2, GLES20.GL_FLOAT, false, 24, lines);
            GLES20.glEnableVertexAttribArray(lPos);
            lines.position(2);
            GLES20.glVertexAttribPointer(lCol, 4, GLES20.GL_FLOAT, false, 24, lines);
            GLES20.glEnableVertexAttribArray(lCol);
            GLES20.glLineWidth(1f);
            GLES20.glDrawArrays(GLES20.GL_LINES, 0, lineCount);
            GLES20.glUseProgram(pointProg);
            points.position(0);
            GLES20.glVertexAttribPointer(pPos, 2, GLES20.GL_FLOAT, false, 28, points);
            GLES20.glEnableVertexAttribArray(pPos);
            points.position(2);
            GLES20.glVertexAttribPointer(pCol, 4, GLES20.GL_FLOAT, false, 28, points);
            GLES20.glEnableVertexAttribArray(pCol);
            points.position(6);
            GLES20.glVertexAttribPointer(pSize, 1, GLES20.GL_FLOAT, false, 28, points);
            GLES20.glEnableVertexAttribArray(pSize);
            GLES20.glDrawArrays(GLES20.GL_POINTS, 0, pointCount);
        }
    }
}
