package io.github.escossio.andy.sdk.clientapi

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.time.Instant
import java.util.concurrent.TimeUnit

data class MemoryEvidence(val id: String, val revision: Int, val excerpt: String)
data class MemoryAnswer(val status: String, val answer: String?, val evidence: List<MemoryEvidence>, val correlationId: String)

// Candidate SDK source. No command API, enrollment or credential creation.
class AttentionRouterClientContextClient(baseUrl: String) {
    private val root = baseUrl.trimEnd('/').also { require(it.startsWith("https://")) }
    private val http = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build()

    suspend fun query(session: ClientSessionCredential, scopeRef: String, question: String): MemoryAnswer {
        require(Instant.now().isBefore(session.expiresAt))
        require(scopeRef.matches(Regex("^ctx_[A-Za-z0-9_-]{32,96}$")))
        require(question.trim().length in 1..1000)
        return session.withToken { token -> withContext(Dispatchers.IO) {
            val payload = buildJsonObject { put("scope_ref", scopeRef); put("question", question.trim()) }
            val request = Request.Builder().url("$root/api/v1/client/context/query")
                .header("Authorization", "Bearer $token")
                .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
            http.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "CONTEXT_HTTP_${response.code}" }
                val body = requireNotNull(response.body)
                val source = body.source()
                source.request(16_385)
                require(source.buffer.size <= 16_384) { "CONTEXT_RESPONSE_TOO_LARGE" }
                val obj = Json.parseToJsonElement(source.readUtf8()).jsonObject
                require(obj["contract_version"]?.jsonPrimitive?.content == "1")
                val status = obj.getValue("status").jsonPrimitive.content
                require(status in setOf("ANSWERED", "INSUFFICIENT_EVIDENCE", "AMBIGUOUS", "UNAVAILABLE"))
                val evidence = obj.getValue("evidence").jsonArray.map { item ->
                    val e = item.jsonObject
                    MemoryEvidence(e.getValue("evidence_id").jsonPrimitive.content,
                        e.getValue("revision").jsonPrimitive.int, e.getValue("excerpt").jsonPrimitive.content)
                }
                val answer = obj["answer"]?.jsonPrimitive?.contentOrNull
                require(status != "ANSWERED" || (!answer.isNullOrBlank() && evidence.isNotEmpty()))
                MemoryAnswer(status, answer, evidence, obj.getValue("correlation_id").jsonPrimitive.content)
            }
        } }
    }
}
