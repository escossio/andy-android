package io.github.escossio.andy

import io.github.escossio.andy.sdk.clientapi.ClientContextClient
import io.github.escossio.andy.sdk.clientapi.ClientSessionCredential
import io.github.escossio.andy.sdk.clientapi.ContextQueryRejected
import io.github.escossio.andy.sdk.clientapi.MemoryAnswer
import io.github.escossio.andy.sdk.clientapi.MemorySourceScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.Instant
import java.util.UUID

data class ContextQueryState(
    val answer: MemoryAnswer? = null, val busy: Boolean = false, val error: String? = null,
    val authorizing: Boolean = false, val consentExpiresAt: Instant? = null,
)

/** Session changes invalidate both the pending request and any already displayed answer. */
class ContextQueryCoordinator(
    private val client: ClientContextClient,
    private val scopeRef: String,
    private val sessionProvider: suspend () -> ClientSessionCredential?,
    private val workScope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(ContextQueryState())
    val state = mutableState.asStateFlow()
    @Volatile private var generation = 0L
    private var pending: Job? = null
    private var selected: MemorySourceScope? = null
    private var selectedOwner: Triple<String, String, String>? = null
    private var consentUntil: Instant? = null
    private data class Decision(
        val sessionId: String, val owner: Triple<String, String, String>,
        val source: MemorySourceScope, val ref: String, val until: Instant,
    )
    private var retryDecision: Decision? = null

    private fun owner(session: ClientSessionCredential) = Triple(session.humanIdentityId, session.tenantId, session.deviceId)
    private fun sameSession(first: ClientSessionCredential, current: ClientSessionCredential?) =
        current != null && first.sessionId == current.sessionId && owner(first) == owner(current) &&
            Instant.now().isBefore(current.expiresAt)

    @Synchronized
    fun invalidate() {
        generation++
        pending?.cancel()
        pending = null
        // An opaque locator may survive a session refresh; it conveys no
        // permission. Queries still authenticate and recheck the current owner.
        mutableState.value = ContextQueryState(consentExpiresAt = consentUntil)
    }

    /** Called only by the owner's explicit, bounded consent action. */
    @Synchronized
    fun authorizeLatest() {
        invalidate()
        val requestGeneration = generation
        mutableState.value = ContextQueryState(busy = true, authorizing = true)
        pending = workScope.launch {
            try {
                val session = sessionProvider() ?: error("SESSION_REQUIRED")
                check(Instant.now().isBefore(session.expiresAt))
                val retry = retryDecision?.takeIf {
                    it.sessionId == session.sessionId && it.owner == owner(session) && Instant.now().isBefore(it.until)
                }
                val decision = retry ?: run {
                    val source = client.enrollLatest(session)
                    check(sameSession(session, sessionProvider()))
                    check(generation == requestGeneration)
                    Decision(session.sessionId, owner(session), source, "andy-owner-text:" + UUID.randomUUID(), Instant.now().plusSeconds(900))
                }
                retryDecision = decision
                check(sameSession(session, sessionProvider()))
                check(generation == requestGeneration)
                client.grant(session, decision.source, decision.ref, decision.until)
                val current = sessionProvider()
                synchronized(this@ContextQueryCoordinator) {
                    if (generation != requestGeneration) return@synchronized
                    check(sameSession(session, current))
                    selected = decision.source
                    selectedOwner = owner(session)
                    consentUntil = decision.until
                    retryDecision = null
                    mutableState.value = ContextQueryState(consentExpiresAt = decision.until)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                synchronized(this@ContextQueryCoordinator) {
                    if (generation == requestGeneration) {
                        mutableState.value = ContextQueryState(error = when ((error as? ContextQueryRejected)?.statusCode) {
                            401, 403 -> "Sessão sem autorização para essa fonte."
                            409, 422 -> "A última mensagem não pôde ser autorizada. Nenhuma anterior foi selecionada."
                            else -> "Autorização não confirmada. Tente novamente."
                        })
                    }
                }
            }
        }
    }

    @Synchronized
    fun submit(question: String) {
        invalidate()
        val currentScope = selected?.scopeRef ?: scopeRef
        if (!currentScope.matches(Regex("^ctx_[0-9a-f]{64}$"))) {
            mutableState.value = ContextQueryState(error = "Escopo de memória ainda não configurado.")
            return
        }
        val requestGeneration = generation
        mutableState.value = ContextQueryState(busy = true, consentExpiresAt = consentUntil)
        pending = workScope.launch {
            try {
                val session = sessionProvider() ?: error("SESSION_REQUIRED")
                check(Instant.now().isBefore(session.expiresAt)) { "SESSION_EXPIRED" }
                if (selected != null) {
                    check(selectedOwner == owner(session) && consentUntil?.let { Instant.now().isBefore(it) } == true)
                }
                val answer = client.query(session, currentScope, question)
                val current = sessionProvider()
                synchronized(this@ContextQueryCoordinator) {
                    if (generation != requestGeneration) return@synchronized
                    mutableState.value = if (sameSession(session, current)) ContextQueryState(answer = answer, consentExpiresAt = consentUntil)
                        else ContextQueryState(error = "A sessão mudou. Consulte novamente.")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                synchronized(this@ContextQueryCoordinator) {
                    if (generation == requestGeneration) {
                        mutableState.value = ContextQueryState(consentExpiresAt = consentUntil, error = when ((error as? ContextQueryRejected)?.statusCode) {
                            401, 403 -> "Sessão ou escopo sem autorização."
                            409 -> "A informação mudou. Consulte novamente."
                            else -> "Memória indisponível. Tente novamente."
                        })
                    }
                }
            }
        }
    }
}
