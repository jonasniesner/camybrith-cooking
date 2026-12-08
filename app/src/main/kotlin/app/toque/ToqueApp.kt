package app.toque

import android.app.ActivityManager
import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Process
import app.toque.core.i18n.I18n
import app.toque.core.machine.TemperatureTable
import app.toque.machine.MachineClient
import app.toque.recipes.RecipeRepo
import app.toque.recipes.WebEditor
import app.toque.ui.MainActivity
import java.util.Locale

class ToqueApp : Application() {
    lateinit var prefs: Prefs
        private set
    lateinit var log: Logbook
        private set
    /** Enregistreur de séances (données brutes de la base, gestes) : voir [SessionRecorder]. */
    val recorder: SessionRecorder by lazy { SessionRecorder(this) }
    val machine: MachineClient by lazy { MachineClient(this).also { it.recorder = recorder } }
    val recipes: RecipeRepo by lazy { RecipeRepo(this) }
    val homeAssistant: HomeAssistant by lazy { HomeAssistant(this) }
    val kitchenOs: KitchenOsClient by lazy { KitchenOsClient(prefs) }
    /** Dernière anomalie du compilateur repérée (vide si aucune) : affichée par l'interface. */
    @Volatile var compilerProblem = ""
    val compilerWatch: CompilerWatch by lazy { CompilerWatch(log) { what -> compilerProblem = what; compilerListener?.invoke(what) } }
    var compilerListener: ((String) -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        log = Logbook(this)
        TemperatureTable.current = prefs.activeRobot.temperatures
        LanguageFiles.install(this, log)
        I18n.select(I18n.resolve(prefs.language, Locale.getDefault().language).code)
        if (!isMainProcess()) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                log.crash("interface", error)
                val now = System.currentTimeMillis()
                val recent = now - prefs.lastCrashMs < 10_000
                prefs.lastCrashMs = now
                if (recent) throw error // évite une boucle de relances
                // Relance discrète de l'interface ; le processus machine, lui, continue.
                val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val pi = PendingIntent.getActivity(this, 1, intent, PendingIntent.FLAG_ONE_SHOT)
                (getSystemService(Context.ALARM_SERVICE) as AlarmManager).set(AlarmManager.RTC, System.currentTimeMillis() + 800, pi)
                Process.killProcess(Process.myPid())
                System.exit(10)
            } catch (_: Throwable) {
                previous?.uncaughtException(thread, error)
            }
        }
        log.write("interface", "démarrage")
        recorder.event("app_start", "version" to runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull())
        CompileGuard.check(this, log)
        TimeSync.start(this, prefs, log)
        if (prefs.editorEnabled) WebEditor.apply(this)
        homeAssistant.restart()
        // Recettes Kitchen OS à jour à chaque démarrage (en arrière-plan, sans gêner la cuisson).
        if (kitchenOs.configured) kitchenOs.syncRecipes(recipes) { r ->
            r.onFailure { log.write("kitchenos", "recettes : ${it.message}") }
        }
        // Version prudente (tout interprété) : rien à surveiller.
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_VM_SAFE_MODE == 0 && !CompileGuard.compiling) compilerWatch.start()
    }

    /**
     * Pendant la compilation lancée par [CompileGuard] : écran d'attente tout simple, sans le reste
     * de l'interface (son code pourrait être mal compilé d'ici là). Vrai si l'écran d'attente est affiché.
     */
    fun prepare(activity: android.app.Activity): Boolean {
        if (!CompileGuard.compiling) return false
        activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val text = android.widget.TextView(activity).apply {
            text = app.toque.core.i18n.tr("Préparation de l'appli après la mise à jour (une à deux minutes)…")
            textSize = 26f
            setTextColor(android.graphics.Color.WHITE)
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(android.graphics.Color.BLACK)
            setPadding(64, 64, 64, 64)
        }
        activity.setContentView(text)
        return true
    }

    private fun isMainProcess(): Boolean {
        val pid = Process.myPid()
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val name = am.runningAppProcesses?.firstOrNull { it.pid == pid }?.processName ?: return true
        return name == packageName
    }

    companion object {
        fun of(c: Context): ToqueApp = c.applicationContext as ToqueApp
    }
}
