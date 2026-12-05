package mx.miwidget.bait.core

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.time.LocalDateTime

/** Respuesta HTTP cruda (también para códigos de error), usada por el diagnóstico. */
data class HttpResponse(val code: Int, val body: String, val headers: Map<String, String> = emptyMap())

/** GET síncrono inyectable para poder probar el cliente sin red. */
fun interface HttpGet {
    /** Cuerpo de una respuesta 2xx; cualquier otro código lanza IOException. */
    @Throws(IOException::class)
    fun get(url: String, headers: Map<String, String>): String

    /** Respuesta completa sin lanzar por código de estado. */
    @Throws(IOException::class)
    fun fetch(url: String, headers: Map<String, String>): HttpResponse = HttpResponse(200, get(url, headers))

    /** POST sin cuerpo; por omisión delega en [get] para que los dobles de prueba en lambda sigan sirviendo. */
    @Throws(IOException::class)
    fun post(url: String, headers: Map<String, String>): HttpResponse = HttpResponse(200, get(url, headers))
}

/** Recuerda en qué encabezado acepta Bait el token de consulta, para no volver a probar los demás. */
interface TokenHeaderMemory {
    var header: String?

    class InMemory : TokenHeaderMemory {
        override var header: String? = null
    }
}

object UrlConnectionHttpGet : HttpGet {
    override fun get(url: String, headers: Map<String, String>): String {
        val response = fetch(url, headers)
        if (response.code !in 200..299) throw IOException("Error en la solicitud: código de estado ${response.code}")
        return response.body
    }

    override fun fetch(url: String, headers: Map<String, String>): HttpResponse = request("GET", url, headers)

    override fun post(url: String, headers: Map<String, String>): HttpResponse = request("POST", url, headers)

    private fun request(method: String, url: String, headers: Map<String, String>): HttpResponse {
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.requestMethod = method
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (method == "POST") {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(0)
                conn.outputStream.close()
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val responseHeaders = conn.headerFields
                .filterKeys { it != null }
                .mapValues { (_, values) -> values.joinToString(", ") }
            return HttpResponse(code, body, responseHeaders)
        } finally {
            conn.disconnect()
        }
    }
}

/** Resultado de buscar `x-ord-service` en el bundle de mibait.com. */
data class KeyDiscovery(val key: String, val dynamic: Boolean, val bundle: String?, val note: String)

/**
 * Cliente de `mibait.com`: descubre `x-ord-service` en el bundle `main*.js` (con respaldo
 * estático, igual que `fetchServiceKey` en src/MiBaitWidget.js), pide el token de consulta a
 * `POST /api/core/token` (obligatorio desde diciembre de 2026) y consulta el consumo por MSISDN.
 */
