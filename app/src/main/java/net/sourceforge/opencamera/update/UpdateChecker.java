package net.sourceforge.opencamera.update;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.preference.PreferenceManager;
import android.util.Log;
import android.widget.Toast;

import net.sourceforge.opencamera.R;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** JXL fork (isarrider/OpenCamera-JPEG-XL): checks whether a newer release of this app has been
 *  published on GitHub. Ported from the isarrider/gpstest fork (ForkUpdateChecker.kt).
 *
 *  <ul>
 *  <li>On app start (MainActivity.onResume()), at most every 6 hours (checkOnStart()), the check
 *      runs silently. A newer release is remembered (also across app restarts, see
 *      availableRelease()) and shown as a green dot on the Settings button and on "Check for
 *      updates" at the top of Settings, which then names the version.</li>
 *  <li>Tapping "Check for updates" (openFromSettings()) shows the remembered release in a dialog
 *      right away, or else checks now and shows the dialog or a short "newest version" message.</li>
 *  </ul>
 *  The dialog: "Download" opens the APK's link in the browser, which downloads it; tapping the
 *  finished download installs it over this app (releases are all signed with the same release
 *  key, so Android accepts it as an update). "Later" keeps the dot. "Skip this version" removes it
 *  until a newer release is published. The dot also goes once the release is installed.
 *
 *  This is the only place the app uses the network (INTERNET permission, added by the fork). It
 *  sends one GET request to GitHub's public REST API (no sign-in, no data about the user or
 *  photos), and nothing is downloaded or installed without a tap. Failures (no network, GitHub
 *  not reachable or rate limited) are silent on app start and shown as a short message when
 *  checking from Settings. What a release is, and the rules for offering one, are in
 *  UpdateReleases.
 */
public class UpdateChecker {
    private static final String TAG = "UpdateChecker";

    private static final int TIMEOUT_MILLIS = 10000;

    // Internal state, not settings (so not in PreferenceKeys / the settings screens)
    private static final String KEY_LAST_CHECK = "update_check_last_time";
    private static final String KEY_SKIPPED = "update_check_skipped_version";
    // The remembered newer release (see availableRelease())
    private static final String KEY_AVAILABLE_VERSION = "update_available_version";
    private static final String KEY_AVAILABLE_DATE = "update_available_date";
    private static final String KEY_AVAILABLE_APK = "update_available_apk";
    private static final String KEY_AVAILABLE_PAGE = "update_available_page";
    private static final String KEY_AVAILABLE_NOTES = "update_available_notes";
    private static final String KEY_AVAILABLE_MORE = "update_available_more";

    /** One background thread for the (rare) requests. */
    private static final ExecutorService executor = Executors.newSingleThreadExecutor();
    private static final Handler main_handler = new Handler(Looper.getMainLooper());

    /** Called on the UI thread when the remembered release changed, so the dot can be updated. */
    public interface Listener {
        void onUpdateStateChanged();
    }

    private UpdateChecker() {
    }

