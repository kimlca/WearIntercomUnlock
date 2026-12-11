package io.github.kimlca.intercomunlock.ringcli

import io.github.kimlca.intercomunlock.ring.LoginResult
import io.github.kimlca.intercomunlock.ring.RingClient
import io.github.kimlca.intercomunlock.ring.RingException
import io.github.kimlca.intercomunlock.ring.RingTokens
import io.github.kimlca.intercomunlock.ring.TwoFactorMethod
import kotlinx.coroutines.runBlocking
import kotlin.system.exitProcess

/**
 * Debug tool to try RingClient against the real Ring API.
 *
 * Keeps everything in memory and prints no tokens, passwords or 2FA codes.
 * Each run logs in under a new hardware ID, which may show up as an extra
 * entry in the Ring app's "Authorized Client Devices" list; remove it there afterwards.
 */
fun main() = runBlocking {
    val client = RingClient(
        deviceModel = "Intercom Unlock (Debug-CLI)",
        onSessionCreated = { println("ℹ Ring hat eine Session verlangt, sie wurde angelegt.") },
    )

    try {
        val email = prompt("E-Mail: ").ifEmpty { fail("Keine E-Mail angegeben.") }
        val password = readSecret("Passwort: ").ifEmpty { fail("Kein Passwort angegeben.") }
        val hardwareId = RingClient.newHardwareId()
        println("hardware_id: $hardwareId")

        var tokens = login(client, email, password, hardwareId)
        println("✔ Login ok. Access-Token gültig für ${tokens.expiresInSeconds} s (${tokens.expiresInSeconds / 3600.0} h).")

        val intercoms = client.listIntercoms(tokens.accessToken, hardwareId)
        if (intercoms.isEmpty()) {
            println("Keine Intercoms im Account gefunden.")
        } else {
            println("Intercoms:")
            intercoms.forEachIndexed { index, it -> println("  [${index + 1}] ${it.name}  (id=${it.id}, kind=${it.kind})") }
        }

        if (prompt("Token-Refresh testen? [j/N]: ").equals("j", ignoreCase = true)) {
            val refreshed = client.refresh(tokens.refreshToken, hardwareId)
            println(
                "✔ Refresh ok. Neues Access-Token gültig für ${refreshed.expiresInSeconds} s. " +
                    "Refresh-Token rotiert: ${refreshed.refreshToken != tokens.refreshToken}",
            )
            tokens = refreshed
        }

        if (intercoms.isNotEmpty()) {
            val choice = prompt("Intercom-Nummer zum Öffnen (leer = nicht öffnen): ")
            val intercom = choice.toIntOrNull()?.let { intercoms.getOrNull(it - 1) }
            if (intercom != null && prompt("Wirklich '${intercom.name}' öffnen? [j/N]: ").equals("j", true)) {
                val resultCode = client.unlock(tokens.accessToken, hardwareId, intercom.id)
                println("✔ Unlock gesendet. result.code = ${resultCode ?: "(nicht vorhanden)"}")
            }
        }
    } catch (e: RingException) {
        fail("✘ ${e.javaClass.simpleName}: ${e.message}")
    }
    println("Fertig. Alle Tokens werden verworfen.")
}

private suspend fun login(client: RingClient, email: String, password: String, hardwareId: String): RingTokens {
    var code: String? = null
    repeat(4) {
        val result = try {
            client.login(email, password, hardwareId, code)
        } catch (e: RingException.InvalidTwoFactorCode) {
            println("✘ 2FA-Code ungültig.")
            code = readSecret("2FA-Code: ")
            return@repeat
        }
        when (result) {
            is LoginResult.Success -> return result.tokens
            is LoginResult.TwoFactorRequired -> {
                val via = when (result.method) {
                    TwoFactorMethod.SMS -> "per SMS an ${result.maskedPhone ?: "dein Telefon"}"
                    TwoFactorMethod.EMAIL -> "per E-Mail"
                    TwoFactorMethod.TOTP -> "in deiner Authenticator-App"
                    null -> "per SMS/E-Mail"
                }
                println("2FA erforderlich. Code $via.")
                code = readSecret("2FA-Code: ")
            }
        }
    }
    fail("Login abgebrochen.")
}

private fun prompt(label: String): String {
    print(label)
    System.out.flush()
    return readlnOrNull()?.trim().orEmpty()
}

private fun readSecret(label: String): String {
    val console = System.console()
    if (console != null) return console.readPassword(label)?.concatToString()?.trim().orEmpty()
    println("(Achtung: Eingabe wird angezeigt, weil keine Konsole verfügbar ist.)")
    return prompt(label)
}

private fun fail(message: String): Nothing {
    System.err.println(message)
    exitProcess(1)
}
