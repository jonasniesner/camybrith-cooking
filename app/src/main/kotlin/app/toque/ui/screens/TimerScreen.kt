package app.toque.ui.screens

import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import app.toque.core.i18n.tr
import app.toque.core.timer.KitchenTimers
import app.toque.core.timer.KitchenTimers.State
import app.toque.ui.Icon
import app.toque.ui.MainActivity
import app.toque.ui.ProgressLine
import app.toque.ui.Screen
import app.toque.ui.Section
import app.toque.ui.Timers
import app.toque.ui.Ui
import app.toque.ui.ValueCard
import app.toque.ui.tap

/**
 * Minuteurs de cuisine : plusieurs comptes à rebours, sans moteur ni chauffe. À gauche, la durée du
 * prochain (minutes et secondes, aux boutons ou à la molette) ; à droite, ceux en cours. Ils
 * continuent de tourner ailleurs dans l'appli (pastille en haut de l'écran) et sonnent à la fin.
 */
class TimerScreen(a: MainActivity) : Screen(a) {
    override val title = tr("Minuteurs")
    override val section = Section.TIMERS

    private lateinit var minCard: ValueCard
    private lateinit var secCard: ValueCard
    private lateinit var startBtn: LinearLayout
    private lateinit var list: LinearLayout
    private lateinit var empty: TextView
    private lateinit var count: TextView
    private var seconds = Timers.lastSeconds
    /** Carte que la molette règle : 0 minutes, 1 secondes. */
    private var selected = 0
    private var unsub: (() -> Unit)? = null
    /** Lignes affichées, par identifiant de minuteur. */
    private val rows = LinkedHashMap<Int, Row>()

