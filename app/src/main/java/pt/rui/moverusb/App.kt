package pt.rui.moverusb

import android.app.Application
import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.PRNGFixes
import org.lsposed.hiddenapibypass.HiddenApiBypass

class App : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // Necessário para usar o Conscrypt do sistema no TLS da Depuração sem fios
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try { HiddenApiBypass.addHiddenApiExemptions("L") } catch (_: Throwable) { }
        }
    }

    override fun onCreate() {
        super.onCreate()
        try { PRNGFixes.apply() } catch (_: Throwable) { }
    }
}
