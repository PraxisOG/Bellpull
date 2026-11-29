package org.praxisog.hermes

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun HostSpeechPicker(connection: ServerConnection?, role: String, selected: HostSpeechModel?,
    enabled: Boolean, choose: (HostSpeechModel?) -> Unit) {
    if (connection == null) return
    var catalog by remember(connection) { mutableStateOf<HostSpeechCatalog?>(null) }
    var status by remember(connection) { mutableStateOf<String?>(null) }
    var loading by remember(connection) { mutableStateOf(true) }
    var refresh by remember(connection) { mutableIntStateOf(0) }
    var open by remember(connection) { mutableStateOf(false) }
    LaunchedEffect(connection, refresh) {
        loading = true
        status = null
        try {
            catalog = withContext(Dispatchers.IO) { ProfileSpeechTransport(connection).use { it.catalog() } }
            if (catalog == null) status = "This server supports the default speech route only."
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            catalog = null
            status = "Could not load speech models from this profile."
        } finally { loading = false }
    }
    val options = catalog?.models.orEmpty().filter { it.role == role }
    val current = options.firstOrNull { it.id == selected?.id }
    val title = if (role == "stt") "Transcription model" else "Synthesis model"
    Text(title, style = MaterialTheme.typography.titleSmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box {
            OutlinedButton(onClick = { open = true }, enabled = enabled) { Text(current?.label ?: selected?.label ?: "Server default") }
            DropdownMenu(open, { open = false }) {
                DropdownMenuItem(text = { Text("Server default") }, onClick = { choose(null); open = false })
                options.forEach { model ->
                    DropdownMenuItem(text = { Text(if (model.ready) model.label else "${model.label} · unavailable") },
                        enabled = model.ready, onClick = { choose(model); open = false })
                }
            }
        }
        TextButton(onClick = { refresh++ }, enabled = !loading) { Text("Refresh") }
    }
    val message = when {
        loading -> "Loading server models…"
        status != null -> status
        selected != null && current?.ready != true -> "Saved model unavailable on this server."
        catalog?.unavailableSources?.isNotEmpty() == true -> "Some speech providers are unavailable."
        options.isEmpty() -> "No models advertised for this role."
        else -> null
    }
    message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
}
