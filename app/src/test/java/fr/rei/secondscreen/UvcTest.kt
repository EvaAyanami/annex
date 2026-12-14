package fr.rei.secondscreen

import org.junit.Assert.assertEquals
import org.junit.Test

class UvcTest {
    @Test fun litLesTaillesMjpeg() {
        // format MJPEG n°1 + une trame 1920x1080 a 30 i/s (333333 x 100 ns)
        val format = byteArrayOf(11, 0x24, 0x06, 1, 1, 1, 0, 0, 0, 0, 0)
        val frame = ByteArray(30).also {
            it[0] = 30; it[1] = 0x24; it[2] = 0x07; it[3] = 2
            it[5] = 0x80.toByte(); it[6] = 0x07; it[7] = 0x38; it[8] = 0x04
            Uvc.putLe32(it, 21, 333333)
        }
        assertEquals(listOf(Uvc.Frame(1, 2, 1920, 1080, 333333)), Uvc.mjpegFrames(format + frame))
    }
}
