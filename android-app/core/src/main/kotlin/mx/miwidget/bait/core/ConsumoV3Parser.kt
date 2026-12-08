package mx.miwidget.bait.core

import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

/**
 * Respuesta de `POST /conn/page/api/app/consumoV3` (login con número y contraseña), que
 * Mi Bait exige desde diciembre de 2026 porque cerró `/get/consumption` sin sesión.
 *
 * Formato documentado en "Mexican Carriers Widget API.md" §1.3: `consumo[]` con `nombre`,
 * `mb_totales`, `mb_usados`, `mb_disponibles`; `proxima_recarga`; `esIlimitado`. Como no se ha
 * visto una respuesta real, el parser tolera que venga envuelta en `data`/`respuesta`, números
 * como texto y varios formatos de fecha. Igual que [BaitParser], solo cuenta datos de velocidad
 * normal y reducida (ignora redes sociales, uso internacional, minutos y SMS). 1 GB = 1024 MB.
 */
object ConsumoV3Parser {
    private val BUCKET_NAMES = mapOf(
        "datosVelocidadNormal" to "Velocidad normal",
        "datosVelocidadReducida" to "Velocidad reducida"
    )

    fun parse(payload: JSONObject, now: LocalDateTime = LocalDateTime.now()): BaitUsage {
        if (payload.has("success") && !BaitParser.truthy(payload.opt("success"))) {
            throw BaitException(message(payload) ?: "Mi Bait no entregó el consumo")
        }
        val root = listOf("data", "respuesta", "datos").firstNotNullOfOrNull { key ->
            payload.optJSONObject(key)?.takeIf { it.has("consumo") }
        } ?: payload
        val items = root.optJSONArray("consumo") ?: throw BaitException("Respuesta de Mi Bait sin datos de consumo")

        val buckets = mutableListOf<BaitBucket>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.optString("nombre")
            val name = BUCKET_NAMES[id] ?: continue
            val total = BaitParser.number(item.opt("mb_totales"))
            val used = if (item.has("mb_usados")) BaitParser.number(item.opt("mb_usados")) else null
            val available = if (item.has("mb_disponibles")) BaitParser.number(item.opt("mb_disponibles"))
                else maxOf(0.0, total - (used ?: 0.0))
            if (total <= 0 && available <= 0) continue
            buckets += BaitBucket(id, name, used ?: maxOf(0.0, total - available), total, available)
        }
        if (buckets.isEmpty()) throw BaitException("Sin bolsas de datos activas en la línea Bait")

        val today = now.toLocalDate()
        val cutoff = parseFlexibleDate(root.optString("proxima_recarga"))
        return BaitUsage(
            consumedMB = buckets.sumOf { it.consumedMB },
            totalMB = buckets.sumOf { it.totalMB },
            availableMB = buckets.sumOf { it.availableMB },
            daysLeft = if (cutoff != null) maxOf(0, ChronoUnit.DAYS.between(today, cutoff).toInt()) else 0,
            cutoffDate = if (cutoff != null) "${cutoff.dayOfMonth} de ${BaitParser.MONTHS_ES[cutoff.monthValue - 1]}" else "",
            cutoffISO = cutoff?.toString(),
            planName = if (BaitParser.truthy(root.opt("esIlimitado"))) "Bait Ilimitado" else "Mi Bait",
            promo = false,
            buckets = buckets,
            updatedAt = "%02d:%02d".format(now.hour, now.minute)
        )
    }

    internal fun message(json: JSONObject): String? =
        listOf("mensaje", "message", "msg").firstNotNullOfOrNull { json.optString(it).ifEmpty { null } }

    private val YMD = Regex("""(\d{4})[-/](\d{1,2})[-/](\d{1,2})""")
    private val DMY = Regex("""(\d{1,2})[-/](\d{1,2})[-/](\d{4})""")

    /** `2026-12-28`, `2026-12-28T23:59:59`, `2026/12/28 23:59`, `28/12/2026` o `28-12-2026`. */
    internal fun parseFlexibleDate(value: String?): LocalDate? {
        val text = value.orEmpty().trim()
        YMD.find(text)?.let { m ->
            return runCatching { LocalDate.of(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt()) }.getOrNull()
        }
        DMY.find(text)?.let { m ->
            return runCatching { LocalDate.of(m.groupValues[3].toInt(), m.groupValues[2].toInt(), m.groupValues[1].toInt()) }.getOrNull()
        }
        return null
    }
}
