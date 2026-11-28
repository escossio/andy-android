package io.github.escossio.andy

import io.github.escossio.andy.sdk.clientapi.ClientContextClient
import io.github.escossio.andy.sdk.clientapi.ClientSessionCredential
import io.github.escossio.andy.sdk.clientapi.ContextQueryRejected
import io.github.escossio.andy.sdk.clientapi.MemoryAnswer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.time.Instant

data class ContextQueryState(val answer: MemoryAnswer? = null, val busy: Boolean = false, val error: String? = null)

/** Session changes invalidate both the pending request and any already displayed answer. */
class ContextQueryCoordinator(
    private val client: ClientContextClient,
    private val scopeRef: String,
    private val sessionProvider: suspend () -> ClientSessionCredential?,
    private val workScope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow(ContextQueryState())
    val state = mutableState.asStateFlow()
    private var generation = 0L
    private var pending: Job? = null

    @Synchronized
    fun invalidate() {
        generation++
        pending?.cancel()
        pending = null
        mutableState.value = ContextQueryState()
    }

    @Synchronized
    fun submit(question: String) {
        invalidate()
        if (!scopeRef.matches(Regex("^ctx_[0-9a-f]{64}$"))) {
            mutableState.value = ContextQueryState(error = "Escopo de memória ainda não configurado.")
            return
        }
        val requestGeneration = generation
        mutableState.value = ContextQueryState(busy = true)
        pending = workScope.launch {
            try {
                val session = sessionProvider() ?: error("SESSION_REQUIRED")
                check(Instant.now().isBefore(session.expiresAt)) { "SESSION_EXPIRED" }
                val answer = client.query(session, scopeRef, question)
                val current = sessionProvider()
                synchronized(this@ContextQueryCoordinator) {
                    if (generation != requestGeneration) return@synchronized
                    val same = current != null && current.sessionId == session.sessionId &&
                        current.humanIdentityId == session.humanIdentityId && current.tenantId == session.tenantId &&
                        current.deviceId == session.deviceId && Instant.now().isBefore(current.expiresAt)
                    mutableState.value = if (same) ContextQueryState(answer = answer)
                        else ContextQueryState(error = "A sessão mudou. Consulte novamente.")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                synchronized(this@ContextQueryCoordinator) {
                    if (generation == requestGeneration) {
                        mutableState.value = ContextQueryState(error = when ((error as? ContextQueryRejected)?.statusCode) {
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
