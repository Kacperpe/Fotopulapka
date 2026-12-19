package pl.kacperpe.fotopulapka

import androidx.camera.core.ImageProxy
import kotlin.math.abs

/**
 * Prosty detektor ruchu na jasności (kanał Y): obraz dzielony na siatkę 64x48 komórek,
 * każda komórka porównywana z wolno adaptującym się tłem.
 */
class MotionDetector {
    companion object {
        const val COLS = 64
        const val ROWS = 48
    }

    private val cur = FloatArray(COLS * ROWS)
    private val bg = FloatArray(COLS * ROWS)
    private var ready = false

    /** Zwraca liczbę komórek ze zmianą większą niż [threshold]; -1 gdy zmiana globalna (np. światło). */
    fun process(image: ImageProxy, threshold: Float): Int {
        val plane = image.planes[0]
        val buf = plane.buffer
        val rowStride = plane.rowStride
        val pixStride = plane.pixelStride
        val w = image.width
        val h = image.height
        val cellW = w / COLS
        val cellH = h / ROWS
        if (cellW < 4 || cellH < 4) return 0
        val limit = buf.limit()

        for (cy in 0 until ROWS) {
            for (cx in 0 until COLS) {
                var sum = 0
                for (sy in 0 until 4) {
                    val y = cy * cellH + sy * cellH / 4
                    for (sx in 0 until 4) {
                        val x = cx * cellW + sx * cellW / 4
                        val idx = y * rowStride + x * pixStride
                        if (idx < limit) sum += buf.get(idx).toInt() and 0xFF
                    }
                }
                cur[cy * COLS + cx] = sum / 16f
            }
        }

        if (!ready) {
            System.arraycopy(cur, 0, bg, 0, cur.size)
            ready = true
            return 0
        }

        var changed = 0
        for (i in cur.indices) {
            if (abs(cur[i] - bg[i]) > threshold) changed++
        }

        if (changed > COLS * ROWS / 2) {
            // zmiana oświetlenia / autoekspozycji – przelicz tło od nowa
            System.arraycopy(cur, 0, bg, 0, cur.size)
            return -1
        }

        val alpha = 0.02f
        for (i in cur.indices) {
            bg[i] += (cur[i] - bg[i]) * alpha
        }
        return changed
    }
}
