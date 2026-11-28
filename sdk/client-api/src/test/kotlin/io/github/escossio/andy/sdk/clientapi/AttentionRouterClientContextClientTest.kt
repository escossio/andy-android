package io.github.escossio.andy.sdk.clientapi

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class AttentionRouterClientContextClientTest {
    private val scope = "ctx_" + "a".repeat(64)
    private fun session() = ClientSessionCredential(
        "cst_" + "s".repeat(43), "csn_" + "s".repeat(24), Instant.now().plusSeconds(60),
        "hid_" + "h".repeat(24), "cdev_" + "d".repeat(24), "synthetic-tenant",
    )
    // V0/M1 contract 1; synthetic evidence, not a cached answer path in the app.
    private val answered = """{
      "contract_version":"1","status":"ANSWERED","answer":"O carro de Roberto é azul.",
      "evidence":[{"evidence_id":"11111111-1111-4111-8111-111111111111",
        "information_id":"22222222-2222-4222-8222-222222222222","revision":1,
        "excerpt":"Roberto possui um veículo azul.","origin":"synthetic-manual",
        "recorded_at":"2026-01-01T00:00:00Z"}],"correlation_id":"synthetic-correlation"} """.trim()

    @Test fun invalidOriginsAndMissingLabConfigurationFailClosed() {
        for (endpoint in listOf("", "http://example.invalid", "https://user:pass@example.invalid",
            "https://example.invalid/path", "https://example.invalid/?target=other", "https://example.invalid/#fragment")) {
            assertNull(LabMemoryConfiguration.resolve(true,endpoint,scope,""))
            assertNull(LabMemoryConfiguration.resolveOrigin(true,endpoint,""))
        }
        assertNull(LabMemoryConfiguration.resolve(false,"https://lab.example.invalid",scope,""))
        assertNull(LabMemoryConfiguration.resolve(true,"https://lab.example.invalid","", ""))
        assertNull(LabMemoryConfiguration.resolve(true,"https://example.invalid",scope,"https://example.invalid"))
        assertNotNull(LabMemoryConfiguration.resolve(true,"https://lab.example.invalid",scope,"https://example.invalid"))
    }

    @Test fun existingAndyUsesItsOwnOriginAndRequiresAnExplicitScope() {
        val origin = "https://example.invalid"
        val configuration = OwnerMemoryConfiguration.resolve(origin, scope)!!
        assertEquals(origin, configuration.endpoint)
        assertEquals(scope, configuration.scopeRef)
        for (missing in listOf("", "ctx_wrong", "ctx_" + "z".repeat(64))) {
            assertNull(OwnerMemoryConfiguration.resolve(origin, missing))
        }
        for (invalid in listOf("", "http://example.invalid", "https://user:pass@example.invalid",
            "https://example.invalid/path", "https://example.invalid/?other=1", "https://example.invalid/#fragment")) {
            assertNull(OwnerMemoryConfiguration.resolve(invalid, scope))
        }
    }

    @Test fun onboardingOriginDoesNotRequireMemoryScope() {
        val endpoint = "https://lab.example.invalid"
        val other = "https://example.invalid"
        assertEquals(endpoint, LabMemoryConfiguration.resolveOrigin(true, endpoint, other))
        for (missing in listOf("", "ctx_wrong", "ctx_" + "z".repeat(64))) {
            assertNull(LabMemoryConfiguration.resolve(true, endpoint, missing, other))
        }
        assertNotNull(LabMemoryConfiguration.resolve(true, endpoint, scope, other))
        assertNull(LabMemoryConfiguration.resolveOrigin(false, endpoint, other))
        assertNull(LabMemoryConfiguration.resolveOrigin(true, other, other))
    }

    @Test fun requestUsesContextContractAndRealSessionCredential() = runBlocking {
        var calls = 0
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            val request = chain.request()
            assertEquals("example.invalid", request.url.host)
            assertEquals("/api/v1/client/context/query", request.url.encodedPath)
            assertEquals("POST",request.method)
            assertEquals("Bearer cst_" + "s".repeat(43),request.header("Authorization"))
            val buffer = okio.Buffer()
            request.body!!.writeTo(buffer)
            val payload = buffer.readUtf8()
            assertTrue(payload.contains("scope_ref"))
            assertTrue(payload.contains("Qual é a cor do carro de Roberto?"))
            assertFalse(payload.contains("tenant_id"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(answered.toResponseBody()).build()
        }.build()
        val result = AttentionRouterClientContextClient(OwnerMemoryConfiguration.resolve("https://example.invalid", scope)!!.endpoint,transport)
            .query(session(),scope,"Qual é a cor do carro de Roberto?")
        assertEquals(1,calls)
        assertEquals("O carro de Roberto é azul.",result.answer)
        assertEquals("1",result.evidence.single().revision)
        assertEquals("11111111-1111-4111-8111-111111111111",result.evidence.single().id)
    }

    @Test fun existingSourceRevisionIsPreservedWithoutInventingAnInteger() {
        val source = """{"contract_version":"2","status":"ANSWERED","answer":"Mensagem sintética",
          "evidence":[{"evidence_id":"source-synthetic","revision":"revision-synthetic",
          "excerpt":"Mensagem sintética","origin":"whatsapp-direct-owner-text"}],
          "correlation_id":"synthetic"}"""
        val result = parseMemoryAnswer(source)
        assertEquals("revision-synthetic", result.evidence.single().revision)
        assertEquals("source-synthetic", result.evidence.single().id)
        for (invalid in listOf(source.replace("revision-synthetic", ""),
            source.replace("whatsapp-direct-owner-text", "unknown-source"),
            source.replace("source-synthetic", "invalid/source"))) {
            assertTrue(runCatching { parseMemoryAnswer(invalid) }.isFailure)
        }
    }

    @Test fun redirectsAreDisabledAndNeverAnAnswer() = runBlocking {
        val strict = contextHttp()
        assertFalse(strict.followRedirects)
        assertFalse(strict.followSslRedirects)
        var calls = 0
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(302).message("Redirect")
                .header("Location","https://other.example.invalid").body("".toResponseBody()).build()
        }.build()
        try {
            AttentionRouterClientContextClient("https://lab.example.invalid",transport)
                .query(session(),scope,"Onde Nina trabalha?")
            fail("Redirect accepted")
        } catch (failure: ContextQueryRejected) { assertEquals(302,failure.statusCode) }
        assertEquals(1,calls)
    }

    @Test fun abstentionAndInfrastructureRemainDistinct() {
        for (status in listOf("INSUFFICIENT_EVIDENCE","UNAVAILABLE","AMBIGUOUS")) {
            val result = parseMemoryAnswer("""{"contract_version":"1","status":"$status","answer":null,"evidence":[],"correlation_id":"synthetic"}""")
            assertEquals(status,result.status)
            assertNull(result.answer)
        }
    }

    @Test fun invalidEvidenceAndVersionsAreRejected() {
        for (invalid in listOf(answered.replace("\"revision\":1","\"revision\":0"),
            answered.replace("\"contract_version\":\"1\"","\"contract_version\":\"2\""),
            answered.replace("ANSWERED","INSUFFICIENT_EVIDENCE"))) {
            try { parseMemoryAnswer(invalid); fail("Invalid contract accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }

    @Test fun infrastructureHttpDoesNotBecomeAbstention() = runBlocking {
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(503).message("Unavailable")
                .body("".toResponseBody()).build()
        }.build()
        try {
            AttentionRouterClientContextClient("https://lab.example.invalid",transport)
                .query(session(),scope,"Onde Nina trabalha?")
            fail("Infrastructure failure accepted")
        } catch (failure: ContextQueryRejected) { assertEquals(503,failure.statusCode) }
    }

    @Test fun explicitConsentUsesCurrentOriginSessionAndExactlyReturnedSource() = runBlocking {
        val paths = mutableListOf<String>()
        val until = Instant.now().plusSeconds(899)
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            paths += request.url.encodedPath
            assertEquals("example.invalid", request.url.host)
            assertEquals("Bearer cst_" + "s".repeat(43), request.header("Authorization"))
            val buffer = okio.Buffer()
            request.body!!.writeTo(buffer)
            val body = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            val enrollment = request.url.encodedPath.endsWith("/scope/enroll")
            if (enrollment) {
                assertEquals(setOf("selection"), body.keys)
                assertEquals("latest_owner_direct_text", body.getValue("selection").jsonPrimitive.content)
            } else {
                assertEquals("/api/v1/context/source-consent/grant", request.url.encodedPath)
                assertEquals(scope, body.getValue("scope_ref").jsonPrimitive.content)
                assertEquals("synthetic-message", body.getValue("message_id").jsonPrimitive.content)
                assertEquals("synthetic-decision", body.getValue("decision_ref").jsonPrimitive.content)
                val retention = body.getValue("retention").jsonObject
                assertEquals(setOf("source", "transcription", "embedding", "episode", "hypothesis", "journal", "backup"), retention.keys)
                assertTrue(retention.values.all { it.jsonPrimitive.content == until.toString() })
                assertEquals(until.toString(), body.getValue("expires_at").jsonPrimitive.content)
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(if (enrollment) 200 else 204).message("OK")
                .body((if (enrollment) """{"scope_ref":"$scope","message_id":"synthetic-message"}""" else "").toResponseBody()).build()
        }.build()
        val api = AttentionRouterClientContextClient("https://example.invalid", transport)
        val credential = session()
        val source = api.enrollLatest(credential)
        api.grant(credential, source, "synthetic-decision", until)
        assertEquals(listOf("/api/v1/context/source-consent/scope/enroll", "/api/v1/context/source-consent/grant"), paths)
        assertNotNull(OwnerMemoryConfiguration.forConsent("https://example.invalid"))
        assertNull(OwnerMemoryConfiguration.forConsent("http://example.invalid"))
    }

    @Test fun enrollmentRejectsMalformedOrOverbroadMetadataWithoutReturningContent() = runBlocking {
        for (body in listOf(
            """{"scope_ref":"$scope","message_id":123}""",
            """{"scope_ref":"$scope","message_id":""}""",
            """{"scope_ref":"$scope","message_id":"synthetic","content":"not permitted"}""",
            """{"scope_ref":"invalid","message_id":"synthetic"}""",
        )) {
            val transport = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody()).build()
            }.build()
            assertTrue(runCatching { AttentionRouterClientContextClient("https://example.invalid", transport).enrollLatest(session()) }.isFailure)
        }
    }

    @Test fun consentCannotExceedBoundedLifetimeOrAcceptRedirects() = runBlocking {
        var calls = 0
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(302).message("Redirect")
                .header("Location", "https://other.example.invalid").body("".toResponseBody()).build()
        }.build()
        val api = AttentionRouterClientContextClient("https://example.invalid", transport)
        for (deadline in listOf(Instant.EPOCH, Instant.now().plusSeconds(1000))) {
            assertTrue(runCatching { api.grant(session(), MemorySourceScope(scope, "synthetic"), "synthetic", deadline) }.isFailure)
        }
        assertEquals(0, calls)
        try { api.enrollLatest(session()); fail("Redirect accepted") }
        catch (failure: ContextQueryRejected) { assertEquals(302, failure.statusCode) }
        assertEquals(1, calls)
    }
}
