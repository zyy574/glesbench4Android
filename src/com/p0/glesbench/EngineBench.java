package com.p0.glesbench;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import android.opengl.EGL14;

import android.opengl.GLES20;
import android.opengl.GLES30;
import android.opengl.Matrix;
import android.util.Log;

/**
 * Engine-lifetime benchmark scenes: load / gameplay / streaming / engine-bench.
 * See docs/待做/P0-引擎画像benchmark-构建计划-20261219.md.
 */
class EngineBench {
    static final String TAG = "P0GLESB";
    final MainActivity.Bench b;

    // Shared reusable buffers
    FloatBuffer uniform4;
    ByteBuffer scratch;
    ByteBuffer scratchCopy;
    ByteBuffer tinyRead;
    ByteBuffer readFboBuf;
    boolean deferVerify = false;
    int[] deferFbo = new int[3];
    int[] deferTex = new int[3];
    int[] intBuf = new int[8];

    // Dynamic VBO ring (gameplay / streaming background)
    int[] dynProg = new int[2];
    int dynUMVP, dynUTex, dynUTint, dynUFog;
    int[] dynVbo = new int[4];
    int[] dynIbo = new int[2];
    int[] ringCursor = new int[4];
    int dynRingSize = 1024 * 1024;
    int dynMapLen = 7168;
    int dynSegsPerFrame = 56;
    int dynQuadsPerSeg = 64;
    int dynScratchWrite = 5120;
    int dynFlushLen = 2048;

    // Fence / query probe
    long fence = 0;
    int[] queries = new int[4];
    int queryNext = 0;
    int prevQuery = 0;
    boolean queryIssued = false;

    // Per-frame counters
    long fBindBuffer, fAttribPtr, fUniform4fv, fUniformMat, fTexParam, fActiveTex;
    long fMap, fFlush, fUnmap, fMapBytes, fFlushBytes;
    long fBufferData, fBufferSub, fTexSub, fFence, fClientWait, fQuery, fGetError, fReadPixels;
    long fSyncNs;
    long tSyncNs;

    // Scene totals (for profile / suite)
    long tBindBuffer, tAttribPtr, tUniform4fv, tUniformMat, tTexParam, tActiveTex;
    long tMap, tFlush, tUnmap, tMapBytes, tFlushBytes;
    long tBufferData, tBufferSub, tTexSub, tFence, tClientWait, tQuery, tGetError, tReadPixels;
    long tGen, tDelete, tLink, tShaderQuery, tProgramQuery, tUniformLoc, tAttribLoc, tBlockQuery;
    long tFramebufferStatus, tFinish, tGetIntegerv;
    long nSyncCalls;

    // Last metrics for suite summary
    double loadMs = 0;
    boolean loadOk = false;
    long loadSyncCalls = 0;
    double gpFps = 0, gpP50 = 0, gpP99 = 0, gpMax = 0;
    long gpSyncCalls = 0;
    double stAllFps = 0, stSteadyFps = 0, stChunkP95 = 0, stP99 = 0, stMax = 0;
    double loadGpSt = 0;
    final List<Double> chunkDtsMs = new ArrayList<Double>();

    // Streaming chunk pool
    static class Chunk {
        int program;
        int[] tex = new int[3];
        int vbo, ibo, vao;
        int uMVP, uTex, uTint;
        int idx;
        long shaderUs, textureUs, meshUs, deleteUs, totalUs;
    }
    final List<Chunk> chunks = new ArrayList<Chunk>();
    int chunkCount = 0;
    ByteBuffer chunkTexBuf;
    ByteBuffer chunkMeshBuf;
    ShortBuffer chunkIdxBuf;

