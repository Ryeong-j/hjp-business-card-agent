package com.example.hjp.desktop

import com.example.hjp.ocr.KieParser
import com.example.hjp.ocr.OcrCardMapper
import com.example.hjp.ocr.OcrPipeline
import com.hjp.agent.contract.AgentEvent
import com.hjp.tool.contact.BusinessCardRecord
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.opencv.imgcodecs.Imgcodecs

/** Local browser boundary around the same AgentKernel, tool contracts and model artifacts. */
private object Web {
    /** One SQLite connection, native model conversation and search index share this lock. */
    val lock = Any()

    fun bytes(exchange: HttpExchange, maximum: Int = 25 * 1024 * 1024): ByteArray =
        exchange.requestBody.use { input ->
            input.readNBytes(maximum + 1).also {
                if (it.size > maximum) throw BrowserRequestException(413, "업로드 파일이 너무 큽니다.")
            }
        }

    fun body(exchange: HttpExchange): JsonObject = try {
        Json.parseToJsonElement(bytes(exchange, 1024 * 1024).toString(Charsets.UTF_8)) as? JsonObject
            ?: throw BrowserRequestException(400, "JSON 객체가 필요합니다.")
    } catch (error: BrowserRequestException) {
        throw error
    } catch (_: IllegalArgumentException) {
        throw BrowserRequestException(400, "JSON 요청을 읽지 못했습니다.")
    }

    fun query(exchange: HttpExchange): Map<String, String> =
        exchange.requestURI.rawQuery.orEmpty().split("&").mapNotNull { pair ->
            if (pair.isBlank()) return@mapNotNull null
            val index = pair.indexOf('=')
            if (index < 0) URLDecoder.decode(pair, Charsets.UTF_8) to ""
            else URLDecoder.decode(pair.substring(0, index), Charsets.UTF_8) to
                URLDecoder.decode(pair.substring(index + 1), Charsets.UTF_8)
        }.toMap()

    fun method(exchange: HttpExchange, expected: String) {
        if (exchange.requestMethod != expected) {
            exchange.responseHeaders.add("Allow", expected)
            throw BrowserRequestException(405, "$expected 요청만 사용할 수 있습니다.")
        }
    }

    fun checkOrigin(exchange: HttpExchange) {
        val origin = exchange.requestHeaders.getFirst("Origin") ?: return
        val port = exchange.localAddress.port
        if (origin !in setOf("http://127.0.0.1:$port", "http://localhost:$port")) {
            throw BrowserRequestException(403, "이 브라우저 화면에서만 요청할 수 있습니다.")
        }
    }

