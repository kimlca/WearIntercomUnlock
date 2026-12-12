package io.github.kimlca.intercomunlock.mobile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kimlca.intercomunlock.mobile.WatchViewModel.PairingStep
import io.github.kimlca.intercomunlock.wear.WatchStatus
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WatchScreen(
    onOpenRingTest: () -> Unit,
    onOpenInstaller: () -> Unit,
    onOpenLicenses: () -> Unit,
    viewModel: WatchViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val events by PhoneLog.events.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Password and code: memory only, never saveable.
    var email by rememberSaveable { mutableStateOf("") }
    val password = remember { TextFieldState() }
    var code by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    var copying by remember { mutableStateOf(false) }

    // Drop the typed password from the text field as soon as the login step is over.
    LaunchedEffect(state.pairingStep) {
        if (state.pairingStep != PairingStep.CREDENTIALS) password.clearText()
    }

    Scaffold(topBar = { TopAppBar(title = { Text("Intercom Unlock") }) }) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).imePadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            state.status?.let { status ->
                item { StatusCard(status, state.statusIsError, state.busy) }
            }

            item {
                Section("Uhr") {
                    WatchStatusLines(state.watchNode, state.watchStatus)
                    OutlinedButton(onClick = viewModel::refreshWatch, modifier = Modifier.fillMaxWidth()) {
                        Text("Status aktualisieren")
                    }
                    OutlinedButton(onClick = onOpenInstaller, modifier = Modifier.fillMaxWidth()) {
                        Text(if (state.watchNode == null) "Uhr per WLAN einrichten" else "Uhr-App per WLAN aktualisieren")
                    }
                }
            }

            item {
                Section("Kopplung") {
                    when (state.pairingStep) {
                        PairingStep.IDLE -> {
                            Text(
                                "Du meldest dich hier bei Ring an. Die Tokens gehen direkt an die Uhr; " +
                                    "das Handy behält nichts davon.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Button(
                                onClick = viewModel::startPairing,
                                enabled = !state.busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(if (state.watchStatus?.paired == true) "Uhr neu koppeln" else "Uhr koppeln") }
                        }

                        PairingStep.CREDENTIALS -> {
                            OutlinedTextField(
                                value = email,
                                onValueChange = { email = it },
                                label = { Text("Ring-E-Mail") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                                modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Username },
                            )
                            OutlinedSecureTextField(
                                state = password,
                                label = { Text("Passwort") },
                                modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Password },
                            )
                            Button(
                                onClick = {
                                    viewModel.login(email, password.text.toString())
                                },
                                enabled = !state.busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("Anmelden") }
                            TextButton(onClick = {
                                password.clearText()
                                viewModel.cancelPairing()
                            }) { Text("Abbrechen") }
                        }

                        PairingStep.CODE -> {
                            OutlinedTextField(
                                value = code,
                                onValueChange = { code = it },
                                label = { Text("2FA-Code") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                // A one-time code, not a password: no "save password" offer from password managers.
                                modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.SmsOtpCode },
                            )
                            Button(
                                onClick = {
                                    viewModel.submitCode(code)
                                    code = ""
                                },
                                enabled = !state.busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("Code bestätigen") }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = viewModel::requestNewCode, enabled = !state.busy) {
                                    Text("Neuen Code anfordern")
                                }
                                TextButton(onClick = {
                                    password.clearText()
                                    viewModel.cancelPairing()
                                }) { Text("Abbrechen") }
                            }
                        }

                        PairingStep.CHOOSE_INTERCOM -> {
                            state.intercoms.forEach { intercom ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(intercom.name, style = MaterialTheme.typography.bodyLarge)
                                        Text(intercom.kind, style = MaterialTheme.typography.bodySmall)
                                    }
                                    Button(onClick = { viewModel.pairWith(intercom) }, enabled = !state.busy) {
                                        Text("An Uhr senden")
                                    }
                                }
                            }
                            TextButton(onClick = viewModel::cancelPairing) { Text("Abbrechen") }
                        }
                    }
                }
            }

            item {
                Section("Testen") {
                    OutlinedButton(
                        onClick = {
                            confirm = "Die Uhr öffnet jetzt wirklich die Tür." to viewModel::unlockViaWatch
                        },
                        enabled = !state.busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Öffnen über die Uhr testen") }
                    OutlinedButton(
                        onClick = {
                            confirm = "Die Uhr vergisst die Anmeldung und muss neu gekoppelt werden." to viewModel::unpairWatch
                        },
                        enabled = !state.busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Kopplung auf der Uhr löschen") }
                }
            }

            item {
                Section("Diagnose") {
                    Button(
                        onClick = {
                            copying = true
                            scope.launch {
                                copyReport(context, viewModel.fetchCombinedReport())
                                copying = false
                            }
                        },
                        enabled = !copying,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (copying) "Hole Bericht von der Uhr …" else "Bericht kopieren (Handy + Uhr)") }
                    Text(
                        "Enthält keine Passwörter, Codes oder Tokens, aber Intercom-Namen.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = onOpenRingTest, modifier = Modifier.fillMaxWidth()) {
                        Text("Ring-Test (nur Handy)")
                    }
                    TextButton(onClick = onOpenLicenses, modifier = Modifier.fillMaxWidth()) {
                        Text("Open-Source-Lizenzen")
                    }
                }
            }

            item { Text("Ereignisse", style = MaterialTheme.typography.titleSmall) }
            val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.GERMANY)
            items(events.asReversed()) { event ->
                Text(
                    "${timeFormat.format(Date(event.timeMs))} ${event.category} ${event.message}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                )
            }
        }
    }

    confirm?.let { (text, action) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text("Sicher?") },
            text = { Text(text) },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    action()
                }) { Text("Ja") }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Abbrechen") } },
        )
    }
}

@Composable
private fun WatchStatusLines(node: String?, status: WatchStatus?) {
    val format = SimpleDateFormat("dd.MM. HH:mm", Locale.GERMANY)
    fun at(ms: Long?) = ms?.let { format.format(Date(it)) } ?: "–"

    Text(if (node != null) "Verbunden: $node" else "Keine Uhr mit der App erreichbar")
    if (status == null) {
        Text("Noch kein Status von der Uhr.", style = MaterialTheme.typography.bodySmall)
        return
    }
    if (status.needsRepairing) {
        Text("⚠ Uhr muss neu gekoppelt werden.", color = MaterialTheme.colorScheme.error)
    }
    Text(if (status.paired) "Gekoppelt mit „${status.deviceName}“" else "Nicht gekoppelt")
    Text(
        "Letztes Öffnen: ${at(status.lastUnlockAt)} ${status.lastUnlockResult ?: ""}".trim(),
        style = MaterialTheme.typography.bodySmall,
    )
    status.lastError?.let {
        Text("Letzter Fehler: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
    Text(
        "Token erneuert: ${at(status.refreshTokenRenewedAt)} · Uhr-App ${status.appVersion ?: "?"}",
        style = MaterialTheme.typography.bodySmall,
        color = Color.Unspecified,
    )
}
