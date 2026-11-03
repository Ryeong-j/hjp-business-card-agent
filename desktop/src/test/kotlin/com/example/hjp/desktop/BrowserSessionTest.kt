package com.example.hjp.desktop

import com.hjp.tool.android.CalendarDraft
import com.hjp.tool.android.MessageChannel
import com.hjp.tool.android.MessageDraft
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class BrowserSessionTest {
    @Test fun confirmationResponseDoesNotNeedTheHeldAgentLockAndCannotBeReplayed() = runBlocking {
        withTimeout(5000) {
            val confirmations = BrowserConfirmations()
            val event = CompletableDeferred<JsonObject>()
            confirmations.attach { event.complete(it) }
            val heldAgentLock = Any()
            val answer = async(kotlinx.coroutines.Dispatchers.IO) {
                synchronized(heldAgentLock) { runBlocking { confirmations.confirm("Change Company to NewCompany?") } }
            }
            val id = (event.await().getValue("id") as JsonPrimitive).content
            assertTrue(confirmations.resolve(id, true))
            assertFalse(confirmations.resolve(id, true))
            assertTrue(answer.await())
        }
    }

    @Test fun rejectDisconnectAndTimeoutNeverApprove() = runBlocking {
        withTimeout(5000) {
            val confirmations = BrowserConfirmations(50)
            assertFalse(confirmations.confirm("No connected browser"))
            for (disconnect in listOf(false, true)) {
                val event = CompletableDeferred<JsonObject>()
                confirmations.attach { event.complete(it) }
                val answer = async { confirmations.confirm("Proposed edit") }
                val id = (event.await().getValue("id") as JsonPrimitive).content
                if (disconnect) confirmations.detach() else assertTrue(confirmations.resolve(id, false))
                assertFalse(answer.await()); assertFalse(confirmations.resolve(id, true))
            }
            confirmations.attach { }
            assertFalse(confirmations.confirm("Expired edit"))
        }
    }

    @Test fun draftsExposeAllValidatedFieldsAndRemainUnsent() {
        val drafts = BrowserDrafts()
        drafts.add(MessageDraft(MessageChannel.EMAIL, "person@example.invalid", "Meeting", "Thanks"))
        drafts.add(MessageDraft(MessageChannel.SMS, "010-1234-5678", null, "Hello"))
        drafts.add(CalendarDraft("Meeting", 1000, 2000, "Seoul", "Discuss project", listOf("person@example.invalid")))
        val values = drafts.snapshot()
        assertEquals(listOf("email", "sms", "calendar"), values.map { (it.getValue("type") as JsonPrimitive).content })
        assertEquals(JsonArray(listOf(JsonPrimitive("person@example.invalid"))), values.first()["to"])
        assertEquals("2000", (values.last().getValue("endMillis") as JsonPrimitive).content)
        assertTrue(values.all { "sent" !in it && "saved" !in it })
        val ids = values.map { (it.getValue("id") as JsonPrimitive).content }
        assertEquals(ids.size, ids.distinct().size)
        drafts.clear(); assertTrue(drafts.snapshot().isEmpty())
    }
}
