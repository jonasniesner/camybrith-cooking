package app.toque.core

import app.toque.core.kitchenos.KitchenOs
import app.toque.core.recipes.Cookidoo
import app.toque.core.recipes.Ingredient
import app.toque.core.recipes.IngredientGroup
import app.toque.core.recipes.Quantities
import app.toque.core.recipes.Recipe
import app.toque.core.recipes.Scaling
import app.toque.core.recipes.Step
import app.toque.core.recipes.Weigh
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Glasnudel-Bowl de Kitchen OS, telle que l'appli la reçoit. */
private val bowl = listOf(
    "1 Stk Zwiebel", "2 Zehen Knoblauchzehen", "150 g Karotten (1–2 Stück)", "2 Stangen Frühlingszwiebeln (optional)",
    "1 EL Rapsöl", "1 TL Ingwerpaste", "200 g veganes Hack (LIKE / Rügenwalder)", "200 g Glasnudeln (Vermicelli)",
    "2,5 EL salzreduzierte Sojasauce", "2 EL Sweet-Chili-Sauce (mild–mittel)", "1 EL Hoisinsauce", "1 EL Reisessig",
    "1 TL geröstetes Sesamöl", "1 TL Gemüsebrühe + 300 ml Wasser", "1 EL Sesam (optional)",
).map { Cookidoo.ingredient(it) }

private fun names(text: String) = Quantities.usedIn(text, bowl).map { it.name }

class StepIngredientsTest {
    @Test fun germanUnitsAreSplitFromTheName() {
        assertEquals(Ingredient("1", "EL", "Rapsöl"), bowl[4])
        assertEquals(Ingredient("2", "Zehen", "Knoblauchzehen"), bowl[1])
        assertEquals("2,5 EL salzreduzierte Sojasauce", bowl[8].display)
    }

    @Test fun compoundWordsAndShortWords() {
        assertEquals(listOf("Zwiebel", "Knoblauchzehen", "Karotten (1–2 Stück)"),
            names("Zwiebel, Knoblauch und Karottenstücke zerkleinern."))
        assertEquals(listOf("Rapsöl", "Ingwerpaste", "veganes Hack (LIKE / Rügenwalder)"),
            names("Nach unten schieben. Öl, Ingwerpaste und veganes Hack zugeben (ohne Messbecher) und anbraten."))
    }

    @Test fun bestMatchWinsPerWord() {
        val step3 = names("300 ml Wasser, Gemüsebrühe, Sojasauce, Sweet-Chili-Sauce, Hoisin, Reisessig und Sesamöl zugeben.")
        assertEquals(listOf("Gemüsebrühe + 300 ml Wasser", "salzreduzierte Sojasauce", "Sweet-Chili-Sauce (mild–mittel)",
            "Hoisinsauce", "Reisessig", "geröstetes Sesamöl"), step3)
        // « Sesam » : les graines, pas l'huile ; « Frühlingszwiebeln » : pas l'oignon.
        assertEquals(listOf("Frühlingszwiebeln (optional)", "Sesam (optional)"),
            names("Mit Frühlingszwiebeln und geröstetem Sesam toppen."))
        assertEquals(listOf("Glasnudeln (Vermicelli)"), names("Glasnudeln (halbiert) zugeben, in der Sauce untertauchen und garen."))
    }

    @Test fun quantityAlreadyInTheStep() {
        val ing = Ingredient("200", "g", "Hähnchenbrustfilets")
        assertTrue(Quantities.quantified("200 g Hähnchenbrustfilets abspülen.", ing))
        assertFalse(Quantities.quantified("Hähnchenbrustfilets abspülen.", ing))
        assertFalse(Quantities.quantified("1200 g Wasser", ing))
    }
}

class ScalingTest {
    private val r = Recipe(
        id = "x", title = "x", servings = 2,
        ingredients = listOf(IngredientGroup(items = bowl)),
        steps = listOf(Step("300 ml Wasser und 2,5 EL Sojasauce zugeben. 5 Min. bei 100 °C.", weigh = Weigh("Reis", 150))),
    )

