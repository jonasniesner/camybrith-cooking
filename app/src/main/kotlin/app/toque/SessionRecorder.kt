package app.toque

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import app.toque.core.machine.Snapshot
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Enregistreur de séances : tout ce que l'interface voit de la base (états ~10 par seconde, trames
 * brutes rxHex/txHex comprises), les commandes envoyées et leurs réponses, les écrans, touchers et
 * crans de molette. Une ligne JSON par évènement, un fichier par jour :
 * `/sdcard/Android/data/app.toque/files/sessions/AAAA-MM-JJ.jsonl` (lisible par `adb pull`, sans root).
 *
 * Champs communs : `t` (heure, ms depuis 1970), `k` (genre). Les états machine (`k":"s"`) ne portent
 * que les champs changés depuis la ligne précédente, avec une image complète (`"full":true`) au début
 * de chaque période active et toutes les minutes. Hors activité : une image complète toutes les 5 min.
 *
 * Écrit sur un fil à part ; aucune erreur d'écriture ne remonte à l'interface.
 */
class SessionRecorder(context: Context) {
    private val dir: File = (context.getExternalFilesDir("sessions") ?: File(context.filesDir, "sessions")).apply { mkdirs() }
    private val thread = HandlerThread("sessions").apply { start() }
    private val io = Handler(thread.looper)
    private val day = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
    private var writer: BufferedWriter? = null
    private var writerDay = ""

    // État du fil principal (rappels machine et interface).
    private var last: Map<String, Any>? = null
    private var lastFullMs = 0L
    private var activeUntilMs = 0L
    private var recording = false
    /** Écran de cuisson affiché : on enregistre tout, même base au repos. */
    @Volatile var cooking = false

    init {
        io.post { prune() }
        io.postDelayed(object : Runnable {
            override fun run() {
                try { writer?.flush() } catch (_: Throwable) {}
                io.postDelayed(this, FLUSH_MS)
            }
        }, FLUSH_MS)
    }

    // ------------------------------------------------------------------ évènements

    fun event(kind: String, vararg fields: Pair<String, Any?>) {
        val o = JSONObject()
        o.put("t", System.currentTimeMillis())
        o.put("k", kind)
        for ((k, v) in fields) if (v != null) o.put(k, v)
        write(o)
    }

    fun snapshot(s: Snapshot) {
        val now = System.currentTimeMillis()
        val active = cooking || s.jobActive || s.busy || s.motorOn || s.heaterOn || s.turboActive ||
            s.hasFault || (s.hasSample && s.actualTempC >= ACTIVE_TEMP_C)
        if (active) activeUntilMs = now + TAIL_MS
        val wasRecording = recording
        recording = now < activeUntilMs
        if (recording != wasRecording) event(if (recording) "rec_start" else "rec_stop")
        val m = s.toMap()
        val prev = last
        val full = prev == null || (recording && !wasRecording) || now - lastFullMs >= if (recording) KEYFRAME_MS else IDLE_FULL_MS
        if (!recording && !full) return
        val o = JSONObject()
        o.put("t", now)
        o.put("k", "s")
        if (full) {
            o.put("full", true)
            for ((k, v) in m) o.put(k, v)
            lastFullMs = now
        } else {
            var changed = 0
            for ((k, v) in m) if (prev!![k] != v) { o.put(k, v); changed++ }
            if (changed == 0) return
        }
        last = m
        write(o)
    }

    /** Commande envoyée à la base (nom, paramètres). */
    fun command(what: Int, data: Bundle?) {
        event("cmd", "cmd" to commandName(what), "args" to data?.let { bundleJson(it) })
    }

    fun reply(what: Int, v: app.toque.core.machine.Verdict) {
        event(
            "reply", "cmd" to commandName(what), "ok" to v.ok,
            "codes" to v.violations.joinToString(",") { it.code }.ifEmpty { null }, "msg" to v.message.ifEmpty { null },
        )
    }

    /** Toucher : position et texte de l'élément sous le doigt (bouton, carte…). */
    fun tap(root: View, x: Float, y: Float, screen: String) {
        val hit = findTarget(root, x.toInt(), y.toInt())
        event(
            "tap", "x" to x.toInt(), "y" to y.toInt(), "screen" to screen,
            "label" to hit?.let { label(it) }?.take(120)?.ifEmpty { null },
            "view" to hit?.javaClass?.simpleName,
        )
    }

