package io.github.god2xex;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

/** Runs the extraction in the foreground so Android does not stop it. */
public final class ExtractService extends Service {
    static final String SOURCE = "source";
    static final String TARGET = "target";
    static final String CANCEL = "cancel";
    private static final String CHANNEL = "extract";
    private static final int ID = 1;

    // Read by the activity.
    static volatile boolean running;
    static volatile String status = "";
    static volatile int percent;

    private Thread worker;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && CANCEL.equals(intent.getAction())) {
            if (worker != null) worker.interrupt();
            else stopSelf();
            return START_NOT_STICKY;
        }
        if (intent == null || worker != null) {
            if (worker == null) stopSelf();
            return START_NOT_STICKY;
        }
        Uri source = Uri.parse(intent.getStringExtra(SOURCE));
        Uri target = Uri.parse(intent.getStringExtra(TARGET));

        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Распаковка", NotificationManager.IMPORTANCE_LOW));
        running = true;
        percent = 0;
        status = "Поиск пакетов…";
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(ID, notification());
        }

        PowerManager.WakeLock lock = getSystemService(PowerManager.class)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "god2xex:extract");
        lock.acquire(6 * 60 * 60 * 1000L);

        worker = new Thread(() -> {
            long[] shown = {0};
            try {
                int count = new AndroidJob(this).run(source, target, (path, done, total) -> {
                    long now = SystemClock.elapsedRealtime();
                    if (now - shown[0] < 500 && done < total) return;
                    shown[0] = now;
                    percent = total == 0 ? 100 : (int) (done * 100 / total);
                    status = path + "\n" + (done >> 20) + " из " + (total >> 20) + " МБ";
                    manager.notify(ID, notification());
                });
                percent = 100;
                status = "Готово. Распаковано пакетов: " + count;
            } catch (Throwable e) {
                if (Thread.currentThread().isInterrupted()) {
                    status = "Отменено";
                } else {
                    String message = e.getMessage();
                    status = "Ошибка: " + (message != null ? message : e.toString());
                }
            } finally {
                if (lock.isHeld()) lock.release();
                running = false;
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
        });
        worker.start();
        return START_NOT_STICKY;
    }

    /** Android 15 limits the run time of data sync services. */
    @Override
    public void onTimeout(int startId, int type) {
        if (worker != null) worker.interrupt();
        stopSelf();
    }

    private Notification notification() {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("GOD → XEX: " + percent + "%")
                .setContentText(status.replace('\n', ' '))
                .setProgress(100, percent, false)
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .build();
    }
}
