package app.toque.core.recipes

import app.toque.core.i18n.I18n
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Recette pour plus ou moins de personnes : quantités des ingrédients, quantités écrites dans les
 * étapes (« 300 ml d'eau ») et pesées. Durées, températures et vitesses ne changent pas.
 */
object Scaling {
    /** Nombre de personnes proposé : de 1 à 12. */
    const val MAX_SERVINGS = 12

    /** La recette pour [servings] personnes (elle-même si le nombre est inconnu ou inchangé). */
    fun scaled(r: Recipe, servings: Int): Recipe {
        if (r.servings <= 0 || servings <= 0 || servings == r.servings) return r
        val f = servings.toDouble() / r.servings
        return r.copy(
            servings = servings,
            ingredients = r.ingredients.map { g ->
                g.copy(items = g.items.map { i -> i.copy(qty = qty(i.qty, f), name = text(i.name, f), note = text(i.note, f)) })
            },
            steps = r.steps.map { s ->
                s.copy(text = text(s.text, f), weigh = s.weigh?.let { w -> w.copy(grams = (w.grams * f).roundToInt().coerceAtLeast(1)) })
            },
        )
    }

    private val NUM = "(\\d+(?:[.,]\\d+)?|[½¼¾⅓⅔])"

    /** Quantité d'un ingrédient (« 2 », « 2,5 », « 1 ½ », « 1-2 ») multipliée par [f]. */
    fun qty(q: String, f: Double): String {
        val t = q.trim()
        if (t.isEmpty() || f == 1.0) return q
        // Fourchette : chaque borne.
        Regex("^(.+?)\\s*-\\s*(.+)$").find(t)?.let { m ->
            val a = number(m.groupValues[1]) ?: return q
            val b = number(m.groupValues[2]) ?: return q
            return format(a * f) + "-" + format(b * f)
        }
        return number(t)?.let { format(it * f) } ?: q
    }

    /** « 1 ½ » → 1.5 ; null si ce n'est pas un nombre. */
    fun number(s: String): Double? {
        val parts = s.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        var sum = 0.0
        for (p in parts) sum += when (p) {
            "½" -> 0.5
            "¼" -> 0.25
            "¾" -> 0.75
            "⅓" -> 1.0 / 3
            "⅔" -> 2.0 / 3
            else -> p.replace(',', '.').toDoubleOrNull() ?: return null
        }
        return sum
    }

    /** Arrondi lisible : 0,25 près sous 1 ; 0,5 près sous 10 ; entier au-delà ; 5 près dès 100. */
    fun format(v: Double): String {
        val r = when {
            v < 1 -> maxOf(0.25, Math.round(v * 4) / 4.0)
            v < 10 -> Math.round(v * 2) / 2.0
            v < 100 -> Math.round(v).toDouble()
            else -> Math.round(v / 5) * 5.0
        }
        if (abs(r - Math.round(r)) < 1e-9) return Math.round(r).toString()
        val sep = java.text.DecimalFormatSymbols.getInstance(I18n.locale).decimalSeparator
        return String.format(java.util.Locale.ROOT, "%.2f", r).trimEnd('0').trimEnd('.').replace('.', sep)
    }

    /** Masses et volumes écrits dans un texte (« 300 ml Wasser », « 50 g de beurre »). */
    private val inText = Regex("(?<![\\w,.])$NUM(\\s*)(kg|g|mg|ml|cl|dl|l)(?![\\w])", RegexOption.IGNORE_CASE)

    fun text(t: String, f: Double): String {
        if (t.isEmpty() || f == 1.0) return t
        return inText.replace(t) { m ->
            val n = number(m.groupValues[1]) ?: return@replace m.value
            format(n * f) + m.groupValues[2] + m.groupValues[3]
        }
    }
}
