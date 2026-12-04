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
        assertEquals("Fridge", list[0].locationLabel)
        assertEquals(false, list[0].opened)
        assertEquals(0.5, list[1].remaining, 0.0)
        assertEquals("FRIDGE-MAIN", list[1].locationLabel)
        val wrapped = KitchenOs.parseBatches("""{"location":{"code":"FRIDGE-MAIN"},"batches":$sample}""")
        assertEquals(2, wrapped.size)
    }

    @Test fun parsesLocations() {
        val l = KitchenOs.parseLocations("""[{"code":"CAB-L1","label":"Cabinet Level 1 (Top)","storage_type":"ambient","active_batch_count":12,"opened_count":0}]""")
        assertEquals("Cabinet Level 1 (Top)", l.single().label)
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