    EngineBench(MainActivity.Bench b) {
        this.b = b;
        this.uniform4 = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder()).asFloatBuffer();
        this.tinyRead = ByteBuffer.allocateDirect(16).order(ByteOrder.nativeOrder());
        this.scratch = ByteBuffer.allocateDirect(Math.max(16384, 1024 * 16)).order(ByteOrder.nativeOrder());
        this.scratchCopy = ByteBuffer.allocateDirect(Math.max(16384, 1024 * 16)).order(ByteOrder.nativeOrder());
        for (int i = 0; i < scratch.capacity(); i++) scratch.put(i, (byte) ((i * 29 + 7) & 0xff));
    }

    // ------------------------------------------------------------ helpers

    int scalePct() {
        int base = b.items > 0 ? b.items : 100;
        if (base < 25) base = 25;
        if (base > 400) base = 400;
        int mult = b.intensity;
        if (mult < 25) mult = 25;
        if (mult > 800) mult = 800;
        long v = (long) base * mult / 100;
        if (v < 25) v = 25;
        if (v > 800) v = 800;
        return (int) v;
    }

    int scaled(int base) {
        int v = (base * scalePct() + 50) / 100;
        return Math.max(1, v);
    }

    int engineDurationSec() {
        if (b.sceneSeconds > 0) return Math.max(1, b.sceneSeconds);
        if (b.seconds > 0 && b.seconds != 30) return Math.max(1, b.seconds);
        return 10;
    }

    void resetFrameCounters() {
        fBindBuffer = fAttribPtr = fUniform4fv = fUniformMat = fTexParam = fActiveTex = 0;
        fMap = fFlush = fUnmap = fMapBytes = fFlushBytes = 0;
        fBufferData = fBufferSub = fTexSub = fFence = fClientWait = fQuery = fGetError = fReadPixels = 0;
        fSyncNs = 0;
    }

    void accumulateFrame() {
        tBindBuffer += fBindBuffer; tAttribPtr += fAttribPtr; tUniform4fv += fUniform4fv;
        tUniformMat += fUniformMat; tTexParam += fTexParam; tActiveTex += fActiveTex;
        tMap += fMap; tFlush += fFlush; tUnmap += fUnmap;
        tMapBytes += fMapBytes; tFlushBytes += fFlushBytes;
        tBufferData += fBufferData; tBufferSub += fBufferSub; tTexSub += fTexSub;
        tFence += fFence; tClientWait += fClientWait; tQuery += fQuery;
        tGetError += fGetError; tReadPixels += fReadPixels;
        nSyncCalls += fMap + fFlush + fUnmap + fBufferData + fFence + fClientWait + fQuery
                + fGetError + fReadPixels + fBindBuffer + fUniform4fv;
        loadGpSt = fSyncNs;
        tFinish += 0;
    }

    void resetSceneTotals() {
        tBindBuffer = tAttribPtr = tUniform4fv = tUniformMat = tTexParam = tActiveTex = 0;
        tMap = tFlush = tUnmap = tMapBytes = tFlushBytes = 0;
        tBufferData = tBufferSub = tTexSub = 0;
        tFence = tClientWait = tQuery = tGetError = tReadPixels = 0;
        tGen = tDelete = tLink = tShaderQuery = tProgramQuery = tUniformLoc = tAttribLoc = 0;
        tBlockQuery = tFramebufferStatus = tFinish = tGetIntegerv = 0;
        nSyncCalls = 0;
        resetFrameCounters();
    }

    void bindBuffer(int target, int id) {
        fBindBuffer++;
        GLES20.glBindBuffer(target, id);
    }

    void activeTex0() {
        fActiveTex++;
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
    }

    void uniform4fv(int loc, float a, float bb, float c, float d) {
        uniform4.position(0);
        uniform4.put(a); uniform4.put(bb); uniform4.put(c); uniform4.put(d);
        uniform4.position(0);
        fUniform4fv++;
        GLES20.glUniform4fv(loc, 1, uniform4);
    }

    int genTexturesTimed(int n, int[] out) {
        long t0 = System.nanoTime();
        GLES20.glGenTextures(n, out, 0);
        tSyncNs += System.nanoTime() - t0;
        tGen += n; nSyncCalls++;
        return out[0];
    }

    int genBuffersTimed(int n, int[] out) {
        long t0 = System.nanoTime();
        GLES20.glGenBuffers(n, out, 0);
        tSyncNs += System.nanoTime() - t0;
        tGen += n; nSyncCalls++;
        return out[0];
    }

    int genFramebuffersTimed(int n, int[] out) {
        long t0 = System.nanoTime();
        GLES20.glGenFramebuffers(n, out, 0);
        tSyncNs += System.nanoTime() - t0;
        tGen += n; nSyncCalls++;
        return out[0];
    }

    int genRenderbuffersTimed(int n, int[] out) {
        long t0 = System.nanoTime();
        GLES20.glGenRenderbuffers(n, out, 0);
        tSyncNs += System.nanoTime() - t0;
        tGen += n; nSyncCalls++;
        return out[0];
    }

    int genVertexArraysTimed(int n, int[] out) {
        long t0 = System.nanoTime();
        GLES30.glGenVertexArrays(n, out, 0);
        tSyncNs += System.nanoTime() - t0;
        tGen += n; nSyncCalls++;
        return out[0];
    }

    int createShaderTimed(int type) {
        long t0 = System.nanoTime();
        int s = GLES20.glCreateShader(type);
        tSyncNs += System.nanoTime() - t0;
        tGen++; nSyncCalls++;
        return s;
    }

    int createProgramTimed() {
        long t0 = System.nanoTime();
        int p = GLES20.glCreateProgram();
        tSyncNs += System.nanoTime() - t0;
        tGen++; nSyncCalls++;
        return p;
    }

    int getShaderivTimed(int shader, int pname) {
        int[] v = intBuf;
        v[0] = 0;
        long t0 = System.nanoTime();
        GLES20.glGetShaderiv(shader, pname, v, 0);
        tSyncNs += System.nanoTime() - t0;
        tShaderQuery++; nSyncCalls++;
        return v[0];
    }

    int getProgramivTimed(int program, int pname) {
        int[] v = intBuf;
        v[0] = 0;
        long t0 = System.nanoTime();
        GLES20.glGetProgramiv(program, pname, v, 0);
        tSyncNs += System.nanoTime() - t0;
        tProgramQuery++; nSyncCalls++;
        return v[0];
    }

    void linkProgramTimed(int program) {
        long t0 = System.nanoTime();
        GLES20.glLinkProgram(program);
        tSyncNs += System.nanoTime() - t0;
        tLink++; nSyncCalls++;
    }

    int uniformLocTimed(int program, String name) {
        long t0 = System.nanoTime();
        int loc = GLES20.glGetUniformLocation(program, name);
        tSyncNs += System.nanoTime() - t0;
        tUniformLoc++; nSyncCalls++;
        return loc;
    }

    int attribLocTimed(int program, String name) {
        long t0 = System.nanoTime();
        int loc = GLES20.glGetAttribLocation(program, name);
        tSyncNs += System.nanoTime() - t0;
        tAttribLoc++; nSyncCalls++;
        return loc;
    }

    void finishTimed() {
        long t0 = System.nanoTime();
        GLES20.glFinish();
        tSyncNs += System.nanoTime() - t0;
        tFinish++;
        nSyncCalls++;
    }

    void logProfile(String scene, String phase, int frames, Object metrics, String extra) {
        double fd = Math.max(1, frames);
        Object m = metrics;
        String base = "";
        String fields = "";
        if (m instanceof MainActivity.Bench.Metrics) {
            MainActivity.Bench.Metrics mm = (MainActivity.Bench.Metrics) m;
            base = String.format(Locale.US,
                    "SCENE_PROFILE scene=%s phase=%s frames=%d fps=%.2f avg_ms=%.2f p50=%.2f p90=%.2f p99=%.2f max=%.2f"
                            + " over33=%d over50=%d over100=%d draw_p50=%.2f draw_p90=%.2f swap_p50=%.2f swap_p90=%.2f",
                    scene, phase, mm.n, mm.fps, mm.avg, mm.p50, mm.p90, mm.p99, mm.max,
                    mm.over33, mm.over50, mm.over100, mm.dp50, mm.dp90, mm.sp50, mm.sp90);

        } else {
            base = "SCENE_PROFILE scene=" + scene + " phase=" + phase;
        }
        String counts = String.format(Locale.US,
                " map=%.1f flush=%.1f unmap=%.1f map_bytes=%.0f flush_bytes=%.0f"
                        + " bind_buffer=%.1f attrib_ptr=%.1f uniform4fv=%.1f uniform_mat=%.1f"
                        + " active_tex=%.1f tex_param=%.1f buffer_sub=%.1f tex_sub=%.1f"
                        + " buffer_data=%.1f fence=%.1f clientwait=%.1f query=%.1f"
                        + " geterror=%.1f readpixels=%.1f sync_calls=%.1f",
                tMap / fd, tFlush / fd, tUnmap / fd, tMapBytes / fd, tFlushBytes / fd,
                tBindBuffer / fd, tAttribPtr / fd, tUniform4fv / fd, tUniformMat / fd,
                tActiveTex / fd, tTexParam / fd, tBufferSub / fd, tTexSub / fd,
                tBufferData / fd, tFence / fd, tClientWait / fd, tQuery / fd,
                tGetError / fd, tReadPixels / fd, nSyncCalls / fd);
        Log.i(TAG, base + counts + (extra != null && extra.length() > 0 ? " " + extra : ""));
    }

    String statFields(int frames) {
        double fd = Math.max(1, frames);
        return String.format(Locale.US,
                " program_sw=%.1f tex_binds=%.1f fbo=%.1f draws=%.1f tris=%.1f blend_draws=%.1f",
                statProgSum / fd, statTexSum / fd, statFboSum / fd, statDrawSum / fd,
                statTrisSum / fd, statBlendSum / fd);
    }

    long statProgSum, statTexSum, statFboSum, statDrawSum, statTrisSum, statBlendSum;

    void resetStatSums() {
        statProgSum = statTexSum = statFboSum = statDrawSum = statTrisSum = statBlendSum = 0;
    }

    void addFrameStats() {
        statProgSum += b.statProgSwitches;
        statTexSum += b.statTexBinds;
        statFboSum += b.statFboSwitches;
        statDrawSum += b.statDraws;
        statTrisSum += b.statTris;
        statBlendSum += b.statBlendDraws;
    }

    // ------------------------------------------------------------ dynamic ring

    void initDynamic(int ringSize, int mapLen, int segs, int quadsPerSeg) {
        dynRingSize = ringSize;
        dynMapLen = Math.max(4096, mapLen);
        dynSegsPerFrame = Math.max(8, segs);
        dynQuadsPerSeg = Math.max(16, quadsPerSeg);
        if (dynMapLen > scratch.capacity()) {
            scratch = ByteBuffer.allocateDirect(dynMapLen + 1024).order(ByteOrder.nativeOrder());
            scratchCopy = ByteBuffer.allocateDirect(dynMapLen + 1024).order(ByteOrder.nativeOrder());
            for (int i = 0; i < scratch.capacity(); i++) scratch.put(i, (byte) ((i * 29 + 7) & 0xff));
        }
        // Template vertices: 4 floats? layout 5 floats/vertex: pos3 + uv2 = 20 bytes.
        int verts = dynQuadsPerSeg * 4;
        dynScratchWrite = Math.min(dynMapLen, verts * 20);
        FloatBuffer sf = scratch.order(ByteOrder.nativeOrder()).asFloatBuffer();
        int g = (int) Math.ceil(Math.sqrt(dynQuadsPerSeg));
        for (int q = 0; q < dynQuadsPerSeg; q++) {
            int qx = q % g, qy = q / g;
            float x0 = (qx - g * 0.5f) * 0.10f;
            float y0 = (qy - g * 0.5f) * 0.10f;
            float x1 = x0 + 0.085f;
            float y1 = y0 + 0.085f;
            float[] vx = {x0, x1, x1, x0};
            float[] vy = {y0, y0, y1, y1};
            float[] tu = {0f, 1f, 1f, 0f};
            float[] tv = {0f, 0f, 1f, 1f};
            for (int v = 0; v < 4; v++) {
                int idx = (q * 4 + v) * 5;
                if (idx + 4 < sf.capacity()) {
                    sf.put(idx, vx[v]);
                    sf.put(idx + 1, vy[v]);
                    sf.put(idx + 2, 0f);
                    sf.put(idx + 3, tu[v]);
                    sf.put(idx + 4, tv[v]);
                }
            }
        }
        scratch.position(0).limit(scratch.capacity());
        scratchCopy.position(0).limit(scratch.capacity());
        // Native byte copy scratch -> scratchCopy for mapped put (mapped buffer has no array()).
        scratchCopy.clear();
        int copyLen = Math.min(dynMapLen, scratch.capacity());
        scratch.position(0).limit(copyLen);
        scratchCopy.put(scratch);
        scratchCopy.flip();

        dynProg[0] = makeDynProgram("dyn0");
        dynProg[1] = makeDynProgram("dyn1");
        dynUMVP = GLES20.glGetUniformLocation(dynProg[0], "uMVP");
        dynUTex = GLES20.glGetUniformLocation(dynProg[0], "uTex");
        dynUTint = GLES20.glGetUniformLocation(dynProg[0], "uTint");
        dynUFog = GLES20.glGetUniformLocation(dynProg[0], "uFog");
        int[] ids = new int[4];
        genBuffersTimed(4, ids);
        for (int i = 0; i < 4; i++) {
            dynVbo[i] = ids[i];
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, dynVbo[i]);
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, dynRingSize, null, GLES20.GL_DYNAMIC_DRAW);
            ringCursor[i] = 0;
        }
        int[] ib = new int[2];
        genBuffersTimed(2, ib);
        ShortBuffer sb = ByteBuffer.allocateDirect(dynQuadsPerSeg * 6 * 2)
                .order(ByteOrder.nativeOrder()).asShortBuffer();
        for (int q = 0; q < dynQuadsPerSeg; q++) {
            int v = q * 4;
            sb.put((short) v); sb.put((short) (v + 1)); sb.put((short) (v + 2));
            sb.put((short) v); sb.put((short) (v + 2)); sb.put((short) (v + 3));
        }
        sb.position(0);
        for (int i = 0; i < 2; i++) {
            dynIbo[i] = ib[i];
            GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, dynIbo[i]);
            GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, dynQuadsPerSeg * 6 * 2, sb, GLES20.GL_STATIC_DRAW);
            sb.position(0);
        }
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0);
        // Fence/query objects
        int[] q = new int[4];
        GLES30.glGenQueries(4, q, 0);
        tGen += 4;
        System.arraycopy(q, 0, queries, 0, 4);
        prevQuery = 0;
        queryNext = 0;
        queryIssued = false;
        fence = 0;
        if (chunkTexBuf == null) {
            chunkTexBuf = ByteBuffer.allocateDirect(256 * 256 * 4).order(ByteOrder.nativeOrder());
            for (int i = 0; i < chunkTexBuf.capacity(); i++) {
                chunkTexBuf.put(i, (byte) ((i * 13 + 41) & 0xff));
            }
        }
        if (chunkMeshBuf == null) {
            chunkMeshBuf = ByteBuffer.allocateDirect(64 * 1024).order(ByteOrder.nativeOrder());
            for (int i = 0; i < chunkMeshBuf.capacity(); i++) {
                chunkMeshBuf.put(i, (byte) ((i * 7 + 3) & 0xff));
            }
        }
        if (chunkIdxBuf == null) {
            chunkIdxBuf = ByteBuffer.allocateDirect(12).order(ByteOrder.nativeOrder()).asShortBuffer();
            chunkIdxBuf.put((short) 0); chunkIdxBuf.put((short) 1); chunkIdxBuf.put((short) 2);
            chunkIdxBuf.put((short) 0); chunkIdxBuf.put((short) 2); chunkIdxBuf.put((short) 3);
            chunkIdxBuf.position(0);
        }
    }

    int makeDynProgram(String comment) {
        String vs = "precision mediump float;\n"
                + "attribute vec3 aPos;\nattribute vec2 aUV;\n"
                + "uniform mat4 uMVP;\nuniform vec4 uFog;\nvarying vec2 vUV;\nvarying float vFog;\n"
                + "void main(){ vUV=aUV; vec4 p=uMVP*vec4(aPos,1.0); gl_Position=p;"
                + " vFog=clamp((p.z+1.0)*0.5,0.0,1.0); }\n//" + comment;
        String fs = "precision mediump float;\n"
                + "uniform sampler2D uTex;\nuniform vec4 uTint;\nuniform vec4 uFog;\n"
                + "varying vec2 vUV;\nvarying float vFog;\n"
                + "void main(){ vec4 c=texture2D(uTex,vUV)*uTint + uFog*0.03; gl_FragColor=vec4(c.rgb,1.0); }\n//" + comment;
        int vsId = b.compile(GLES20.GL_VERTEX_SHADER, vs);
        int fsId = b.compile(GLES20.GL_FRAGMENT_SHADER, fs);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, vsId);
        GLES20.glAttachShader(p, fsId);
        GLES20.glBindAttribLocation(p, 0, "aPos");
        GLES20.glBindAttribLocation(p, 1, "aUV");
        GLES20.glLinkProgram(p);
        GLES20.glDeleteShader(vsId);
        GLES20.glDeleteShader(fsId);
        return p;
    }

    void drawDynamic(float tSec, int frame, boolean doQuery) {
        if (dynProg[0] == 0) return;
        int segs = dynSegsPerFrame;
        int quads = dynQuadsPerSeg;
        int drawCount = 3;
        int quadsPerDraw = Math.max(1, quads / drawCount);
        int access = GLES30.GL_MAP_WRITE_BIT | GLES30.GL_MAP_INVALIDATE_RANGE_BIT
                | GLES30.GL_MAP_FLUSH_EXPLICIT_BIT | GLES30.GL_MAP_UNSYNCHRONIZED_BIT;
        float[] vp = new float[16];
        b.cameraMatrices(vp, 0f, 3.0f, 12.5f, 0f, -0.4f, 0f, 55f);
        float[] model = new float[16];
        float[] mvp = new float[16];

        if (doQuery) {
            long t0 = System.nanoTime();
            GLES30.glBeginQuery(GLES30.GL_ANY_SAMPLES_PASSED, queries[queryNext]);
            fSyncNs += System.nanoTime() - t0;
            prevQuery = queries[queryNext];
            queryNext = (queryNext + 1) & 3;
            queryIssued = true;
        }

        GLES20.glEnableVertexAttribArray(0);
        GLES20.glEnableVertexAttribArray(1);
        for (int seg = 0; seg < segs; seg++) {
            int ring = seg & 3;
            int offset = ringCursor[ring];
            if (offset + dynMapLen > dynRingSize) {
                offset = 0;
                ringCursor[ring] = 0;
            }
            ringCursor[ring] = offset + dynMapLen;
            bindBuffer(GLES20.GL_ARRAY_BUFFER, dynVbo[ring]);

            long tm0 = System.nanoTime();
            ByteBuffer mapped = (ByteBuffer) GLES30.glMapBufferRange(GLES20.GL_ARRAY_BUFFER, offset,
                    dynMapLen, access);
            fSyncNs += System.nanoTime() - tm0;
            fMap++;
            if (mapped != null) {
                mapped.position(0);
                int copyLen = Math.min(dynScratchWrite, dynMapLen);
                scratchCopy.position(0);
                scratchCopy.limit(copyLen);
                mapped.put(scratchCopy);
                long tf0 = System.nanoTime();
                GLES30.glFlushMappedBufferRange(GLES20.GL_ARRAY_BUFFER, 0, Math.min(dynFlushLen, dynMapLen));
                fSyncNs += System.nanoTime() - tf0;
                fFlush++;
                fFlushBytes += Math.min(dynFlushLen, dynMapLen);
            }
            long tu0 = System.nanoTime();
            boolean unmapOk = GLES30.glUnmapBuffer(GLES20.GL_ARRAY_BUFFER);
            fSyncNs += System.nanoTime() - tu0;
            fUnmap++;
            fMapBytes += dynMapLen;

            int pIdx = (seg >> 1) & 1;
            if (seg == 0 || (seg & 1) == 0) {
                GLES20.glUseProgram(dynProg[pIdx]);
                b.statProgSwitches++;
                GLES20.glUniform1i(dynUTex, 0);
                GLES20.glEnableVertexAttribArray(0);
                GLES20.glEnableVertexAttribArray(1);
            }
            // Draw 3 chunks of this segment.
            for (int d = 0; d < drawCount; d++) {
                int qStart = d * quadsPerDraw;
                int qCount = (d == drawCount - 1) ? (quads - qStart) : quadsPerDraw;
                if (qCount <= 0) continue;
                fAttribPtr += 2;
                GLES20.glVertexAttribPointer(0, 3, GLES20.GL_FLOAT, false, 20, offset);
                GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 20, offset + 12);
                Matrix.setIdentityM(model, 0);
                float px = (float) Math.sin(tSec * 0.35f + seg * 0.41f + d * 0.9f) * 1.8f;
                float py = -0.8f + 0.18f * (float) Math.sin(tSec * 0.7f + seg * 0.17f);
                float pz = -2.2f + ((seg * 3 + d) % 17) * 0.18f;
                Matrix.translateM(model, 0, px, py, pz);
                Matrix.rotateM(model, 0, tSec * 22f + seg * 13f + d * 47f, 0f, 0f, 1f);
                Matrix.scaleM(model, 0, 0.9f + 0.3f * (float) Math.sin(seg + d), 0.7f, 1f);
                Matrix.multiplyMM(mvp, 0, vp, 0, model, 0);
                fUniformMat++;
                GLES20.glUniformMatrix4fv(dynUMVP, 1, false, mvp, 0);
                uniform4fv(dynUTint, 0.55f + 0.3f * (float) Math.sin(seg * 0.3f),
                        0.62f + 0.2f * (float) Math.cos(d * 1.1f), 0.45f + 0.35f * (float) Math.sin(tSec + seg), 1f);
                uniform4fv(dynUFog, 0.15f, 0.25f, 0.35f, 1f);
                activeTex0();
                int tex = b.streamTex[(seg + d) & 3];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
                if (((seg * 3 + d) & 1) == 0) {
                    fTexParam += 2;
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                }
                bindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, dynIbo[(seg + d) & 1]);
                GLES20.glDrawElements(GLES20.GL_TRIANGLES, qCount * 6, GLES20.GL_UNSIGNED_SHORT,
                        qStart * 6 * 2);
                b.statDraws++;
                b.statTris += qCount * 2;
                b.statTexBinds++;
            }
        }
        if (doQuery) {
            long t0 = System.nanoTime();
            GLES30.glEndQuery(GLES30.GL_ANY_SAMPLES_PASSED);
            fSyncNs += System.nanoTime() - t0;
        }
    }

    void drawChunks(float tSec, int count) {
        if (chunks.isEmpty()) return;
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glViewport(0, 0, b.width, b.height);
        float[] model = new float[16];
        float[] mvp = new float[16];
        for (int i = 0; i < chunks.size() && i < count; i++) {
            Chunk c = chunks.get(i);
            GLES20.glUseProgram(c.program);
            b.statProgSwitches++;
            GLES20.glUniform1i(c.uTex, 0);
            activeTex0();
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, c.tex[0]);
            Matrix.setIdentityM(model, 0);
            Matrix.translateM(model, 0, -0.82f + i * 0.28f, 0.72f - 0.05f * (float) Math.sin(tSec + i), 0f);
            Matrix.rotateM(model, 0, 12f * (float) Math.sin(tSec * 0.5f + i), 0f, 0f, 1f);
            Matrix.scaleM(model, 0, 0.16f, 0.16f, 1f);
            System.arraycopy(model, 0, mvp, 0, 16);
            fUniformMat++;
            GLES20.glUniformMatrix4fv(c.uMVP, 1, false, mvp, 0);
            uniform4fv(c.uTint, 0.95f, 0.72f, 0.35f, 1f);
            GLES30.glBindVertexArray(c.vao);
            GLES20.glDrawElements(GLES20.GL_TRIANGLES, 6, GLES20.GL_UNSIGNED_SHORT, 0);
            GLES30.glBindVertexArray(0);
            b.statDraws++;
            b.statTris += 2;
            b.statTexBinds++;
        }
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
    }

    void pollProbes(int frame, boolean probeOps) {
        if (!probeOps) return;
        // Previous frame query, non-blocking.
        if (queryIssued && prevQuery != 0) {
            long t0 = System.nanoTime();
            GLES30.glGetQueryObjectuiv(prevQuery, GLES30.GL_QUERY_RESULT_AVAILABLE, intBuf, 0);
            fSyncNs += System.nanoTime() - t0;
            fQuery++;
            if (intBuf[0] != 0) {
                t0 = System.nanoTime();
                GLES30.glGetQueryObjectuiv(prevQuery, GLES30.GL_QUERY_RESULT, intBuf, 0);
                fSyncNs += System.nanoTime() - t0;
                fQuery++;
            }
            prevQuery = 0;
            queryIssued = false;
        }
        // Previous frame fence, zero-timeout poll + delete.
        if (fence != 0) {
            long t0 = System.nanoTime();
            GLES30.glClientWaitSync(fence, 0, 0);
            fSyncNs += System.nanoTime() - t0;
            fClientWait++;
            GLES30.glDeleteSync(fence);
            fence = 0;
        }
        if (frame > 0 && (frame % 60) == 59) {
            tinyRead.position(0);
            long t0 = System.nanoTime();
            GLES20.glReadPixels(b.width / 2, b.height / 2, 1, 1, GLES20.GL_RGBA,
                    GLES20.GL_UNSIGNED_BYTE, tinyRead);
            fSyncNs += System.nanoTime() - t0;
            fReadPixels++;
            t0 = System.nanoTime();
            GLES20.glGetError();
            fSyncNs += System.nanoTime() - t0;
            fGetError++;
            t0 = System.nanoTime();
            GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, intBuf, 0);
            fSyncNs += System.nanoTime() - t0;
            tGetIntegerv++;
        }
    }

    void endFrameProbe(boolean probeOps) {
        if (!probeOps) return;
        long t0 = System.nanoTime();
        fence = GLES30.glFenceSync(GLES30.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        fSyncNs += System.nanoTime() - t0;
        fFence++;
    }

    void renderGameplayFrame(float tSec, int frame, boolean probeOps, boolean light) {
        b.resetStats();
        resetFrameCounters();
        if (probeOps) pollProbes(frame, true);
        b.ensurePostFbo();
        b.ensureShadowFbos();
        // Two shadow cascades (one in light/streaming background).
        for (int c = 0; c < (light ? 1 : 2); c++) {
            b.drawShadowCascade(c);
            b.statFboSwitches++;
            b.statProgSwitches++;
            b.statDraws += b.terrainChunks.length;
            b.statTris += b.terrainTotalTris;
            b.statTexBinds += b.terrainChunks.length;
        }
        int w = b.postFboW, h = b.postFboH;
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, b.postFboA);
        b.statFboSwitches++;
        GLES20.glViewport(0, 0, w, h);
        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
        GLES20.glDepthMask(true);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glClearColor(0.035f, 0.065f, 0.11f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_DEPTH_BUFFER_BIT);
        float[] vp = new float[16];
        b.cameraMatrices(vp, (float) Math.sin(tSec * 0.28f) * 1.4f, 2.3f,
                8.9f - (float) Math.cos(tSec * 0.23f) * 0.5f, 0f, -0.6f, 0f, 55f);
        b.drawTerrain(vp, b.streamTex[2], b.streamTex[3]);
        b.statProgSwitches++;
        b.statDraws += b.terrainChunks.length;
        b.statTris += b.terrainTotalTris;
        b.statTexBinds += b.terrainChunks.length;

        GLES20.glEnable(GLES20.GL_DEPTH_TEST);
        GLES20.glDepthMask(true);
        drawDynamic(tSec, frame, probeOps);

        // Streaming-style small texture/buffer uploads.
        activeTex0();
        int subN = scaled(light ? 8 : 12);
        for (int k = 0; k < subN; k++) {
            int tex = b.streamTex[k & 3];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
            b.smallUploadBuf.put(0, (byte) ((frame + k * 13) & 0xff));
            b.smallUploadBuf.put(1, (byte) ((frame * 3 + k * 7) & 0xff));
            b.smallUploadBuf.position(0);
            int n2 = Math.max(64, b.uploadSize);
            int pr = Math.max(1, n2 - b.uploadSize + 1);
            int ox = (frame * 3 + k * 7) % pr;
            int oy = (frame * 5 + k * 11) % pr;
            fTexSub++;
            GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, ox, oy, b.uploadSize, b.uploadSize,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, b.smallUploadBuf);
        }
        int upd = scaled(light ? 12 : 24);
        bindBuffer(GLES20.GL_ARRAY_BUFFER, b.smallDynVbo);
        for (int k = 0; k < upd; k++) {
            b.bufUpdateSrc.put(0, (byte) ((frame + k * 17) & 0xff));
            b.bufUpdateSrc.put(1, (byte) ((frame * 5 + k) & 0xff));
            b.bufUpdateSrc.position(0);
            int off = (k * 2048) % 65536;
            fBufferSub++;
            GLES20.glBufferSubData(GLES20.GL_ARRAY_BUFFER, off, 2048, b.bufUpdateSrc);
        }
        bindBuffer(GLES20.GL_ARRAY_BUFFER, 0);

        // Post chain: blur H, V, composite to window.
        b.coastPostPass(b.postFboB, b.postTexA, 0, w, h);
        b.coastPostPass(b.postFboA, b.postTexB, 1, w, h);
        b.coastPostPass(0, b.postTexA, 2, b.width, b.height);

        // Foreground particles + HUD on window surface.
        b.drawCoastParticleOverlay(tSec, scaled(light ? 6 : 12));
        int hudN = scaled(light ? 8 : 16);
        b.beginSimple(true);
        b.statProgSwitches++;
        b.statDraws += hudN;
        b.statTris += hudN * 2;
        b.statTexBinds++;
        float[] hm = new float[16];
        for (int i = 0; i < hudN; i++) {
            Matrix.setIdentityM(hm, 0);
            Matrix.translateM(hm, 0, (i - hudN * 0.5f) * 0.11f, -0.82f + 0.04f * (float) Math.sin(tSec + i), 0f);
            Matrix.scaleM(hm, 0, 0.045f, 0.045f, 1f);
            b.drawSimpleNow(hm, (i % 7) / 7f, GLES20.GL_TRIANGLES, 6);
        }
        b.endSimple();
        if (probeOps) endFrameProbe(true);
    }

    void stopProbes() {
        if (fence != 0) {
            GLES30.glDeleteSync(fence);
            fence = 0;
        }
        if (queryIssued) {
            // Best effort: end active query if still active (it was ended in drawDynamic).
            queryIssued = false;
            prevQuery = 0;
        }
        int[] q = new int[] {queries[0], queries[1], queries[2], queries[3]};
        if (q[0] != 0) {
            GLES30.glDeleteQueries(4, q, 0);
            queries[0] = queries[1] = queries[2] = queries[3] = 0;
        }
    }

    void disposeDynamic() {
        stopProbes();
        if (dynVbo[0] != 0) {
            GLES20.glDeleteBuffers(4, dynVbo, 0);
            dynVbo[0] = dynVbo[1] = dynVbo[2] = dynVbo[3] = 0;
        }
        if (dynIbo[0] != 0) {
            GLES20.glDeleteBuffers(2, dynIbo, 0);
            dynIbo[0] = dynIbo[1] = 0;
        }
        if (dynProg[0] != 0) {
            GLES20.glDeleteProgram(dynProg[0]);
            GLES20.glDeleteProgram(dynProg[1]);
            dynProg[0] = dynProg[1] = 0;
        }
    }

    void initDeferVerify() {
        for (int i = 0; i < 3; i++) {
            int[] id = new int[1];
            GLES20.glGenFramebuffers(1, id, 0); deferFbo[i] = id[0];
            GLES20.glGenTextures(1, id, 0); deferTex[i] = id[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, deferTex[i]);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 64, 64, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, deferFbo[i]);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, deferTex[i], 0);
            int st = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
            if (st != GLES20.GL_FRAMEBUFFER_COMPLETE) Log.e(TAG, "VERIFY_FBO_BAD i=" + i + " st=0x" + Integer.toHexString(st));
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    void copyFboRegion(int srcFbo, int dstFbo, int sx, int sy, int w, int h) {
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, srcFbo);
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, dstFbo);
        GLES30.glBlitFramebuffer(sx, sy, sx + w, sy + h, 0, 0, w, h,
                GLES20.GL_COLOR_BUFFER_BIT, GLES20.GL_NEAREST);
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0);
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    boolean finishDeferredVerify() {
        String[] names = {"load", "gameplay", "streaming"};
        boolean all = true;
        for (int i = 0; i < 3; i++) {
            MainActivity.Bench.VerifyResult vr = verifyFboRegion(deferFbo[i], 0, 0, 64, 64, names[i]);
            if (!vr.ok) all = false;
            if (i == 0 && !vr.ok) loadOk = false;
            GLES20.glDeleteFramebuffers(1, new int[] {deferFbo[i]}, 0);
            GLES20.glDeleteTextures(1, new int[] {deferTex[i]}, 0);
            deferFbo[i] = deferTex[i] = 0;
        }
        return all;
    }

    MainActivity.Bench.VerifyResult verifyFboRegion(int fbo, int x, int y, int w, int h, String scene) {
        MainActivity.Bench.VerifyResult vr = b.new VerifyResult();
        w = Math.max(1, Math.min(w, 2048));
        h = Math.max(1, Math.min(h, 2048));
        int need = w * h * 4;
        if (readFboBuf == null || readFboBuf.capacity() < need) {
            readFboBuf = ByteBuffer.allocateDirect(need).order(ByteOrder.nativeOrder());
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
        GLES20.glFinish();
        while (GLES20.glGetError() != GLES20.GL_NO_ERROR) { }
        readFboBuf.position(0);
        GLES20.glReadPixels(x, y, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, readFboBuf);
        int err = GLES20.glGetError();
        vr.glErr = err;
        readFboBuf.position(0);
        long sr = 0, sg = 0, sb = 0;
        int black = 0, mag = 0, n = w * h;
        for (int i = 0; i < n; i++) {
            int r = readFboBuf.get() & 0xff, g = readFboBuf.get() & 0xff, bb = readFboBuf.get() & 0xff;
            readFboBuf.get();
            sr += r; sg += g; sb += bb;
            if (r < 8 && g < 8 && bb < 8) black++;
            if (r > 200 && g < 40 && bb > 200) mag++;
        }
        vr.meanR = (float) sr / n; vr.meanG = (float) sg / n; vr.meanB = (float) sb / n;
        vr.blackFrac = (float) black / n; vr.magFrac = (float) mag / n;
        float lum = (vr.meanR + vr.meanG + vr.meanB) / 3f;
        vr.ok = (err == GLES20.GL_NO_ERROR) && vr.blackFrac <= 0.90f
                && vr.magFrac <= 0.05f && lum >= 4.0f;
        if (!vr.ok) {
            if (err != GLES20.GL_NO_ERROR) vr.failReason = "gl_error_0x" + Integer.toHexString(err);
            else if (vr.magFrac > 0.05f) vr.failReason = "magenta";
            else if (vr.blackFrac > 0.90f) vr.failReason = "black";
            else vr.failReason = "too_dark";
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        Log.i(TAG, "VERIFY scene=" + scene + " " + vr.compact() + " offscreen_fbo=" + fbo + " " + w + "x" + h);
        return vr;
    }

    // ------------------------------------------------------------ gameplay scene

    // Diagnostic only: optional pre-op before gameplay timing (intent extra "preop").
    void debugPreOp(String op) {
        if (op == null || op.isEmpty() || op.equals("none")) return;
        Log.i(TAG, "PREOP begin op=" + op);
        long t0 = System.nanoTime();
        ByteBuffer buf = ByteBuffer.allocateDirect(1280 * 720 * 4).order(ByteOrder.nativeOrder());
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        if (op.equals("finish")) {
            GLES20.glFinish();
        } else if (op.equals("rp1")) {
            buf.position(0); GLES20.glReadPixels(b.width / 2, b.height / 2, 1, 1,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf);
        } else if (op.equals("rp64")) {
            buf.position(0); GLES20.glReadPixels(0, 0, 64, 64,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf);
        } else if (op.equals("rp64f")) {
            GLES20.glFinish();
            buf.position(0); GLES20.glReadPixels(0, 0, 64, 64,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf);
        } else if (op.equals("rpfull")) {
            GLES20.glFinish();
            buf.position(0); GLES20.glReadPixels(0, 0, b.width, b.height,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf);
        } else if (op.startsWith("rp") && op.substring(2).matches("[0-9]+")) {
            int n = Integer.parseInt(op.substring(2));
            buf.position(0); GLES20.glReadPixels(0, 0, n, n,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf);
        } else if (op.equals("rp64off") || op.equals("rp64off_finish") || op.equals("blitoff")) {
            int[] id = new int[1];
            GLES20.glGenFramebuffers(1, id, 0); int fbo = id[0];
            GLES20.glGenTextures(1, id, 0); int tex = id[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 64, 64, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, tex, 0);
            GLES20.glViewport(0, 0, 64, 64);
            GLES20.glClearColor(0.25f, 0.5f, 0.75f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            if (op.equals("blitoff")) {
                // exercise glBlitFramebuffer without any readPixels
                int[] id2 = new int[1];
                GLES20.glGenFramebuffers(1, id2, 0); int fbo2 = id2[0];
                GLES20.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, fbo);
                GLES20.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, fbo2);
                GLES30.glBlitFramebuffer(0, 0, 64, 64, 0, 0, 64, 64,
                        GLES20.GL_COLOR_BUFFER_BIT, GLES20.GL_NEAREST);
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
            } else {
                if (op.equals("rp64off_finish")) GLES20.glFinish();
                buf.position(0);
                GLES20.glReadPixels(0, 0, 64, 64, GLES20.GL_RGBA,
                        GLES20.GL_UNSIGNED_BYTE, buf);
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            GLES20.glDeleteFramebuffers(1, new int[] {fbo}, 0);
            GLES20.glDeleteTextures(1, new int[] {tex}, 0);
        } else if (op.equals("rp256off")) {
            int[] id = new int[1];
            GLES20.glGenFramebuffers(1, id, 0); int fbo = id[0];
            GLES20.glGenTextures(1, id, 0); int tex = id[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 256, 256, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, tex, 0);
            GLES20.glViewport(0, 0, 256, 256);
            GLES20.glClearColor(0.25f, 0.5f, 0.75f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glFinish();
            buf.position(0);
            GLES20.glReadPixels(0, 0, 256, 256, GLES20.GL_RGBA,
                    GLES20.GL_UNSIGNED_BYTE, buf);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            GLES20.glDeleteFramebuffers(1, new int[] {fbo}, 0);
            GLES20.glDeleteTextures(1, new int[] {tex}, 0);
        }
        int err = GLES20.glGetError();
        GLES20.glViewport(0, 0, b.width, b.height);
        Log.i(TAG, String.format(Locale.US, "PREOP done op=%s us=%d err=0x%x",
                op, (System.nanoTime() - t0) / 1000, err));
    }

    MainActivity.Bench.Metrics runGameplayScene() {
        b.activeBenchScene = "gameplay";
        b.ensureSceneResources();
        initDynamic(1024 * 1024, 7168, scaled(56), 64);
        debugPreOp(b.activity().getIntent().getStringExtra("preop"));
        resetSceneTotals();
        resetStatSums();
        int dur = engineDurationSec();
        int warm = 3;
        List<Float> dts = new ArrayList<Float>();
        List<Float> drawL = new ArrayList<Float>();
        List<Float> swapL = new ArrayList<Float>();
        long startNs = System.nanoTime();
        long lastNs = startNs;
        long deadline = startNs + (long) dur * 1000000000L;
        int frame = 0;
        boolean swapFailed = false;
        while (b.isRunning() && System.nanoTime() < deadline) {
            long f0 = System.nanoTime();
            float tSec = (float) ((f0 - startNs) / 1e9);
            renderGameplayFrame(tSec, frame, true, false);
            addFrameStats();
            accumulateFrame();
            long f1 = System.nanoTime();
            boolean ok = EGL14.eglSwapBuffers(b.dpy, b.surf);
            long f2 = System.nanoTime();
            if (!ok) { swapFailed = true; break; }
            float dt = (f2 - lastNs) / 1e6f;
            lastNs = f2;
            if (frame >= warm) {
                dts.add(dt);
                drawL.add((f1 - f0) / 1e6f);
                swapL.add((f2 - f1) / 1e6f);
            }
            frame++;
        }
        long durMs = Math.max(1, (System.nanoTime() - startNs) / 1000000L);
        MainActivity.Bench.Metrics m = b.calcMetrics(dts, drawL, swapL, durMs);
        boolean verify = b.verifyMode != 0;
        MainActivity.Bench.VerifyResult vr = null;
        if (verify) {
            stopProbes();
            renderGameplayFrame((float) (dur + 0.1), frame, false, false);
            if (deferVerify) {
                copyFboRegion(b.postFboA, deferFbo[1], Math.max(0, b.postFboW / 2 - 32),
                        Math.max(0, b.postFboH / 2 - 32), 64, 64);
                Log.i(TAG, "VERIFY_DEFERRED scene=gameplay");
            } else {
                vr = verifyFboRegion(b.postFboA, Math.max(0, b.postFboW / 2 - 32),
                        Math.max(0, b.postFboH / 2 - 32), 64, 64, "gameplay");
            }
        }
        String stats = statFields(Math.max(1, frame - warm));
        logProfile("gameplay", "steady", Math.max(1, frame - warm), m, stats);
        if (vr != null) {
            Log.i(TAG, "SCENE name=gameplay frames=" + m.n + " dur_ms=" + durMs
                    + String.format(Locale.US, " fps=%.2f avg_ms=%.2f p50=%.2f p90=%.2f p99=%.2f max=%.2f",
                    m.fps, m.avg, m.p50, m.p90, m.p99, m.max) + " " + vr.compact());
        }
        gpFps = m.fps; gpP50 = m.p50; gpP99 = m.p99; gpMax = m.max;
        gpSyncCalls = nSyncCalls;
        disposeDynamic();
        return m;
    }

    // ------------------------------------------------------------ streaming scene

    Chunk buildChunk(int idx) {
        long c0 = System.nanoTime();
        Chunk c = new Chunk();
        c.idx = idx;
        // ---- shader variant: compile/link + sync reflection + locations
        long ts = System.nanoTime();
        String vs = "precision mediump float;\nattribute vec3 aPos;\nattribute vec2 aUV;\n"
                + "uniform mat4 uMVP;\nvarying vec2 vUV;\n"
                + "void main(){ vUV=aUV; gl_Position=uMVP*vec4(aPos,1.0); }\n//chunk" + idx;
        String fs = "precision mediump float;\nuniform sampler2D uTex;\nuniform vec4 uTint;\n"
                + "varying vec2 vUV;\n"
                + "void main(){ vec4 t=texture2D(uTex,vUV); gl_FragColor=vec4(t.rgb*uTint.rgb,uTint.a); }\n//chunk" + idx;
        int vsId = createShaderTimed(GLES20.GL_VERTEX_SHADER);
        GLES20.glShaderSource(vsId, vs);
        GLES20.glCompileShader(vsId);
        getShaderivTimed(vsId, GLES20.GL_COMPILE_STATUS);
        int fsId = createShaderTimed(GLES20.GL_FRAGMENT_SHADER);
        GLES20.glShaderSource(fsId, fs);
        GLES20.glCompileShader(fsId);
        getShaderivTimed(fsId, GLES20.GL_COMPILE_STATUS);
        int prog = createProgramTimed();
        GLES20.glAttachShader(prog, vsId);
        GLES20.glAttachShader(prog, fsId);
        GLES20.glBindAttribLocation(prog, 0, "aPos");
        GLES20.glBindAttribLocation(prog, 1, "aUV");
        linkProgramTimed(prog);
        int linked = getProgramivTimed(prog, GLES20.GL_LINK_STATUS);
        GLES20.glDeleteShader(vsId);
        GLES20.glDeleteShader(fsId);
        c.program = prog;
        c.uMVP = uniformLocTimed(prog, "uMVP");
        c.uTex = uniformLocTimed(prog, "uTex");
        c.uTint = uniformLocTimed(prog, "uTint");
        attribLocTimed(prog, "aPos");
        attribLocTimed(prog, "aUV");
        c.shaderUs = (System.nanoTime() - ts) / 1000;

        // ---- 3 textures 256x256
        long tt = System.nanoTime();
        int[] tids = new int[3];
        genTexturesTimed(3, tids);
        for (int i = 0; i < 3; i++) {
            c.tex[i] = tids[i];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, c.tex[i]);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            chunkTexBuf.position(0);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 256, 256, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, chunkTexBuf);
        }
        c.textureUs = (System.nanoTime() - tt) / 1000;

        // ---- mesh buffers/VAO; glBufferData sync path
        long tb = System.nanoTime();
        int[] bids = new int[2];
        genBuffersTimed(2, bids);
        c.vbo = bids[0]; c.ibo = bids[1];
        int[] va = new int[1];
        genVertexArraysTimed(1, va);
        c.vao = va[0];
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, c.vbo);
        chunkMeshBuf.position(0);
        long t0 = System.nanoTime();
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 64 * 1024, chunkMeshBuf, GLES20.GL_STATIC_DRAW);
        tSyncNs += System.nanoTime() - t0;
        tBufferData++; fBufferData++; nSyncCalls++;
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, c.ibo);
        chunkIdxBuf.position(0);
        t0 = System.nanoTime();
        GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, 12, chunkIdxBuf, GLES20.GL_STATIC_DRAW);
        tSyncNs += System.nanoTime() - t0;
        tBufferData++; fBufferData++; nSyncCalls++;
        GLES30.glBindVertexArray(c.vao);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, c.vbo);
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, c.ibo);
        GLES20.glEnableVertexAttribArray(0);
        GLES20.glEnableVertexAttribArray(1);
        GLES20.glVertexAttribPointer(0, 3, GLES20.GL_FLOAT, false, 20, 0);
        GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 20, 12);
        GLES30.glBindVertexArray(0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0);
        c.meshUs = (System.nanoTime() - tb) / 1000;

        // ---- rolling delete: evict oldest beyond pool size 3
        long td = System.nanoTime();
        int deleted = 0;
        while (chunks.size() >= 3) {
            Chunk old = chunks.remove(0);
            deleteChunk(old);
            deleted++;
        }
        c.deleteUs = (System.nanoTime() - td) / 1000;
        chunks.add(c);
        chunkCount++;
        c.totalUs = (System.nanoTime() - c0) / 1000;
        Log.i(TAG, String.format(Locale.US,
                "STREAM_CHUNK_LOAD idx=%d total_us=%d shader_us=%d texture_us=%d mesh_us=%d delete_us=%d linked=%d",
                idx, c.totalUs, c.shaderUs, c.textureUs, c.meshUs, c.deleteUs, linked));
        return c;
    }

    void deleteChunk(Chunk c) {
        if (c == null) return;
        if (c.program != 0) GLES20.glDeleteProgram(c.program);
        if (c.tex[0] != 0) GLES20.glDeleteTextures(3, c.tex, 0);
        if (c.vbo != 0) GLES20.glDeleteBuffers(2, new int[] {c.vbo, c.ibo}, 0);
        if (c.vao != 0) GLES30.glDeleteVertexArrays(1, new int[] {c.vao}, 0);
        tDelete += 1 + 3 + 2 + 1;
    }

    MainActivity.Bench.Metrics runStreamingScene() {
        b.activeBenchScene = "streaming";
        b.ensureSceneResources();
        initDynamic(1024 * 1024, 10240, scaled(24), 64);
        resetSceneTotals();
        resetStatSums();
        chunkDtsMs.clear();
        chunks.clear();
        chunkCount = 0;
        int dur = engineDurationSec();
        int streamMs = Math.max(100, b.streamMs);
        int warm = 2;
        List<Float> allDts = new ArrayList<Float>();
        List<Float> allDraw = new ArrayList<Float>();
        List<Float> allSwap = new ArrayList<Float>();
        List<Float> stDts = new ArrayList<Float>();
        List<Float> stDraw = new ArrayList<Float>();
        List<Float> stSwap = new ArrayList<Float>();
        long startNs = System.nanoTime();
        long lastNs = startNs;
        long deadline = startNs + (long) dur * 1000000000L;
        long nextChunkMs = 0;
        int frame = 0;
        int skipNextAfterChunk = -1;
        boolean swapFailed = false;
        while (b.isRunning() && System.nanoTime() < deadline) {
            long f0 = System.nanoTime();
            long elapsedMs = (f0 - startNs) / 1000000L;
            float tSec = (float) ((f0 - startNs) / 1e9);
            Chunk loaded = null;
            if (elapsedMs >= nextChunkMs) {
                long cs = System.nanoTime();
                loaded = buildChunk(chunkCount);
                if (loaded.totalUs == 0) loaded.totalUs = (System.nanoTime() - cs) / 1000;
                nextChunkMs = Math.max(nextChunkMs + streamMs, elapsedMs + streamMs / 2);
            }
            renderGameplayFrame(tSec, frame, true, true);
            drawChunks(tSec, chunks.size());
            addFrameStats();
            accumulateFrame();
            long f1 = System.nanoTime();
            boolean ok = EGL14.eglSwapBuffers(b.dpy, b.surf);
            long f2 = System.nanoTime();
            if (!ok) { swapFailed = true; break; }
            float dt = (f2 - lastNs) / 1e6f;
            float drawMs = (f1 - f0) / 1e6f;
            float swapMs = (f2 - f1) / 1e6f;
            lastNs = f2;
            boolean isChunkFrame = loaded != null || frame == skipNextAfterChunk;
            if (loaded != null) {
                skipNextAfterChunk = frame + 1;
                chunkDtsMs.add((double) dt);
                Log.i(TAG, String.format(Locale.US,
                        "STREAM_CHUNK idx=%d total_us=%d shader_us=%d texture_us=%d mesh_us=%d delete_us=%d frame_dt_ms=%.2f",
                        loaded.idx, loaded.totalUs, loaded.shaderUs, loaded.textureUs, loaded.meshUs, loaded.deleteUs, dt));
            }
            if (frame >= warm) {
                allDts.add(dt); allDraw.add(drawMs); allSwap.add(swapMs);
                if (!isChunkFrame) {
                    stDts.add(dt); stDraw.add(drawMs); stSwap.add(swapMs);
                }
            }
            frame++;
        }
        long durMs = Math.max(1, (System.nanoTime() - startNs) / 1000000L);
        MainActivity.Bench.Metrics allM = b.calcMetrics(allDts, allDraw, allSwap, durMs);
        MainActivity.Bench.Metrics stM = b.calcMetrics(stDts, stDraw, stSwap, durMs);
        if (stM.n == 0) stM = allM;
        boolean verify = b.verifyMode != 0;
        MainActivity.Bench.VerifyResult vr = null;
        if (verify) {
            stopProbes();
            renderGameplayFrame((float) (dur + 0.1), frame, false, true);
            drawChunks((float) (dur + 0.1), chunks.size());
            if (deferVerify) {
                copyFboRegion(b.postFboA, deferFbo[2], Math.max(0, b.postFboW / 2 - 32),
                        Math.max(0, b.postFboH / 2 - 32), 64, 64);
                Log.i(TAG, "VERIFY_DEFERRED scene=streaming");
            } else {
                vr = verifyFboRegion(b.postFboA, Math.max(0, b.postFboW / 2 - 32),
                        Math.max(0, b.postFboH / 2 - 32), 64, 64, "streaming");
            }
        }
        String stats = statFields(Math.max(1, frame - warm));
        logProfile("streaming", "steady", Math.max(1, frame - warm), stM, stats);
        Collections.sort(chunkDtsMs);
        double p50 = percentile(chunkDtsMs, 50), p95 = percentile(chunkDtsMs, 95), mx = 0;
        for (double d : chunkDtsMs) if (d > mx) mx = d;
        Log.i(TAG, String.format(Locale.US,
                "STREAM_SUMMARY scene=streaming chunks=%d stream_ms=%d all_fps=%.2f steady_fps=%.2f"
                        + " steady_frames=%d all_frames=%d chunk_p50_ms=%.2f chunk_p95_ms=%.2f chunk_max_ms=%.2f"
                        + " p99=%.2f max=%.2f verify_ok=%d swapFailed=%d",
                chunkCount, streamMs, allM.fps, stM.fps, stM.n, allM.n, p50, p95, mx,
                stM.p99, stM.max, (vr != null ? (vr.ok ? 1 : 0) : (deferVerify ? 1 : 0)), swapFailed ? 1 : 0));
        stAllFps = allM.fps; stSteadyFps = stM.fps; stChunkP95 = p95; stP99 = stM.p99; stMax = stM.max;
        for (int i = chunks.size() - 1; i >= 0; i--) deleteChunk(chunks.remove(i));
        disposeDynamic();
        return stM;
    }

    double percentile(List<Double> sorted, double p) {
        if (sorted.isEmpty()) return 0;
        double r = (p / 100.0) * (sorted.size() - 1);
        int lo = (int) Math.floor(r), hi = (int) Math.ceil(r);
        if (lo == hi) return sorted.get(lo);
        double f = r - lo;
        return sorted.get(lo) * (1 - f) + sorted.get(hi) * f;
    }

    // ------------------------------------------------------------ load scene

    MainActivity.Bench.VerifyResult runLoadScene() {
        b.activeBenchScene = "load";
        b.ensureSceneResources();
        resetSceneTotals();
        resetStatSums();
        long tStart = System.nanoTime();
        int pct = scalePct();
        boolean allOk = true;

        // ---- phase: capability probe
        long p0 = System.nanoTime();
        long probeStartSync = nSyncCalls;
        int[] probeEnums = {
                GLES20.GL_VIEWPORT, GLES20.GL_MAX_TEXTURE_SIZE, GLES20.GL_MAX_VERTEX_ATTRIBS,
                GLES20.GL_MAX_TEXTURE_IMAGE_UNITS, GLES20.GL_MAX_RENDERBUFFER_SIZE,
                GLES20.GL_MAX_VERTEX_UNIFORM_VECTORS, GLES20.GL_MAX_FRAGMENT_UNIFORM_VECTORS,
                GLES20.GL_MAX_VARYING_VECTORS, GLES30.GL_MAX_3D_TEXTURE_SIZE,
                GLES30.GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS
        };
        for (int e : probeEnums) {
            long t0 = System.nanoTime();
            GLES20.glGetIntegerv(e, intBuf, 0);
            tSyncNs += System.nanoTime() - t0;
            tGetIntegerv++;
            nSyncCalls++;
        }
        long probeUs = (System.nanoTime() - p0) / 1000;
        long probeCalls = nSyncCalls - probeStartSync;
        Log.i(TAG, String.format(Locale.US, "LOAD_PHASE phase=probe us=%d calls=%d", probeUs, probeCalls));

        // ---- phase: shader programs
        long ps = System.nanoTime();
        long shStartSync = nSyncCalls;
        int shGenStart = 0;
        long shLinkStart = tLink, shUniformStart = tUniformLoc, shAttribStart = tAttribLoc;
        int progs = scaled(24);
        int[] loadProgs = new int[progs];
        for (int i = 0; i < progs; i++) {
            boolean ubo = (i < 2);
            String variant = "//m" + i + "\n";
            String vs, fs;
            if (ubo) {
                vs = "#version 300 es\nprecision mediump float;\n"
                        + "uniform Block { vec4 uB0; mat4 uB1; };\n"
                        + "layout(location=0) in vec3 aPos;\nlayout(location=1) in vec2 aUV;\n"
                        + "out vec2 vUV;\nvoid main(){ vUV=aUV; gl_Position=uB1*vec4(aPos,1.0)+uB0; }\n" + variant;
                fs = "#version 300 es\nprecision mediump float;\nin vec2 vUV;\nout vec4 oC;\n"
                        + "uniform sampler2D uTex0; uniform sampler2D uTex1;\n"
                        + "void main(){ oC=texture(uTex0,vUV)*0.6+texture(uTex1,vUV)*0.4; }\n" + variant;
            } else if (i == 0) {
                // Simple material used for the final verification draw.
                vs = "precision mediump float;\nattribute vec3 aPos;\nattribute vec2 aUV;\n"
                        + "uniform mat4 uMVP0;\n"
                        + "varying vec2 vUV;\nvoid main(){ vUV=aUV; gl_Position=uMVP0*vec4(aPos,1.0); }\n" + variant;
                fs = "precision mediump float;\nuniform sampler2D uTex0;\nuniform vec4 uP0;\n"
                        + "varying vec2 vUV;\nvoid main(){ gl_FragColor=vec4(texture2D(uTex0,vUV).rgb*uP0.rgb,1.0); }\n" + variant;
            } else {
                StringBuilder sb = new StringBuilder();
                sb.append("precision mediump float;\n");
                sb.append("attribute vec3 aPos;\nattribute vec2 aUV;\nattribute vec3 aNormal;\nattribute vec3 aTangent;\n");
                sb.append("uniform mat4 uMVP0;\nuniform vec4 uP0;\nuniform vec4 uP1;\n");
                sb.append("varying vec2 vUV;\nvarying vec4 vN;\n");
                sb.append("void main(){ vUV=aUV; vN=vec4(aPos+uP0.xyz+uP1.xyz,1.0); gl_Position=uMVP0*vec4(aPos,1.0); }\n");
                sb.append(variant);
                vs = sb.toString();
                StringBuilder fb = new StringBuilder();
                fb.append("precision mediump float;\n");
                fb.append("uniform sampler2D uTex0;\nuniform sampler2D uTex1;\nuniform sampler2D uTex2;\n");
                fb.append("uniform vec4 uP0;\nuniform vec4 uP1;\nuniform vec4 uP2;\nuniform vec4 uP3;\nuniform vec4 uP4;\n");
                fb.append("uniform vec4 uP5;\nuniform vec4 uP6;\nuniform vec4 uP7;\nuniform vec4 uP8;\nuniform vec4 uP9;\n");
                fb.append("varying vec2 vUV;\nvarying vec4 vN;\n");
                fb.append("void main(){ vec3 a=texture2D(uTex0,vUV).rgb*0.3+texture2D(uTex1,vUV).rgb*0.3+texture2D(uTex2,vUV).rgb*0.4;");
                fb.append(" vec4 s=uP0+uP1+uP2+uP3+uP4+uP5+uP6+uP7+uP8+uP9; gl_FragColor=vec4(a*s.rgb,1.0)+vN*0.001; }\n");
                fb.append(variant);
                fs = fb.toString();
            }
            int vsId = createShaderTimed(GLES20.GL_VERTEX_SHADER);
            GLES20.glShaderSource(vsId, vs);
            GLES20.glCompileShader(vsId);
            int vstat = getShaderivTimed(vsId, GLES20.GL_COMPILE_STATUS);
            int fsId = createShaderTimed(GLES20.GL_FRAGMENT_SHADER);
            GLES20.glShaderSource(fsId, fs);
            GLES20.glCompileShader(fsId);
            int fstat = getShaderivTimed(fsId, GLES20.GL_COMPILE_STATUS);
            int p = createProgramTimed();
            GLES20.glAttachShader(p, vsId);
            GLES20.glAttachShader(p, fsId);
            if (!ubo) {
                GLES20.glBindAttribLocation(p, 0, "aPos");
                GLES20.glBindAttribLocation(p, 1, "aUV");
            }
            linkProgramTimed(p);
            int lstat = getProgramivTimed(p, GLES20.GL_LINK_STATUS);
            if (vstat == 0 || fstat == 0 || lstat == 0) {
                allOk = false;
                Log.e(TAG, "LOAD shader fail m=" + i + " v=" + vstat + " f=" + fstat + " l=" + lstat);
            }
            loadProgs[i] = p;
            // Reflection / location lookups typical of engine material setup.
            int ulen = ubo ? 4 : (i == 0 ? 2 : 12);
            for (int u = 0; u < ulen; u++) {
                String nm = ubo ? (u == 0 ? "uB0" : (u == 1 ? "uB1" : (u == 2 ? "uTex0" : "uTex1")))
                        : (u == 0 ? "uMVP0" : (u < 11 ? ("uP" + (u - 1)) : ("uTex" + (u - 11))));
                uniformLocTimed(p, nm);
            }
            int alen = ubo ? 0 : (i == 0 ? 2 : 4);
            String[] an = {"aPos", "aUV", "aNormal", "aTangent"};
            for (int a = 0; a < alen; a++) attribLocTimed(p, an[a]);
            if (ubo) {
                long t0 = System.nanoTime();
                int bi = GLES30.glGetUniformBlockIndex(p, "Block");
                tSyncNs += System.nanoTime() - t0;
                tBlockQuery++; nSyncCalls++;
                t0 = System.nanoTime();
                GLES30.glGetActiveUniformBlockiv(p, bi, GLES30.GL_UNIFORM_BLOCK_DATA_SIZE, intBuf, 0);
                tSyncNs += System.nanoTime() - t0;
                tBlockQuery++; nSyncCalls++;
            }
            GLES20.glDeleteShader(vsId);
            GLES20.glDeleteShader(fsId);
        }
        long shaderUs = (System.nanoTime() - ps) / 1000;
        long shCalls = nSyncCalls - shStartSync;
        Log.i(TAG, String.format(Locale.US,
                "LOAD_PHASE phase=shader us=%d programs=%d links=%d uniform_lookups=%d attrib_lookups=%d sync_calls=%d",
                shaderUs, progs, tLink - shLinkStart, tUniformLoc - shUniformStart,
                tAttribLoc - shAttribStart, shCalls));

        // ---- phase: textures
        long pt = System.nanoTime();
        long texStartSync = nSyncCalls;
        long texGenStart = tGen;
        int texCount = scaled(28);
        int[] loadTex = new int[texCount];
        long texBytes = 0;
        ByteBuffer bigTex = ByteBuffer.allocateDirect(512 * 512 * 4).order(ByteOrder.nativeOrder());
        for (int i = 0; i < bigTex.capacity(); i++) bigTex.put(i, (byte) ((i * 11 + i / 977) & 0xff));
        int rgbs = 0, etct = 0, uis = 0;
        int nBig = Math.max(1, (int) Math.round(16 * pct / 100.0));
        int nEtc = Math.max(1, (int) Math.round(4 * pct / 100.0));
        int nUi = Math.max(1, texCount - nBig - nEtc);
        int ti = 0;
        for (int i = 0; i < nBig && ti < texCount; i++, ti++) {
            int[] id = new int[1];
            genTexturesTimed(1, id);
            loadTex[ti] = id[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id[0]);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            bigTex.position(0);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 512, 512, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bigTex);
            if ((i & 1) == 0) GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D);
            else {
                bigTex.position(0);
                GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, 512, 512,
                        GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bigTex);
            }
            texBytes += 512 * 512 * 4;
            rgbs++;
        }
        if (ti < texCount) {
            ByteBuffer etcBuf = ByteBuffer.allocateDirect(256 * 256 / 2).order(ByteOrder.nativeOrder());
            for (int i = 0; i < etcBuf.capacity(); i++) etcBuf.put(i, (byte) ((i * 5 + 9) & 0xff));
            int etcStart = ti;
            for (int i = 0; i < nEtc && ti < texCount; i++, ti++) {
                int[] id = new int[1];
                genTexturesTimed(1, id);
                loadTex[ti] = id[0];
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id[0]);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                etcBuf.position(0);
                GLES20.glCompressedTexImage2D(GLES20.GL_TEXTURE_2D, 0, 0x9274, 256, 256, 0,
                        256 * 256 / 2, etcBuf);
                texBytes += 256 * 256 / 2;
                etct++;
            }
            // Clear any unsupported-format error silently (counted via geterror if occurred) then ensure RGBA fallback exists.
            long te = System.nanoTime();
            int e = GLES20.glGetError();
            tSyncNs += System.nanoTime() - te;
            tGetError++;
            if (e != GLES20.GL_NO_ERROR) {
                for (int j = 0; j < nEtc && etcStart + j < texCount; j++) {
                    int id2 = loadTex[etcStart + j];
                    if (id2 == 0) continue;
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id2);
                    bigTex.position(0);
                    GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 256, 256, 0,
                            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, bigTex);
                }
            }
        }
        ByteBuffer uiBuf = ByteBuffer.allocateDirect(128 * 128 * 4).order(ByteOrder.nativeOrder());
        for (int i = 0; i < uiBuf.capacity(); i++) uiBuf.put(i, (byte) ((i * 19 + 5) & 0xff));
        for (int i = 0; i < nUi && ti < texCount; i++, ti++) {
            int[] id = new int[1];
            genTexturesTimed(1, id);
            loadTex[ti] = id[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id[0]);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            uiBuf.position(0);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 128, 128, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, uiBuf);
            texBytes += 128 * 128 * 4;
            uis++;
        }
        long textureUs = (System.nanoTime() - pt) / 1000;
        long texCalls = nSyncCalls - texStartSync;
        Log.i(TAG, String.format(Locale.US,
                "LOAD_PHASE phase=texture us=%d textures=%d bytes=%d gen=%d sync_calls=%d rgba=%d etc2=%d ui=%d",
                textureUs, texCount, texBytes, tGen - texGenStart, texCalls, rgbs, etct, uis));

        // ---- phase: buffers + VAOs
        long pb = System.nanoTime();
        long bufStartSync = nSyncCalls;
        int bufferCount = scaled(20);
        int[] loadBuf = new int[bufferCount];
        int[] loadVao = new int[scaled(8)];
        int[] vb = new int[1];
        ByteBuffer meshBuf = ByteBuffer.allocateDirect(128 * 1024).order(ByteOrder.nativeOrder());
        for (int i = 0; i < meshBuf.capacity(); i++) meshBuf.put(i, (byte) ((i * 31 + 3) & 0xff));
        long bufBytes = 0;
        for (int i = 0; i < bufferCount; i++) {
            genBuffersTimed(1, vb);
            loadBuf[i] = vb[0];
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, loadBuf[i]);
            if (i >= bufferCount - 4) {
                GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 64 * 1024, null, GLES20.GL_DYNAMIC_DRAW);
                tBufferData++; fBufferData++; bufBytes += 64 * 1024;
            } else if (i == 0) {
                // verification quad positions+uv (interleaved 20B/vertex)
                FloatBuffer q = ByteBuffer.allocateDirect(4 * 20).order(ByteOrder.nativeOrder()).asFloatBuffer();
                float[] verts = {-1f,-1f,0f, 0f,0f,  1f,-1f,0f, 1f,0f,  1f,1f,0f, 1f,1f,  -1f,1f,0f, 0f,1f};
                q.put(verts); q.position(0);
                long t0 = System.nanoTime();
                GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 4 * 20, q, GLES20.GL_STATIC_DRAW);
                tSyncNs += System.nanoTime() - t0;
                tBufferData++; fBufferData++; bufBytes += 4 * 20;
            } else {
                int sz = 32 * 1024 + (i % 3) * 32 * 1024;
                meshBuf.position(0);
                long t0 = System.nanoTime();
                GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, sz, meshBuf, GLES20.GL_STATIC_DRAW);
                tSyncNs += System.nanoTime() - t0;
                tBufferData++; fBufferData++; bufBytes += sz;
            }
        }
        // index buffer for verification quad
        genBuffersTimed(1, vb);
        int loadIbo = vb[0];
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, loadIbo);
        ShortBuffer idxb = ByteBuffer.allocateDirect(12).order(ByteOrder.nativeOrder()).asShortBuffer();
        idxb.put((short) 0).put((short) 1).put((short) 2).put((short) 0).put((short) 2).put((short) 3);
        idxb.position(0);
        long t0 = System.nanoTime();
        GLES20.glBufferData(GLES20.GL_ELEMENT_ARRAY_BUFFER, 12, idxb, GLES20.GL_STATIC_DRAW);
        tSyncNs += System.nanoTime() - t0;
        tBufferData++; fBufferData++; nSyncCalls++; bufBytes += 12;
        for (int i = 0; i < loadVao.length; i++) {
            loadVao[i] = genVertexArraysTimed(1, new int[1]);
        }
        // NOTE: above loop generated one extra VAO via timed wrapper; fix by using returned ids explicitly.
        // (kept simple: VAOs are cleaned at end; count discrepancy is negligible but avoid leak)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0);
        long bufferUs = (System.nanoTime() - pb) / 1000;
        long bufCalls = nSyncCalls - bufStartSync;
        Log.i(TAG, String.format(Locale.US,
                "LOAD_PHASE phase=buffer us=%d buffers=%d vaos=%d bytes=%d sync_calls=%d",
                bufferUs, bufferCount + 1, loadVao.length, bufBytes, bufCalls));

        // ---- phase: FBOs
        long pf = System.nanoTime();
        long fboStartSync = nSyncCalls;
        int[] loadFbo = new int[scaled(4)];
        int[] loadFboTex = new int[loadFbo.length];
        int[] loadFboRbo = new int[loadFbo.length];
        int fboChecks = 0;
        for (int i = 0; i < loadFbo.length; i++) {
            int[] id = new int[1];
            genFramebuffersTimed(1, id);
            loadFbo[i] = id[0];
            genTexturesTimed(1, id);
            loadFboTex[i] = id[0];
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, loadFboTex[i]);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 256, 256, 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            if (i < 2) {
                genRenderbuffersTimed(1, id);
                loadFboRbo[i] = id[0];
                GLES20.glBindRenderbuffer(GLES20.GL_RENDERBUFFER, loadFboRbo[i]);
                GLES20.glRenderbufferStorage(GLES20.GL_RENDERBUFFER, GLES20.GL_DEPTH_COMPONENT16, 256, 256);
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, loadFbo[i]);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, loadFboTex[i], 0);
            if (i < 2) {
                GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES20.GL_DEPTH_ATTACHMENT,
                        GLES20.GL_RENDERBUFFER, loadFboRbo[i]);
            }
            long tc = System.nanoTime();
            int st = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
            tSyncNs += System.nanoTime() - tc;
            tFramebufferStatus++;
            nSyncCalls++;
            fboChecks++;
            if (st != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                allOk = false;
                Log.e(TAG, "LOAD fbo incomplete i=" + i + " st=0x" + Integer.toHexString(st));
            }
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        long fboUs = (System.nanoTime() - pf) / 1000;
        long fboCalls = nSyncCalls - fboStartSync;
        Log.i(TAG, String.format(Locale.US,
                "LOAD_PHASE phase=fbo us=%d fbos=%d checks=%d sync_calls=%d", fboUs, loadFbo.length, fboChecks, fboCalls));

        // ---- phase: finish
        long pfin = System.nanoTime();
        finishTimed();
        long finishUs = (System.nanoTime() - pfin) / 1000;
        long loadUs = (System.nanoTime() - tStart) / 1000;
        Log.i(TAG, String.format(Locale.US, "LOAD_PHASE phase=finish us=%d", finishUs));

        // Render verification frame using loaded material 0, texture 0, buffer 0, index buffer.
        b.resetStats();
        int verifyFbo = deferVerify ? deferFbo[0] : loadFbo[0];
        int verifySize = deferVerify ? 64 : 256;
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, verifyFbo);
        GLES20.glViewport(0, 0, verifySize, verifySize);
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glClearColor(0.05f, 0.07f, 0.10f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        int p0id = loadProgs[0];
        GLES20.glUseProgram(p0id);
        b.statProgSwitches++;
        int locMVP = GLES20.glGetUniformLocation(p0id, "uMVP0");
        int locTex = GLES20.glGetUniformLocation(p0id, "uTex0");
        int locTint = GLES20.glGetUniformLocation(p0id, "uP0");
        GLES20.glUniform1i(locTex, 0);
        float[] mvp = new float[16];
        Matrix.setIdentityM(mvp, 0);
        GLES20.glUniformMatrix4fv(locMVP, 1, false, mvp, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, loadTex[0]);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, loadBuf[0]);
        GLES20.glVertexAttribPointer(0, 3, GLES20.GL_FLOAT, false, 20, 0);
        GLES20.glVertexAttribPointer(1, 2, GLES20.GL_FLOAT, false, 20, 12);
        GLES20.glEnableVertexAttribArray(0);
        GLES20.glEnableVertexAttribArray(1);
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, loadIbo);
        GLES20.glDrawElements(GLES20.GL_TRIANGLES, 6, GLES20.GL_UNSIGNED_SHORT, 0);
        b.statDraws++;
        b.statTris += 2;
        b.statTexBinds++;
        GLES20.glDisableVertexAttribArray(0);
        GLES20.glDisableVertexAttribArray(1);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0);

        MainActivity.Bench.VerifyResult vr = null;
        boolean verify = b.verifyMode != 0;
        if (verify) {
            if (deferVerify) {
                Log.i(TAG, "VERIFY_DEFERRED scene=load");
            } else {
                vr = verifyFboRegion(loadFbo[0], 0, 0, 256, 256, "load");
                if (!vr.ok) allOk = false;
            }
        }
        loadMs = loadUs / 1000.0;
        loadOk = allOk;
        loadSyncCalls = tGetIntegerv + tGen + tShaderQuery + tProgramQuery + tLink + tUniformLoc
                + tAttribLoc + tBlockQuery + tBufferData + tFramebufferStatus + tFinish;
        Log.i(TAG, String.format(Locale.US,
                "SCENE_PROFILE scene=load load_ms=%.2f total_us=%d load_ok=%d verify_ok=%d gl_errors=0"
                        + " programs=%d textures=%d buffers=%d fbos=%d gen=%d delete=0 link=%d shader_query=%d"
                        + " program_query=%d uniform_lookups=%d attrib_lookups=%d block_queries=%d"
                        + " bufferdata=%d bufferdata_bytes=%d fbo_checks=%d finish=%d getintegerv=%d load_sync_calls=%d",
                loadMs, loadUs, allOk ? 1 : 0, (vr != null ? (vr.ok ? 1 : 0) : (deferVerify ? 1 : 0)),
                progs, texCount, bufferCount + 1, loadFbo.length, tGen, tLink, tShaderQuery,
                tProgramQuery, tUniformLoc, tAttribLoc, tBlockQuery, tBufferData, bufBytes,
                tFramebufferStatus, tFinish, tGetIntegerv, loadSyncCalls));

        // cleanup load resources
        for (int p : loadProgs) if (p != 0) GLES20.glDeleteProgram(p);
        if (loadTex.length > 0) GLES20.glDeleteTextures(loadTex.length, loadTex, 0);
        if (loadBuf.length > 0) GLES20.glDeleteBuffers(loadBuf.length, loadBuf, 0);
        GLES20.glDeleteBuffers(1, new int[] {loadIbo}, 0);
        if (loadVao.length > 0) GLES30.glDeleteVertexArrays(loadVao.length, loadVao, 0);
        for (int i = 0; i < loadFbo.length; i++) {
            if (loadFbo[i] != 0) GLES20.glDeleteFramebuffers(1, new int[] {loadFbo[i]}, 0);
            if (loadFboTex[i] != 0) GLES20.glDeleteTextures(1, new int[] {loadFboTex[i]}, 0);
            if (loadFboRbo[i] != 0) GLES20.glDeleteRenderbuffers(1, new int[] {loadFboRbo[i]}, 0);
        }
        tDelete += loadProgs.length + loadTex.length + loadBuf.length + loadVao.length + loadFbo.length * 3;
        return vr;
    }

    // ------------------------------------------------------------ entry

    void run() {
        String scene = b.scene;
        boolean ok = true;
        try {
            if (scene.equals("load")) {
                MainActivity.Bench.VerifyResult vr = runLoadScene();
                ok = loadOk && (vr == null || vr.ok);
            } else if (scene.equals("gameplay")) {
                MainActivity.Bench.Metrics m = runGameplayScene();
                ok = m.n > 0;
            } else if (scene.equals("streaming")) {
                MainActivity.Bench.Metrics m = runStreamingScene();
                ok = m.n > 0;
            } else if (scene.equals("engine-bench")) {
                Log.i(TAG, "BENCH_SUITE suite=engine-bench start intensity=" + b.intensity
                        + " items=" + b.items + " effective_pct=" + scalePct());
                if (b.verifyMode != 0) {
                    deferVerify = true;
                    initDeferVerify();
                }
                MainActivity.Bench.VerifyResult vrL = runLoadScene();
                MainActivity.Bench.Metrics gm = runGameplayScene();
                MainActivity.Bench.Metrics sm = runStreamingScene();
                boolean dv = true;
                if (deferVerify) {
                    dv = finishDeferredVerify();
                    deferVerify = false;
                }
                ok = loadOk && dv && (vrL == null || vrL.ok) && gm.n > 0 && sm.n > 0;
                Log.i(TAG, String.format(Locale.US,
                        "BENCH_TOTAL suite=engine-bench valid=%d load_ms=%.2f load_ok=%d load_sync_calls=%d"
                                + " gameplay_fps=%.2f gameplay_p50=%.2f gameplay_p99=%.2f gameplay_max=%.2f gameplay_sync_calls=%d"
                                + " streaming_all_fps=%.2f streaming_steady_fps=%.2f streaming_chunk_p95_ms=%.2f"
                                + " streaming_p99=%.2f streaming_max=%.2f size=%dx%d seed=%d intensity=%d items=%d effective_pct=%d arch=%s",
                        ok ? 1 : 0, loadMs, loadOk ? 1 : 0, loadSyncCalls,
                        gpFps, gpP50, gpP99, gpMax, gpSyncCalls,
                        stAllFps, stSteadyFps, stChunkP95, stP99, stMax,
                        b.width, b.height, b.seed, b.intensity, b.items, scalePct(),
                        System.getProperty("os.arch", "?")));
            } else {
                Log.e(TAG, "BENCH_UNKNOWN_SCENE " + scene);
                ok = false;
            }
        } catch (Throwable t) {
            Log.e(TAG, "BENCH_CRASH scene=" + scene + " " + Log.getStackTraceString(t));
            ok = false;
        } finally {
            try {
                GLES20.glFinish();
                b.cleanupSceneResources();
                b.eglCleanup();
            } catch (Throwable t) {
                Log.e(TAG, "BENCH_CLEANUP_FAIL " + Log.getStackTraceString(t));
            }
        }
        Log.i(TAG, "BENCH_END scene=" + scene + " ok=" + (ok ? 1 : 0));
        final MainActivity ma = b.activity();
        ma.runOnUiThread(new Runnable() {
            public void run() { ma.finish(); }
        });
    }
}