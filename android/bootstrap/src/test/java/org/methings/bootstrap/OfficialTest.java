package org.methings.bootstrap;

import static org.junit.Assert.*;

import java.io.IOException;
import org.json.JSONObject;
import org.junit.Test;

public class OfficialTest {
    private static final String FEED = "https://methings.org/latest.json";

    private static JSONObject feed() throws Exception {
        return new JSONObject().put("versionCode", 295).put("versionName", "2.0.0-alpha295").put("sizeBytes", 77888226)
            .put("sha256", "AB".repeat(32)).put("apkUrl", "https://methings.org/releases/a.apk");
    }

    @Test public void readsARelease() throws Exception {
        Official.Release r = Official.parse(feed().toString(), FEED);
        assertEquals(295, r.code);
        assertEquals("ab".repeat(32), r.sha256);
    }

    @Test public void refusesOtherServersAndMissingFacts() throws Exception {
        for (JSONObject bad : new JSONObject[] {
            feed().put("apkUrl", "https://evil.example/a.apk"), feed().put("apkUrl", "http://methings.org/a.apk"),
            feed().put("apkUrl", "https://methings.org.evil.example/a.apk"), feed().put("sha256", ""),
            feed().put("sizeBytes", 0), feed().put("sizeBytes", 1L << 40), new JSONObject() })
            assertThrows(bad.toString(), IOException.class, () -> Official.parse(bad.toString(), FEED));
        assertThrows(IOException.class, () -> Official.parse("<html>", FEED));
    }
}
