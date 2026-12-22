package net.sourceforge.opencamera;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

import androidx.annotation.Nullable;

/** JXL fork: foreground service that keeps the app process (and the CPU) alive while the
 *  ImageSaver still has photos to process and save.
 *
 *  Why: Open Camera saves photos on a plain background thread (ImageSaver) inside the app
 *  process. Encoding a 50 MP photo to JPEG XL/AVIF can take several seconds, and the photos
 *  waiting in the queue only exist in RAM. Without a foreground service:
 *  <ul>
 *  <li>Android may kill the process once the app is in the background (screen locked, user
 *      switched apps), losing all queued photos;</li>
 *  <li>swiping the app away in "Recent apps" usually kills the process straight away;</li>
 *  <li>the CPU may go to sleep with the screen off, stalling the encoder.</li>
 *  </ul>
 *  While this service runs in the foreground, the process counts as "in use" and is kept alive
 *  (also after the task is swiped away), and a partial wake lock keeps the CPU running.
 *  The service does no work itself: the ImageSaver thread keeps doing the saving; this service
 *  only exists to protect it, and shows "Saving n photos…" as its notification.
 *
 *  Lifecycle (driven by MainActivity.imageQueueChanged(), which runs on the UI thread whenever
 *  the ImageSaver queue grows or shrinks):
 *  <ul>
 *  <li>queue becomes non-empty -> update(context, n) starts the service with startForegroundService().
 *      This always happens while the activity is visible (a photo was just taken), which is
 *      required, as Android 12+ forbids starting foreground services from the background;</li>
 *  <li>queue size changes -> update(context, n) sends the new count, the notification text is updated;</li>
 *  <li>queue empty -> update(context, 0) sends a stop request; onStartCommand() then stops the
 *      service (calling startForeground() first if it hadn't yet, see update()), releasing the wake lock.</li>
 *  </ul>
 *
 *  Foreground service type (required since Android 14):
 *  <ul>
 *  <li>Android 15+: FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING, made for exactly this (transcoding
 *      or processing media). The system allows it 6 hours per 24 hours, see onTimeout();</li>
 *  <li>Android 10-14: FOREGROUND_SERVICE_TYPE_DATA_SYNC (mediaProcessing doesn't exist there).</li>
 *  </ul>
 *
 *  Notification: on Android 13+ the POST_NOTIFICATIONS permission is needed for the notification
 *  to be shown in the shade. Without it the service still runs (and still protects the photos),
 *  only the notification is hidden; it is then listed in the system's "Active apps" instead.
 *  On Android 12+ the system also delays showing foreground service notifications by up to
 *  10 s, so quick saves (normal JPEGs) don't make a notification flash up for every photo.
 */
public class ImageSavingService extends Service {
    private static final String TAG = "ImageSavingService";

    /** Notification channel for the "saving photos" notification (low importance: no sound/pop-up). */
    private static final String CHANNEL_ID = "image_saving";
    /** Notification id; any constant unique within the app. */
    private static final int NOTIFICATION_ID = 4711;
    /** Intent extra carrying the number of photos still to be saved. */
    private static final String EXTRA_N_IMAGES = "n_images";
    /** Intent extra asking the running service to stop itself, see update(). */
    private static final String EXTRA_STOP = "stop";
    /** Intent extra carrying the value of start_generation when the intent was sent. */
    private static final String EXTRA_GENERATION = "generation";
    /** Safety limit for the wake lock, in case the service is somehow never stopped. Re-armed on every
     *  queue update, so it only fires if nothing happened for this long. */
    private static final long WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L;

    /** Whether we asked to start the service and haven't stopped it since. Only accessed from the
     *  UI thread (update() is only called from MainActivity.imageQueueChanged()). */
    private static boolean started;

    /** Counts the calls to startForegroundService(), so that a service instance being destroyed can tell
     *  whether it has already been replaced by a newer start, see onDestroy(). UI thread only. */
    private static int start_generation;

    /** The count last sent to the service. The ImageSaver reports every queue slot, and a photo can take
     *  several, so most updates don't change the number of photos. UI thread only. */
    private static int last_sent_count;

