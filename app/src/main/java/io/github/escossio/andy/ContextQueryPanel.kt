package io.github.escossio.andy

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import io.github.escossio.andy.sdk.clientapi.MemoryAnswer

// Text-only experimental presentation; authority remains server-side.
@Composable
fun ContextQueryPanel(
    answer: MemoryAnswer?, busy: Boolean, error: String?, enabled: Boolean = true,
    authorizing: Boolean = false, consentGranted: Boolean = false,
    onAuthorize: (() -> Unit)? = null, onAsk: (String) -> Unit,
) {
    var question by remember { mutableStateOf("") }
    Column {
        BasicText("Consultar memória")
        if (onAuthorize != null) {
            BasicText("Envie a nova mensagem sem dados sensíveis diretamente à Andy. Autorize somente essa nova mensagem por até 15 minutos. Conversas de terceiros ficam excluídas.")
            BasicText(
                if (authorizing) "Autorizando…" else if (consentGranted) "Fonte autorizada para esta consulta" else "Autorizar a nova mensagem direta",
                Modifier.clickable(enabled = enabled && !busy && !consentGranted) { onAuthorize() },
            )
        }
        BasicTextField(value = question, onValueChange = { question = it.take(1000) }, enabled = enabled && !busy)
        BasicText(if (busy) "Consultando…" else "Consultar", Modifier.clickable(enabled = enabled && !busy && question.isNotBlank()) { onAsk(question) })
        error?.let { BasicText(it) }
        answer?.let { result ->
            BasicText(result.answer ?: when(result.status) {
                "INSUFFICIENT_EVIDENCE" -> "Não há evidência suficiente."
                "AMBIGUOUS" -> "Há mais de uma informação possível."
                else -> "Memória indisponível."
            })
            result.evidence.forEach { BasicText("${it.excerpt} — ${it.id}, revisão ${it.revision}") }
        }
    }
}