    fun send(exchange: HttpExchange, status: Int, type: String, body: ByteArray) {
        exchange.responseHeaders.add("Content-Type", type)
        exchange.responseHeaders.add("Cache-Control", "no-store")
        exchange.responseHeaders.add("X-Content-Type-Options", "nosniff")
        exchange.sendResponseHeaders(status, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    fun json(exchange: HttpExchange, status: Int, body: JsonObject) =
        send(exchange, status, "application/json; charset=utf-8", body.toString().toByteArray(Charsets.UTF_8))

    fun failed(exchange: HttpExchange, error: Throwable) {
        val status = (error as? BrowserRequestException)?.status ?: 500
        if (status >= 500) System.err.println("web: " + error.stackTraceToString())
        runCatching { json(exchange, status, buildJsonObject { put("error", error.message ?: error::class.java.simpleName) }) }
    }

    class Stream(private val exchange: HttpExchange) {
        private val out = exchange.responseBody
        fun open() {
            exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            exchange.responseHeaders.add("Cache-Control", "no-cache")
            exchange.responseHeaders.add("Connection", "keep-alive")
            exchange.sendResponseHeaders(200, 0)
        }
        @Synchronized fun emit(payload: JsonObject) {
            out.write(("data: $payload\n\n").toByteArray(Charsets.UTF_8))
            out.flush()
        }
        fun close() = runCatching { out.close() }
    }
}

private fun parityNotes(agent: DesktopAgent) = listOf(
    "Gemma 아티팩트는 앱과 같은 파일이지만, PC Python LiteRT-LM과 Android의 실행 런타임은 다릅니다.",
    "임베딩은 PC ONNX, Android TFLite이며 같은 모델의 다른 내보내기입니다.",
    if (agent.browserMode) "메일·문자·일정은 실제 웹 작성 화면으로 연결됩니다. 외부 앱 열기·파일 내보내기는 사용자가 누르며 자동 전송·일정 저장은 없습니다."
    else "메일·문자·일정은 초안까지만 만들고 외부 화면을 열지 않습니다(SIMULATED).",
    "기본 명함 1,000장과 커널·라우터·도구 계약·검증 코드를 공유합니다. Android 화면·권한·기기 성능 검증과는 별도입니다.",
)

private fun statusJson(agent: DesktopAgent): JsonObject = buildJsonObject {
    put("ready", true)
    put("browserMode", agent.browserMode)
    put("mode", if (agent.browserMode) "browser" else "regression")
    put("capabilities", buildJsonArray {
        listOf("search", "multiturn", "ocr").forEach { add(JsonPrimitive(it)) }
        if (agent.browserMode) listOf("cards", "card_save", "card_update_confirmation", "email_compose", "sms_compose", "calendar_compose")
            .forEach { add(JsonPrimitive(it)) }
    })
    put("model", agent.deployment?.let { deployment ->
        buildJsonObject {
            put("path", deployment.modelFile.absolutePath); put("artifactId", deployment.artifactId)
            put("identifiedBy", deployment.identifiedBy.name); put("sizeBytes", deployment.actualSizeBytes)
            put("sha256", deployment.verifiedSha256 ?: "(이번 실행에서 계산하지 않음)")
            put("contextLimitTokens", deployment.appContextLimitTokens)
            put("boundary", "실제 배포 Gemma · Python LiteRT-LM CPU")
        }
    } ?: buildJsonObject { put("boundary", "규칙 기반 게이트웨이 (--rules) · 모델 품질 검증이 아님") })
    put("embedder", agent.embedderStatus); put("db", DEFAULT_DB); put("cards", agent.repository.count())
    put("parity", buildJsonArray { parityNotes(agent).forEach { add(JsonPrimitive(it)) } })
    if (agent.browserMode) put("ocrReady", true)
}

private fun runTurnStream(agent: DesktopAgent, text: String, stream: Web.Stream) = synchronized(Web.lock) {
    agent.executor.clear(); agent.externalDrafts.clear(); agent.browserDrafts.clear()
    agent.browserConfirmations.attach(stream::emit)
    val startedAt = System.currentTimeMillis()
    val answer = StringBuilder()
    var failure: String? = null
    try {
        runBlocking {
            coroutineScope {
                val turnScope = this
                // Detect a closed browser while a human confirmation is pending, without holding
                // the output stream lock while waiting. Cancellation reaches the shared rollback gates.
                val heartbeat = launch(Dispatchers.IO) {
                    while (isActive) {
                        delay(10_000)
                        try { stream.emit(buildJsonObject { put("type", "ping") }) }
                        catch (error: Exception) { turnScope.cancel("브라우저 연결이 닫혔습니다.", error); return@launch }
                    }
                }
                try {
                    agent.kernel.runTurn(text).collect { event ->
                        when (event) {
                            is AgentEvent.Token -> {
                                answer.append(event.text)
                                stream.emit(buildJsonObject { put("type", "token"); put("text", event.text) })
                            }
                            is AgentEvent.FinalMessage -> {
                                if (answer.isBlank()) answer.append(event.text)
                                stream.emit(buildJsonObject { put("type", "final"); put("text", event.text) })
                            }
                            is AgentEvent.ToolStarted -> stream.emit(buildJsonObject {
                                put("type", "tool"); put("phase", "start"); put("text", event.messageKo)
                            })
                            is AgentEvent.ToolFinished -> stream.emit(buildJsonObject {
                                put("type", "tool"); put("phase", "end"); put("text", event.messageKo)
                            })
                            is AgentEvent.UserError -> {
                                failure = event.messageKo
                                stream.emit(buildJsonObject { put("type", "userError"); put("text", event.messageKo) })
                            }
                            else -> Unit
                        }
                    }
                } finally { heartbeat.cancel() }
            }
        }
        val elapsed = System.currentTimeMillis() - startedAt
        val tools = agent.executor.calls.toList()
        println("[web] $text · 도구: ${tools.joinToString(" → ").ifEmpty { "(없음)" }} · ${elapsed}ms")
        stream.emit(buildJsonObject {
            put("type", "done"); put("ms", elapsed); put("answer", failure ?: answer.toString()); put("failed", failure != null)
            put("tools", buildJsonArray { tools.forEach { add(JsonPrimitive(it)) } })
            put("cardIds", buildJsonArray { agent.executor.contactIds.forEach { add(JsonPrimitive(it)) } })
            put("toolArguments", buildJsonArray { agent.executor.callArguments.forEach { add(JsonPrimitive(it)) } })
            put("drafts", buildJsonArray { agent.externalDrafts.forEach { add(JsonPrimitive(it)) } })
            put("actions", JsonArray(agent.browserDrafts.snapshot()))
        })
    } finally { agent.browserConfirmations.detach() }
}

/** Entire OCR/model/DB operation is serialized with turns and list/detail reads. */
private fun runOcrUpload(
    agent: DesktopAgent, image: ByteArray, save: Boolean,
    prepared: Pair<OcrPipeline, KieParser>?,
): JsonObject {
    val temp = File.createTempFile("hjp-web-", ".img")
    try {
        temp.writeBytes(image)
        val (pipeline, kie) = prepared ?: loadOcr(null)
        try {
            val bgr = Imgcodecs.imread(temp.absolutePath)
            try {
                if (bgr.empty()) throw BrowserRequestException(400, "이미지를 읽지 못했습니다.")
                val startedAt = System.currentTimeMillis()
                val regions = pipeline.run(bgr)
                val ocrMs = System.currentTimeMillis() - startedAt
                val fields = kie.parse(regions, bgr.cols(), bgr.rows())
                var card = OcrCardMapper.toCard(fields, "", System.currentTimeMillis())
                val savedId = if (save && fields.isNotEmpty()) runBlocking {
                    agent.browserCards.save(card, confirmed = true).also { card = it }.id
                } else ""
                return buildJsonObject {
                    put("ocrMs", ocrMs)
                    put("regions", buildJsonArray { regions.forEach { region ->
                        add(buildJsonObject { put("score", region.score); put("text", region.text) })
                    } })
                    put("fields", buildJsonArray { fields.forEach { field ->
                        add(buildJsonObject { put("icon", field.icon); put("label", field.label); put("value", field.value) })
                    } })
                    put("savedCardId", savedId); put("cards", agent.repository.count()); put("card", cardToJson(card))
                }
            } finally { bgr.release() }
        } finally {
            if (prepared == null) { try { kie.close() } finally { pipeline.close() } }
        }
    } finally { temp.delete() }
}

private fun page(): ByteArray {
    val source = File(repoRoot, "desktop/src/main/resources/web/index.html")
    if (source.isFile) return source.readBytes()
    return (Thread.currentThread().contextClassLoader.getResourceAsStream("web/index.html")
        ?: error("web/index.html 을 찾지 못했습니다.")).use { it.readBytes() }
}

private fun requireBrowser(agent: DesktopAgent) {
    if (!agent.browserMode) throw BrowserRequestException(409, "라이브 시연은 --browser 옵션으로 실행해 주세요.")
}

private fun listCards(agent: DesktopAgent, parameters: Map<String, String>): JsonObject = runBlocking {
    fun integer(key: String, default: Int, maximum: Int): Int = parameters[key]?.let { text ->
        text.toIntOrNull()?.takeIf { it in 0..maximum }
            ?: throw BrowserRequestException(400, "$key 값이 올바르지 않습니다.")
    } ?: default
    val offset = integer("offset", 0, Int.MAX_VALUE)
    val limit = integer("limit", 30, 100).takeIf { it > 0 }
        ?: throw BrowserRequestException(400, "limit은 1 이상이어야 합니다.")
    val query = parameters["q"].orEmpty().trim()
    if (query.length > 1000) throw BrowserRequestException(400, "검색어가 너무 깁니다.")
    val all = agent.repository.loadAll()
    val filtered = if (query.isEmpty()) all else agent.backend.search(query, maxOf(all.size, 20)).hits.map { it.card }
    val sorted = when (parameters["sort"] ?: "recent") {
        "recent" -> filtered.sortedWith(compareByDescending<BusinessCardRecord> { it.updatedAt }.thenByDescending { it.id })
        "name" -> filtered.sortedWith(compareBy<BusinessCardRecord> { it.name }.thenBy { it.id })
        "company" -> filtered.sortedWith(compareBy<BusinessCardRecord> { it.company }.thenBy { it.name }.thenBy { it.id })
        else -> throw BrowserRequestException(400, "지원하지 않는 정렬 방식입니다.")
    }
    buildJsonObject {
        put("cards", JsonArray(sorted.drop(offset).take(limit).map(::cardToJson)))
        put("total", all.size); put("filteredTotal", filtered.size); put("offset", offset); put("limit", limit)
    }
}

internal fun runServe(args: List<String>) {
    val port = args.indexOf("--port").takeIf { it >= 0 }?.let {
        args.getOrNull(it + 1)?.toIntOrNull()?.takeIf { value -> value in 1..65535 }
            ?: error("포트가 올바르지 않습니다.")
    } ?: 8765
    val browserMode = args.contains("--browser")
    val actualGemma = !args.contains("--rules")
    // The full browser service must not start successfully while its OCR/KIE models are missing.
    // Keep the loaded sessions for uploads and close them with the rest of the server.
    val preparedOcr = if (browserMode) loadOcr(null) else null
    fun closeOcr() {
        preparedOcr?.let { (pipeline, kie) -> try { kie.close() } finally { pipeline.close() } }
    }
    val agent = try {
        openAgent(warmUp = true, autoConfirm = args.contains("--yes"), actualGemma = actualGemma, browserMode = browserMode)
    } catch (error: Throwable) { closeOcr(); throw error }
    val server = try { HttpServer.create(InetSocketAddress("127.0.0.1", port), 0) }
    catch (error: Throwable) { agent.close(); closeOcr(); throw error }
    // Requests waiting for the shared lock must not consume every worker and starve /api/confirm.
    val workers = Executors.newCachedThreadPool()
    server.executor = workers

    fun endpoint(path: String, method: String, operation: (HttpExchange) -> JsonObject) {
        server.createContext(path) { exchange ->
            try {
                if (exchange.requestURI.path != path) throw BrowserRequestException(404, "경로를 찾지 못했습니다.")
                Web.method(exchange, method); Web.checkOrigin(exchange)
                Web.json(exchange, 200, operation(exchange))
            } catch (error: Throwable) { Web.failed(exchange, error) }
        }
    }
    server.createContext("/") { exchange ->
        try {
            if (exchange.requestURI.path != "/") throw BrowserRequestException(404, "경로를 찾지 못했습니다.")
            Web.method(exchange, "GET")
            Web.send(exchange, 200, "text/html; charset=utf-8", page())
        } catch (error: Throwable) { Web.failed(exchange, error) }
    }
    endpoint("/api/status", "GET") { synchronized(Web.lock) { statusJson(agent) } }
    endpoint("/api/reset", "POST") {
        synchronized(Web.lock) {
            runBlocking { agent.kernel.resetSession() }
            agent.browserDrafts.clear()
            buildJsonObject { put("ok", true) }
        }
    }
    endpoint("/api/cards", "GET") { exchange ->
        requireBrowser(agent)
        synchronized(Web.lock) { listCards(agent, Web.query(exchange)) }
    }
    // HttpServer contexts select a path prefix, so this one handles both exact GET and POST.
    server.createContext("/api/card") { exchange ->
        try {
            if (exchange.requestURI.path != "/api/card") throw BrowserRequestException(404, "경로를 찾지 못했습니다.")
            Web.checkOrigin(exchange); requireBrowser(agent)
            val result = when (exchange.requestMethod) {
                "GET" -> synchronized(Web.lock) {
                    val id = Web.query(exchange)["id"].orEmpty()
                    val card = runBlocking { agent.repository.getById(id) }
                        ?: throw BrowserRequestException(404, "명함을 찾지 못했습니다.")
                    buildJsonObject { put("card", cardToJson(card)) }
                }
                "POST" -> {
                    val body = Web.body(exchange)
                    val confirmed = (body["confirmed"] as? JsonPrimitive)?.booleanOrNull == true
                    if (!confirmed) throw BrowserRequestException(400, "저장 또는 수정 확인이 필요합니다.")
                    val card = cardFromJson(body["card"] as? JsonObject
                        ?: throw BrowserRequestException(400, "명함 정보가 필요합니다."))
                    synchronized(Web.lock) {
                        val saved = runBlocking { agent.browserCards.save(card, confirmed = true) }
                        buildJsonObject { put("card", cardToJson(saved)); put("cards", agent.repository.count()) }
                    }
                }
                else -> throw BrowserRequestException(405, "GET 또는 POST 요청만 사용할 수 있습니다.")
            }
            Web.json(exchange, 200, result)
        } catch (error: Throwable) { Web.failed(exchange, error) }
    }
    endpoint("/api/confirm", "POST") { exchange ->
        requireBrowser(agent)
        val body = Web.body(exchange)
        val id = (body["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw BrowserRequestException(400, "확인 요청 ID가 필요합니다.")
        val approved = (body["approved"] as? JsonPrimitive)?.booleanOrNull
            ?: throw BrowserRequestException(400, "승인 또는 거절 값이 필요합니다.")
        // Never acquire Web.lock here: the active turn is waiting for this response while owning it.
        if (!agent.browserConfirmations.resolve(id, approved)) {
            throw BrowserRequestException(409, "이미 끝났거나 만료된 확인 요청입니다.")
        }
        buildJsonObject { put("ok", true) }
    }
    endpoint("/api/ocr", "POST") { exchange ->
        val image = Web.bytes(exchange)
        if (image.isEmpty()) throw BrowserRequestException(400, "이미지가 비어 있습니다.")
        val save = Web.query(exchange)["save"] == "true"
        synchronized(Web.lock) { runOcrUpload(agent, image, save, preparedOcr) }
    }
    server.createContext("/api/turn") { exchange ->
        var stream: Web.Stream? = null
        try {
            if (exchange.requestURI.path != "/api/turn") throw BrowserRequestException(404, "경로를 찾지 못했습니다.")
            Web.method(exchange, "GET"); Web.checkOrigin(exchange)
            val text = Web.query(exchange)["text"].orEmpty().trim()
            if (text.isEmpty() || text.length > 10_000) throw BrowserRequestException(400, "질문을 1~10,000자로 입력해 주세요.")
            val active = Web.Stream(exchange)
            active.open(); stream = active
            runTurnStream(agent, text, active)
        } catch (error: Throwable) {
            val active = stream
            if (active == null) Web.failed(exchange, error)
            else {
                System.err.println("web: " + error.stackTraceToString())
                runCatching { active.emit(buildJsonObject {
                    put("type", "done"); put("failed", true); put("ms", 0)
                    put("answer", "실행 실패: " + (error.message ?: error::class.java.simpleName))
                    listOf("tools", "cardIds", "toolArguments", "drafts", "actions").forEach { put(it, JsonArray(emptyList())) }
                }) }
            }
        } finally { stream?.close() }
    }

    Runtime.getRuntime().addShutdownHook(Thread {
        agent.browserConfirmations.detach()
        server.stop(0); workers.shutdownNow()
        synchronized(Web.lock) { try { agent.close() } finally { closeOcr() } }
    })
    server.start()
    println("HJP ${if (browserMode) "브라우저 라이브 시연" else "웹 테스트"}: http://127.0.0.1:$port")
    println(if (actualGemma) "실제 배포 Gemma / Python LiteRT-LM CPU" else "규칙 게이트웨이 --rules (모델 품질 검증 아님)")
    println("임베더: " + agent.embedderStatus)
    parityNotes(agent).forEach { println("  · $it") }
    println("종료: Ctrl+C")
}
