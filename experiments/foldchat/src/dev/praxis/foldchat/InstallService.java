package dev.praxis.foldchat;

import android.app.*;
import android.content.*;
import android.os.*;
import java.io.*;
import java.util.Locale;

public final class InstallService extends Service {
    private static final String CHANNEL="model_install";
    private ChatSession session;
    private NotificationManager manager;
    private boolean started;
    private static final int ID=13;
    @Override public void onCreate() {
        super.onCreate(); session=ChatSession.get(this);
        manager=getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,"Model download",NotificationManager.IMPORTANCE_LOW));
    }
    private Notification notification(String title,long bytes) {
        PendingIntent open=PendingIntent.getActivity(this,0,new Intent(this,ChatActivity.class),
            PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title).setContentText(String.format(Locale.US,"%.1f / 23.4 GB",bytes/1e9))
            .setProgress(100,(int)(100*bytes/ModelFiles.TOTAL),false).setOnlyAlertOnce(true)
            .setContentIntent(open).setOngoing(true).build();
    }
    @Override public int onStartCommand(Intent intent,int flags,int startId) {
        startForeground(ID,notification("Installing Qwen4",session.bytes));
        if (started) return START_NOT_STICKY;
        if (session.state != ChatSession.State.INSTALLING) { stopSelf(); return START_NOT_STICKY; }
        started=true;
        new Thread(() -> {
            PowerManager.WakeLock wake=getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"FoldChat:install");
            long[] last={0,0};
            String result;
            boolean verified=false;
            try {
                wake.acquire(6*60*60*1000L);
                session.files.install((stage,bytes) -> {
                    if(session.cancelInstall) throw new InterruptedIOException("Download paused. Tap Resume to continue.");
                    long now=SystemClock.elapsedRealtime();
                    if (now-last[0]>=180) {
                        session.status=stage; session.bytes=bytes; last[0]=now;
                    }
                    if (now-last[1]>=2000) { manager.notify(ID,notification(stage,bytes)); last[1]=now; }
                });
                result="Verified • Ready to load";
                verified=true;
            } catch(Exception e) { result=ChatSession.describe(e); }
            finally { if(wake.isHeld()) wake.release(); }
            final String message=result;
            final boolean complete=verified;
            new Handler(Looper.getMainLooper()).post(() -> {
                started=false; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf();
                session.finishInstall(complete,message);
            });
        },"model-installer").start();
        return START_NOT_STICKY;
    }
    @Override public void onDestroy() { if (started) session.cancelInstall=true; super.onDestroy(); }
    @Override public void onTimeout(int startId, int type) { session.cancelInstall=true; stopSelf(startId); }
    @Override public IBinder onBind(Intent intent) { return null; }
}
