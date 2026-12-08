package app.toque.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.toque.Prefs
import app.toque.Sounds
import app.toque.core.machine.RootShell
import app.toque.core.ring.KnobDebounce
import app.toque.recipes.FileImport
import app.toque.ToqueApp
import app.toque.core.i18n.I18n
import app.toque.core.i18n.tr
import app.toque.core.machine.EventType
import app.toque.core.machine.JobKind
import app.toque.core.machine.JobSpec
import app.toque.core.machine.MachineEvent
import app.toque.core.machine.PauseReason
import app.toque.core.machine.Programs
import app.toque.core.machine.SafetyPolicy
import app.toque.core.machine.Snapshot
import app.toque.core.machine.Verdict
import app.toque.core.ring.RingColour
import app.toque.recipes.LidlSync
import app.toque.recipes.SyncService
import app.toque.update.Updater
import app.toque.ui.screens.HomeScreen
import app.toque.ui.screens.ManualScreen
import app.toque.ui.screens.ProgramsScreen
import app.toque.ui.screens.StockScreen
import app.toque.ui.screens.RecipesScreen
import app.toque.ui.screens.ScaleScreen
import app.toque.ui.screens.SettingsScreen
import app.toque.ui.screens.TimerScreen
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Écran d'accueil du robot (lanceur) : une seule activité, des écrans empilés. */
class MainActivity : Activity() {
    lateinit var app: ToqueApp
        private set
    private lateinit var root: FrameLayout
    private lateinit var content: FrameLayout
    private lateinit var overlay: FrameLayout
    private lateinit var topBar: TopBar
    private lateinit var rail: NavRail
    private lateinit var machineBar: MachineDock
    private val stack = ArrayList<Screen>()
    /** Écrans de base, un par partie de l'appli, gardés pour retrouver leur état. */
    private val roots = HashMap<Section, Screen>()
    private val main = Handler(Looper.getMainLooper())

    // ------------------------------------------------------------------ veille de l'écran
    private lateinit var sleepView: View
    private var lastActivityMs = System.currentTimeMillis()
    private var sleeping = false
    /** Le geste qui réveille l'écran ne doit pas aussi appuyer sur un bouton. */
    private var swallowGesture = false
    private var lastWeightG = Int.MIN_VALUE
    /** Poids en attente de confirmation : un changement ne réveille qu'après deux lectures d'accord. */
    private var pendingWeightG = Int.MIN_VALUE
    private var lastLidOpen: Boolean? = null
    private val sleepCheck = object : Runnable {
        override fun run() {
            val min = prefs.screenSleepMin
            val s = snapshot
            val keepAwake = s.busy || s.faultCode.isNotEmpty() || s.turboActive || Timers.set.ringing.isNotEmpty()
            if (keepAwake) lastActivityMs = System.currentTimeMillis()
            if (!sleeping && min > 0 && System.currentTimeMillis() - lastActivityMs >= min * 60_000L) sleepScreen()
            main.postDelayed(this, 10_000)
        }
    }

    private fun noteActivity() {
        lastActivityMs = System.currentTimeMillis()
    }

    private fun sleepScreen() {
        if (sleeping) return
        sleeping = true
        app.recorder.event("sleep")
        app.log.write("veille", "écran éteint après ${prefs.screenSleepMin} min")
        sleepView.visibility = View.VISIBLE
        sleepView.bringToFront()
        window.attributes = window.attributes.apply { screenBrightness = 0f }
        when (prefs.knobStandby) {
            "veilleuse" -> KnobLight.start(KnobLight.NIGHT_LEVEL)
            "eteint" -> KnobLight.start(0)
        }
    }

    /** Dernière raison qui a empêché ou interrompu la veille, notée au journal une fois par minute. */
    private var lastWakeLog = 0L

