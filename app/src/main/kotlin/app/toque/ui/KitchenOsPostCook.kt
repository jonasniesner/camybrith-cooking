package app.toque.ui

import android.annotation.SuppressLint
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import app.toque.core.i18n.tr
import app.toque.core.kitchenos.KitchenOs

/**
 * Fin d'une recette guidée : Kitchen OS reçoit la recette, les pesées et la durée (sans attendre,
 * une panne réseau ne gêne rien), puis sa fiche « après la cuisson » s'ouvre dans une fenêtre :
 * déduction des lots, avis, étiquette des restes. Cette page vit côté serveur et évolue sans
 * nouvelle version de l'appli.
 */
object KitchenOsPostCook {
    fun report(a: MainActivity, recipeId: String, weighedGrams: Map<String, Int>, durationS: Int?, servingsScale: Double = 1.0) {
        val kos = a.app.kitchenOs
        if (!kos.configured) return
        kos.post("/webhooks/toque/cook-finished", KitchenOs.cookFinishedBody(recipeId, weighedGrams, durationS, servingsScale)) { r ->
            r.onSuccess { text ->
                val path = runCatching { KitchenOs.parsePostCookPath(text) }.getOrNull() ?: return@onSuccess
                if (a.prefs.kosPostCook && !a.isFinishing && !a.overlayShown) show(a, kos.kioskUrl(path))
            }.onFailure { e ->
                a.app.log.write("kitchenos", "cook-finished $recipeId : ${e.message}")
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun show(a: MainActivity, url: String) {
        val card = Ui.card(a, 24f)
        card.setPadding(Ui.u(18), Ui.u(12), Ui.u(18), Ui.u(18))
        val web = WebView(a)
        val head = Ui.horizontal(a)
        head.addView(Ui.badge(a, Icon.Kind.JAR, Ui.ACCENT, Ui.ACCENT_SOFT, 36), LinearLayout.LayoutParams(Ui.u(36), Ui.u(36)).apply { rightMargin = Ui.u(10) })
        head.addView(Ui.title(a, tr("Après la cuisson"), 22f), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        head.addView(Ui.button(a, tr("Fermer"), Ui.Style.SECONDARY, Icon.Kind.CLOSE, height = 46, textSize = 16f) {
            a.closeOverlay()
            web.destroy()
        })
        card.addView(head, Ui.lp(b = 10))
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.setBackgroundColor(Ui.SURFACE)
        web.webViewClient = object : WebViewClient() {
            // Les liens restent dans la fenêtre (pages kiosque de Kitchen OS).
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = false
        }
        card.addView(web, LinearLayout.LayoutParams(Ui.MATCH, Ui.u(600)))
        web.loadUrl(url)
        a.showOverlay(card, 1120, dismissOnScrim = false)
    }
}
