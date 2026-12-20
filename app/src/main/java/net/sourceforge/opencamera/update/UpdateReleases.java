package net.sourceforge.opencamera.update;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** JXL fork (isarrider/OpenCamera-JPEG-XL): the releases CI publishes on GitHub, and the rules
 *  for when the app offers one. Ported from the update check of the isarrider/gpstest fork
 *  (ForkReleases.kt), adapted to this fork's tagged releases instead of per-build pre-releases.
 *
 *  A release is published by the "GitHub Release" job of .github/workflows/android-ci.yml when a
 *  tag v&lt;Open Camera version&gt;-jxl.&lt;n&gt; is pushed (e.g. v1.57-jxl.1). It has the
 *  release-signed APK attached as OpenCamera-JXL-&lt;tag&gt;.apk, and the commit titles since
 *  the previous release in its description, one "- title" line each.
 *
 *  This class has no Android dependencies apart from org.json, so it's covered by unit tests
 *  (UpdateReleasesTest); the network request and the dialog are in UpdateChecker.
 */
public class UpdateReleases {
    /** The repository whose releases are checked. */
    public static final String REPO = "isarrider/OpenCamera-JPEG-XL";

    /** GitHub's REST endpoint for the newest releases. Needs no sign-in; without one GitHub allows
     *  60 requests per hour per IP address, far more than the check uses (see
     *  AUTO_CHECK_INTERVAL_MILLIS). Not releases/latest, so drafts and pre-releases can be
     *  skipped explicitly and the version compared by number, not by date.
     */
    public static final String RELEASES_URL = "https://api.github.com/repos/" + REPO + "/releases?per_page=10";

    /** The releases page, for the "newest version" message and as fallback link. */
    public static final String RELEASES_PAGE = "https://github.com/" + REPO + "/releases";

    /** Marker between the Open Camera version and the fork's release number, e.g. "1.57-jxl.1". */
    private static final String JXL_MARKER = "-jxl.";

    /** How often the check on app start runs at most: every 6 hours. */
    public static final long AUTO_CHECK_INTERVAL_MILLIS = 6 * 60 * 60 * 1000L;

    /** At most this many "What's new" lines are shown in the dialog. */
    public static final int MAX_NOTES = 6;

    private UpdateReleases() {
    }

    /** One published release. */
    public static class Release {
        /** Version as in the app, without the tag's "v", e.g. "1.57-jxl.2". */
        public final String version;
        /** When it was published, as GitHub gives it (ISO 8601, UTC), e.g. 2026-12-20T09:55:12Z. */
        public final String publishedAt;
        /** Direct download link of the APK. */
        public final String apkUrl;
        /** The release page on GitHub. */
        public final String pageUrl;
        /** The commit titles since the previous release, at most MAX_NOTES. */
        public final List<String> notes;
        /** True if the description had more lines than notes holds. */
        public final boolean moreNotes;

        public Release(String version, String publishedAt, String apkUrl, String pageUrl, List<String> notes, boolean moreNotes) {
            this.version = version;
            this.publishedAt = publishedAt;
            this.apkUrl = apkUrl;
            this.pageUrl = pageUrl;
            this.notes = Collections.unmodifiableList(new ArrayList<>(notes));
            this.moreNotes = moreNotes;
        }
    }

    /** Reads GitHub's list of releases (RELEASES_URL) and returns the newest published release
     *  (by version number) that has its APK attached, or null if there is none.
     *  Drafts, pre-releases, tags that aren't fork versions and releases without the APK are skipped.
     */
    public static Release newestRelease(String releasesJson) throws JSONException {
        JSONArray releases = new JSONArray(releasesJson);
        Release newest = null;
        for(int i=0;i<releases.length();i++) {
            JSONObject release = releases.getJSONObject(i);
            if( release.optBoolean("draft", false) || release.optBoolean("prerelease", false) ) {
                continue;
            }
            String tag = release.optString("tag_name", "");
            String version = versionFromTag(tag);
            if( parseVersion(version) == null ) {
                continue; // e.g. the old "v1" tag from the original fork
            }
            if( newest != null && compareVersions(version, newest.version) <= 0 ) {
                continue;
            }

            // The APK of this release, e.g. OpenCamera-JXL-v1.57-jxl.2.apk
            String apkUrl = null;
            JSONArray assets = release.optJSONArray("assets");
            if( assets != null ) {
                for(int j=0;j<assets.length();j++) {
                    JSONObject asset = assets.getJSONObject(j);
                    if( apkName(tag).equals(asset.optString("name", "")) ) {
                        String url = asset.optString("browser_download_url", "");
                        if( !url.isEmpty() ) {
                            apkUrl = url;
                        }
                    }
                }
            }
            if( apkUrl == null ) {
                continue; // published, but the release job hasn't attached the APK (yet)
            }

            List<String> allNotes = notes(release.optString("body", ""));
            newest = new Release(version,
                    release.optString("published_at", ""),
                    apkUrl,
                    release.optString("html_url", RELEASES_PAGE),
                    allNotes.subList(0, Math.min(MAX_NOTES, allNotes.size())),
                    allNotes.size() > MAX_NOTES);
        }
        return newest;
    }

