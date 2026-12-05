package mx.miwidget.bait.data

import android.content.Context
import mx.miwidget.bait.core.TokenHeaderMemory

/** Guarda el encabezado en que Bait acepta el token de consulta, para probarlo primero la próxima vez. */
class TokenHeaderStore(context: Context) : TokenHeaderMemory {
    private val prefs = context.applicationContext.getSharedPreferences("bait_api", Context.MODE_PRIVATE)

    override var header: String?
        get() = prefs.getString(KEY, null)
        set(value) = prefs.edit().putString(KEY, value).apply()

    private companion object {
        const val KEY = "token_header"
    }
}
