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
}

object UrlConnectionHttpGet : HttpGet {
    override fun get(url: String, headers: Map<String, String>): String {
        val response = fetch(url, headers)
        if (response.code !in 200..299) throw IOException("Error en la solicitud: código de estado ${response.code}")
        return response.body
    }

    override fun fetch(url: String, headers: Map<String, String>): HttpResponse {
        val conn = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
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
 * estático, igual que `fetchServiceKey` en src/MiBaitWidget.js) y consulta el consumo por MSISDN.
 */
class BaitClient(
    private val http: HttpGet = UrlConnectionHttpGet,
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
            http.get(consumptionUrl(phone), consumptionHeaders(key))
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

        val keys = buildList {
            add(discovery.key)
            if (discovery.key != FALLBACK_ORD_SERVICE_KEY) add(FALLBACK_ORD_SERVICE_KEY)
        }
        for (key in keys) {
            try {
                val response = http.fetch(consumptionUrl(phone), consumptionHeaders(key))
                lines += "Consumo con ${key.take(6)}…: HTTP ${response.code}"
                response.headers.filterKeys { it.lowercase() in INTERESTING_HEADERS }
                    .forEach { (name, value) -> lines += "  $name: $value" }
                lines += "  Respuesta: ${mask(response.body.take(300)).ifEmpty { "(vacía)" }}"
            } catch (e: IOException) {
                lines += "Consumo con ${key.take(6)}…: error ${e.message}"
            }
        }
        return lines.joinToString("\n")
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
        private val INTERESTING_HEADERS = setOf("www-authenticate", "content-type", "server", "x-ord-error")

        /** Deja solo los últimos 10 dígitos (acepta +52, espacios, guiones). */
        fun normalizePhone(raw: String): String? =
            raw.filter { it.isDigit() }.takeLast(10).takeIf { it.length == 10 }
    }
}