    override fun build(): View {
        val root = Ui.horizontal(c, Gravity.TOP)
        root.setPadding(Ui.u(24), Ui.u(2), Ui.u(22), Ui.u(16))

        // Réglage du prochain minuteur
        val left = Ui.vertical(c)
        val cards = Ui.horizontal(c)
        minCard = ValueCard(c, tr("Minutes"), Icon.Kind.TIMER)
        secCard = ValueCard(c, tr("Secondes"), Icon.Kind.CLOCK)
        for ((i, card) in listOf(minCard, secCard).withIndex()) {
            card.onSelect = { selected = i; refreshSetting() }
            card.onMinus = { change(i, -1) }
            card.onPlus = { change(i, 1) }
            cards.addView(card, LinearLayout.LayoutParams(0, Ui.MATCH, 1f).apply { if (i == 0) rightMargin = Ui.u(12) })
        }
        left.addView(cards, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
        // Durées toutes prêtes
        val presets = Ui.horizontal(c)
        for ((k, sec) in PRESETS.withIndex()) {
            val t = Ui.text(c, Ui.duration(sec), 15f, Ui.TEXT2, Ui.MEDIUM).apply { gravity = Gravity.CENTER }
            t.background = Ui.pressable(Ui.round(0, 20f, Ui.STROKE, 1.2f), 20f)
            t.isClickable = true
            t.tap { setSeconds(sec) }
            presets.addView(t, LinearLayout.LayoutParams(0, Ui.u(40), 1f).apply { if (k > 0) leftMargin = Ui.u(8) })
        }
        left.addView(presets, Ui.lp(Ui.MATCH, Ui.WRAP, t = 12))
        startBtn = Ui.button(c, tr("Démarrer un minuteur"), Ui.Style.PRIMARY, Icon.Kind.PLAY, height = 64, textSize = 20f) { startNew() }
        left.addView(startBtn, Ui.lp(Ui.MATCH, Ui.WRAP, t = 12))
        root.addView(left, LinearLayout.LayoutParams(0, Ui.MATCH, 1f).apply { rightMargin = Ui.u(16) })

        // Minuteurs en cours
        val right = Ui.vertical(c)
        right.background = Ui.round(Ui.SURFACE, 24f)
        Ui.lift(right)
        right.setPadding(Ui.u(16), Ui.u(14), Ui.u(16), Ui.u(14))
        val head = Ui.horizontal(c)
        head.addView(Ui.label(c, tr("Vos minuteurs"), Ui.TEXT2, 12.5f), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        count = Ui.label(c, "", Ui.TEXT3, 12.5f)
        head.addView(count)
        right.addView(head, Ui.lp(Ui.MATCH, Ui.WRAP, b = 8))
        list = Ui.vertical(c)
        right.addView(Ui.scroll(c, list), LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
        empty = Ui.text(c, tr("Aucun minuteur. Choisissez une durée puis démarrez : vous pouvez en lancer plusieurs."), 16f, Ui.TEXT3)
            .apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.2f) }
        list.addView(empty, Ui.lp(Ui.MATCH, Ui.WRAP, t = 40))
        root.addView(right, LinearLayout.LayoutParams(Ui.u(400), Ui.MATCH))
        refreshSetting()
        return root
    }

    // ------------------------------------------------------------------ réglage

    private fun setSeconds(sec: Int) {
        seconds = sec.coerceIn(0, MAX_SECONDS)
        Timers.lastSeconds = seconds
        refreshSetting()
    }

    /** Minutes une à une ; secondes de 5 en 5, avec report sur les minutes. */
    private fun change(card: Int, dir: Int) {
        selected = card
        setSeconds(seconds + dir * if (card == 0) 60 else 5)
    }

    private fun refreshSetting() {
        minCard.set((seconds / 60).toString(), "min")
        secCard.set(String.format("%02d", seconds % 60), "s")
        minCard.select(selected == 0)
        secCard.select(selected == 1)
        Ui.setButtonEnabled(startBtn, seconds > 0 && !Timers.set.full)
    }

    private fun startNew() {
        if (Timers.set.full) {
            a.toast(tr("%d minuteurs au plus", KitchenTimers.MAX), Ui.WARN)
            return
        }
        if (seconds <= 0) {
            a.toast(tr("Choisissez d'abord une durée"), Ui.WARN)
            return
        }
        Timers.set.add(seconds * 1000L)
        Timers.changed()
    }

    // ------------------------------------------------------------------ liste

    private inner class Row(val id: Int) {
        val view = Ui.vertical(c)
        val name = Ui.ellipsize(Ui.text(c, "", 15f, Ui.TEXT2, Ui.MEDIUM))
        val state = Ui.label(c, "", Ui.TEXT3, 11.5f)
        val time = Ui.text(c, "", 40f, Ui.TEXT, Ui.LIGHT).apply { includeFontPadding = false }
        val bar = ProgressLine(c)
        val toggle: LinearLayout
        val reset: LinearLayout
        val stop: LinearLayout

        init {
            view.setPadding(Ui.u(14), Ui.u(10), Ui.u(10), Ui.u(12))
            val top = Ui.horizontal(c)
            top.addView(name, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
            top.addView(state)
            view.addView(top)
            val mid = Ui.horizontal(c)
            mid.addView(time, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
            toggle = Ui.button(c, "", Ui.Style.COOL, Icon.Kind.PAUSE, height = 48) { Timers.set.toggle(id); Timers.changed() }
            reset = Ui.button(c, "", Ui.Style.GHOST, Icon.Kind.SYNC, height = 48) { Timers.set.reset(id); Timers.changed() }
            stop = Ui.button(c, tr("Arrêter"), Ui.Style.PRIMARY, Icon.Kind.CHECK, height = 48) { a.stopRinging() }
            val remove = Ui.button(c, "", Ui.Style.GHOST, Icon.Kind.CLOSE, height = 48) { Timers.set.remove(id); Timers.changed() }
            toggle.contentDescription = tr("Démarrer ou mettre en pause")
            reset.contentDescription = tr("Remettre à zéro")
            remove.contentDescription = tr("Retirer")
            mid.addView(toggle, Ui.lp(Ui.WRAP, Ui.WRAP, l = 6))
            mid.addView(reset, Ui.lp(Ui.WRAP, Ui.WRAP, l = 6))
            mid.addView(stop, Ui.lp(Ui.WRAP, Ui.WRAP, l = 6))
            mid.addView(remove, Ui.lp(Ui.WRAP, Ui.WRAP, l = 6))
            view.addView(mid, Ui.lp(t = 4))
            view.addView(bar, Ui.lp(Ui.MATCH, Ui.u(5), t = 8))
        }

        fun update(t: KitchenTimers.Timer, now: Long) {
            name.text = tr("Minuteur %d", t.number) + " · " + Ui.duration((t.durationMs / 1000).toInt())
            val ringing = t.state == State.RINGING
            time.text = Ui.clock(t.remainingMs(now))
            time.setTextColor(when (t.state) {
                State.RINGING -> Ui.WARN
                State.PAUSED, State.READY -> Ui.TEXT2
                else -> Ui.TEXT
            })
            state.text = when (t.state) {
                State.RUNNING -> tr("En cours")
                State.PAUSED -> tr("En pause")
                State.RINGING -> tr("Terminé")
                State.READY -> tr("Prêt")
            }
            state.setTextColor(if (ringing) Ui.WARN else Ui.TEXT3)
            bar.progress = t.progress(now)
            bar.color = if (ringing) Ui.WARN else Ui.COOL
            Ui.buttonIcon(toggle)?.set(if (t.state == State.RUNNING) Icon.Kind.PAUSE else Icon.Kind.PLAY)
            toggle.visibility = if (ringing) View.GONE else View.VISIBLE
            reset.visibility = if (ringing || t.state == State.READY) View.GONE else View.VISIBLE
            stop.visibility = if (ringing) View.VISIBLE else View.GONE
            view.background = Ui.round(if (ringing) Ui.WARN_SOFT else Ui.SURFACE2, 18f)
        }
    }

    private fun refreshList() {
        val timers = Timers.set.timers
        val now = Timers.set.now
        val ids = timers.map { it.id }
        if (ids != rows.keys.toList()) {
            for (id in rows.keys.toList()) if (id !in ids) list.removeView(rows.remove(id)!!.view)
            for (t in timers) if (t.id !in rows) {
                val r = Row(t.id)
                rows[t.id] = r
                list.addView(r.view, Ui.lp(Ui.MATCH, Ui.WRAP, b = 10))
            }
        }
        for (t in timers) rows[t.id]?.update(t, now)
        empty.visibility = if (timers.isEmpty()) View.VISIBLE else View.GONE
        count.text = if (timers.isEmpty()) "" else "${timers.size} / ${KitchenTimers.MAX}"
        Ui.setButtonEnabled(startBtn, seconds > 0 && !Timers.set.full)
    }

    override fun onShow() {
        seconds = Timers.lastSeconds
        refreshSetting()
        refreshList()
        unsub?.invoke()
        unsub = Timers.listen { refreshList() }
    }

    override fun onHide() {
        unsub?.invoke()
        unsub = null
    }

    override fun onKnob(delta: Int): Boolean {
        change(selected, delta)
        return true
    }

    /** Appui sur la molette : arrête la sonnerie, sinon lance un minuteur de la durée choisie. */
    override fun onKnobPress(): Boolean {
        if (Timers.set.ringing.isNotEmpty()) a.stopRinging() else startNew()
        return true
    }

    companion object {
        private val PRESETS = intArrayOf(60, 3 * 60, 5 * 60, 10 * 60, 15 * 60, 30 * 60)
        /** 5 heures. */
        private const val MAX_SECONDS = 5 * 3600
    }
}
