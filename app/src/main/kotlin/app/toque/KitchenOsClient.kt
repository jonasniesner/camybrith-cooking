package app.toque

import android.os.Handler
import android.os.Looper
import app.toque.core.i18n.tr
import app.toque.core.kitchenos.KitchenOs
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Appels HTTP vers Kitchen OS, hors du fil de l'interface. Chaque réponse revient sur le fil
 * principal. Une panne réseau ne gêne jamais la cuisson : l'erreur est seulement rapportée.
 */
class KitchenOsClient(private val prefs: Prefs) {
    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    val configured: Boolean get() = prefs.kosEnabled && prefs.kosUrl.isNotBlank() && prefs.kosToken.isNotBlank()
    val base: String get() = KitchenOs.normalizeBase(prefs.kosUrl)

    fun kioskUrl(path: String): String = KitchenOs.kioskUrl(base, path, prefs.kosToken)

    fun get(path: String, done: (Result<String>) -> Unit) = call("GET", path, null, done)
    fun post(path: String, body: String, done: (Result<String>) -> Unit) = call("POST", path, body, done)

    private fun call(method: String, path: String, body: String?, done: (Result<String>) -> Unit) {
        val url = base + path
        val token = prefs.kosToken
        exec.execute {
            val r = runCatching { request(method, url, token, body) }
            main.post { done(r) }
        }
    }

    private fun request(method: String, url: String, token: String, body: String?): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 5_000
            c.readTimeout = 10_000
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Accept", "application/json")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            if (code == 401 || code == 403) throw IOException(tr("jeton Kitchen OS refusé"))
            if (code !in 200..299) throw IOException(tr("réponse %d du serveur", code))
            c.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > 4 * 1024 * 1024) throw IOException(tr("réponse trop grande"))
                }
                return String(out.toByteArray(), Charsets.UTF_8)
            }
        } finally {
            c.disconnect()
        }
    }
}
