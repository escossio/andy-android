package io.github.escossio.andy

import io.github.escossio.andy.sdk.clientapi.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class ContextQueryCoordinatorTest {
    private val scopeRef = "ctx_" + "a".repeat(64)
    private fun session(
        id: Char = 's', tenant: String = "synthetic-tenant", human: Char = 'h',
        device: Char = 'd', expires: Instant = Instant.now().plusSeconds(300),
    ) = ClientSessionCredential(
        "cst_" + "s".repeat(43), "csn_" + id.toString().repeat(24), expires,
        "hid_" + human.toString().repeat(24), "cdev_" + device.toString().repeat(24), tenant,
    )
    private fun answer(value: String = "Synthetic answer") = MemoryAnswer(
        "ANSWERED", value,
        listOf(MemoryEvidence("11111111-1111-4111-8111-111111111111", "2", "Synthetic evidence")),
        "synthetic-correlation",
    )
    private fun client(block: suspend (ClientSessionCredential, String, String) -> MemoryAnswer) =
        object : ClientContextClient {
            override suspend fun query(session: ClientSessionCredential, scopeRef: String, question: String) =
                block(session, scopeRef, question)
        }

    @Test fun validQueryPreservesAnswerEvidenceAndCorrelation() = runBlocking {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val credential = session()
            val expected = answer()
            val coordinator = ContextQueryCoordinator(client { received, scope, question ->
                assertSame(credential, received)
                assertEquals(scopeRef, scope)
                assertEquals("Synthetic question", question)
                expected
            }, scopeRef, { credential }, work)
            coordinator.submit("Synthetic question")
            assertEquals(expected, coordinator.state.value.answer)
            assertFalse(coordinator.state.value.busy)
            coordinator.invalidate()
            assertEquals(ContextQueryState(), coordinator.state.value)
        } finally { work.cancel() }
    }

    @Test fun absentOrMalformedScopeNeverCallsClient() = runBlocking {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var calls = 0
            for (scope in listOf("", "ctx_invalid")) {
                val coordinator = ContextQueryCoordinator(client { _, _, _ -> calls++; answer() },
                    scope, { session() }, work)
                coordinator.submit("Synthetic question")
                assertNull(coordinator.state.value.answer)
                assertNotNull(coordinator.state.value.error)
                assertFalse(coordinator.state.value.busy)
            }
            assertEquals(0, calls)
        } finally { work.cancel() }
    }

    @Test fun missingOrExpiredSessionNeverCallsClient() = runBlocking {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var calls = 0
            for (credential in listOf(null, session(expires = Instant.EPOCH))) {
                val coordinator = ContextQueryCoordinator(client { _, _, _ -> calls++; answer() },
                    scopeRef, { credential }, work)
                coordinator.submit("Synthetic question")
                assertNull(coordinator.state.value.answer)
                assertNotNull(coordinator.state.value.error)
            }
            assertEquals(0, calls)
        } finally { work.cancel() }
    }

    @Test fun changedAuthorityOrExpirySuppressesDelivery() = runBlocking {
        for (changed in listOf(null, session(id = 'x'), session(tenant = "other-tenant"),
            session(human = 'x'), session(device = 'x'), session(expires = Instant.EPOCH))) {
            val work = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            try {
                val response = CompletableDeferred<MemoryAnswer>()
                var current: ClientSessionCredential? = session()
                val coordinator = ContextQueryCoordinator(client { _, _, _ -> response.await() },
                    scopeRef, { current }, work)
                coordinator.submit("Synthetic question")
                assertTrue(coordinator.state.value.busy)
                current = changed
                response.complete(answer())
                assertNull(coordinator.state.value.answer)
                assertNotNull(coordinator.state.value.error)
                assertFalse(coordinator.state.value.busy)
            } finally { work.cancel() }
        }
    }

    @Test fun invalidationDiscardsLateNonCancellableResponse() = runBlocking {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val response = CompletableDeferred<MemoryAnswer>()
            val credential = session()
            val coordinator = ContextQueryCoordinator(client { _, _, _ ->
                withContext(NonCancellable) { response.await() }
            }, scopeRef, { credential }, work)
            coordinator.submit("Synthetic question")
            assertTrue(coordinator.state.value.busy)
            coordinator.invalidate()
            response.complete(answer())
            assertEquals(ContextQueryState(), coordinator.state.value)
        } finally { work.cancel() }
    }

    @Test fun olderReplyCannotOverwriteNewerReply() = runBlocking {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val old = CompletableDeferred<MemoryAnswer>()
            var calls = 0
            val credential = session()
            val latest = answer("Latest synthetic answer")
            val coordinator = ContextQueryCoordinator(client { _, _, _ ->
                if (++calls == 1) withContext(NonCancellable) { old.await() } else latest
            }, scopeRef, { credential }, work)
            coordinator.submit("First question")
            coordinator.submit("Second question")
            assertEquals(latest, coordinator.state.value.answer)
            old.complete(answer("Old synthetic answer"))
            assertEquals(latest, coordinator.state.value.answer)
        } finally { work.cancel() }
    }

    @Test fun authorizationStalenessAndInfrastructureRemainFailures() = runBlocking {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            for (code in listOf(401, 403, 409, 503)) {
                val coordinator = ContextQueryCoordinator(client { _, _, _ -> throw ContextQueryRejected(code) },
                    scopeRef, { session() }, work)
                coordinator.submit("Synthetic question")
                assertNull(coordinator.state.value.answer)
                assertNotNull(coordinator.state.value.error)
                assertFalse(coordinator.state.value.busy)
            }
        } finally { work.cancel() }
    }

    @Test fun explicitAuthorizationThenQueryUsesOnlySelectedSource() = runBlocking {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var enrolled = 0
            var grants = 0
            var queries = 0
            val credential = session()
            val source = MemorySourceScope(scopeRef, "synthetic-new-message")
            val api = object : ClientContextClient {
                override suspend fun enrollLatest(session: ClientSessionCredential): MemorySourceScope {
                    assertSame(credential, session); enrolled++; return source
                }
                override suspend fun grant(session: ClientSessionCredential, received: MemorySourceScope, decisionRef: String, expiresAt: Instant) {
                    assertSame(credential, session); assertEquals(source, received)
                    assertTrue(decisionRef.startsWith("andy-owner-text:"))
                    assertTrue(expiresAt.isAfter(Instant.now()) && !expiresAt.isAfter(Instant.now().plusSeconds(900)))
                    grants++
                }
                override suspend fun query(session: ClientSessionCredential, receivedScope: String, question: String): MemoryAnswer {
                    assertSame(credential, session); assertEquals(scopeRef, receivedScope); queries++; return answer()
                }
            }
            val coordinator = ContextQueryCoordinator(api, "", { credential }, work)
            assertEquals(0, enrolled)
            coordinator.authorizeLatest()
            assertEquals(1, enrolled); assertEquals(1, grants); assertEquals(0, queries)
            assertNotNull(coordinator.state.value.consentExpiresAt)
            coordinator.submit("Synthetic new message question")
            assertEquals(1, queries)
            assertEquals(answer(), coordinator.state.value.answer)
        } finally { work.cancel() }
    }

    @Test fun latestSourceRefusalDoesNotGrantOrSelectOlderSource() = runBlocking {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var grants = 0
            var queries = 0
            val api = object : ClientContextClient {
                override suspend fun enrollLatest(session: ClientSessionCredential): MemorySourceScope = throw ContextQueryRejected(409)
                override suspend fun grant(session: ClientSessionCredential, source: MemorySourceScope, decisionRef: String, expiresAt: Instant) { grants++ }
                override suspend fun query(session: ClientSessionCredential, scopeRef: String, question: String): MemoryAnswer { queries++; return answer() }
            }
            val coordinator = ContextQueryCoordinator(api, "", { session() }, work)
            coordinator.authorizeLatest()
            assertNotNull(coordinator.state.value.error)
            assertNull(coordinator.state.value.consentExpiresAt)
            coordinator.submit("Synthetic question")
            assertEquals(0, grants); assertEquals(0, queries)
        } finally { work.cancel() }
    }

    @Test fun changedSessionBetweenEnrollmentAndGrantPreventsDecision() = runBlocking {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var credential = session()
            var grants = 0
            val api = object : ClientContextClient {
                override suspend fun enrollLatest(session: ClientSessionCredential): MemorySourceScope {
                    credential = this@ContextQueryCoordinatorTest.session(id = 'x')
                    return MemorySourceScope(scopeRef, "synthetic-new-message")
                }
                override suspend fun grant(session: ClientSessionCredential, source: MemorySourceScope, decisionRef: String, expiresAt: Instant) { grants++ }
                override suspend fun query(session: ClientSessionCredential, scopeRef: String, question: String) = answer()
            }
            val coordinator = ContextQueryCoordinator(api, "", { credential }, work)
            coordinator.authorizeLatest()
            assertEquals(0, grants)
            assertNull(coordinator.state.value.consentExpiresAt)
            assertNotNull(coordinator.state.value.error)
        } finally { work.cancel() }
    }

    @Test fun uncertainGrantRetriesSameDecisionWithoutSelectingAnotherMessage() = runBlocking {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var enrollments = 0
            val decisions = mutableListOf<Triple<MemorySourceScope, String, Instant>>()
            val credential = session()
            val api = object : ClientContextClient {
                override suspend fun enrollLatest(session: ClientSessionCredential): MemorySourceScope {
                    enrollments++; return MemorySourceScope(scopeRef, "synthetic-new-message")
                }
                override suspend fun grant(session: ClientSessionCredential, source: MemorySourceScope, decisionRef: String, expiresAt: Instant) {
                    decisions += Triple(source, decisionRef, expiresAt)
                    if (decisions.size == 1) throw java.io.IOException("Synthetic transport failure")
                }
                override suspend fun query(session: ClientSessionCredential, scopeRef: String, question: String) = answer()
            }
            val coordinator = ContextQueryCoordinator(api, "", { credential }, work)
            coordinator.authorizeLatest()
            assertNull(coordinator.state.value.consentExpiresAt)
            coordinator.authorizeLatest()
            assertEquals(1, enrollments)
            assertEquals(2, decisions.size)
            assertEquals(decisions[0], decisions[1])
            assertNotNull(coordinator.state.value.consentExpiresAt)
        } finally { work.cancel() }
    }

    @Test fun changedOwnerCannotUseRememberedSourceLocator() = runBlocking {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            var credential = session()
            var queries = 0
            val api = object : ClientContextClient {
                override suspend fun enrollLatest(session: ClientSessionCredential) = MemorySourceScope(scopeRef, "synthetic-new-message")
                override suspend fun grant(session: ClientSessionCredential, source: MemorySourceScope, decisionRef: String, expiresAt: Instant) { }
                override suspend fun query(session: ClientSessionCredential, scopeRef: String, question: String): MemoryAnswer { queries++; return answer() }
            }
            val coordinator = ContextQueryCoordinator(api, "", { credential }, work)
            coordinator.authorizeLatest()
            credential = session(tenant = "other-tenant")
            coordinator.invalidate()
            coordinator.submit("Synthetic question")
            assertEquals(0, queries)
            assertNull(coordinator.state.value.answer)
        } finally { work.cancel() }
    }
}
