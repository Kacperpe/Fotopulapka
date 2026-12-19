package pl.kacperpe.fotopulapka

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

/**
 * Wysyła zdarzenia na kanał ntfy.sh – czyta je strona mysz.vercel.app (i opcjonalnie aplikacja ntfy).
 * Treść: JSON {"type":..., "msg":..., "t":epochMs}
 */
object Notifier {
    const val TOPIC = "fotopulapka-kp-4fc2db07147f037c"
    private val exec = Executors.newSingleThreadExecutor()

    fun send(type: String, msg: String, extra: String = "") {
        val t = System.currentTimeMillis()
        val body = "{\"type\":\"$type\",\"msg\":\"${msg.replace("\"", "'")}\",\"t\":$t$extra}"
        exec.execute {
            for (attempt in 0 until 3) {
                try {
                    val c = URL("https://ntfy.sh/$TOPIC").openConnection() as HttpURLConnection
                    c.requestMethod = "POST"
                    c.connectTimeout = 10_000
                    c.readTimeout = 10_000
                    c.doOutput = true
                    c.setRequestProperty("Content-Type", "text/plain; charset=utf-8")
                    c.setRequestProperty("Title", "Fotopulapka")
                    c.setRequestProperty("Tags", if (type == "motion") "mouse,rotating_light" else "camera")
                    c.setRequestProperty("Priority", if (type == "motion") "high" else "min")
                    c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                    val code = c.responseCode
                    c.disconnect()
                    if (code in 200..299) return@execute
                } catch (_: Exception) {
                }
                try { Thread.sleep(3000L * (attempt + 1)) } catch (_: InterruptedException) { return@execute }
            }
        }
    }

    /** Wysyła zdarzenie ze zdjęciem (JPEG jako załącznik ntfy). Treść JSON idzie w parametrze message. */
    fun sendImage(type: String, msg: String, jpeg: ByteArray, extra: String = "") {
        val t = System.currentTimeMillis()
        val body = "{\"type\":\"$type\",\"msg\":\"${msg.replace("\"", "'")}\",\"t\":$t$extra}"
        val q = "message=" + URLEncoder.encode(body, "UTF-8") +
            "&filename=" + URLEncoder.encode("${type}_$t.jpg", "UTF-8") +
            "&title=Fotopulapka" +
            "&tags=" + (if (type == "motion") "mouse,rotating_light" else "camera") +
            "&priority=" + (if (type == "motion") "high" else "min")
        exec.execute {
            for (attempt in 0 until 3) {
                try {
                    val c = URL("https://ntfy.sh/$TOPIC?$q").openConnection() as HttpURLConnection
                    c.requestMethod = "PUT"
                    c.connectTimeout = 10_000
                    c.readTimeout = 20_000
                    c.doOutput = true
                    c.setFixedLengthStreamingMode(jpeg.size)
                    c.setRequestProperty("Content-Type", "image/jpeg")
                    c.outputStream.use { it.write(jpeg) }
                    val code = c.responseCode
                    c.disconnect()
                    if (code in 200..299) return@execute
                } catch (_: Exception) {
                }
                try { Thread.sleep(3000L * (attempt + 1)) } catch (_: InterruptedException) { return@execute }
            }
            // zdjęcie się nie wysłało – wyślij chociaż sam tekst
            send(type, msg, extra)
        }
    }
}
