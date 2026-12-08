package mx.miwidget.bait.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File
import java.io.IOException
import java.time.LocalDateTime

class BaitClientTest {
    private val payload = org.json.JSONObject(
        File(System.getProperty("baitFixturesDir"), "plan_mas_bono.json").readText()
    ).getJSONObject("payload").toString()

    @Test
    fun usesKeyDiscoveredInMainBundle() {
        val seen = mutableListOf<Pair<String, Map<String, String>>>()
        val http = HttpGet { url, headers ->
            seen += url to headers
            when {
                url == "https://mibait.com" -> """<script src="main.abc123.js" type="module"></script>"""
                url == "https://mibait.com/main.abc123.js" -> """x={xOrdService:"0123456789abcdef0123456789abcdef"}"""
                url == "https://mibait.com/api/core/token" -> """{"token":"tok123","expires_in":300}"""
                else -> payload
            }
        }
        val usage = BaitClient(http).fetchUsage("+52 55 1234 5678", LocalDateTime.parse("2026-10-20T10:09"))
        assertEquals(11264.0, usage.availableMB, 0.0)
        val (url, headers) = seen.last()
        assertEquals("https://mibait.com/api/core/q/dn/5512345678/get/consumption", url)
        assertEquals("0123456789abcdef0123456789abcdef", headers["x-ord-service"])
        assertEquals("tok123", headers[BaitClient.TOKEN_HEADERS.first()])
        assertEquals("0123456789abcdef0123456789abcdef", seen.single { it.first.endsWith("/api/core/token") }.second["x-ord-service"])
    }

    /** Simula a Bait aceptando el token solo en [accepted]; cuenta las consultas de consumo. */
    private class TokenServer(private val accepted: String, private val value: String) : HttpGet {
        var consumptionCalls = 0
        override fun get(url: String, headers: Map<String, String>) = fetch(url, headers).body
        override fun post(url: String, headers: Map<String, String>) =
            HttpResponse(200, """{"token":"t-1","expires_in":300}""")
        override fun fetch(url: String, headers: Map<String, String>): HttpResponse = when {
            url == "https://mibait.com" -> HttpResponse(200, "<html></html>")
            else -> {
                consumptionCalls++
                if (headers[accepted] == value) HttpResponse(200, payloadBody)
                else HttpResponse(401, """{"success":false,"code":"TOKEN_MISSING","mensaje":"El token de consulta es obligatorio."}""")
            }
        }
        companion object { lateinit var payloadBody: String }
    }

    @Test
    fun findsAndRemembersTokenHeader() {
        TokenServer.payloadBody = payload
        val memory = TokenHeaderMemory.InMemory()
        val server = TokenServer("Authorization", "Bearer t-1")
        BaitClient(server, memory).fetchUsage("5512345678", LocalDateTime.parse("2026-10-20T10:09"))
        assertEquals("Authorization", memory.header)
        assertEquals(2, server.consumptionCalls)

        server.consumptionCalls = 0
        BaitClient(server, memory).fetchUsage("5512345678", LocalDateTime.parse("2026-10-20T10:09"))
        assertEquals(1, server.consumptionCalls)
    }

    @Test
    fun rejectedTokenOnEveryHeaderIsReported() {
        val memory = TokenHeaderMemory.InMemory().apply { header = "token" }
        val e = assertThrows(BaitException::class.java) {
            BaitClient(TokenServer("x-otro", "t-1"), memory).fetchUsage("5512345678")
        }
        assertTrue(e.message, e.message!!.contains("TOKEN_MISSING"))
        assertNull(memory.header)
    }

    @Test
    fun serverErrorMessageIsShown() {
        val http = object : HttpGet {
            override fun get(url: String, headers: Map<String, String>) = fetch(url, headers).body
            override fun post(url: String, headers: Map<String, String>) = HttpResponse(200, """{"token":"t"}""")
            override fun fetch(url: String, headers: Map<String, String>) =
                if (url == "https://mibait.com") HttpResponse(200, "")
                else HttpResponse(429, """{"success":false,"mensaje":"Has excedido el número de consultas permitidas."}""")
        }
        val e = assertThrows(BaitException::class.java) { BaitClient(http).fetchUsage("5512345678") }
        assertEquals("Mi Bait: Has excedido el número de consultas permitidas. (HTTP 429)", e.message)
    }

