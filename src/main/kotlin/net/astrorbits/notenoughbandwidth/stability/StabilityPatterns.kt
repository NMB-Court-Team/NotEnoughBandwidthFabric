package net.astrorbits.notenoughbandwidth.stability

import java.util.Random

/**
 * 稳定性测试里每个序号对应的正文。
 *
 * 同一序号每次得到同一段字节。序号能被 1000 整除时是 [LARGE_BYTES]（1_200_000）字节的伪随机数据，用来让压缩后的这一包仍大于 Fabric 服务端拆包的 1 MiB。
 * 其余序号按 5 种短正文循环：1 字节、31 字节、32 字节、128 字节、4096 字节。直通正文固定 16 字节。
 */
object StabilityPatterns {
    const val LARGE_BYTES = 1_200_000

    fun probe(sequence: Int): ByteArray {
        if (sequence % 1000 == 0) {
            val bytes = ByteArray(LARGE_BYTES)
            Random(sequence.toLong()).nextBytes(bytes)
            return bytes
        }
        return when (sequence % 5) {
            0 -> byteArrayOf(1)
            1 -> ByteArray(31) { 7 }
            2 -> ByteArray(32) { 7 }
            3 -> ByteArray(128) { 4 }
            else -> ByteArray(4096)
        }
    }

    fun direct(sequence: Int): ByteArray {
        return ByteArray(16) { (sequence + it).toByte() }
    }
}
