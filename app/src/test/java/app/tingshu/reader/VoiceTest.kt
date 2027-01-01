package app.tingshu.reader

import app.tingshu.reader.voice.*
import org.apache.commons.compress.archivers.tar.*
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.*
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var server: ServerSocket
    private val files = HashMap<String, ByteArray>()
    private val ranges = ArrayList<String?>()
    private var cutAt = -1

    @Before fun start() {
        server = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (true) (try { server.accept() } catch (e: IOException) { return@thread }).use { c ->
                val head = generateSequence(c.getInputStream().bufferedReader()::readLine).takeWhile { it.isNotEmpty() }.toList()
                val all = files.getValue(head[0].split(" ")[1].drop(1))
                val r = head.firstOrNull { it.startsWith("Range: ") }?.removePrefix("Range: "); ranges.add(r)
                val body = all.copyOfRange(r?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0, all.size)
                val o = c.getOutputStream()
                o.write("HTTP/1.1 ${if (r != null) "206 Partial" else "200 OK"}\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                o.write(body, 0, if (cutAt in 0 until body.size) cutAt else body.size); o.flush()
            }
        }
    }
    @After fun stop() = server.close()

    private fun tar(vararg entries: Pair<String, ByteArray>) = ByteArrayOutputStream().also { o ->
        TarArchiveOutputStream(BZip2CompressorOutputStream(o)).use { t ->
            for ((n, b) in entries) { t.putArchiveEntry(TarArchiveEntry(n).apply { size = b.size.toLong() }); t.write(b); t.closeArchiveEntry() }
        }
    }.toByteArray()

    private fun file(name: String, b: ByteArray, sha: String? = null): VoiceFile {
        files[name] = b
        return VoiceFile("http://127.0.0.1:${server.localPort}/$name", b.size.toLong(), sha ?: MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) })
    }
    private val model = ByteArray(300_000) { (it * 31 % 251).toByte() }
    private fun fails(block: () -> Unit) = try { block(); null } catch (e: Exception) { e }

    @Test fun installsArchiveAndPlainFile() {
        val v = OfflineVoice("x", "X", "", listOf(file("a.tar.bz2", tar("pack/model.onnx" to model, "pack/data/en/dict" to byteArrayOf(7))), file("voc.onnx", byteArrayOf(1, 2, 3))))
        val s = OfflineVoices(app, listOf(v))
        assertFalse(s.installed("x"))
        s.install(OfflineVoices.Job(v))
        assertTrue(s.installed("x")); assertArrayEquals(model, File(s.dir("x"), "model.onnx").readBytes())
        assertEquals(1, File(s.dir("x"), "data/en/dict").length()); assertEquals(3, File(s.dir("x"), "voc.onnx").length())
        assertEquals("压缩包不留在手机里", 1, s.dir("x").parentFile!!.list()!!.size)
        s.delete("x"); assertFalse(s.installed("x")); assertFalse(s.dir("x").exists())
    }

    @Test fun resumesAfterDisconnect() {
        val b = tar("p/model.onnx" to model.copyOf().also { java.util.Random(1).nextBytes(it) })
        val v = OfflineVoice("x", "X", "", listOf(file("a.tar.bz2", b))); val s = OfflineVoices(app, listOf(v))
        cutAt = 200_000
        assertTrue(fails { s.install(OfflineVoices.Job(v)) } is IOException); assertFalse(s.installed("x"))
        cutAt = -1; s.install(OfflineVoices.Job(v))
        assertTrue(s.installed("x")); assertNull(ranges[0]); assertTrue(ranges[1]!!.removePrefix("bytes=").removeSuffix("-").toInt() > 0)
    }

    @Test fun rejectsWrongOrMaliciousFiles() {
        val v = OfflineVoice("x", "X", "", listOf(file("a.tar.bz2", tar("p/m" to model), sha = "00"))); val s = OfflineVoices(app, listOf(v))
        assertEquals("下载的文件不完整，请再试一次", fails { s.install(OfflineVoices.Job(v)) }!!.message)
        val evil = OfflineVoice("y", "Y", "", listOf(file("b.tar.bz2", tar("p/../../../evil" to model))))
        assertNotNull(fails { s.install(OfflineVoices.Job(evil)) })
        assertFalse(s.installed("x")); assertFalse(s.installed("y")); assertFalse(File(s.dir("y").parentFile!!.parentFile, "evil").exists())
    }

    @Test fun catalogIsComplete() {
        for (v in OfflineVoices.CATALOG) for (f in v.files) { assertEquals(64, f.sha256.length); assertTrue(f.url.startsWith("https://")) }
        assertEquals(listOf(60L, 163L, 118L, 364L), OfflineVoices.CATALOG.map { it.megabytes })
    }
}
