package io.github.kimlca.intercomunlock.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kimlca.intercomunlock.mobile.WatchInstallViewModel.Link
import io.github.kimlca.intercomunlock.mobile.adb.AdbDiscovery

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WatchInstallScreen(onBack: () -> Unit, viewModel: WatchInstallViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var code by remember { mutableStateOf("") }

    // mDNS discovery only while this screen is visible.
    LifecycleResumeEffect(Unit) {
        viewModel.startDiscovery()
        onPauseOrDispose { viewModel.stopDiscovery() }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Uhr-App installieren") },
                navigationIcon = { TextButton(onClick = onBack) { Text("‹ Zurück") } },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).imePadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!state.supported) {
                item {
                    Section("Nicht möglich") {
                        Text("Dafür braucht das Handy Android 12 oder neuer.")
                    }
                }
                return@LazyColumn
            }

            item { LinkCard(state.link, state.linkDetail, onClick = viewModel::recheck) }

            item {
                Section("1 · Auf der Uhr") {
                    Text(
                        "Uhr und Handy ins selbe WLAN. Auf der Uhr:\n" +
                            "• Einstellungen → Info zur Uhr → Software → 7× auf „Softwareversion“ tippen " +
                            "(Entwickleroptionen, nur einmal nötig)\n" +
                            "• Einstellungen → Entwickleroptionen → „ADB-Debugging“ an und „Debugging über WLAN“ an\n" +
                            "• Darin „Neues Gerät koppeln“ öffnen und offen lassen\n\n" +
                            "Adresse und Port sucht die App selbst. Du gibst nur den Code ein. " +
                            "Ist die Uhr schon gekoppelt, reicht „Debugging über WLAN“ an.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            item {
                Section("2 · Koppeln") {
                    val pairing = state.pairing
                    val connect = state.connect
                    Text(
                        when {
                            state.hosts.isEmpty() -> "Suche die Uhr im WLAN … (Debugging über WLAN auf der Uhr an?)"
                            pairing != null -> "Kopplungsmodus gefunden: ${pairing.address}\nJetzt den Code von der Uhr eingeben."
                            connect != null -> "Uhr gefunden: ${connect.address}\nBereits gekoppelt? Dann direkt installieren. " +
                                "Sonst auf der Uhr „Neues Gerät koppeln“ öffnen."
                            else -> "Mehrere Geräte gefunden – bitte die Uhr auswählen."
                        },
                    )
                    if (state.hosts.size > 1) {
                        state.hosts.forEach { host ->
                            val kinds = state.endpoints.filter { it.host == host }.joinToString(", ") {
                                if (it.kind == AdbDiscovery.Kind.PAIRING) "koppelbereit" else "verbindbar"
                            }
                            OutlinedButton(onClick = { viewModel.select(host) }, modifier = Modifier.fillMaxWidth()) {
                                Text((if (host == state.selectedHost) "● " else "○ ") + "$host ($kinds)")
                            }
                        }
                    }
                    OutlinedTextField(
                        value = code,
                        onValueChange = { value -> code = value.filter(Char::isDigit).take(6) },
                        label = { Text("Kopplungscode von der Uhr (6 Ziffern)") },
                        singleLine = true,
                        enabled = !state.busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = {
                            viewModel.pair(code)
                            code = ""
                        },
                        // Pairing starts only with the button, never by itself.
                        enabled = !state.busy && pairing != null && code.length == 6,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Koppeln") }
                }
            }

            item {
                Section("3 · Installieren") {
                    Button(
                        onClick = viewModel::installWatchApp,
                        enabled = !state.busy && state.connect != null,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Uhr-App installieren / aktualisieren") }
                    state.progress?.let { percent ->
                        LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
                    }
                    Text(
                        "Installiert die Uhr-App, die in dieser Handy-App steckt (gleiche Version). " +
                            "Danach „Debugging über WLAN“ auf der Uhr wieder ausschalten. Die Kopplung bleibt " +
                            "für das nächste Update gespeichert.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            if (state.lines.isNotEmpty()) {
                item {
                    Section("Protokoll") {
                        Text(
                            state.lines.joinToString("\n"),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            lineHeight = 16.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LinkCard(link: Link, detail: String?, onClick: () -> Unit) {
    val (color, title, text) = when (link) {
        Link.SEARCHING -> Triple(Color.Gray, "Keine Verbindung", "Uhr nicht im WLAN gefunden")
        Link.PAIRING -> Triple(WARNING, "Nicht verbunden", "Kopplungsmodus offen – Code eingeben und „Koppeln“ tippen")
        Link.CHECKING -> Triple(MaterialTheme.colorScheme.primary, "Prüfe Verbindung …", detail.orEmpty())
        Link.CONNECTED -> Triple(GREEN, "Verbunden", detail.orEmpty())
        Link.NOT_PAIRED -> Triple(WARNING, "Nicht gekoppelt", "Uhr gefunden ($detail) – bitte zuerst koppeln")
        Link.UNREACHABLE -> Triple(MaterialTheme.colorScheme.error, "Keine Verbindung", "Uhr antwortet nicht ($detail) – zum erneuten Prüfen tippen")
    }
    // Tap to check the connection again, e.g. after switching on Wireless debugging.
    Card(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(modifier = Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(modifier = Modifier.size(12.dp).background(color, CircleShape))
            Column(modifier = Modifier.padding(start = 12.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                if (text.isNotEmpty()) Text(text, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private val GREEN = Color(0xFF2E9E5B)
private val WARNING = Color(0xFFE0A030)
