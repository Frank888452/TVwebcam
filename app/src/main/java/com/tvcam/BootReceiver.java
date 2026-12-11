package com.tvcam;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

// Se dispara con el arranque del equipo y con otras señales (hora sincronizada, red, desbloqueo)
// para que la transmision arranque sola aunque alguna de ellas no llegue en ese TV Box.
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent in) {
        KeepAliveJob.schedule(ctx);
        if (!Prefs.enabled(ctx)) return;
        Intent s = new Intent(ctx, StreamService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(s);
            else ctx.startService(s);
        } catch (Throwable t) { }
    }
}
