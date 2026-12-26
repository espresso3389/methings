package jp.espresso3389.methings.backup

import java.io.ByteArrayOutputStream
import java.io.File
import org.json.JSONArray
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DataBackupTest {
    @get:Rule
    val temp = TemporaryFolder()
    private val pass = "correct horse 電池"

    private fun put(d: File, p: String, s: String) = File(d, p).apply { parentFile!!.mkdirs() }.writeText(s)
    private fun text(d: File, p: String) = File(d, p).readText()

    private fun device(tag: String): File = temp.newFolder().also { d ->
        put(d, "files/memory.json", """[{"t":"記憶$tag"}]""")
        put(d, "files/sessions/$tag.json", """{"id":"$tag"}""")
        put(d, "files/sessions/images/$tag/x.b64", "abc")
        put(d, "files/sessions/active_run.state", "run")
        put(d, "files/adb_audit.log", "log $tag")
        put(d, "files/local_adb/key", "adb $tag")
        put(d, "files/peers_mesh.json", """{"localHandle":"$tag"}""")
        put(d, "files/triggers.json", """[{"id":"t","enabled":true}]""")
        for (p in listOf("methings_v2_settings", "remote_access_prefs", "termux_bootstrap_prefs", "remote_relay_prefs"))
            put(d, "shared_prefs/$p.xml", "<map><string name=\"k\">$tag</string></map>")
    }

    private fun packed(d: File) = ByteArrayOutputStream().also { DataBackup(d).pack(it, "Phone", "1.0", 5L) }.toByteArray()
    private fun snapshot(d: File) = d.walkTopDown().filter { it.isFile }.associate { it.relativeTo(d).path to it.readText() }

    @Test
    fun movesDataToAnotherDeviceButKeepsWhatBelongsToEach() {
        val a = device("a"); val b = device("b")
        val zip = packed(a)
        assertFalse("adb key leaves the device", String(zip, Charsets.ISO_8859_1).contains("local_adb"))
        val before = snapshot(b)
        assertEquals(DataBackup.Info(5L, "Phone", "1.0", 1), DataBackup(b).open(zip.inputStream()))
        DataBackup(b).confirm(takeIdentity = false)
        assertEquals("old data stays in use until the restart", before, snapshot(b).filterKeys { it in before })
        assertTrue(DataBackup(b).finishPending())

        assertEquals("""[{"t":"記憶a"}]""", text(b, "files/memory.json"))
        assertEquals("abc", text(b, "files/sessions/images/a/x.b64"))
        assertFalse(File(b, "files/sessions/b.json").exists())
        assertFalse(File(b, "files/sessions/active_run.state").exists())
        assertEquals("log b", text(b, "files/adb_audit.log"))
        assertEquals("adb b", text(b, "files/local_adb/key"))
        assertEquals("""{"localHandle":"b"}""", text(b, "files/peers_mesh.json"))
        assertTrue(text(b, "shared_prefs/methings_v2_settings.xml").contains(">a<"))
        for (p in listOf("remote_access_prefs", "termux_bootstrap_prefs", "remote_relay_prefs"))
            assertTrue(p, text(b, "shared_prefs/$p.xml").contains(">b<"))
        assertFalse(JSONArray(text(b, "files/triggers.json")).getJSONObject(0).getBoolean("enabled"))
        assertFalse(DataBackup(b).finishPending())
    }

    @Test
    fun takesTheNameOnlyWhenAskedAndCanBeUndone() {
        val b = device("b"); val before = snapshot(b)
        DataBackup(b).open(packed(device("a")).inputStream())
        DataBackup(b).confirm(takeIdentity = true)
        DataBackup(b).finishPending()
        assertEquals("""{"localHandle":"a"}""", text(b, "files/peers_mesh.json"))
        assertTrue(text(b, "shared_prefs/remote_relay_prefs.xml").contains(">a<"))
        assertEquals("adb b", text(b, "files/local_adb/key"))

        assertTrue(DataBackup(b).canUndo())
        DataBackup(b).undo(); DataBackup(b).finishPending()
        assertEquals(before, snapshot(b).filterKeys { !it.startsWith("restore.") })
        assertTrue("the undo can be undone", File(b, "restore.old/files/sessions/a.json").exists())
    }

    @Test
    fun anInterruptedSwapIsCompletedFromAnyPoint() {
        for (undo in listOf(false, true)) {
            fun prepared() = device("b").also { b ->
                DataBackup(b).open(packed(device("a")).inputStream()); DataBackup(b).confirm(takeIdentity = true)
                if (undo) { DataBackup(b).finishPending(); DataBackup(b).undo() }
            }
            val want = prepared().also { DataBackup(it).finishPending(9L) }.let(::snapshot)
            var cut = 0
            while (true) {
                val b = prepared()
                // A directory that cannot be written to stops the swap at that point.
                val steps = File(b, "restore.step").readText()
                if (!replay(b, steps, cut)) break
                DataBackup(b).finishPending(9L)
                assertEquals("undo=$undo cut=$cut", want, snapshot(b))
                cut++
            }
            assertTrue("covered several points", cut > 8)
        }
    }

    /** Does the first [count] file operations of a swap by hand. False when there are fewer. */
    private fun replay(b: File, start: String, count: Int): Boolean {
        val fresh = File(b, "restore.new"); val old = File(b, "restore.old"); val step = File(b, "restore.step")
        val skip = setOf("files/adb_audit.log")
        val ops = sequence<() -> Unit> {
            if (start == "undo") { yield { fresh.deleteRecursively() }; yield { check(old.renameTo(fresh)) } } else yield { old.deleteRecursively() }
            yield { step.writeText("out") }
            for ((from, to) in listOf(b to old, fresh to b)) {
                for (r in listOf("files", "shared_prefs")) for (f in File(from, r).listFiles().orEmpty().sorted()) {
                    if ("$r/${f.name}" in skip) continue
                    yield { File(to, r).mkdirs(); check(f.renameTo(File(to, "$r/${f.name}"))) }
                }
                if (from == b) yield { step.writeText("in") }
            }
        }
        var n = 0
        val it = ops.iterator()
        while (n < count) { if (!it.hasNext()) return false; it.next()(); n++ }
        return true
    }

    @Test
    fun badBackupsChangeNothing() {
        val b = device("b"); val before = snapshot(b); val zip = packed(device("a"))
        for (bad in listOf(zip.copyOf(zip.size / 2), zip.copyOf().also { it[400] = (it[400] + 1).toByte() }, ByteArray(0))) {
            assertThrows(Exception::class.java) { DataBackup(b).open(bad.inputStream()) }
            assertThrows(IllegalStateException::class.java) { DataBackup(b).confirm(false) }
            assertFalse(DataBackup(b).finishPending())
            assertEquals(before, snapshot(b))
        }
        val evil = ByteArrayOutputStream().also { o ->
            java.util.zip.ZipOutputStream(o).use { it.putNextEntry(java.util.zip.ZipEntry("files/../../x")); it.write(1); it.closeEntry() }
        }.toByteArray()
        assertThrows(java.io.IOException::class.java) { DataBackup(b).open(evil.inputStream()) }
        assertEquals(before, snapshot(b))
    }

    @Test
    fun aDamagedFileIsReportedAndDoesNotBlockTheBackup() {
        val a = device("a"); put(a, "files/sessions/bad.json", "{\"id\":")
        put(a, "shared_prefs/methings_v2_settings.xml.bak", "<map/>"); put(a, "shared_prefs/methings_v2_settings.xml", "<ma")
        val out = ByteArrayOutputStream()
        assertEquals(listOf("files/sessions/bad.json"), DataBackup(a).pack(out, "", "").damaged)
        val b = device("b"); DataBackup(b).open(out.toByteArray().inputStream()); DataBackup(b).confirm(false); DataBackup(b).finishPending()
        assertEquals("<map/>", text(b, "shared_prefs/methings_v2_settings.xml"))
    }

    @Test
    fun cleanUpKeepsTheReplacedDataForAWeek() {
        val b = device("b"); val day = 24L * 3600 * 1000; val now = 1_800_000_000_000
        DataBackup(b).open(packed(device("a")).inputStream()); DataBackup(b).confirm(false); DataBackup(b).cleanUp(now)
        assertTrue("a confirmed restore survives", DataBackup(b).finishPending(now))
        DataBackup(b).cleanUp(now + 6 * day); assertTrue(DataBackup(b).canUndo())
        DataBackup(b).cleanUp(now + 8 * day); assertFalse(DataBackup(b).canUndo())
        DataBackup(b).open(packed(device("a")).inputStream()); DataBackup(b).cleanUp(now)
        assertFalse(File(b, "restore.new").exists())
    }

    private fun sealed(plain: ByteArray) = ByteArrayOutputStream().also { o -> BackupFile.encrypt(o, pass).use { it.write(plain) } }.toByteArray()
    private fun opened(file: ByteArray, p: String = pass) = BackupFile.decrypt(file.inputStream(), p).readBytes()

    @Test
    fun encryptionRoundTripsAtChunkEdges() {
        val chunk = 256 * 1024
        for (n in listOf(0, 1, chunk - 1, chunk, chunk + 1, 2 * chunk)) {
            val plain = ByteArray(n) { (it * 31).toByte() }
            assertArrayEquals("size $n", plain, opened(sealed(plain)))
        }
        assertFalse(sealed(ByteArray(9)).contentEquals(sealed(ByteArray(9))))
        // Full-width letters from a Japanese keyboard mean the same.
        val full = ByteArrayOutputStream().also { o -> BackupFile.encrypt(o, "ｐａｓｓ１２３４５６").use { it.write(7) } }.toByteArray()
        assertArrayEquals(byteArrayOf(7), opened(full, "pass123456"))
    }

    @Test
    fun wrongPassphraseAndEveryKindOfDamageAreRefused() {
        val chunk = 256 * 1024 + 16; val head = 36
        val f = sealed(ByteArray(600_000) { it.toByte() })
        assertTrue(assertThrows(BackupFile.UnreadableException::class.java) { opened(f, "wrong passphrase") }.firstChunk)
        val swapped = f.copyOfRange(0, head) + f.copyOfRange(head + chunk, head + 2 * chunk) + f.copyOfRange(head, head + chunk) + f.copyOfRange(head + 2 * chunk, f.size)
        val bad = mapOf(
            "cut inside a chunk" to f.copyOf(f.size - 5),
            "cut at a chunk edge" to f.copyOf(head + 2 * chunk),
            "extra bytes" to f + 0,
            "swapped chunks" to swapped,
            "changed byte" to f.copyOf().also { it[f.size - 20] = (it[f.size - 20] + 1).toByte() },
            "changed salt" to f.copyOf().also { it[15] = (it[15] + 1).toByte() },
        )
        for ((what, b) in bad) assertThrows(what, BackupFile.UnreadableException::class.java) { opened(b) }
        for (b in listOf(ByteArray(0), ByteArray(100), "PK..".toByteArray()))
            assertThrows(BackupFile.NotABackupException::class.java) { opened(b) }
    }

    @Test
    fun aCutEncryptedBackupNeverReachesTheData() {
        val a = device("a"); put(a, "files/big.bin", "x".repeat(700_000).map { ('a' + (it.code * 7) % 26) }.joinToString(""))
        val file = ByteArrayOutputStream().also { DataBackup(a).pack(BackupFile.encrypt(it, pass), "", "") }.toByteArray()
        val b = device("b"); val before = snapshot(b)
        assertThrows(java.io.IOException::class.java) { DataBackup(b).open(BackupFile.decrypt(file.copyOf(file.size - 1).inputStream(), pass)) }
        assertEquals(before, snapshot(b))
        assertEquals(1, DataBackup(b).open(BackupFile.decrypt(file.inputStream(), pass)).chats)
    }

    @Test
    fun aSnapshotBringsThisInstallationBackExactly() {
        val b = device("b")
        val before = snapshot(b).filterKeys { !it.endsWith("active_run.state") && !it.endsWith("adb_audit.log") }
        val zip = ByteArrayOutputStream().also { DataBackup(b, wholeDevice = true).pack(it, "Phone", "1.0") }.toByteArray()
        assertThrows("not a backup file", Exception::class.java) { DataBackup(b).open(zip.inputStream()) }
        assertThrows("not a snapshot", Exception::class.java) { DataBackup(b, wholeDevice = true).open(packed(b).inputStream()) }

        put(b, "files/memory.json", "[]"); put(b, "files/local_adb/key", "newer"); put(b, "files/new.json", "{}")
        val changed = snapshot(b)
        DataBackup(b, wholeDevice = true).run { open(zip.inputStream()); confirm(takeIdentity = true); withdraw() }
        assertFalse(DataBackup(b).finishPending())
        assertEquals("withdrawn, nothing changed", changed, snapshot(b))

        DataBackup(b, wholeDevice = true).run { open(zip.inputStream()); confirm(takeIdentity = true) }
        assertTrue("whoever starts next completes it", DataBackup(b).finishPending())
        val after = snapshot(b).filterKeys { !it.startsWith("restore.") && !it.endsWith("active_run.state") && !it.endsWith("adb_audit.log") }
        assertEquals("keys, pairings and triggers included", before, after)
        assertEquals("newer", text(b, "restore.old/files/local_adb/key"))
    }
}