    @Test fun scalesIngredientsTextAndWeighings() {
        val s = Scaling.scaled(r, 3)
        assertEquals(3, s.servings)
        val ing = s.allIngredients
        assertEquals("1,5", ing[0].qty)
        assertEquals("225", ing[2].qty)
        assertEquals("4", ing[8].qty)          // 3,75 → 4 (au demi près)
        assertEquals("Gemüsebrühe + 450 ml Wasser", ing[13].name)
        // Seules les masses et volumes changent dans le texte : pas les EL, minutes ni degrés.
        assertEquals("450 ml Wasser und 2,5 EL Sojasauce zugeben. 5 Min. bei 100 °C.", s.steps[0].text)
        assertEquals(225, s.steps[0].weigh!!.grams)
    }

    @Test fun halvingAndRanges() {
        val s = Scaling.scaled(r, 1)
        assertEquals("0,5", s.allIngredients[0].qty)
        assertEquals("100", s.allIngredients[6].qty)
        assertEquals("1-1,5", Scaling.qty("2-3", 0.5))
        assertEquals("3", Scaling.qty("1 ½", 2.0))
        assertEquals("250", Scaling.format(248.0))
    }

    @Test fun unchangedWhenServingsUnknownOrSame() {
        assertSame(r, Scaling.scaled(r, 2))
        val unknown = r.copy(servings = 0)
        assertSame(unknown, Scaling.scaled(unknown, 4))
    }
}

class PickingTest {
    private val recipe = """{"slug":"bowl","ingredients":[
        {"item_slug":"zwiebeln","name":"Zwiebel","qty":"1 Stk"},
        {"item_slug":"glasnudeln","name":"Glasnudeln","qty":"200 g"},
        {"item_slug":"miso","name":"Miso","qty":"1 EL"},
        {"item_slug":"salz","name":"Salz","qty":"1 Prise"}]}"""
    private val picking = """{"groups":[
        {"location_code":"FRIDGE-MAIN","label":"Fridge","items":[{"item_slug":"zwiebeln","name":"Zwiebeln Gelb, Netz",
          "quantities":["1 Stk (Bowl)"],"is_opened":false,"multiple_available":false,
          "primary_batch":{"batch_code":"K-0003","estimated_mhd":"2026-12-21","is_opened":false}}]},
        {"location_code":"CAB-L1","label":"Cabinet Level 1 (Top)","items":[{"item_slug":"glasnudeln","name":"Bonasia Glasnudeln",
          "quantities":["200 g (Bowl)"],"multiple_available":true,"primary_batch":{"batch_code":"K-0052","estimated_mhd":"2027-11-30"}}]}],
        "missing_items":[{"item_slug":"miso","name":"Miso","quantities":["1 EL (Bowl)"]}]}"""

    @Test fun picksAreMatchedToIngredientsByPosition() {
        val p = KitchenOs.parsePicking(recipe, picking)
        assertEquals(listOf("Réfrigérateur", "Placard, étage 1 (en haut)"), p.groups.map { it.label })
        val onion = p.groups[0].picks.single()
        assertEquals(0, onion.ingredient)
        assertEquals("Zwiebeln Gelb, Netz", onion.product)
        assertEquals("K-0003", onion.batch)
        assertEquals("2026-12-21", onion.mhd)
        val noodles = p.groups[1].picks.single()
        assertEquals(1, noodles.ingredient)
        assertTrue(noodles.severalUnits)
        assertEquals("200 g", noodles.quantity)
        assertEquals(2, p.missing.single().ingredient)
    }

    @Test fun pickingRequestBody() {
        assertEquals("""{"recipe_slugs":["bowl"],"include_optional":true}""", KitchenOs.pickingBody("kos-bowl"))
    }
}