    /** Number of photos still to save, per ImageSaver (keyed by identity). Usually there is only one,
     *  but when leaving with Back while photos are still being saved, the old activity's ImageSaver
     *  keeps working after onDestroy(); if the app is opened again, a new activity with a new
     *  ImageSaver exists at the same time. The service must run until all of them are done, and
     *  must not be stopped by the new (empty) one. Only accessed from the UI thread.
     */
    private static final java.util.Map<Object, Integer> counts = new java.util.IdentityHashMap<>();

    /** Whether the service is (being) started, i.e. saving is currently protected. UI thread only. */
    static boolean isActive() {
        return started;
    }

    /** Updates the number of photos still to save for one ImageSaver (owner), and starts, updates or
     *  stops the service for the total over all ImageSavers. Must be called on the UI thread.
     *  @param owner The ImageSaver the count belongs to.
     *  @param n_images Number of photos it still has to save; 0 when it is done.
     */
    static void update(Context context, Object owner, int n_images) {
        if( n_images > 0 ) {
            counts.put(owner, n_images);
        }
        else {
            counts.remove(owner);
        }
        int total = 0;
        for(int n : counts.values()) {
            total += n;
        }
        // use the application context: the calling activity may already be destroyed
        update(context.getApplicationContext(), total);
    }

    private PowerManager.WakeLock wakeLock;
    /** Whether startForeground() succeeded in this service instance. */
    private boolean in_foreground;
    /** The newest start_generation this service instance has handled. */
    private int handled_generation;

