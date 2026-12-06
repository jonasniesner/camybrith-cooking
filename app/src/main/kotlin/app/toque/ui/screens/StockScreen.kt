package app.toque.ui.screens

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import app.toque.core.i18n.tr
import app.toque.core.json.Json
import app.toque.core.kitchenos.KitchenOs
import app.toque.core.kitchenos.KosBatch
import app.toque.core.kitchenos.KosLocation
import app.toque.ui.Icon
import app.toque.ui.MainActivity
import app.toque.ui.Screen
import app.toque.ui.Section
import app.toque.ui.Ui
import app.toque.ui.tap
import java.net.URLEncoder
import java.util.Calendar

/**
 * Provisions de Kitchen OS : à gauche, « bientôt périmés » et les emplacements (réfrigérateur,
 * étages du placard, congélateur…) ; à droite, leurs lots, la date limite la plus proche d'abord.
 * Un appui sur un lot le marque entamé, à moitié ou entièrement consommé.
 */
class StockScreen(a: MainActivity) : Screen(a) {
    override val title = tr("Provisions")
    override val section = Section.STOCK

    private val kos get() = a.app.kitchenOs
    private lateinit var places: LinearLayout
    private lateinit var list: LinearLayout
    private lateinit var heading: TextView
    private lateinit var count: TextView
    private lateinit var message: TextView
    private var locations: List<KosLocation> = emptyList()
    /** Emplacement affiché, ou null pour « bientôt périmés ». */
    private var current: String? = null
    private var generation = 0

