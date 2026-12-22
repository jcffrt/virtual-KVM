package cc.olitec.rawkvm.relay.core

import java.io.ByteArrayOutputStream

/** One HID interface of the dongle. */
class HidInterface(val id: Int, val descriptor: ByteArray) {
    /** True if the descriptor declares a global Report ID item. A truncated
     * descriptor cannot be trusted to say, so it gives false. */
    val usesReportIds: Boolean = try {
        parseItems(descriptor).any { it.matches(TYPE_GLOBAL, GLOBAL_REPORT_ID) }
    } catch (_: MergeException) {
        false
    }
}

class MergeException(val reason: Reason) : Exception("cannot merge report descriptors: ${reason.name}") {
    enum class Reason { Truncated, TooManyReports, Empty }
}

/** An output report on its way back to the interface that declared it. */
class RoutedReport(val interfaceId: Int, val report: ByteArray)

/** Several USB HID report descriptors merged into one for Bluetooth (HID 1.11, 6.2.2). */
class MergedDescriptor private constructor(
    val descriptor: ByteArray,
    private val routes: List<Route>,
    private val withIds: Set<Int>,
) {
    val hash: Long = fnv1a64(descriptor)

    val reportCount: Int get() = routes.size

    /** An input report of [interfaceId] as the dongle sends it, with the merged ID in front. */
    fun input(interfaceId: Int, report: ByteArray): ByteArray? {
        val original: Int?
        val payload: ByteArray
        if (interfaceId in withIds) {
            if (report.isEmpty()) return null
            original = report[0].toInt() and 0xFF
            payload = report.copyOfRange(1, report.size)
        } else {
            original = null
            payload = report
        }
        val route = routes.firstOrNull { it.interfaceId == interfaceId && it.original == original }
            ?: return null
        return byteArrayOf(route.merged.toByte()) + payload
    }

    /** An output report (merged ID first) as the declaring interface wrote it. */
    fun output(report: ByteArray): RoutedReport? {
        if (report.isEmpty()) return null
        val id = report[0].toInt() and 0xFF
        val route = routes.firstOrNull { it.merged == id } ?: return null
        val payload = report.copyOfRange(1, report.size)
        val routed = route.original?.let { byteArrayOf(it.toByte()) + payload } ?: payload
        return RoutedReport(route.interfaceId, routed)
    }

    companion object {
        fun build(interfaces: List<HidInterface>): MergedDescriptor {
            val out = ByteArrayOutputStream()
            val routes = mutableListOf<Route>()
            val withIds = mutableSetOf<Int>()
            var keptAny = false
            for (iface in interfaces.sortedBy { it.id }) {
                val items = parseItems(iface.descriptor)
                val usesIds = items.any { it.matches(TYPE_GLOBAL, GLOBAL_REPORT_ID) }
                // Built into a side buffer: an interface with nothing kept
                // (vendor only) leaves no byte behind, the reset included.
                val part = ByteArrayOutputStream()
                if (keptAny) part.writeBytes(RESET_GLOBALS)
                if (addInterface(iface.id, usesIds, items, part, routes)) {
                    keptAny = true
                    out.writeBytes(part.toByteArray())
                    if (usesIds) withIds += iface.id
                }
            }
            if (!keptAny) throw MergeException(MergeException.Reason.Empty)
            return MergedDescriptor(out.toByteArray(), routes, withIds)
        }

        /** Appends one interface. Returns whether a collection was kept. */
        private fun addInterface(
            interfaceId: Int,
            usesIds: Boolean,
            items: List<Item>,
            out: ByteArrayOutputStream,
            routes: MutableList<Route>,
        ): Boolean {
            var keptAny = false
            val tracker = PageTracker()
            var start = 0
            var i = 0
            while (i < items.size) {
                val item = items[i]
                tracker.track(item)
                if (item.matches(TYPE_MAIN, MAIN_COLLECTION)) {
                    // A 4-byte usage names the collection's page itself.
                    val lastUsage = items.subList(start, i).asReversed()
                        .firstOrNull { it.matches(TYPE_LOCAL, LOCAL_USAGE) }
                    val collPage =
                        if (lastUsage != null && lastUsage.data.size == 4) lastUsage.value ushr 16
                        else tracker.page
                    // The matching End Collection, or the last item if missing.
                    var depth = 0
                    var end = i
                    while (end < items.size) {
                        val e = items[end]
                        if (e.matches(TYPE_MAIN, MAIN_COLLECTION)) depth++
                        else if (e.matches(TYPE_MAIN, MAIN_END_COLLECTION)) {
                            depth--
                            if (depth == 0) break
                        }
                        end++
                    }
                    end = end.coerceAtMost(items.size - 1)
                    val segment = items.subList(start, end + 1)
                    if (collPage < VENDOR_PAGE) {
                        keptAny = true
                        val own = if (usesIds) null else route(interfaceId, null, routes)
                        for ((k, x) in segment.withIndex()) {
                            if (x.matches(TYPE_GLOBAL, GLOBAL_REPORT_ID) && usesIds) {
                                val id = route(interfaceId, x.value and 0xFF, routes)
                                out.writeBytes(byteArrayOf(REPORT_ID_ITEM.toByte(), id.toByte()))
                            } else {
                                out.writeBytes(x.raw)
                            }
                            if (start + k == i && own != null) {
                                out.writeBytes(byteArrayOf(REPORT_ID_ITEM.toByte(), own.toByte()))
                            }
                        }
                    } else {
                        // Left out, but its globals may still be relied on by what follows.
                        keepGlobals(segment, out)
                    }
                    // Page changes inside the segment count for what follows.
                    items.subList(i + 1, end + 1).forEach(tracker::track)
                    i = end + 1
                    start = i
                } else {
                    i++
                }
            }
            keepGlobals(items.subList(start, items.size), out)
            return keptAny
        }

        private fun keepGlobals(items: List<Item>, out: ByteArrayOutputStream) {
            for (x in items) {
                if (x.prefix != LONG_ITEM && x.kind == TYPE_GLOBAL && x.tag != GLOBAL_REPORT_ID) {
                    out.writeBytes(x.raw)
                }
            }
        }

        private fun route(interfaceId: Int, original: Int?, routes: MutableList<Route>): Int {
            routes.firstOrNull { it.interfaceId == interfaceId && it.original == original }
                ?.let { return it.merged }
            val merged = routes.size + 1
            if (merged > 255) throw MergeException(MergeException.Reason.TooManyReports)
            routes += Route(interfaceId, original, merged)
            return merged
        }
    }
}

