package org.telegram.messenger;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.util.concurrent.atomic.AtomicBoolean;

/** Process-wide execution support for unfinished, user-owned file tasks. */
public final class FileDownloadService extends Service {
    private static final int NOTIFICATION_ID = 19899;
    private static final AtomicBoolean updatePending = new AtomicBoolean();
    private static FileDownloadService instance;
    private static boolean starting;
    private static boolean startBlocked;
    private PowerManager.WakeLock wakeLock;
    private boolean stopping;
    private final Runnable renewWakeLock = () -> update();

    static void updateTasks() {
        if (!updatePending.compareAndSet(false, true)) return;
        ApplicationLoader.applicationHandler.post(() -> {
            updatePending.set(false);
            if (instance != null) {
                // stopSelf() is asynchronous; let onDestroy restart for new work.
                if (!instance.stopping) instance.update();
            } else if (FileDownloadTasks.activeTaskCount() == 0) {
                startBlocked = false;
            } else if (!starting && !startBlocked) {
                starting = true;
                try {
                    ContextCompat.startForegroundService(ApplicationLoader.applicationContext,
                            new Intent(ApplicationLoader.applicationContext, FileDownloadService.class));
                } catch (RuntimeException e) {
                    starting = false;
                    startBlocked = true;
                    FileLog.e(e);
                }
            }
        });
    }

    static void onAppForeground() {
        startBlocked = false;
        updateTasks();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        starting = false;
        stopping = false;
        instance = this;
        // Even if the last task was cancelled during startup, satisfy the foreground
        // deadline before stopping the service.
        try {
            NotificationsController.checkOtherNotificationsChannel();
            startForeground(NOTIFICATION_ID, notification(Math.max(1, FileDownloadTasks.activeTaskCount())).build());
            update();
        } catch (RuntimeException e) {
            startBlocked = true;
            FileLog.e(e);
            finish();
        }
        return START_NOT_STICKY;
    }

    private NotificationCompat.Builder notification(int count) {
        return new NotificationCompat.Builder(this, NotificationsController.OTHER_NOTIFICATIONS_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(LocaleController.getString(R.string.AppName))
                .setContentText(LocaleController.formatPluralString("Files", count))
                .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE);
    }

    private void update() {
        if (stopping) return;
        AndroidUtilities.cancelRunOnUIThread(renewWakeLock);
        int count = FileDownloadTasks.activeTaskCount();
        if (count == 0) {
            finish();
            return;
        }
        try {
            startForeground(NOTIFICATION_ID, notification(count).build());
            if (wakeLock == null) {
                PowerManager manager = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (manager != null) {
                    wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "telegram:file-downloads");
                    wakeLock.setReferenceCounted(false);
                }
            }
            // A bounded lease also releases the CPU if the renewal queue stops running.
            if (wakeLock != null) wakeLock.acquire(10 * 60 * 1000L);
            AndroidUtilities.runOnUIThread(renewWakeLock, 60 * 1000L);
        } catch (RuntimeException e) {
            startBlocked = true;
            FileLog.e(e);
            finish();
        }
    }

    private void finish() {
        if (stopping) return;
        stopping = true;
        AndroidUtilities.cancelRunOnUIThread(renewWakeLock);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        boolean wasStopping = stopping;
        stopping = true;
        if (instance == this) instance = null;
        starting = false;
        AndroidUtilities.cancelRunOnUIThread(renewWakeLock);
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
        // Work may have arrived after the last update called stopSelf().
        // Unexpected destruction must not start a background restart loop.
        if (wasStopping && !startBlocked) updateTasks();
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        startBlocked = true;
        FileDownloadTasks.pauseBackgroundTasks();
        finish();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
