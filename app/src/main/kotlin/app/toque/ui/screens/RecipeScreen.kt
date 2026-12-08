package app.toque.ui.screens

import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import app.toque.core.i18n.I18n
import app.toque.core.i18n.tr
import app.toque.core.kitchenos.KitchenOs
import app.toque.core.kitchenos.KosPick
import app.toque.core.kitchenos.KosPicking
import app.toque.core.recipes.Ingredient
import app.toque.core.recipes.Ingredients
import app.toque.core.recipes.McOnline
import app.toque.core.recipes.Quantities
import app.toque.core.recipes.Recipe
import app.toque.core.recipes.Scaling
import app.toque.core.recipes.Step
import app.toque.recipes.Reviews
import app.toque.ui.Icon
import app.toque.ui.ImageLoader
import app.toque.ui.MainActivity
import app.toque.ui.Screen
import app.toque.ui.Section
import app.toque.ui.Ui
import app.toque.ui.tap

/**
 * Fiche recette : photo et actions à gauche ; ingrédients, étapes et avis à droite, en onglets.
 * Le nombre de personnes se change avant de cuisiner : quantités, étapes et pesées suivent. Pour
 * une recette Kitchen OS, les ingrédients sont rangés par emplacement (liste de prélèvement).
 */
class RecipeScreen(a: MainActivity, private val recipe: Recipe) : Screen(a) {
    override val title = recipe.title
    override val section = Section.RECIPES
    override val subtitle: String
        get() = listOf(recipe.category, if (recipe.totalMinutes > 0) Ui.minutes(recipe.totalMinutes) else "").filter { it.isNotBlank() }.joinToString(" · ")
    private lateinit var favButton: LinearLayout
    private lateinit var tabs: FrameLayout
    private lateinit var pane: FrameLayout
    private var tab = 0
    private val panes = HashMap<Int, View>()
    /** Personnes choisies (celles de la recette au départ). */
    private var servings = recipe.servings
    /** La recette pour [servings] personnes. */
    private var shown = recipe
    private var servingsLabel: TextView? = null
    /** Liste de prélèvement Kitchen OS : null tant qu'elle n'est pas arrivée. */
    private var picking: KosPicking? = null
    private var pickingInfo = ""
    /** Puce « ≈ 8,77 € · 4,38 €/pers. » (Kitchen OS) : cachée tant que le coût n'est pas connu. */
    private var costChip: LinearLayout? = null
    private var cost: org.json.JSONObject? = null
    private var costRequest = 0