    /** This app's version, e.g. "1.57-jxl.1" (versionName in AndroidManifest.xml). */
    public static String installedVersion(Context context) {
        try {
            String version = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
            return version != null ? version : "";
        }
        catch(PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    private static SharedPreferences prefs(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context);
    }

    /** The newer release found by an earlier check, or null. Null again once it is installed (this
     *  app's version has reached it) or skipped. Decides whether the green dot shows.
     */
    public static UpdateReleases.Release availableRelease(Context context) {
        SharedPreferences prefs = prefs(context);
        String version = prefs.getString(KEY_AVAILABLE_VERSION, "");
        String skipped = prefs.getString(KEY_SKIPPED, "");
        if( !UpdateReleases.shouldOffer(version, installedVersion(context), skipped, false) ) {
            return null;
        }
        List<String> notes = new ArrayList<>();
        for(String note : prefs.getString(KEY_AVAILABLE_NOTES, "").split("\n")) {
            if( !note.isEmpty() ) {
                notes.add(note);
            }
        }
        return new UpdateReleases.Release(version,
                prefs.getString(KEY_AVAILABLE_DATE, ""),
                prefs.getString(KEY_AVAILABLE_APK, ""),
                prefs.getString(KEY_AVAILABLE_PAGE, UpdateReleases.RELEASES_PAGE),
                notes,
                prefs.getBoolean(KEY_AVAILABLE_MORE, false));
    }

    private static void remember(Context context, UpdateReleases.Release release) {
        SharedPreferences.Editor editor = prefs(context).edit();
        editor.putString(KEY_AVAILABLE_VERSION, release.version);
        editor.putString(KEY_AVAILABLE_DATE, release.publishedAt);
        editor.putString(KEY_AVAILABLE_APK, release.apkUrl);
        editor.putString(KEY_AVAILABLE_PAGE, release.pageUrl);
        editor.putString(KEY_AVAILABLE_NOTES, String.join("\n", release.notes));
        editor.putBoolean(KEY_AVAILABLE_MORE, release.moreNotes);
        editor.apply();
    }

    /** The silent check on app start, at most every UpdateReleases.AUTO_CHECK_INTERVAL_MILLIS.
     *  Calls listener when it's done, so the dot can be updated.
     */
    public static void checkOnStart(Activity activity, Listener listener) {
        long last_check = prefs(activity).getLong(KEY_LAST_CHECK, 0);
        if( !UpdateReleases.autoCheckDue(System.currentTimeMillis(), last_check) ) {
            return;
        }
        check(activity, false, listener);
    }

    /** "Check for updates" in Settings: the dialog for a newer release that is already known (the
     *  dot), or else a check right away, with the dialog or a short message as result.
     */
    public static void openFromSettings(Activity activity, Listener listener) {
        UpdateReleases.Release known = availableRelease(activity);
        if( known != null ) {
            showDialog(activity, known, listener);
            return;
        }
        Toast.makeText(activity, R.string.update_checking, Toast.LENGTH_SHORT).show();
        check(activity, true, listener);
    }

    private static void check(final Activity activity, final boolean manual, final Listener listener) {
        // Remember the attempt right away, so a failing network doesn't cause a request on every app start
        prefs(activity).edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply();
        final Context app_context = activity.getApplicationContext();
        executor.execute(new Runnable() {
            @Override
            public void run() {
                UpdateReleases.Release newest;
                boolean failed = false;
                try {
                    newest = UpdateReleases.newestRelease(download(app_context, UpdateReleases.RELEASES_URL));
                }
                catch(Exception e) {
                    // No network, GitHub unreachable or rate limited, or an unexpected answer
                    Log.w(TAG, "Update check failed: " + e);
                    newest = null;
                    failed = true;
                }
                final UpdateReleases.Release result = newest;
                final boolean result_failed = failed;
                main_handler.post(new Runnable() {
                    @Override
                    public void run() {
                        onResult(activity, manual, result, result_failed, listener);
                    }
                });
            }
        });
    }

    /** Handles the result of check() on the UI thread. */
    private static void onResult(Activity activity, boolean manual, UpdateReleases.Release newest, boolean failed, Listener listener) {
        if( failed ) {
            if( manual && !activity.isFinishing() && !activity.isDestroyed() ) {
                Toast.makeText(activity, R.string.update_failed, Toast.LENGTH_LONG).show();
            }
            return;
        }
        String installed = installedVersion(activity);
        String skipped = prefs(activity).getString(KEY_SKIPPED, "");
        // A newer release that wasn't skipped gets the dot (also when checking from Settings)
        if( newest != null && UpdateReleases.shouldOffer(newest.version, installed, skipped, false) ) {
            remember(activity, newest);
        }
        // The user may have left the app while the request ran
        if( activity.isFinishing() || activity.isDestroyed() ) {
            return;
        }
        if( listener != null ) {
            listener.onUpdateStateChanged();
        }
        if( !manual ) {
            return;
        }
        // From Settings: also a skipped release is offered
        if( newest != null && UpdateReleases.shouldOffer(newest.version, installed, skipped, true) ) {
            showDialog(activity, newest, listener);
        }
        else {
            Toast.makeText(activity, activity.getString(R.string.update_newest, installed), Toast.LENGTH_LONG).show();
        }
    }

    /** GET request to the GitHub API, returns the response body. Runs on the background thread. */
    private static String download(Context context, String url) throws Exception {
        HttpURLConnection connection = (HttpURLConnection)new URL(url).openConnection();
        try {
            connection.setConnectTimeout(TIMEOUT_MILLIS);
            connection.setReadTimeout(TIMEOUT_MILLIS);
            // As GitHub recommends for its REST API; requests without a User-Agent are refused
            connection.setRequestProperty("Accept", "application/vnd.github+json");
            connection.setRequestProperty("User-Agent", "OpenCamera-JXL/" + installedVersion(context));
            int code = connection.getResponseCode();
            if( code != HttpURLConnection.HTTP_OK ) {
                throw new IllegalStateException("HTTP " + code);
            }
            try( InputStream in = connection.getInputStream() ) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte [] buffer = new byte[8192];
                int n;
                while( (n = in.read(buffer)) > 0 ) {
                    out.write(buffer, 0, n);
                }
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            }
        }
        finally {
            connection.disconnect();
        }
    }

