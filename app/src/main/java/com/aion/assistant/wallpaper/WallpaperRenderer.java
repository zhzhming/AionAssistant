package com.aion.assistant.wallpaper;

import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.Handler;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** Main-thread-only owner of the wallpaper producer. Never mixes Canvas with media. */
final class WallpaperRenderer implements AutoCloseable {
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface window = EGL14.EGL_NO_SURFACE;
    private int imageProgram, videoProgram, imageTexture, videoTexture;
    private SurfaceTexture videoInput;
    private Surface videoSurface;
    private Bitmap uploaded;
    private boolean videoFrame;
    private int width, height, videoWidth = 1, videoHeight = 1;
    private final Thread owner = Thread.currentThread();
    private final FloatBuffer positions = floats(8), coordinates = floats(8);
    private final float[] transform = new float[16];
    private static final String VERTEX = "attribute vec2 p; attribute vec2 uv; varying vec2 t; uniform mat4 m; void main(){ gl_Position=vec4(p,0.,1.); t=(m*vec4(uv,0.,1.)).xy; }";
    private static final String FRAGMENT = "precision mediump float; varying vec2 t; uniform sampler2D s; void main(){gl_FragColor=texture2D(s,t);}";
    private static final String EXTERNAL = "#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 t; uniform samplerExternalOES s; void main(){gl_FragColor=texture2D(s,t);}";

