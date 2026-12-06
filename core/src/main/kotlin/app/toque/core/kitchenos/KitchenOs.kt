package app.toque.core.kitchenos

import app.toque.core.i18n.tr
import app.toque.core.json.Json
import app.toque.core.recipes.Cookidoo
import app.toque.core.recipes.Recipe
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

    /** Recettes au format data.json de l'appli (sous le préfixe « kos- »). */
    fun parseRecipes(text: String): List<Recipe> = Cookidoo.parseAll(Json.parse(text), RECIPE_PREFIX).first

    /**
     * Recette Kitchen OS telle que la donne son API (/api/recipes/{slug} : en-tête YAML du fichier
     * markdown) → format data.json. Le réglage d'une étape du Smart (mc_params) devient une étape
     * guidée en mode manuel ; ce que l'appli ajoute au texte (gobelet, montée de vitesse, appareil)
     * est traduit dans la langue de l'interface, le texte de la recette reste celui de Kitchen OS.
     */
    fun fromKitchenOs(r: Map<*, *>): Map<String, Any?>? {
        val slug = r.s("slug").ifEmpty { r.s("id") }.ifEmpty { return null }
        val title = r.s("title").ifEmpty { return null }
        val ingredients = (r["ingredients"] as? List<*>).orEmpty().mapNotNull { o ->
            val m = o as? Map<*, *> ?: return@mapNotNull null
            val name = m.s("name")
            val qty = m.s("qty")
            var line = if (qty.isNotEmpty() && !name.lowercase().startsWith(qty.lowercase())) "$qty $name".trim() else name
            if (m["optional"] == true && !line.contains(tr("facultatif"), ignoreCase = true)) line += " (" + tr("facultatif") + ")"
            line.ifBlank { null }
        }
        val steps = (r["steps"] as? List<*>).orEmpty().mapNotNull { o ->
            val m = o as? Map<*, *> ?: return@mapNotNull null
            val text = m.s("instruction").ifEmpty { return@mapNotNull null }
            val appliance = m.s("appliance").ifEmpty { "mc_smart" }
            val step = linkedMapOf<String, Any?>("@type" to "HowToStep")
            val (machine, notes) = if (appliance == "mc_smart") machine(m["mc_params"] as? Map<*, *>) else null to emptyList()
            val extra = notes.filter { !text.contains("($it)", ignoreCase = true) }
            val label = applianceLabel(appliance)
            step["text"] = (if (label.isEmpty()) "" else tr("%s : ", label)) +
                text + (if (extra.isEmpty()) "" else " (" + extra.joinToString(", ") + ")")
            if (machine != null) step["machine"] = machine
            step
        }
        val prep = (r["prep_time_min"] as? Number)?.toInt() ?: 0
        val cook = (r["cook_time_min"] as? Number)?.toInt() ?: 0
        return linkedMapOf(
            "id" to slug,
            "title" to title,
            "author" to "Kitchen OS",
            "ingredients" to ingredients,
            "tags" to (r["tags"] as? List<*>).orEmpty().mapNotNull { it?.toString() },
            "schema" to linkedMapOf(
                "name" to title,
                "recipeYield" to "${(r["servings"] as? Number)?.toInt() ?: 2} servings",
                "prepTime" to "PT${prep}M",
                "totalTime" to "PT${prep + cook}M",
                "recipeCategory" to listOf(categoryLabel(r.s("category"))).filter { it.isNotEmpty() },
                "recipeInstructions" to steps,
            ),
        )
    }

    /** mc_params → champ machine (mode manuel) et notes. Sans durée ni vitesse : étape en texte seul. */
    internal fun machine(p: Map<*, *>?): Pair<Map<String, Any?>?, List<String>> {
        if (p == null) return null to emptyList()
        val notes = ArrayList<String>()
        val speeds = Regex("""\d+""").findAll(p["speed"]?.toString().orEmpty()).map { it.value.toInt() }.toList()
        if (speeds.size > 1) notes += tr("vitesse %d → %d, augmenter progressivement", speeds.first(), speeds.last())
        if (p["no_measuring_cup"] == true) notes += tr("sans gobelet doseur")
        val seconds = (p["time_s"] as? Number)?.toInt() ?: p["time_s"]?.toString()?.toIntOrNull() ?: 0
        if (seconds <= 0 || speeds.isEmpty()) return null to notes
        val machine = linkedMapOf<String, Any?>(
            "program" to "manuel", "seconds" to seconds.toLong(), "speed" to speeds.last().toLong(),
            "tempC" to ((p["temp_c"] as? Number)?.toLong() ?: 0L), "reverse" to (p["reverse"] == true),
        )
        return machine to notes
    }

    /** Appareil d'une étape faite hors du robot (vide pour le robot lui-même et la préparation). */
    fun applianceLabel(a: String): String = when (a) {
        "mc_smart", "prep", "" -> ""
        "rice_cooker" -> tr("Cuiseur à riz")
        "airfryer" -> tr("Friteuse à air chaud")
        "sandwich_maker" -> tr("Appareil à croque-monsieur")
        "oven" -> tr("Four")
        else -> a.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    /** Catégorie Kitchen OS → libellé affiché. */
    fun categoryLabel(c: String): String = when (c) {
        "favorite_main" -> tr("Plats favoris")
        "core_main" -> tr("Plats de base")
        "onion_garlic_backup" -> tr("Oignon et ail")
        "pantry_backup" -> tr("Du placard")
        "wrap" -> tr("Wraps")
        "" -> ""
        else -> c.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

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
