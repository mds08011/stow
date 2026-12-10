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
}
