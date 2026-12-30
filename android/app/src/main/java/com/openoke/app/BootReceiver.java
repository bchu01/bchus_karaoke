package com.openoke.app;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;

/**
 * Opens OpenOke when the box turns on (if "Open on startup" is enabled in Setup).
 * Waits ~12 s so it lands on top of Popsical's home screen, which starts at boot too.
 */
public class BootReceiver extends BroadcastReceiver {
    static final String PREFS = "openoke", KEY = "autostart";

    @Override public void onReceive(Context ctx, Intent intent) {
        if (!ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY, true)) return;
        Log.i("OpenOkeBoot", "boot completed, opening OpenOke shortly");
        Intent open = new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 12000, pi);
    }
}
