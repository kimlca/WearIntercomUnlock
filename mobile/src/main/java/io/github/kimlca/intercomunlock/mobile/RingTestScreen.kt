package io.github.kimlca.intercomunlock.mobile

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kimlca.intercomunlock.mobile.RingTestViewModel.Phase
import io.github.kimlca.intercomunlock.ring.RingIntercom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.compose.ui.res.stringResource

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RingTestScreen(onBack: () -> Unit, viewModel: RingTestViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // Password and code are deliberately not saveable (no rememberSaveable / rememberTextFieldState):
    // saved instance state can be written to disk, they must stay in memory only.
    var email by rememberSaveable { mutableStateOf("") }
    val password = remember { TextFieldState() }
    var code by remember { mutableStateOf("") }
    var confirmUnlock by remember { mutableStateOf<RingIntercom?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.ring_test_phone_only)) },
                navigationIcon = { TextButton(onClick = onBack) { Text(stringResource(R.string.back)) } },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding).imePadding(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    stringResource(R.string.ring_test_intro),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            state.status?.let { status ->
                item { StatusCard(status, state.statusIsError, state.busy) }
            }

            when (state.phase) {
                Phase.LOGGED_OUT -> item {
                    Section(stringResource(R.string.rt_step_login)) {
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
                            onClick = { viewModel.login(email, password.text.toString()) },
                            enabled = !state.busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.log_in)) }
                    }
                }

                Phase.AWAITING_CODE -> item {
                    Section(stringResource(R.string.rt_step_code)) {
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
                            TextButton(onClick = viewModel::discard, enabled = !state.busy) {
                                Text(stringResource(R.string.cancel))
                            }
                        }
                    }
                }

                Phase.LOGGED_IN -> {
                    item {
                        Section(stringResource(R.string.rt_step_intercoms)) {
                            if (state.intercoms.isEmpty()) {
                                Text(stringResource(R.string.no_intercoms_found))
                            }
                            state.intercoms.forEach { intercom ->
                                IntercomRow(intercom, enabled = !state.busy) { confirmUnlock = intercom }
                            }
                            OutlinedButton(
                                onClick = viewModel::reloadIntercoms,
                                enabled = !state.busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.reload_devices)) }
                        }
                    }
                    item {
                        Section(stringResource(R.string.rt_step_token)) {
                            Text(
                                stringResource(R.string.token_refresh_info),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            OutlinedButton(
                                onClick = viewModel::refreshTest,
                                enabled = !state.busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.test_token_refresh)) }
                            OutlinedButton(
                                onClick = {
                                    viewModel.discard()
                                    password.clearText()
                                },
                                enabled = !state.busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.logout_discard)) }
                        }
                    }
                }
            }

            item {
                Section(stringResource(R.string.section_diagnostics)) {
                    Button(
                        onClick = { copyReport(context, viewModel.buildReport()) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.copy_report)) }
                    Text(
                        stringResource(R.string.report_privacy_ring),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            item { Text(stringResource(R.string.events), style = MaterialTheme.typography.titleSmall) }
            val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.ROOT)
            items(state.events.asReversed()) { event ->
                Text(
                    "${timeFormat.format(Date(event.timeMs))} ${event.category} ${event.message}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                )
            }
        }
    }

    confirmUnlock?.let { intercom ->
        AlertDialog(
            onDismissRequest = { confirmUnlock = null },
            title = { Text(stringResource(R.string.open_door_question)) },
            text = { Text(stringResource(R.string.door_will_unlock, intercom.name)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmUnlock = null
                    viewModel.unlockTest(intercom)
                }) { Text(stringResource(R.string.open)) }
            },
            dismissButton = { TextButton(onClick = { confirmUnlock = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    if (state.awaitingObservation) {
        AlertDialog(
            onDismissRequest = viewModel::skipObservation,
            title = { Text(stringResource(R.string.did_door_open)) },
            text = { Text(stringResource(R.string.answer_in_report)) },
            confirmButton = { TextButton(onClick = { viewModel.recordObservation(true) }) { Text(stringResource(R.string.yes)) } },
            dismissButton = { TextButton(onClick = { viewModel.recordObservation(false) }) { Text(stringResource(R.string.no)) } },
        )
    }
}

@Composable
internal fun Section(title: String, content: @Composable () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
internal fun StatusCard(text: String, isError: Boolean, busy: Boolean) {
    val colors = if (isError) {
        CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        )
    } else {
        CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
    Card(colors = colors, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (busy) CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
            Text(text, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun IntercomRow(intercom: RingIntercom, enabled: Boolean, onUnlock: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(intercom.name, style = MaterialTheme.typography.bodyLarge)
            Text("${intercom.kind} · id ${intercom.id}", style = MaterialTheme.typography.bodySmall)
        }
        Button(onClick = onUnlock, enabled = enabled) { Text(stringResource(R.string.test_unlock)) }
    }
}

internal fun copyReport(context: Context, report: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("Intercom Unlock diagnostics", report))
    Toast.makeText(context, context.getString(R.string.report_copied), Toast.LENGTH_SHORT).show()
}