    @Test
    fun fallsBackToStaticKeyWhenDiscoveryFails() {
        val logs = mutableListOf<String>()
        val http = HttpGet { url, _ -> if (url.contains("/api/")) payload else throw IOException("offline") }
        assertEquals(BaitClient.FALLBACK_ORD_SERVICE_KEY, BaitClient(http, log = { logs += it }).fetchServiceKey())
        assertEquals(2, logs.size)
    }

    @Test
    fun networkAndInputErrorsBecomeBaitException() {
        val offline = BaitClient(HttpGet { _, _ -> throw IOException("Error en la solicitud: código de estado 503") })
        val e = assertThrows(BaitException::class.java) { offline.fetchUsage("5512345678") }
        assertEquals("Error en la solicitud: código de estado 503", e.message)
        assertThrows(BaitException::class.java) { offline.fetchUsage("12345") }
        assertThrows(BaitException::class.java) {
            BaitClient(HttpGet { _, _ -> "<html>" }).fetchUsage("5512345678")
        }
    }

    @Test
    fun normalizesPhone() {
        assertEquals("5512345678", BaitClient.normalizePhone("55-1234-5678"))
        assertEquals("5512345678", BaitClient.normalizePhone("+52 1 55 1234 5678"))
        assertNull(BaitClient.normalizePhone("123"))
    }

    @Test
    fun discoversKeyInEsbuildBundleName() {
        val http = HttpGet { url, _ ->
            when (url) {
                "https://mibait.com" -> """<script src="/main-AB12CD34.js" type="module"></script>"""
                "https://mibait.com/main-AB12CD34.js" -> """const e={xOrdService: "ABCDEF0123456789ABCDEF0123456789"}"""
                else -> throw IOException("inesperado $url")
            }
        }
        val discovery = BaitClient(http).discoverKey()
        assertEquals(true, discovery.dynamic)
        assertEquals("abcdef0123456789abcdef0123456789", discovery.key)
        assertEquals("/main-AB12CD34.js", discovery.bundle)
    }

    @Test
    fun diagnoseReportsEachStepAndMasksPhone() {
        val http = object : HttpGet {
            override fun get(url: String, headers: Map<String, String>) = fetch(url, headers).body
            override fun fetch(url: String, headers: Map<String, String>) = when {
                url == "https://mibait.com" -> HttpResponse(200, """<script src="main-XYZ.js"></script>""")
                url.endsWith("main-XYZ.js") -> HttpResponse(200, "sin llave")
                else -> HttpResponse(
                    401,
                    """{"success":false,"message":"Unauthorized dn 5512345678"}""",
                    mapOf("WWW-Authenticate" to "Bearer")
                )
            }
        }
        val report = BaitClient(http).diagnose("5512345678")
        assertTrue(report, report.contains("Bundle: main-XYZ.js"))
        assertTrue(report, report.contains("Llave: respaldo 57bfb2…"))
        assertTrue(report, report.contains("HTTP 401"))
        assertTrue(report, report.contains("WWW-Authenticate: Bearer"))
        assertTrue(report, report.contains("••••5678"))
        assertFalse(report, report.contains("5512345678"))
    }

    @Test
    fun bundleHintsFindTokenHeaderNearConsumption() {
        val js = "x".repeat(500) + """c=q=>({operacion:q.operation,numero:q.number,pass:q.password})""" +
            "y".repeat(500) + """grecaptcha.execute("site",{action:"consumo"})"""
        val hints = BaitClient().bundleHints(js)
        assertTrue(hints.toString(), hints.any { it.contains("pass:q.password") })
        assertTrue(hints.toString(), hints.any { it.contains("grecaptcha") })
        assertEquals(2, hints.size)
    }

    @Test
    fun findsTokenHeaderDeclaredInBundle() {
        // Forma real del bundle de mibait.com (diciembre de 2026), con otro setHeaders computado antes
        val js = """a.clone({setHeaders:{[Ne]:me}});const Ne="X-XSRF-TOKEN";""" +
            """const Xi="X-Consulta-Token",ps=/\/api\/core\/q\/(dn|iccid)\/[^/]+\/get\/(status|basic)(\/|\?|${'$'})/,""" +
            """Yr=(u,T)=>T?u.clone({setHeaders:{[Xi]:T}}):u;"""
        assertEquals("X-Consulta-Token", BaitClient.findTokenHeader(js))
        assertEquals("X-Otro-Token", BaitClient.findTokenHeader("""h={"X-XSRF-TOKEN":1,"X-Otro-Token":2}"""))
        assertNull(BaitClient.findTokenHeader("sin encabezados"))
    }