    // ------------------------------------------------------------------ outils

    private fun write(o: JSONObject) {
        val line = o.toString()
        io.post {
            try {
                val today = day.format(Date())
                if (writer == null || today != writerDay) {
                    writer?.close()
                    writer = BufferedWriter(FileWriter(File(dir, "$today.jsonl"), true), 64 * 1024)
                    writerDay = today
                }
                writer!!.write(line)
                writer!!.write("\n")
            } catch (_: Throwable) {
                writer = null
            }
        }
    }

    /** Vide le tampon tout de suite (appli mise de côté, fin de cuisson). */
    fun flush() = io.post { try { writer?.flush() } catch (_: Throwable) {} }

    private fun prune() {
        val files = dir.listFiles { f -> f.name.endsWith(".jsonl") }?.sortedByDescending { it.name } ?: return
        var total = 0L
        files.forEachIndexed { i, f ->
            total += f.length()
            if (i >= KEEP_DAYS || total > MAX_BYTES) f.delete()
        }
    }

    private fun findTarget(v: View, x: Int, y: Int): View? {
        if (v.visibility != View.VISIBLE) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        if (x < loc[0] || y < loc[1] || x >= loc[0] + v.width || y >= loc[1] + v.height) return null
        if (v is ViewGroup) {
            for (i in v.childCount - 1 downTo 0) {
                val hit = findTarget(v.getChildAt(i), x, y)
                if (hit != null) return hit
            }
        }
        return if (v.isClickable || v is TextView) v else null
    }

    private fun label(v: View): String {
        v.contentDescription?.let { if (it.isNotBlank()) return it.toString() }
        if (v is TextView && v.text.isNotBlank()) return v.text.toString()
        if (v is ViewGroup) {
            val parts = ArrayList<String>()
            fun collect(g: View) {
                if (parts.size >= 4 || g.visibility != View.VISIBLE) return
                if (g is TextView && g.text.isNotBlank()) parts += g.text.toString()
                if (g is ViewGroup) for (i in 0 until g.childCount) collect(g.getChildAt(i))
            }
            collect(v)
            return parts.joinToString(" | ").replace('\n', ' ')
        }
        return ""
    }

    companion object {
        private const val FLUSH_MS = 2_000L
        private const val TAIL_MS = 120_000L
        private const val KEYFRAME_MS = 60_000L
        private const val IDLE_FULL_MS = 300_000L
        private const val ACTIVE_TEMP_C = 45
        private const val KEEP_DAYS = 60
        private const val MAX_BYTES = 300L * 1024 * 1024

        fun commandName(what: Int): String = when (what) {
            1 -> "REGISTER"; 2 -> "UNREGISTER"; 10 -> "START_JOB"; 11 -> "PAUSE"; 12 -> "RESUME"; 13 -> "STOP"
            14 -> "CLEAR"; 15 -> "ADJUST"; 16 -> "TURBO_DOWN"; 17 -> "TURBO_UP"; 18 -> "TARE"; 19 -> "ACK_FAULT"
            20 -> "RECONFIGURE"; 21 -> "SUSPEND_PORT"; 22 -> "RESUME_PORT"; 23 -> "SIM"; 24 -> "READ_LOG"; 25 -> "CLEAR_LOG"
            else -> "CMD_$what"
        }

        @Suppress("DEPRECATION")
        fun bundleJson(b: Bundle): JSONObject {
            val o = JSONObject()
            for (k in b.keySet()) {
                when (val v = b.get(k)) {
                    null -> Unit
                    is Bundle -> o.put(k, bundleJson(v))
                    is Array<*> -> o.put(k, org.json.JSONArray(v.map { if (it is Bundle) bundleJson(it) else it.toString() }))
                    is ArrayList<*> -> o.put(k, org.json.JSONArray(v.map { if (it is Bundle) bundleJson(it) else it.toString() }))
                    is IntArray -> o.put(k, org.json.JSONArray(v.toList()))
                    is LongArray -> o.put(k, org.json.JSONArray(v.toList()))
                    is Number, is Boolean, is String -> o.put(k, v)
                    else -> o.put(k, v.toString())
                }
            }
            return o
        }
    }
}
