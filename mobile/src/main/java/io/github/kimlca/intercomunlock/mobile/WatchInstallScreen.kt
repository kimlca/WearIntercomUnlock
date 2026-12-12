package io.github.kimlca.intercomunlock.mobile

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import io.github.kimlca.intercomunlock.mobile.WatchInstallViewModel.Link
import io.github.kimlca.intercomunlock.mobile.adb.AdbDiscovery
import androidx.compose.ui.res.stringResource

/**
 * "Uhr per WLAN einrichten". Layout follows GalaxyTimerSync v1.0.0 (WatchSetupActivity):
 * header, connection indicator, then "1 · Auf der Uhr", "2 · Koppeln", "3 · Installieren"
 * and the protocol, each as a small section title above a card.
 */
@Composable
internal fun WatchInstallScreen(viewModel: WatchInstallViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    var code by remember { mutableStateOf("") }

    // mDNS discovery only while this screen is visible.
    LifecycleResumeEffect(Unit) {
        viewModel.startDiscovery()
        onPauseOrDispose { viewModel.stopDiscovery() }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Header(stringResource(R.string.setup_watch_wifi))

            if (!state.supported) {
                SetupCard {
                    Text(
                        stringResource(R.string.needs_android_12),
                        color = WARNING,
                    )
                }
                return@Column
            }

            LinkCard(state.link, state.linkDetail, onClick = viewModel::recheck)

            SectionTitle(stringResource(R.string.sec_on_watch))
            SetupCard {
                Text(
                    stringResource(R.string.watch_instructions),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            SectionTitle(stringResource(R.string.sec_pair))
            SetupCard {
                val pairing = state.pairing
                val connect = state.connect
                Text(
                    when {
                        state.hosts.isEmpty() -> stringResource(R.string.searching_watch)
                        pairing != null -> stringResource(R.string.pairing_mode_found, pairing.address)
                        connect != null -> stringResource(R.string.watch_found, connect.address)
                        else -> stringResource(R.string.multiple_devices)
                    },
                )
                if (state.hosts.size > 1) {
                    state.hosts.forEach { host ->
                        val readyToPair = stringResource(R.string.kind_pairing)
                        val connectable = stringResource(R.string.kind_connect)
                        val kinds = state.endpoints.filter { it.host == host }.joinToString(", ") {
                            if (it.kind == AdbDiscovery.Kind.PAIRING) readyToPair else connectable
                        }
                        OutlinedButton(onClick = { viewModel.select(host) }, modifier = Modifier.fillMaxWidth()) {
                            Text((if (host == state.selectedHost) "● " else "○ ") + "$host ($kinds)")
                        }
                    }
                }
                Text(
                    stringResource(R.string.pairing_code_label),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
                OutlinedTextField(
                    value = code,
                    onValueChange = { value -> code = value.filter(Char::isDigit).take(6) },
                    placeholder = { Text(stringResource(R.string.six_digits), fontSize = 22.sp) },
                    singleLine = true,
                    enabled = !state.busy,
                    // Wide spacing reads well for digits, but would stretch the placeholder.
                    textStyle = TextStyle(fontSize = 22.sp, letterSpacing = if (code.isEmpty()) 0.em else 0.2.em),
                    // Plain number field, not a password field: otherwise password managers offer to save the code.
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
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
                ) { Text(stringResource(R.string.pair)) }
            }

            SectionTitle(stringResource(R.string.sec_install))
            SetupCard {
                Button(
                    onClick = viewModel::installWatchApp,
                    enabled = !state.busy && state.connect != null,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.install_watch_app)) }
                Text(
                    stringResource(R.string.install_info),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                state.progress?.let { percent ->
                    LinearProgressIndicator(progress = { percent / 100f }, modifier = Modifier.fillMaxWidth())
                }
            }

            SectionTitle(stringResource(R.string.sec_log))
            Text(
                state.lines.joinToString("\n"),
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainer, RoundedCornerShape(18.dp))
                    .padding(horizontal = 16.dp, vertical = 12.dp),
            )
            Spacer(Modifier.height(16.dp))
        }
    }
}

/** Small app name above a large title (GalaxyTimerSync's addHeader). */
@Composable
private fun Header(title: String) {
    Text(
        "INTERCOM UNLOCK",
        fontSize = 12.sp,
        letterSpacing = 0.18.em,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.primary,
    )
    Text(
        title,
        fontSize = 30.sp,
        lineHeight = 36.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(top = 4.dp, bottom = 14.dp),
    )
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        fontSize = 11.sp,
        letterSpacing = 0.12.em,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 20.dp, bottom = 8.dp),
    )
}

@Composable
private fun SetupCard(content: @Composable ColumnScope.() -> Unit) {
    Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

@Composable
private fun LinkCard(link: Link, detail: String?, onClick: () -> Unit) {
    val (color, title, text) = when (link) {
        Link.SEARCHING -> Triple(Color.Gray, stringResource(R.string.link_none), stringResource(R.string.link_not_found))
        Link.PAIRING -> Triple(WARNING, stringResource(R.string.link_not_connected), stringResource(R.string.link_pairing_open))
        Link.CHECKING -> Triple(MaterialTheme.colorScheme.primary, stringResource(R.string.link_checking), detail.orEmpty())
        Link.CONNECTED -> Triple(GREEN, stringResource(R.string.link_connected), detail.orEmpty())
        Link.NOT_PAIRED -> Triple(WARNING, stringResource(R.string.link_not_paired), stringResource(R.string.link_not_paired_detail, detail.orEmpty()))
        Link.UNREACHABLE -> Triple(
            MaterialTheme.colorScheme.error,
            stringResource(R.string.link_none),
            stringResource(R.string.link_unreachable_detail, detail.orEmpty()),
        )
    }
    // Tap to check the connection again, e.g. after switching on Wireless debugging.
    Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(modifier = Modifier.size(12.dp).background(color, CircleShape))
            Column(modifier = Modifier.padding(start = 12.dp)) {
                Text(title)
                if (text.isNotEmpty()) Text(text, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private val GREEN = Color(0xFF53D297)
private val WARNING = Color(0xFFFFB75B)
