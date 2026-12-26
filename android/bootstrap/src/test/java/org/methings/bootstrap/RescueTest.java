package org.methings.bootstrap;

import static org.junit.Assert.*;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class RescueTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void trimsOversizedLogAtLineBoundary() throws Exception {
        File log = temp.newFile("log.txt");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3000; i++) sb.append(String.format("12:00:00 line-%04d payload-abcdefghij\n", i));
        Files.write(log.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        assertTrue(log.length() > 64 * 1024);

        Rescue.trimLog(log);

        assertTrue(log.length() <= 32 * 1024);
        String kept = new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8);
        assertTrue("starts at full line", kept.startsWith("12:00:00 line-"));
        assertTrue("keeps newest line", kept.endsWith("line-2999 payload-abcdefghij\n"));
    }

    @Test public void keepsSmallLogUntouched() throws Exception {
        File log = temp.newFile("small.txt");
        String content = "12:00:00 hello\n12:00:01 world\n";
        Files.write(log.toPath(), content.getBytes(StandardCharsets.UTF_8));

        Rescue.trimLog(log);

        assertEquals(content, new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8));
    }
}
