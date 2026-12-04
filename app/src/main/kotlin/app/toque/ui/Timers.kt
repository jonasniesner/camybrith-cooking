package app.toque.ui

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.toque.core.timer.KitchenTimers

/**
 * Minuteurs de cuisine de l'appli : un seul jeu, gardé hors de l'activité pour survivre à sa
 * reconstruction (langue, thème). Tourne sur le fil principal ; prévient les vues abonnées à chaque
 * pas, et [onFinished] (l'activité, qui sonne) quand un minuteur arrive à zéro.
 */
object Timers {
    val set = KitchenTimers { SystemClock.elapsedRealtime() }
    /** Dernière durée choisie, reprise à la prochaine ouverture de l'écran des minuteurs. */
    var lastSeconds = 5 * 60
    var onFinished: ((List<KitchenTimers.Timer>) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val listeners = ArrayList<() -> Unit>()
    private val ticker = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            val done = set.tick()
            if (done.isNotEmpty()) onFinished?.invoke(done)
            fire()
            if (set.anyRunning) main.postDelayed(this, 250)
        }
    }

    /** Abonne une vue aux changements ; renvoie de quoi se désabonner. */
    fun listen(l: () -> Unit): () -> Unit {
        listeners += l
        return { listeners -= l }
    }

    /** À appeler après toute action sur [set] : rafraîchit l'affichage et relance le décompte. */
    fun changed() = ticker.run()

    private fun fire() {
        for (l in listeners.toList()) l()
    }
}
