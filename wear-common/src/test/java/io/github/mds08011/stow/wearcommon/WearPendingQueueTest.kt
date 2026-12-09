package io.github.mds08011.stow.wearcommon

import org.junit.Assert.assertEquals
import org.junit.Test

class WearPendingQueueTest {

    @Test
    fun `serialize and parse round-trip preserves order`() {
        val items = listOf(
            WearPendingQueue.Item("n1", "/audio/1.m4a", 12, 1000L),
            WearPendingQueue.Item("n2", "/audio/2.m4a", 34, 2000L)
        )
        assertEquals(items, WearPendingQueue.parse(WearPendingQueue.serialize(items)))
    }

    @Test
    fun `enqueue deduplicates by id and path and moves to back`() {
        val first = WearPendingQueue.Item("n1", "/audio/1.m4a", 10, 1000L)
        val second = WearPendingQueue.Item("n2", "/audio/2.m4a", 20, 2000L)
        val updatedFirst = WearPendingQueue.Item("n1", "/audio/1.m4a", 15, 3000L)

        val q = WearPendingQueue.enqueue(listOf(first, second), updatedFirst)
        assertEquals(listOf(second, updatedFirst), q)
    }

    @Test
    fun `removeById drops only the matching entry`() {
        val first = WearPendingQueue.Item("n1", "/audio/1.m4a", 10, 1000L)
        val second = WearPendingQueue.Item("n2", "/audio/2.m4a", 20, 2000L)

        assertEquals(listOf(second), WearPendingQueue.removeById(listOf(first, second), "n1"))
    }

    @Test
    fun `corrupt json yields empty list`() {
        assertEquals(emptyList<WearPendingQueue.Item>(), WearPendingQueue.parse("{{{"))
        assertEquals(emptyList<WearPendingQueue.Item>(), WearPendingQueue.parse(null))
        assertEquals(
            emptyList<WearPendingQueue.Item>(),
            WearPendingQueue.parse("""[{"noteId":null,"path":null}]""")
        )
    }
}
