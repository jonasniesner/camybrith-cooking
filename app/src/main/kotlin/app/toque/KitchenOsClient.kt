package app.toque

import android.os.Handler
import android.os.Looper
import app.toque.core.i18n.tr
import app.toque.core.json.Json
import app.toque.core.kitchenos.KitchenOs
import app.toque.recipes.RecipeRepo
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

    /** Réponse HTTP hors 2xx, avec son code (404 : point d'accès absent d'un Kitchen OS plus ancien). */
    class HttpError(val code: Int, message: String) : IOException(message)

    /**
     * Recettes de Kitchen OS → base de l'appli, sous le préfixe « kos- » ; celles retirées du
     * serveur disparaissent. Point d'accès /toque/recipes, sinon (Kitchen OS 0.4.0) la passerelle
     * Mealie. Une réponse vide ne supprime rien. Rapporte le nombre de recettes.
     */
    fun syncRecipes(repo: RecipeRepo, done: (Result<Int>) -> Unit) {
        val base = base
        val token = prefs.kosToken
        exec.execute {
            val r = runCatching {
                val recipes = try {
                    KitchenOs.parseRecipes(fetch("$base/toque/recipes", token))
                } catch (e: HttpError) {
                    if (e.code != 404) throw e
                    val list = Json.parse(fetch("$base/mealie-shim/api/recipes?perPage=500", token)) as? Map<*, *>
                    val slugs = (list?.get("items") as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.get("slug")?.toString() }
                    val converted = slugs.mapNotNull { slug ->
                        val detail = Json.parse(fetch("$base/mealie-shim/api/recipes/" + java.net.URLEncoder.encode(slug, "UTF-8"), token)) as? Map<*, *>
                        detail?.let { KitchenOs.mealieToToque(it) }
                    }
                    KitchenOs.parseRecipes(Json.write(converted))
                }
                if (recipes.isNotEmpty()) {
                    repo.upsertAll(recipes, rebuild = false)
                    repo.removeAllExcept(recipes.map { it.id }.toSet(), KitchenOs.RECIPE_PREFIX)
                }
                recipes.size
            }
            main.post { done(r) }
        }
    }

    /**
     * GET pour la synchronisation : jusqu'à trois essais (le Wi-Fi du robot se réveille parfois
     * lentement), délai de lecture plus long ; l'erreur finale nomme la requête.
     */
    private fun fetch(url: String, token: String): String {
        var last: IOException? = null
        for (attempt in 1..3) {
            try {
                return request("GET", url, token, null, readTimeoutMs = 25_000)
            } catch (e: HttpError) {
                throw e
            } catch (e: IOException) {
                last = e
                if (attempt < 3) Thread.sleep(1_500L * attempt)
            }
        }
        val path = url.substringAfter("://").substringAfter('/', "")
        throw IOException("/$path : ${last?.message ?: last?.javaClass?.simpleName}", last)
    }

    private fun request(method: String, url: String, token: String, body: String?, readTimeoutMs: Int = 10_000): String {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method
            c.connectTimeout = 5_000
            c.readTimeout = readTimeoutMs
            // Une connexion neuve à chaque appel : uvicorn ferme vite les connexions gardées ouvertes.
            c.setRequestProperty("Connection", "close")
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Accept", "application/json")
            if (body != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                c.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = c.responseCode
            if (code == 401 || code == 403) throw IOException(tr("jeton Kitchen OS refusé"))
            if (code !in 200..299) throw HttpError(code, tr("réponse %d du serveur", code))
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