/** The usage page in force, with the stack saved by Push/Pop. */
private class PageTracker {
    var page = 0
        private set
    private val stack = ArrayDeque<Int>()

    fun track(item: Item) {
        when {
            item.matches(TYPE_GLOBAL, GLOBAL_USAGE_PAGE) -> page = item.value and 0xFFFF
            item.matches(TYPE_GLOBAL, GLOBAL_PUSH) -> stack.addLast(page)
            item.matches(TYPE_GLOBAL, GLOBAL_POP) -> page = stack.removeLastOrNull() ?: page
        }
    }
}

private class Route(val interfaceId: Int, val original: Int?, val merged: Int)

/** A parsed descriptor item: the whole item, prefix included, and its data. */
private class Item(val prefix: Int, val raw: ByteArray, val data: ByteArray) {
    val kind: Int = (prefix shr 2) and 0x3
    val tag: Int = prefix shr 4

    /** Little-endian value of the data; short items carry at most 4 bytes. */
    val value: Int = data.foldIndexed(0) { k, acc, b -> acc or ((b.toInt() and 0xFF) shl (8 * k)) }

    fun matches(kind: Int, tag: Int): Boolean =
        prefix != LONG_ITEM && this.kind == kind && this.tag == tag
}

private const val TYPE_MAIN = 0
private const val TYPE_GLOBAL = 1
private const val TYPE_LOCAL = 2
private const val MAIN_COLLECTION = 0xA
private const val MAIN_END_COLLECTION = 0xC
private const val GLOBAL_USAGE_PAGE = 0x0
private const val GLOBAL_REPORT_ID = 0x8
private const val GLOBAL_PUSH = 0xA
private const val GLOBAL_POP = 0xB
private const val LOCAL_USAGE = 0x0
private const val LONG_ITEM = 0xFE
private const val REPORT_ID_ITEM = 0x85
private const val VENDOR_PAGE = 0xFF00

private val DATA_SIZES = intArrayOf(0, 1, 2, 4)

// Globals an interface may leave set; reset (to 0) before the next one,
// which expects the initial state.
private val RESET_GLOBALS = byteArrayOf(
    0x15, 0x00, 0x25, 0x00, 0x35, 0x00, 0x45, 0x00,
    0x55, 0x00, 0x65, 0x00, 0x75, 0x00, 0x95.toByte(), 0x00,
)

private fun parseItems(desc: ByteArray): List<Item> {
    val items = mutableListOf<Item>()
    var i = 0
    while (i < desc.size) {
        val prefix = desc[i].toInt() and 0xFF
        val head: Int
        val len: Int
        if (prefix == LONG_ITEM) {
            if (i + 1 >= desc.size) throw MergeException(MergeException.Reason.Truncated)
            head = 3 // prefix, size, tag
            len = desc[i + 1].toInt() and 0xFF
        } else {
            head = 1
            len = DATA_SIZES[prefix and 0x3]
        }
        val end = i + head + len
        if (end > desc.size) throw MergeException(MergeException.Reason.Truncated)
        items += Item(prefix, desc.copyOfRange(i, end), desc.copyOfRange(i + head, end))
        i = end
    }
    return items
}

private fun fnv1a64(bytes: ByteArray): Long {
    var hash: ULong = 0xcbf29ce484222325uL
    for (b in bytes) {
        hash = (hash xor (b.toInt() and 0xFF).toULong()) * 0x100000001b3uL
    }
    return hash.toLong()
}
