package app.toque.core.timer

/**
 * Minuteurs de cuisine, indépendants du robot (ni moteur ni chauffe) : plusieurs comptes à rebours
 * à la fois, chacun démarré, mis en pause, remis à zéro ou retiré séparément.
 * [clock] donne l'heure en ms sur une horloge monotone (SystemClock.elapsedRealtime sur le robot) ;
 * rien ne tourne tout seul : [tick] est appelé régulièrement et renvoie les minuteurs qui viennent
 * de finir (ils sonnent jusqu'à [silence]).
 */
class KitchenTimers(private val clock: () -> Long) {
    enum class State { READY, RUNNING, PAUSED, RINGING }

    class Timer internal constructor(val id: Int, val number: Int, val durationMs: Long) {
        var state = State.READY
            internal set
        internal var endAt = 0L
        internal var leftMs = durationMs

        fun remainingMs(now: Long): Long = when (state) {
            State.RUNNING -> maxOf(0L, endAt - now)
            State.RINGING -> 0L
            else -> leftMs
        }

        /** Part écoulée, de 0 à 1. */
        fun progress(now: Long): Float =
            if (durationMs <= 0) 1f else (1f - remainingMs(now).toFloat() / durationMs).coerceIn(0f, 1f)
    }

    private val list = ArrayList<Timer>()
    private var nextId = 1

    val timers: List<Timer> get() = list.toList()
    val now: Long get() = clock()
    val full: Boolean get() = list.size >= MAX
    val anyRunning: Boolean get() = list.any { it.state == State.RUNNING }
    val ringing: List<Timer> get() = list.filter { it.state == State.RINGING }
    /** Minuteurs qui méritent d'être signalés partout : en marche, en pause ou qui sonnent. */
    val active: List<Timer> get() = list.filter { it.state != State.READY }

    /** Minuteur à mettre en avant : celui qui sonne, sinon celui qui finira le premier, sinon un en pause. */
    fun next(): Timer? {
        val t = clock()
        return list.firstOrNull { it.state == State.RINGING }
            ?: list.filter { it.state == State.RUNNING }.minByOrNull { it.remainingMs(t) }
            ?: list.firstOrNull { it.state == State.PAUSED }
    }

    fun get(id: Int): Timer? = list.firstOrNull { it.id == id }

    /** Ajoute un minuteur (démarré tout de suite par défaut) ; null s'il y en a déjà [MAX] ou sans durée. */
    fun add(durationMs: Long, start: Boolean = true): Timer? {
        if (full || durationMs <= 0) return null
        val used = list.map { it.number }.toSet()
        val number = generateSequence(1) { it + 1 }.first { it !in used }
        val t = Timer(nextId++, number, durationMs)
        list += t
        if (start) start(t.id)
        return t
    }

    fun start(id: Int) {
        val t = get(id) ?: return
        when (t.state) {
            State.RUNNING -> return
            State.RINGING -> t.leftMs = t.durationMs
            else -> if (t.leftMs <= 0) t.leftMs = t.durationMs
        }
        t.endAt = clock() + t.leftMs
        t.state = State.RUNNING
    }

    fun pause(id: Int) {
        val t = get(id) ?: return
        if (t.state != State.RUNNING) return
        t.leftMs = t.remainingMs(clock())
        t.state = State.PAUSED
    }

    fun toggle(id: Int) {
        val t = get(id) ?: return
        if (t.state == State.RUNNING) pause(id) else start(id)
    }

    /** Revient à la durée de départ, à l'arrêt. */
    fun reset(id: Int) {
        val t = get(id) ?: return
        t.leftMs = t.durationMs
        t.state = State.READY
    }

    fun remove(id: Int) {
        list.removeAll { it.id == id }
    }

    /** Arrête la sonnerie : les minuteurs qui sonnaient reviennent à leur durée de départ. */
    fun silence(): List<Timer> {
        val r = ringing
        r.forEach { reset(it.id) }
        return r
    }

    /** Fait avancer le temps ; renvoie les minuteurs qui viennent d'arriver à zéro. */
    fun tick(): List<Timer> {
        val t = clock()
        val done = list.filter { it.state == State.RUNNING && t >= it.endAt }
        for (d in done) {
            d.leftMs = 0
            d.state = State.RINGING
        }
        return done
    }

    companion object {
        /** Assez pour une cuisine, assez peu pour tenir à l'écran. */
        const val MAX = 6
    }
}
