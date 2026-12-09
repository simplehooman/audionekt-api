package com.audionekt.core.tiles

/** Just enough of the Mapbox Vector Tile protobuf (v2.1) to read layers and feature properties. */
object Mvt {
    data class Feature(
        val type: Int,
        val properties: Map<String, Any?>,
    )

    data class Layer(
        val name: String,
        val extent: Int,
        val features: List<Feature>,
    )

    fun decode(tile: ByteArray): List<Layer> {
        val r = Reader(tile, 0, tile.size)
        val layers = mutableListOf<Layer>()
        while (r.more()) {
            val tag = r.varint().toInt()
            if (tag == (3 shl 3 or 2)) layers += layer(r.bytes()) else r.skip(tag and 7)
        }
        return layers
    }

    private fun layer(r: Reader): Layer {
        var name = ""
        var extent = 4096
        val keys = mutableListOf<String>()
        val values = mutableListOf<Any?>()
        val features = mutableListOf<Pair<Int, List<Int>>>()
        while (r.more()) {
            val tag = r.varint().toInt()
            when (tag shr 3) {
                1 -> name = r.string()
                2 -> features += feature(r.bytes())
                3 -> keys += r.string()
                4 -> values += value(r.bytes())
                5 -> extent = r.varint().toInt()
                else -> r.skip(tag and 7)
            }
        }
        return Layer(
            name,
            extent,
            features.map { (type, tags) -> Feature(type, tags.chunked(2).associate { (k, v) -> keys[k] to values[v] }) },
        )
    }

    private fun feature(r: Reader): Pair<Int, List<Int>> {
        var type = 0
        val tags = mutableListOf<Int>()
        while (r.more()) {
            val tag = r.varint().toInt()
            when {
                tag == (2 shl 3 or 2) -> r.bytes().let { packed -> while (packed.more()) tags += packed.varint().toInt() }
                tag shr 3 == 3 -> type = r.varint().toInt()
                else -> r.skip(tag and 7)
            }
        }
        return type to tags
    }

    private fun value(r: Reader): Any? {
        var value: Any? = null
        while (r.more()) {
            val tag = r.varint().toInt()
            value =
                when (tag shr 3) {
                    1 -> r.string()
                    2 -> Float.fromBits(r.fixed(4).toInt())
                    3 -> Double.fromBits(r.fixed(8))
                    4, 5 -> r.varint()
                    6 -> r.varint().let { (it ushr 1) xor -(it and 1) }
                    7 -> r.varint() != 0L
                    else -> value.also { r.skip(tag and 7) }
                }
        }
        return value
    }

    private class Reader(
        val buffer: ByteArray,
        var pos: Int,
        val end: Int,
    ) {
        fun more() = pos < end

        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val b = buffer[pos++].toInt() and 0xff
                result = result or ((b and 0x7f).toLong() shl shift)
                if (b < 0x80) return result
                shift += 7
            }
        }

        fun fixed(size: Int): Long {
            var result = 0L
            for (i in 0 until size) result = result or ((buffer[pos + i].toLong() and 0xff) shl (8 * i))
            pos += size
            return result
        }

        fun bytes(): Reader {
            val length = varint().toInt()
            return Reader(buffer, pos, pos + length).also { pos += length }
        }

        fun string(): String = bytes().let { String(buffer, it.pos, it.end - it.pos) }

        fun skip(wireType: Int) {
            when (wireType) {
                0 -> varint()
                1 -> pos += 8
                2 -> bytes()
                5 -> pos += 4
                else -> error("unsupported wire type $wireType")
            }
        }
    }
}
