package cc.olitec.rawkvm.relay.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** Checks the merge against vectors generated from the Rust crate `bridge-core`. */
class MergedDescriptorTest {
    private class Case(val name: String) {
        val devices = mutableListOf<HidInterface>()
        val checks = mutableListOf<List<String>>()
    }

    private fun unhex(s: String): ByteArray =
        if (s == "-") ByteArray(0) else s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun hex(b: ByteArray): String =
        if (b.isEmpty()) "-" else b.joinToString("") { "%02x".format(it) }

    private fun cases(): List<Case> {
        val text = checkNotNull(javaClass.getResource("/merge-golden.txt")).readText()
        val out = mutableListOf<Case>()
        for (line in text.lines().filter { it.isNotBlank() && !it.startsWith("#") }) {
            val f = line.split(" ")
            when (f[0]) {
                "CASE" -> out += Case(f[1])
                "DEV" -> out.last().devices += HidInterface(f[1].toInt(), unhex(f[2]))
                "END" -> Unit
                else -> out.last().checks += f
            }
        }
        return out
    }

    @Test
    fun matchesTheRustImplementation() {
        val all = cases()
        assertEquals(18, all.size)
        for (c in all) {
            val error = c.checks.firstOrNull { it[0] == "ERROR" }
            if (error != null) {
                val e = try {
                    MergedDescriptor.build(c.devices)
                    fail("${c.name}: expected ${error[1]}")
                } catch (e: MergeException) {
                    e
                }
                assertEquals(error[1], e.reason.name, c.name)
                continue
            }
            val m = MergedDescriptor.build(c.devices)
            for (f in c.checks) {
                val what = "${c.name}: ${f.joinToString(" ")}"
                when (f[0]) {
                    "MERGED" -> assertEquals(f[1], hex(m.descriptor), what)
                    "HASH" -> assertEquals(f[1], "%016x".format(m.hash), what)
                    "COUNT" -> assertEquals(f[1].toInt(), m.reportCount, what)
                    "IN" -> {
                        val r = m.input(f[1].toInt(), unhex(f[2]))
                        assertEquals(f[3], r?.let(::hex) ?: "none", what)
                    }
                    "OUT" -> {
                        val r = m.output(unhex(f[1]))
                        assertEquals(f[2], r?.let { "${it.interfaceId}:${hex(it.report)}" } ?: "none", what)
                    }
                    else -> fail("unknown line: $what")
                }
            }
        }
    }

    @Test
    fun moreThan255ReportsIsAnError() {
        // One mouse interface without IDs per device: 256 reports.
        val mouse = unhex("05010902a10109307508950181 06c0".replace(" ", ""))
        assertEquals(255, MergedDescriptor.build((0 until 255).map { HidInterface(it, mouse) }).reportCount)
        val e = try {
            MergedDescriptor.build((0 until 256).map { HidInterface(it, mouse) })
            fail("expected TooManyReports")
        } catch (e: MergeException) {
            e
        }
        assertEquals(MergeException.Reason.TooManyReports, e.reason)
    }

    @Test
    fun theInputIsNotModified() {
        val c = cases().first { it.name == "c52b_all" }
        val before = c.devices.map { hex(it.descriptor) }
        val report = byteArrayOf(0, 0, 4, 0, 0, 0, 0, 0)
        MergedDescriptor.build(c.devices).input(0, report)
        assertEquals(before, c.devices.map { hex(it.descriptor) })
        assertTrue(report.contentEquals(byteArrayOf(0, 0, 4, 0, 0, 0, 0, 0)))
    }
}
