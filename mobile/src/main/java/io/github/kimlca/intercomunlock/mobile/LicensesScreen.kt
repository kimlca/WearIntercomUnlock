package io.github.kimlca.intercomunlock.mobile

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * "Open-Source-Lizenzen": this app's license (GPL-3.0 with the Play services permission),
 * the third-party notices and the full license texts. The files are copied from the
 * repository root into assets/licenses/ at build time (copyLicenses in mobile/build.gradle.kts).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LicensesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val documents = remember { loadDocuments(context) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Open-Source-Lizenzen") },
                navigationIcon = { TextButton(onClick = onBack) { Text("‹ Zurück") } },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    "Intercom Unlock steht unter der GNU General Public License v3.0 mit einer " +
                        "Zusatzerlaubnis für Google Play-Dienste. Teile beruhen auf BoringSSL und dem " +
                        "Android Open Source Project (Apache-2.0); die Apps enthalten Bibliotheken unter " +
                        "Apache-2.0 sowie Google Play-Dienste. Tippen öffnet den jeweiligen Text.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            items(documents) { document -> DocumentCard(document) }
        }
    }
}

private class Document(val title: String, val text: String)

@Composable
private fun DocumentCard(document: Document) {
    var expanded by rememberSaveable(document.title) { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded }) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text((if (expanded) "▾ " else "▸ ") + document.title, style = MaterialTheme.typography.titleSmall)
            if (expanded) {
                Text(document.text, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 14.sp)
            }
        }
    }
}

private fun loadDocuments(context: Context): List<Document> {
    fun read(name: String): String? =
        runCatching { context.assets.open("licenses/$name").bufferedReader().use { it.readText() } }.getOrNull()

    // README.md: only the license section (with the additional permission), not the description.
    val readmeLicense = read("README.md")?.substringAfter("## License", missingDelimiterValue = "")?.trim()
    return listOfNotNull(
        readmeLicense?.takeIf { it.isNotEmpty() }?.let { Document("Lizenz dieser App", it) },
        read("THIRD_PARTY_NOTICES.md")?.let { Document("Hinweise zu Drittanbietern", it) },
        read("LICENSE")?.let { Document("GNU General Public License v3.0", it) },
        read("Apache-2.0.txt")?.let { Document("Apache License 2.0", it) },
    )
}
