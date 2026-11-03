package com.example.hjp.desktop

import com.hjp.tool.contact.BusinessCardRecord
import com.hjp.tool.contact.ContactToolContracts
import com.hjp.tool.contact.StoredCardEmbedding
import com.hjp.tool.contact.UpdateBusinessCardPlugin
import com.hjp.tool.contract.ToolExecutionContext
import com.hjp.tool.contract.ToolRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BrowserCardServiceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val before = BusinessCardRecord("S001", "Original Person", company = "OriginalCompany",
        tags = listOf("one, two", "quoted \"tag\""), updatedAt = "2026-01-01T00:00:00Z")
    private fun vector(model: String, hash: String, value: Byte = 1) = StoredCardEmbedding(
        before.id, model, 1, byteArrayOf(value, 0, 0, 0), hash, 100L, 200L,
    )
    private fun assertVector(expected: StoredCardEmbedding, actual: StoredCardEmbedding) {
        assertEquals(expected.cardId, actual.cardId); assertEquals(expected.modelName, actual.modelName)
        assertEquals(expected.dimension, actual.dimension); assertArrayEquals(expected.vectorBlob, actual.vectorBlob)
        assertEquals(expected.sourceTextHash, actual.sourceTextHash)
        assertEquals(expected.createdAtMillis, actual.createdAtMillis); assertEquals(expected.updatedAtMillis, actual.updatedAtMillis)
    }

    @Test fun deniedSaveNeverMutatesOrRefreshes() = runBlocking {
        SqliteContactRepository(temporary.newFile("denied.db").absolutePath).use { repository ->
            repository.insertAll(listOf(before))
            var refreshed = false
            val service = BrowserCardService(repository, { refreshed = true }, {})
            for (card in listOf(before.copy(id = ""), before.copy(name = "Changed Person"))) {
                val failure = runCatching { service.save(card, confirmed = false) }.exceptionOrNull()
                assertTrue(failure is BrowserRequestException)
            }
            assertFalse(refreshed)
            assertEquals(1, repository.count()); assertEquals(before, repository.getById(before.id))
        }
    }

    @Test fun failedRefreshRestoresAllPriorModelsTagsTimestampAndFtsAfterReopen() = runBlocking {
        val db = temporary.newFile("rollback.db").absolutePath
        val original = listOf(vector("model-a", "original-a"), vector("model-b", "original-b", 2))
        SqliteContactRepository(db).use { repository ->
            repository.insertAll(listOf(before)); repository.upsertEmbeddings(original)
            var rolledBack = false
            val service = BrowserCardService(repository, onChanged = {
                repository.upsertEmbeddings(listOf(vector("model-a", "wrong-new-hash", 9), vector("new-model", "new", 8)))
                error("required embedding refresh failed")
            }, onRolledBack = { rolledBack = true })
            val failure = runCatching {
                service.save(before.copy(name = "Changed Person", company = "ChangedCompany", tags = listOf("changed")), true)
            }.exceptionOrNull()
            assertEquals("required embedding refresh failed", failure?.message); assertTrue(rolledBack)
        }
        SqliteContactRepository(db).use { repository ->
            assertEquals(before, repository.getById(before.id))
            assertEquals(listOf(before.id), repository.searchKeywordCandidates("OriginalCompany", 5).map { it.cardId })
            assertTrue(repository.searchKeywordCandidates("ChangedCompany", 5).isEmpty())
            val restored = repository.loadCardEmbeddings(before.id)
            assertEquals(2, restored.size)
            original.zip(restored).forEach { (expected, actual) -> assertVector(expected, actual) }
        }
    }

    @Test fun sharedUpdatePluginAlsoRestoresPriorVectors() = runBlocking {
        SqliteContactRepository(temporary.newFile("plugin.db").absolutePath).use { repository ->
            repository.insertAll(listOf(before))
            val original = vector("model-a", "before")
            repository.upsertEmbeddings(listOf(original))
            val plugin = UpdateBusinessCardPlugin(SnapshottingCardRepository(repository), onUpdated = {
                repository.upsertEmbeddings(listOf(vector("model-a", "after", 7)))
                error("injected refresh failure")
            })
            val failure = runCatching { plugin.execute(ToolRequest("update", ContactToolContracts.Update.capabilityId,
                ContactToolContracts.Update.version, buildJsonObject {
                    put("card_id", before.id); put("updates", buildJsonObject { put("company", "ChangedCompany") })
                }), ToolExecutionContext("session", "turn", "ko-KR", "Asia/Seoul")) }.exceptionOrNull()
            assertEquals("injected refresh failure", failure?.message)
            assertEquals(before, repository.getById(before.id))
            assertVector(original, repository.loadCardEmbeddings(before.id).single())
        }
    }

    @Test fun cancellationDuringRequiredRefreshRestoresOriginalCardAndEmptyVectorSnapshot() = runBlocking {
        withTimeout(10_000) {
            SqliteContactRepository(temporary.newFile("cancel.db").absolutePath).use { repository ->
                repository.insertAll(listOf(before))
                val refreshing = CompletableDeferred<Unit>()
                var rolledBack = false
                val service = BrowserCardService(repository, onChanged = {
                    repository.upsertEmbeddings(listOf(vector("new-model", "new")))
                    refreshing.complete(Unit)
                    CompletableDeferred<Unit>().await()
                }, onRolledBack = { rolledBack = true })
                val job = launch { service.save(before.copy(company = "ChangedCompany"), true) }
                refreshing.await(); job.cancel(); job.join()
                assertTrue(rolledBack); assertEquals(before, repository.getById(before.id))
                assertTrue(repository.loadCardEmbeddings(before.id).isEmpty())
            }
        }
    }

    @Test fun successfulSavePersistsEditableTagsAndGeneratesNewIdOnlyOnExplicitCreate() = runBlocking {
        SqliteContactRepository(temporary.newFile("success.db").absolutePath).use { repository ->
            repository.insertAll(listOf(before))
            var refreshes = 0
            val service = BrowserCardService(repository, { refreshes++ }, {}, clockMillis = { 1000L })
            val changed = service.save(before.copy(memo = "Edited memo", tags = listOf("a,b", "c\"d")), true)
            assertEquals(changed, repository.getById(before.id)); assertEquals("1970-01-01T00:00:01Z", changed.updatedAt)
            val created = service.save(before.copy(id = ""), true)
            assertEquals("S002", created.id); assertEquals(2, repository.count()); assertEquals(2, refreshes)
            val unknown = runCatching { service.save(before.copy(id = "missing"), true) }.exceptionOrNull()
            assertEquals(404, (unknown as BrowserRequestException).status); assertEquals(2, repository.count())
        }
    }
}
