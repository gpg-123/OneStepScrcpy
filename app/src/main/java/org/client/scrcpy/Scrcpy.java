package org.client.scrcpy;

import android.app.Service;
import android.content.Intent;
import android.os.Binder;
import android.os.IBinder;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.IOException;

/**
 * 兼容层：保留原来的 Service / Binder 接口，MainActivity 和 ScrcpyHost 不需要改动。
 * 真正的连接、解码、触控逻辑都在 {@link Session} 里，这个类只做转发。
 */
public class Scrcpy extends Service {

    public static final String LOCAL_IP = "127.0.0.1";
    // 本地画面转发占用的端口
    public static final int LOCAL_FORWART_PORT = 7008;

    public static final int DEFAULT_ADB_PORT = 5555;

    private final Session session = new Session("main");
    private final IBinder mBinder = new MyServiceBinder();

    @Override
    public IBinder onBind(Intent intent) {
        return mBinder;
    }

    public Session getSession() {
        return session;
    }

    public void setServiceCallbacks(ServiceCallbacks callbacks) {
        session.setCallbacks(callbacks);
    }

    public void setParms(Surface newSurface, int newWidth, int newHeight) {
        session.setParms(newSurface, newWidth, newHeight);
    }

    public void start(Surface surface, String serverAdr, int screenHeight, int screenWidth, int delay, boolean enableAudio) {
        session.start(surface, serverAdr, screenHeight, screenWidth, delay, enableAudio);
    }

    public void start(Surface surface, String serverAdr, int screenHeight, int screenWidth, int delay, boolean enableAudio, String videoCodec) {
        session.start(surface, serverAdr, screenHeight, screenWidth, delay, enableAudio, videoCodec);
    }

    public void pause() {
        session.pause();
    }

    public void resume() {
        session.resume();
    }

    public void StopService() {
        session.stop();
        stopSelf();
    }

    public boolean touchevent(MotionEvent touchEvent, boolean landscape, int displayW, int displayH) {
        return session.touchevent(touchEvent, landscape, displayW, displayH);
    }

    public int[] get_remote_device_resolution() {
        return session.get_remote_device_resolution();
    }

    public int[] getOrientedRemoteSize(boolean landscape) {
        return session.getOrientedRemoteSize(landscape);
    }

    public void applyRemoteRotation() {
        session.applyRemoteRotation();
    }

    public boolean check_socket_connection() {
        return session.check_socket_connection();
    }

    public void sendKeyevent(int keycode) {
        session.sendKeyevent(keycode);
    }

    public boolean requestNewKeyFrame() throws IOException {
        return session.requestNewKeyFrame();
    }

    /** 与 Session.Callbacks 完全相同，仅为了让 MainActivity/ScrcpyHost 的 implements 保持不变。 */
    public interface ServiceCallbacks extends Session.Callbacks {
    }

    public class MyServiceBinder extends Binder {
        public Scrcpy getService() {
            return Scrcpy.this;
        }
    }
}
