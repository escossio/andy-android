package io.github.escossio.andy.sdk.clientapi

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class MemoryEvidence(val id: String, val revision: String, val excerpt: String)
data class MemoryAnswer(val status: String, val answer: String?, val evidence: List<MemoryEvidence>, val correlationId: String)
data class MemorySourceScope(val scopeRef: String, val messageId: String)

interface ClientContextClient {
    suspend fun query(session: ClientSessionCredential, scopeRef: String, question: String): MemoryAnswer
    suspend fun enrollLatest(session: ClientSessionCredential): MemorySourceScope = throw ContextQueryRejected(503)
    suspend fun grant(session: ClientSessionCredential, source: MemorySourceScope, decisionRef: String, expiresAt: Instant): Unit =
        throw ContextQueryRejected(503)
}

class ContextQueryRejected(val statusCode: Int) : Exception("CONTEXT_HTTP_$statusCode")

/** The existing API origin and an opaque scope locator; neither grants authority. */
class OwnerMemoryConfiguration private constructor(val endpoint: String, val scopeRef: String) {
    companion object {
        fun resolve(endpoint: String, scopeRef: String): OwnerMemoryConfiguration? {
            if (!scopeRef.matches(Regex("^ctx_[0-9a-f]{64}$"))) return null
            return runCatching {
                OwnerMemoryConfiguration(contextRoot(endpoint).toString().trimEnd('/'), scopeRef)
            }.getOrNull()
        }

        /** A valid origin permits showing consent UI, never an automatic query. */
        fun forConsent(endpoint: String): OwnerMemoryConfiguration? = runCatching {
            OwnerMemoryConfiguration(contextRoot(endpoint).toString().trimEnd('/'), "")
        }.getOrNull()
    }
}

/** Explicit lab configuration. No production fallback and no credentials here. */
class LabMemoryConfiguration private constructor(val endpoint: String, val scopeRef: String) {
    companion object {
        /** Enrollment needs an isolated origin before an OWNER scope can exist. */
        fun resolveOrigin(enabled: Boolean, endpoint: String, nonLabEndpoint: String): String? {
            if (!enabled) return null
            return runCatching {
                val root = contextRoot(endpoint)
                if (nonLabEndpoint.isNotBlank()) {
                    val other = nonLabEndpoint.toHttpUrl()
                    require(root.host != other.host) { "LAB_ORIGIN_MUST_BE_DISTINCT" }
                }
                root.toString().trimEnd('/')
            }.getOrNull()
        }

        fun resolve(enabled: Boolean, endpoint: String, scopeRef: String, nonLabEndpoint: String): LabMemoryConfiguration? {
            val origin = resolveOrigin(enabled, endpoint, nonLabEndpoint) ?: return null
            if (!scopeRef.matches(Regex("^ctx_[0-9a-f]{64}$"))) return null
            return LabMemoryConfiguration(origin, scopeRef)
        }
    }
}

private fun contextRoot(value: String) = value.toHttpUrl().also {
    require(it.isHttps && it.username.isEmpty() && it.password.isEmpty())
    require(it.encodedPath == "/" && it.query == null && it.fragment == null)
}

internal fun contextHttp(base: OkHttpClient = OkHttpClient()): OkHttpClient = base.newBuilder()
    .connectTimeout(5, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS)
    .followRedirects(false).followSslRedirects(false).build()

/** Reuse session contracts while also refusing redirects during experimental issuance. */
fun labClientSessionClient(baseUrl: String): ClientSessionClient = AttentionRouterClientSessionClient(
    baseUrl, OkHttpClientSessionTransport(baseUrl, contextHttp()),
)

fun labHumanAuthClient(baseUrl: String): HumanAuthClient = AttentionRouterHumanAuthClient(
    baseUrl, OkHttpHumanAuthTransport(baseUrl, contextHttp()),
)

fun labDeviceBootstrapClient(baseUrl: String): DeviceBootstrapClient = AttentionRouterDeviceBootstrapClient(
    baseUrl, OkHttpHumanAuthTransport(baseUrl, contextHttp()),
)

class AttentionRouterClientContextClient internal constructor(baseUrl: String, http: OkHttpClient) : ClientContextClient {
    constructor(baseUrl: String) : this(baseUrl, OkHttpClient())
    private val root = contextRoot(baseUrl)
    private val client = contextHttp(http)

    override suspend fun query(session: ClientSessionCredential, scopeRef: String, question: String): MemoryAnswer {
        require(scopeRef.matches(Regex("^ctx_[0-9a-f]{64}$")))
        require(question.trim().length in 1..1000)
        val payload = buildJsonObject { put("scope_ref", scopeRef); put("question", question.trim()) }
        return parseMemoryAnswer(post(session, "/api/v1/client/context/query", payload, 200, 16_384))
    }