    override fun build(): View {
        val root = Ui.horizontal(c, Gravity.TOP)
        root.setPadding(Ui.u(24), Ui.u(4), Ui.u(22), Ui.u(18))

        // ---- colonne gauche
        val left = Ui.vertical(c)
        val header = FrameLayout(c)
        header.background = Ui.gradient(Ui.placeholderColors(recipe.title), 22f)
        header.addView(Icon(c, Icon.Kind.PLATE, Ui.placeholderInk).apply { strokeWidth = 1.2f }, Ui.flp(Ui.u(70), Ui.u(70), Gravity.CENTER))
        val img = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        header.addView(img, Ui.flp())
        header.clipToOutline = true
        header.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, outline: android.graphics.Outline) =
                outline.setRoundRect(0, 0, view.width, view.height, Ui.uf(22f))
        }
        ImageLoader.load(img, a.app.recipes.imageFile(recipe.image), Ui.u(420))
        left.addView(header, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))

        // Passe à la ligne plutôt que d'écraser une puce quand le sélecteur de portions prend la place.
        val meta = app.toque.ui.FlowRow(c, Ui.u(7), Ui.u(7))
        if (recipe.totalMinutes > 0) meta.addView(Ui.chip(c, Ui.minutes(recipe.totalMinutes), Icon.Kind.CLOCK))
        if (recipe.servings > 0) meta.addView(servingsStepper())
        meta.addView(Ui.chip(c, when (recipe.difficulty) { 1 -> tr("Facile"); 2 -> tr("Moyen"); else -> tr("Difficile") }, Icon.Kind.STAR))
        costChip = Ui.chip(c, "", Icon.Kind.JAR).also { chip ->
            chip.visibility = View.GONE
            chip.isClickable = true
            chip.setOnClickListener { showCost() }
            meta.addView(chip)
        }
        left.addView(meta, Ui.lp(t = 12))

        // Auteur et note du site.
        val byline = ArrayList<String>()
        if (recipe.author.isNotBlank()) byline += tr("Par %s", authorName(recipe.author))
        if (recipe.ratingCount > 0) byline += "★ " + tr("%s/5 · %d notes", rating(recipe.rating), recipe.ratingCount)
        if (byline.isNotEmpty()) {
            left.addView(Ui.ellipsize(Ui.text(c, byline.joinToString("   "), 14.5f, Ui.TEXT2)), Ui.lp(t = 10))
        }

        val actions = Ui.horizontal(c)
        actions.addView(Ui.button(c, tr("Cuisiner"), Ui.Style.PRIMARY, Icon.Kind.PLAY, height = 60, textSize = 20f) {
            cook()
        }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { rightMargin = Ui.u(10) })
        favButton = Ui.button(c, "", Ui.Style.SECONDARY, Icon.Kind.STAR, height = 60, textSize = 22f) { toggleFavorite() }
        favButton.contentDescription = tr("Favori")
        actions.addView(favButton)
        left.addView(actions, Ui.lp(t = 14))
        root.addView(left, LinearLayout.LayoutParams(0, Ui.MATCH, 0.4f).apply { rightMargin = Ui.u(20) })

        // ---- colonne droite : onglets
        val right = Ui.vertical(c)
        tabs = FrameLayout(c)
        right.addView(tabs, Ui.lp(Ui.WRAP, Ui.WRAP))
        pane = FrameLayout(c)
        pane.background = Ui.round(Ui.SURFACE, 22f)
        Ui.lift(pane)
        right.addView(pane, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f).apply { topMargin = Ui.u(12) })
        root.addView(right, LinearLayout.LayoutParams(0, Ui.MATCH, 0.6f))
        showTab(if (recipe.ingredients.isEmpty()) 1 else 0)
        refreshFavorite()
        loadPicking()
        loadCost()
        return root
    }

    private fun showTab(i: Int) {
        tab = i
        tabs.removeAllViews()
        val opts = mutableListOf<Pair<Icon.Kind?, String>>(
            Icon.Kind.BOOK to tr("Ingrédients"),
            Icon.Kind.POT to tr("Étapes (%d)", shown.steps.size),
        )
        val withReviews = McOnline.apiIdOf(recipe.id) != null
        if (withReviews) opts += Icon.Kind.STAR to tr("Avis")
        tabs.addView(Ui.segmented(c, opts, i) { showTab(it) })
        pane.removeAllViews()
        val v = panes.getOrPut(i) {
            when (i) {
                0 -> ingredientsPane()
                1 -> stepsPane()
                else -> reviewsPane()
            }
        }
        (v.parent as? FrameLayout)?.removeView(v)
        pane.addView(v, Ui.flp())
    }

    private fun cook() {
        a.prefs.guidedServings = if (servings != recipe.servings) servings else 0
        a.push(CookScreen(a, shown, 0, recipe.servings))
    }

    /** − 2 pers. + : change les quantités de toute la recette. */
    private fun servingsStepper(): View {
        val row = Ui.horizontal(c, Gravity.CENTER_VERTICAL)
        row.background = Ui.round(Ui.SURFACE2, 40f)
        fun btn(kind: Icon.Kind, delta: Int, desc: String): View {
            val b = FrameLayout(c)
            b.background = Ui.pressable(Ui.round(0, 20f), 20f)
            b.addView(Icon(c, kind, Ui.TEXT).apply { strokeWidth = 2.2f }, Ui.flp(Ui.u(16), Ui.u(16), Gravity.CENTER))
            b.isClickable = true
            b.contentDescription = desc
            b.tap { setServings(servings + delta) }
            return b
        }
        row.addView(btn(Icon.Kind.MINUS, -1, tr("Moins de personnes")), LinearLayout.LayoutParams(Ui.u(40), Ui.u(40)))
        val label = Ui.text(c, "", 15f, Ui.TEXT2, Ui.MEDIUM).apply { gravity = Gravity.CENTER }
        servingsLabel = label
        row.addView(label, Ui.lp(Ui.WRAP, Ui.WRAP))
        row.addView(btn(Icon.Kind.PLUS, 1, tr("Plus de personnes")), LinearLayout.LayoutParams(Ui.u(40), Ui.u(40)))
        refreshServings()
        return row
    }

    private fun setServings(n: Int) {
        val v = n.coerceIn(1, maxOf(Scaling.MAX_SERVINGS, recipe.servings))
        if (v == servings) return
        servings = v
        shown = Scaling.scaled(recipe, v)
        refreshServings()
        loadCost()
        panes.remove(0)
        panes.remove(1)
        showTab(tab)
    }

    private fun refreshServings() {
        val l = servingsLabel ?: return
        l.text = tr("%d pers.", servings)
        l.setTextColor(if (servings != recipe.servings) Ui.ACCENT else Ui.TEXT2)
    }

    private fun ingredientsPane(): View {
        val ing = Ui.vertical(c)
        ing.setPadding(Ui.u(22), Ui.u(12), Ui.u(22), Ui.u(18))
        if (servings != recipe.servings) {
            ing.addView(Ui.text(c, tr("Quantités pour %d personnes (recette prévue pour %d). Les temps de cuisson ne changent pas.", servings, recipe.servings),
                14.5f, Ui.ACCENT).apply { setLineSpacing(0f, 1.1f) }, Ui.lp(t = 6, b = 4))
        }
        val p = picking
        if (p != null) {
            pickingList(ing, p)
        } else {
            if (pickingInfo.isNotEmpty()) ing.addView(Ui.text(c, pickingInfo, 14.5f, Ui.TEXT3), Ui.lp(t = 6, b = 2))
            for (g in shown.ingredients) {
                if (g.title.isNotBlank()) ing.addView(Ui.label(c, g.title, Ui.ACCENT, 12.5f), Ui.lp(t = 14, b = 2))
                for (i in g.items) addIngredient(ing, i, null)
            }
        }
        if (recipe.ingredients.isEmpty()) ing.addView(Ui.text(c, tr("Pas de liste d'ingrédients."), 16f, Ui.TEXT3), Ui.lp(t = 8))
        return Ui.scroll(c, ing)
    }

    /** Une ligne d'ingrédient : pastille de couleur, quantité, nom ; [sub] dessous (où le prendre). */
    private fun addIngredient(box: LinearLayout, i: Ingredient, sub: View?) {
        val row = Ui.horizontal(c, Gravity.CENTER_VERTICAL)
        val col = Ingredients.lookup(i.name)?.color
        val dot = View(c)
        dot.background = if (col != null) Ui.round(col, 7f, Ui.shade(col, 0.72f), 1.2f) else Ui.round(0, 7f, Ui.TEXT3, 1.4f)
        row.addView(dot, LinearLayout.LayoutParams(Ui.u(14), Ui.u(14)).apply { rightMargin = Ui.u(12) })
        val qty = listOf(i.qty, i.unit).filter { it.isNotBlank() }.joinToString(" ")
        if (qty.isNotEmpty()) row.addView(Ui.text(c, qty, 17f, Ui.TEXT, Ui.MEDIUM), Ui.lp(Ui.WRAP, Ui.WRAP, r = 8))
        row.addView(Ui.text(c, i.name + if (i.note.isNotBlank()) ", " + i.note else "", 17f, Ui.TEXT).apply { setLineSpacing(0f, 1.1f) },
            LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        box.addView(row, Ui.lp(t = 10))
        if (sub != null) box.addView(sub, Ui.lp(l = 26, t = 3))
        box.addView(Ui.divider(c), Ui.lp(Ui.MATCH, Math.max(1, Ui.u(1)), t = 10))
    }

    // ------------------------------------------------------------------ Kitchen OS : coût estimé

    private fun euro(v: Double): String = java.text.NumberFormat.getCurrencyInstance(java.util.Locale.GERMANY).format(v)

    /** Coût de la recette pour [servings] personnes, d'après les prix rangés dans Kitchen OS. */
    private fun loadCost() {
        if (!recipe.id.startsWith(KitchenOs.RECIPE_PREFIX)) return
        val kos = a.app.kitchenOs
        if (!kos.configured) return
        val n = servings
        val req = ++costRequest
        val slug = java.net.URLEncoder.encode(KitchenOs.recipeSlug(recipe.id), "UTF-8")
        kos.get("/api/recipes/$slug/cost?servings=$n") { r ->
            if (req != costRequest) return@get
            val chip = costChip ?: return@get
            val o = r.getOrNull()?.let { runCatching { org.json.JSONObject(it) }.getOrNull() }
            cost = o
            if (o == null || o.optDouble("total_eur", 0.0) <= 0.0) { chip.visibility = View.GONE; return@get }
            val text = tr("≈ %s · %s/pers.", euro(o.optDouble("total_eur")), euro(o.optDouble("per_serving_eur")))
            Ui.chipText(chip).text = if (o.optBoolean("complete", true)) text else "$text *"
            chip.visibility = View.VISIBLE
        }
    }

    /** « 200 g » × 1,5 → « 300 g » (premier nombre seulement ; « 1,5 TL » → « 2,25 TL »). */
    private fun scaleQty(qty: String, factor: Double): String {
        if (kotlin.math.abs(factor - 1.0) < 1e-6) return qty
        val m = Regex("""\d+(?:[.,]\d+)?""").find(qty) ?: return qty
        val v = m.value.replace(',', '.').toDoubleOrNull() ?: return qty
        val r = v * factor
        val txt = when {
            r >= 20 -> kotlin.math.round(r).toLong().toString()
            kotlin.math.abs(r - kotlin.math.round(r)) < 0.05 -> kotlin.math.round(r).toLong().toString()
            else -> "%.2f".format(java.util.Locale.ROOT, r).trimEnd('0').trimEnd('.').replace('.', ',')
        }
        return qty.replaceRange(m.range, txt)
    }

    /** Détail du coût : chaque ingrédient, avec sa part de paquet et l'origine du prix. */
    private fun showCost() {
        val o = cost ?: return
        a.app.recorder.event("cost_open", "recipe" to recipe.id, "servings" to servings)
        val card = Ui.vertical(c)
        card.background = Ui.round(Ui.SURFACE, 26f)
        card.setPadding(Ui.u(28), Ui.u(22), Ui.u(28), Ui.u(20))
        card.addView(Ui.title(c, tr("Coût estimé"), 25f))
        card.addView(Ui.text(c, tr("%s pour %d personnes · %s par personne", euro(o.optDouble("total_eur")), servings,
            euro(o.optDouble("per_serving_eur"))), 17f, Ui.TEXT), Ui.lp(t = 6))
        val est = (o.optDouble("estimated_share", 0.0) * 100).toInt()
        if (est > 0) card.addView(Ui.text(c, tr("dont %d %% de prix estimés", est), 14f, Ui.TEXT2), Ui.lp(t = 2))
        val list = Ui.vertical(c)
        // Les quantités renvoyées sont celles de la recette d'origine : on les met à l'échelle comme les coûts.
        val base = o.optDouble("base_servings", 0.0)
        val factor = if (base > 0) o.optDouble("servings", base) / base else 1.0
        val lines = o.optJSONArray("lines") ?: org.json.JSONArray()
        for (i in 0 until lines.length()) {
            val l = lines.getJSONObject(i)
            val row = Ui.horizontal(c, Gravity.CENTER_VERTICAL)
            var name = "${scaleQty(l.optString("qty"), factor)} ${l.optString("ingredient")}"
            if (l.optBoolean("optional")) name += " (" + tr("optionnel") + ")"
            if (l.optString("price_source") == "estimate") name += " · " + tr("estimé")
            row.addView(Ui.text(c, name, 15f, if (l.optBoolean("optional")) Ui.TEXT2 else Ui.TEXT), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
            row.addView(Ui.text(c, euro(l.optDouble("cost_eur")), 15f, Ui.TEXT, Ui.MEDIUM))
            list.addView(row, Ui.lp(t = 6))
        }
        val missing = o.optJSONArray("missing")
        if (missing != null && missing.length() > 0) {
            val names = (0 until missing.length()).joinToString(", ") { missing.getJSONObject(it).optString("ingredient") }
            list.addView(Ui.text(c, "* " + tr("Sans prix : %s", names), 14f, Ui.WARN), Ui.lp(t = 10))
        }
        val sc = android.widget.ScrollView(c).apply { addView(list) }
        card.addView(sc, Ui.lp(Ui.MATCH, Ui.u(300), t = 12))
        val row = Ui.horizontal(c, Gravity.END or Gravity.CENTER_VERTICAL)
        row.addView(Ui.button(c, tr("Fermer"), Ui.Style.PRIMARY, height = 52) { a.closeOverlay() })
        card.addView(row, Ui.lp(t = 12))
        a.showOverlay(card, 680)
    }

    // ------------------------------------------------------------------ Kitchen OS : où prendre quoi

    private fun loadPicking() {
        if (!recipe.id.startsWith(KitchenOs.RECIPE_PREFIX)) return
        val kos = a.app.kitchenOs
        if (!kos.configured) return
        pickingInfo = tr("Recherche des emplacements dans Kitchen OS…")
        refreshIngredients()
        val slug = java.net.URLEncoder.encode(KitchenOs.recipeSlug(recipe.id), "UTF-8")
        kos.get("/api/recipes/$slug") { r ->
            r.onSuccess { recipeText ->
                kos.post("/api/picking-list", KitchenOs.pickingBody(recipe.id)) { p ->
                    p.onSuccess { text ->
                        picking = runCatching { KitchenOs.parsePicking(recipeText, text) }.getOrNull()
                        pickingInfo = if (picking == null) tr("Emplacements indisponibles") else ""
                        refreshIngredients()
                    }.onFailure { e -> pickingFailed(e) }
                }
            }.onFailure { e -> pickingFailed(e) }
        }
    }

    private fun pickingFailed(e: Throwable) {
        pickingInfo = tr("Emplacements indisponibles : %s", e.message ?: "")
        refreshIngredients()
    }

    private fun refreshIngredients() {
        panes.remove(0)
        if (tab == 0 && ::pane.isInitialized) showTab(0)
    }

    /** Ingrédients par emplacement, dans l'ordre du parcours ; puis ce qui manque et ce qui n'est pas rangé. */
    private fun pickingList(box: LinearLayout, p: KosPicking) {
        val items = shown.allIngredients
        val today = StockScreen.today()
        val placed = HashSet<Int>()
        fun ingredientOf(pick: KosPick): Ingredient =
            items.getOrNull(pick.ingredient) ?: Ingredient(name = listOf(pick.quantity, pick.product).filter { it.isNotBlank() }.joinToString(" "))
        fun section(label: String, color: Int, icon: Icon.Kind) {
            val head = Ui.horizontal(c, Gravity.CENTER_VERTICAL)
            head.addView(Icon(c, icon, color), LinearLayout.LayoutParams(Ui.u(18), Ui.u(18)).apply { rightMargin = Ui.u(8) })
            head.addView(Ui.label(c, label, color, 13f))
            box.addView(head, Ui.lp(t = 18, b = 2))
        }
        for (g in p.groups) {
            section(g.label, Ui.ACCENT, Icon.Kind.JAR)
            for (pick in g.picks) {
                if (pick.ingredient >= 0) placed += pick.ingredient
                addIngredient(box, ingredientOf(pick), pickInfo(pick, today))
            }
        }
        if (p.missing.isNotEmpty()) {
            section(tr("Pas en stock"), Ui.WARN, Icon.Kind.WARNING)
            for (pick in p.missing) {
                if (pick.ingredient >= 0) placed += pick.ingredient
                addIngredient(box, ingredientOf(pick), null)
            }
        }
        val rest = items.withIndex().filter { it.index !in placed }
        if (rest.isNotEmpty()) {
            section(tr("Sans emplacement"), Ui.TEXT3, Icon.Kind.BOOK)
            for ((_, i) in rest) addIngredient(box, i, null)
        }
    }

    /** « Zwiebeln Gelb, Netz · K-0003 · dans 15 jours » sous l'ingrédient. */
    private fun pickInfo(pick: KosPick, today: Long): View {
        val row = Ui.horizontal(c, Gravity.CENTER_VERTICAL)
        val parts = ArrayList<String>()
        parts += pick.product
        if (pick.batch.isNotEmpty()) parts += pick.batch
        if (pick.opened) parts += tr("entamé")
        if (pick.severalUnits) parts += tr("plusieurs unités en stock")
        row.addView(Ui.text(c, parts.joinToString(" · "), 14f, Ui.TEXT2).apply { setLineSpacing(0f, 1.08f) }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        val (due, color, bg) = StockScreen.due(pick.mhd, today)
        if (due.isNotEmpty()) row.addView(Ui.chip(c, due, Icon.Kind.CLOCK, color, bg, 13f), Ui.lp(Ui.WRAP, Ui.WRAP, l = 8))
        return row
    }

    private fun stepsPane(): View {
        val steps = Ui.vertical(c)
        steps.setPadding(Ui.u(22), Ui.u(8), Ui.u(22), Ui.u(18))
        for ((i, s) in shown.steps.withIndex()) steps.addView(stepRow(i, s), Ui.lp(t = 14))
        return Ui.scroll(c, steps)
    }

    private fun reviewsPane(): View {
        val box = Ui.vertical(c)
        box.setPadding(Ui.u(22), Ui.u(14), Ui.u(22), Ui.u(18))
        McOnline.apiIdOf(recipe.id)?.let { apiId ->
            box.addView(reviewsBox)
            reviewsBox.addView(section(if (recipe.ratingCount > 0)
                tr("Avis · %s/5 (%d notes)", rating(recipe.rating), recipe.ratingCount) else tr("Avis")))
            reviewsBox.addView(reviewsState, Ui.lp(t = 10))
            loadReviews(apiId, 1)
        }
        return Ui.scroll(c, box)
    }

    // ------------------------------------------------------------------ avis

    private val reviewsBox by lazy { Ui.vertical(c) }
    private val reviewsState by lazy { Ui.text(c, "", 16f, Ui.TEXT3) }
    private var moreButton: View? = null
    private var loading = false

    private fun loadReviews(apiId: Long, page: Int) {
        if (loading) return
        loading = true
        reviewsState.visibility = View.VISIBLE
        reviewsState.text = tr("Chargement des avis…")
        Thread {
            val result = try {
                Reviews.load(apiId, page)
            } catch (e: Exception) {
                null
            }
            reviewsBox.post {
                loading = false
                if (result == null) {
                    reviewsState.text = tr("Avis indisponibles (pas de connexion ?)")
                    return@post
                }
                showReviews(apiId, result)
            }
        }.start()
    }

    private fun showReviews(apiId: Long, p: McOnline.ReviewPage) {
        moreButton?.let { reviewsBox.removeView(it) }
        moreButton = null
        if (p.page == 1 && p.reviews.isEmpty()) {
            reviewsState.text = tr("Pas encore de commentaire sur cette recette.")
            return
        }
        reviewsState.visibility = View.GONE
        for (r in p.reviews) reviewsBox.addView(reviewRow(r), Ui.lp(t = 14))
        if (p.page < p.totalPages) {
            val shown = reviewsBox.childCount - 2
            val more = Ui.button(c, tr("Voir plus d'avis (%d sur %d)", shown, p.total), Ui.Style.GHOST, height = 50, textSize = 16f) {
                loadReviews(apiId, p.page + 1)
            }
            moreButton = more
            reviewsBox.addView(more, Ui.lp(Ui.WRAP, Ui.WRAP, t = 12))
        }
    }

    private fun reviewRow(r: McOnline.Review): View {
        val box = Ui.vertical(c)
        box.background = Ui.round(Ui.SURFACE2, 16f)
        box.setPadding(Ui.u(16), Ui.u(12), Ui.u(16), Ui.u(12))
        val head = Ui.horizontal(c)
        head.addView(Ui.text(c, "★".repeat(r.rating) + "☆".repeat(5 - r.rating), 17f, Ui.ACCENT), Ui.lp(Ui.WRAP, Ui.WRAP, r = 12))
        val who = listOf(r.author.ifBlank { tr("Anonyme") }, r.date).filter { it.isNotBlank() }.joinToString(" · ")
        head.addView(Ui.ellipsize(Ui.text(c, who, 15f, Ui.TEXT3)), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        box.addView(head)
        if (r.message.isNotBlank()) {
            box.addView(Ui.text(c, r.message, 17f, Ui.TEXT).apply { setLineSpacing(0f, 1.12f) }, Ui.lp(t = 6))
        }
        if (r.reply.isNotBlank()) {
            box.addView(Ui.text(c, tr("Réponse de Monsieur Cuisine : %s", r.reply), 15f, Ui.TEXT2)
                .apply { setLineSpacing(0f, 1.1f) }, Ui.lp(t = 8))
        }
        return box
    }

    private fun rating(v: Double): String = String.format(I18n.locale, "%.1f", v)

    private fun authorName(name: String): String =
        if (name.equals("Monsieur Cuisine Official", ignoreCase = true)) tr("Monsieur Cuisine (recette officielle)") else name

    private fun section(t: String): TextView = Ui.label(c, t, Ui.TEXT2, 12.5f).apply { setPadding(0, Ui.u(6), 0, 0) }

    private fun stepRow(i: Int, s: Step): View {
        val row = Ui.horizontal(c, Gravity.TOP)
        val num = Ui.text(c, "${i + 1}", 15f, Ui.ACCENT, Ui.MEDIUM).apply { gravity = Gravity.CENTER }
        num.background = Ui.round(Ui.ACCENT_SOFT, 16f)
        row.addView(num, LinearLayout.LayoutParams(Ui.u(32), Ui.u(32)).apply { rightMargin = Ui.u(14) })
        val col = Ui.vertical(c)
        if (s.text.isNotBlank()) col.addView(Ui.text(c, s.text, 17f, Ui.TEXT).apply { setLineSpacing(0f, 1.18f) })
        // Ce qu'il faut à l'étape, quand le texte ne donne pas les quantités.
        val cited = Quantities.usedIn(s.text, shown.allIngredients).filterNot { Quantities.quantified(s.text, it) }
        if (cited.isNotEmpty()) col.addView(Ui.text(c, cited.joinToString("  ·  ") { it.display }, 14.5f, Ui.TEXT2)
            .apply { setLineSpacing(0f, 1.1f) }, Ui.lp(t = 5))
        val chips = Ui.horizontal(c)
        s.weigh?.let { chips.addView(Ui.chip(c, tr("Peser %d g", it.grams), Icon.Kind.SCALE, Ui.COOL, Ui.COOL_SOFT, size = 14f), Ui.lp(Ui.WRAP, Ui.WRAP, r = 8)) }
        s.machine?.let { m ->
            val ok = m.valid
            chips.addView(Ui.chip(c, m.summary, if (ok) Icon.Kind.POT else Icon.Kind.WARNING,
                if (ok) Ui.ACCENT else Ui.WARN, if (ok) Ui.ACCENT_SOFT else Ui.WARN_SOFT, 14f))
        }
        if (chips.childCount > 0) col.addView(chips, Ui.lp(t = 8))
        row.addView(col, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        return row
    }

    private fun toggleFavorite() {
        val now = !a.app.recipes.isFavorite(recipe.id)
        a.app.recipes.setFavorite(recipe.id, now)
        refreshFavorite()
        a.toast(if (now) tr("Ajoutée aux favoris") else tr("Retirée des favoris"))
    }

    private fun refreshFavorite() {
        val f = a.app.recipes.isFavorite(recipe.id)
        Ui.buttonIcon(favButton)?.apply {
            set(if (f) Icon.Kind.STAR_FILLED else Icon.Kind.STAR)
            color = if (f) Ui.ACCENT else Ui.TEXT
        }
    }

    override fun onKnobPress(): Boolean {
        cook()
        return true
    }
}
