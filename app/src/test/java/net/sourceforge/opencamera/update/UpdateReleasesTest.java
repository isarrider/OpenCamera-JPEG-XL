package net.sourceforge.opencamera.update;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONException;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

/** JXL fork: unit tests for the update check rules (UpdateReleases). Runs on the JVM with the
 *  real org.json (testImplementation in app/build.gradle), as android.jar only has stubs.
 */
public class UpdateReleasesTest {

    @Test
    public void parseVersion() {
        assertArrayEquals(new int[]{1, 57, 1}, UpdateReleases.parseVersion("1.57-jxl.1"));
        assertArrayEquals(new int[]{1, 56, 2, 10}, UpdateReleases.parseVersion("1.56.2-jxl.10"));
        assertNull(UpdateReleases.parseVersion("1"));
        assertNull(UpdateReleases.parseVersion("1.57"));
        assertNull(UpdateReleases.parseVersion("1.57-jxl."));
        assertNull(UpdateReleases.parseVersion("1.57-jxl.x"));
        assertNull(UpdateReleases.parseVersion("-jxl.1"));
        assertNull(UpdateReleases.parseVersion(null));
    }

    @Test
    public void compareVersions() {
        assertTrue(UpdateReleases.compareVersions("1.57-jxl.2", "1.57-jxl.1") > 0);
        assertTrue(UpdateReleases.compareVersions("1.57-jxl.1", "1.57-jxl.2") < 0);
        assertEquals(0, UpdateReleases.compareVersions("1.57-jxl.1", "1.57-jxl.1"));
        // numbers, not text: 10 > 9
        assertTrue(UpdateReleases.compareVersions("1.57-jxl.10", "1.57-jxl.9") > 0);
        // a newer Open Camera base wins over the fork's release number
        assertTrue(UpdateReleases.compareVersions("1.58-jxl.1", "1.57-jxl.5") > 0);
        assertTrue(UpdateReleases.compareVersions("1.57.1-jxl.1", "1.57-jxl.3") > 0);
        // missing parts count as 0
        assertEquals(0, UpdateReleases.compareVersions("1.57.0-jxl.1", "1.57-jxl.1"));
        // unreadable counts as oldest
        assertTrue(UpdateReleases.compareVersions("1.57-jxl.1", "garbage") > 0);
        assertTrue(UpdateReleases.compareVersions("garbage", "1.57-jxl.1") < 0);
    }

    @Test
    public void notes() {
        assertEquals(Arrays.asList("First", "Second", "Third"),
                UpdateReleases.notes("## What's new\n- First\n  * Second\n-   Third  \nplain line\n- \n"));
        assertEquals(Collections.emptyList(), UpdateReleases.notes(""));
        assertEquals(Collections.emptyList(), UpdateReleases.notes(null));
    }

    @Test
    public void shouldOffer() {
        // newer than installed
        assertTrue(UpdateReleases.shouldOffer("1.57-jxl.2", "1.57-jxl.1", null, false));
        // same or older: never
        assertFalse(UpdateReleases.shouldOffer("1.57-jxl.1", "1.57-jxl.1", null, true));
        assertFalse(UpdateReleases.shouldOffer("1.57-jxl.1", "1.57-jxl.2", null, true));
        // skipped: no dot, but offered from Settings
        assertFalse(UpdateReleases.shouldOffer("1.57-jxl.2", "1.57-jxl.1", "1.57-jxl.2", false));
        assertTrue(UpdateReleases.shouldOffer("1.57-jxl.2", "1.57-jxl.1", "1.57-jxl.2", true));
        // a release newer than the skipped one gets the dot again
        assertTrue(UpdateReleases.shouldOffer("1.57-jxl.3", "1.57-jxl.1", "1.57-jxl.2", false));
        // unreadable release version: never
        assertFalse(UpdateReleases.shouldOffer("v1", "1.57-jxl.1", null, true));
    }

    @Test
    public void autoCheckDue() {
        long hour = 60 * 60 * 1000L;
        assertTrue(UpdateReleases.autoCheckDue(10 * hour, 0));
        assertFalse(UpdateReleases.autoCheckDue(10 * hour, 9 * hour));
        assertTrue(UpdateReleases.autoCheckDue(10 * hour, 4 * hour));
        // clock set back
        assertTrue(UpdateReleases.autoCheckDue(1 * hour, 9 * hour));
    }

    private static String release(String tag, boolean draft, boolean prerelease, boolean withApk, String body) {
        String assets = withApk ?
                "[{\"name\":\"OpenCamera-JXL-" + tag + ".apk\",\"browser_download_url\":\"https://example.org/" + tag + ".apk\"}," +
                        "{\"name\":\"SHA256SUMS.txt\",\"browser_download_url\":\"https://example.org/sums\"}]" :
                "[]";
        return "{\"tag_name\":\"" + tag + "\",\"draft\":" + draft + ",\"prerelease\":" + prerelease +
                ",\"published_at\":\"2026-12-20T09:55:12Z\",\"html_url\":\"https://example.org/page/" + tag + "\"" +
                ",\"body\":\"" + body + "\",\"assets\":" + assets + "}";
    }

    @Test
    public void newestRelease() throws JSONException {
        String json = "[" +
                release("v1.57-jxl.4", true, false, true, "") + "," +      // draft: skipped
                release("v1.57-jxl.3", false, true, true, "") + "," +      // pre-release: skipped
                release("v1.57-jxl.2", false, false, false, "") + "," +    // no APK yet: skipped
                release("v1.57-jxl.10", false, false, true, "- A\\n- B") + "," +
                release("v1.57-jxl.9", false, false, true, "") + "," +
                release("v1", false, false, true, "") +                    // old tag: skipped
                "]";
        UpdateReleases.Release newest = UpdateReleases.newestRelease(json);
        assertNotNull(newest);
        assertEquals("1.57-jxl.10", newest.version);
        assertEquals("https://example.org/v1.57-jxl.10.apk", newest.apkUrl);
        assertEquals("https://example.org/page/v1.57-jxl.10", newest.pageUrl);
        assertEquals(Arrays.asList("A", "B"), newest.notes);
        assertFalse(newest.moreNotes);

        assertNull(UpdateReleases.newestRelease("[]"));
    }

    @Test
    public void newestReleaseLimitsNotes() throws JSONException {
        String json = "[" + release("v1.57-jxl.2", false, false, true, "- 1\\n- 2\\n- 3\\n- 4\\n- 5\\n- 6\\n- 7") + "]";
        UpdateReleases.Release newest = UpdateReleases.newestRelease(json);
        assertNotNull(newest);
        assertEquals(UpdateReleases.MAX_NOTES, newest.notes.size());
        assertTrue(newest.moreNotes);
    }
}