    fun wakeScreen(why: String = "toucher") {
        noteActivity()
        val now = System.currentTimeMillis()
        if (sleeping || now - lastWakeLog > 60_000) {
            lastWakeLog = now
            app.log.write("veille", if (sleeping) "réveil : $why" else "activité : $why")
        }
        if (!sleeping) return
        app.recorder.event("wake", "why" to why)
        sleeping = false
        sleepView.visibility = View.GONE
        KnobLight.stop()
        window.attributes = window.attributes.apply {
            screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
    }

    /**
     * Code couleur de l'anneau de la molette : rouge (problème), orange (pause), vert (à vous :
     * programme terminé, ou recette guidée affichée qui attend un geste), cyan (en cours). Coupé
     * dans les réglages : l'anneau reprend son état d'origine.
     */
    fun refreshKnob(s: Snapshot = snapshot) {
        if (!prefs.knobColours) { KnobLight.show(null); return }
        KnobLight.show(RingColour.of(s, current?.cookWaiting == true))
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (preparing) return super.dispatchTouchEvent(ev)
        if (sleeping && ev.actionMasked == MotionEvent.ACTION_DOWN) {
            wakeScreen()
            swallowGesture = true
        }
        if (swallowGesture) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) swallowGesture = false
            return true
        }
        noteActivity()
        if (ev.actionMasked == MotionEvent.ACTION_UP) {
            try { app.recorder.tap(window.decorView, ev.rawX, ev.rawY, screenName()) } catch (_: Throwable) {}
        }
        return super.dispatchTouchEvent(ev)
    }
    private var unsubscribe: (() -> Unit)? = null
    private var unsubscribeEvents: (() -> Unit)? = null
    lateinit var sounds: Sounds
        private set
    private var toastView: View? = null
    private var lastKnobMs = 0L
    /** Crans parasites de la molette tournée vite (voir [KnobDebounce]). */
    private val knobFilter = KnobDebounce()
    var knobListener: ((KeyEvent) -> Unit)? = null

    val prefs: Prefs get() = app.prefs
    val machine get() = app.machine
    val snapshot: Snapshot get() = app.machine.snapshot

    /** Vrai pendant la compilation de l'appli (voir CompileGuard) : écran d'attente seulement. */
    private var preparing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = ToqueApp.of(this)
        if (app.prepare(this)) {
            preparing = true
            return
        }
        val dm = resources.displayMetrics
        Ui.init(dm.widthPixels, dm.heightPixels)
        Ui.loadFonts(this)
        Ui.apply(Ui.resolve(Ui.Theme.of(prefs.theme)))
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Ui.BG))

        root = FrameLayout(this)
        root.setBackgroundColor(Ui.BG)
        val row = Ui.horizontal(this, Gravity.TOP)
        rail = NavRail(this)
        row.addView(rail, LinearLayout.LayoutParams(Ui.u(90), Ui.MATCH))
        val column = Ui.vertical(this)
        topBar = TopBar(this)
        column.addView(topBar, Ui.lp(Ui.MATCH, Ui.u(74)))
        content = FrameLayout(this)
        column.addView(content, Ui.lp(Ui.MATCH, 0, 1f))
        machineBar = MachineDock(this)
        column.addView(machineBar, Ui.lp(Ui.MATCH, Ui.u(82), l = 16, t = 6, r = 16, b = 14))
        row.addView(column, LinearLayout.LayoutParams(0, Ui.MATCH, 1f))
        root.addView(row, Ui.flp())
        overlay = FrameLayout(this)
        overlay.visibility = View.GONE
        root.addView(overlay, Ui.flp())
        sleepView = View(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            visibility = View.GONE
        }
        root.addView(sleepView, Ui.flp())
        setContentView(root)

        // Recettes déposées dans le dossier d'import (Thermomix…) : importées à l'ouverture, une fois
        // l'écran et le catalogue prêts (l'ouverture passe d'abord).
        main.postDelayed({
            Thread {
                val imp = FileImport(this, app.recipes, app.log)
                if (imp.pending().isNotEmpty()) {
                    val r = imp.run()
                    main.post { toast(r.message, if (r.bad == 0) Ui.OK else Ui.WARN) }
                }
            }.apply { priority = Thread.MIN_PRIORITY }.start()
        }, 4_000)

        KnobLight.log = { m -> app.log.write("molette", m) }
        sounds = Sounds(this, app.log)
        sounds.load()
        Ui.tapSound = { if (prefs.sound && prefs.keySound) sounds.play(Sounds.Kind.TAP) }
        val reopen = reopenSection
        reopenSection = null
        // Animation d'ouverture au lancement de l'appli (pas après un changement de langue ou de thème).
        if (savedInstanceState == null && reopen == null) {
            lateinit var splash: SplashView
            splash = SplashView(this) { main.post { root.removeView(splash) } }
            root.addView(splash, Ui.flp())
            if (prefs.sound && sounds.startupDue(prefs)) {
                // L'animation attend que le son parte (au démarrage du robot, le préparer peut prendre
                // un moment), au plus 1,5 s : les deux commencent ensemble.
                var started = false
                val go = Runnable {
                    if (!started) {
                        started = true
                        splash.start()
                    }
                }
                sounds.play(Sounds.Kind.STARTUP) { main.post(go) }
                main.postDelayed(go, 1500)
            } else splash.start()
        }

        Timers.onFinished = timerHook
        if (Timers.set.ringing.isNotEmpty()) main.post { onTimersFinished(Timers.set.ringing) }
        app.machine.connect()
        // Le pilote moteur est une appli à part : prévenir s'il manque ou n'est pas de la même version.
        main.postDelayed({
            when {
                app.machine.pilotMissing -> toast(tr("Pilote moteur absent : installez Camybrith-pilote.apk avec l'appli"), Ui.DANGER)
                app.machine.pilotMismatch -> toast(tr("Pilote moteur d'une autre version : réinstallez les deux applis ensemble"), Ui.WARN)
            }
        }, 4_000)
        app.recipes.load()
        // Temps jusqu'au catalogue prêt, pour comparer les versions rapide et prudente.
        val t0 = android.os.SystemClock.uptimeMillis()
        var unsub: (() -> Unit)? = null
        unsub = app.recipes.onChange {
            if (app.recipes.loaded) {
                app.log.write("interface", "catalogue prêt en ${android.os.SystemClock.uptimeMillis() - t0} ms (${if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_VM_SAFE_MODE != 0) "prudente" else "rapide"})")
                unsub?.invoke()
            }
        }
        // Sentinelle du compilateur : au moindre écart, on prévient (voir CompilerWatch).
        app.compilerListener = { what -> main.post { toast(tr("Anomalie du compilateur détectée : installez la version prudente (%s)", what.take(60)), Ui.DANGER) } }
        if (app.compilerProblem.isNotEmpty()) app.compilerListener?.invoke(app.compilerProblem)
        // Programmation de la synchro : après l'ouverture, rien ne presse.
        main.postDelayed({ SyncService.schedule(this) }, 6_000)

        // Nouvelle version sur GitHub ? Vérifiée au plus toutes les 6 heures, jamais pendant un
        // programme ; on le signale seulement, l'installation se lance depuis Réglages › Mises à jour.
        main.postDelayed({
            if (snapshot.busy || System.currentTimeMillis() - prefs.lastUpdateCheck < 6 * 3_600_000L) return@postDelayed
            prefs.lastUpdateCheck = System.currentTimeMillis()
            Thread {
                try {
                    val u = Updater(this)
                    val r = u.latest()
                    if (u.isNewer(r)) main.post {
                        toast(tr("Nouvelle version disponible : %s", r.version) + " · " + tr("Réglages") + " › " + tr("Mises à jour"), Ui.OK)
                    }
                } catch (_: Exception) {
                }
            }.apply { priority = Thread.MIN_PRIORITY }.start()
        }, 20_000)
        open(reopen ?: Section.HOME)
    }

    /** Applique la langue choisie dans les réglages : l'interface est reconstruite, on revient aux réglages. */
    fun applyLanguage() {
        I18n.select(I18n.resolve(prefs.language, Locale.getDefault().language).code)
        reopenSection = Section.SETTINGS
        recreate()
    }

    /** Applique le thème choisi : l'interface est reconstruite, on revient aux réglages. */
    fun applyTheme() = rebuildFromSettings()

    /** Reconstruit l'interface (thème, entrées de la barre de navigation) et revient aux réglages. */
    fun rebuildFromSettings() {
        reopenSection = Section.SETTINGS
        recreate()
    }

    /** Thème automatique : bascule clair / sombre à l'heure dite, seulement sur un écran de base et au repos. */
    private val themeCheck = object : Runnable {
        override fun run() {
            main.postDelayed(this, 30_000)
            if (Ui.Theme.of(prefs.theme) != Ui.Theme.AUTO) return
            if (Ui.resolve(Ui.Theme.AUTO) == Ui.theme) return
            if (stack.size != 1 || snapshot.busy || overlay.visibility == View.VISIBLE) return
            reopenSection = stack.first().section
            recreate()
        }
    }

    override fun onStart() {
        if (preparing) { super.onStart(); return }
        super.onStart()
        unsubscribe = app.machine.onSnapshot { s -> dispatchSnapshot(s) }
        unsubscribeEvents = app.machine.onEvent { e -> onMachineEvent(e) }
        main.removeCallbacks(themeCheck)
        main.postDelayed(themeCheck, 30_000)
        noteActivity()
        main.removeCallbacks(sleepCheck)
        main.postDelayed(sleepCheck, 10_000)
        refreshKnob()
    }

    private fun dispatchSnapshot(s: Snapshot) {
        // Quelqu'un pèse, ouvre le couvercle, ou une cuisson tourne : ce n'est pas l'inactivité.
        // La balance bouge de quelques grammes au repos : seul un vrai ajout ou retrait compte.
        // Un changement n'est réel que confirmé par la lecture suivante : un pic d'un instant (trame
        // parasite, issue #2) ne réveille jamais l'écran, même si sa valeur a l'air réaliste.
        val w = s.weightG
        var weighing = false
        when {
            lastWeightG == Int.MIN_VALUE -> lastWeightG = w
            kotlin.math.abs(w - lastWeightG) >= WAKE_WEIGHT_G -> {
                if (pendingWeightG != Int.MIN_VALUE && kotlin.math.abs(w - pendingWeightG) < WAKE_WEIGHT_G) {
                    weighing = true
                    lastWeightG = w
                    pendingWeightG = Int.MIN_VALUE
                } else {
                    pendingWeightG = w // à confirmer par la lecture suivante
                }
            }
            else -> {
                // Retour près du poids de référence : le changement n'a pas tenu.
                pendingWeightG = Int.MIN_VALUE
                lastWeightG = w
            }
        }
        val lid = lastLidOpen != null && lastLidOpen != s.lidOpen
        lastLidOpen = s.lidOpen
        when {
            s.busy -> wakeScreen("cuisson en cours")
            s.faultCode.isNotEmpty() -> wakeScreen("alerte ${s.faultCode}")
            lid -> wakeScreen("couvercle")
            weighing -> wakeScreen("balance")
        }
        refreshKnob(s)
        topBar.update(s)
        machineBar.update(s)
        stack.lastOrNull()?.onSnapshot(s)
    }

    override fun onResume() {
        if (preparing) { super.onResume(); return }
        super.onResume()
        immersive()
        prefs.returnBubble = false
        ReturnBubble.stop(this)
        if (prefs.vendorSession) endVendorSession()
        if (!app.machine.connected) app.machine.connect()
    }

    override fun onStop() {
        if (preparing) { super.onStop(); return }
        unsubscribe?.invoke()
        unsubscribeEvents?.invoke()
        main.removeCallbacks(themeCheck)
        main.removeCallbacks(sleepCheck)
        wakeScreen("appli en arrière-plan")
        app.recorder.event("app_background")
        app.recorder.flush()
        KnobLight.release()
        super.onStop()
    }

    override fun onDestroy() {
        if (preparing) { super.onDestroy(); return }
        Ui.tapSound = {}
        if (Timers.onFinished === timerHook) Timers.onFinished = null
        main.removeCallbacks(ringLoop)
        sounds.release()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (preparing) return
        if (hasFocus) immersive()
    }

    @Suppress("DEPRECATION")
    private fun immersive() {
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN)
    }

    // ------------------------------------------------------------------ navigation

    val current: Screen? get() = stack.lastOrNull()
    val depth: Int get() = stack.size

    /** Ouvre une partie de l'appli depuis la barre de navigation (la pile repart de son écran de base). */
    fun open(section: Section) {
        val top = stack.lastOrNull()
        if (top != null && stack.size == 1 && top.section == section) return
        if (top != null && !top.canLeave()) return
        hideKeyboard()
        closeOverlay()
        top?.onHide()
        stack.clear()
        val root = roots.getOrPut(section) {
            when (section) {
                Section.HOME -> HomeScreen(this)
                Section.RECIPES -> RecipesScreen(this)
                Section.MANUAL -> ManualScreen(this)
                Section.PROGRAMS -> ProgramsScreen(this)
                Section.SCALE -> ScaleScreen(this)
                Section.TIMERS -> TimerScreen(this)
                Section.STOCK -> StockScreen(this)
                Section.SETTINGS -> SettingsScreen(this)
            }
        }
        stack += root
        show(root)
    }

    /** Écran de base d'une partie (créé au besoin). */
    fun root(section: Section): Screen? = roots[section]

    fun push(s: Screen) {
        hideKeyboard()
        stack.lastOrNull()?.onHide()
        stack += s
        show(s)
    }

    /** Remplace l'écran courant (pas de retour vers lui). */
    fun replace(s: Screen) {
        hideKeyboard()
        stack.removeLastOrNull()?.onHide()
        stack += s
        show(s)
    }

    fun back() {
        if (stack.size <= 1) return
        val top = stack.last()
        if (!top.canLeave()) return
        hideKeyboard()
        top.onHide()
        stack.removeAt(stack.size - 1)
        show(stack.last())
    }

    fun home() = open(Section.HOME)

    private fun show(s: Screen) {
        content.removeAllViews()
        val v = s.view
        (v.parent as? FrameLayout)?.removeView(v)
        content.addView(v, Ui.flp())
        topBar.visibility = if (s.showTopBar) View.VISIBLE else View.GONE
        topBar.setTitle(s.title, s.subtitle, stack.size > 1)
        rail.select(stack.firstOrNull()?.section)
        app.recorder.cooking = s is app.toque.ui.screens.CookScreen
        app.recorder.event("screen", "screen" to s.javaClass.simpleName, "title" to s.title, "sub" to s.subtitle.ifEmpty { null }, "depth" to stack.size)
        s.onShow()
        s.onSnapshot(snapshot)
    }

    fun refreshTitle() {
        current?.let {
            topBar.setTitle(it.title, it.subtitle, stack.size > 1)
            app.recorder.event("title", "screen" to it.javaClass.simpleName, "title" to it.title, "sub" to it.subtitle.ifEmpty { null })
        }
    }

    override fun onBackPressed() {
        if (preparing) return
        if (overlay.visibility == View.VISIBLE) {
            if (Timers.set.ringing.isNotEmpty()) stopRinging() else closeOverlay()
            return
        }
        back()
    }

    // ------------------------------------------------------------------ bouton rotatif

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (preparing) return super.dispatchKeyEvent(event)
        if (sleeping) {
            if (event.action == KeyEvent.ACTION_DOWN) wakeScreen("molette")
            return true
        }
        noteActivity()
        if (event.action == KeyEvent.ACTION_DOWN) app.recorder.event("key", "code" to event.keyCode, "screen" to screenName())
        // Un minuteur sonne : l'appui sur la molette l'arrête, où que l'on soit.
        if (Timers.set.ringing.isNotEmpty() && event.action == KeyEvent.ACTION_DOWN && isKnobPress(event.keyCode)) {
            stopRinging()
            return true
        }
        knobListener?.let { l ->
            if (event.action == KeyEvent.ACTION_DOWN) l(event)
            return true
        }
        if (event.action == KeyEvent.ACTION_DOWN && overlay.visibility != View.VISIBLE) {
            val k = event.keyCode
            val left = prefs.knobLeft.let { if (it >= 0) it == k else k == KeyEvent.KEYCODE_DPAD_LEFT }
            val right = prefs.knobRight.let { if (it >= 0) it == k else k == KeyEvent.KEYCODE_DPAD_RIGHT }
            val press = isKnobPress(k)
            val s = current
            if (s != null && currentFocus !is android.widget.EditText) {
                if (left || right) {
                    val steps = knobFilter.feed(if (right) 1 else -1, event.eventTime)
                    if (steps == 0) return true
                    var handled = false
                    repeat(kotlin.math.abs(steps)) { handled = s.onKnob(if (steps > 0) 1 else -1) || handled }
                    if (handled) return true
                }
                if (press && s.onKnobPress()) return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (preparing) return super.dispatchGenericMotionEvent(event)
        if (sleeping) {
            if (event.action == MotionEvent.ACTION_SCROLL) wakeScreen("molette")
            return true
        }
        noteActivity()
        if (event.action == MotionEvent.ACTION_SCROLL) {
            // Encodeur rotatif (AXIS_SCROLL) ou molette (AXIS_VSCROLL)
            val v = event.getAxisValue(AXIS_SCROLL).let { if (it == 0f) -event.getAxisValue(MotionEvent.AXIS_VSCROLL) else it }
            val now = System.currentTimeMillis()
            if (v != 0f && now - lastKnobMs > 40) {
                lastKnobMs = now
                app.recorder.event("knob", "d" to if (v > 0) 1 else -1, "screen" to screenName())
                if (current?.onKnob(if (v > 0) 1 else -1) == true) return true
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    private fun isKnobPress(k: Int): Boolean = prefs.knobPress.let {
        if (it >= 0) it == k else k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER
    }

    // ------------------------------------------------------------------ minuteurs de cuisine

    /**
     * Ouvre l'écran des minuteurs par-dessus l'écran courant (pastille du haut, sonnerie) : le retour
     * ramène où l'on était, une recette guidée par exemple. La barre de navigation, elle, ouvre la partie.
     */
    fun openTimers() {
        if (current is TimerScreen) return
        closeOverlay()
        push(TimerScreen(this))
    }

    private val timerHook: (List<app.toque.core.timer.KitchenTimers.Timer>) -> Unit = { done -> onTimersFinished(done) }
    private var ringCount = 0
    /** Sonnerie répétée tant qu'un minuteur sonne, au plus [RING_MAX] fois (l'écran reste affiché). */
    private val ringLoop = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            if (Timers.set.ringing.isEmpty() || ringCount >= RING_MAX) return
            ringCount++
            sound(Sounds.Kind.END)
            main.postDelayed(this, RING_EVERY_MS)
        }
    }

    private fun onTimersFinished(done: List<app.toque.core.timer.KitchenTimers.Timer>) {
        wakeScreen("minuteur")
        app.log.write("minuteur", done.joinToString { "n°${it.number} (${Ui.duration((it.durationMs / 1000).toInt())})" } + " terminé")
        ringCount = 0
        ringLoop.run()
        val ringing = Timers.set.ringing
        val card = Ui.vertical(this)
        card.background = Ui.round(Ui.SURFACE, 26f)
        card.setPadding(Ui.u(28), Ui.u(24), Ui.u(28), Ui.u(22))
        val head = Ui.horizontal(this)
        head.addView(Ui.badge(this, Icon.Kind.TIMER, Ui.WARN, Ui.WARN_SOFT, 44),
            LinearLayout.LayoutParams(Ui.u(44), Ui.u(44)).apply { rightMargin = Ui.u(14) })
        head.addView(Ui.title(this, if (ringing.size > 1) tr("Minuteurs terminés") else tr("Minuteur terminé"), 25f),
            LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        card.addView(head)
        val names = ringing.joinToString("\n") { tr("Minuteur %d", it.number) + " · " + Ui.duration((it.durationMs / 1000).toInt()) }
        card.addView(Ui.text(this, names, 19f, Ui.TEXT, Ui.MEDIUM).apply { setLineSpacing(0f, 1.25f) }, Ui.lp(t = 14, b = 22))
        val row = Ui.horizontal(this, Gravity.END or Gravity.CENTER_VERTICAL)
        if (current !is TimerScreen) row.addView(Ui.button(this, tr("Minuteurs"), Ui.Style.GHOST, height = 56) { stopRinging(); openTimers() })
        row.addView(Ui.spacer(this, w = 12))
        row.addView(Ui.button(this, tr("Arrêter"), Ui.Style.PRIMARY, Icon.Kind.CHECK, height = 56, textSize = 19f) { stopRinging() })
        card.addView(row)
        showOverlay(card, 560, dismissOnScrim = false)
    }

    /** Arrête la sonnerie : les minuteurs finis reviennent à leur durée, prêts à resservir. */
    fun stopRinging() {
        main.removeCallbacks(ringLoop)
        Timers.set.silence()
        Timers.changed()
        closeOverlay()
    }

    // ------------------------------------------------------------------ évènements machine

    private fun onMachineEvent(e: MachineEvent) {
        // Seuls les évènements qui demandent un regard rallument l'écran ; l'état de la liaison
        // (qui peut changer tout seul, robot au repos) ne compte pas comme une activité.
        if (e.type !in QUIET_EVENTS) wakeScreen(e.type.name)
        current?.onEvent(e)
        when (e.type) {
            EventType.JOB_STARTED -> sound(Sounds.Kind.START)
            EventType.PREHEAT_DONE -> {
                sound(Sounds.Kind.WEIGH_OK)
                if (snapshot.kind == JobKind.STEAM) {
                    infoDialog(
                        tr("Prêt pour la cuisson vapeur"),
                        tr("Le préchauffage est terminé, prêt pour la cuisson vapeur."),
                        icon = Icon.Kind.STEAM,
                    )
                } else {
                    toast(tr("Préchauffage terminé"), Ui.OK)
                }
            }
            EventType.JOB_FINISHED -> sound(Sounds.Kind.END)
            EventType.FAULT -> { sound(Sounds.Kind.ALERT); toast(e.message, Ui.DANGER) }
            EventType.LID_OPENED -> if (snapshot.busy || snapshot.state != null) toast(tr("Couvercle ouvert : pause"), Ui.WARN)
            EventType.JOB_PAUSED -> if (e.message != PauseReason.USER.label) { sound(Sounds.Kind.PAUSE); toast(e.message, Ui.WARN) }
            EventType.TURBO_END -> toast(e.message, Ui.TEXT2)
            else -> Unit
        }
    }

    /** Son court de la pesée : cible atteinte, ou dépassée. */
    fun beep(ok: Boolean) = sound(if (ok) Sounds.Kind.WEIGH_OK else Sounds.Kind.WEIGH_OVER)

    fun sound(kind: Sounds.Kind) {
        if (prefs.sound) sounds.play(kind)
    }

    // ------------------------------------------------------------------ dialogues et messages

    fun toast(message: String, color: Int = Ui.TEXT) {
        app.recorder.event("toast", "msg" to message)
        toastView?.let { root.removeView(it) }
        val t = Ui.horizontal(this, Gravity.CENTER_VERTICAL)
        t.setPadding(Ui.u(20), Ui.u(13), Ui.u(24), Ui.u(13))
        t.background = Ui.round(Ui.DOCK, 30f)
        t.elevation = Ui.uf(12f)
        val dotColor = when (color) {
            Ui.WARN -> MachineDock.DOCK_WARN
            Ui.DANGER -> MachineDock.DOCK_DANGER
            Ui.OK -> MachineDock.DOCK_OK
            else -> 0
        }
        if (dotColor != 0) t.addView(View(this).apply { background = Ui.round(dotColor, 5f) },
            LinearLayout.LayoutParams(Ui.u(10), Ui.u(10)).apply { rightMargin = Ui.u(12) })
        t.addView(Ui.text(this, message, 17f, Ui.DOCK_TEXT, Ui.MEDIUM).apply { maxWidth = Ui.u(700) })
        val lp = Ui.flp(Ui.WRAP, Ui.WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        lp.bottomMargin = Ui.u(if (machineBar.visibility == View.VISIBLE) 112 else 28)
        lp.leftMargin = Ui.u(90)
        root.addView(t, lp)
        toastView = t
        t.alpha = 0f
        t.animate().alpha(1f).setDuration(150).start()
        main.postDelayed({
            if (toastView === t) {
                t.animate().alpha(0f).setDuration(200).withEndAction { root.removeView(t); if (toastView === t) toastView = null }.start()
            }
        }, 3_200)
    }

    private fun screenName(): String = current?.javaClass?.simpleName ?: ""

    fun refusal(v: Verdict) {
        if (!v.ok) toast(v.message, Ui.WARN)
    }

    /** Affiche une carte modale au centre de l'écran. */
    fun showOverlay(card: View, width: Int = 600, dismissOnScrim: Boolean = true) {
        hideKeyboard()
        overlay.removeAllViews()
        overlay.setBackgroundColor(Ui.SCRIM)
        overlay.isClickable = true
        overlay.setOnClickListener { if (dismissOnScrim) closeOverlay() }
        card.isClickable = true
        card.elevation = Ui.uf(16f)
        overlay.addView(card, Ui.flp(Ui.u(width), Ui.WRAP, Gravity.CENTER))
        overlay.visibility = View.VISIBLE
        overlay.alpha = 0f
        overlay.animate().alpha(1f).setDuration(120).start()
    }

    fun closeOverlay() {
        overlay.visibility = View.GONE
        overlay.removeAllViews()
    }

    val overlayShown: Boolean get() = overlay.visibility == View.VISIBLE

    /** Dialogue de confirmation. */
    fun confirm(title: String, message: String, yes: String, no: String = tr("Annuler"),
                danger: Boolean = false, icon: Icon.Kind = Icon.Kind.WARNING, onYes: () -> Unit) {
        app.recorder.event("dialog", "title" to title, "msg" to message.take(200))
        val card = Ui.vertical(this)
        card.background = Ui.round(Ui.SURFACE, 26f)
        card.setPadding(Ui.u(28), Ui.u(24), Ui.u(28), Ui.u(22))
        val head = Ui.horizontal(this)
        head.addView(Ui.badge(this, icon, if (danger) Ui.DANGER else Ui.ACCENT, if (danger) Ui.DANGER_SOFT else Ui.ACCENT_SOFT, 44),
            LinearLayout.LayoutParams(Ui.u(44), Ui.u(44)).apply { rightMargin = Ui.u(14) })
        head.addView(Ui.title(this, title, 25f), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        card.addView(head)
        card.addView(Ui.text(this, message, 17f, Ui.TEXT2).apply { setLineSpacing(0f, 1.22f) }, Ui.lp(t = 14, b = 22))
        val row = Ui.horizontal(this, Gravity.END or Gravity.CENTER_VERTICAL)
        row.addView(Ui.button(this, no, Ui.Style.GHOST, height = 52) { closeOverlay() })
        row.addView(Ui.spacer(this, w = 12))
        row.addView(Ui.button(this, yes, if (danger) Ui.Style.DANGER else Ui.Style.PRIMARY, height = 52) {
            closeOverlay()
            onYes()
        })
        card.addView(row)
        showOverlay(card, 620)
    }

    /** Dialogue d'information (un seul bouton OK). */
    fun infoDialog(title: String, message: String, ok: String = "OK", icon: Icon.Kind = Icon.Kind.STEAM) {
        app.recorder.event("dialog", "title" to title, "msg" to message.take(200))
        val card = Ui.vertical(this)
        card.background = Ui.round(Ui.SURFACE, 26f)
        card.setPadding(Ui.u(28), Ui.u(24), Ui.u(28), Ui.u(22))
        val head = Ui.horizontal(this)
        head.addView(Ui.badge(this, icon, Ui.ACCENT, Ui.ACCENT_SOFT, 44),
            LinearLayout.LayoutParams(Ui.u(44), Ui.u(44)).apply { rightMargin = Ui.u(14) })
        head.addView(Ui.title(this, title, 25f), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        card.addView(head)
        card.addView(Ui.text(this, message, 17f, Ui.TEXT2).apply { setLineSpacing(0f, 1.22f) }, Ui.lp(t = 14, b = 22))
        val row = Ui.horizontal(this, Gravity.END or Gravity.CENTER_VERTICAL)
        row.addView(Ui.button(this, ok, Ui.Style.PRIMARY, Icon.Kind.CHECK, height = 52) { closeOverlay() })
        card.addView(row)
        showOverlay(card, 620)
    }

    /** Choix de préchauffage avant la cuisson vapeur (identique au Monsieur Cuisine Smart). */
    private fun askSteamPreheat(spec: JobSpec, onHotConfirmed: () -> Unit, done: (Verdict) -> Unit) {
        val card = Ui.vertical(this)
        card.background = Ui.round(Ui.SURFACE, 26f)
        card.setPadding(Ui.u(28), Ui.u(24), Ui.u(28), Ui.u(24))
        val head = Ui.horizontal(this)
        head.addView(Ui.badge(this, Icon.Kind.STEAM, Ui.ACCENT, Ui.ACCENT_SOFT, 44),
            LinearLayout.LayoutParams(Ui.u(44), Ui.u(44)).apply { rightMargin = Ui.u(14) })
        head.addView(Ui.title(this, tr("Préchauffer d'abord ?"), 25f), LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        val close = FrameLayout(this)
        close.background = Ui.pressable(Ui.round(Ui.SURFACE2, 21f), 21f)
        close.addView(Icon(this, Icon.Kind.CLOSE, Ui.TEXT).apply { strokeWidth = 2.2f }, Ui.flp(Ui.u(18), Ui.u(18), Gravity.CENTER))
        close.isClickable = true
        close.contentDescription = tr("Fermer")
        close.tap { closeOverlay() }
        head.addView(close, LinearLayout.LayoutParams(Ui.u(42), Ui.u(42)))
        card.addView(head)
        card.addView(Ui.text(this, tr("Voulez-vous d'abord préchauffer votre bol ?"), 17f, Ui.TEXT2)
            .apply { setLineSpacing(0f, 1.22f) }, Ui.lp(t = 14, b = 22))
        card.addView(Ui.button(this, tr("Oui, préchauffer"), Ui.Style.PRIMARY, Icon.Kind.STEAM, height = 56, textSize = 18f) {
            closeOverlay()
            launchJob(spec.copy(preheat = true, preheatDurationMs = Programs.STEAM_PREHEAT_MS), onHotConfirmed, done)
        }, Ui.lp(Ui.MATCH, Ui.WRAP))
        card.addView(Ui.button(this, tr("Non, sans préchauffer"), Ui.Style.SECONDARY, Icon.Kind.PLAY, height = 56, textSize = 18f) {
            closeOverlay()
            launchJob(spec.copy(preheat = false, preheatDurationMs = 0L), onHotConfirmed, done)
        }, Ui.lp(Ui.MATCH, Ui.WRAP, t = 12))
        showOverlay(card, 600)
    }

    /**
     * Démarre un programme ; pour la vapeur, demande d'abord s'il faut préchauffer (comme le
     * Monsieur Cuisine Smart) ; si le contenu est chaud, demande la confirmation de mixage.
     */
    fun startJob(spec: JobSpec, onHotConfirmed: () -> Unit = {}, done: (Verdict) -> Unit = {}) {
        if (spec.kind == JobKind.STEAM && spec.smartProgram.isEmpty() && !spec.preheat) {
            askSteamPreheat(spec, onHotConfirmed, done)
            return
        }
        launchJob(spec, onHotConfirmed, done)
    }

    private fun launchJob(spec: JobSpec, onHotConfirmed: () -> Unit, done: (Verdict) -> Unit) {
        machine.start(spec) { v ->
            if (!v.ok && v.has(SafetyPolicy.HOT_BLEND) && v.violations.size == 1) {
                confirm(
                    tr("Contenu chaud"),
                    tr("Le bol est à %d °C. Mixer chaud peut provoquer des projections.\n\n" +
                        "Vérifiez que le couvercle est verrouillé, que le gobelet est en place et que le bol n'est pas trop rempli.", snapshot.actualTempC) +
                        if (prefs.hotRamp) " " + tr("La vitesse montera progressivement.") else "",
                    tr("Mixer quand même"), icon = Icon.Kind.THERMO,
                ) {
                    onHotConfirmed()
                    machine.start(spec.copy(hotBlendConfirmed = true)) { v2 -> refusal(v2); done(v2) }
                }
            } else {
                refusal(v)
                done(v)
            }
        }
    }

    fun hideKeyboard() {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        currentFocus?.let { imm.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    // ------------------------------------------------------------------ appli d'origine

    /** Retour depuis l'appli d'origine : on la coupe du moteur, on reprend la main, on importe. */
    private fun endVendorSession() {
        prefs.vendorSession = false
        toast(tr("Reprise de la main sur le robot…"))
        Thread {
            val sync = LidlSync(this, prefs, app.recipes, app.log)
            sync.forceStop()
            sync.setVendorHardware(false)
            main.post { machine.resumePort() }
            val r = sync.importNow()
            main.post { toast(r.message, if (r.ok) Ui.OK else Ui.WARN) }
        }.start()
    }

    fun openVendorApp() {
        if (snapshot.busy) {
            toast(tr("Arrêtez d'abord le programme en cours"), Ui.WARN)
            return
        }
        confirm(
            tr("Ouvrir l'appli d'origine"),
            tr("Camybrith Cooking libère le moteur et lance l'appli Monsieur Cuisine d'origine, qui se synchronise avec les serveurs Lidl comme d'habitude.\n\n" +
                "Revenez ensuite à Camybrith Cooking avec le bouton « Retour à Camybrith Cooking » affiché par-dessus (vous pouvez le déplacer) : les recettes seront importées automatiquement."),
            tr("Ouvrir"), icon = Icon.Kind.SYNC,
        ) {
            machine.suspendPort { v ->
                if (!v.ok) { refusal(v); return@suspendPort }
                Thread {
                    // Sans bouton de retour, impossible de revenir à Toque : on n'ouvre pas.
                    if (!ReturnBubble.ensurePermission(this)) {
                        main.post {
                            toast(tr("Impossible d'afficher le bouton « Retour à Camybrith Cooking » (root ?) : ouverture annulée"), Ui.WARN)
                            machine.resumePort()
                        }
                        return@Thread
                    }
                    val sync = LidlSync(this, prefs, app.recipes, app.log)
                    val enabled = sync.setVendorHardware(true)
                    val launch = sync.components().launch
                    main.post {
                        if (!enabled || launch == null) {
                            toast(tr("Appli d'origine indisponible (root ?)"), Ui.WARN)
                            machine.resumePort()
                        } else {
                            prefs.vendorSession = true
                            prefs.returnBubble = true
                            ReturnBubble.start(this)
                            KnobLight.release()
                            startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                    }
                }.start()
            }
        }
    }

    /** Paramètres Android (accès caché), avec le bouton « Retour à Toque » pour en revenir. */
    /** Commandes d'Android, pour se passer de sa barre de navigation (appui long sur l'heure). */
    fun androidCommands() {
        val card = Ui.vertical(this)
        card.background = Ui.round(Ui.BG, 28f)
        card.setPadding(Ui.u(26), Ui.u(20), Ui.u(26), Ui.u(22))
        card.addView(Ui.title(this, tr("Commandes Android"), 25f))
        card.addView(Ui.text(this, tr("Envoyées à Android comme les boutons de sa barre de navigation."), 15f, Ui.TEXT3), Ui.lp(t = 6))
        fun key(code: Int) {
            closeOverlay()
            Thread {
                val r = RootShell.run("input keyevent $code", 5_000)
                if (!r.ok) main.post { toast(tr("Commande refusée (root ?)"), Ui.WARN) }
            }.start()
        }
        val row = Ui.horizontal(this)
        row.addView(Ui.button(this, tr("Retour"), Ui.Style.SECONDARY, Icon.Kind.BACK, height = 60) { key(4) }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { rightMargin = Ui.u(10) })
        row.addView(Ui.button(this, tr("Accueil Android"), Ui.Style.SECONDARY, Icon.Kind.HOME, height = 60) { key(3) }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f).apply { rightMargin = Ui.u(10) })
        row.addView(Ui.button(this, tr("Applis récentes"), Ui.Style.SECONDARY, Icon.Kind.GRID, height = 60) { key(187) }, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
        card.addView(row, Ui.lp(Ui.MATCH, Ui.WRAP, t = 18))
        card.addView(Ui.button(this, tr("Réglages Android"), Ui.Style.GHOST, Icon.Kind.SLIDERS, height = 54) { closeOverlay(); openAndroidSettings() }, Ui.lp(Ui.WRAP, Ui.WRAP, t = 12))
        showOverlay(card, 760)
    }

    fun openAndroidSettings() {
        Thread {
            val ok = ReturnBubble.ensurePermission(this)
            main.post {
                if (!ok) {
                    toast(tr("Impossible d'afficher le bouton « Retour à Camybrith Cooking » (root ?) : ouverture annulée"), Ui.WARN)
                    return@post
                }
                prefs.returnBubble = true
                ReturnBubble.start(this)
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {
                    prefs.returnBubble = false
                    ReturnBubble.stop(this)
                }
            }
        }.start()
    }

    companion object {
        /** Partie à rouvrir après une reconstruction (langue, thème). */
        private var reopenSection: Section? = null

        /** Variation de poids qui compte comme une pesée pour la veille de l'écran. */
        private const val WAKE_WEIGHT_G = 30

        /** Sonnerie d'un minuteur : un son toutes les 3 s, pendant 2 minutes au plus. */
        private const val RING_EVERY_MS = 3_000L
        private const val RING_MAX = 40

        /** Évènements qui ne rallument pas l'écran : rien à regarder. */
        private val QUIET_EVENTS = setOf(EventType.LINK_CHANGED, EventType.FAULT_CLEARED, EventType.PHASE_CHANGED)

        /** Température du bol telle qu'on l'affiche : sur le Smart, la base répond 0 sous 37 °C. */
        fun bowlTemperature(a: MainActivity, s: Snapshot): String =
            if (s.actualTempC < 37 && a.isSmart()) tr("< 37 °C") else "${s.actualTempC} °C"

        /** MotionEvent.AXIS_SCROLL (API 26), valeur fixe pour Android 6. */
        private const val AXIS_SCROLL = 26
        private val clockFormat = SimpleDateFormat("HH:mm", Locale.FRANCE)

        /** Heure affichée ; le fuseau peut changer en cours de route (réglage automatique). */
        fun now(): String {
            clockFormat.timeZone = java.util.TimeZone.getDefault()
            return clockFormat.format(Date())
        }
    }
}
