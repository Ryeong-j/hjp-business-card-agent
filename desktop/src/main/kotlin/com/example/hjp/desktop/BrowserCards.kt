package com.example.hjp.desktop

import com.hjp.tool.contact.BusinessCardRecord
import com.hjp.tool.contact.BusinessCardRegistration
import com.hjp.tool.contact.BusinessCardUpdateResult
import com.hjp.tool.contact.MutableBusinessCardRepository
import com.hjp.tool.contact.StoredCardEmbedding
import java.time.Instant
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.coroutines.coroutineContext

internal class BrowserRequestException(val status: Int, message: String) : IllegalArgumentException(message)

internal fun cardToJson(card: BusinessCardRecord): JsonObject = buildJsonObject {
    put("id", card.id); put("name", card.name); put("nameEn", card.nameEn)
    put("company", card.company); put("title", card.title); put("department", card.department)
    put("industry", card.industry); put("location", card.location); put("phone", card.phone)
    put("mobile", card.mobile); put("email", card.email); put("address", card.address)
    put("website", card.website); put("memo", card.memo); put("updatedAt", card.updatedAt)
    put("tags", buildJsonArray { card.tags.forEach { add(JsonPrimitive(it)) } })
}

internal fun cardFromJson(json: JsonObject): BusinessCardRecord {
    fun text(key: String): String {
        val value = json[key] ?: return ""
        if (value !is JsonPrimitive || !value.isString) {
            throw BrowserRequestException(400, "$key 값은 문자열이어야 합니다.")
        }
        return value.content.trim().also {
            if (it.length > 10_000) throw BrowserRequestException(400, "$key 값이 너무 깁니다.")
        }
    }
    val tags = when (val value = json["tags"]) {
        null -> emptyList()
        is JsonArray -> value.map { item ->
            if (item !is JsonPrimitive || !item.isString || item.content.length > 200) {
                throw BrowserRequestException(400, "태그는 200자 이하의 문자열이어야 합니다.")
            }
            item.content.trim()
        }.filter(String::isNotEmpty).distinct().also {
            if (it.size > 100) throw BrowserRequestException(400, "태그가 너무 많습니다.")
        }
        else -> throw BrowserRequestException(400, "tags 값은 배열이어야 합니다.")
    }
    return BusinessCardRecord(
        id = text("id"), name = text("name"), nameEn = text("nameEn"), company = text("company"),
        title = text("title"), department = text("department"), industry = text("industry"),
        location = text("location"), phone = text("phone"), mobile = text("mobile"),
        email = text("email"), address = text("address"), website = text("website"), memo = text("memo"),
        tags = tags,
    )
}

/** Called only while holding the shared web operation lock. */
internal class BrowserCardService(
    private val repository: SqliteContactRepository,
    private val onChanged: suspend () -> Unit,
    private val onRolledBack: suspend () -> Unit,
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    suspend fun nextId(): String {
        val maximum = repository.loadAll().mapNotNull { card ->
            card.id.takeIf { it.startsWith("S") }?.removePrefix("S")?.toLongOrNull()
        }.maxOrNull() ?: 0L
        check(maximum < Long.MAX_VALUE) { "명함 ID를 생성할 수 없습니다." }
        return "S" + (maximum + 1).toString().padStart(3, '0')
    }

    suspend fun save(input: BusinessCardRecord, confirmed: Boolean): BusinessCardRecord {
        if (!confirmed) throw BrowserRequestException(400, "저장 또는 수정을 확인한 뒤 다시 요청해 주세요.")
        coroutineContext.ensureActive()
        val next = input.copy(
            id = input.id.ifBlank { nextId() }, updatedAt = Instant.ofEpochMilli(clockMillis()).toString(),
        )
        if (input.id.isBlank()) {
            BusinessCardRegistration(repository, onChanged, onRolledBack).add(next)
        } else {
            val before = repository.getById(input.id)
                ?: throw BrowserRequestException(404, "수정할 명함을 찾지 못했습니다.")
            val vectors = repository.loadCardEmbeddings(before.id)
            var written = false
            try {
                withContext(NonCancellable) {
                    repository.insertAll(listOf(next))
                    written = true
                }
                coroutineContext.ensureActive()
                onChanged()
                coroutineContext.ensureActive()
            } catch (error: Throwable) {
                if (written) {
                    try {
                        withContext(NonCancellable) {
                            repository.restoreCardAndEmbeddings(before, vectors)
                            onRolledBack()
                        }
                    } catch (rollbackError: Throwable) {
                        error.addSuppressed(rollbackError)
                        throw IllegalStateException("명함 수정 실패 후 원본 복구에 실패했습니다.", error)
                    }
                }
                throw error
            }
        }
        return next
    }
}

/** Shared UpdateBusinessCardPlugin still owns its validation and cancellation/rollback contract. */
internal class SnapshottingCardRepository(private val repository: SqliteContactRepository) : MutableBusinessCardRepository {
    private data class Backup(val card: BusinessCardRecord, val vectors: List<StoredCardEmbedding>)
    private var backup: Backup? = null
    override suspend fun loadAll() = repository.loadAll()
    override suspend fun getById(cardId: String) = repository.getById(cardId)

    override suspend fun update(
        cardId: String, updates: Map<String, String>, clearFields: Set<String>, updatedAt: String,
    ): BusinessCardUpdateResult? {
        val before = repository.getById(cardId) ?: return null
        val snapshot = Backup(before, repository.loadCardEmbeddings(cardId))
        val result = repository.update(cardId, updates, clearFields, updatedAt)
        if (result != null) backup = snapshot
        return result
    }

    override suspend fun restore(snapshot: BusinessCardRecord): Boolean {
        val previous = backup?.takeIf { it.card == snapshot } ?: return false
        repository.restoreCardAndEmbeddings(previous.card, previous.vectors)
        backup = null
        return true
    }
}
