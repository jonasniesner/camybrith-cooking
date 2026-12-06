package app.toque.core

import app.toque.core.json.Json
import app.toque.core.kitchenos.KitchenOs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KitchenOsTest {
    private val sample = """[{"id":17,"batch_code":"K-0017","item_name":"Lauchzwiebeln","quantity_text":"1x 1 Bund",
        "estimated_mhd":"2026-12-04","remaining_fraction":1.0,"location_code":"FRIDGE-MAIN","is_opened":false,
        "location_label":"Fridge","pantry_category":"Fresh Produce","opened_at":null},
        {"batch_code":"K-0002","item_name":"Broccoli","estimated_mhd":"2026-12-03","remaining_fraction":0.5,
        "location_code":"FRIDGE-MAIN","is_opened":true}]"""

    @Test fun parsesBatchesFromListOrLocationObject() {
        val list = KitchenOs.parseBatches(sample)
        assertEquals(2, list.size)
        assertEquals("K-0017", list[0].code)
        assertEquals("Réfrigérateur", list[0].locationLabel)
        assertEquals(false, list[0].opened)
        assertEquals(0.5, list[1].remaining, 0.0)
        assertEquals("FRIDGE-MAIN", list[1].locationLabel)
        val wrapped = KitchenOs.parseBatches("""{"location":{"code":"FRIDGE-MAIN"},"batches":$sample}""")
        assertEquals(2, wrapped.size)
    }

    @Test fun parsesLocations() {
        val l = KitchenOs.parseLocations("""[{"code":"CAB-L1","label":"Cabinet Level 1 (Top)","storage_type":"ambient","active_batch_count":12,"opened_count":0}]""")
        assertEquals("Placard, étage 1 (en haut)", l.single().label)
        assertEquals(12, l.single().count)
    }

    @Test fun daysLeftAndSorting() {
        val today = KitchenOs.epochDay(2026, 12, 4)
        assertEquals(0L, KitchenOs.daysLeft("2026-12-04", today))
        assertEquals(-1L, KitchenOs.daysLeft("2026-12-03", today))
        assertEquals(28L, KitchenOs.daysLeft("2027-01-01", today))
        assertNull(KitchenOs.daysLeft("", today))
        assertEquals(0L, KitchenOs.epochDay(1970, 1, 1))
        val sorted = KitchenOs.sorted(KitchenOs.parseBatches(sample), today)
        assertEquals("K-0002", sorted.first().code)
    }

    @Test fun urlsAndBodies() {
        assertEquals("http://10.0.0.2:8100", KitchenOs.normalizeBase(" 10.0.0.2:8100/ "))
        assertEquals("http://h:1/kiosk/post-cook?recipe=a&cook_log_id=3&token=t%2B1",
            KitchenOs.kioskUrl("http://h:1", "/kiosk/post-cook?recipe=a&cook_log_id=3", "t+1"))
        val body = Json.parse(KitchenOs.cookFinishedBody("kos-spaetzle", mapOf("Reis" to 300), 1140)) as Map<*, *>
        assertEquals("spaetzle", body["recipe_id"])
        assertEquals(1140L, body["duration_s"])
        assertEquals(300L, (body["weighed_ingredients_g"] as Map<*, *>)["Reis"])
        assertEquals("/kiosk/post-cook?recipe=x", KitchenOs.parsePostCookPath("""{"status":"logged","kiosk_post_cook_url":"/kiosk/post-cook?recipe=x"}"""))
        assertNull(KitchenOs.parsePostCookPath("{}"))
        assertTrue(KitchenOs.cookFinishedBody("web-1", emptyMap(), null).contains("\"recipe_id\":\"web-1\""))
    }
}

class KitchenOsRecipesTest {
    private val native = """[{"id":"glass-noodle-veggie-hack-bowl","title":"Glass Noodle Bowl","author":"Kitchen OS",
        "ingredients":["200 g Vegan mince","1 EL Rapeseed oil"],"tags":["asian"],
        "schema":{"name":"Glass Noodle Bowl","recipeYield":"2 servings","prepTime":"PT5M","totalTime":"PT20M","recipeCategory":["Favorite Main"],
        "recipeInstructions":[{"@type":"HowToStep","text":"Chop.","machine":{"program":"manuel","seconds":5,"speed":5,"tempC":0,"reverse":false}},
        {"@type":"HowToStep","text":"Sear (no measuring cup)","machine":{"program":"manuel","seconds":300,"speed":1,"tempC":130,"reverse":true}},
        {"@type":"HowToStep","text":"Top with spring onions."}]}}]"""

    @Test fun nativeFormatImportsUnderKosPrefix() {
        val r = app.toque.core.kitchenos.KitchenOs.parseRecipes(native).single()
        assertEquals("kos-glass-noodle-veggie-hack-bowl", r.id)
        assertEquals(2, r.servings)
        assertEquals(3, r.steps.size)
        val sear = r.steps[1].machine!!
        assertEquals(300, sear.seconds)
        assertEquals(130, sear.tempC)
        assertTrue(sear.reverse)
        assertTrue(r.steps[2].machine == null)
        assertTrue(r.steps.none { it.needsReview })
    }

    @Test fun kitchenOsRecipeBecomesGuidedSteps() {
        val raw = Json.parse("""{"slug":"bowl","title":"Glasnudel-Bowl","servings":2,"prep_time_min":5,"cook_time_min":15,
            "category":"favorite_main","tags":["asian"],
            "ingredients":[{"name":"Zwiebel","qty":"1 Stk"},{"name":"Frühlingszwiebeln","qty":"2 Stangen","optional":true}],
            "steps":[
              {"appliance":"mc_smart","instruction":"Ajouter le hachis (sans gobelet doseur) et saisir.","mc_params":{"time_s":300,"temp_c":130,"speed":1,"reverse":true,"no_measuring_cup":true}},
              {"appliance":"mc_smart","instruction":"Glatt pürieren.","mc_params":{"time_s":45,"speed":"4->8"}},
              {"appliance":"rice_cooker","instruction":"Reis starten."},
              {"appliance":"prep","instruction":"Mit Sesam toppen."}]}""") as Map<*, *>
        val m = KitchenOs.fromKitchenOs(raw)!!
        val r = KitchenOs.parseRecipes(Json.write(listOf(m))).single()
        assertEquals("kos-bowl", r.id)
        assertEquals("Glasnudel-Bowl", r.title)
        assertEquals(2, r.servings)
        assertEquals(20, r.totalMinutes)
        assertEquals(4, r.steps.size)
        val sear = r.steps[0]
        assertEquals(300, sear.machine!!.seconds)
        assertEquals(130, sear.machine!!.tempC)
        assertTrue(sear.machine!!.reverse)
        // Note « sans gobelet » déjà dans le texte : pas de doublon.
        assertEquals(1, Regex("Messbecher|gobelet").findAll(sear.text).count())
        assertEquals(8, r.steps[1].machine!!.speed)
        assertTrue(r.steps[1].text.contains("4 → 8"))
        assertTrue(r.steps[2].machine == null)
        assertTrue(r.steps[2].text.endsWith("Reis starten."))
        assertEquals("Mit Sesam toppen.", r.steps[3].text)
        assertTrue(m["ingredients"].toString().contains("2 Stangen Frühlingszwiebeln ("))
    }
}
