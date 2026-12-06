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

/** Où prendre un ingrédient : produit en stock, emplacement et lot à prendre d'abord. */
data class KosPick(
    /** Rang de l'ingrédient dans la recette (-1 : inconnu). */
    val ingredient: Int,
    val itemSlug: String,
    /** Produit tel qu'il est en stock (« Rügenwalder Mühle Mühlen Hack VEGAN »). */
    val product: String,
    /** Quantité demandée, telle que Kitchen OS l'écrit (si l'ingrédient est inconnu de l'appli). */
    val quantity: String,
    val batch: String,
    val mhd: String,
    val opened: Boolean,
    /** Plusieurs unités en stock (deux paquets à prendre, par exemple). */
    val severalUnits: Boolean,
)

data class KosPickGroup(val code: String, val label: String, val picks: List<KosPick>)

/** Liste de prélèvement d'une recette, par emplacement ; [missing] : ingrédients absents du stock. */
data class KosPicking(val groups: List<KosPickGroup>, val missing: List<KosPick>)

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
        // Kitchen OS : « timer_from_c » = le temps de l'étape ne compte qu'une fois le bol à cette température.
        (p["timer_from_c"] as? Number)?.toLong()?.takeIf { it > 0 }?.let { machine["timerFromC"] = it }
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

    /** Corps de la demande de liste de prélèvement (POST /api/picking-list). */
    fun pickingBody(recipeId: String): String =
        Json.write(linkedMapOf("recipe_slugs" to listOf(recipeSlug(recipeId)), "include_optional" to true))

    /**
     * Liste de prélèvement de Kitchen OS rapprochée des ingrédients de la recette : [recipeText]
     * est la recette Kitchen OS (/api/recipes/{slug}), dont les ingrédients sont dans le même
     * ordre que ceux de l'appli et portent l'article du stock (item_slug).
     */
    fun parsePicking(recipeText: String, pickingText: String): KosPicking {
        val slugs = ((Json.parse(recipeText) as? Map<*, *>)?.get("ingredients") as? List<*>).orEmpty()
            .map { (it as? Map<*, *>)?.s("item_slug").orEmpty() }
        val used = HashSet<Int>()
        fun index(slug: String): Int {
            val i = slugs.withIndex().firstOrNull { it.value == slug && slug.isNotEmpty() && it.index !in used }?.index
                ?: slugs.indexOf(slug).takeIf { slug.isNotEmpty() } ?: -1
            if (i >= 0) used += i
            return i
        }
        fun quantity(m: Map<*, *>): String =
            (m["quantities"] as? List<*>).orEmpty().mapNotNull { it?.toString()?.substringBefore(" (")?.trim()?.ifEmpty { null } }.joinToString(" + ")
        fun pick(m: Map<*, *>): KosPick {
            val b = m["primary_batch"] as? Map<*, *>
            val slug = m.s("item_slug")
            return KosPick(
                ingredient = index(slug),
                itemSlug = slug,
                product = m.s("name").ifEmpty { slug },
                quantity = quantity(m),
                batch = b?.s("batch_code").orEmpty(),
                mhd = b?.s("estimated_mhd").orEmpty().take(10),
                opened = m["is_opened"] == true || b?.get("is_opened") == true,
                severalUnits = m["multiple_available"] == true,
            )
        }
        val root = Json.parse(pickingText) as? Map<*, *> ?: return KosPicking(emptyList(), emptyList())
        val groups = (root["groups"] as? List<*>).orEmpty().mapNotNull { g ->
            val gm = g as? Map<*, *> ?: return@mapNotNull null
            val picks = (gm["items"] as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.let(::pick) }
            if (picks.isEmpty()) null else KosPickGroup(gm.s("location_code"), locationLabel(gm.s("label").ifEmpty { gm.s("location_code") }), picks)
        }
        val missing = (root["missing_items"] as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.let(::pick) }
        return KosPicking(groups, missing)
    }

    /**
     * Nom d'emplacement de Kitchen OS dans la langue de l'interface, pour les noms d'origine
     * (« Fridge », « Cabinet Level 1 (Top) ») ; un nom choisi par l'utilisateur reste tel quel.
     */
    fun locationLabel(label: String): String {
        val t = label.trim()
        Regex("^Cabinet Level (\\d+)(?:\\s*\\((Top|Bottom)\\))?$", RegexOption.IGNORE_CASE).find(t)?.let { m ->
            val n = m.groupValues[1].toInt()
            return when (m.groupValues[2].lowercase()) {
                "top" -> tr("Placard, étage %d (en haut)", n)
                "bottom" -> tr("Placard, étage %d (en bas)", n)
                else -> tr("Placard, étage %d", n)
            }
        }
        return when (t.lowercase()) {
            "fridge", "fridge main", "refrigerator" -> tr("Réfrigérateur")
            "freezer" -> tr("Congélateur")
            "pantry" -> tr("Garde-manger")
            "unassigned shelf", "unassigned" -> tr("Sans emplacement")
            else -> t
        }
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
            KosLocation(code, locationLabel(m.s("label").ifEmpty { code }), m.s("storage_type"), m.i("active_batch_count"), m.i("opened_count"))
        }

    private fun batch(m: Map<*, *>): KosBatch? {
        val code = m.s("batch_code").ifEmpty { return null }
        return KosBatch(
            code = code,
            name = m.s("item_name").ifEmpty { code },
            quantity = m.s("quantity_text"),
            locationCode = m.s("location_code"),
            locationLabel = locationLabel(m.s("location_label").ifEmpty { m.s("location_code") }),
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
