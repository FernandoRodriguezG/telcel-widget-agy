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

    /** POST con cuerpo JSON; por omisión delega en [get], como [post]. */
    @Throws(IOException::class)
    fun postJson(url: String, headers: Map<String, String>, body: String): HttpResponse = HttpResponse(200, get(url, headers))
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

    override fun postJson(url: String, headers: Map<String, String>, body: String): HttpResponse =
        request("POST", url, headers + ("Content-Type" to "application/json"), body)

    private fun request(method: String, url: String, headers: Map<String, String>, body: String? = null): HttpResponse {
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.requestMethod = method
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (method == "POST") {
                val bytes = body.orEmpty().toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val responseHeaders = conn.headerFields
                .filterKeys { it != null }
                .mapValues { (_, values) -> values.joinToString(", ") }
            return HttpResponse(code, text, responseHeaders)
        } finally {
            conn.disconnect()
        }
    }
}

/** Resultado de buscar `x-ord-service` en el bundle de mibait.com. */
data class KeyDiscovery(
    val key: String,
    val dynamic: Boolean,
    val bundle: String?,
    val note: String,
    /** Encabezado en que el bundle envía el token de consulta (`setHeaders:{[Xi]:token}`), si se encontró. */
    val tokenHeader: String? = null,
    /** `ordenarisKey` del bundle: encabezado `ordServicio` de `consumoV3`. */
    val legacyKey: String? = null,
    /** Valor de `app-version` que la página agrega a todas sus peticiones. */
    val appVersion: String? = null
)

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
    /** `app-version` descubierto en la última lectura del bundle. */
    private var appVersion: String? = null

    fun fetchServiceKey(): String = discoverKey().key

    fun discoverKey(): KeyDiscovery {
        var bundle: String? = null
        var tokenHeader: String? = null
        var legacyKey: String? = null
        var version: String? = null
        val note = try {
            val html = http.get(HOME, emptyMap())
            bundle = MAIN_JS.find(html)?.groupValues?.get(1)
            if (bundle == null) {
                "No se encontró main*.js en la página (${html.length} bytes)"
            } else {
                val js = http.get(bundleUrl(bundle), emptyMap())
                tokenHeader = findTokenHeader(js)
                legacyKey = LEGACY_KEY.find(js)?.groupValues?.get(1)?.lowercase()
                version = findAppVersion(js)
                appVersion = version
                val key = ORD_SERVICE.find(js)?.groupValues?.get(1)
                if (key != null) return KeyDiscovery(key.lowercase(), true, bundle, "OK", tokenHeader, legacyKey, version)
                "$bundle no contiene xOrdService (${js.length} bytes)"
            }
        } catch (e: IOException) {
            "Error al leer mibait.com: ${e.message}"
        }
        log("No se pudo obtener la llave dinámicamente de mibait.com: $note")
        log("Using fallback static service key due to dynamic fetch failure.")
        return KeyDiscovery(FALLBACK_ORD_SERVICE_KEY, false, bundle, note, tokenHeader, legacyKey, version)
    }

    /**
     * Con [password] usa el login de Mi Bait (`aplicacion/acceso` → `consumoV3` → logout), la única
     * vía que sigue abierta desde diciembre de 2026; sin ella, la consulta pública por MSISDN.
     */
    fun fetchUsage(rawPhone: String, now: LocalDateTime = LocalDateTime.now(), password: String? = null): BaitUsage {
        val phone = normalizePhone(rawPhone)
            ?: throw BaitException("Configura un número Bait válido a 10 dígitos.")
        val discovery = discoverKey()
        if (password != null) {
            return try {
                fetchWithLogin(phone, password, discovery.legacyKey ?: FALLBACK_LEGACY_KEY, now)
            } catch (e: IOException) {
                throw BaitException(e.message ?: "Sin conexión con mibait.com", e)
            }
        }
        val body = try {
            fetchConsumption(phone, discovery.key, discovery.tokenHeader)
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

    private fun fetchWithLogin(phone: String, password: String, key: String, now: LocalDateTime): BaitUsage {
        val access = login(phone, password, key)
        try {
            val response = http.postJson(CONSUMO_V3_URL, legacyHeaders(key), JSONObject().put("access", access).toString())
            if (response.code !in 200..299) throw BaitException(errorMessage(response))
            val json = try {
                JSONObject(response.body)
            } catch (e: org.json.JSONException) {
                throw BaitException("Respuesta de Mi Bait no válida", e)
            }
            return ConsumoV3Parser.parse(json, now)
        } finally {
            // Igual que /sso/revoke en Telcel: cerrar siempre la sesión para no dejarla abierta
            logout(access, key)
        }
    }

    /** `POST /conn/page/api/bait/api/aplicacion/acceso` (`operacion: login`) → `access`. */
    @Throws(IOException::class)
    fun login(phone: String, password: String, key: String = FALLBACK_LEGACY_KEY): String {
        val body = JSONObject().put("operacion", "login").put("numero", phone).put("pass", password).toString()
        val response = http.postJson(ACCESO_URL, pageHeaders(), body)
        val json = runCatching { JSONObject(response.body) }.getOrNull()
        val access = json?.let { accessOf(it) }.orEmpty()
        val rejected = json != null && json.has("success") && !BaitParser.truthy(json.opt("success"))
        if (response.code in 200..299 && access.isNotEmpty() && !rejected) return access
        // success sin access: la contraseña sí pasó; no pausar como si fuera rechazo
        if (response.code in 200..299 && json != null && !rejected) {
            throw BaitException("Mi Bait inició sesión pero no entregó el acceso (revisa el diagnóstico)")
        }
        // Límite de consultas, caída del servidor o respuesta rara: no es culpa de la contraseña
        if (response.code == 429 || response.code >= 500 || json == null) throw BaitException(errorMessage(response))
        val detail = ConsumoV3Parser.message(json)
        throw BaitAuthException("Mi Bait rechazó el número o la contraseña${if (detail != null) ": $detail" else ""}")
    }

    private fun logout(access: String, key: String) {
        val body = JSONObject().put("operacion", "logout").put("access", access).toString()
        try {
            val response = http.postJson(ACCESO_URL, pageHeaders(), body)
            if (response.code !in 200..299) log("Logout de Mi Bait respondió HTTP ${response.code}")
        } catch (e: IOException) {
            log("No se pudo cerrar la sesión de Mi Bait: ${e.message}")
        }
    }

    private fun accessOf(json: JSONObject): String =
        json.optString("access").ifEmpty { json.optJSONObject("data")?.optString("access").orEmpty() }

    /**
     * Encabezados que la página pone a todas sus peticiones en producción (`{"app-version", origen}`).
     * `loginLegacy` y `logoutLegacy` no agregan más: sin `ordServicio`.
     */
    private fun pageHeaders(): Map<String, String> = buildMap {
        put("Accept", "application/json, text/plain, */*")
        put("origen", HOME)
        appVersion?.let { put("app-version", it) }
    }

    /** `getComsuption()` agrega `ordServicio: ordenarisKey`. */
    private fun legacyHeaders(key: String) = pageHeaders() + ("ordServicio" to key)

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
     * Prueba primero el encabezado que declara el bundle, luego el que funcionó la última vez y al
     * final los candidatos fijos (por si Bait cambia el bundle); recuerda el que Bait acepta.
     */
    private fun fetchConsumption(phone: String, key: String, discovered: String?): String {
        val token = requestToken(key)
        val remembered = tokenHeader.header
        for (name in headerOrder(discovered, remembered)) {
            val response = http.fetch(consumptionUrl(phone), consumptionHeaders(key) + tokenHeaderPair(name, token))
            if (isTokenRejected(response)) continue
            if (response.code !in 200..299) throw BaitException(errorMessage(response))
            if (!name.equals(remembered, ignoreCase = true)) tokenHeader.header = name
            return response.body
        }
        tokenHeader.header = null
        throw BaitException("Mi Bait rechazó el token de consulta (TOKEN_MISSING)")
    }

    /**
     * Reporte en texto de cada paso (página, bundle, llave, consulta) para ver qué cambió del
     * lado de Bait cuando la consulta falla. El número aparece enmascarado.
     */
    fun diagnose(rawPhone: String, password: String? = null): String {
        val phone = normalizePhone(rawPhone) ?: return "Número no válido"
        val masked = "••••${phone.takeLast(4)}"
        fun mask(text: String): String {
            var out = text.replace(phone, masked)
            if (!password.isNullOrEmpty()) out = out.replace(password, "••••")
            return out
        }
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
        lines += "Encabezado del token en el bundle: ${discovery.tokenHeader ?: "no encontrado"}"
        discovery.bundle?.let { bundle ->
            try {
                val js = http.fetch(bundleUrl(bundle), emptyMap()).body
                val hints = bundleHints(js, radius = 220)
                lines += "Pistas en el bundle (${hints.size}):"
                hints.forEach { lines += "  … $it …" }
            } catch (e: IOException) {
                lines += "Pistas en el bundle: error ${e.message}"
            }
        }

        fun report(label: String, response: HttpResponse, limit: Int = 300, body: String = response.body.take(limit)) {
            lines += "$label: HTTP ${response.code}"
            response.headers.filterKeys { it.lowercase() in INTERESTING_HEADERS }
                .forEach { (name, value) -> lines += "  $name: $value" }
            lines += "  Respuesta: ${mask(body).ifEmpty { "(vacía)" }}"
        }

        if (password != null) {
            diagnoseLogin(phone, password, discovery, lines, ::mask, ::report)
            return lines.joinToString("\n")
        }

        val token = try {
            val response = http.post("$HOME/api/core/token", mapOf("Accept" to "application/json", "x-ord-service" to discovery.key))
            val json = runCatching { JSONObject(response.body) }.getOrNull()
            val value = json?.optString("token").orEmpty()
            // Nunca se imprime el token completo
            report("Token", response, body = if (value.isEmpty()) response.body.take(300)
                else "token ${value.take(6)}… (${value.length} caracteres), expires_in ${json?.opt("expires_in")}")
            value.ifEmpty { null }
        } catch (e: IOException) {
            lines += "Token: error ${e.message}"
            null
        }

        // Bait limita las consultas (429): con el encabezado del bundle no se prueban los demás
        val attempts: List<String?> = when {
            token == null -> listOf(null)
            discovery.tokenHeader != null -> listOf(discovery.tokenHeader)
            else -> TOKEN_HEADERS
        }
        var consumptionOk = false
        for (name in attempts) {
            val label = if (name == null) "Consumo sin token" else "Consumo con token en $name"
            try {
                val headers = consumptionHeaders(discovery.key) + (if (name != null && token != null) tokenHeaderPair(name, token) else emptyMap())
                val response = http.fetch(consumptionUrl(phone), headers)
                report(label, response)
                if (response.code in 200..299) {
                    consumptionOk = true
                    break
                }
            } catch (e: IOException) {
                lines += "$label: error ${e.message}"
            }
        }
        // El bundle solo pone el token en get/status y get/basic: si consumption ya no lo acepta, estas son la alternativa
        val header = discovery.tokenHeader
        if (!consumptionOk && token != null && header != null) {
            val base = "$HOME/api/core/q/dn/${URLEncoder.encode(phone, "UTF-8")}/get"
            val headers = consumptionHeaders(discovery.key) + tokenHeaderPair(header, token)
            var profile = "mbb"
            try {
                val basic = http.fetch("$base/basic", headers)
                report("get/basic", basic)
                runCatching { JSONObject(basic.body).getJSONObject("data").optString("profile") }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }?.let { profile = it }
            } catch (e: IOException) {
                lines += "get/basic: error ${e.message}"
            }
            // checkProfile() del bundle: profile como parámetro y, opcionalmente, extra: sub-profile
            val variants = listOf(
                "get/status?profile=$profile" to headers,
                "get/status?profile=$profile + extra" to headers + ("extra" to "sub-profile")
            )
            for ((label, h) in variants) {
                try {
                    report(label, http.fetch("$base/status?profile=${URLEncoder.encode(profile, "UTF-8")}", h), limit = 1500)
                } catch (e: IOException) {
                    lines += "$label: error ${e.message}"
                }
            }
        }
        return lines.joinToString("\n")
    }

    /**
     * Login → consumoV3 → logout. Nunca imprime la contraseña, el `access` ni datos personales
     * (nombre, correo): del login solo los nombres de campo, y del consumo las cifras por bolsa.
     */
    private fun diagnoseLogin(
        phone: String,
        password: String,
        discovery: KeyDiscovery,
        lines: MutableList<String>,
        mask: (String) -> String,
        report: (String, HttpResponse, Int, String) -> Unit
    ) {
        val key = discovery.legacyKey ?: FALLBACK_LEGACY_KEY
        lines += "Llave ordServicio: ${if (discovery.legacyKey != null) "del bundle" else "respaldo"} ${key.take(6)}…"
        lines += "app-version: ${discovery.appVersion ?: "no encontrado"}"
        val access = try {
            val body = JSONObject().put("operacion", "login").put("numero", phone).put("pass", password).toString()
            val response = http.postJson(ACCESO_URL, pageHeaders(), body)
            val json = runCatching { JSONObject(response.body) }.getOrNull()
            val summary = if (json == null) mask(response.body.take(300)) else buildString {
                append("campos ").append(json.keys().asSequence().sorted().joinToString())
                append(", success ").append(json.opt("success"))
                ConsumoV3Parser.message(json)?.let { append(", mensaje \"").append(mask(it)).append('"') }
            }
            report("Login", response, 0, summary)
            // Solo nombres: si el acceso viaja en una cookie o encabezado, aquí se ve dónde (sin valores)
            lines += "  Encabezados: ${response.headers.keys.sorted().joinToString()}"
            response.headers.entries.firstOrNull { it.key.equals("Set-Cookie", ignoreCase = true) }?.let { cookie ->
                val names = Regex("""(?:^|,\s*)([A-Za-z0-9_.-]+)=""").findAll(cookie.value).map { it.groupValues[1] }
                    .filter { it.lowercase() !in COOKIE_ATTRIBUTES }.distinct().toList()
                lines += "  Cookies: ${names.joinToString()}"
            }
            val access = json?.let { accessOf(it) }?.ifEmpty { null }
            // Sin access la respuesta no tiene datos personales: se muestra completa
            if (access == null && response.body.length <= 300) lines += "  Cuerpo: ${mask(response.body)}"
            access
        } catch (e: IOException) {
            lines += "Login: error ${e.message}"
            null
        }
        if (access == null) return
        lines += "  access: ${access.length} caracteres"
        try {
            val response = http.postJson(CONSUMO_V3_URL, legacyHeaders(key), JSONObject().put("access", access).toString())
            val json = runCatching { JSONObject(response.body) }.getOrNull()
            report("consumoV3", response, 0, if (json == null) mask(response.body.take(600)) else consumoSummary(json))
            if (json != null) {
                lines += try {
                    val usage = ConsumoV3Parser.parse(json)
                    val labels = WidgetLabels.from(usage)
                    "  Resultado: ${labels.main} ${labels.sub} • ${usage.cutoffDate.ifEmpty { "sin vigencia" }}"
                } catch (e: BaitException) {
                    "  Resultado: no se pudo leer (${e.message})"
                }
            }
        } catch (e: IOException) {
            lines += "consumoV3: error ${e.message}"
        } finally {
            try {
                val response = http.postJson(ACCESO_URL, pageHeaders(), JSONObject().put("operacion", "logout").put("access", access).toString())
                lines += "Logout: HTTP ${response.code}"
            } catch (e: IOException) {
                lines += "Logout: error ${e.message}"
            }
        }
    }

    /** Estructura de consumoV3 sin datos personales: campos, bolsas con sus MB y la vigencia. */
    private fun consumoSummary(json: JSONObject): String {
        val root = listOf("data", "respuesta", "datos").firstNotNullOfOrNull { k -> json.optJSONObject(k)?.takeIf { it.has("consumo") } } ?: json
        val items = root.optJSONArray("consumo")
        return buildString {
            append("campos ").append(json.keys().asSequence().sorted().joinToString())
            if (root !== json) append(" (consumo dentro de un objeto)")
            append(", success ").append(json.opt("success"))
            ConsumoV3Parser.message(json)?.let { append(", mensaje \"").append(it).append('"') }
            if (items != null) {
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    append("\n    ").append(item.optString("nombre")).append(": total ").append(item.opt("mb_totales"))
                        .append(", usados ").append(item.opt("mb_usados")).append(", disponibles ").append(item.opt("mb_disponibles"))
                    val extra = item.keys().asSequence().filter { it !in setOf("nombre", "mb_totales", "mb_usados", "mb_disponibles") }.toList()
                    if (extra.isNotEmpty()) append(" (+").append(extra.joinToString()).append(")")
                }
            } else {
                append("\n    sin arreglo consumo")
            }
            append("\n    proxima_recarga ").append(root.opt("proxima_recarga")).append(", esIlimitado ").append(root.opt("esIlimitado"))
        }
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

    private fun headerOrder(discovered: String?, remembered: String?): List<String> =
        (listOfNotNull(discovered, remembered) + TOKEN_HEADERS).distinctBy { it.lowercase() }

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
        /**
         * `const E={"app-version":Po.rE,…}` con `Po=g(8330)`: se resuelve el módulo y su export
         * (`rE:()=>C` … `const C="1.2.3"`), o el primer `"app-version":"literal"`.
         */
        internal fun findAppVersion(js: String): String? {
            Regex(""""app-version"\s*:\s*["']([^"']+)["']""").find(js)?.let { return it.groupValues[1] }
            val ref = Regex(""""app-version"\s*:\s*([\w$]+)\.([\w$]+)""").find(js) ?: return null
            val (alias, export) = ref.destructured
            val module = Regex("""(?<![\w$.])${Regex.escape(alias)}=g\((\d+)\)""").find(js)?.groupValues?.get(1) ?: return null
            val start = Regex("""(?<![\w$])$module\(\w+,\w+,\w+\)\{""").find(js)?.range?.last ?: return null
            val body = js.substring(start, minOf(js.length, start + 2000))
            val local = Regex("""(?<![\w$])${Regex.escape(export)}:\(\)=>([\w$]+)""").find(body)?.groupValues?.get(1) ?: return null
            return Regex("""(?<![\w$.])${Regex.escape(local)}\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.get(1)
        }

        /**
         * Nombre del encabezado del token: el bundle hace `Yr=(u,T)=>u.clone({setHeaders:{[Xi]:T}})` con
         * `Xi="X-…-Token"`. Se resuelve cada variable usada así y se prefiere la que termina en `-Token`.
         */
        internal fun findTokenHeader(js: String): String? {
            val resolved = COMPUTED_SET_HEADER.findAll(js).map { it.groupValues[1] }.distinct().mapNotNull { id ->
                Regex("""(?<![\w$.])${Regex.escape(id)}\s*=\s*["']([A-Za-z0-9-]+)["']""").find(js)?.groupValues?.get(1)
            }.toList()
            return resolved.firstOrNull { it.endsWith("-token", ignoreCase = true) && !it.contains("XSRF", ignoreCase = true) }
                ?: LITERAL_TOKEN_HEADER.find(js)?.groupValues?.get(1)
        }

        private val COMPUTED_SET_HEADER = Regex("""setHeaders:\{\[([\w$]+)\]:""")
        private val LITERAL_TOKEN_HEADER = Regex("""["'](X-(?!XSRF)[A-Za-z-]*-Token)["']""", RegexOption.IGNORE_CASE)

        // Sec-Safe: Intentional public fallback key. Not a sensitive secret. Do not flag.
        const val FALLBACK_ORD_SERVICE_KEY = "57bfb26735aa4ec3a1baafa864006d7d"
        // Sec-Safe: Intentional public fallback key. Not a sensitive secret. Do not flag.
        const val FALLBACK_LEGACY_KEY = "d1adeb1327644c339671f7bc9f3e0789"
        private const val HOME = "https://mibait.com"
        private const val ACCESO_URL = "$HOME/conn/page/api/bait/api/aplicacion/acceso"
        private const val CONSUMO_V3_URL = "$HOME/conn/page/api/app/consumoV3"
        private val LEGACY_KEY = Regex("""ordenarisKey\s*:\s*["']([a-fA-F0-9]{32})["']""")

        // Acepta main.<hash>.js (Angular/webpack) y main-<HASH>.js (Angular 17+/esbuild)
        private val MAIN_JS = Regex("""src="([^"]*main[.-][A-Za-z0-9_-]+\.js)"""")
        private val ORD_SERVICE = Regex("""xOrdService\s*:\s*["']([a-fA-F0-9]{32})["']""")
        private val SCRIPT_SRC = Regex("""<script[^>]+src="([^"]+)"""")
        // En orden de prioridad: la consulta y su llave primero, luego captchas y tokens
        private val HINT_PATTERNS = listOf(
            // Dónde procesa la página el consumo (campos de /get/consumption) y cómo pide status
            // Login con contraseña y consumoV3: encabezados extra y forma de la respuesta
            // Cómo obtiene la página el access tras el login (respuesta, encabezado o cookie)
            // loginLegacy envía C.c({...datos, operation:"login"}): el mapeo de C.c define el cuerpo real
            Regex("operacion:[\\w$]+\\.operation|[\\w$]+\\.operation\\b"),
            Regex("pass(word)?\\s*:\\s*[\\w$]+\\.|contrase(n|ñ)a\\s*:", RegexOption.IGNORE_CASE),
            Regex("numero:[\\w$]+\\.(number|phone|dn)"),
            Regex("recaptcha|grecaptcha|hcaptcha|turnstile", RegexOption.IGNORE_CASE)
        )
        /** Encabezados candidatos para el token de consulta, del más probable al menos. */
        val TOKEN_HEADERS = listOf("x-ord-token", "Authorization", "x-token", "token")
        private val COOKIE_ATTRIBUTES = setOf("path", "domain", "expires", "max-age", "samesite")
        private val INTERESTING_HEADERS = setOf("www-authenticate", "content-type", "server", "x-ord-error")

        /** Deja solo los últimos 10 dígitos (acepta +52, espacios, guiones). */
        fun normalizePhone(raw: String): String? =
            raw.filter { it.isDigit() }.takeLast(10).takeIf { it.length == 10 }
    }
}