    /** The "New version available" dialog: version, date, "What's new" and three buttons. */
    private static void showDialog(final Activity activity, final UpdateReleases.Release release, final Listener listener) {
        StringBuilder message = new StringBuilder(activity.getString(R.string.update_message,
                release.version, formatDate(release.publishedAt), installedVersion(activity)));
        if( !release.notes.isEmpty() ) {
            message.append("\n\n").append(activity.getString(R.string.update_whats_new));
            for(String note : release.notes) {
                message.append("\n\u2022 ").append(note);
            }
            if( release.moreNotes ) {
                message.append("\n\u2022 ").append(activity.getString(R.string.update_more));
            }
        }
        new AlertDialog.Builder(activity)
                .setTitle(R.string.update_title)
                .setMessage(message.toString())
                .setPositiveButton(R.string.update_download, (dialog, which) -> {
                    // The dot stays until the release is installed
                    openInBrowser(activity, release.apkUrl.isEmpty() ? release.pageUrl : release.apkUrl);
                })
                .setNegativeButton(R.string.update_later, null)
                .setNeutralButton(R.string.update_skip, (dialog, which) -> {
                    // No dot until a release newer than this one is published
                    prefs(activity).edit().putString(KEY_SKIPPED, release.version).apply();
                    if( listener != null ) {
                        listener.onUpdateStateChanged();
                    }
                })
                .show();
    }

    private static void openInBrowser(Activity activity, String url) {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        }
        catch(ActivityNotFoundException e) {
            Toast.makeText(activity, R.string.update_no_browser, Toast.LENGTH_LONG).show();
        }
    }

    /** GitHub's ISO 8601 time as a local date, e.g. "20 Dec 2026"; the input itself if unreadable. */
    private static String formatDate(String iso) {
        try {
            SimpleDateFormat parser = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
            parser.setTimeZone(TimeZone.getTimeZone("UTC"));
            Date date = parser.parse(iso);
            return date != null ? DateFormat.getDateInstance(DateFormat.MEDIUM).format(date) : iso;
        }
        catch(ParseException e) {
            return iso;
        }
    }

    /** Summary line for "Check for updates" in Settings. */
    public static String settingsSummary(Context context) {
        UpdateReleases.Release available = availableRelease(context);
        if( available != null ) {
            return context.getString(R.string.update_summary_available, available.version);
        }
        return context.getString(R.string.update_summary_installed, installedVersion(context));
    }
}
