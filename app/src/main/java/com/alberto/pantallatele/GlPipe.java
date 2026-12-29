package com.alberto.pantallatele;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Copia la pantalla al codificador a ritmo constante. Android solo entrega fotogramas cuando algo
 * cambia; repetirlos evita que la tele se pare con la imagen quieta.
 */
final class GlPipe extends Thread {
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final int JPEG_W = 960, JPEG_H = 540;

    private final int width, height, fps;
    private final Surface target;
    private final Hub hub;
    private final CountDownLatch ready = new CountDownLatch(1);
    private final AtomicInteger frames = new AtomicInteger();
    private volatile boolean running = true;
    private volatile RuntimeException error;
    private SurfaceTexture texture;
    private Surface input;

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface window = EGL14.EGL_NO_SURFACE, small = EGL14.EGL_NO_SURFACE;
    private int program, texId, aPos, uMat;
    private final float[] matrix = new float[16];
    private final FloatBuffer quad;

    GlPipe(int width, int height, int fps, Surface target, Hub hub) {
        super("gl");
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.target = target;
        this.hub = hub;
        quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(new float[]{0, 0, 1, 0, 0, 1, 1, 1}).position(0);
    }

    /** Superficie en la que Android dibuja la pantalla. */
    Surface awaitInput() {
        try {
            if (!ready.await(5, TimeUnit.SECONDS)) throw new RuntimeException("OpenGL no responde");
        } catch (InterruptedException e) { throw new RuntimeException(e); }
        if (error != null) throw error;
        return input;
    }

    void finish() {
        running = false;
        try { join(2000); } catch (InterruptedException ignored) { }
    }

    @Override public void run() {
        try {
            setup();
            ready.countDown();
            loop();
        } catch (RuntimeException e) {
            error = e;
        } finally {
            ready.countDown();
            release();
        }
    }

    private void loop() {
        long step = 1000000000L / fps, next = System.nanoTime(), lastJpeg = 0;
        boolean any = false;
        ByteBuffer pixels = ByteBuffer.allocateDirect(JPEG_W * JPEG_H * 4).order(ByteOrder.nativeOrder());
        Bitmap bmp = null;
        while (running) {
            long now = System.nanoTime();
            if (now < next) {
                try { Thread.sleep((next - now) / 1000000, (int) ((next - now) % 1000000)); }
                catch (InterruptedException e) { return; }
                continue;
            }
            next = Math.max(next + step, now - step);
            int n = frames.getAndSet(0);
            while (n-- > 0) { texture.updateTexImage(); any = true; }
            if (!any) continue;
            texture.getTransformMatrix(matrix);
            draw(width, height);
            EGLExt.eglPresentationTimeANDROID(display, window, now);
            EGL14.eglSwapBuffers(display, window);

            if (hub.wantsJpeg() && now - lastJpeg > 65000000L) {
                lastJpeg = now;
                EGL14.eglMakeCurrent(display, small, small, context);
                flipY();
                draw(JPEG_W, JPEG_H);
                pixels.position(0);
                GLES20.glReadPixels(0, 0, JPEG_W, JPEG_H, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels);
                EGL14.eglMakeCurrent(display, window, window, context);
                if (bmp == null) bmp = Bitmap.createBitmap(JPEG_W, JPEG_H, Bitmap.Config.ARGB_8888);
                pixels.position(0);
                bmp.copyPixelsFromBuffer(pixels);
                ByteArrayOutputStream o = new ByteArrayOutputStream(120000);
                bmp.compress(Bitmap.CompressFormat.JPEG, 70, o);
                hub.jpeg(o.toByteArray());
            }
        }
    }

    /** OpenGL lee de abajo arriba; se invierte para que el JPEG salga derecho. */
    private void flipY() {
        for (int i = 0; i < 4; i++) {
            matrix[12 + i] += matrix[4 + i];
            matrix[4 + i] = -matrix[4 + i];
        }
    }

    private void draw(int w, int h) {
        GLES20.glViewport(0, 0, w, h);
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniformMatrix4fv(uMat, 1, false, matrix, 0);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private void setup() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] v = new int[2];
        check(EGL14.eglInitialize(display, v, 0, v, 1), "eglInitialize");
        EGLConfig win = config(EGL14.EGL_WINDOW_BIT, true), pb = config(EGL14.EGL_PBUFFER_BIT, false);
        EGLConfig both = config(EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT, true);
        if (both != null) { win = both; pb = both; }
        check(win != null, "eglChooseConfig");
        context = EGL14.eglCreateContext(display, win, EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        check(context != null && context != EGL14.EGL_NO_CONTEXT, "eglCreateContext");
        window = EGL14.eglCreateWindowSurface(display, win, target, new int[]{EGL14.EGL_NONE}, 0);
        check(window != null && window != EGL14.EGL_NO_SURFACE, "eglCreateWindowSurface");
        if (pb != null) small = EGL14.eglCreatePbufferSurface(display, pb,
                new int[]{EGL14.EGL_WIDTH, JPEG_W, EGL14.EGL_HEIGHT, JPEG_H, EGL14.EGL_NONE}, 0);
        check(EGL14.eglMakeCurrent(display, window, window, context), "eglMakeCurrent");

        program = GLES20.glCreateProgram();
        shader(GLES20.GL_VERTEX_SHADER, "attribute vec2 p;uniform mat4 m;varying vec2 t;"
                + "void main(){gl_Position=vec4(p*2.0-1.0,0.0,1.0);t=(m*vec4(p,0.0,1.0)).xy;}");
        shader(GLES20.GL_FRAGMENT_SHADER, "#extension GL_OES_EGL_image_external : require\n"
                + "precision mediump float;varying vec2 t;uniform samplerExternalOES s;"
                + "void main(){gl_FragColor=vec4(texture2D(s,t).rgb,1.0);}");
        GLES20.glLinkProgram(program);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, ok, 0);
        check(ok[0] == GLES20.GL_TRUE, "glLinkProgram");
        aPos = GLES20.glGetAttribLocation(program, "p");
        uMat = GLES20.glGetUniformLocation(program, "m");

        int[] id = new int[1];
        GLES20.glGenTextures(1, id, 0);
        texId = id[0];
        int oes = GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
        GLES20.glBindTexture(oes, texId);
        GLES20.glTexParameteri(oes, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(oes, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(oes, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(oes, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        texture = new SurfaceTexture(texId);
        texture.setDefaultBufferSize(width, height);
        texture.setOnFrameAvailableListener(st -> frames.incrementAndGet(), new Handler(Looper.getMainLooper()));
        input = new Surface(texture);
    }

    private EGLConfig config(int type, boolean recordable) {
        int[] a = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, type,
                recordable ? EGL_RECORDABLE_ANDROID : EGL14.EGL_NONE, 1, EGL14.EGL_NONE};
        EGLConfig[] c = new EGLConfig[1];
        int[] n = new int[1];
        return EGL14.eglChooseConfig(display, a, 0, c, 0, 1, n, 0) && n[0] > 0 ? c[0] : null;
    }

    private void shader(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        check(ok[0] == GLES20.GL_TRUE, "shader: " + GLES20.glGetShaderInfoLog(s));
        GLES20.glAttachShader(program, s);
    }

    private static void check(boolean ok, String what) { if (!ok) throw new RuntimeException("Fallo en " + what); }

    private void release() {
        if (input != null) input.release();
        if (texture != null) texture.release();
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (small != null && small != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, small);
            if (window != null && window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, window);
            if (context != null && context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
            EGL14.eglReleaseThread();
            EGL14.eglTerminate(display);
        }
    }
}