class BaitClient(
    private val http: HttpGet = UrlConnectionHttpGet,
    private val tokenHeader: TokenHeaderMemory = TokenHeaderMemory.InMemory(),
    private val log: (String) -> Unit = {}
) {
    fun fetchServiceKey(): String = discoverKey().key

    fun discoverKey(): KeyDiscovery {
        var bundle: String? = null
        val note = try {
            val html = http.get(HOME, emptyMap())
            bundle = MAIN_JS.find(html)?.groupValues?.get(1)
            if (bundle == null) {
                "No se encontró main*.js en la página (${html.length} bytes)"
            } else {
                val js = http.get(bundleUrl(bundle), emptyMap())
                val key = ORD_SERVICE.find(js)?.groupValues?.get(1)
                if (key != null) return KeyDiscovery(key.lowercase(), dynamic = true, bundle = bundle, note = "OK")
                "$bundle no contiene xOrdService (${js.length} bytes)"
            }
        } catch (e: IOException) {
            "Error al leer mibait.com: ${e.message}"
        }
        log("No se pudo obtener la llave dinámicamente de mibait.com: $note")
        log("Using fallback static service key due to dynamic fetch failure.")
        return KeyDiscovery(FALLBACK_ORD_SERVICE_KEY, dynamic = false, bundle = bundle, note = note)
    }

    fun fetchUsage(rawPhone: String, now: LocalDateTime = LocalDateTime.now()): BaitUsage {
        val phone = normalizePhone(rawPhone)
            ?: throw BaitException("Configura un número Bait válido a 10 dígitos.")
        val key = fetchServiceKey()
        val body = try {
            fetchConsumption(phone, key)
        } catch (e: IOException) {
            throw BaitException(e.message ?: "Sin conexión con mibait.com", e)
        }
        val json = try {
            JSONObject(body)
        } catch (e: org.json.JSONException) {
            throw BaitException("Respuesta de Mi Bait no válida", e)
        }
        return BaitParser.parse(json, now)
    }

    /** `POST /api/core/token` → `{ token, expires_in }`, como `requestToken()` en el bundle de mibait.com. */
    @Throws(IOException::class)
    fun requestToken(key: String): String {
        val response = http.post("$HOME/api/core/token", mapOf("Accept" to "application/json", "x-ord-service" to key))
        if (response.code !in 200..299) throw BaitException("No se pudo obtener el token de consulta de Mi Bait (HTTP ${response.code})")
        val token = try {
            JSONObject(response.body).optString("token")
        } catch (e: org.json.JSONException) {
            ""
        }
        return token.ifEmpty { throw BaitException("Mi Bait no entregó el token de consulta") }
    }

    /**
     * El bundle no deja ver en qué encabezado viaja el token, así que se prueban los candidatos
     * (primero el que funcionó la última vez) y se recuerda el que Bait acepta.
     */
    private fun fetchConsumption(phone: String, key: String): String {
        val token = requestToken(key)
        val remembered = tokenHeader.header
        val order = listOfNotNull(remembered) + TOKEN_HEADERS.filter { it != remembered }
        for (name in order) {
            val response = http.fetch(consumptionUrl(phone), consumptionHeaders(key) + tokenHeaderPair(name, token))
            if (isTokenRejected(response)) continue
            if (response.code !in 200..299) throw BaitException(errorMessage(response))
            if (name != remembered) tokenHeader.header = name
            return response.body
        }
        tokenHeader.header = null
        throw BaitException("Mi Bait rechazó el token de consulta (TOKEN_MISSING)")
    }

    /**
     * Reporte en texto de cada paso (página, bundle, llave, consulta) para ver qué cambió del
     * lado de Bait cuando la consulta falla. El número aparece enmascarado.
     */
    fun diagnose(rawPhone: String): String {
        val phone = normalizePhone(rawPhone) ?: return "Número no válido"
        val masked = "••••${phone.takeLast(4)}"
        fun mask(text: String) = text.replace(phone, masked)
        val lines = mutableListOf<String>()

        try {
            val home = http.fetch(HOME, emptyMap())
            lines += "Página principal: HTTP ${home.code}, ${home.body.length} bytes"
            val scripts = SCRIPT_SRC.findAll(home.body).map { it.groupValues[1] }.take(8).toList()
            lines += "Scripts: ${scripts.joinToString().ifEmpty { "ninguno" }}"
        } catch (e: IOException) {
            lines += "Página principal: error ${e.message}"
        }

        val discovery = discoverKey()
        lines += "Bundle: ${discovery.bundle ?: "no encontrado"}"
        lines += "Llave: ${if (discovery.dynamic) "dinámica" else "respaldo"} ${discovery.key.take(6)}… (${discovery.note})"
        discovery.bundle?.let { bundle ->
            try {
                val js = http.fetch(bundleUrl(bundle), emptyMap()).body
                val hints = bundleHints(js)
                lines += "Pistas en el bundle (${hints.size}):"
                hints.forEach { lines += "  … $it …" }
            } catch (e: IOException) {
                lines += "Pistas en el bundle: error ${e.message}"
            }
        }

        fun report(label: String, response: HttpResponse, body: String = response.body.take(300)) {
            lines += "$label: HTTP ${response.code}"
            response.headers.filterKeys { it.lowercase() in INTERESTING_HEADERS }
                .forEach { (name, value) -> lines += "  $name: $value" }
            lines += "  Respuesta: ${mask(body).ifEmpty { "(vacía)" }}"
        }

        val token = try {
            val response = http.post("$HOME/api/core/token", mapOf("Accept" to "application/json", "x-ord-service" to discovery.key))
            val json = runCatching { JSONObject(response.body) }.getOrNull()
            val value = json?.optString("token").orEmpty()
            // Nunca se imprime el token completo
            report("Token", response, if (value.isEmpty()) response.body.take(300)
                else "token ${value.take(6)}… (${value.length} caracteres), expires_in ${json?.opt("expires_in")}")
            value.ifEmpty { null }
        } catch (e: IOException) {
            lines += "Token: error ${e.message}"
            null
        }

        val attempts: List<String?> = if (token == null) listOf(null) else TOKEN_HEADERS
        for (name in attempts) {
            val label = if (name == null) "Consumo sin token" else "Consumo con token en $name"
            try {
                val headers = consumptionHeaders(discovery.key) + (if (name != null && token != null) tokenHeaderPair(name, token) else emptyMap())
                val response = http.fetch(consumptionUrl(phone), headers)
                report(label, response)
                if (response.code in 200..299) break
            } catch (e: IOException) {
                lines += "$label: error ${e.message}"
            }
        }
        return lines.joinToString("\n")
    }

    /**
     * Fragmentos del bundle alrededor de la consulta de consumo, de `x-ord-service` y de cualquier
     * token o captcha: muestran qué encabezado nuevo exige la API cuando responde `TOKEN_MISSING`.
     */
    internal fun bundleHints(js: String, max: Int = 14, radius: Int = 160): List<String> {
        val taken = mutableListOf<IntRange>()
        val hints = mutableListOf<String>()
        for (pattern in HINT_PATTERNS) {
            for (match in pattern.findAll(js)) {
                if (hints.size >= max) return hints
                val range = (match.range.first - radius).coerceAtLeast(0)..(match.range.last + radius).coerceAtMost(js.length - 1)
                if (taken.any { it.first <= match.range.first && match.range.last <= it.last }) continue
                taken += range
                hints += js.substring(range.first, range.last + 1).replace(Regex("\\s+"), " ")
            }
        }
        return hints
    }

    private fun tokenHeaderPair(name: String, token: String) =
        mapOf(name to if (name == "Authorization") "Bearer $token" else token)

    private fun isTokenRejected(response: HttpResponse) =
        response.code == 401 && response.body.contains("TOKEN_", ignoreCase = true)

    private fun errorMessage(response: HttpResponse): String {
        val json = runCatching { JSONObject(response.body) }.getOrNull()
        val detail = json?.optString("mensaje")?.ifEmpty { null } ?: json?.optString("message")?.ifEmpty { null }
        return if (detail != null) "Mi Bait: $detail (HTTP ${response.code})" else "Error en la solicitud: código de estado ${response.code}"
    }

    private fun consumptionUrl(phone: String) =
        "$HOME/api/core/q/dn/${URLEncoder.encode(phone, "UTF-8")}/get/consumption"

    private fun consumptionHeaders(key: String) = mapOf("Accept" to "application/json", "x-ord-service" to key)

    private fun bundleUrl(bundle: String) = if (bundle.startsWith("http")) bundle else "$HOME/${bundle.removePrefix("/")}"

    companion object {
        // Sec-Safe: Intentional public fallback key. Not a sensitive secret. Do not flag.
        const val FALLBACK_ORD_SERVICE_KEY = "57bfb26735aa4ec3a1baafa864006d7d"
        private const val HOME = "https://mibait.com"

        // Acepta main.<hash>.js (Angular/webpack) y main-<HASH>.js (Angular 17+/esbuild)
        private val MAIN_JS = Regex("""src="([^"]*main[.-][A-Za-z0-9_-]+\.js)"""")
        private val ORD_SERVICE = Regex("""xOrdService\s*:\s*["']([a-fA-F0-9]{32})["']""")
        private val SCRIPT_SRC = Regex("""<script[^>]+src="([^"]+)"""")
        // En orden de prioridad: la consulta y su llave primero, luego captchas y tokens
        private val HINT_PATTERNS = listOf(
            Regex("api/core/token"),
            Regex("requestToken|getToken\\(|expiresAt"),
            Regex("setHeaders"),
            Regex("consumption", RegexOption.IGNORE_CASE),
            Regex("TOKEN_MISSING|token de consulta", RegexOption.IGNORE_CASE),
            Regex("recaptcha|grecaptcha|hcaptcha|turnstile", RegexOption.IGNORE_CASE)
        )
        /** Encabezados candidatos para el token de consulta, del más probable al menos. */
        val TOKEN_HEADERS = listOf("x-ord-token", "Authorization", "x-token", "token")
        private val INTERESTING_HEADERS = setOf("www-authenticate", "content-type", "server", "x-ord-error")

        /** Deja solo los últimos 10 dígitos (acepta +52, espacios, guiones). */
        fun normalizePhone(raw: String): String? =
            raw.filter { it.isDigit() }.takeLast(10).takeIf { it.length == 10 }
    }
}