    @Test
    fun triesDiscoveredHeaderFirst() {
        TokenServer.payloadBody = payload
        val server = object : HttpGet {
            val consumption = mutableListOf<Map<String, String>>()
            override fun get(url: String, headers: Map<String, String>) = fetch(url, headers).body
            override fun post(url: String, headers: Map<String, String>) = HttpResponse(200, """{"token":"t-1","expires_in":300}""")
            override fun fetch(url: String, headers: Map<String, String>): HttpResponse = when {
                url == "https://mibait.com" -> HttpResponse(200, """<script src="main.abc.js"></script>""")
                url.endsWith("main.abc.js") -> HttpResponse(200, """xOrdService:"0123456789abcdef0123456789abcdef",Xi="X-Consulta-Token",Yr=(u,T)=>u.clone({setHeaders:{[Xi]:T}})""")
                else -> {
                    consumption += headers
                    if (headers["X-Consulta-Token"] == "t-1") HttpResponse(200, payload) else HttpResponse(401, """{"code":"TOKEN_MISSING"}""")
                }
            }
        }
        val memory = TokenHeaderMemory.InMemory()
        BaitClient(server, memory).fetchUsage("5512345678", LocalDateTime.parse("2026-10-20T10:09"))
        assertEquals(1, server.consumption.size)
        assertEquals("X-Consulta-Token", memory.header)
    }

    /** Simula el login de Mi Bait: registra cada POST y responde según la operación. */
    private class LoginServer(
        private val password: String = "secreta 1",
        private val consumo: HttpResponse? = null
    ) : HttpGet {
        val calls = mutableListOf<Triple<String, Map<String, String>, org.json.JSONObject>>()
        override fun get(url: String, headers: Map<String, String>) = fetch(url, headers).body
        override fun fetch(url: String, headers: Map<String, String>) = when {
            url == "https://mibait.com" -> HttpResponse(200, """<script src="main.abc.js"></script>""")
            url.endsWith("main.abc.js") -> HttpResponse(200, """{xOrdService:"57bfb26735aa4ec3a1baafa864006d7d",ordenarisKey:"0123456789abcdef0123456789abcdef"}""")
            else -> HttpResponse(404, "")
        }
        override fun postJson(url: String, headers: Map<String, String>, body: String): HttpResponse {
            val json = org.json.JSONObject(body)
            calls += Triple(url, headers, json)
            return when {
                url.endsWith("/aplicacion/acceso") && json.optString("operacion") == "login" ->
                    if (json.optString("pass") == password && json.optString("numero") == "5512345678")
                        HttpResponse(200, """{"success":true,"access":"ACC-123","numero":"5512345678","nombre":"Fulano","email":"f@x.mx"}""")
                    else HttpResponse(200, """{"success":false,"mensaje":"Usuario o contraseña incorrectos"}""")
                url.endsWith("/aplicacion/acceso") -> HttpResponse(200, """{"success":true}""")
                url.endsWith("/consumoV3") -> consumo ?: HttpResponse(
                    200,
                    """{"success":true,"proxima_recarga":"2026-12-28","consumo":[{"nombre":"datosVelocidadNormal","mb_totales":12288,"mb_usados":2048,"mb_disponibles":10240}]}"""
                )
                else -> HttpResponse(404, "")
            }
        }
    }

    @Test
    fun loginFetchesConsumoV3AndAlwaysLogsOut() {
        val server = LoginServer()
        val usage = BaitClient(server).fetchUsage("5512345678", LocalDateTime.parse("2026-12-08T10:00"), password = "secreta 1")
        assertEquals(10240.0, usage.availableMB, 0.0)
        assertEquals(listOf("login", "consumoV3", "logout"), server.calls.map { (url, _, body) ->
            if (url.endsWith("/consumoV3")) "consumoV3" else body.optString("operacion")
        })
        val (_, consumoHeaders, consumoBody) = server.calls[1]
        assertEquals("ACC-123", consumoBody.getString("access"))
        assertEquals("0123456789abcdef0123456789abcdef", consumoHeaders["ordServicio"])
        assertEquals("ACC-123", server.calls[2].third.getString("access"))
    }

