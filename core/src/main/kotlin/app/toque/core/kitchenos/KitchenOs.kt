package app.toque.core.kitchenos

import app.toque.core.json.Json
import java.net.URLEncoder

/** Lot du garde-manger Kitchen OS : un article livré (ou entamé) rangé à un emplacement. */
data class KosBatch(
    val code: String,
    val name: String,
    val quantity: String,
    val locationCode: String,
    val locationLabel: String,
    /** Date limite estimée, AAAA-MM-JJ, vide si inconnue. */
    val mhd: String,
    val opened: Boolean,
    /** Part restante, de 0 à 1. */
    val remaining: Double,
    val category: String,
)

/** Emplacement de rangement (réfrigérateur, étage de placard, congélateur…). */
data class KosLocation(
    val code: String,
    val label: String,
    val storageType: String,
    val count: Int,
    val opened: Int,
)

/**
 * Kitchen OS : inventaire de la cuisine sur le réseau local (module complémentaire de Home
 * Assistant). L'appli lit les stocks, marque un lot entamé ou consommé, et signale la fin d'une
 * recette guidée. Rien de ce qui vient de Kitchen OS ne commande le moteur ni la chauffe.
 */
object KitchenOs {
    /** Recettes synchronisées depuis Kitchen OS (identifiant Kitchen OS = le reste). */
    const val RECIPE_PREFIX = "kos-"

    /** Adresse saisie → base sans barre finale, « http:// » par défaut. */
    fun normalizeBase(url: String): String {
        var u = url.trim().trimEnd('/')
        if (u.isNotEmpty() && !u.contains("://")) u = "http://$u"
        return u
    }

    /** Page kiosque (chemin relatif renvoyé par Kitchen OS) avec le jeton en paramètre. */
    fun kioskUrl(base: String, path: String, token: String): String {
        val p = if (path.startsWith("/")) path else "/$path"
        val sep = if (p.contains('?')) '&' else '?'
        return normalizeBase(base) + p + sep + "token=" + URLEncoder.encode(token, "UTF-8")
    }

    /** Identifiant de recette tel que Kitchen OS le connaît. */
    fun recipeSlug(recipeId: String): String = recipeId.removePrefix(RECIPE_PREFIX)

    fun cookFinishedBody(recipeId: String, weighedGrams: Map<String, Int>, durationS: Int?, servingsScale: Double = 1.0): String {
        val body = linkedMapOf<String, Any?>(
            "recipe_id" to recipeSlug(recipeId),
            "servings_scale" to servingsScale,
            "weighed_ingredients_g" to LinkedHashMap<String, Any?>(weighedGrams.mapValues { it.value.toLong() }),
        )
        if (durationS != null) body["duration_s"] = durationS.toLong()
        return Json.write(body)
    }

    /** Chemin de la page « après la cuisson » renvoyé par le webhook, ou null. */
    fun parsePostCookPath(text: String): String? =
        (Json.parse(text) as? Map<*, *>)?.get("kiosk_post_cook_url")?.toString()?.takeIf { it.isNotBlank() }

    /** Lots : liste brute, ou objet {"batches": [...]} (lots d'un emplacement). */
    fun parseBatches(text: String): List<KosBatch> {
        val root = Json.parse(text)
        val list = when (root) {
            is List<*> -> root
            is Map<*, *> -> root["batches"] as? List<*> ?: emptyList<Any?>()
            else -> emptyList<Any?>()
        }
        return list.mapNotNull { (it as? Map<*, *>)?.let(::batch) }
    }

    fun parseLocations(text: String): List<KosLocation> =
        (Json.parse(text) as? List<*>).orEmpty().mapNotNull { o ->
            val m = o as? Map<*, *> ?: return@mapNotNull null
            val code = m.s("code").ifEmpty { return@mapNotNull null }
            KosLocation(code, m.s("label").ifEmpty { code }, m.s("storage_type"), m.i("active_batch_count"), m.i("opened_count"))
        }

    private fun batch(m: Map<*, *>): KosBatch? {
        val code = m.s("batch_code").ifEmpty { return null }
        return KosBatch(
            code = code,
            name = m.s("item_name").ifEmpty { code },
            quantity = m.s("quantity_text"),
            locationCode = m.s("location_code"),
            locationLabel = m.s("location_label").ifEmpty { m.s("location_code") },
            mhd = m.s("estimated_mhd").take(10),
            opened = m["is_opened"] == true || m.s("opened_at").isNotEmpty(),
            remaining = (m["remaining_fraction"] as? Number)?.toDouble() ?: 1.0,
            category = m.s("pantry_category"),
        )
    }

    private fun Map<*, *>.s(k: String): String = this[k]?.toString()?.takeIf { it != "null" } ?: ""
    private fun Map<*, *>.i(k: String): Int = (this[k] as? Number)?.toInt() ?: 0

    /** Jours avant la date limite (négatif : dépassée), null si la date est absente ou illisible. */
    fun daysLeft(mhd: String, todayEpochDay: Long): Long? {
        val parts = mhd.split('-')
        if (parts.size != 3) return null
        val y = parts[0].toIntOrNull() ?: return null
        val mo = parts[1].toIntOrNull() ?: return null
        val d = parts[2].toIntOrNull() ?: return null
        if (mo !in 1..12 || d !in 1..31) return null
        return epochDay(y, mo, d) - todayEpochDay
    }

    /** Jours depuis le 1970-01-01 (calendrier grégorien), sans java.time (Android 6 et 7). */
    fun epochDay(year: Int, month: Int, day: Int): Long {
        val y = if (month <= 2) year - 1L else year.toLong()
        val era = Math.floorDiv(y, 400L)
        val yoe = y - era * 400
        val mp = (month + 9) % 12
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097 + doe - 719468
    }

    /** Lots triés pour l'affichage : date limite la plus proche d'abord, entamés avant les autres. */
    fun sorted(batches: List<KosBatch>, todayEpochDay: Long): List<KosBatch> =
        batches.sortedWith(compareBy<KosBatch>({ daysLeft(it.mhd, todayEpochDay) ?: Long.MAX_VALUE }, { !it.opened }, { it.name.lowercase() }))
}
