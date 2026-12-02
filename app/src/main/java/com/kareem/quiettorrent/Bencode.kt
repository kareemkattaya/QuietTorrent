package com.kareem.quiettorrent

/** Minimal bencode reader: extracts the tracker URLs (announce + announce-list) from a .torrent file. */
object Bencode {

    fun trackers(data: ByteArray): List<String> {
        val out = LinkedHashSet<String>()
        try {
            val root = Parser(data).parse() as? Map<*, *> ?: return emptyList()
            (root["announce"] as? ByteArray)?.let { out.add(String(it, Charsets.UTF_8)) }
            (root["announce-list"] as? List<*>)?.forEach { tier ->
                (tier as? List<*>)?.forEach { u -> (u as? ByteArray)?.let { out.add(String(it, Charsets.UTF_8)) } }
            }
        } catch (e: Exception) {
            // not a valid torrent: caller treats it as "no trackers"
        }
        return out.map { it.trim() }
            .filter { it.startsWith("http://") || it.startsWith("https://") || it.startsWith("udp://") }
    }

    private class Parser(val b: ByteArray) {
        var i = 0

        fun parse(): Any = when (b[i].toInt().toChar()) {
            'i' -> {
                val j = find('e')
                val v = String(b, i + 1, j - i - 1).toLong()
                i = j + 1
                v
            }
            'l' -> {
                i++
                val l = ArrayList<Any>()
                while (b[i] != 'e'.code.toByte()) l.add(parse())
                i++
                l
            }
            'd' -> {
                i++
                val m = LinkedHashMap<String, Any>()
                while (b[i] != 'e'.code.toByte()) {
                    val k = String(parse() as ByteArray, Charsets.ISO_8859_1)
                    m[k] = parse()
                }
                i++
                m
            }
            else -> {
                val j = find(':')
                val n = String(b, i, j - i).toInt()
                val s = b.copyOfRange(j + 1, j + 1 + n)
                i = j + 1 + n
                s
            }
        }

        private fun find(c: Char): Int {
            var j = i
            while (b[j] != c.code.toByte()) j++
            return j
        }
    }
}