    WallpaperRenderer(Surface output, int width, int height) {
        try {
            acquireDisplay();
            int[] attributes = {EGL14.EGL_RED_SIZE,8,EGL14.EGL_GREEN_SIZE,8,EGL14.EGL_BLUE_SIZE,8,EGL14.EGL_ALPHA_SIZE,8,
                EGL14.EGL_SURFACE_TYPE,EGL14.EGL_WINDOW_BIT,EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT,EGL14.EGL_NONE};
            EGLConfig[] configs = new EGLConfig[1]; int[] count = new int[1];
            if (!EGL14.eglChooseConfig(display,attributes,0,configs,0,1,count,0) || count[0] == 0) throw error("config");
            context = EGL14.eglCreateContext(display,configs[0],EGL14.EGL_NO_CONTEXT,new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE},0);
            if (context == EGL14.EGL_NO_CONTEXT) throw error("context");
            window = EGL14.eglCreateWindowSurface(display,configs[0],output,new int[]{EGL14.EGL_NONE},0);
            if (window == EGL14.EGL_NO_SURFACE) throw error("window");
            current();
            imageProgram = program(FRAGMENT); videoProgram = program(EXTERNAL);
            imageTexture = texture(GLES20.GL_TEXTURE_2D); videoTexture = texture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES);
            resize(width,height);
        } catch (RuntimeException failure) { close(); throw failure; }
    }
    private void thread() { if (Thread.currentThread() != owner) throw new IllegalStateException("renderer thread"); }
    private IllegalStateException error(String stage) { return new IllegalStateException(stage+" EGL=0x"+Integer.toHexString(EGL14.eglGetError())); }
    private void current() {
        thread();
        if (window == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(display,window,window,context)) throw error("makeCurrent");
    }
    void resize(int w,int h) { thread(); width=Math.max(1,w);height=Math.max(1,h); }
    private void begin() {
        current(); GLES20.glViewport(0,0,width,height);GLES20.glDisable(GLES20.GL_BLEND);
        GLES20.glClearColor(0,0,0,1);GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
    }
    void clear() { begin(); swap(); }
    void forgetImage() { thread(); uploaded=null; }
    void drawBitmap(Bitmap bitmap,float scale,float tx,float ty) {
        begin();
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D,imageTexture);
        if (uploaded != bitmap) { GLUtils.texImage2D(GLES20.GL_TEXTURE_2D,0,bitmap,0); uploaded=bitmap; }
        float left=2*tx/width-1, right=2*(tx+bitmap.getWidth()*scale)/width-1;
        float top=1-2*ty/height, bottom=1-2*(ty+bitmap.getHeight()*scale)/height;
        android.opengl.Matrix.setIdentityM(transform,0);
        draw(imageProgram,GLES20.GL_TEXTURE_2D,imageTexture,new float[]{left,bottom,right,bottom,left,top,right,top},new float[]{0,1,1,1,0,0,1,0});
        swap();
    }
    Surface openVideo(Handler handler,Runnable frame,Runnable failed) {
        current();closeVideo();
        videoInput=new SurfaceTexture(videoTexture);
        final SurfaceTexture input=videoInput;
        input.setOnFrameAvailableListener(source->{
            if (source != videoInput) return;
            try {
                current();source.updateTexImage();source.getTransformMatrix(transform);videoFrame=true;frame.run();
            } catch (RuntimeException failure) {
                android.util.Log.w("AionWallpaper", "video texture update failed", failure);failed.run();
            }
        },handler);
        videoSurface=new Surface(input);return videoSurface;
    }
    void videoSize(int w,int h) { thread();videoWidth=Math.max(1,w);videoHeight=Math.max(1,h); }
    void drawVideo() {
        if (!videoFrame) { clear(); return; }
        begin();
        float scale=Math.max((float)width/videoWidth,(float)height/videoHeight);
        float ux=width/(videoWidth*scale),uy=height/(videoHeight*scale),x=(1-ux)/2,y=(1-uy)/2;
        draw(videoProgram,GLES11Ext.GL_TEXTURE_EXTERNAL_OES,videoTexture,new float[]{-1,-1,1,-1,-1,1,1,1},new float[]{x,y,1-x,y,x,1-y,1-x,1-y});
        swap();
    }
    void closeVideo() {
        thread();videoFrame=false;
        if (videoInput != null) videoInput.setOnFrameAvailableListener(null);
        if (videoSurface != null) {videoSurface.release();videoSurface=null;}
        if (videoInput != null) {videoInput.release();videoInput=null;}
    }
    private void draw(int shader,int target,int texture,float[] xy,float[] uv) {
        positions.clear();positions.put(xy).position(0);coordinates.clear();coordinates.put(uv).position(0);
        GLES20.glUseProgram(shader);
        int p=GLES20.glGetAttribLocation(shader,"p"),t=GLES20.glGetAttribLocation(shader,"uv");
        GLES20.glEnableVertexAttribArray(p);GLES20.glEnableVertexAttribArray(t);
        GLES20.glVertexAttribPointer(p,2,GLES20.GL_FLOAT,false,0,positions);GLES20.glVertexAttribPointer(t,2,GLES20.GL_FLOAT,false,0,coordinates);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(shader,"m"),1,false,transform,0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);GLES20.glBindTexture(target,texture);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(shader,"s"),0);GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4);
        GLES20.glDisableVertexAttribArray(p);GLES20.glDisableVertexAttribArray(t);
    }
    private void swap() {
        int error=GLES20.glGetError();if(error!=GLES20.GL_NO_ERROR)throw new IllegalStateException("GL=0x"+Integer.toHexString(error));
        if(!EGL14.eglSwapBuffers(display,window))throw error("swap");
    }
    private static FloatBuffer floats(int size) {return ByteBuffer.allocateDirect(size*4).order(ByteOrder.nativeOrder()).asFloatBuffer();}
    private static int texture(int target) {
        int[] ids=new int[1];GLES20.glGenTextures(1,ids,0);GLES20.glBindTexture(target,ids[0]);
        GLES20.glTexParameteri(target,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR);GLES20.glTexParameteri(target,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE);GLES20.glTexParameteri(target,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE);return ids[0];
    }
    private static int shader(int type,String code) {
        int shader=GLES20.glCreateShader(type);GLES20.glShaderSource(shader,code);GLES20.glCompileShader(shader);int[] status=new int[1];GLES20.glGetShaderiv(shader,GLES20.GL_COMPILE_STATUS,status,0);
        if(status[0]==0){String log=GLES20.glGetShaderInfoLog(shader);GLES20.glDeleteShader(shader);throw new IllegalStateException(log);}return shader;
    }
    private static int program(String fragment) {
        int v=shader(GLES20.GL_VERTEX_SHADER,VERTEX),f=0,p=0;
        try {
            f=shader(GLES20.GL_FRAGMENT_SHADER,fragment);p=GLES20.glCreateProgram();GLES20.glAttachShader(p,v);GLES20.glAttachShader(p,f);GLES20.glLinkProgram(p);
            int[] status=new int[1];GLES20.glGetProgramiv(p,GLES20.GL_LINK_STATUS,status,0);
            if(status[0]==0)throw new IllegalStateException(GLES20.glGetProgramInfoLog(p));return p;
        } catch(RuntimeException failure){if(p!=0)GLES20.glDeleteProgram(p);throw failure;}
        finally{GLES20.glDeleteShader(v);if(f!=0)GLES20.glDeleteShader(f);}
    }
    @Override public void close() {
        thread();closeVideo();uploaded=null;
        if(display!=EGL14.EGL_NO_DISPLAY) {
            if(context!=EGL14.EGL_NO_CONTEXT && window!=EGL14.EGL_NO_SURFACE && EGL14.eglMakeCurrent(display,window,window,context)) {
                GLES20.glDeleteTextures(2,new int[]{imageTexture,videoTexture},0);
                if(imageProgram!=0)GLES20.glDeleteProgram(imageProgram);if(videoProgram!=0)GLES20.glDeleteProgram(videoProgram);
            }
            EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT);
            if(window!=EGL14.EGL_NO_SURFACE)EGL14.eglDestroySurface(display,window);
            if(context!=EGL14.EGL_NO_CONTEXT)EGL14.eglDestroyContext(display,context);
            releaseDisplay();
        }
        display=EGL14.EGL_NO_DISPLAY;window=EGL14.EGL_NO_SURFACE;context=EGL14.EGL_NO_CONTEXT;
    }
    // Preview and live wallpaper engines can coexist in this process.
    private static EGLDisplay sharedDisplay=EGL14.EGL_NO_DISPLAY;
    private static int clients;
    private boolean displayAcquired;
    private void acquireDisplay() {
        synchronized(WallpaperRenderer.class) {
            if(clients==0) {
                sharedDisplay=EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
                if(sharedDisplay==EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(sharedDisplay,new int[2],0,new int[2],0))throw error("initialize");
            }
            display=sharedDisplay;clients++;displayAcquired=true;
        }
    }
    private void releaseDisplay() {
        synchronized(WallpaperRenderer.class) {
            if(displayAcquired && --clients==0){EGL14.eglTerminate(sharedDisplay);EGL14.eglReleaseThread();sharedDisplay=EGL14.EGL_NO_DISPLAY;}
            displayAcquired=false;
        }
    }
}
