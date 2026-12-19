package com.p0.glesbench;

import android.app.Activity;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.opengl.Matrix;
import android.os.Bundle;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;
import android.content.Intent;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * p0glesbench: self-contained OpenGL ES benchmark for P0 multi-display guests.
 *
 * Purpose: reproduce and attribute "GLES stutters once a second / GPU stuck
 * around 30%" without depending on any third-party APK. Pure EGL + GLES2
 * (GLES3 context accepted too), one SurfaceView, no external libraries.
 *
 * Usage (all optional intent extras):
 *   am start -n com.p0.glesbench/.MainActivity --ei seconds 30 --es scene fill
 *   scene: clear | fill | draws | mesh | mix | tex   (default mesh)
 *          fill  = heavy fullscreen fragment passes (GPU fill)
 *          draws = many textured quads (CPU submission)
 *          mesh  = spinning cube mesh (geometry + depth)
 *          mix   = passes + quads + cubes per frame (heavy combined load)
 *          tex   = upload texsize x texsize RGBA texture each frame + fullscreen quad
 *          fbo   = render heavy passes into an offscreen FBO texture, then draw it fullscreen
 *          es3   = #version 300 es + VAO + VBO + glDrawArraysInstanced (instancing/VAO path)
 *          msaa  = request EGL_SAMPLE_BUFFERS=1, EGL_SAMPLES=4 window surface + cube mesh
 *   seconds: run time, 0 = until back/kill (default 30)
 *   passes: heavy fragment passes for fill (default 8)
 *   quads:  number of quads for draws (default 128)
 *   cubes:  number of cubes for mesh (default 48)
 *   interval: eglSwapInterval (default 1; 0 = uncapped)
 *   slowms: log every frame >= this ms (default 25)
 *   verbose: 1 = log every frame
 *   tag:    extra tag included in log lines
 *
 * Log tag: P0GLESB
 *   P0GLESB INFO ...      GL / EGL / surface info
 *   P0GLESB FRAME i=<n> dt=<ms> draw=<ms> swap=<ms> off=<ms>
 *   P0GLESB SUMMARY ...   totals, percentiles, histogram, slow-frame list
 */
