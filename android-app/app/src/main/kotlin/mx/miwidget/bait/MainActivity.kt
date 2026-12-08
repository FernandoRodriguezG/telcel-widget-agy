package mx.miwidget.bait

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mx.miwidget.bait.core.BaitClient
import mx.miwidget.bait.core.BaitUsage
import mx.miwidget.bait.core.WidgetLabels
import mx.miwidget.bait.data.PhoneStore
import mx.miwidget.bait.data.TokenHeaderStore
import mx.miwidget.bait.data.UsageCache
import mx.miwidget.bait.widget.BaitWidget
import mx.miwidget.bait.widget.BaitWidgetReceiver
import mx.miwidget.bait.widget.WidgetStyle
import mx.miwidget.bait.work.RefreshWorker

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Íconos de la barra de estado legibles en modo claro y oscuro
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = appColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) { SetupScreen() }
            }
        }
    }
}

@Composable
private fun SetupScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val phoneStore = remember { PhoneStore(context) }
    val cache = remember { UsageCache(context) }

    var savedPhone by remember { mutableStateOf(phoneStore.get()) }
    // false también cuando quieres cambiarla: la guardada se conserva hasta validar la nueva
    var hasPassword by remember { mutableStateOf(phoneStore.getPassword() != null) }
    var usage by remember { mutableStateOf(cache.load()) }
    var input by remember { mutableStateOf("") }
    var passwordInput by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf(cache.lastError()?.let { "Última actualización fallida: $it" }) }
    var diagnostic by remember { mutableStateOf<String?>(null) }

    // Inicia sesión y consulta antes de guardar (como validateBaitPhone en iOS): nada se guarda si Bait lo rechaza
    fun fetch(phone: String, password: String?, persist: Boolean) {
        scope.launch {
            busy = true
            message = null
            try {
                val result = withContext(Dispatchers.IO) {
                    BaitClient(tokenHeader = TokenHeaderStore(context)).fetchUsage(phone, password = password)
                }
                if (persist) {
                    phoneStore.save(phone)
                    if (password != null) phoneStore.savePassword(password)
                    savedPhone = phone
                    hasPassword = password != null
                    input = ""
                    passwordInput = ""
                }
                cache.save(result)
                RefreshWorker.schedule(context)
                usage = cache.load()
                message = "Listo. El widget se actualiza cada 6 horas o al tocarlo."
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!persist) cache.markStale(e.message ?: "Error")
                usage = cache.load()
                message = e.message
            } finally {
                BaitWidget().updateAll(context)
                busy = false
            }
        }
    }

    @Composable
    fun PasswordField() {
        OutlinedTextField(
            value = passwordInput,
            onValueChange = { passwordInput = it.take(64) },
            label = { Text("Contraseña de Mi Bait") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth()
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Text("Mi Bait Widget", style = MaterialTheme.typography.headlineMedium)

        val phone = savedPhone
        if (phone == null) {
            Text(
                "Escribe tu número Bait y la contraseña con la que entras a la app Mi Bait. " +
                    "Se guardan cifrados solo en este teléfono y se usan para consultar tu consumo 4 veces al día.",
                style = MaterialTheme.typography.bodyMedium
            )
            OutlinedTextField(
                value = input,
                onValueChange = { value -> input = value.filter { it.isDigit() || it in "+ -" }.take(16) },
                label = { Text("Número Bait") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                modifier = Modifier.fillMaxWidth()
            )
            PasswordField()
            Button(
                enabled = !busy,
                onClick = {
                    val normalized = BaitClient.normalizePhone(input)
                    when {
                        normalized == null -> message = "Escribe un número Bait válido a 10 dígitos."
                        passwordInput.isEmpty() -> message = "Escribe tu contraseña de Mi Bait."
                        else -> fetch(normalized, passwordInput, persist = true)
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text(if (busy) "Validando…" else "Validar y guardar") }
        } else {
            Text("Línea •••• ${phone.takeLast(4)}", style = MaterialTheme.typography.titleMedium)
            usage?.let { UsageCard(it) }
            if (!hasPassword) {
                Text(
                    "Mi Bait ya no deja consultar el consumo sin iniciar sesión. Escribe la contraseña con la que " +
                        "entras a la app Mi Bait; se guarda cifrada solo en este teléfono.",
                    style = MaterialTheme.typography.bodyMedium
                )
                PasswordField()
                Button(
                    enabled = !busy,
                    onClick = {
                        if (passwordInput.isEmpty()) message = "Escribe tu contraseña de Mi Bait."
                        else fetch(phone, passwordInput, persist = true)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (busy) "Validando…" else "Validar y guardar contraseña") }
            } else {
                Button(
                    enabled = !busy,
                    onClick = { fetch(phone, phoneStore.getPassword(), persist = false) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (busy) "Actualizando…" else "Actualizar ahora") }
            }
            val widgetManager = remember { AppWidgetManager.getInstance(context) }
            if (widgetManager.isRequestPinAppWidgetSupported) {
                OutlinedButton(
                    onClick = {
                        widgetManager.requestPinAppWidget(ComponentName(context, BaitWidgetReceiver::class.java), null, null)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Agregar widget a la pantalla de inicio") }
            }
            if (hasPassword) {
                TextButton(enabled = !busy, onClick = { hasPassword = false }) { Text("Cambiar contraseña") }
            }
            TextButton(
                enabled = !busy,
                onClick = {
                    phoneStore.clear()
                    cache.clear()
                    RefreshWorker.cancel(context)
                    savedPhone = null
                    hasPassword = false
                    usage = null
                    message = "Número y contraseña borrados."
                    scope.launch { BaitWidget().updateAll(context) }
                }
            ) { Text("Cambiar o borrar número") }
        }

        message?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondary) }

        // Disponible también sin número guardado: si Bait rechaza la validación, nada se guarda.
        // Con contraseña (guardada o escrita) prueba el login; nunca la muestra en el reporte.
        TextButton(
            enabled = !busy,
            onClick = {
                val target = savedPhone ?: BaitClient.normalizePhone(input)
                val password = passwordInput.ifEmpty { null } ?: phoneStore.getPassword()
                if (target == null) {
                    message = "Escribe un número Bait válido a 10 dígitos para el diagnóstico."
                } else scope.launch {
                    busy = true
                    diagnostic = "Revisando conexión con mibait.com…"
                    diagnostic = try {
                        withContext(Dispatchers.IO) { BaitClient().diagnose(target, password) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        "Error inesperado: ${e.message}"
                    } finally {
                        busy = false
                    }
                }
            }
        ) { Text("Diagnóstico de conexión") }
        diagnostic?.let { report ->
            Card(modifier = Modifier.fillMaxWidth()) {
                SelectionContainer {
                    Text(
                        report,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
            // El reporte puede ser largo: compartirlo como texto evita varias capturas
            OutlinedButton(
                onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report)
                    context.startActivity(Intent.createChooser(send, "Compartir diagnóstico"))
                },
                modifier = Modifier.fillMaxWidth()
            ) { Text("Compartir reporte") }
        }

        var widgetStyle by remember { mutableStateOf(WidgetStyle.load(context)) }
        Text("Estilo del widget", style = MaterialTheme.typography.titleSmall)
        WidgetStyle.entries.forEach { option ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .selectable(selected = widgetStyle == option) {
                        widgetStyle = option
                        WidgetStyle.save(context, option)
                        scope.launch { BaitWidget().updateAll(context) }
                    }
            ) {
                RadioButton(selected = widgetStyle == option, onClick = null)
                Text(
                    when (option) {
                        WidgetStyle.MATERIAL_YOU -> "Material You: colores de tu fondo de pantalla"
                        WidgetStyle.CLASSIC -> "Clásico: negro, como en iOS"
                    },
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
        }

        Text(
            "También puedes agregarlo manualmente: mantén presionado un espacio vacío de tu pantalla de inicio › " +
                "Widgets › Mi Bait Widget.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
        Text("Versión $version", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun UsageCard(usage: BaitUsage) {
    val labels = WidgetLabels.from(usage)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(labels.main, style = MaterialTheme.typography.displaySmall)
            Text(labels.sub, style = MaterialTheme.typography.bodyMedium)
            Text("${labels.days}${if (labels.cutoff.isNotEmpty()) " • ${labels.cutoff}" else ""}")
            Text("Gastado ${labels.spent.removePrefix("● ")} • Diario ${labels.pace.removePrefix("● ")}")
            Text(labels.footer, style = MaterialTheme.typography.bodySmall)
            // Desglose por bolsa para comparar contra la app oficial de Bait
            Text("Desglose", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
            usage.buckets.forEach { bucket ->
                Text(
                    "${bucket.name}: ${mb(bucket.availableMB)} libres de ${mb(bucket.totalMB)} (usados ${mb(bucket.consumedMB)})",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

private fun mb(value: Double) = String.format(java.util.Locale.US, "%.0f MB", value)

/** Colores dinámicos de Material You en Android 12+; paleta base en versiones anteriores. */
@Composable
private fun appColorScheme(): ColorScheme {
    val dark = isSystemInDarkTheme()
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val context = LocalContext.current
        if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else {
        if (dark) darkColorScheme() else lightColorScheme()
    }
}
