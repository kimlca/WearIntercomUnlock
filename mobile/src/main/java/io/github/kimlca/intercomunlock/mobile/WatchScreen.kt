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
import androidx.compose.ui.res.stringResource
import java.text.DateFormat
import androidx.compose.material3.LinearProgressIndicator

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WatchScreen(
    onOpenRingTest: () -> Unit,
    onOpenInstaller: () -> Unit,
    onOpenLicenses: () -> Unit,
    viewModel: WatchViewModel = viewModel(),
    updateViewModel: UpdateViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val updateState by updateViewModel.state.collectAsStateWithLifecycle()
    val events by PhoneLog.events.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    // Password and code: memory only, never saveable.
    var email by rememberSaveable { mutableStateOf("") }
    val password = remember { TextFieldState() }
    var code by remember { mutableStateOf("") }
    // Text resource of the question and the action to run on "Yes".
    var confirm by remember { mutableStateOf<Pair<Int, () -> Unit>?>(null) }
    var copying by remember { mutableStateOf(false) }

    // Drop the typed password from the text field as soon as the login step is over.
    LaunchedEffect(state.pairingStep) {
        if (state.pairingStep != PairingStep.CREDENTIALS) password.clearText()
    }

    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) }) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).imePadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            state.status?.let { status ->
                item { StatusCard(status, state.statusIsError, state.busy) }
            }

            item {
                Section(stringResource(R.string.section_watch)) {
                    WatchStatusLines(state.watchNode, state.watchStatus)
                    OutlinedButton(onClick = viewModel::refreshWatch, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.refresh_status))
                    }
                    OutlinedButton(onClick = onOpenInstaller, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(if (state.watchNode == null) R.string.setup_watch_wifi else R.string.update_watch_wifi))
                    }
                }
            }

            item {
                Section(stringResource(R.string.section_pairing)) {
                    when (state.pairingStep) {
                        PairingStep.IDLE -> {
                            Text(
                                stringResource(R.string.pairing_intro),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Button(
                                onClick = viewModel::startPairing,
                                enabled = !state.busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(if (state.watchStatus?.paired == true) R.string.repair_watch else R.string.pair_watch)) }
                        }

                        PairingStep.CREDENTIALS -> {
                            OutlinedTextField(
                                value = email,
                                onValueChange = { email = it },
                                label = { Text(stringResource(R.string.ring_email)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                                modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Username },
                            )
                            OutlinedSecureTextField(
                                state = password,
                                label = { Text(stringResource(R.string.password)) },
                                modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Password },
                            )
                            Button(
                                onClick = {
                                    viewModel.login(email, password.text.toString())
                                },
                                enabled = !state.busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.log_in)) }
                            TextButton(onClick = {
                                password.clearText()
                                viewModel.cancelPairing()
                            }) { Text(stringResource(R.string.cancel)) }
                        }

                        PairingStep.CODE -> {
                            OutlinedTextField(
                                value = code,
                                onValueChange = { code = it },
                                label = { Text(stringResource(R.string.code_2fa)) },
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
                            ) { Text(stringResource(R.string.confirm_code)) }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = viewModel::requestNewCode, enabled = !state.busy) {
                                    Text(stringResource(R.string.request_new_code))
                                }
                                TextButton(onClick = {
                                    password.clearText()
                                    viewModel.cancelPairing()
                                }) { Text(stringResource(R.string.cancel)) }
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
                                        Text(stringResource(R.string.send_to_watch))
                                    }
                                }
                            }
                            TextButton(onClick = viewModel::cancelPairing) { Text(stringResource(R.string.cancel)) }
                        }
                    }
                }
            }

            item {
                Section(stringResource(R.string.section_test)) {
                    OutlinedButton(
                        onClick = {
                            confirm = R.string.confirm_unlock_via_watch to viewModel::unlockViaWatch
                        },
                        enabled = !state.busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.test_unlock_via_watch)) }
                    OutlinedButton(
                        onClick = {
                            confirm = R.string.confirm_unpair to viewModel::unpairWatch
                        },
                        enabled = !state.busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.unpair_on_watch)) }
                }
            }

            item {
                Section(stringResource(R.string.section_updates)) {
                    Text(
                        stringResource(
                            R.string.versions_line,
                            BuildInfo.versionName(context),
                            state.watchStatus?.appVersion?.substringBefore(' ') ?: "?",
                        ),
                    )
                    updateState.status?.let { status ->
                        Text(
                            status,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (updateState.statusIsError) MaterialTheme.colorScheme.error else Color.Unspecified,
                        )
                    }
                    updateState.progress?.let { percent ->
                        LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
                    }
                    OutlinedButton(
                        onClick = updateViewModel::updatePhone,
                        enabled = !updateState.busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.update_phone)) }
                    OutlinedButton(
                        onClick = updateViewModel::updateWatch,
                        enabled = !updateState.busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.update_watch)) }
                    Text(stringResource(R.string.update_info), style = MaterialTheme.typography.bodySmall)
                }
            }

            item {
                Section(stringResource(R.string.section_diagnostics)) {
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
                    ) { Text(stringResource(if (copying) R.string.fetching_report else R.string.copy_report_combined)) }
                    Text(
                        stringResource(R.string.report_privacy),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = onOpenRingTest, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.ring_test_phone_only))
                    }
                    TextButton(onClick = onOpenLicenses, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.open_source_licenses))
                    }
                }
            }

            item { Text(stringResource(R.string.events), style = MaterialTheme.typography.titleSmall) }
            val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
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
            title = { Text(stringResource(R.string.confirm_title)) },
            text = { Text(stringResource(text)) },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    action()
                }) { Text(stringResource(R.string.yes)) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

@Composable
private fun WatchStatusLines(node: String?, status: WatchStatus?) {
    // Short date and time in the device's locale.
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }
    fun at(ms: Long?) = ms?.let { format.format(Date(it)) } ?: "–"

    Text(if (node != null) stringResource(R.string.watch_connected, node) else stringResource(R.string.no_watch_with_app))
    if (status == null) {
        Text(stringResource(R.string.no_status_yet), style = MaterialTheme.typography.bodySmall)
        return
    }
    if (status.needsRepairing) {
        Text(stringResource(R.string.watch_needs_repairing), color = MaterialTheme.colorScheme.error)
    }
    Text(if (status.paired) stringResource(R.string.paired_with, status.deviceName.orEmpty()) else stringResource(R.string.not_paired))
    Text(
        stringResource(R.string.last_unlock, at(status.lastUnlockAt), unlockResultText(status.lastUnlockResult)).trim(),
        style = MaterialTheme.typography.bodySmall,
    )
    status.lastError?.let {
        Text(stringResource(R.string.last_error, it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
    Text(
        stringResource(R.string.token_renewed, at(status.refreshTokenRenewedAt), status.appVersion ?: "?"),
        style = MaterialTheme.typography.bodySmall,
        color = Color.Unspecified,
    )
}

/** Localized text for [WatchStatus.lastUnlockResult] (a code; 0.2.0 watches sent German codes). */
@Composable
private fun unlockResultText(code: String?): String = when {
    code == null -> ""
    code == "OK" -> stringResource(R.string.result_ok)
    code == "NOT_PAIRED" || code == "NICHT_GEKOPPELT" -> stringResource(R.string.result_not_paired)
    code == "NEEDS_REPAIRING" || code == "NEU_EINRICHTEN" -> stringResource(R.string.result_needs_repairing)
    code.startsWith("ERROR ") -> stringResource(R.string.result_error, code.removePrefix("ERROR "))
    code.startsWith("FEHLER ") -> stringResource(R.string.result_error, code.removePrefix("FEHLER "))
    else -> code
}