public class MainActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "P0GLESB";

    // Optional native marker: the arm64-v8a build of this APK ships
    // lib/arm64-v8a/libp0arch.so, which makes Android pick an arm64
    // (translated on x86_64 via libndk_translation) process for the app.
    // The x86_64 APK has no native library at all and runs natively.
    private static final boolean sArm64LibLoaded;
    private static final int sArm64Magic;
    static {
        boolean ok = false;
        int magic = 0;
        try {
            System.loadLibrary("p0arch");
            magic = nativeMagic();
            ok = (magic == 4242);
        } catch (Throwable ignored) { }
        sArm64LibLoaded = ok;
        sArm64Magic = magic;
    }
    private static native int nativeMagic();

    private SurfaceView mView;
    private volatile boolean mRunning;
    private Thread mThread;

    // intent params
    private String mScene = "mesh";
    private int mSeconds = 30;
    private int mPasses = 8;
    private int mQuads = 128;
    private int mCubes = 48;
    private int mTexSize = 512;
    private int mInterval = 1;
    private float mSlowMs = 25f;
    private boolean mVerbose = false;
    private String mExtraTag = "";
    // Profile-driven benchmark parameters (see benchmark plan/calibration doc).
    private int mItems = 0;          // per-frame object/draw count; 0 = scene default
    private int mIntensity = 100;    // global workload multiplier in percent (25..800) for benchmark scenes
    private int mUploads = 96;       // small-upload / stream: small texture uploads per frame
    private int mUploadSize = 32;    // small-upload sub-rect edge
    private int mBufUpdates = 32;    // small-upload / stream: glBufferSubData calls per frame
    private int mSyncMode = 0;       // paced-swap: 0 none, 1 glFinish, 2 readPixels, 3 fence wait
    private int mSeed = 1234;        // deterministic scene layout seed
    private int mVerify = -1;        // -1 auto, 0 off, 1 on (glReadPixels correctness check)
    private int mSceneSeconds = 0;   // scene-bench: per-scene seconds; 0 = split `seconds`
    private int mStreamMs = 1000;    // engine-bench streaming: chunk interval ms

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Intent it = getIntent();
        if (it != null) {
            String s;
            s = it.getStringExtra("scene");
            if (s != null && s.length() > 0) mScene = s;
            mSeconds = it.getIntExtra("seconds", mSeconds);
            mPasses = it.getIntExtra("passes", mPasses);
            mQuads = it.getIntExtra("quads", mQuads);
            mCubes = it.getIntExtra("cubes", mCubes);
            mTexSize = it.getIntExtra("texsize", mTexSize);
            mInterval = it.getIntExtra("interval", mInterval);
            mSlowMs = it.getFloatExtra("slowms", mSlowMs);
            mVerbose = it.getIntExtra("verbose", 0) != 0;
            s = it.getStringExtra("tag");
            if (s != null) mExtraTag = s;
            mItems = it.getIntExtra("items", mItems);
            mIntensity = it.getIntExtra("intensity", mIntensity);
            mUploads = it.getIntExtra("uploads", mUploads);
            mUploadSize = it.getIntExtra("uploadsize", mUploadSize);
            mBufUpdates = it.getIntExtra("bufupdates", mBufUpdates);
            mSyncMode = it.getIntExtra("syncmode", mSyncMode);
            mSeed = it.getIntExtra("seed", mSeed);
            mVerify = it.getIntExtra("verify", mVerify);
            mSceneSeconds = it.getIntExtra("sceneseconds", mSceneSeconds);
            mStreamMs = it.getIntExtra("streamms", mStreamMs);
        }
        if (mSeconds < 0) mSeconds = 0;
        if (mPasses < 1) mPasses = 1;
        if (mQuads < 1) mQuads = 1;
        if (mCubes < 1) mCubes = 1;
        if (mInterval < 0) mInterval = 0;
        if (mItems < 0) mItems = 0;
        if (mIntensity < 25) mIntensity = 25;
        if (mIntensity > 800) mIntensity = 800;
        if (mUploads < 1) mUploads = 1;
        if (mUploads > 4096) mUploads = 4096;
        if (mUploadSize < 4) mUploadSize = 4;
        if (mUploadSize > 256) mUploadSize = 256;
        if (mBufUpdates < 0) mBufUpdates = 0;
        if (mBufUpdates > 4096) mBufUpdates = 4096;
        if (mSyncMode < 0 || mSyncMode > 3) mSyncMode = 0;
        if (mSceneSeconds < 0) mSceneSeconds = 0;
        if (mStreamMs < 100) mStreamMs = 100;
        if (mStreamMs > 60000) mStreamMs = 60000;

        mView = new SurfaceView(this);
        mView.getHolder().addCallback(this);
        setContentView(mView);
    }

    @Override
    protected void onDestroy() {
        stopBench();
        super.onDestroy();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        startBench(holder.getSurface());
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        // Surface size changes are reported into the log; EGL surface is
        // recreated on next surfaceCreated (configChanges keeps us alive).
        Log.i(TAG, "SURFACE_CHANGED " + width + "x" + height);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        stopBench();
    }

    private synchronized void startBench(Surface surface) {
        if (mRunning) return;
        mRunning = true;
        final Surface s = surface;
        mThread = new Thread(new Runnable() {
            @Override
            public void run() {
                Bench b = new Bench(s, mScene, mSeconds, mPasses, mQuads, mCubes,
                        mInterval, mSlowMs, mVerbose, mExtraTag, mTexSize,
                        mItems, mIntensity, mUploads, mUploadSize, mBufUpdates, mSyncMode,
                        mSeed, mVerify, mSceneSeconds, mStreamMs);
                try {
                    b.run();
                } catch (Throwable t) {
                    Log.e(TAG, "CRASH " + Log.getStackTraceString(t));
                } finally {
                    mRunning = false;
                }
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!isFinishing()) {
                            // Keep the activity (and its last frame) on screen;
                            // no auto-finish so the window can be screenshotted.
                        }
                    }
                });
            }
        }, "p0glesbench");
        mThread.start();
    }

    private synchronized void stopBench() {
        mRunning = false;
        Thread t = mThread;
        mThread = null;
        if (t != null) {
            try { t.join(1500); } catch (InterruptedException ignored) { }
        }
    }

    // ---------------------------------------------------------------- bench

    class Bench {
        final Surface surface;
        final String scene;
        final int seconds;
        final int passes;
        final int quads;
        final int cubes;
        final int interval;
        final float slowMs;
        final boolean verbose;
        final String extraTag;
        final int texSize;
        final int items;
        final int intensity;
        final int uploads;
        final int uploadSize;
        final int bufUpdates;
        final int syncMode;
        final int seed;
        final int verifyMode;
        final int sceneSeconds;
        final int streamMs;
        // Per-frame render-complexity counters (logged once per second by SCENE_SEC).
        int statDraws, statTris, statTexBinds, statFboSwitches, statProgSwitches, statBlendDraws;
        String statPhase = "-";
        int[] shadowFbo = new int[4];
        int[] shadowTex = new int[4];
        int[] shadowRbo = new int[4];
        int shadowFboN = 0;
        int shadowFboW = 1024, shadowFboH = 1024;
        int terrainTotalTris = 0;
        byte[] texUpload;
        ByteBuffer texBB;
        int texDynId;
        int fboId, fboTex, fboRbo, fboW, fboH;
        int es3Prog, es3Vao, es3Vbo, es3Tex, es3VP;
        int es3PosLoc, es3UVLoc;
        int progFlat, flatMVP, flatTint, flatAPos, flatAUV;
        int progLit, litMVP, litTex, litTint, litAPos, litAUV, litAShade;
        int progAlpha, alphaMVP, alphaTex, alphaTint, alphaAPos, alphaAUV;
        int progPost, postTex, postMode, postTexel, postAPos, postAUV;
        // Profile-driven scene resources
        FloatBuffer[] terrainChunks;
        int[] terrainChunkVerts;
        int envTexA, envTexB, particleTex;
        int[] streamTex = new int[4];
        int streamVbo, smallDynVbo;
        ByteBuffer smallUploadBuf;
        ByteBuffer bufUpdateSrc;
        ByteBuffer readbackBuf;
        ByteBuffer burstBuf;
        int postFboA, postTexA, postFboB, postTexB, postRbo;
        int postFboW, postFboH;
        float[] forestObj, particleObj;
        int forestObjN, particleObjN;
        boolean sceneResourcesReady;
        String activeBenchScene = "";
        long lastLoadMs;
        int slowLogBudget = 200;

        EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
        EGLContext ctx = EGL14.EGL_NO_CONTEXT;
        EGLSurface surf = EGL14.EGL_NO_SURFACE;

        int width, height;
        int progSimple, progHeavy;
        int simpleMVP, simpleTime, simpleTint, simpleTex;
        int heavyTime, heavyPass;
        int simpleAPos, simpleAUV, heavyAPos, heavyAUV;
        FloatBuffer quadPos, quadFullPos, cubePos, cubeUV, fullUV;
        FloatBuffer quadUV, quadPosUnit;
        int texId;

        Bench(Surface s, String scene, int seconds, int passes, int quads, int cubes,
              int interval, float slowMs, boolean verbose, String extraTag, int texSize,
              int items, int intensity, int uploads, int uploadSize, int bufUpdates, int syncMode,
              int seed, int verifyMode, int sceneSeconds, int streamMs) {
            this.surface = s;
            this.scene = scene;
            this.seconds = seconds;
            this.passes = passes;
            this.quads = quads;
            this.cubes = cubes;
            this.interval = interval;
            this.slowMs = slowMs;
            this.verbose = verbose;
            this.extraTag = extraTag;
            this.texSize = Math.max(64, texSize);
            this.items = items;
            this.intensity = intensity;
            this.uploads = uploads;
            this.uploadSize = uploadSize;
            this.bufUpdates = bufUpdates;
            this.syncMode = syncMode;
            this.seed = seed;
            this.verifyMode = verifyMode;
            this.sceneSeconds = sceneSeconds;
            this.streamMs = streamMs;
        }

        MainActivity activity() { return MainActivity.this; }

        boolean isRunning() { return mRunning; }

        void resetStats() {
            statDraws = 0; statTris = 0; statTexBinds = 0;
            statFboSwitches = 0; statProgSwitches = 0; statBlendDraws = 0;
        }

        boolean autoVerify() {
            if (verifyMode == 0) return false;
            if (verifyMode > 0) return true;
            return scene.equals("scene-bench") || scene.equals("verify")
                    || scene.equals("submit") || scene.equals("small-upload")
                    || scene.equals("paced-swap") || scene.equals("coastline")
                    || scene.equals("load") || scene.equals("gameplay")
                    || scene.equals("streaming") || scene.equals("engine-bench");
        }

        int sceneItems(int def) {
            int base = items > 0 ? items : def;
            long v = (long) base * intensity / 100;
            if (v < 1) v = 1;
            if (v > 20000) v = 20000;
            return (int) v;
        }

        int profileSecondsForScene() {
            if (sceneSeconds > 0) return sceneSeconds;
            int total = seconds > 0 ? seconds : 50;
            return Math.max(10, total / 5);
        }

        void info(String s) {
            Log.i(TAG, "INFO " + s);
        }

        boolean eglInit() {
            dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (dpy == EGL14.EGL_NO_DISPLAY) { Log.e(TAG, "eglGetDisplay failed"); return false; }
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) { Log.e(TAG, "eglInitialize failed"); return false; }
            info("EGL version=" + ver[0] + "." + ver[1]);

            int[] cfgAttr = {
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_DEPTH_SIZE, 24,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_NONE
            };
            boolean wantMsaa = scene.equals("msaa");
            if (wantMsaa) {
                int[] msaaAttr = {
                        EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_DEPTH_SIZE, 24,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_SAMPLE_BUFFERS, 1, EGL14.EGL_SAMPLES, 4,
                        EGL14.EGL_NONE
                };
                cfgAttr = msaaAttr;
            }
            EGLConfig[] cfgs = new EGLConfig[1];
            int[] nCfg = new int[1];
            boolean cfgOk = EGL14.eglChooseConfig(dpy, cfgAttr, 0, cfgs, 0, 1, nCfg, 0) && nCfg[0] >= 1;
            if (!cfgOk && wantMsaa) {
                info("MSAA config unavailable, falling back to non-MSAA");
                cfgAttr = new int[] {
                        EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                        EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                        EGL14.EGL_DEPTH_SIZE, 24,
                        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                        EGL14.EGL_NONE
                };
                cfgOk = EGL14.eglChooseConfig(dpy, cfgAttr, 0, cfgs, 0, 1, nCfg, 0) && nCfg[0] >= 1;
            }
            if (!cfgOk) {
                Log.e(TAG, "eglChooseConfig failed"); return false;
            }
            if (wantMsaa) {
                int[] sb = new int[1], sm = new int[1];
                EGL14.eglGetConfigAttrib(dpy, cfgs[0], EGL14.EGL_SAMPLE_BUFFERS, sb, 0);
                EGL14.eglGetConfigAttrib(dpy, cfgs[0], EGL14.EGL_SAMPLES, sm, 0);
                info("MSAA sample_buffers=" + sb[0] + " samples=" + sm[0]);
            }
            int[] surAttr = { EGL14.EGL_NONE };
            surf = EGL14.eglCreateWindowSurface(dpy, cfgs[0], surface, surAttr, 0);
            if (surf == EGL14.EGL_NO_SURFACE) {
                Log.e(TAG, "eglCreateWindowSurface failed err=0x" + Integer.toHexString(EGL14.eglGetError()));
                return false;
            }
            int[] ctxAttr = { EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE };
            ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
            boolean es3 = true;
            if (ctx == EGL14.EGL_NO_CONTEXT) {
                ctxAttr[1] = 2;
                ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
                es3 = false;
            }
            if (ctx == EGL14.EGL_NO_CONTEXT) { Log.e(TAG, "eglCreateContext failed"); return false; }
            if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) {
                Log.e(TAG, "eglMakeCurrent failed err=0x" + Integer.toHexString(EGL14.eglGetError()));
                return false;
            }
            int[] w = new int[1], h = new int[1];
            EGL14.eglQuerySurface(dpy, surf, EGL14.EGL_WIDTH, w, 0);
            EGL14.eglQuerySurface(dpy, surf, EGL14.EGL_HEIGHT, h, 0);
            width = w[0];
            height = h[0];
            EGL14.eglSwapInterval(dpy, interval);
            info("renderer=\"" + GLES20.glGetString(GLES20.GL_RENDERER) + "\""
                    + " vendor=\"" + GLES20.glGetString(GLES20.GL_VENDOR) + "\""
                    + " version=\"" + GLES20.glGetString(GLES20.GL_VERSION) + "\""
                    + " glsl=\"" + GLES20.glGetString(GLES20.GL_SHADING_LANGUAGE_VERSION) + "\""
                    + " context=" + (es3 ? "ES3" : "ES2")
                    + " arch=\"" + System.getProperty("os.arch", "?") + "\""
                    + " p0arch=" + (sArm64LibLoaded ? ("ok:" + sArm64Magic) : "none")
                    + " size=" + width + "x" + height
                    + " interval=" + interval
                    + " scene=" + scene + " seconds=" + seconds + " passes=" + passes
                    + " quads=" + quads + " cubes=" + cubes
                    + " items=" + items + " intensity=" + intensity
                    + " uploads=" + uploads + " uploadsize=" + uploadSize
                    + " bufupdates=" + bufUpdates + " syncmode=" + syncMode
                    + " seed=" + seed + " verify=" + (autoVerify() ? 1 : 0)
                    + (extraTag.length() > 0 ? " tag=" + extraTag : ""));
            dumpCaps();
            return true;
        }

        void dumpCaps() {
            try {
                info("EGL_VENDOR=\"" + EGL14.eglQueryString(dpy, EGL14.EGL_VENDOR)
                        + "\" EGL_VERSION=\"" + EGL14.eglQueryString(dpy, EGL14.EGL_VERSION)
                        + "\" EGL_CLIENT_APIS=\"" + EGL14.eglQueryString(dpy, EGL14.EGL_CLIENT_APIS) + "\"");
                info("EGL_EXTENSIONS=" + EGL14.eglQueryString(dpy, EGL14.EGL_EXTENSIONS));
                info("GL_EXTENSIONS=" + GLES20.glGetString(GLES20.GL_EXTENSIONS));
                int[] v = new int[2];
                int[] lim = { GLES20.GL_MAX_TEXTURE_SIZE, 0x8D57 /*MAX_SAMPLES*/,
                        GLES20.GL_MAX_RENDERBUFFER_SIZE, GLES20.GL_MAX_TEXTURE_IMAGE_UNITS,
                        GLES20.GL_MAX_VERTEX_ATTRIBS, GLES20.GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS,
                        GLES20.GL_MAX_VERTEX_UNIFORM_VECTORS, GLES20.GL_MAX_FRAGMENT_UNIFORM_VECTORS,
                        GLES20.GL_MAX_VARYING_VECTORS, 0x8CDF /*MAX_COLOR_ATTACHMENTS*/,
                        0x8824 /*MAX_DRAW_BUFFERS*/, 0x8073 /*MAX_3D_TEXTURE_SIZE*/,
                        0x88FF /*MAX_ARRAY_TEXTURE_LAYERS*/ };
                StringBuilder sb = new StringBuilder();
                for (int p : lim) {
                    GLES20.glGetIntegerv(p, v, 0);
                    if (sb.length() > 0) sb.append(" ");
                    sb.append(String.format("0x%04x=%d", p, v[0]));
                }
                GLES20.glGetIntegerv(GLES20.GL_MAX_VIEWPORT_DIMS, v, 0);
                sb.append(" MAX_VIEWPORT_DIMS=").append(v[0]).append("x").append(v[1]);
                info("GL_LIMITS " + sb);
                int[] n = new int[16];
                GLES20.glGetIntegerv(0x86A3 /*NUM_COMPRESSED_TEXTURE_FORMATS*/, n, 0);
                StringBuilder cf = new StringBuilder();
                if (n[0] > 0 && n[0] < 128) {
                    int[] fm = new int[n[0] + 4];
                    GLES20.glGetIntegerv(0x86A2 /*COMPRESSED_TEXTURE_FORMATS*/, fm, 0);
                    for (int i = 0; i < n[0]; i++) {
                        if (cf.length() > 0) cf.append(",");
                        cf.append(String.format("0x%04x", fm[i]));
                    }
                }
                info("GL_COMPRESSED_FORMATS n=" + n[0] + " " + cf);
                int[] nb = new int[16];
                GLES20.glGetIntegerv(0x87FE /*NUM_PROGRAM_BINARY_FORMATS*/, nb, 0);
                info("GL_SHADER_COMPILER=" + GLES20.glGetString(0x8DFA /*SHADER_COMPILER*/)
                        + " GL_NUM_PROGRAM_BINARY_FORMATS=" + nb[0]);
            } catch (Throwable t) {
                Log.w(TAG, "dumpCaps failed: " + t);
            }
        }

        void eglCleanup() {
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
                EGL14.eglTerminate(dpy);
            }
            dpy = EGL14.EGL_NO_DISPLAY;
            surf = EGL14.EGL_NO_SURFACE;
            ctx = EGL14.EGL_NO_CONTEXT;
        }

        int compile(int type, String src) {
            int sh = GLES20.glCreateShader(type);
            GLES20.glShaderSource(sh, src);
            GLES20.glCompileShader(sh);
            int[] ok = new int[1];
            GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) {
                String log = GLES20.glGetShaderInfoLog(sh);
                Log.e(TAG, "shader compile failed type=" + type + " log=" + log);
                GLES20.glDeleteShader(sh);
                return 0;
            }
            return sh;
        }

        int link(String vs, String fs) {
            int v = compile(GLES20.GL_VERTEX_SHADER, vs);
            int f = compile(GLES20.GL_FRAGMENT_SHADER, fs);
            if (v == 0 || f == 0) return 0;
            int p = GLES20.glCreateProgram();
            GLES20.glAttachShader(p, v);
            GLES20.glAttachShader(p, f);
            GLES20.glLinkProgram(p);
            int[] ok = new int[1];
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
            if (ok[0] == 0) {
                Log.e(TAG, "program link failed log=" + GLES20.glGetProgramInfoLog(p));
                GLES20.glDeleteProgram(p);
                return 0;
            }
            GLES20.glDeleteShader(v);
            GLES20.glDeleteShader(f);
            return p;
        }

        FloatBuffer fb(float[] a) {
            ByteBuffer bb = ByteBuffer.allocateDirect(a.length * 4);
            bb.order(ByteOrder.nativeOrder());
            FloatBuffer b = bb.asFloatBuffer();
            b.put(a);
            b.position(0);
            return b;
        }

        int makePrograms() {
            final String vsSimple =
                    "uniform mat4 uMVP;\n" +
                    "attribute vec3 aPos;\n" +
                    "attribute vec2 aUV;\n" +
                    "varying vec2 vUV;\n" +
                    "void main(){ vUV=aUV; gl_Position=uMVP*vec4(aPos,1.0); }\n";
            final String fsSimple =
                    "precision mediump float;\n" +
                    "varying vec2 vUV;\n" +
                    "uniform sampler2D uTex;\n" +
                    "uniform vec4 uTint;\n" +
                    "void main(){ vec4 c=texture2D(uTex,vUV); gl_FragColor=vec4(c.rgb*uTint.rgb,1.0); }\n";
            final String vsHeavy =
                    "attribute vec3 aPos;\n" +
                    "attribute vec2 aUV;\n" +
                    "varying vec2 vUV;\n" +
                    "void main(){ vUV=aUV; gl_Position=vec4(aPos,1.0); }\n";
            final String fsHeavy =
                    "precision highp float;\n" +
                    "varying vec2 vUV;\n" +
                    "uniform float uTime;\n" +
                    "void main(){\n" +
                    "  vec2 p = vUV * 8.0 + vec2(uTime*0.31, uTime*0.17);\n" +
                    "  for (int i=0;i<8;i++) { p = fract(p*vec2(123.34,456.21)); p += dot(p,p+45.32); }\n" +
                    "  float v = fract(p.x + p.y);\n" +
                    "  gl_FragColor = vec4(fract(p.x*3.0+v), fract(v*5.0), 0.5+0.5*sin(uTime), 1.0);\n" +
                    "}\n";
            progSimple = link(vsSimple, fsSimple);
            progHeavy = link(vsHeavy, fsHeavy);
            if (progSimple == 0 || progHeavy == 0) return 0;
            simpleMVP = GLES20.glGetUniformLocation(progSimple, "uMVP");
            simpleTex = GLES20.glGetUniformLocation(progSimple, "uTex");
            simpleTint = GLES20.glGetUniformLocation(progSimple, "uTint");
            heavyTime = GLES20.glGetUniformLocation(progHeavy, "uTime");
            // Cache attribute locations once: glGetAttribLocation is a
            // synchronous query and must not sit inside the draw loop.
            simpleAPos = GLES20.glGetAttribLocation(progSimple, "aPos");
            simpleAUV = GLES20.glGetAttribLocation(progSimple, "aUV");
            heavyAPos = GLES20.glGetAttribLocation(progHeavy, "aPos");
            heavyAUV = GLES20.glGetAttribLocation(progHeavy, "aUV");

            // fullscreen clip-space quad (triangle strip -> 4 verts)
            quadFullPos = fb(new float[] { -1, -1, 0, 1, -1, 0, -1, 1, 0, 1, 1, 0 });
            fullUV = fb(new float[] { 0, 0, 1, 0, 0, 1, 1, 1 });
            // unit quad centered at origin, size 1 (2 triangles = 6 verts)
            quadPosUnit = fb(new float[] {
                    -0.5f, -0.5f, 0, 0.5f, -0.5f, 0, -0.5f, 0.5f, 0,
                    0.5f, -0.5f, 0, 0.5f, 0.5f, 0, -0.5f, 0.5f, 0 });
            quadUV = fb(new float[] { 0, 0, 1, 0, 0, 1, 1, 0, 1, 1, 0, 1 });
            // cube (36 verts, pos + uv)
            float[] cp = new float[36 * 3];
            float[] cu = new float[36 * 2];
            float[][] faces = {
                    { 1, 0, 0 }, { -1, 0, 0 }, { 0, 1, 0 }, { 0, -1, 0 }, { 0, 0, 1 }, { 0, 0, -1 }
            };
            float[][] tang = {
                    { 0, 1, 0 }, { 0, 1, 0 }, { 0, 0, 1 }, { 0, 0, 1 }, { 1, 0, 0 }, { 1, 0, 0 }
            };
            float[][] bitan = {
                    { 0, 0, 1 }, { 0, 0, -1 }, { 1, 0, 0 }, { 1, 0, 0 }, { 0, 1, 0 }, { 0, 1, 0 }
            };
            float[][] signUV = {
                    { -1, -1, 1, 1 }, { 1, -1, -1, 1 }, { 1, 1, -1, -1 },
                    { 1, -1, -1, 1 }, { 1, 1, -1, -1 }, { 1, -1, -1, 1 }
            };
            int k = 0;
            for (int f = 0; f < 6; f++) {
                float nx = faces[f][0], ny = faces[f][1], nz = faces[f][2];
                float tx = tang[f][0], ty = tang[f][1], tz = tang[f][2];
                float bx = bitan[f][0], by = bitan[f][1], bz = bitan[f][2];
                float s = signUV[f][0];
                float[] quad = { -s, -s, s, -s, -s, s, s, -s, s, s, -s, s };
                for (int v = 0; v < 6; v++) {
                    float a = quad[v * 2];
                    float b = quad[v * 2 + 1];
                    cp[k * 3] = nx + tx * a + bx * b;
                    cp[k * 3 + 1] = ny + ty * a + by * b;
                    cp[k * 3 + 2] = nz + tz * a + bz * b;
                    cu[k * 2] = a * 0.5f + 0.5f;
                    cu[k * 2 + 1] = b * 0.5f + 0.5f;
                    k++;
                }
            }
            cubePos = fb(cp);
            cubeUV = fb(cu);

            // Extra lightweight programs for the profile-driven suite.
            final String vsFlat =
                    "uniform mat4 uMVP;\n" +
                    "attribute vec3 aPos;\n" +
                    "attribute vec2 aUV;\n" +
                    "varying vec2 vUV;\n" +
                    "void main(){ vUV=aUV; gl_Position=uMVP*vec4(aPos,1.0); }\n";
            final String fsFlat =
                    "precision mediump float;\n" +
                    "varying vec2 vUV;\n" +
                    "uniform vec4 uTint;\n" +
                    "void main(){ gl_FragColor=vec4(uTint.rgb*(0.65+0.35*vUV.x),1.0); }\n";
            progFlat = link(vsFlat, fsFlat);
            if (progFlat == 0) return 0;
            flatMVP = GLES20.glGetUniformLocation(progFlat, "uMVP");
            flatTint = GLES20.glGetUniformLocation(progFlat, "uTint");
            flatAPos = GLES20.glGetAttribLocation(progFlat, "aPos");
            flatAUV = GLES20.glGetAttribLocation(progFlat, "aUV");

            final String vsLit =
                    "uniform mat4 uMVP;\n" +
                    "attribute vec3 aPos;\n" +
                    "attribute vec2 aUV;\n" +
                    "attribute float aShade;\n" +
                    "varying vec2 vUV;\n" +
                    "varying float vShade;\n" +
                    "void main(){ vUV=aUV; vShade=aShade; gl_Position=uMVP*vec4(aPos,1.0); }\n";
            final String fsLit =
                    "precision mediump float;\n" +
                    "varying vec2 vUV;\n" +
                    "varying float vShade;\n" +
                    "uniform sampler2D uTex;\n" +
                    "uniform vec4 uTint;\n" +
                    "void main(){ vec4 c=texture2D(uTex,vUV); gl_FragColor=vec4(c.rgb*uTint.rgb*vShade,1.0); }\n";
            progLit = link(vsLit, fsLit);
            if (progLit == 0) return 0;
            litMVP = GLES20.glGetUniformLocation(progLit, "uMVP");
            litTex = GLES20.glGetUniformLocation(progLit, "uTex");
            litTint = GLES20.glGetUniformLocation(progLit, "uTint");
            litAPos = GLES20.glGetAttribLocation(progLit, "aPos");
            litAUV = GLES20.glGetAttribLocation(progLit, "aUV");
            litAShade = GLES20.glGetAttribLocation(progLit, "aShade");

            final String vsAlpha =
                    "uniform mat4 uMVP;\n" +
                    "attribute vec3 aPos;\n" +
                    "attribute vec2 aUV;\n" +
                    "varying vec2 vUV;\n" +
                    "void main(){ vUV=aUV; gl_Position=uMVP*vec4(aPos,1.0); }\n";
            final String fsAlpha =
                    "precision mediump float;\n" +
                    "varying vec2 vUV;\n" +
                    "uniform sampler2D uTex;\n" +
                    "uniform vec4 uTint;\n" +
                    "void main(){ vec4 c=texture2D(uTex,vUV); float a=c.a*uTint.a;\n" +
                    "  if (a < 0.06) discard;\n" +
                    "  gl_FragColor=vec4(c.rgb*uTint.rgb,a); }\n";
            progAlpha = link(vsAlpha, fsAlpha);
            if (progAlpha == 0) return 0;
            alphaMVP = GLES20.glGetUniformLocation(progAlpha, "uMVP");
            alphaTex = GLES20.glGetUniformLocation(progAlpha, "uTex");
            alphaTint = GLES20.glGetUniformLocation(progAlpha, "uTint");
            alphaAPos = GLES20.glGetAttribLocation(progAlpha, "aPos");
            alphaAUV = GLES20.glGetAttribLocation(progAlpha, "aUV");

            final String vsPost =
                    "attribute vec3 aPos;\n" +
                    "attribute vec2 aUV;\n" +
                    "varying vec2 vUV;\n" +
                    "void main(){ vUV=aUV; gl_Position=vec4(aPos,1.0); }\n";
            final String fsPost =
                    "precision mediump float;\n" +
                    "varying vec2 vUV;\n" +
                    "uniform sampler2D uTex;\n" +
                    "uniform int uMode;\n" +
                    "uniform vec2 uTexel;\n" +
                    "void main(){\n" +
                    "  vec4 c;\n" +
                    "  if (uMode == 0 || uMode == 1) {\n" +
                    "    vec2 d = (uMode == 0) ? vec2(uTexel.x, 0.0) : vec2(0.0, uTexel.y);\n" +
                    "    c  = texture2D(uTex, vUV) * 0.2270270;\n" +
                    "    c += (texture2D(uTex, vUV + d*1.3846154) + texture2D(uTex, vUV - d*1.3846154)) * 0.3162162;\n" +
                    "    c += (texture2D(uTex, vUV + d*3.2307692) + texture2D(uTex, vUV - d*3.2307692)) * 0.0702703;\n" +
                    "  } else {\n" +
                    "    c = texture2D(uTex, vUV);\n" +
                    "    c.rgb = c.rgb * 0.94 + vec3(0.025, 0.035, 0.055);\n" +
                    "    vec2 q = vUV - vec2(0.5);\n" +
                    "    c.rgb *= (1.0 - 0.28 * dot(q, q));\n" +
                    "  }\n" +
                    "  gl_FragColor = vec4(c.rgb, 1.0);\n" +
                    "}\n";
            progPost = link(vsPost, fsPost);
            if (progPost == 0) return 0;
            postTex = GLES20.glGetUniformLocation(progPost, "uTex");
            postMode = GLES20.glGetUniformLocation(progPost, "uMode");
            postTexel = GLES20.glGetUniformLocation(progPost, "uTexel");
            postAPos = GLES20.glGetAttribLocation(progPost, "aPos");
            postAUV = GLES20.glGetAttribLocation(progPost, "aUV");
            return 1;
        }

        void makeTexture() {
            int n = 64;
            byte[] px = new byte[n * n * 4];
            for (int y = 0; y < n; y++) {
                for (int x = 0; x < n; x++) {
                    int i = (y * n + x) * 4;
                    int chk = ((x >> 4) ^ (y >> 4)) & 1;
                    px[i] = (byte) (x * 4);
                    px[i + 1] = (byte) (y * 4);
                    px[i + 2] = (byte) (chk == 0 ? 220 : 60);
                    px[i + 3] = (byte) 255;
                }
            }
            ByteBuffer bb = ByteBuffer.allocateDirect(px.length);
            bb.put(px);
            bb.position(0);
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            texId = t[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_REPEAT);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_REPEAT);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, n, n, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bb);
        }

        void beginSimple(boolean quads) {
            GLES20.glUseProgram(progSimple);
            GLES20.glUniform1i(simpleTex, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
            GLES20.glEnableVertexAttribArray(simpleAPos);
            GLES20.glEnableVertexAttribArray(simpleAUV);
            FloatBuffer pb = quads ? quadPosUnit : cubePos;
            FloatBuffer ub = quads ? quadUV : cubeUV;
            pb.position(0);
            ub.position(0);
            GLES20.glVertexAttribPointer(simpleAPos, 3, GLES20.GL_FLOAT, false, 0, pb);
            GLES20.glVertexAttribPointer(simpleAUV, 2, GLES20.GL_FLOAT, false, 0, ub);
        }

        void drawSimpleNow(float[] mvp, float tint, int mode, int verts) {
            GLES20.glUniformMatrix4fv(simpleMVP, 1, false, mvp, 0);
            GLES20.glUniform4f(simpleTint, tint, tint * 0.7f + 0.2f, 1.0f - tint * 0.5f, 1.0f);
            GLES20.glDrawArrays(mode, 0, verts);
        }

        void endSimple() {
            GLES20.glDisableVertexAttribArray(simpleAPos);
            GLES20.glDisableVertexAttribArray(simpleAUV);
        }

        // ---------------------------------------------------- profile-driven scenes
        long rngState = 0x1234abcdL;

        float nextRand() {
            rngState = (rngState * 1664525L + 1013904223L) & 0xffffffffL;
            return (rngState >>> 8) / 16777216.0f;
        }

        int makeEnvTexture(int variant) {
            final int n = 128;
            ByteBuffer bb = ByteBuffer.allocateDirect(n * n * 4);
            for (int y = 0; y < n; y++) {
                for (int x = 0; x < n; x++) {
                    float dx = (x + 0.5f) / n * 2f - 1f;
                    float dy = (y + 0.5f) / n * 2f - 1f;
                    float r = (float) Math.sqrt(dx * dx + dy * dy);
                    float ang = (float) Math.atan2(dy, dx);
                    float rad = 0.74f + 0.14f * (float) Math.sin(ang * 7f + variant * 1.7f)
                            + 0.05f * (float) Math.sin(ang * 13f - variant * 0.9f);
                    float edge = rad - r;
                    int a = (int) Math.max(0, Math.min(255, edge * 22f * 255f));
                    int rr, gg, bl;
                    int tex = (x >> 3) + (y >> 3);
                    if (variant == 0) {
                        rr = 42 + (tex & 1) * 34;
                        gg = 145 + (tex % 3) * 26;
                        bl = 34 + (tex & 1) * 12;
                    } else {
                        rr = 150 + (tex % 3) * 22;
                        gg = 96 + (tex & 1) * 38;
                        bl = 26 + (tex % 2) * 16;
                    }
                    float vein = 0.75f + 0.25f * (float) Math.sin(ang * 18f + r * 14f);
                    rr = Math.min(255, (int) (rr * vein));
                    gg = Math.min(255, (int) (gg * vein));
                    bl = Math.min(255, (int) (bl * vein));
                    int i = (y * n + x) * 4;
                    bb.put(i, (byte) rr);
                    bb.put(i + 1, (byte) gg);
                    bb.put(i + 2, (byte) bl);
                    bb.put(i + 3, (byte) a);
                }
            }
            bb.position(0);
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            int id = t[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, n, n, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bb);
            return id;
        }

        int makeParticleTexture() {
            final int n = 64;
            ByteBuffer bb = ByteBuffer.allocateDirect(n * n * 4);
            for (int y = 0; y < n; y++) {
                for (int x = 0; x < n; x++) {
                    float dx = (x + 0.5f) / n * 2f - 1f;
                    float dy = (y + 0.5f) / n * 2f - 1f;
                    float r = (float) Math.sqrt(dx * dx + dy * dy);
                    float a = Math.max(0f, 1f - r);
                    a = a * a * a;
                    int i = (y * n + x) * 4;
                    bb.put(i, (byte) 255);
                    bb.put(i + 1, (byte) 255);
                    bb.put(i + 2, (byte) 255);
                    bb.put(i + 3, (byte) Math.min(255, (int) (a * 255f)));
                }
            }
            bb.position(0);
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            int id = t[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, n, n, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bb);
            return id;
        }

        int makeStreamTexture(int variant, int n) {
            final int[][] cols = {
                    { 36, 130, 150 }, { 50, 90, 155 }, { 70, 145, 70 }, { 165, 130, 45 }
            };
            int[] c = cols[variant & 3];
            ByteBuffer bb = ByteBuffer.allocateDirect(n * n * 4);
            for (int y = 0; y < n; y++) {
                for (int x = 0; x < n; x++) {
                    int cell = ((x >> 4) ^ (y >> 4)) & 1;
                    int grid = (x & 15) == 0 || (y & 15) == 0 ? 1 : 0;
                    float f = cell == 0 ? 0.72f : 1.0f;
                    if (grid != 0) f *= 0.75f;
                    int i = (y * n + x) * 4;
                    bb.put(i, (byte) Math.min(255, (int) (c[0] * f)));
                    bb.put(i + 1, (byte) Math.min(255, (int) (c[1] * f)));
                    bb.put(i + 2, (byte) Math.min(255, (int) (c[2] * f)));
                    bb.put(i + 3, (byte) 255);
                }
            }
            bb.position(0);
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            int id = t[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_REPEAT);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_REPEAT);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, n, n, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bb);
            return id;
        }

        void putTerrainVertex(FloatBuffer b, float x, float z) {
            float y = -2.0f + 0.78f * (float) Math.sin(x * 0.55f) * (float) Math.cos(z * 0.45f)
                    + 0.32f * (float) Math.sin((x + z) * 0.8f);
            float shade = 0.42f + 0.32f * (float) ((Math.sin(x * 1.1f + z * 0.7f) + 1.0) * 0.5)
                    + 0.18f * Math.max(0f, y + 2.0f);
            if (shade < 0.18f) shade = 0.18f;
            if (shade > 1.08f) shade = 1.08f;
            b.put(x).put(y).put(z).put(x * 0.28f + 0.5f).put(z * 0.28f + 0.5f).put(shade);
        }

        void buildTerrain() {
            final int cells = 36;
            final int rowsPerChunk = 4;
            final float span = 12.0f;
            final float step = span / cells;
            int chunks = (cells + rowsPerChunk - 1) / rowsPerChunk;
            terrainChunks = new FloatBuffer[chunks];
            terrainChunkVerts = new int[chunks];
            terrainTotalTris = 0;
            for (int ch = 0; ch < chunks; ch++) {
                int r0 = ch * rowsPerChunk;
                int r1 = Math.min(cells, r0 + rowsPerChunk);
                int verts = (r1 - r0) * cells * 6;
                FloatBuffer b = ByteBuffer.allocateDirect(verts * 6 * 4)
                        .order(ByteOrder.nativeOrder()).asFloatBuffer();
                for (int r = r0; r < r1; r++) {
                    float z0 = -span * 0.5f + r * step;
                    float z1 = z0 + step;
                    for (int c = 0; c < cells; c++) {
                        float x0 = -span * 0.5f + c * step;
                        float x1 = x0 + step;
                        putTerrainVertex(b, x0, z0);
                        putTerrainVertex(b, x0, z1);
                        putTerrainVertex(b, x1, z0);
                        putTerrainVertex(b, x1, z0);
                        putTerrainVertex(b, x0, z1);
                        putTerrainVertex(b, x1, z1);
                    }
                }
                b.position(0);
                terrainChunks[ch] = b;
                terrainChunkVerts[ch] = verts;
                terrainTotalTris += verts / 3;
            }
        }

        void buildForestLayout(int n) {
            forestObjN = n;
            forestObj = new float[n * 6];
            rngState = (seed * 0x9E3779B97F4A7C15L + 0x13579BDFL) & 0xffffffffL;
            for (int i = 0; i < n; i++) {
                forestObj[i * 6] = nextRand() * 7.6f - 3.8f;
                forestObj[i * 6 + 1] = nextRand() * 4.4f - 2.2f;
                forestObj[i * 6 + 2] = -6.2f + nextRand() * 6.4f;
                forestObj[i * 6 + 3] = 0.55f + nextRand() * 1.25f;
                forestObj[i * 6 + 4] = nextRand() * 360f;
                forestObj[i * 6 + 5] = nextRand();
            }
        }

        void buildParticleLayout(int n) {
            particleObjN = n;
            particleObj = new float[n * 6];
            rngState = (seed * 0x9E3779B97F4A7C15L + 0x2468ACE0L) & 0xffffffffL;
            for (int i = 0; i < n; i++) {
                particleObj[i * 6] = nextRand() * 6.8f - 3.4f;
                particleObj[i * 6 + 1] = nextRand() * 4.0f - 2.0f;
                particleObj[i * 6 + 2] = -4.5f + nextRand() * 5.0f;
                particleObj[i * 6 + 3] = 0.07f + nextRand() * 0.16f;
                particleObj[i * 6 + 4] = nextRand() * 360f;
                particleObj[i * 6 + 5] = nextRand() * 6.28318f;
            }
        }

        void ensureSceneResources() {
            if (sceneResourcesReady) return;
            rngState = (seed * 0x9E3779B97F4A7C15L) & 0xffffffffL;
            buildTerrain();
            envTexA = makeEnvTexture(0);
            envTexB = makeEnvTexture(1);
            particleTex = makeParticleTexture();
            int streamN = Math.max(64, uploadSize);
            for (int i = 0; i < 4; i++) streamTex[i] = makeStreamTexture(i, streamN);
            smallUploadBuf = ByteBuffer.allocateDirect(uploadSize * uploadSize * 4)
                    .order(ByteOrder.nativeOrder());
            for (int i = 0; i < smallUploadBuf.capacity(); i++) {
                smallUploadBuf.put(i, (byte) ((i * 37 + 17) & 0xff));
            }
            smallUploadBuf.position(0);
            bufUpdateSrc = ByteBuffer.allocateDirect(2048).order(ByteOrder.nativeOrder());
            for (int i = 0; i < bufUpdateSrc.capacity(); i++) {
                bufUpdateSrc.put(i, (byte) ((i * 13 + 5) & 0xff));
            }
            bufUpdateSrc.position(0);
            burstBuf = ByteBuffer.allocateDirect(128 * 128 * 4).order(ByteOrder.nativeOrder());
            for (int i = 0; i < burstBuf.capacity(); i++) {
                burstBuf.put(i, (byte) ((i * 7 + 3) & 0xff));
            }
            burstBuf.position(0);
            int[] b = new int[1];
            GLES20.glGenBuffers(1, b, 0);
            streamVbo = b[0];
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, streamVbo);
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 65536, null, GLES20.GL_DYNAMIC_DRAW);
            GLES20.glGenBuffers(1, b, 0);
            smallDynVbo = b[0];
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, smallDynVbo);
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 65536, null, GLES20.GL_DYNAMIC_DRAW);
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
            sceneResourcesReady = true;
        }

        int makeTargetTexture(int w, int h) {
            int[] t = new int[1];
            GLES20.glGenTextures(1, t, 0);
            int id = t[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            return id;
        }

        void cleanupShadowFbos() {
            for (int i = 0; i < 4; i++) {
                if (shadowFbo[i] != 0) {
                    GLES20.glDeleteFramebuffers(1, new int[] { shadowFbo[i] }, 0);
                    shadowFbo[i] = 0;
                }
                if (shadowRbo[i] != 0) {
                    GLES20.glDeleteRenderbuffers(1, new int[] { shadowRbo[i] }, 0);
                    shadowRbo[i] = 0;
                }
                if (shadowTex[i] != 0) {
                    GLES20.glDeleteTextures(1, new int[] { shadowTex[i] }, 0);
                    shadowTex[i] = 0;
                }
            }
            shadowFboN = 0;
        }

        void ensureShadowFbos() {
            if (shadowFboN == 4) return;
            cleanupShadowFbos();
            shadowFboN = 4;
            for (int i = 0; i < 4; i++) {
                shadowTex[i] = makeTargetTexture(shadowFboW, shadowFboH);
                int[] rb = new int[1];
                GLES20.glGenRenderbuffers(1, rb, 0);
                shadowRbo[i] = rb[0];
                GLES20.glBindRenderbuffer(GLES20.GL_RENDERBUFFER, shadowRbo[i]);
                GLES20.glRenderbufferStorage(GLES20.GL_RENDERBUFFER, GLES20.GL_DEPTH_COMPONENT16,
                        shadowFboW, shadowFboH);
                int[] fb = new int[1];
                GLES20.glGenFramebuffers(1, fb, 0);
                shadowFbo[i] = fb[0];
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, shadowFbo[i]);
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                        GLES20.GL_TEXTURE_2D, shadowTex[i], 0);
                GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES20.GL_DEPTH_ATTACHMENT,
                        GLES20.GL_RENDERBUFFER, shadowRbo[i]);
                int st = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
                if (st != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                    Log.e(TAG, "shadow FBO incomplete i=" + i + " st=0x" + Integer.toHexString(st));
                }
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        }

        void cleanupPostFbo() {
            if (postFboA != 0 || postFboB != 0) {
                int[] f = { postFboA, postFboB };
                GLES20.glDeleteFramebuffers(2, f, 0);
                postFboA = 0; postFboB = 0;
            }
            if (postRbo != 0) {
                GLES20.glDeleteRenderbuffers(1, new int[] { postRbo }, 0);
                postRbo = 0;
            }
            if (postTexA != 0 || postTexB != 0) {
                GLES20.glDeleteTextures(2, new int[] { postTexA, postTexB }, 0);
                postTexA = 0; postTexB = 0;
            }
        }

        void ensurePostFbo() {
            if (postFboA != 0 && postFboW == width && postFboH == height) return;
            cleanupPostFbo();
            postFboW = Math.max(1, width);
            postFboH = Math.max(1, height);
            postTexA = makeTargetTexture(postFboW, postFboH);
            postTexB = makeTargetTexture(postFboW, postFboH);
            int[] rb = new int[1];
            GLES20.glGenRenderbuffers(1, rb, 0);
            postRbo = rb[0];
            GLES20.glBindRenderbuffer(GLES20.GL_RENDERBUFFER, postRbo);
            GLES20.glRenderbufferStorage(GLES20.GL_RENDERBUFFER, GLES20.GL_DEPTH_COMPONENT16,
                    postFboW, postFboH);
            int[] fb = new int[2];
            GLES20.glGenFramebuffers(2, fb, 0);
            postFboA = fb[0];
            postFboB = fb[1];
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, postFboA);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, postTexA, 0);
            GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES20.GL_DEPTH_ATTACHMENT,
                    GLES20.GL_RENDERBUFFER, postRbo);
            int stA = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, postFboB);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, postTexB, 0);
            int stB = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            if (stA != GLES20.GL_FRAMEBUFFER_COMPLETE || stB != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                Log.e(TAG, "post FBO incomplete A=0x" + Integer.toHexString(stA)
                        + " B=0x" + Integer.toHexString(stB));
            }
        }

        void cleanupSceneResources() {
            if (!sceneResourcesReady) return;
            cleanupShadowFbos();
            cleanupPostFbo();
            int[] ids = new int[7 + 4];
            int n = 0;
            if (envTexA != 0) ids[n++] = envTexA;
            if (envTexB != 0) ids[n++] = envTexB;
            if (particleTex != 0) ids[n++] = particleTex;
            for (int i = 0; i < 4; i++) if (streamTex[i] != 0) ids[n++] = streamTex[i];
            if (n > 0) GLES20.glDeleteTextures(n, ids, 0);
            int[] b = new int[2];
            int bn = 0;
            if (streamVbo != 0) b[bn++] = streamVbo;
            if (smallDynVbo != 0) b[bn++] = smallDynVbo;
            if (bn > 0) GLES20.glDeleteBuffers(bn, b, 0);
            envTexA = envTexB = particleTex = streamVbo = smallDynVbo = 0;
            for (int i = 0; i < 4; i++) streamTex[i] = 0;
            sceneResourcesReady = false;
        }

        long loadBurst() {
            long t0 = System.nanoTime();
            if (burstBuf == null) {
                burstBuf = ByteBuffer.allocateDirect(128 * 128 * 4).order(ByteOrder.nativeOrder());
                for (int i = 0; i < burstBuf.capacity(); i++) {
                    burstBuf.put(i, (byte) ((i * 7 + 3) & 0xff));
                }
                burstBuf.position(0);
            }
            for (int i = 0; i < 6; i++) {
                int[] t = new int[1];
                GLES20.glGenTextures(1, t, 0);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                burstBuf.position(0);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 128, 128, 0,
                        GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, burstBuf);
                GLES20.glDeleteTextures(1, t, 0);
            }
            for (int i = 0; i < 8; i++) {
                int[] b = new int[1];
                GLES20.glGenBuffers(1, b, 0);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, b[0]);
                burstBuf.position(0);
                GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 32768, burstBuf, GLES20.GL_STATIC_DRAW);
                GLES20.glDeleteBuffers(1, b, 0);
            }
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
            String vs = "attribute vec3 aPos; void main(){ gl_Position=vec4(aPos,1.0); }\n";
            String fs = "precision mediump float; void main(){ gl_FragColor=vec4(0.2,0.4,0.8,1.0); }\n";
            int p = link(vs, fs);
            if (p != 0) GLES20.glDeleteProgram(p);
            GLES20.glFinish();
            return (System.nanoTime() - t0) / 1000000L;
        }

        class VerifyResult {
            boolean ok;
            int glErr;
            float meanR, meanG, meanB;
            float blackFrac, magFrac;
            String failReason = "";

            String compact() {
                return String.format(Locale.US,
                        "verify_ok=%d verr=%d mean=%.1f/%.1f/%.1f black=%.3f mag=%.3f%s",
                        ok ? 1 : 0, glErr, meanR, meanG, meanB, blackFrac, magFrac,
                        failReason.length() > 0 ? " reason=" + failReason : "");
            }
        }

        VerifyResult verifyFramebuffer() {
            VerifyResult vr = new VerifyResult();
            int need = width * height * 4;
            if (need <= 0) {
                vr.failReason = "zero_size";
                return vr;
            }
            if (readbackBuf == null || readbackBuf.capacity() < need) {
                readbackBuf = ByteBuffer.allocateDirect(need).order(ByteOrder.nativeOrder());
            }
            readbackBuf.position(0);
            GLES20.glFinish();
            while (GLES20.glGetError() != GLES20.GL_NO_ERROR) { }
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readbackBuf);
            int err = GLES20.glGetError();
            vr.glErr = err;
            readbackBuf.position(0);
            long sumR = 0, sumG = 0, sumB = 0;
            int black = 0, mag = 0;
            int n = width * height;
            for (int p = 0; p < n; p++) {
                int r = readbackBuf.get() & 0xff;
                int g = readbackBuf.get() & 0xff;
                int b = readbackBuf.get() & 0xff;
                readbackBuf.get();
                sumR += r; sumG += g; sumB += b;
                if (r < 8 && g < 8 && b < 8) black++;
                if (r > 200 && g < 40 && b > 200) mag++;
            }
            vr.meanR = (float) sumR / n;
            vr.meanG = (float) sumG / n;
            vr.meanB = (float) sumB / n;
            vr.blackFrac = (float) black / n;
            vr.magFrac = (float) mag / n;
            float lum = (vr.meanR + vr.meanG + vr.meanB) / 3f;
            vr.ok = (err == GLES20.GL_NO_ERROR) && vr.blackFrac <= 0.90f
                    && vr.magFrac <= 0.05f && lum >= 4.0f;
            if (!vr.ok) {
                if (err != GLES20.GL_NO_ERROR) vr.failReason = "gl_error_0x" + Integer.toHexString(err);
                else if (vr.magFrac > 0.05f) vr.failReason = "magenta";
                else if (vr.blackFrac > 0.90f) vr.failReason = "black";
                else vr.failReason = "too_dark";
                Log.e(TAG, "RENDER_FAIL scene=" + (activeBenchScene.length() > 0 ? activeBenchScene : scene)
                        + " " + vr.compact());
            }
            return vr;
        }

        void applySyncMode() {
            if (syncMode == 1) {
                GLES20.glFinish();
            } else if (syncMode == 2) {
                if (readbackBuf == null || readbackBuf.capacity() < 16) {
                    readbackBuf = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder());
                }
                readbackBuf.position(0);
                GLES20.glReadPixels(width / 2, height / 2, 1, 1, GLES20.GL_RGBA,
                        GLES20.GL_UNSIGNED_BYTE, readbackBuf);
            } else if (syncMode == 3) {
                try {
                    long sync = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
                    if (sync != 0) {
                        GLES30.glClientWaitSync(sync, GLES30.GL_SYNC_FLUSH_COMMANDS_BIT, 1000000000L);
                        GLES30.glDeleteSync(sync);
                    }
                } catch (Throwable ignored) { }
            }
        }

        void setTerrainProgram(float[] vp) {
            GLES20.glUseProgram(progLit);
            GLES20.glUniform1i(litTex, 0);
            GLES20.glUniformMatrix4fv(litMVP, 1, false, vp, 0);
            GLES20.glEnableVertexAttribArray(litAPos);
            GLES20.glEnableVertexAttribArray(litAUV);
            GLES20.glEnableVertexAttribArray(litAShade);
        }

        void drawTerrain(float[] vp, int texA, int texB) {
            setTerrainProgram(vp);
            int chunks = terrainChunks.length;
            for (int ch = 0; ch < chunks; ch++) {
                FloatBuffer b = terrainChunks[ch];
                int tex = ((ch & 1) == 0) ? texA : texB;
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
                GLES20.glUniform4f(litTint, 0.95f, 0.98f, 0.92f, 1f);
                b.position(0);
                GLES20.glVertexAttribPointer(litAPos, 3, GLES20.GL_FLOAT, false, 24, b);
                b.position(3);
                GLES20.glVertexAttribPointer(litAUV, 2, GLES20.GL_FLOAT, false, 24, b);
                b.position(5);
                GLES20.glVertexAttribPointer(litAShade, 1, GLES20.GL_FLOAT, false, 24, b);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, terrainChunkVerts[ch]);
            }
            GLES20.glDisableVertexAttribArray(litAPos);
            GLES20.glDisableVertexAttribArray(litAUV);
            GLES20.glDisableVertexAttribArray(litAShade);
        }

        void cameraMatrices(float[] vp, float camX, float camY, float camZ,
                            float lookX, float lookY, float lookZ, float fov) {
            float[] proj = new float[16];
            float[] view = new float[16];
            Matrix.perspectiveM(proj, 0, fov, (float) width / (float) Math.max(1, height), 0.2f, 60f);
            Matrix.setLookAtM(view, 0, camX, camY, camZ, lookX, lookY, lookZ, 0f, 1f, 0f);
            Matrix.multiplyMM(vp, 0, proj, 0, view, 0);
        }

        void drawSubmit(float tSec, int frame) {
            final int n = Math.min(6000, sceneItems(2000));
            GLES20.glViewport(0, 0, width, height);
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glClearColor(0.055f, 0.09f, 0.14f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            final float[][] palette = {
                    { 0.90f, 0.25f, 0.12f }, { 0.12f, 0.82f, 0.30f }, { 0.14f, 0.45f, 0.90f },
                    { 0.92f, 0.76f, 0.12f }, { 0.15f, 0.88f, 0.82f }, { 0.78f, 0.38f, 0.15f }
            };
            float[] mvp = new float[16];
            boolean flatMode = false;
            for (int i = 0; i < n; i++) {
                if ((i & 31) == 0) {
                    // Force a program switch every 32 draws.
                    if (flatMode) {
                        GLES20.glDisableVertexAttribArray(flatAPos);
                        GLES20.glDisableVertexAttribArray(flatAUV);
                        flatMode = false;
                    } else if (i > 0) {
                        GLES20.glDisableVertexAttribArray(simpleAPos);
                        GLES20.glDisableVertexAttribArray(simpleAUV);
                        flatMode = true;
                    } else {
                        flatMode = true;
                    }
                    if (flatMode) {
                        GLES20.glUseProgram(progFlat);
                        GLES20.glEnableVertexAttribArray(flatAPos);
                        GLES20.glEnableVertexAttribArray(flatAUV);
                        quadPosUnit.position(0);
                        quadUV.position(0);
                        GLES20.glVertexAttribPointer(flatAPos, 3, GLES20.GL_FLOAT, false, 0, quadPosUnit);
                        GLES20.glVertexAttribPointer(flatAUV, 2, GLES20.GL_FLOAT, false, 0, quadUV);
                    } else {
                        beginSimple(true);
                    }
                }
                if ((i & 3) == 0) {
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, streamTex[(i >> 2) & 3]);
                }
                if ((i & 7) == 0) {
                    if (((i >> 3) & 1) == 0) {
                        GLES20.glDisable(GLES20.GL_BLEND);
                    } else {
                        GLES20.glEnable(GLES20.GL_BLEND);
                        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
                    }
                }
                if ((i & 15) == 0) {
                    if (((i >> 4) & 1) == 0) {
                        GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
                    } else {
                        GLES20.glEnable(GLES20.GL_SCISSOR_TEST);
                        int sx = (i * 7) % Math.max(1, Math.min(64, width / 8));
                        int sy = (i * 3) % Math.max(1, Math.min(32, height / 8));
                        GLES20.glScissor(sx, sy, Math.max(1, width - sx * 2), Math.max(1, height - sy * 2));
                    }
                }
                float a = i * 0.6180339f + tSec * (0.12f + (i % 5) * 0.03f);
                float cx = (float) Math.sin(a * 1.7f) * 0.94f;
                float cy = (float) Math.cos(a * 1.3f) * 0.92f;
                float sz = 0.012f + 0.009f * (float) ((i * 7) % 5);
                float rot = (a * 57.2958f) + frame * 0.2f;
                Matrix.setIdentityM(mvp, 0);
                Matrix.translateM(mvp, 0, cx, cy, 0f);
                Matrix.rotateM(mvp, 0, rot, 0f, 0f, 1f);
                Matrix.scaleM(mvp, 0, sz * 1.7f, sz, 1f);
                float[] col = palette[i % palette.length];
                if (flatMode) {
                    GLES20.glUniformMatrix4fv(flatMVP, 1, false, mvp, 0);
                    GLES20.glUniform4f(flatTint, col[0], col[1], col[2], 1f);
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6);
                } else {
                    GLES20.glUniformMatrix4fv(simpleMVP, 1, false, mvp, 0);
                    GLES20.glUniform4f(simpleTint, col[0], col[1], col[2], 1f);
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6);
                }
            }
            if (flatMode) {
                GLES20.glDisableVertexAttribArray(flatAPos);
                GLES20.glDisableVertexAttribArray(flatAUV);
            } else {
                GLES20.glDisableVertexAttribArray(simpleAPos);
                GLES20.glDisableVertexAttribArray(simpleAUV);
            }
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glDisable(GLES20.GL_SCISSOR_TEST);
        }

        void doSmallUploads(int frame) {
            int texN = Math.max(64, uploadSize);
            int posRange = Math.max(1, texN - uploadSize + 1);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            for (int k = 0; k < uploads; k++) {
                int tex = streamTex[k & 3];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
                smallUploadBuf.put(0, (byte) ((frame + k * 13) & 0xff));
                smallUploadBuf.put(1, (byte) ((frame * 3 + k * 7) & 0xff));
                smallUploadBuf.position(0);
                int ox = (frame * 3 + k * 7) % posRange;
                int oy = (frame * 5 + k * 11) % posRange;
                GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, ox, oy, uploadSize, uploadSize,
                        GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, smallUploadBuf);
            }
        }

        void doBufferUpdates(int frame) {
            doBufferUpdatesCount(frame, bufUpdates);
        }

        void doBufferUpdatesCount(int frame, int count) {
            if (count <= 0) return;
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, smallDynVbo);
            for (int k = 0; k < count; k++) {
                bufUpdateSrc.put(0, (byte) ((frame + k * 17) & 0xff));
                bufUpdateSrc.put(1, (byte) ((frame * 5 + k) & 0xff));
                bufUpdateSrc.position(0);
                int off = (k * 2048) % 65536;
                GLES20.glBufferSubData(GLES20.GL_ARRAY_BUFFER, off, 2048, bufUpdateSrc);
            }
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        }

        void drawSmallUpload(float tSec, int frame) {
            GLES20.glViewport(0, 0, width, height);
            doSmallUploads(frame);
            doBufferUpdates(frame);
            // Interspersed create/destroy churn every 2 frames.
            if ((frame & 1) == 0) {
                int[] t = new int[1];
                GLES20.glGenTextures(1, t, 0);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
                burstBuf.position(0);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 16, 16, 0,
                        GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, burstBuf);
                GLES20.glDeleteTextures(1, t, 0);
                int[] b = new int[1];
                GLES20.glGenBuffers(1, b, 0);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, b[0]);
                burstBuf.position(0);
                GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 2048, burstBuf, GLES20.GL_DYNAMIC_DRAW);
                GLES20.glDeleteBuffers(1, b, 0);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
            }
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glClearColor(0.05f, 0.085f, 0.13f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            float[] mvp = new float[16];
            beginSimple(true);
            for (int i = 0; i < 16; i++) {
                int gx = i & 3, gy = i >> 2;
                float cx = (gx - 1.5f) * 0.46f;
                float cy = (gy - 1.5f) * 0.46f;
                float s = 0.42f + 0.03f * (float) Math.sin(tSec * 1.7f + i);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, streamTex[i & 3]);
                Matrix.setIdentityM(mvp, 0);
                Matrix.translateM(mvp, 0, cx, cy, 0f);
                Matrix.rotateM(mvp, 0, tSec * 18f + i * 17f, 0f, 0f, 1f);
                Matrix.scaleM(mvp, 0, s * 1.25f, s, 1f);
                GLES20.glUniformMatrix4fv(simpleMVP, 1, false, mvp, 0);
                GLES20.glUniform4f(simpleTint, 0.95f, 0.97f, 0.94f, 1f);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6);
            }
            endSimple();
        }

        void drawStream(float tSec, int frame) {
            doSmallUploads(frame);
            doBufferUpdates(frame);
            if ((frame & 3) == 0) {
                int[] t = new int[1];
                GLES20.glGenTextures(1, t, 0);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0]);
                burstBuf.position(0);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 16, 16, 0,
                        GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, burstBuf);
                GLES20.glDeleteTextures(1, t, 0);
                int[] b = new int[1];
                GLES20.glGenBuffers(1, b, 0);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, b[0]);
                burstBuf.position(0);
                GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 4096, burstBuf, GLES20.GL_DYNAMIC_DRAW);
                GLES20.glDeleteBuffers(1, b, 0);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
            }
            GLES20.glViewport(0, 0, width, height);
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glClearColor(0.04f, 0.085f, 0.13f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
            float[] vp = new float[16];
            float cx = (float) Math.sin(tSec * 0.33f) * 2.0f;
            float cz = 8.3f - (float) Math.cos(tSec * 0.27f) * 0.7f;
            cameraMatrices(vp, cx, 2.1f, cz, 0f, -0.6f, 0f, 55f);
            drawTerrain(vp, streamTex[(frame >> 1) & 3], streamTex[((frame >> 1) + 1) & 3]);
        }

        void drawForest(float tSec, int frame) {
            final int n = Math.min(4096, sceneItems(2000));
            GLES20.glViewport(0, 0, width, height);
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            GLES20.glDepthMask(false);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
            GLES20.glDisable(GLES20.GL_CULL_FACE);
            GLES20.glClearColor(0.07f, 0.12f, 0.11f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
            float[] vp = new float[16];
            float cx = (float) Math.sin(tSec * 0.28f) * 0.7f;
            cameraMatrices(vp, cx, 0.4f, 6.6f, 0f, 0.0f, -1.5f, 55f);
            float[] model = new float[16];
            float[] mvp = new float[16];
            if (forestObj == null || forestObjN != n) buildForestLayout(n);
            float[] obj = forestObj;
            GLES20.glUseProgram(progAlpha);
            GLES20.glUniform1i(alphaTex, 0);
            GLES20.glEnableVertexAttribArray(alphaAPos);
            GLES20.glEnableVertexAttribArray(alphaAUV);
            quadPosUnit.position(0);
            quadUV.position(0);
            GLES20.glVertexAttribPointer(alphaAPos, 3, GLES20.GL_FLOAT, false, 0, quadPosUnit);
            GLES20.glVertexAttribPointer(alphaAUV, 2, GLES20.GL_FLOAT, false, 0, quadUV);
            for (int i = 0; i < n; i++) {
                if ((i & 3) == 0) {
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ((i >> 2) & 1) == 0 ? envTexA : envTexB);
                    if (((i >> 2) & 1) == 0) {
                        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
                    } else {
                        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE);
                    }
                }
                float x = obj[i * 6], y = obj[i * 6 + 1], z = obj[i * 6 + 2];
                float sc = obj[i * 6 + 3], rot = obj[i * 6 + 4], c = obj[i * 6 + 5];
                Matrix.setIdentityM(model, 0);
                Matrix.translateM(model, 0, x + 0.15f * (float) Math.sin(tSec * 0.8f + i),
                        y, z);
                Matrix.rotateM(model, 0, rot + tSec * (10f + (i & 7) * 3f), 0f, 0f, 1f);
                Matrix.scaleM(model, 0, sc * 1.15f, sc, 1f);
                Matrix.multiplyMM(mvp, 0, vp, 0, model, 0);
                GLES20.glUniformMatrix4fv(alphaMVP, 1, false, mvp, 0);
                if ((i & 1) == 0) {
                    GLES20.glUniform4f(alphaTint, 0.55f + 0.3f * c, 0.92f, 0.38f, 0.78f);
                } else {
                    GLES20.glUniform4f(alphaTint, 0.82f + 0.12f * c, 0.68f + 0.2f * c, 0.28f, 0.78f);
                }
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6);
            }
            GLES20.glDisableVertexAttribArray(alphaAPos);
            GLES20.glDisableVertexAttribArray(alphaAUV);
            GLES20.glDepthMask(true);
            GLES20.glDisable(GLES20.GL_BLEND);
        }

        void drawParticles(float tSec, int frame) {
            final int n = Math.min(6000, sceneItems(2000));
            GLES20.glViewport(0, 0, width, height);
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            GLES20.glDepthMask(false);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE);
            GLES20.glDisable(GLES20.GL_CULL_FACE);
            GLES20.glClearColor(0.045f, 0.075f, 0.13f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
            float[] vp = new float[16];
            cameraMatrices(vp, 0f, 0.2f, 7.2f, 0f, 0f, 0f, 55f);
            if (particleObj == null || particleObjN != n) buildParticleLayout(n);
            float[] obj = particleObj;
            float[] model = new float[16];
            float[] mvp = new float[16];
            GLES20.glUseProgram(progAlpha);
            GLES20.glUniform1i(alphaTex, 0);
            GLES20.glEnableVertexAttribArray(alphaAPos);
            GLES20.glEnableVertexAttribArray(alphaAUV);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, particleTex);
            quadPosUnit.position(0);
            quadUV.position(0);
            GLES20.glVertexAttribPointer(alphaAPos, 3, GLES20.GL_FLOAT, false, 0, quadPosUnit);
            GLES20.glVertexAttribPointer(alphaAUV, 2, GLES20.GL_FLOAT, false, 0, quadUV);
            for (int i = 0; i < n; i++) {
                if ((i & 15) == 0) {
                    if (((i >> 4) & 1) == 0) {
                        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE);
                    } else {
                        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
                    }
                }
                float x = obj[i * 6], y = obj[i * 6 + 1], z = obj[i * 6 + 2];
                float sc = obj[i * 6 + 3], rot = obj[i * 6 + 4], ph = obj[i * 6 + 5];
                float px = x + (float) Math.sin(tSec * (0.4f + (i % 11) * 0.04f) + ph) * 0.35f;
                float py = y + (float) Math.cos(tSec * (0.33f + (i % 7) * 0.05f) + ph) * 0.28f;
                Matrix.setIdentityM(model, 0);
                Matrix.translateM(model, 0, px, py, z);
                Matrix.rotateM(model, 0, rot + tSec * 24f, 0f, 0f, 1f);
                Matrix.scaleM(model, 0, sc, sc, 1f);
                Matrix.multiplyMM(mvp, 0, vp, 0, model, 0);
                GLES20.glUniformMatrix4fv(alphaMVP, 1, false, mvp, 0);
                if ((i & 2) == 0) {
                    GLES20.glUniform4f(alphaTint, 0.85f, 0.72f, 0.22f, 0.85f);
                } else {
                    GLES20.glUniform4f(alphaTint, 0.25f, 0.78f, 0.88f, 0.85f);
                }
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6);
            }
            GLES20.glDisableVertexAttribArray(alphaAPos);
            GLES20.glDisableVertexAttribArray(alphaAUV);
            GLES20.glDepthMask(true);
            GLES20.glDisable(GLES20.GL_BLEND);
        }

        void drawPostPass(int targetFbo, int srcTex, int mode, int outW, int outH) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, targetFbo);
            GLES20.glViewport(0, 0, outW, outH);
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glUseProgram(progPost);
            GLES20.glUniform1i(postTex, 0);
            GLES20.glUniform1i(postMode, mode);
            GLES20.glUniform2f(postTexel, 1f / Math.max(1, outW), 1f / Math.max(1, outH));
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, srcTex);
            quadFullPos.position(0);
            fullUV.position(0);
            GLES20.glEnableVertexAttribArray(postAPos);
            GLES20.glEnableVertexAttribArray(postAUV);
            GLES20.glVertexAttribPointer(postAPos, 3, GLES20.GL_FLOAT, false, 0, quadFullPos);
            GLES20.glVertexAttribPointer(postAUV, 2, GLES20.GL_FLOAT, false, 0, fullUV);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(postAPos);
            GLES20.glDisableVertexAttribArray(postAUV);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        }

        void drawPost(float tSec, int frame) {
            ensurePostFbo();
            int w = postFboW, h = postFboH;
            // 1) scene into offscreen FBO A
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, postFboA);
            GLES20.glViewport(0, 0, w, h);
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glClearColor(0.035f, 0.065f, 0.11f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
            float[] vp = new float[16];
            cameraMatrices(vp, (float) Math.sin(tSec * 0.3f) * 1.5f, 2.3f, 8.6f,
                    0f, -0.6f, 0f, 55f);
            drawTerrain(vp, texId, streamTex[2]);
            int cubesN = Math.max(16, cubes);
            float[] proj = new float[16], view = new float[16], vp2 = new float[16];
            Matrix.perspectiveM(proj, 0, 55f, (float) w / Math.max(1, h), 0.2f, 60f);
            Matrix.setLookAtM(view, 0, 0f, 1.7f, 8.2f, 0f, -0.5f, 0f, 0f, 1f, 0f);
            Matrix.multiplyMM(vp2, 0, proj, 0, view, 0);
            float[] model = new float[16], mvp = new float[16];
            int gx = (int) Math.ceil(Math.sqrt(cubesN));
            beginSimple(false);
            for (int i = 0; i < cubesN; i++) {
                int ix = i % gx, iy = i / gx;
                float x = (ix - (gx - 1) * 0.5f) * 0.65f;
                float y = (iy - (gx - 1) * 0.5f) * 0.65f - 0.9f;
                Matrix.setIdentityM(model, 0);
                Matrix.translateM(model, 0, x, y, -1.2f + 0.3f * (float) Math.sin(tSec + i * 0.37f));
                Matrix.rotateM(model, 0, tSec * 65f + i * 31f, 1f, 1f, 0.45f);
                Matrix.scaleM(model, 0, 0.5f, 0.5f, 0.5f);
                Matrix.multiplyMM(mvp, 0, vp2, 0, model, 0);
                drawSimpleNow(mvp, (i % 9) / 9f, GLES20.GL_TRIANGLES, 36);
            }
            endSimple();
            // 2) separable blur H (A->B), V (B->A), composite (A->window)
            drawPostPass(postFboB, postTexA, 0, w, h);
            drawPostPass(postFboA, postTexB, 1, w, h);
            drawPostPass(0, postTexA, 2, width, height);
        }

        // Coastline: standalone pressure scene modeled on Antutu 3D Lite's
        // SceneName=Coastline mid-run dip (single heavy phase, no base/dip
        // switching): terrain + 4x 1024x1024 RGBA/Depth16 shadow-map RTs,
        // dense alpha-tested foliage overdraw, additive particle overlay,
        // 4-post-pass chain, and streaming-style small texture/buffer uploads.
        void drawCoastTerrain(float[] vp, int texA, int texB) {
            drawTerrain(vp, texA, texB);
            statProgSwitches++;
            statDraws += terrainChunks.length;
            statTris += terrainTotalTris;
            statTexBinds += terrainChunks.length;
        }

        void coastPostPass(int targetFbo, int srcTex, int mode, int outW, int outH) {
            drawPostPass(targetFbo, srcTex, mode, outW, outH);
            statFboSwitches++;
            statProgSwitches++;
            statDraws++;
            statTris += 2;
            statTexBinds++;
        }

        void drawShadowCascade(int cascade) {
            if (cascade < 0 || cascade >= 4) return;
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, shadowFbo[cascade]);
            statFboSwitches++;
            GLES20.glViewport(0, 0, shadowFboW, shadowFboH);
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            GLES20.glDepthMask(true);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glClearColor(0.02f, 0.03f, 0.04f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
            float[] vp = new float[16];
            float lx = 4.0f + cascade * 2.2f;
            float ly = 5.5f + cascade * 1.3f;
            float lz = 6.5f - cascade * 0.9f;
            cameraMatrices(vp, lx, ly, lz, 0f, -0.6f, 0f, 52f);
            drawCoastTerrain(vp, streamTex[2], streamTex[3]);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        }

        void drawCoastFoliageOverlay(float tSec, int n) {
            if (forestObj == null || forestObjN != n) buildForestLayout(n);
            float[] vp = new float[16];
            float cx = (float) Math.sin(tSec * 0.28f) * 0.7f;
            cameraMatrices(vp, cx, 0.4f, 6.6f, 0f, 0.0f, -1.5f, 55f);
            float[] model = new float[16];
            float[] mvp = new float[16];
            float[] obj = forestObj;
            GLES20.glUseProgram(progAlpha);
            statProgSwitches++;
            GLES20.glUniform1i(alphaTex, 0);
            GLES20.glEnableVertexAttribArray(alphaAPos);
            GLES20.glEnableVertexAttribArray(alphaAUV);
            quadPosUnit.position(0);
            quadUV.position(0);
            GLES20.glVertexAttribPointer(alphaAPos, 3, GLES20.GL_FLOAT, false, 0, quadPosUnit);
            GLES20.glVertexAttribPointer(alphaAUV, 2, GLES20.GL_FLOAT, false, 0, quadUV);
            for (int i = 0; i < n; i++) {
                if ((i & 3) == 0) {
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,
                            ((i >> 2) & 1) == 0 ? envTexA : envTexB);
                    statTexBinds++;
                    if (((i >> 2) & 1) == 0) {
                        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
                    } else {
                        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE);
                    }
                }
                float x = obj[i * 6], y = obj[i * 6 + 1], z = obj[i * 6 + 2];
                float sc = obj[i * 6 + 3], rot = obj[i * 6 + 4], c = obj[i * 6 + 5];
                Matrix.setIdentityM(model, 0);
                Matrix.translateM(model, 0, x + 0.15f * (float) Math.sin(tSec * 0.8f + i),
                        y, z);
                Matrix.rotateM(model, 0, rot + tSec * (10f + (i & 7) * 3f), 0f, 0f, 1f);
                Matrix.scaleM(model, 0, sc * 1.15f, sc, 1f);
                Matrix.multiplyMM(mvp, 0, vp, 0, model, 0);
                GLES20.glUniformMatrix4fv(alphaMVP, 1, false, mvp, 0);
                if ((i & 1) == 0) {
                    GLES20.glUniform4f(alphaTint, 0.55f + 0.3f * c, 0.92f, 0.38f, 0.78f);
                } else {
                    GLES20.glUniform4f(alphaTint, 0.82f + 0.12f * c, 0.68f + 0.2f * c, 0.28f, 0.78f);
                }
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6);
                statDraws++;
                statTris += 2;
                statBlendDraws++;
            }
            GLES20.glDisableVertexAttribArray(alphaAPos);
            GLES20.glDisableVertexAttribArray(alphaAUV);
        }

        void drawCoastParticleOverlay(float tSec, int n) {
            if (particleObj == null || particleObjN != n) buildParticleLayout(n);
            float[] vp = new float[16];
            cameraMatrices(vp, 0f, 0.2f, 7.2f, 0f, 0f, 0f, 55f);
            float[] obj = particleObj;
            float[] model = new float[16];
            float[] mvp = new float[16];
            GLES20.glUseProgram(progAlpha);
            statProgSwitches++;
            GLES20.glUniform1i(alphaTex, 0);
            GLES20.glEnableVertexAttribArray(alphaAPos);
            GLES20.glEnableVertexAttribArray(alphaAUV);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, particleTex);
            statTexBinds++;
            quadPosUnit.position(0);
            quadUV.position(0);
            GLES20.glVertexAttribPointer(alphaAPos, 3, GLES20.GL_FLOAT, false, 0, quadPosUnit);
            GLES20.glVertexAttribPointer(alphaAUV, 2, GLES20.GL_FLOAT, false, 0, quadUV);
            for (int i = 0; i < n; i++) {
                if ((i & 15) == 0) {
                    if (((i >> 4) & 1) == 0) {
                        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE);
                    } else {
                        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
                    }
                }
                float x = obj[i * 6], y = obj[i * 6 + 1], z = obj[i * 6 + 2];
                float sc = obj[i * 6 + 3], rot = obj[i * 6 + 4], ph = obj[i * 6 + 5];
                float px = x + (float) Math.sin(tSec * (0.4f + (i % 11) * 0.04f) + ph) * 0.35f;
                float py = y + (float) Math.cos(tSec * (0.33f + (i % 7) * 0.05f) + ph) * 0.28f;
                Matrix.setIdentityM(model, 0);
                Matrix.translateM(model, 0, px, py, z);
                Matrix.rotateM(model, 0, rot + tSec * 24f, 0f, 0f, 1f);
                Matrix.scaleM(model, 0, sc, sc, 1f);
                Matrix.multiplyMM(mvp, 0, vp, 0, model, 0);
                GLES20.glUniformMatrix4fv(alphaMVP, 1, false, mvp, 0);
                if ((i & 2) == 0) {
                    GLES20.glUniform4f(alphaTint, 0.85f, 0.72f, 0.22f, 0.85f);
                } else {
                    GLES20.glUniform4f(alphaTint, 0.25f, 0.78f, 0.88f, 0.85f);
                }
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6);
                statDraws++;
                statTris += 2;
                statBlendDraws++;
            }
            GLES20.glDisableVertexAttribArray(alphaAPos);
            GLES20.glDisableVertexAttribArray(alphaAUV);
        }

        void drawCoastline(float tSec, int frame) {
            ensurePostFbo();
            ensureShadowFbos();
            statPhase = "pressure";
            final int base = Math.min(3000, sceneItems(2000));

            for (int c = 0; c < 4; c++) drawShadowCascade(c);

            // Main scene pass into offscreen FBO A (terrain + alpha foliage).
            int w = postFboW, h = postFboH;
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, postFboA);
            statFboSwitches++;
            GLES20.glViewport(0, 0, w, h);
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            GLES20.glDepthMask(true);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glClearColor(0.035f, 0.065f, 0.11f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
            float[] vp = new float[16];
            float cx = (float) Math.sin(tSec * 0.28f) * 2.1f;
            float cz = 8.8f - (float) Math.cos(tSec * 0.23f) * 0.8f;
            cameraMatrices(vp, cx, 2.2f + 0.25f * (float) Math.sin(tSec * 0.55f), cz,
                    0f, -0.6f, 0f, 55f);
            drawCoastTerrain(vp, streamTex[2], streamTex[3]);

            int foliageN = Math.min(4096, base * 2);
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            GLES20.glDepthMask(false);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
            GLES20.glDisable(GLES20.GL_CULL_FACE);
            drawCoastFoliageOverlay(tSec, foliageN);
            GLES20.glDepthMask(true);

            // Streaming-style small texture/buffer uploads every frame.
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            for (int k = 0; k < uploads; k++) {
                int tex = streamTex[k & 3];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
                smallUploadBuf.put(0, (byte) ((frame + k * 13) & 0xff));
                smallUploadBuf.put(1, (byte) ((frame * 3 + k * 7) & 0xff));
                smallUploadBuf.position(0);
                int n2 = Math.max(64, uploadSize);
                int pr = Math.max(1, n2 - uploadSize + 1);
                int ox = (frame * 3 + k * 7) % pr;
                int oy = (frame * 5 + k * 11) % pr;
                GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, ox, oy, uploadSize, uploadSize,
                        GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, smallUploadBuf);
            }
            doBufferUpdatesCount(frame, bufUpdates);

            // Post chain: 4 passes, then composite.
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glDisable(GLES20.GL_BLEND);
            for (int p = 0; p < 2; p++) {
                coastPostPass(postFboB, postTexA, 0, w, h);
                coastPostPass(postFboA, postTexB, 1, w, h);
            }
            coastPostPass(0, postTexA, 2, width, height);

            // Foreground additive particles on the final window surface.
            int partN = Math.min(6000, base * 2);
            GLES20.glEnable(GLES20.GL_BLEND);
            GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE);
            GLES20.glDepthMask(false);
            drawCoastParticleOverlay(tSec, partN);
            GLES20.glDepthMask(true);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        }

        void drawPacedSwap(float tSec, int frame) {
            GLES20.glViewport(0, 0, width, height);
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glClearColor(0.055f, 0.09f, 0.15f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
            float[] proj = new float[16], view = new float[16], vp = new float[16];
            Matrix.perspectiveM(proj, 0, 55f, (float) width / Math.max(1, height), 0.2f, 50f);
            Matrix.setLookAtM(view, 0, 0f, 0.6f, 7.2f, 0f, 0f, 0f, 0f, 1f, 0f);
            Matrix.multiplyMM(vp, 0, proj, 0, view, 0);
            int n = Math.min(96, sceneItems(24));
            float[] model = new float[16], mvp = new float[16];
            beginSimple(false);
            for (int i = 0; i < n; i++) {
                float ang = i * 2.39996f + tSec * 0.35f;
                float rad = 0.6f + (i % 7) * 0.24f;
                float x = (float) Math.cos(ang) * rad;
                float y = (float) Math.sin(ang * 1.1f) * rad * 0.55f;
                float z = (float) Math.sin(ang * 0.7f) * 1.6f;
                Matrix.setIdentityM(model, 0);
                Matrix.translateM(model, 0, x, y, z);
                Matrix.rotateM(model, 0, tSec * 40f + i * 29f, 1f, 1f, 0.4f);
                Matrix.scaleM(model, 0, 0.30f, 0.30f, 0.30f);
                Matrix.multiplyMM(mvp, 0, vp, 0, model, 0);
                drawSimpleNow(mvp, (i % 10) / 10f, GLES20.GL_TRIANGLES, 36);
            }
            endSimple();
        }

        void drawVerify(float tSec, int frame) {
            GLES20.glViewport(0, 0, width, height);
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glClearColor(0.055f, 0.095f, 0.15f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            float[] mvp = new float[16];
            GLES20.glUseProgram(progFlat);
            GLES20.glEnableVertexAttribArray(flatAPos);
            GLES20.glEnableVertexAttribArray(flatAUV);
            quadPosUnit.position(0);
            quadUV.position(0);
            GLES20.glVertexAttribPointer(flatAPos, 3, GLES20.GL_FLOAT, false, 0, quadPosUnit);
            GLES20.glVertexAttribPointer(flatAUV, 2, GLES20.GL_FLOAT, false, 0, quadUV);
            // Three known color blocks: green, blue, yellow (no magenta).
            float[][] blocks = {
                    { -0.5f, 0f, 0.25f, 0.15f, 0.85f, 0.35f },
                    { 0.5f, 0f, 0.10f, 0.42f, 0.90f, 0.35f },
                    { 0f, 0f, 0.90f, 0.78f, 0.15f, 0.22f }
            };
            for (int i = 0; i < blocks.length; i++) {
                float[] b = blocks[i];
                Matrix.setIdentityM(mvp, 0);
                Matrix.translateM(mvp, 0, b[0], b[1], 0f);
                Matrix.scaleM(mvp, 0, b[2] * 2f, b[2] * 2f, 1f);
                GLES20.glUniformMatrix4fv(flatMVP, 1, false, mvp, 0);
                GLES20.glUniform4f(flatTint, b[3], b[4], b[5], 1f);
                GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 6);
            }
            GLES20.glDisableVertexAttribArray(flatAPos);
            GLES20.glDisableVertexAttribArray(flatAUV);
        }

        void drawActiveScene(String name, float tSec, int frame) {
            if (name.equals("terrain")) {
                GLES20.glViewport(0, 0, width, height);
                GLES20.glEnable(GLES20.GL_DEPTH_TEST);
                GLES20.glDisable(GLES20.GL_BLEND);
                GLES20.glClearColor(0.04f, 0.08f, 0.14f, 1f);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
                float[] vp = new float[16];
                float cx = (float) Math.sin(tSec * 0.28f) * 2.1f;
                float cz = 8.8f - (float) Math.cos(tSec * 0.23f) * 0.8f;
                cameraMatrices(vp, cx, 2.2f + 0.25f * (float) Math.sin(tSec * 0.55f), cz,
                        0f, -0.6f, 0f, 55f);
                drawTerrain(vp, streamTex[0], streamTex[2]);
            } else if (name.equals("forest")) {
                drawForest(tSec, frame);
            } else if (name.equals("post")) {
                drawPost(tSec, frame);
            } else if (name.equals("stream")) {
                drawStream(tSec, frame);
            } else if (name.equals("particles")) {
                drawParticles(tSec, frame);
            } else if (name.equals("coastline")) {
                drawCoastline(tSec, frame);
            } else {
                GLES20.glClearColor(0.05f, 0.09f, 0.15f, 1f);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            }
        }

        void drawFrameRender(int frame, float tSec) {
            if (scene.equals("submit")) { drawSubmit(tSec, frame); return; }
            if (scene.equals("small-upload")) { drawSmallUpload(tSec, frame); return; }
            if (scene.equals("paced-swap")) { drawPacedSwap(tSec, frame); return; }
            if (scene.equals("verify")) { drawVerify(tSec, frame); return; }
            if (scene.equals("coastline")) { drawCoastline(tSec, frame); return; }
            GLES20.glViewport(0, 0, width, height);
            if (scene.equals("clear")) {
                GLES20.glClearColor(0.1f + 0.5f * Math.abs((float) Math.sin(tSec)),
                        0.2f, 0.3f + 0.4f * Math.abs((float) Math.cos(tSec * 1.3)), 1.0f);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
                return;
            }
            if (scene.equals("fill")) {
                GLES20.glDisable(GLES20.GL_DEPTH_TEST);
                GLES20.glUseProgram(progHeavy);
                GLES20.glUniform1f(heavyTime, tSec);
                GLES20.glEnableVertexAttribArray(heavyAPos);
                GLES20.glEnableVertexAttribArray(heavyAUV);
                quadFullPos.position(0);
                fullUV.position(0);
                GLES20.glVertexAttribPointer(heavyAPos, 3, GLES20.GL_FLOAT, false, 0, quadFullPos);
                GLES20.glVertexAttribPointer(heavyAUV, 2, GLES20.GL_FLOAT, false, 0, fullUV);
                for (int p = 0; p < passes; p++) {
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
                }
                GLES20.glDisableVertexAttribArray(heavyAPos);
                GLES20.glDisableVertexAttribArray(heavyAUV);
                return;
            }
            if (scene.equals("mix")) { drawMix(tSec); return; }
            if (scene.equals("tex")) { drawTex(frame, tSec); return; }
            if (scene.equals("fbo")) { drawFbo(tSec); return; }
            if (scene.equals("es3")) { drawEs3(tSec); return; }
            GLES20.glClearColor(0.02f, 0.02f, 0.05f, 1.0f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
            float[] mvp = new float[16];
            if (scene.equals("draws")) {
                GLES20.glDisable(GLES20.GL_DEPTH_TEST);
                beginSimple(true);
                for (int i = 0; i < quads; i++) {
                    float a = (float) (i * 0.37 + tSec * (0.3 + (i % 7) * 0.13));
                    float cx = (float) Math.sin(a * 1.7f) * 0.8f;
                    float cy = (float) Math.cos(a * 1.3f) * 0.6f;
                    float sc = 0.05f + 0.04f * ((i % 5) + 1);
                    Matrix.setIdentityM(mvp, 0);
                    Matrix.translateM(mvp, 0, cx, cy, 0f);
                    Matrix.rotateM(mvp, 0, (float) Math.toDegrees(a), 0f, 0f, 1f);
                    Matrix.scaleM(mvp, 0, sc * 1.6f, sc, 1f);
                    drawSimpleNow(mvp, (i % 11) / 10.0f, GLES20.GL_TRIANGLES, 6);
                }
                endSimple();
            } else { // mesh
                GLES20.glEnable(GLES20.GL_DEPTH_TEST);
                float[] proj = new float[16];
                float[] view = new float[16];
                Matrix.perspectiveM(proj, 0, 60f, (float) width / (float) Math.max(1, height), 0.1f, 50f);
                Matrix.setLookAtM(view, 0, 0f, 0f, 6f, 0f, 0f, 0f, 0f, 1f, 0f);
                float[] vp = new float[16];
                Matrix.multiplyMM(vp, 0, proj, 0, view, 0);
                int n = cubes;
                int gx = (int) Math.ceil(Math.sqrt(n));
                float[] model = new float[16];
                beginSimple(false);
                for (int i = 0; i < n; i++) {
                    int ix = i % gx, iy = i / gx;
                    float x = (ix - (gx - 1) * 0.5f) * 1.05f;
                    float y = (iy - (gx - 1) * 0.5f) * 1.05f;
                    Matrix.setIdentityM(model, 0);
                    Matrix.translateM(model, 0, x, y, (float) Math.sin(tSec + i * 0.3) * 0.4f);
                    Matrix.rotateM(model, 0, tSec * 40f + i * 23f, 1f, 1f, 0.3f);
                    Matrix.multiplyMM(mvp, 0, vp, 0, model, 0);
                    drawSimpleNow(mvp, (i % 9) / 8.0f, GLES20.GL_TRIANGLES, 36);
                }
                endSimple();
            }
        }

        // Combined load: heavy fullscreen passes + many small draws + mesh.
        // Intended as the "high pressure" scene (passes/quads/cubes all used).
        void drawMix(float tSec) {
            GLES20.glViewport(0, 0, width, height);
            GLES20.glClearColor(0.02f, 0.02f, 0.05f, 1.0f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);

            // 1) heavy fragment passes (fullscreen)
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glUseProgram(progHeavy);
            GLES20.glUniform1f(heavyTime, tSec);
            GLES20.glEnableVertexAttribArray(heavyAPos);
            GLES20.glEnableVertexAttribArray(heavyAUV);
            quadFullPos.position(0);
            fullUV.position(0);
            GLES20.glVertexAttribPointer(heavyAPos, 3, GLES20.GL_FLOAT, false, 0, quadFullPos);
            GLES20.glVertexAttribPointer(heavyAUV, 2, GLES20.GL_FLOAT, false, 0, fullUV);
            for (int p = 0; p < passes; p++) {
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            }
            GLES20.glDisableVertexAttribArray(heavyAPos);
            GLES20.glDisableVertexAttribArray(heavyAUV);

            // 2) many small textured quads
            float[] mvp = new float[16];
            beginSimple(true);
            for (int i = 0; i < quads; i++) {
                float a = (float) (i * 0.37 + tSec * (0.3 + (i % 7) * 0.13));
                float cx = (float) Math.sin(a * 1.7f) * 0.8f;
                float cy = (float) Math.cos(a * 1.3f) * 0.6f;
                float sc = 0.05f + 0.04f * ((i % 5) + 1);
                Matrix.setIdentityM(mvp, 0);
                Matrix.translateM(mvp, 0, cx, cy, 0f);
                Matrix.rotateM(mvp, 0, (float) Math.toDegrees(a), 0f, 0f, 1f);
                Matrix.scaleM(mvp, 0, sc * 1.6f, sc, 1f);
                drawSimpleNow(mvp, (i % 11) / 10.0f, GLES20.GL_TRIANGLES, 6);
            }
            endSimple();

            // 3) spinning cube mesh
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            float[] proj = new float[16];
            float[] view = new float[16];
            Matrix.perspectiveM(proj, 0, 60f, (float) width / (float) Math.max(1, height), 0.1f, 50f);
            Matrix.setLookAtM(view, 0, 0f, 0f, 6f, 0f, 0f, 0f, 0f, 1f, 0f);
            float[] vp = new float[16];
            Matrix.multiplyMM(vp, 0, proj, 0, view, 0);
            int n = cubes;
            int gx = (int) Math.ceil(Math.sqrt(n));
            float[] model = new float[16];
            beginSimple(false);
            for (int i = 0; i < n; i++) {
                int ix = i % gx, iy = i / gx;
                float x = (ix - (gx - 1) * 0.5f) * 1.05f;
                float y = (iy - (gx - 1) * 0.5f) * 1.05f;
                Matrix.setIdentityM(model, 0);
                Matrix.translateM(model, 0, x, y, (float) Math.sin(tSec + i * 0.3) * 0.4f);
                Matrix.rotateM(model, 0, tSec * 40f + i * 23f, 1f, 1f, 0.3f);
                Matrix.multiplyMM(mvp, 0, vp, 0, model, 0);
                drawSimpleNow(mvp, (i % 9) / 8.0f, GLES20.GL_TRIANGLES, 36);
            }
            endSimple();
        }

        // Texture streaming: uploads a texSize x texSize RGBA texture every
        // frame, then draws one fullscreen textured quad.
        void drawTex(int frame, float tSec) {
            int n = texSize;
            if (texDynId == 0) {
                texBB = ByteBuffer.allocateDirect(n * n * 4);
                for (int y = 0; y < n; y++) {
                    for (int x = 0; x < n; x++) {
                        int i = (y * n + x) * 4;
                        int chk = ((x >> 4) ^ (y >> 4)) & 1;
                        texBB.put(i, (byte) (x * 255 / Math.max(1, n - 1)));
                        texBB.put(i + 1, (byte) (y * 255 / Math.max(1, n - 1)));
                        texBB.put(i + 2, (byte) (chk == 0 ? 220 : 60));
                        texBB.put(i + 3, (byte) 255);
                    }
                }
                int[] t = new int[1];
                GLES20.glGenTextures(1, t, 0);
                texDynId = t[0];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texDynId);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_REPEAT);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_REPEAT);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, n, n, 0,
                        GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, texBB);
            }
            // touch a few bytes and re-upload the whole texture each frame
            texBB.put((frame * 263 + 7) % texBB.capacity(), (byte) frame);
            texBB.position(0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texDynId);
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, n, n,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, texBB);

            GLES20.glViewport(0, 0, width, height);
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glClearColor(0.02f, 0.02f, 0.05f, 1.0f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            float[] mvp = new float[16];
            beginSimple(true);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texDynId);
            Matrix.setIdentityM(mvp, 0);
            Matrix.scaleM(mvp, 0, 2f, 2f, 1f);
            drawSimpleNow(mvp, 0.8f, GLES20.GL_TRIANGLES, 6);
            endSimple();
        }

        // Offscreen FBO (RGBA texture + depth renderbuffer) -> draw textured fullscreen.
        void drawFbo(float tSec) {
            if (fboId == 0) {
                fboW = Math.max(1, width);
                fboH = Math.max(1, height);
                int[] t = new int[1];
                GLES20.glGenTextures(1, t, 0);
                fboTex = t[0];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, fboW, fboH, 0,
                        GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
                int[] rb = new int[1];
                GLES30.glGenRenderbuffers(1, rb, 0);
                fboRbo = rb[0];
                GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, fboRbo);
                GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_DEPTH_COMPONENT24, fboW, fboH);
                int[] fb = new int[1];
                GLES30.glGenFramebuffers(1, fb, 0);
                fboId = fb[0];
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId);
                GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                        GLES20.GL_TEXTURE_2D, fboTex, 0);
                GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT,
                        GLES30.GL_RENDERBUFFER, fboRbo);
                int st = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER);
                if (st != GLES30.GL_FRAMEBUFFER_COMPLETE) {
                    Log.e(TAG, "FBO incomplete status=0x" + Integer.toHexString(st));
                }
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
            }
            // 1) render into offscreen FBO
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fboId);
            GLES20.glViewport(0, 0, fboW, fboH);
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glClearColor(0.03f, 0.05f, 0.08f, 1.0f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
            GLES20.glUseProgram(progHeavy);
            GLES20.glUniform1f(heavyTime, tSec);
            GLES20.glEnableVertexAttribArray(heavyAPos);
            GLES20.glEnableVertexAttribArray(heavyAUV);
            quadFullPos.position(0);
            fullUV.position(0);
            GLES20.glVertexAttribPointer(heavyAPos, 3, GLES20.GL_FLOAT, false, 0, quadFullPos);
            GLES20.glVertexAttribPointer(heavyAUV, 2, GLES20.GL_FLOAT, false, 0, fullUV);
            for (int p = 0; p < passes; p++) {
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            }
            GLES20.glDisableVertexAttribArray(heavyAPos);
            GLES20.glDisableVertexAttribArray(heavyAUV);
            // 2) blit FBO texture to the window surface
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
            GLES20.glViewport(0, 0, width, height);
            GLES20.glClearColor(0.02f, 0.02f, 0.05f, 1.0f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            float[] mvp = new float[16];
            beginSimple(true);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex);
            Matrix.setIdentityM(mvp, 0);
            Matrix.scaleM(mvp, 0, 2f, 2f, 1f);
            drawSimpleNow(mvp, 0.9f, GLES20.GL_TRIANGLES, 6);
            endSimple();
        }

        // ES3 path: #version 300 es + VAO + VBO + glDrawArraysInstanced.
        void drawEs3(float tSec) {
            if (es3Prog == 0) {
                final String vs =
                        "#version 300 es\n" +
                        "in vec3 aPos;\n" +
                        "in vec2 aUV;\n" +
                        "out vec2 vUV;\n" +
                        "uniform mat4 uVP;\n" +
                        "void main(){\n" +
                        "  int id = gl_InstanceID;\n" +
                        "  float fx = float(id % 32) - 15.5;\n" +
                        "  float fy = float(id / 32) - 15.5;\n" +
                        "  vec3 p = aPos * 0.42 + vec3(fx, fy, 0.0);\n" +
                        "  vUV = aUV;\n" +
                        "  gl_Position = uVP * vec4(p, 1.0);\n" +
                        "}\n";
                final String fs =
                        "#version 300 es\n" +
                        "precision mediump float;\n" +
                        "in vec2 vUV;\n" +
                        "out vec4 oColor;\n" +
                        "uniform sampler2D uTex;\n" +
                        "void main(){ vec4 c = texture(uTex, vUV); oColor = vec4(c.rgb * 0.9, 1.0); }\n";
                es3Prog = link(vs, fs);
                if (es3Prog == 0) return;
                es3VP = GLES20.glGetUniformLocation(es3Prog, "uVP");
                es3Tex = GLES20.glGetUniformLocation(es3Prog, "uTex");
                es3PosLoc = GLES20.glGetAttribLocation(es3Prog, "aPos");
                es3UVLoc = GLES20.glGetAttribLocation(es3Prog, "aUV");
                float[] inter = new float[36 * 5];
                cubePos.position(0);
                cubeUV.position(0);
                for (int i = 0; i < 36; i++) {
                    inter[i * 5] = cubePos.get(i * 3);
                    inter[i * 5 + 1] = cubePos.get(i * 3 + 1);
                    inter[i * 5 + 2] = cubePos.get(i * 3 + 2);
                    inter[i * 5 + 3] = cubeUV.get(i * 2);
                    inter[i * 5 + 4] = cubeUV.get(i * 2 + 1);
                }
                int[] b = new int[1];
                GLES30.glGenBuffers(1, b, 0);
                es3Vbo = b[0];
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, es3Vbo);
                GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, inter.length * 4, fb(inter), GLES20.GL_STATIC_DRAW);
                int[] v = new int[1];
                GLES30.glGenVertexArrays(1, v, 0);
                es3Vao = v[0];
                GLES30.glBindVertexArray(es3Vao);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, es3Vbo);
                GLES20.glEnableVertexAttribArray(es3PosLoc);
                GLES20.glVertexAttribPointer(es3PosLoc, 3, GLES20.GL_FLOAT, false, 20, 0);
                GLES20.glEnableVertexAttribArray(es3UVLoc);
                GLES20.glVertexAttribPointer(es3UVLoc, 2, GLES20.GL_FLOAT, false, 20, 12);
                GLES30.glBindVertexArray(0);
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
            }
            GLES20.glViewport(0, 0, width, height);
            GLES20.glEnable(GLES20.GL_DEPTH_TEST);
            GLES20.glClearColor(0.02f, 0.02f, 0.05f, 1.0f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
            float[] proj = new float[16];
            float[] view = new float[16];
            Matrix.perspectiveM(proj, 0, 60f, (float) width / (float) Math.max(1, height), 0.1f, 120f);
            Matrix.setLookAtM(view, 0, 0f, 0f, 16f, 0f, 0f, 0f, 0f, 1f, 0f);
            float[] vp = new float[16];
            Matrix.multiplyMM(vp, 0, proj, 0, view, 0);
            GLES20.glUseProgram(es3Prog);
            GLES20.glUniformMatrix4fv(es3VP, 1, false, vp, 0);
            GLES20.glUniform1i(es3Tex, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId);
            GLES30.glBindVertexArray(es3Vao);
            GLES30.glDrawArraysInstanced(GLES20.GL_TRIANGLES, 0, 36, Math.max(1, Math.min(cubes, 1024)));
            GLES30.glBindVertexArray(0);
            GLES20.glUseProgram(0);
        }

        class Metrics {
            int n;
            double fps, avg, p50, p90, p99, max;
            int over33, over50, over100;
            float dp50, dp90, dmax, sp50, sp90, smax;
        }

        Metrics calcMetrics(List<Float> dts, List<Float> drawL, List<Float> swapL, long durMs) {
            Metrics m = new Metrics();
            int n = dts.size();
            m.n = n;
            if (n == 0) return m;
            float[] arr = new float[n];
            double sum = 0;
            float max = 0;
            for (int i = 0; i < n; i++) {
                float d = dts.get(i);
                arr[i] = d;
                sum += d;
                if (d > max) max = d;
                if (d > 33f) m.over33++;
                if (d > 50f) m.over50++;
                if (d > 100f) m.over100++;
            }
            Arrays.sort(arr);
            m.avg = sum / n;
            m.p50 = arr[n / 2];
            m.p90 = arr[(int) Math.min(n - 1, n * 0.90)];
            m.p99 = arr[(int) Math.min(n - 1, n * 0.99)];
            m.max = max;
            m.fps = n * 1000.0 / Math.max(1, durMs);
            float[] db = new float[drawL.size()];
            for (int i = 0; i < db.length; i++) db[i] = drawL.get(i);
            Arrays.sort(db);
            if (db.length > 0) {
                m.dp50 = db[db.length / 2];
                m.dp90 = db[(int) Math.min(db.length - 1, db.length * 0.90)];
                m.dmax = db[db.length - 1];
            }
            float[] sb = new float[swapL.size()];
            for (int i = 0; i < sb.length; i++) sb[i] = swapL.get(i);
            Arrays.sort(sb);
            if (sb.length > 0) {
                m.sp50 = sb[sb.length / 2];
                m.sp90 = sb[(int) Math.min(sb.length - 1, sb.length * 0.90)];
                m.smax = sb[sb.length - 1];
            }
            return m;
        }

        void runSceneBench() {
            ensureSceneResources();
            final String[] sceneNames = { "terrain", "forest", "post", "stream", "particles" };
            final int perSec = profileSecondsForScene();
            List<Float> totalDt = new ArrayList<Float>();
            List<Float> totalDraw = new ArrayList<Float>();
            List<Float> totalSwap = new ArrayList<Float>();
            long totalDurMs = 0;
            int failCount = 0;
            int scenesRun = 0;
            boolean swapFailed = false;
            double logFpsSum = 0;
            StringBuilder sceneList = new StringBuilder();

            for (int si = 0; si < sceneNames.length && mRunning; si++) {
                String name = sceneNames[si];
                activeBenchScene = name;
                long loadMs = loadBurst();
                Log.i(TAG, String.format(Locale.US,
                        "SCENE_LOAD scene=%s load_ms=%d tex=6 buf=8 shader=1", name, loadMs));

                // 3 un-timed warmup frames so shader/driver caches are hot.
                boolean warmFailed = false;
                for (int w = 0; w < 3 && mRunning; w++) {
                    drawActiveScene(name, w * 0.016f, -1 - w);
                    if (!EGL14.eglSwapBuffers(dpy, surf)) {
                        int err = EGL14.eglGetError();
                        Log.e(TAG, "eglSwapBuffers failed (warmup) scene=" + name
                                + " err=0x" + Integer.toHexString(err));
                        if (err == EGL14.EGL_BAD_SURFACE || err == EGL14.EGL_BAD_NATIVE_WINDOW
                                || err == EGL14.EGL_CONTEXT_LOST) {
                            warmFailed = true;
                            break;
                        }
                    }
                }
                if (warmFailed) { swapFailed = true; failCount++; break; }

                List<Float> dts = new ArrayList<Float>();
                List<Float> drawL = new ArrayList<Float>();
                List<Float> swapL = new ArrayList<Float>();
                long startNs = System.nanoTime();
                long lastNs = startNs;
                int frame = 0;
                long deadlineNs = startNs + (long) perSec * 1000000000L;
                while (mRunning && System.nanoTime() < deadlineNs) {
                    long f0 = System.nanoTime();
                    float tSec = (float) ((f0 - startNs) / 1e9);
                    drawActiveScene(name, tSec, frame);
                    long f1 = System.nanoTime();
                    boolean ok = EGL14.eglSwapBuffers(dpy, surf);
                    long f2 = System.nanoTime();
                    if (!ok) {
                        int err = EGL14.eglGetError();
                        Log.e(TAG, "eglSwapBuffers failed err=0x" + Integer.toHexString(err));
                        if (err == EGL14.EGL_BAD_SURFACE || err == EGL14.EGL_BAD_NATIVE_WINDOW
                                || err == EGL14.EGL_CONTEXT_LOST) {
                            swapFailed = true;
                            break;
                        }
                    }
                    float dt = (f2 - lastNs) / 1e6f;
                    float drawMs = (f1 - f0) / 1e6f;
                    float swapMs = (f2 - f1) / 1e6f;
                    dts.add(dt);
                    drawL.add(drawMs);
                    swapL.add(swapMs);
                    if ((verbose || dt >= slowMs) && slowLogBudget > 0) {
                        slowLogBudget--;
                        Log.i(TAG, String.format(Locale.US,
                                "FRAME scene=%s i=%d dt=%.2f draw=%.2f swap=%.2f off=%.1f",
                                name, frame, dt, drawMs, swapMs, (f0 - startNs) / 1e6f));
                    }
                    lastNs = f2;
                    frame++;
                }
                long endNs = System.nanoTime();
                long durMs = Math.max(1L, (endNs - startNs) / 1000000L);

                VerifyResult vr = null;
                if (mRunning && autoVerify()) {
                    drawActiveScene(name, (float) ((endNs - startNs) / 1e9) + 0.01f, frame);
                    vr = verifyFramebuffer();
                    Log.i(TAG, "VERIFY scene=" + name + " " + vr.compact());
                }
                Metrics m = calcMetrics(dts, drawL, swapL, durMs);
                boolean valid = !swapFailed && (vr == null || vr.ok) && m.n > 0;
                if (!valid) failCount++;
                double score = valid ? Math.round(100.0 * m.fps / 60.0) : 0.0;
                Log.i(TAG, String.format(Locale.US,
                        "SCENE name=%s frames=%d dur_ms=%d fps=%.2f avg_ms=%.2f p50=%.2f p90=%.2f p99=%.2f max=%.2f"
                                + " over33=%d over50=%d over100=%d draw_p50=%.2f draw_p90=%.2f"
                                + " swap_p50=%.2f swap_p90=%.2f load_ms=%d %s score=%.0f",
                        name, m.n, durMs, m.fps, m.avg, m.p50, m.p90, m.p99, m.max,
                        m.over33, m.over50, m.over100, m.dp50, m.dp90, m.sp50, m.sp90,
                        loadMs, vr != null ? vr.compact() : "verify_ok=-", score));
                if (sceneList.length() > 0) sceneList.append(",");
                sceneList.append(name).append("=").append(String.format(Locale.US, "%.2f", m.fps));
                totalDt.addAll(dts);
                totalDraw.addAll(drawL);
                totalSwap.addAll(swapL);
                totalDurMs += durMs;
                scenesRun++;
                if (valid && m.fps > 0.01) {
                    logFpsSum += Math.log(m.fps);
                } else {
                    logFpsSum += Math.log(0.01);
                }
                if (swapFailed) break;
            }

            activeBenchScene = "";
            cleanupSceneResources();
            GLES20.glFinish();
            eglCleanup();

            Metrics tm = calcMetrics(totalDt, totalDraw, totalSwap, totalDurMs);
            boolean allValid = failCount == 0 && !swapFailed && scenesRun == sceneNames.length && tm.n > 0;
            double gmeanFps = allValid ? Math.exp(logFpsSum / sceneNames.length) : 0.0;
            long score = allValid ? Math.round(100.0 * gmeanFps / 60.0) : 0L;
            Log.i(TAG, String.format(Locale.US,
                    "BENCH_TOTAL scenes=%d valid=%d verify_fail=%d swapFailed=%d frames=%d dur_ms=%d fps=%.2f"
                            + " avg_ms=%.2f p50=%.2f p90=%.2f p99=%.2f max=%.2f over33=%d over50=%d over100=%d"
                            + " draw_p50=%.2f draw_p90=%.2f swap_p50=%.2f swap_p90=%.2f gmean_fps=%.2f"
                            + " score=%d scene_fps=%s size=%dx%d interval=%d seed=%d arch=%s%s",
                    scenesRun, allValid ? 1 : 0, failCount, swapFailed ? 1 : 0,
                    tm.n, totalDurMs, tm.fps, tm.avg, tm.p50, tm.p90, tm.p99, tm.max,
                    tm.over33, tm.over50, tm.over100, tm.dp50, tm.dp90, tm.sp50, tm.sp90,
                    gmeanFps, score, sceneList.toString(), width, height, interval, seed,
                    System.getProperty("os.arch", "?"),
                    extraTag.length() > 0 ? " tag=" + extraTag : ""));
            runOnUiThread(new Runnable() {
                public void run() { finish(); }
            });
        }

        void run() {
            if (!eglInit()) { eglCleanup(); return; }
            if (makePrograms() == 0) { eglCleanup(); return; }
            makeTexture();
            if (scene.equals("scene-bench")) { runSceneBench(); return; }
            if (scene.equals("load") || scene.equals("gameplay")
                    || scene.equals("streaming") || scene.equals("engine-bench")) {
                new EngineBench(this).run();
                return;
            }
            if (scene.equals("submit") || scene.equals("small-upload")
                    || scene.equals("paced-swap") || scene.equals("verify")
                    || scene.equals("coastline")) {
                ensureSceneResources();
            }

            List<Float> dts = new ArrayList<Float>();
            List<Float> drawL = new ArrayList<Float>();
            List<Float> swapL = new ArrayList<Float>();
            List<Integer> slowIdx = new ArrayList<Integer>();
            List<Float> slowDt = new ArrayList<Float>();
            float[] mvp = new float[16];
            Matrix.setIdentityM(mvp, 0);

            long startNs = System.nanoTime();
            long lastNs = startNs;
            int frame = 0;
            boolean swapFailed = false;
            long deadlineNs = seconds > 0 ? startNs + (long) seconds * 1000000000L : Long.MAX_VALUE;
            boolean logSec = scene.equals("coastline");
            int secBucket = -1, secFrames = 0;
            double secDtSum = 0, secDrawSum = 0, secSwapSum = 0;
            float secDtMax = 0;
            long secDraws = 0, secTris = 0, secTex = 0, secFbo = 0, secBlend = 0;
            String secPhase = "-";

            while (mRunning && System.nanoTime() < deadlineNs) {
                long f0 = System.nanoTime();
                float tSec = (float) ((f0 - startNs) / 1e9);
                if (scene.equals("coastline")) resetStats();
                drawFrameRender(frame, tSec);
                if (scene.equals("paced-swap")) applySyncMode();
                long f1 = System.nanoTime();
                boolean ok = EGL14.eglSwapBuffers(dpy, surf);
                long f2 = System.nanoTime();
                if (!ok) {
                    int err = EGL14.eglGetError();
                    Log.e(TAG, "eglSwapBuffers failed err=0x" + Integer.toHexString(err));
                    if (err == EGL14.EGL_BAD_SURFACE || err == EGL14.EGL_BAD_NATIVE_WINDOW
                            || err == EGL14.EGL_CONTEXT_LOST) {
                        swapFailed = true;
                        break;
                    }
                }
                float dt = (f2 - lastNs) / 1e6f;
                float drawMs = (f1 - f0) / 1e6f;
                float swapMs = (f2 - f1) / 1e6f;
                float offMs = (f0 - startNs) / 1e6f;
                dts.add(dt);
                drawL.add(drawMs);
                swapL.add(swapMs);
                if (logSec) {
                    int bucket = (int) ((f1 - startNs) / 1000000000L);
                    if (secBucket >= 0 && bucket != secBucket && secFrames > 0) {
                        float fps = secDtSum > 0.0 ? (float) (secFrames * 1000.0 / secDtSum) : 0f;
                        Log.i(TAG, String.format(Locale.US,
                                "SCENE_SEC scene=coastline sec=%d phase=%s frames=%d fps=%.2f avg_ms=%.2f"
                                        + " max_ms=%.2f draw_avg=%.2f swap_avg=%.2f draws=%d tris=%d tex=%d fbo=%d blend_draws=%d",
                                secBucket, secPhase, secFrames, fps,
                                secDtSum / Math.max(1, secFrames), secDtMax,
                                secDrawSum / Math.max(1, secFrames), secSwapSum / Math.max(1, secFrames),
                                secDraws / Math.max(1, secFrames), secTris / Math.max(1, secFrames),
                                secTex / Math.max(1, secFrames), secFbo / Math.max(1, secFrames),
                                secBlend / Math.max(1, secFrames)));
                        secFrames = 0; secDtSum = 0; secDrawSum = 0; secSwapSum = 0;
                        secDtMax = 0; secDraws = 0; secTris = 0; secTex = 0; secFbo = 0; secBlend = 0;
                    }
                    secBucket = bucket;
                    secPhase = statPhase;
                    secFrames++;
                    secDtSum += dt;
                    secDrawSum += drawMs;
                    secSwapSum += swapMs;
                    if (dt > secDtMax) secDtMax = dt;
                    secDraws += statDraws;
                    secTris += statTris;
                    secTex += statTexBinds;
                    secFbo += statFboSwitches;
                    secBlend += statBlendDraws;
                }
                if (dt >= slowMs) {
                    slowIdx.add(frame);
                    slowDt.add(dt);
                }
                if (verbose || dt >= slowMs) {
                    Log.i(TAG, String.format(Locale.US,
                            "FRAME i=%d dt=%.2f draw=%.2f swap=%.2f off=%.1f",
                            frame, dt, drawMs, swapMs, offMs));
                }
                lastNs = f2;
                frame++;
            }

            // finish GPU work for a clean summary boundary, then report
            VerifyResult vr = null;
            if (mRunning && autoVerify()) {
                float vt = (float) ((System.nanoTime() - startNs) / 1e9);
                drawFrameRender(frame, vt);
                vr = verifyFramebuffer();
                Log.i(TAG, "VERIFY scene=" + scene + " " + vr.compact());
            }
            GLES20.glFinish();
            cleanupSceneResources();
            eglCleanup();

            if (dts.size() == 0) {
                Log.i(TAG, "SUMMARY frames=0 (no frame rendered)");
                return;
            }
            int n = dts.size();
            float[] arr = new float[n];
            double sum = 0;
            float max = 0;
            for (int i = 0; i < n; i++) {
                arr[i] = dts.get(i);
                sum += arr[i];
                if (arr[i] > max) max = arr[i];
            }
            Arrays.sort(arr);
            float p50 = arr[n / 2];
            float p90 = arr[(int) Math.min(n - 1, n * 0.90)];
            float p99 = arr[(int) Math.min(n - 1, n * 0.99)];
            float avg = (float) (sum / n);
            int over33 = 0, over50 = 0, over100 = 0;
            int[] hist = new int[9];
            for (int i = 0; i < n; i++) {
                float d = arr[i];
                if (d > 33) over33++;
                if (d > 50) over50++;
                if (d > 100) over100++;
                int b;
                if (d < 8) b = 0;
                else if (d < 12) b = 1;
                else if (d < 16) b = 2;
                else if (d < 20) b = 3;
                else if (d < 25) b = 4;
                else if (d < 33) b = 5;
                else if (d < 50) b = 6;
                else if (d < 100) b = 7;
                else b = 8;
                hist[b]++;
            }
            long durMs = Math.round((System.nanoTime() - startNs) / 1e6);
            float[] db = new float[n];
            float[] swapBuf = new float[n];
            for (int i = 0; i < n; i++) { db[i] = drawL.get(i); swapBuf[i] = swapL.get(i); }
            Arrays.sort(db);
            Arrays.sort(swapBuf);
            float dp50 = db[n / 2], dp90 = db[(int) Math.min(n - 1, n * 0.90)], dmax = db[n - 1];
            float sp50 = swapBuf[n / 2], sp90 = swapBuf[(int) Math.min(n - 1, n * 0.90)], smax = swapBuf[n - 1];
            Log.i(TAG, String.format(Locale.US,
                    "SUMMARY frames=%d dur_ms=%d fps=%.2f avg_ms=%.2f p50=%.2f p90=%.2f p99=%.2f max=%.2f"
                            + " over33=%d over50=%d over100=%d swapFailed=%s scene=%s size=%dx%d interval=%d%s",
                    n, durMs, n * 1000.0 / Math.max(1, durMs), avg, p50, p90, p99, max,
                    over33, over50, over100, swapFailed ? "1" : "0", scene, width, height, interval,
                    extraTag.length() > 0 ? " tag=" + extraTag : ""));
            Log.i(TAG, String.format(Locale.US,
                    "STAGE draw_p50=%.2f draw_p90=%.2f draw_max=%.2f swap_p50=%.2f swap_p90=%.2f swap_max=%.2f",
                    dp50, dp90, dmax, sp50, sp90, smax));
            Log.i(TAG, String.format(Locale.US,
                    "HIST <8=%d 8-12=%d 12-16=%d 16-20=%d 20-25=%d 25-33=%d 33-50=%d 50-100=%d >=100=%d",
                    hist[0], hist[1], hist[2], hist[3], hist[4], hist[5], hist[6], hist[7], hist[8]));

            // periodic-stutter analysis: frames slower than max(slowms, 2*p50)
            float thr = Math.max(slowMs, p50 * 2f);
            List<Integer> spikes = new ArrayList<Integer>();
            List<Float> spikeDt = new ArrayList<Float>();
            for (int i = 0; i < slowIdx.size(); i++) {
                if (slowDt.get(i) >= thr) {
                    spikes.add(slowIdx.get(i));
                    spikeDt.add(slowDt.get(i));
                }
            }
            StringBuilder sb = new StringBuilder();
            sb.append("SPIKES n=").append(spikes.size()).append(" thr=").append(String.format(Locale.US, "%.1f", thr));
            int limit = Math.min(spikes.size(), 40);
            for (int i = 0; i < limit; i++) {
                sb.append(" [").append(spikes.get(i)).append(":").append(String.format(Locale.US, "%.1f", spikeDt.get(i))).append("]");
            }
            Log.i(TAG, sb.toString());
            if (spikes.size() >= 3) {
                double gapSum = 0;
                double gapSq = 0;
                int gaps = spikes.size() - 1;
                for (int i = 1; i < spikes.size(); i++) {
                    double g = (spikes.get(i) - spikes.get(i - 1)) * (double) avg;
                    gapSum += g;
                    gapSq += g * g;
                }
                double mean = gapSum / gaps;
                double var = Math.max(0, gapSq / gaps - mean * mean);
                Log.i(TAG, String.format(Locale.US,
                        "STUTTER count=%d avg_gap_ms=%.1f jitter_ms=%.1f",
                        spikes.size(), mean, Math.sqrt(var)));
            }
            // End the activity so a later `am start` creates a fresh instance.
            runOnUiThread(new Runnable() {
                public void run() { finish(); }
            });
        }
    }
}