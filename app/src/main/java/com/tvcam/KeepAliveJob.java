package com.tvcam;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

// Red de seguridad: el sistema guarda esta tarea y la vuelve a programar tras cada reinicio.
// Cada ~15 min revisa que la transmision este viva; si el aviso de arranque fallo, la levanta igual.
public class KeepAliveJob extends JobService {
    private static final int ID = 7001;

    public static void schedule(Context c) {
        try {
            JobScheduler js = (JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js == null) return;
            for (JobInfo j : js.getAllPendingJobs()) if (j.getId() == ID) return;
            JobInfo info = new JobInfo.Builder(ID, new ComponentName(c, KeepAliveJob.class))
                    .setPersisted(true)
                    .setPeriodic(15 * 60 * 1000L)
                    .build();
            js.schedule(info);
        } catch (Throwable t) { }
    }

    @Override
    public boolean onStartJob(JobParameters p) {
        if (Prefs.enabled(this)) {
            Intent s = new Intent(this, StreamService.class);
            try {
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(s); else startService(s);
            } catch (Throwable t) { }
        }
        return false;
    }

    @Override
    public boolean onStopJob(JobParameters p) { return false; }
}
