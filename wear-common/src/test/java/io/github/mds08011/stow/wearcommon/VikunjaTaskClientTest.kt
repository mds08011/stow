package io.github.mds08011.stow.wearcommon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VikunjaTaskClientTest {

    @Test
    fun buildTasksEndpointUrl_normalizesBaseAndApiSuffix() {
        assertEquals(
            "https://app.vikunja.cloud/api/v1/projects/12/tasks",
            VikunjaTaskClient.buildTasksEndpointUrl("https://app.vikunja.cloud/", 12)
        )
        assertEquals(
            "https://tasks.example.com/api/v1/projects/7/tasks",
            VikunjaTaskClient.buildTasksEndpointUrl("https://tasks.example.com/api/v1/", 7)
        )
    }

    @Test
    fun buildTasksEndpointUrl_rejectsHttpAndInvalidProject() {
        assertNull(VikunjaTaskClient.buildTasksEndpointUrl("http://app.vikunja.cloud", 12))
        assertNull(VikunjaTaskClient.buildTasksEndpointUrl("https://app.vikunja.cloud", 0))
        assertNull(VikunjaTaskClient.buildTasksEndpointUrl("not a url", 5))
    }

    @Test
    fun buildTaskPayload_keepsShortNoteAsTitleOnly() {
        val payload = VikunjaTaskClient.buildTaskPayload("Call vendor about flange lead time")
        assertEquals("Call vendor about flange lead time", payload.title)
        assertEquals("", payload.description)
    }

    @Test
    fun buildTaskPayload_truncatesLongTitleAndPreservesFullDescription() {
        val longText = "Follow up on the booster pump submittal comments from Tuesday and verify whether the stainless discharge spool ships before next Friday morning."
        val payload = VikunjaTaskClient.buildTaskPayload(longText)
        assertTrue(payload.title.length <= 121)
        assertTrue(payload.title.endsWith("…"))
        assertEquals(longText, payload.description)
    }

    @Test
    fun buildTaskPayload_appendsSourceNoteIdMarkerAndReconcilesSearchJson() {
        val shortWithId = VikunjaTaskClient.buildTaskPayload("Check valve pressure", noteId = "w_123")
        assertEquals("Check valve pressure", shortWithId.title)
        assertEquals("[stow_note_id:w_123]", shortWithId.description)

        val searchUrl = VikunjaTaskClient.buildTasksSearchUrl(
            "https://app.vikunja.cloud/",
            12,
            VikunjaTaskClient.noteIdMarker("w_123")
        )
        assertEquals(
            "https://app.vikunja.cloud/api/v1/projects/12/tasks?s=%5Bstow_note_id%3Aw_123%5D",
            searchUrl
        )

        val json = """
            [
              {"id": 10, "description": "Unrelated task [stow_note_id:w_999]"},
              {"id": 42, "description": "Full transcript\n\n[stow_note_id:w_123]"}
            ]
        """.trimIndent()
        assertEquals(42L, VikunjaTaskClient.findTaskIdInSearchJson(json, "w_123"))
        assertNull(VikunjaTaskClient.findTaskIdInSearchJson(json, "w_missing"))
    }
}
