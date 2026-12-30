package com.openoke.app;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;
import org.json.JSONObject;

/**
 * Talks to the Popsical Remix II's built-in Loostone mic service (com.lscm.micdongle),
 * the same service Popsical's own app uses. The box mixes the wireless mics in a kernel
 * karaoke mixer; this service sets that mixer's mic volume, echo and reverb.
 *
 * Interface "android.hardware.IPopsicalService" (raw Binder calls, codes from the AIDL stub).
 * Ranges match Popsical's own settings: mic 50..90, echo 0..100, reverb 0..60.
 */
public class Mixer {
    private static final String TAG = "OpenOkeMixer";
    private static final String DESCRIPTOR = "android.hardware.IPopsicalService";
    private static final int SET_REVERB = 5, GET_REVERB = 6, ENABLE_REVERB = 7, IS_REVERB = 8;
    private static final int SET_ECHO = 9, GET_ECHO = 10, ENABLE_ECHO = 11, IS_ECHO = 12;
    private static final int SET_MIC = 29, GET_MIC = 30;

    private volatile IBinder binder;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) { binder = b; Log.i(TAG, "mixer connected"); }
        @Override public void onServiceDisconnected(ComponentName n) { binder = null; }
    };

    public void bind(Context ctx) {
        try {
            Intent i = new Intent("com.loostone.service.TUNING_OPT").setPackage("com.lscm.micdongle");
            boolean ok = ctx.bindService(i, conn, Context.BIND_AUTO_CREATE);
            Log.i(TAG, "bind mixer service: " + ok);
        } catch (Exception e) { Log.w(TAG, "no mixer service on this device", e); }
    }

    public void unbind(Context ctx) { try { ctx.unbindService(conn); } catch (Exception ignored) {} }

    public boolean available() { return binder != null; }

    private synchronized int call(int code, int... args) {
        IBinder b = binder;
        if (b == null) return -1;
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            for (int a : args) data.writeInt(a);
            b.transact(code, data, reply, 0);
            reply.readException();
            return reply.readInt();
        } catch (Exception e) {
            Log.w(TAG, "mixer call " + code + " failed", e);
            return -1;
        } finally { data.recycle(); reply.recycle(); }
    }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    /** level 0..10 (Popsical's scale) -> service 50..90 */
    public void setMicVolume(int level) { call(SET_MIC, 50 + 4 * clamp(level, 0, 10)); }
    public void setEcho(int level) { call(SET_ECHO, clamp(level, 0, 100), 0); }
    public void enableEcho(boolean on) { call(ENABLE_ECHO, on ? 1 : 0); }
    public void setReverb(int level) { call(SET_REVERB, clamp(level, 0, 60), 0); }
    public void enableReverb(boolean on) { call(ENABLE_REVERB, on ? 1 : 0); }

    /** Current mixer settings as JSON for the UI, or {"available":false}. */
    public String state() {
        JSONObject o = new JSONObject();
        try {
            o.put("available", available());
            if (available()) {
                int mic = call(GET_MIC);
                o.put("mic", mic < 0 ? 5 : clamp(Math.round((mic - 50) / 4f), 0, 10));
                o.put("echo", Math.max(0, call(GET_ECHO)));
                o.put("echoOn", call(IS_ECHO) == 1);
                o.put("reverb", Math.max(0, call(GET_REVERB)));
                o.put("reverbOn", call(IS_REVERB) == 1);
            }
        } catch (Exception ignored) {}
        return o.toString();
    }

    /** Apply a change described by name/value (used by both the TV UI and the phone remote). */
    public void apply(String name, int value) {
        switch (name) {
            case "mic": setMicVolume(value); break;
            case "echo": setEcho(value); break;
            case "echoOn": enableEcho(value != 0); break;
            case "reverb": setReverb(value); break;
            case "reverbOn": enableReverb(value != 0); break;
            default: Log.w(TAG, "unknown mixer setting " + name);
        }
    }
}