    @Test
    fun logsOutEvenWhenConsumoFails() {
        val server = LoginServer(consumo = HttpResponse(500, """{"success":false,"mensaje":"Servicio no disponible"}"""))
        val e = assertThrows(BaitException::class.java) {
            BaitClient(server).fetchUsage("5512345678", password = "secreta 1")
        }
        assertEquals("Mi Bait: Servicio no disponible (HTTP 500)", e.message)
        assertEquals("logout", server.calls.last().third.optString("operacion"))
    }

    @Test
    fun wrongPasswordIsAuthErrorWithoutConsumoOrLogout() {
        val server = LoginServer()
        val e = assertThrows(BaitAuthException::class.java) {
            BaitClient(server).fetchUsage("5512345678", password = "otra")
        }
        assertEquals("Mi Bait rechazó el número o la contraseña: Usuario o contraseña incorrectos", e.message)
        assertEquals(1, server.calls.size)
    }

    @Test
    fun rateLimitOnLoginIsNotAuthError() {
        val http = object : HttpGet {
            override fun get(url: String, headers: Map<String, String>) = ""
            override fun postJson(url: String, headers: Map<String, String>, body: String) =
                HttpResponse(429, """{"success":false,"mensaje":"Has excedido el número de consultas permitidas."}""")
        }
        val e = assertThrows(BaitException::class.java) { BaitClient(http).fetchUsage("5512345678", password = "x") }
        assertFalse(e is BaitAuthException)
        assertEquals("Mi Bait: Has excedido el número de consultas permitidas. (HTTP 429)", e.message)
    }

    @Test
    fun loginDiagnosticHidesPasswordAccessAndPersonalData() {
        val report = BaitClient(LoginServer()).diagnose("5512345678", password = "secreta 1")
        assertTrue(report, report.contains("Login: HTTP 200"))
        assertTrue(report, report.contains("campos access, email, nombre, numero, success"))
        assertTrue(report, report.contains("datosVelocidadNormal: total 12288, usados 2048, disponibles 10240"))
        assertTrue(report, report.contains("Resultado: 10.00 GB libres de 12.0 GB"))
        assertTrue(report, report.contains("Logout: HTTP 200"))
        listOf("secreta 1", "ACC-123", "Fulano", "f@x.mx", "5512345678").forEach {
            assertFalse("$it en: $report", report.contains(it))
        }
    }

    @Test
    fun loginWithoutAccessIsNotTreatedAsWrongPassword() {
        val http = object : HttpGet {
            override fun get(url: String, headers: Map<String, String>) = ""
            override fun postJson(url: String, headers: Map<String, String>, body: String) =
                HttpResponse(200, """{"success":true}""", mapOf("Set-Cookie" to "SESSION=abc; Path=/; HttpOnly, XSRF=1; Path=/"))
        }
        val e = assertThrows(BaitException::class.java) { BaitClient(http).fetchUsage("5512345678", password = "x") }
        assertFalse(e is BaitAuthException)
        val report = BaitClient(http).diagnose("5512345678", password = "x")
        assertTrue(report, report.contains("Encabezados: Set-Cookie"))
        assertTrue(report, report.contains("Cookies: SESSION, XSRF"))
        assertFalse(report, report.contains("abc"))
    }

    @Test
    fun findsAppVersionThroughModuleExport() {
        val js = """var Po=g(8330);const E={"app-version":Po.rE,origen:window.location.origin};""" +
            """8330(We,le,g){g.d(le,{rE:()=>C});const C="3.12.0"}"""
        assertEquals("3.12.0", BaitClient.findAppVersion(js))
        assertEquals("2.0", BaitClient.findAppVersion(""""app-version":"2.0""""))
        assertNull(BaitClient.findAppVersion("nada"))
    }

    @Test
    fun loginLikeThePageWithoutOrdServicio() {
        val server = LoginServer()
        BaitClient(server).fetchUsage("5512345678", password = "secreta 1")
        val (_, loginHeaders, _) = server.calls[0]
        assertNull(loginHeaders["ordServicio"])
        assertEquals("https://mibait.com", loginHeaders["origen"])
        assertEquals("0123456789abcdef0123456789abcdef", server.calls[1].second["ordServicio"])
        assertNull(server.calls[2].second["ordServicio"])
    }
}
