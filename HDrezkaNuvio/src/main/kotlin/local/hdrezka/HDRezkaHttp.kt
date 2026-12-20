package local.hdrezka

import com.fasterxml.jackson.annotation.JsonProperty
import android.util.Log
import com.lagradost.cloudstream3.mapper
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jsoup.nodes.Document
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

internal object HDRezkaHttp {
    const val BASE_URL = "https://rezka.fi"
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 9; Xiaomi) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private const val PASS_PATH = "/.within.website/x/cmd/anubis/api/pass-challenge"

    fun headers(): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT
    )

    suspend fun getDocument(url: String): Document {
        val storedCookies = HDRezkaSession.cookies()
        var response = app.get(
            url,
            headers = headers(),
            cookies = storedCookies
        )
        val networkRequest = response.okhttpResponse.networkResponse?.request
            ?: response.okhttpResponse.request
        val sentCookies = CookieCodec.decode(networkRequest.header("Cookie").orEmpty())
        Log.d("HDRezkaAuth", "http=${response.code}, stored=${storedCookies.keys.sorted()}, sent=${sentCookies.keys.sorted()}, matches=${storedCookies.all { (key, value) -> sentCookies[key] == value }}, loginForm=${response.document.selectFirst("form#check-form") != null}")
        HDRezkaSession.mergeCookies(response.cookies)
        if (response.document.selectFirst("form#check-form") != null &&
            storedCookies.containsKey("dle_user_id") && storedCookies.containsKey("dle_password")) {
            HDRezkaSession.clear()
            HDRezkaLoginDialog.showIfNeeded(HDRezkaSession.appContext)
            error("Сеанс HDRezka истек. Войдите повторно")
        }
        val challenge = response.document.selectFirst("#anubis_challenge")?.text()?.trim()
        if (challenge.isNullOrEmpty()) {
            if (response.code in 500..599) {
                throw IOException("HDRezka: HTTP ${response.code}, сайт не вернул страницу")
            }
            check(response.isSuccessful && response.text.isNotBlank()) {
                "HDRezka: HTTP ${response.code}, сайт не вернул страницу"
            }
            return response.document
        }

        val payload = mapper.readValue(challenge, AnubisChallenge::class.java)
            ?: error("Не удалось прочитать проверку Anubis")
        val startedAt = System.currentTimeMillis()
        val solution = withContext(Dispatchers.Default) {
            AnubisProofOfWork.solve(payload.challenge.randomData, payload.rules.difficulty)
        }
        val prefixRaw = response.document.selectFirst("#anubis_base_prefix")?.text()?.trim()
        val prefix = prefixRaw?.let { mapper.readValue(it, String::class.java) }.orEmpty()
        val origin = URI(url).let { "${it.scheme}://${it.authority}" }
        val passUrl = buildString {
            append(origin)
            append(prefix)
            append(PASS_PATH)
            append("?id=")
            append(encoded(payload.challenge.id))
            append("&response=")
            append(solution.hash)
            append("&nonce=")
            append(solution.nonce)
            append("&redir=")
            append(encoded(url))
            append("&elapsedTime=")
            append(System.currentTimeMillis() - startedAt + 500)
        }
        val passResponse = app.get(
            passUrl,
            headers = headers(),
            referer = url,
            cookies = HDRezkaSession.cookies()
        )
        HDRezkaSession.mergeCookies(passResponse.cookies)
        response = app.get(
            url,
            headers = headers(),
            cookies = HDRezkaSession.cookies()
        )
        HDRezkaSession.mergeCookies(response.cookies)
        check(response.isSuccessful && response.text.isNotBlank()) {
            "HDRezka: HTTP ${response.code}, сайт не вернул страницу"
        }
        check(response.document.selectFirst("#anubis_challenge") == null) {
            "Сайт повторно запросил проверку Anubis"
        }
        return response.document
    }

    suspend fun login(baseUrl: String, login: String, password: String): Boolean {
        getDocument("$baseUrl/")
        val response = app.post(
            "$baseUrl/ajax/login/",
            data = mapOf(
                "login_name" to login,
                "login_password" to password,
                "login_not_save" to "0"
            ),
            headers = headers() + mapOf(
                "X-Requested-With" to "XMLHttpRequest",
                "Origin" to baseUrl
            ),
            referer = "$baseUrl/",
            cookies = HDRezkaSession.cookies()
        )
        HDRezkaSession.mergeCookies(response.cookies)
        val result = mapper.readValue(response.text, LoginResponse::class.java)
        val hasSession = HDRezkaSession.hasSession()
        Log.d(
            "HDRezkaAuth",
            "success=${result?.success}, cookies=${response.cookies.keys.sorted()}, session=$hasSession"
        )
        if (result?.success != true || !hasSession) return false
        val verified = getDocument("$baseUrl/")
        return HDRezkaSession.hasSession() && verified.selectFirst("form#check-form") == null
    }

    private fun encoded(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private data class AnubisChallenge(
        @JsonProperty("rules") val rules: Rules,
        @JsonProperty("challenge") val challenge: Challenge
    )

    private data class Rules(
        @JsonProperty("difficulty") val difficulty: Int
    )

    private data class Challenge(
        @JsonProperty("id") val id: String,
        @JsonProperty("randomData") val randomData: String
    )

    private data class LoginResponse(
        @JsonProperty("success") val success: Boolean? = null
    )
}

internal object AnubisProofOfWork {
    private const val MAX_ITERATIONS = 1 shl 28

    fun solve(randomData: String, difficulty: Int): Solution {
        require(randomData.isNotEmpty()) { "Проверка Anubis не содержит исходных данных" }
        require(difficulty in 1..8) { "Неподдерживаемая сложность Anubis: $difficulty" }
        val digest = MessageDigest.getInstance("SHA-256")
        val zeroBytes = difficulty / 2
        val oddNibble = difficulty % 2 != 0
        for (nonce in 0 until MAX_ITERATIONS) {
            val hash = digest.digest((randomData + nonce).toByteArray(StandardCharsets.UTF_8))
            var accepted = true
            for (index in 0 until zeroBytes) {
                if (hash[index].toInt() != 0) {
                    accepted = false
                    break
                }
            }
            if (accepted && oddNibble && hash[zeroBytes].toInt() and 0xF0 != 0) {
                accepted = false
            }
            if (accepted) return Solution(hash.toHex(), nonce)
        }
        error("Проверка Anubis превысила допустимое число попыток")
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    data class Solution(val hash: String, val nonce: Int)
}
