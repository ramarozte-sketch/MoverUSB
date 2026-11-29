package pt.rui.moverusb

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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

    private var started = 0
    private val handler = Handler(Looper.getMainLooper())

    /** Desliga o ADB 30 s depois de sair da app (se a opção estiver ativa e nada estiver a correr). */
    private val autoOff = object : Runnable {
        override fun run() {
            if (started > 0 || !Adb.isConnected) return
            if (!getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("autoOff", true)) return
            if (Adb.activeOps > 0) { handler.postDelayed(this, 30_000); return }
            Thread { Adb.close() }.start()
        }
    }

    override fun onCreate() {
        super.onCreate()
        try { PRNGFixes.apply() } catch (_: Throwable) { }
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(a: Activity) { started++; handler.removeCallbacks(autoOff) }
            override fun onActivityStopped(a: Activity) {
                started--
                if (started <= 0) { started = 0; handler.postDelayed(autoOff, 30_000) }
            }
            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        })
    }
}