    /** Starts, updates or stops the service for the given number of photos still to save.
     *  Must be called on the UI thread.
     *  @param n_images Number of photos still queued or being processed; 0 stops the service.
     */
    private static void update(Context context, int n_images) {
        if( MyDebug.LOG )
            Log.d(TAG, "update: " + n_images + " started: " + started);
        if( n_images <= 0 ) {
            if( started ) {
                started = false;
                // Don't call stopService() here: if the queue empties very quickly (e.g. a fast JPEG
                // save), the service may not have reached onStartCommand() yet. Stopping a service
                // started with startForegroundService() before it called startForeground() crashes
                // the app on some Android versions ("did not then call startForeground()").
                // Instead the stop request goes through onStartCommand() like every update, which
                // always calls startForeground() first if needed and then stops the service.
                Intent intent = new Intent(context, ImageSavingService.class);
                intent.putExtra(EXTRA_STOP, true);
                intent.putExtra(EXTRA_GENERATION, start_generation);
                try {
                    context.startService(intent);
                }
                catch(IllegalStateException | SecurityException e) {
                    // shouldn't happen while the service runs in the foreground; fall back to stopService()
                    MyDebug.logStackTrace(TAG, "failed to send stop request, stopping directly", e);
                    context.stopService(new Intent(context, ImageSavingService.class));
                }
            }
            return;
        }
        if( started && n_images == last_sent_count ) {
            return; // the notification already shows this number
        }
        Intent intent = new Intent(context, ImageSavingService.class);
        intent.putExtra(EXTRA_N_IMAGES, n_images);
        intent.putExtra(EXTRA_GENERATION, started ? start_generation : start_generation + 1);
        try {
            if( !started ) {
                // first photo in the queue: start as a foreground service (allowed, as the activity is visible)
                androidx.core.content.ContextCompat.startForegroundService(context, intent);
                started = true;
                start_generation++;
            }
            else {
                // already running in the foreground: just deliver the new count to onStartCommand()
                context.startService(intent);
            }
            last_sent_count = n_images;
        }
        catch(IllegalStateException | SecurityException e) {
            // e.g. ForegroundServiceStartNotAllowedException (subclass of IllegalStateException) if
            // the app is unexpectedly not in the foreground; saving still continues on the
            // ImageSaver thread, just without the protection of the service
            MyDebug.logStackTrace(TAG, "failed to start/update image saving service", e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if( MyDebug.LOG )
            Log.d(TAG, "onCreate");
        createNotificationChannel();
        PowerManager powerManager = (PowerManager)getSystemService(Context.POWER_SERVICE);
        if( powerManager != null ) {
            // partial wake lock: screen may turn off, but the CPU keeps running for the encoders
            wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenCameraJXL:ImageSaving");
            wakeLock.setReferenceCounted(false); // re-acquiring just re-arms the timeout
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        boolean stop = intent != null && intent.getBooleanExtra(EXTRA_STOP, false);
        int n_images = intent != null ? intent.getIntExtra(EXTRA_N_IMAGES, 1) : 1;
        if( intent != null ) {
            handled_generation = Math.max(handled_generation, intent.getIntExtra(EXTRA_GENERATION, 0));
        }
        if( MyDebug.LOG )
            Log.d(TAG, "onStartCommand: " + n_images + " stop: " + stop + " startId: " + startId);

        if( stop ) {
            if( !in_foreground ) {
                // started with startForegroundService() but stopped before the first command was
                // handled: the startForeground() contract must still be fulfilled before stopping
                tryStartForeground(1);
            }
            // only stops if no newer start request (e.g. a new photo) has arrived in the meantime;
            // otherwise that newer request keeps the service running
            if( stopSelfResult(startId) ) {
                if( MyDebug.LOG )
                    Log.d(TAG, "stopping");
            }
            return START_NOT_STICKY;
        }

        // startForeground() must be called within a few seconds of startForegroundService(); calling
        // it again on every update is allowed and simply replaces the notification
        if( !tryStartForeground(n_images) ) {
            // e.g. the media processing time limit is used up; give up the protection, saving continues anyway
            stopSelf();
            return START_NOT_STICKY;
        }

        if( wakeLock != null ) {
            wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
        }
        // not sticky: if the process dies, the queued photos are gone anyway, so there is nothing to resume
        return START_NOT_STICKY;
    }

    /** Called on Android 15+ when the 6 h/day limit for media processing services is reached. We must
     *  stop within a few seconds, otherwise the system crashes the app. Saving itself continues on
     *  the ImageSaver thread, just without background protection.
     */
    @Override
    public void onTimeout(int startId, int fgsType) {
        Log.w(TAG, "onTimeout: foreground service time limit reached");
        stopSelf();
    }

    /** Calls startForeground() with the notification for n_images, using the right foreground
     *  service type for the Android version. Calling it again just replaces the notification.
     *  @return Whether it succeeded.
     */
    private boolean tryStartForeground(int n_images) {
        Notification notification = buildNotification(n_images);
        try {
            if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM ) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING);
            }
            else if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            }
            else {
                startForeground(NOTIFICATION_ID, notification);
            }
            in_foreground = true;
            return true;
        }
        catch(IllegalStateException | SecurityException e) {
            MyDebug.logStackTrace(TAG, "startForeground failed", e);
            return false;
        }
    }

    @Override
    public void onDestroy() {
        if( MyDebug.LOG )
            Log.d(TAG, "onDestroy");
        if( wakeLock != null && wakeLock.isHeld() ) {
            wakeLock.release();
        }
        // Only if this instance wasn't replaced: a photo taken between stopSelfResult() and here has already
        // started the service again (a new instance follows). Resetting started then would make
        // update(0) think there is nothing to stop, leaving the notification and wake lock behind.
        if( handled_generation == start_generation ) {
            started = false;
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null; // started service only
    }

    private void createNotificationChannel() {
        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, getString(R.string.image_saving_channel_name), NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(getString(R.string.image_saving_channel_description));
            channel.setShowBadge(false);
            NotificationManager notificationManager = getSystemService(NotificationManager.class);
            if( notificationManager != null ) {
                notificationManager.createNotificationChannel(channel); // no-op if it already exists
            }
        }
    }

    /** Builds the ongoing "Saving n photos…" notification; tapping it opens the camera again. */
    private Notification buildNotification(int n_images) {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pendingIntent = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String text = getResources().getQuantityString(R.plurals.image_saving_notification_text, n_images, n_images);
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ?
                new Notification.Builder(this, CHANNEL_ID) :
                new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_stat_notify_take_photo)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true) // updates of the count must not alert again
                .setShowWhen(false);
        return builder.build();
    }
}