    /** The version in a tag, without a leading "v": "v1.57-jxl.2" -> "1.57-jxl.2". */
    public static String versionFromTag(String tag) {
        if( tag == null ) {
            return "";
        }
        return tag.startsWith("v") ? tag.substring(1) : tag;
    }

    /** File name CI gives the APK of the release with this tag. */
    public static String apkName(String tag) {
        return "OpenCamera-JXL-" + tag + ".apk";
    }

    /** Splits a fork version into numbers: "1.57-jxl.2" -> [1, 57, 2], "1.56.2-jxl.10" -> [1, 56, 2, 10];
     *  the last number is the fork's release number. Returns null for anything else.
     */
    static int [] parseVersion(String version) {
        if( version == null ) {
            return null;
        }
        int marker = version.indexOf(JXL_MARKER);
        if( marker <= 0 ) {
            return null;
        }
        String [] upstream = version.substring(0, marker).split("\\.");
        String fork = version.substring(marker + JXL_MARKER.length());
        int [] numbers = new int[upstream.length + 1];
        try {
            for(int i=0;i<upstream.length;i++) {
                numbers[i] = Integer.parseInt(upstream[i]);
            }
            numbers[upstream.length] = Integer.parseInt(fork);
        }
        catch(NumberFormatException e) {
            return null;
        }
        for(int n : numbers) {
            if( n < 0 ) {
                return null;
            }
        }
        return numbers;
    }

    /** Compares two fork versions: negative if a is older than b, 0 if equal, positive if newer.
     *  The Open Camera version is compared first (missing parts count as 0, so 1.57 == 1.57.0),
     *  then the fork's release number. A version that can't be read counts as oldest.
     */
    public static int compareVersions(String a, String b) {
        int [] va = parseVersion(a);
        int [] vb = parseVersion(b);
        if( va == null || vb == null ) {
            return (va == null ? 0 : 1) - (vb == null ? 0 : 1);
        }
        int upstream_a = va.length - 1;
        int upstream_b = vb.length - 1;
        for(int i=0;i<Math.max(upstream_a, upstream_b);i++) {
            int na = i < upstream_a ? va[i] : 0;
            int nb = i < upstream_b ? vb[i] : 0;
            if( na != nb ) {
                return Integer.compare(na, nb);
            }
        }
        return Integer.compare(va[upstream_a], vb[upstream_b]);
    }

    /** The "What's new" lines of a release description: every line starting with "- " or "* "
     *  (the commit titles CI writes, or bullet points written by hand), without the bullet.
     */
    public static List<String> notes(String body) {
        List<String> result = new ArrayList<>();
        if( body == null ) {
            return result;
        }
        for(String line : body.split("\n")) {
            String trimmed = line.trim();
            if( trimmed.startsWith("- ") || trimmed.startsWith("* ") ) {
                String note = trimmed.substring(2).trim();
                if( !note.isEmpty() ) {
                    result.add(note);
                }
            }
        }
        return result;
    }

    /** Whether release version newest should be offered to an app that has version installed:
     *  as the green dot and in the dialog. The dot stays away for versions up to skipped ("Skip
     *  this version", null/empty: none); a check started from Settings (manual) offers them in the
     *  dialog anyway. A local build has the same version as the last release, so it isn't offered
     *  that one.
     */
    public static boolean shouldOffer(String newest, String installed, String skipped, boolean manual) {
        if( parseVersion(newest) == null || compareVersions(newest, installed) <= 0 ) {
            return false;
        }
        if( manual || skipped == null || skipped.isEmpty() ) {
            return true;
        }
        return compareVersions(newest, skipped) > 0;
    }

    /** Whether the check on app start is due, lastCheckMillis being the last check (0: never). */
    public static boolean autoCheckDue(long nowMillis, long lastCheckMillis) {
        // Also due if the clock was set back to before the last check
        return lastCheckMillis <= 0 || nowMillis < lastCheckMillis ||
                nowMillis - lastCheckMillis >= AUTO_CHECK_INTERVAL_MILLIS;
    }
}
