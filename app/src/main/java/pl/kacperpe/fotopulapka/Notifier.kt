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
    /** Kanał sterujący: strona wysyła tu "watch", gdy ktoś ją ogląda. */
    const val CTRL_TOPIC = TOPIC + "-ctl"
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

    /** Nasłuch kanału sterującego (strumień JSON ntfy). Woła [onWatch] przy każdym pingu ze strony. */
    class ControlListener(private val onWatch: () -> Unit) {
        @Volatile private var running = true
        @Volatile private var conn: HttpURLConnection? = null
        private val thread = Thread {
            while (running) {
                try {
                    val c = URL("https://ntfy.sh/$CTRL_TOPIC/json").openConnection() as HttpURLConnection
                    conn = c
                    c.connectTimeout = 15_000
                    c.readTimeout = 120_000   // ntfy wysyła keepalive co ~45 s
                    c.inputStream.bufferedReader().use { r ->
                        while (running) {
                            val line = r.readLine() ?: break
                            if (line.contains("\"event\":\"message\"")) onWatch()
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    try { conn?.disconnect() } catch (_: Exception) {}
                }
                if (running) try { Thread.sleep(10_000) } catch (_: InterruptedException) { return@Thread }
            }
        }.apply { isDaemon = true; start() }

        fun stop() {
            running = false
            try { conn?.disconnect() } catch (_: Exception) {}
            thread.interrupt()
        }
    }
}