    override suspend fun enrollLatest(session: ClientSessionCredential): MemorySourceScope {
        val payload = buildJsonObject { put("selection", "latest_owner_direct_text") }
        val body = post(session, "/api/v1/context/source-consent/scope/enroll", payload, 200, 4096)
        val obj = Json.parseToJsonElement(body).jsonObject
        require(obj.keys == setOf("scope_ref", "message_id"))
        val scope = obj.getValue("scope_ref").jsonPrimitive.also { require(it.isString) }.content
        val message = obj.getValue("message_id").jsonPrimitive.also { require(it.isString) }.content
        require(scope.matches(Regex("^ctx_[0-9a-f]{64}$")))
        require(message.matches(Regex("^[A-Za-z0-9_-]{1,64}$")))
        return MemorySourceScope(scope, message)
    }

    override suspend fun grant(session: ClientSessionCredential, source: MemorySourceScope, decisionRef: String, expiresAt: Instant) {
        require(source.scopeRef.matches(Regex("^ctx_[0-9a-f]{64}$")))
        require(source.messageId.matches(Regex("^[A-Za-z0-9_-]{1,64}$")))
        require(decisionRef.matches(Regex("^[A-Za-z0-9_:-]{1,120}$")))
        val now = Instant.now()
        require(expiresAt.isAfter(now) && !expiresAt.isAfter(now.plusSeconds(900)))
        val payload = buildJsonObject {
            put("scope_ref", source.scopeRef)
            put("message_id", source.messageId)
            put("decision_ref", decisionRef)
            put("expires_at", expiresAt.toString())
            put("retention", buildJsonObject {
                for (layer in listOf("source", "transcription", "embedding", "episode", "hypothesis", "journal", "backup")) {
                    put(layer, expiresAt.toString())
                }
            })
        }
        post(session, "/api/v1/context/source-consent/grant", payload, 204, 0)
    }

    private suspend fun post(session: ClientSessionCredential, path: String, payload: JsonObject, expected: Int, limit: Long): String {
        require(Instant.now().isBefore(session.expiresAt))
        return session.withToken { token ->
            val request = Request.Builder().url(root.newBuilder().encodedPath(path).build())
                .header("Authorization", "Bearer $token")
                .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
            suspendCancellableCoroutine { continuation ->
                val call = client.newCall(request)
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, error: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val result = response.use {
                                if (it.code != expected) throw ContextQueryRejected(it.code)
                                val source = requireNotNull(it.body).source()
                                source.request(limit + 1)
                                require(source.buffer.size <= limit) { "CONTEXT_RESPONSE_TOO_LARGE" }
                                source.readUtf8()
                            }
                            if (continuation.isActive) continuation.resume(result)
                        } catch (error: Exception) {
                            if (continuation.isActive) continuation.resumeWithException(error)
                        }
                    }
                })
            }
        }
    }
}

internal fun parseMemoryAnswer(body: String): MemoryAnswer {
    val obj = Json.parseToJsonElement(body).jsonObject
    val version = obj["contract_version"]?.jsonPrimitive?.content
    require(version in setOf("1", "2"))
    val status = obj.getValue("status").jsonPrimitive.content
    require(status in setOf("ANSWERED", "INSUFFICIENT_EVIDENCE", "AMBIGUOUS", "UNAVAILABLE"))
    val evidence = obj.getValue("evidence").jsonArray.map { item ->
        val e = item.jsonObject
        val id = e.getValue("evidence_id").jsonPrimitive.content
        val revision = if (version == "1") {
            e.getValue("revision").jsonPrimitive.int.also { require(it > 0) }.toString()
        } else {
            require(e["origin"]?.jsonPrimitive?.content == "whatsapp-direct-owner-text")
            e.getValue("revision").jsonPrimitive.content.also {
                require(it.matches(Regex("^[A-Za-z0-9_-]{1,128}$")))
            }
        }
        val excerpt = e.getValue("excerpt").jsonPrimitive.content
        require(id.matches(if (version == "1") Regex("^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$")
            else Regex("^[A-Za-z0-9_-]{1,64}$")))
        require(excerpt.isNotBlank())
        MemoryEvidence(id, revision, excerpt)
    }
    val answer = obj["answer"]?.jsonPrimitive?.contentOrNull
    require(status != "ANSWERED" || (!answer.isNullOrBlank() && evidence.isNotEmpty()))
    require(status !in setOf("INSUFFICIENT_EVIDENCE", "UNAVAILABLE") || (answer == null && evidence.isEmpty()))
    require(status != "AMBIGUOUS" || answer == null)
    val correlation = obj.getValue("correlation_id").jsonPrimitive.content
    require(correlation.isNotBlank() && correlation.length <= 128)
    return MemoryAnswer(status, answer, evidence, correlation)
}
