package com.thor.controls;

import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * AYN's built-in privileged command service ("PServerBinder"). It runs shell
 * commands with system rights. Only fixed commands built by this app (with
 * numeric arguments) are ever sent. Blocking: call off the main thread.
 */
final class ThorBridge {
    private static final String TAG = "ThorControls";
    private static IBinder service;

    private ThorBridge() { }

    /** Runs the command; false if the bridge is missing or reported "permission denied". */
    static boolean run(String command) {
        String out = output(command);
        return out != null && !out.toLowerCase(Locale.ROOT).contains("permission denied");
    }

    /** Runs the command and returns what it printed, or null if the bridge is unavailable. */
    static synchronized String output(String command) {
        try {
            if (service == null || !service.isBinderAlive()) {
                Method get = Class.forName("android.os.ServiceManager")
                        .getDeclaredMethod("getService", String.class);
                service = (IBinder) get.invoke(null, "PServerBinder");
            }
            if (service == null) return null;
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeStringArray(new String[] {command, "1"});
                if (!service.transact(0, data, reply, 0)) return null;
                byte[] out = reply.createByteArray();
                return out == null ? "" : new String(out, StandardCharsets.UTF_8);
            } finally {
                reply.recycle();
                data.recycle();
            }
        } catch (Exception | LinkageError e) {
            Log.w(TAG, "AYN bridge unavailable: " + command, e);
            return null;
        }
    }
}