    override fun build(): View {
        val root = Ui.horizontal(c, Gravity.TOP)
        root.setPadding(Ui.u(24), Ui.u(2), Ui.u(22), Ui.u(16))

        places = Ui.vertical(c)
        root.addView(Ui.scroll(c, places), LinearLayout.LayoutParams(Ui.u(290), Ui.MATCH).apply { rightMargin = Ui.u(18) })

        val right = Ui.vertical(c)
        val head = Ui.horizontal(c)
        heading = Ui.title(c, "", 24f)
        head.addView(Ui.ellipsize(heading), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        count = Ui.text(c, "", 15.5f, Ui.TEXT2)
        head.addView(count, Ui.lp(Ui.WRAP, Ui.WRAP, r = 12))
        head.addView(Ui.button(c, tr("Actualiser"), Ui.Style.GHOST, Icon.Kind.SYNC, height = 46, textSize = 15.5f) { reload() })
        right.addView(head, Ui.lp(b = 10))
        message = Ui.text(c, "", 16f, Ui.TEXT2).apply { setLineSpacing(0f, 1.15f) }
        right.addView(message, Ui.lp(b = 6))
        list = Ui.vertical(c)
        right.addView(Ui.scroll(c, list), LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
        root.addView(right, LinearLayout.LayoutParams(0, Ui.MATCH, 1f))
        return root
    }

    override fun onShow() = reload()

    private fun reload() {
        renderPlaces()
        if (!kos.configured) {
            show(emptyList(), tr("Indiquez l'adresse et le jeton de Kitchen OS dans Réglages › Kitchen OS."))
            return
        }
        kos.get("/api/locations") { r ->
            r.onSuccess { text -> runCatching { KitchenOs.parseLocations(text) }.onSuccess { locations = it; renderPlaces() } }
        }
        loadBatches()
    }

    private fun loadBatches() {
        val gen = ++generation
        val sel = current
        heading.text = sel?.let { code -> locations.firstOrNull { it.code == code }?.label ?: code } ?: tr("Bientôt périmés")
        count.text = ""
        message.text = tr("Chargement…")
        val path = if (sel == null) "/api/inventory/expiring?within_days=4"
        else "/api/locations/" + URLEncoder.encode(sel, "UTF-8") + "/items"
        kos.get(path) { r ->
            if (gen != generation) return@get
            r.onSuccess { text ->
                val batches = runCatching { KitchenOs.parseBatches(text) }.getOrElse { emptyList() }
                show(KitchenOs.sorted(batches, today()),
                    if (batches.isEmpty()) (if (sel == null) tr("Rien ne périme dans les 4 prochains jours.") else tr("Cet emplacement est vide.")) else "")
            }.onFailure { e ->
                show(emptyList(), tr("Kitchen OS injoignable : %s", e.message ?: e.javaClass.simpleName))
            }
        }
    }

    private fun renderPlaces() {
        places.removeAllViews()
        places.addView(place(null, tr("Bientôt périmés"), Icon.Kind.WARNING, ""))
        for (l in locations) {
            val icon = when (l.storageType) {
                "fridge" -> Icon.Kind.DROP
                "freezer" -> Icon.Kind.STEAM
                else -> Icon.Kind.JAR
            }
            val extra = if (l.opened > 0) tr("%d · %d entamés", l.count, l.opened) else l.count.toString()
            places.addView(place(l.code, l.label, icon, extra))
        }
    }

    private fun place(code: String?, label: String, icon: Icon.Kind, extra: String): View {
        val on = code == current
        val row = Ui.horizontal(c)
        row.setPadding(Ui.u(14), 0, Ui.u(12), 0)
        row.minimumHeight = Ui.u(52)
        row.background = if (on) Ui.round(Ui.SURFACE, 16f) else Ui.pressable(Ui.round(0, 16f), 16f)
        if (on) Ui.lift(row, 1.5f)
        row.addView(Icon(c, icon, if (on) Ui.ACCENT else Ui.TEXT2), LinearLayout.LayoutParams(Ui.u(20), Ui.u(20)).apply { rightMargin = Ui.u(11) })
        row.addView(Ui.ellipsize(Ui.text(c, label, 16f, if (on) Ui.TEXT else Ui.TEXT2, if (on) Ui.MEDIUM else Ui.REGULAR)), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        if (extra.isNotEmpty()) row.addView(Ui.text(c, extra, 14f, Ui.TEXT3), Ui.lp(Ui.WRAP, Ui.WRAP, l = 8))
        row.isClickable = true
        row.tap { current = code; renderPlaces(); loadBatches() }
        return LinearLayout(c).apply { addView(row, Ui.lp(b = 4)) }
    }

    private fun show(batches: List<KosBatch>, info: String) {
        list.removeAllViews()
        message.text = info
        message.visibility = if (info.isEmpty()) View.GONE else View.VISIBLE
        count.text = if (batches.isEmpty()) "" else if (batches.size == 1) tr("1 lot") else tr("%d lots", batches.size)
        val today = today()
        for (b in batches) list.addView(row(b, today), Ui.lp(b = 10))
    }

    private fun row(b: KosBatch, today: Long): View {
        val card = Ui.card(c, 18f)
        card.setPadding(Ui.u(18), Ui.u(14), Ui.u(16), Ui.u(14))
        val top = Ui.horizontal(c)
        top.addView(Ui.ellipsize(Ui.text(c, b.name, 18f, Ui.TEXT, Ui.MEDIUM)), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        val (dueText, dueColor, dueBg) = due(b.mhd, today)
        if (dueText.isNotEmpty()) top.addView(Ui.chip(c, dueText, Icon.Kind.CLOCK, dueColor, dueBg, 14.5f), Ui.lp(Ui.WRAP, Ui.WRAP, l = 10))
        card.addView(top)
        val parts = ArrayList<String>()
        if (b.quantity.isNotEmpty()) parts += b.quantity
        if (current == null && b.locationLabel.isNotEmpty()) parts += b.locationLabel
        if (b.opened) parts += tr("entamé")
        if (b.remaining < 0.99) parts += tr("reste %d %%", Math.round(b.remaining * 100).toInt())
        if (parts.isNotEmpty()) card.addView(Ui.ellipsize(Ui.text(c, parts.joinToString(" · "), 15f, Ui.TEXT2)), Ui.lp(t = 4))
        card.background = Ui.pressable(Ui.round(Ui.SURFACE, 18f), 18f)
        card.isClickable = true
        card.tap { actions(b, today) }
        return card
    }

    private fun actions(b: KosBatch, today: Long) {
        val card = Ui.card(c, 24f)
        card.setPadding(Ui.u(26), Ui.u(22), Ui.u(26), Ui.u(22))
        card.addView(Ui.title(c, b.name, 24f))
        val info = listOf(b.quantity, b.locationLabel, due(b.mhd, today).first, b.code).filter { it.isNotEmpty() }.joinToString(" · ")
        card.addView(Ui.text(c, info, 15.5f, Ui.TEXT2), Ui.lp(t = 6, b = 16))
        fun action(label: String, icon: Icon.Kind, style: Ui.Style, path: String, body: Map<String, Any?>, done: String) {
            card.addView(Ui.button(c, label, style, icon, height = 56, textSize = 17f) {
                a.closeOverlay()
                kos.post("/api/inventory/batches/" + URLEncoder.encode(b.code, "UTF-8") + path, Json.write(body)) { r ->
                    r.onSuccess { a.toast(done, Ui.OK); loadBatches() }
                        .onFailure { e -> a.toast(tr("Kitchen OS : %s", e.message ?: ""), Ui.WARN) }
                }
            }, Ui.lp(b = 10))
        }
        if (!b.opened) action(tr("Entamer"), Icon.Kind.PLAY, Ui.Style.SECONDARY, "/open",
            mapOf("auto_move_to_fridge" to true), tr("%s : entamé", b.name))
        if (b.remaining > 0.55) action(tr("Moitié consommée"), Icon.Kind.MINUS, Ui.Style.SECONDARY, "/consume",
            mapOf("remaining_fraction" to 0.5), tr("%s : moitié restante", b.name))
        action(tr("Tout consommé"), Icon.Kind.CHECK, Ui.Style.PRIMARY, "/consume",
            mapOf("remaining_fraction" to 0.0), tr("%s : consommé", b.name))
        card.addView(Ui.button(c, tr("Annuler"), Ui.Style.GHOST, null, height = 50, textSize = 16f) { a.closeOverlay() })
        a.showOverlay(card, 560)
    }

    companion object {
        /** Texte, couleur et fond de la pastille de date limite. */
        fun due(mhd: String, today: Long): Triple<String, Int, Int> {
            val d = KitchenOs.daysLeft(mhd, today) ?: return Triple("", 0, 0)
            return when {
                d < 0 -> Triple(tr("périmé depuis %d j", -d), Ui.DANGER, Ui.DANGER_SOFT)
                d == 0L -> Triple(tr("aujourd'hui"), Ui.DANGER, Ui.DANGER_SOFT)
                d == 1L -> Triple(tr("demain"), Ui.WARN, Ui.WARN_SOFT)
                d <= 4 -> Triple(tr("dans %d jours", d), Ui.WARN, Ui.WARN_SOFT)
                else -> Triple(tr("dans %d jours", d), Ui.TEXT2, Ui.SURFACE2)
            }
        }

        fun today(): Long {
            val cal = Calendar.getInstance()
            return KitchenOs.epochDay(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))
        }
    }
}
