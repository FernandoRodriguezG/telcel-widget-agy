package mx.miwidget.bait.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

class ConsumoV3ParserTest {
    private val now = LocalDateTime.parse("2026-12-08T10:05")

    @Test
    fun sumsNormalAndReducedSpeedIgnoringOthers() {
        val json = JSONObject(
            """{"success":true,"proxima_recarga":"2026-12-28","esIlimitado":false,"consumo":[
              {"nombre":"datosVelocidadNormal","mb_totales":12503,"mb_usados":1503,"mb_disponibles":11000},
              {"nombre":"datosVelocidadReducida","mb_totales":"530.0","mb_usados":"30","mb_disponibles":"500"},
              {"nombre":"datosRedesSociales","mb_totales":5000,"mb_usados":0,"mb_disponibles":5000},
              {"nombre":"datosUsoInternacional","mb_totales":1000,"mb_usados":0,"mb_disponibles":1000},
              {"nombre":"minutos","mb_totales":1500,"mb_usados":10,"mb_disponibles":1490}]}"""
        )
        val usage = ConsumoV3Parser.parse(json, now)
        assertEquals(13033.0, usage.totalMB, 0.0)
        assertEquals(11500.0, usage.availableMB, 0.0)
        assertEquals(1533.0, usage.consumedMB, 0.0)
        assertEquals(20, usage.daysLeft)
        assertEquals("28 de diciembre", usage.cutoffDate)
        assertEquals("2026-12-28", usage.cutoffISO)
        assertEquals(listOf("Velocidad normal", "Velocidad reducida"), usage.buckets.map { it.name })
        assertEquals("Mi Bait", usage.planName)
        assertEquals("10:05", usage.updatedAt)
    }

    @Test
    fun acceptsWrappedPayloadMissingFieldsAndUnlimited() {
        val json = JSONObject(
            """{"success":true,"data":{"proxima_recarga":"28/12/2026 23:59","esIlimitado":true,"consumo":[
              {"nombre":"datosVelocidadNormal","mb_totales":2048,"mb_usados":1024}]}}"""
        )
        val usage = ConsumoV3Parser.parse(json, now)
        assertEquals(1024.0, usage.availableMB, 0.0)
        assertEquals("2026-12-28", usage.cutoffISO)
        assertEquals("Bait Ilimitado", usage.planName)
    }

    @Test
    fun errorsBecomeBaitException() {
        val e = assertThrows(BaitException::class.java) {
            ConsumoV3Parser.parse(JSONObject("""{"success":false,"mensaje":"Sesión expirada"}"""), now)
        }
        assertEquals("Sesión expirada", e.message)
        assertThrows(BaitException::class.java) { ConsumoV3Parser.parse(JSONObject("""{"success":true}"""), now) }
        assertThrows(BaitException::class.java) {
            ConsumoV3Parser.parse(JSONObject("""{"consumo":[{"nombre":"datosRedesSociales","mb_totales":10}]}"""), now)
        }
    }

    @Test
    fun parsesSeveralDateFormats() {
        val expected = LocalDate.of(2026, 1, 5)
        listOf("2026-01-05", "2026-01-05T23:59:59Z", "2026/1/5 10:00", "05/01/2026", "5-1-2026").forEach {
            assertEquals(it, expected, ConsumoV3Parser.parseFlexibleDate(it))
        }
        assertEquals(null, ConsumoV3Parser.parseFlexibleDate(""))
        assertEquals(null, ConsumoV3Parser.parseFlexibleDate("2026-13-40"))
    }
}
