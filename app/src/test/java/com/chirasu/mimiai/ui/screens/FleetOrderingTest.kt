package com.chirasu.mimiai.ui.screens

import com.chirasu.mimiai.data.MessageEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FleetOrderingTest {

    private fun msg(id: Long, role: String, streaming: Boolean = false) =
        MessageEntity(id = id, conversationId = "c", role = role, content = "", createdAt = id, isStreaming = streaming)

    @Test fun fleetCardsMoveBelowTheReplyThatUsedThem() {
        val input = listOf(msg(1, "user"), msg(2, "fleet"), msg(3, "fleet"), msg(4, "assistant"))
        val (ordered, hidden) = placeFleetAfterReply(input)
        assertEquals(listOf(1L, 4L, 2L, 3L), ordered.map { it.id })
        assertTrue(hidden.isEmpty())
    }

    @Test fun cardsStayHiddenWhileTheReplyIsStreaming() {
        val input = listOf(msg(1, "user"), msg(2, "fleet"), msg(3, "assistant", streaming = true))
        val (ordered, hidden) = placeFleetAfterReply(input)
        assertEquals(listOf(1L, 3L, 2L), ordered.map { it.id })
        assertEquals(setOf(2L), hidden)
    }

    @Test fun earlierTurnsAreUnaffectedAndNothingIsLost() {
        val input = listOf(
            msg(1, "user"), msg(2, "fleet"), msg(3, "assistant"),
            msg(4, "user"), msg(5, "assistant"),
            msg(6, "user"), msg(7, "fleet"), // reply row not loaded yet
        )
        val (ordered, hidden) = placeFleetAfterReply(input)
        assertEquals(listOf(1L, 3L, 2L, 4L, 5L, 6L, 7L), ordered.map { it.id })
        assertEquals(setOf(7L), hidden)
        assertEquals(input.size, ordered.size)
    }
}
