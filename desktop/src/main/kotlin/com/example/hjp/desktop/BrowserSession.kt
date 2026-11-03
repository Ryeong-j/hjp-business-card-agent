package com.example.hjp.desktop

import com.hjp.agent.contract.ModelToolCall
import com.hjp.agent.core.AgentSessionView
import com.hjp.agent.core.DefaultToolPolicyEngine
import com.hjp.agent.core.ToolPolicyDecision
import com.hjp.agent.core.ToolPolicyEngine
import com.hjp.tool.android.CalendarDraft
import com.hjp.tool.android.MessageChannel
import com.hjp.tool.android.MessageDraft
import com.hjp.tool.contact.BusinessCardRepository
import com.hjp.tool.contract.ToolContract
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The pending confirmation map is deliberately independent of the agent/SQLite lock. */
internal class BrowserConfirmations(private val timeoutMillis: Long = 120_000L) {
    private val pending = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    @Volatile private var emit: ((JsonObject) -> Unit)? = null

    fun attach(listener: (JsonObject) -> Unit) { emit = listener }

    suspend fun confirm(prompt: String): Boolean {
        val listener = emit ?: return false
        val id = UUID.randomUUID().toString()
        val answer = CompletableDeferred<Boolean>()
        pending[id] = answer
        return try {
            if (emit !== listener) return false
            listener(buildJsonObject {
                put("type", "confirmation"); put("id", id); put("prompt", prompt)
            })
            withTimeoutOrNull(timeoutMillis) { answer.await() } ?: false
        } finally {
            pending.remove(id, answer)
        }
    }

    fun resolve(id: String, approved: Boolean): Boolean {
        val answer = pending.remove(id) ?: return false
        return answer.complete(approved)
    }

    fun detach() {
        emit = null
        pending.entries.forEach { (id, answer) ->
            if (pending.remove(id, answer)) answer.complete(false)
        }
    }
}

/** Real, editable browser drafts. No mail, SMS, calendar or network submission happens here. */
internal class BrowserDrafts {
    private val drafts = mutableListOf<JsonObject>()
    fun clear() = drafts.clear()
    fun snapshot(): List<JsonObject> = drafts.toList()

    fun add(draft: MessageDraft): JsonObject = buildJsonObject {
        put("id", UUID.randomUUID().toString())
        put("type", if (draft.channel == MessageChannel.EMAIL) "email" else "sms")
        put("to", buildJsonArray { add(JsonPrimitive(draft.to)) })
        put("subject", draft.subject.orEmpty()); put("body", draft.body)
    }.also(drafts::add)

    fun add(draft: CalendarDraft): JsonObject = buildJsonObject {
        put("id", UUID.randomUUID().toString()); put("type", "calendar")
        put("title", draft.title); put("description", draft.description.orEmpty())
        put("location", draft.location.orEmpty())
        put("startMillis", draft.startMillis); put("endMillis", draft.endMillis)
        put("attendees", buildJsonArray { draft.attendeeEmails.forEach { add(JsonPrimitive(it)) } })
    }.also(drafts::add)
}

/** Keep the shared policy gates, while showing the actual proposed edit to the browser user. */
internal class BrowserToolPolicyEngine(private val repository: BusinessCardRepository) : ToolPolicyEngine {
    private val delegate = DefaultToolPolicyEngine()

    override suspend fun evaluate(
        contract: ToolContract, call: ModelToolCall, session: AgentSessionView,
    ): ToolPolicyDecision {
        val decision = delegate.evaluate(contract, call, session)
        if (decision !is ToolPolicyDecision.RequireConfirmation || call.modelToolName != "update_business_card") {
            return decision
        }
        val id = (call.arguments["card_id"] as? JsonPrimitive)?.content.orEmpty()
        val before = repository.getById(id)
        val current = before?.let(::cardToJson)
        val changes = mutableListOf<String>()
        (call.arguments["updates"] as? JsonObject)?.forEach { (field, value) ->
            val jsonField = if (field == "name_en") "nameEn" else field
            val old = (current?.get(jsonField) as? JsonPrimitive)?.content.orEmpty()
            val next = (value as? JsonPrimitive)?.content ?: value.toString()
            changes += "${CARD_FIELD_LABELS[field] ?: field}: ${old.ifBlank { "(없음)" }} → $next"
        }
        (call.arguments["clear_fields"] as? JsonArray)?.forEach { item ->
            val field = (item as? JsonPrimitive)?.content.orEmpty()
            changes += "${CARD_FIELD_LABELS[field] ?: field}: 비우기"
        }
        return ToolPolicyDecision.RequireConfirmation(buildString {
            append(before?.name?.ifBlank { "이름 없는 명함" } ?: "명함")
            append(" (").append(id).append(")을 수정할까요?")
            if (changes.isNotEmpty()) append("\n\n").append(changes.joinToString("\n"))
        })
    }
}

internal val CARD_FIELD_LABELS = mapOf(
    "name" to "이름", "name_en" to "영문 이름", "company" to "회사", "title" to "직함",
    "department" to "부서", "industry" to "업종", "location" to "지역", "phone" to "전화",
    "mobile" to "휴대폰", "email" to "이메일", "address" to "주소", "website" to "웹사이트", "memo" to "메모",
)
