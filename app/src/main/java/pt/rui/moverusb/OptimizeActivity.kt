package pt.rui.moverusb

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.usage.StorageStatsManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.os.Environment
import android.os.Process
import android.os.StatFs
import android.provider.Settings
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Otimização de RAM e espaço:
 *  - Libertar RAM: termina processos em segundo plano (am kill-all + force-stop das apps não protegidas)
 *  - Limpar cache de todas as apps (pm trim-caches)
 *  - Animações mais rápidas (escala 0,5x)
 */
class OptimizeActivity : Activity() {

    private data class Running(val pkg: String, val label: String, val kb: Long)

    private val scope = MainScope()
    private var busy = false

    private lateinit var tvAdb: TextView
    private lateinit var tvRam: TextView
    private lateinit var pbRam: ProgressBar
    private lateinit var tvStorage: TextView
    private lateinit var tvCache: TextView
    private lateinit var tvAnim: TextView
    private lateinit var btnAnim: Button
    private lateinit var runningList: LinearLayout
    private lateinit var tvRunningTitle: TextView
    private lateinit var tvStatus: TextView

    private var running: List<Running> = emptyList()
    private var animFast = false

    private val am by lazy { getSystemService(ActivityManager::class.java) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_optimize)
        tvAdb = findViewById(R.id.tvOptAdb)
        tvRam = findViewById(R.id.tvRam)
        pbRam = findViewById(R.id.pbRam)
        tvStorage = findViewById(R.id.tvStorage)
        tvCache = findViewById(R.id.tvCache)
        tvAnim = findViewById(R.id.tvAnim)
        btnAnim = findViewById(R.id.btnAnim)
        runningList = findViewById(R.id.runningList)
        tvRunningTitle = findViewById(R.id.tvRunningTitle)
        tvStatus = findViewById(R.id.tvOptStatus)

        findViewById<Button>(R.id.btnAll).setOnClickListener { optimizeAll() }
        findViewById<Button>(R.id.btnFreeRam).setOnClickListener { job { freeRam() } }
        findViewById<Button>(R.id.btnClearCache).setOnClickListener { job { clearCache() } }
        btnAnim.setOnClickListener { job { toggleAnim() } }

        findViewById<Button>(R.id.btnAll).requestFocus()
        status("Escolha uma otimização.")
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    // ---------- Leitura ----------

    private fun refresh() {
        tvAdb.text = if (Adb.isConnected) "● ADB ligado — todas as otimizações disponíveis"
        else "● ADB desligado — só é possível uma limpeza básica de RAM. Ligue o ADB no ecrã principal."
        tvAdb.setTextColor(getColor(if (Adb.isConnected) R.color.ok else R.color.warn))
        updateRam()
        updateStorage()
        scope.launch {
            val cache = withContext(Dispatchers.IO) { totalCache() }
            tvCache.text = if (cache != null) "Cache das apps: ${formatSize(cache)} (pode ser apagada sem perder dados)"
            else "Cache das apps: ligue o ADB para calcular"
            running = withContext(Dispatchers.IO) { runningApps() }
            renderRunning()
            if (Adb.isConnected) {
                val scale = withContext(Dispatchers.IO) {
                    try { Adb.shell("settings get global animator_duration_scale") } catch (_: Exception) { "" }
                }
                animFast = scale.trim().toFloatOrNull()?.let { it < 1f } == true
            } else {
                animFast = Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) < 1f
            }
            tvAnim.text = if (animFast) "Animações: rápidas (0,5x)" else "Animações: normais (1x)"
            btnAnim.text = if (animFast) "Repor animações normais" else "Tornar animações mais rápidas"
        }
    }

    private fun memInfo() = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }

    private fun updateRam() {
        val mi = memInfo()
        val used = mi.totalMem - mi.availMem
        pbRam.max = 1000
        pbRam.progress = (used * 1000 / mi.totalMem).toInt()
        tvRam.text = "RAM: ${formatSize(mi.availMem)} livres de ${formatSize(mi.totalMem)}" +
            if (mi.lowMemory) "  ⚠ memória baixa" else ""
    }

    private fun updateStorage() {
        val st = StatFs(Environment.getDataDirectory().path)
        tvStorage.text = "Memória interna: ${formatSize(st.availableBytes)} livres de ${formatSize(st.totalBytes)}"
    }

    private fun totalCache(): Long? {
        if (!AppLoader.hasUsageAccess(this)) return null
        val ssm = getSystemService(StorageStatsManager::class.java)
        var total = 0L
        @Suppress("DEPRECATION")
        for (ai in packageManager.getInstalledApplications(0)) {
            try {
                total += ssm.queryStatsForPackage(ai.storageUuid, ai.packageName, Process.myUserHandle()).cacheBytes
            } catch (_: Exception) { }
        }
        return total
    }

    /** Apps que não devem ser terminadas: launcher, teclado, acessibilidade e esta app. */
    private fun protectedPkgs(): Set<String> {
        val set = mutableSetOf(packageName)
        packageManager.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0
        ).forEach { set.add(it.activityInfo.packageName) }
        try {
            getSystemService(InputMethodManager::class.java).enabledInputMethodList.forEach { set.add(it.packageName) }
        } catch (_: Exception) { }
        Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?.split(':')?.mapNotNull { it.substringBefore('/').takeIf { p -> p.isNotBlank() } }
            ?.let { set.addAll(it) }
        return set
    }

    private fun userApps(): Map<String, String> {
        @Suppress("DEPRECATION")
        return packageManager.getInstalledApplications(0)
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .associate { it.packageName to it.loadLabel(packageManager).toString() }
    }

    private fun runningApps(): List<Running> {
        if (!Adb.isConnected) return emptyList()
        val out = try { Adb.shell("ps -A -o RSS,NAME") } catch (_: Exception) { return emptyList() }
        val apps = userApps()
        val sums = HashMap<String, Long>()
        out.lines().drop(1).forEach { line ->
            val p = line.trim().split(Regex("\\s+"), limit = 2)
            if (p.size < 2) return@forEach
            val kb = p[0].toLongOrNull() ?: return@forEach
            val pkg = p[1].substringBefore(':')
            if (pkg in apps && pkg != packageName) sums[pkg] = (sums[pkg] ?: 0L) + kb
        }
        return sums.map { Running(it.key, apps[it.key] ?: it.key, it.value) }
            .sortedByDescending { it.kb }
    }

    private fun renderRunning() {
        runningList.removeAllViews()
        if (!Adb.isConnected) {
            tvRunningTitle.text = "Apps a usar RAM (ligue o ADB para ver)"
            return
        }
        val prot = protectedPkgs()
        tvRunningTitle.text = "Apps a usar RAM (${running.size}) · ${formatSize(running.sumOf { it.kb } * 1024)}"
        val pad = (14 * resources.displayMetrics.density).toInt()
        running.take(25).forEach { r ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.row_bg)
                isFocusable = true
                isClickable = true
                setPadding(pad, pad, pad, pad)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = pad / 2 }
            }
            val name = TextView(this).apply {
                text = r.label + if (r.pkg in prot) "  (protegida)" else ""
                setTextColor(getColor(R.color.text)); textSize = 16f
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val size = TextView(this).apply {
                text = formatSize(r.kb * 1024)
                setTextColor(getColor(R.color.muted)); textSize = 15f
            }
            row.addView(name); row.addView(size)
            row.setOnClickListener { confirmStop(r) }
            runningList.addView(row)
        }
    }

    // ---------- Ações ----------

    private fun job(block: suspend () -> Unit) {
        if (busy) return
        scope.launch {
            busy = true
            try { block() } finally { busy = false; refresh() }
        }
    }

    private suspend fun freeRam() {
        val before = memInfo().availMem
        status("A libertar RAM…")
        val prot = protectedPkgs()
        withContext(Dispatchers.IO) {
            if (Adb.isConnected) {
                try { Adb.shell("am kill-all") } catch (_: Exception) { }
                runningApps().filter { it.pkg !in prot }.forEach {
                    try { Adb.shell("am force-stop ${it.pkg}") } catch (_: Exception) { }
                }
            } else {
                // Sem ADB: só processos em segundo plano das apps instaladas
                userApps().keys.filter { it !in prot }.forEach {
                    try { am.killBackgroundProcesses(it) } catch (_: Exception) { }
                }
            }
        }
        delay(1500)
        val gained = memInfo().availMem - before
        status(
            if (gained > 0) "RAM libertada: ${formatSize(gained)}."
            else "Concluído. O Android já estava a gerir bem a memória (nada significativo para libertar)."
        )
    }

    private suspend fun clearCache() {
        if (!Adb.isConnected) {
            status("Limpar a cache de todas as apps precisa do ADB ligado.")
            return
        }
        val before = StatFs(Environment.getDataDirectory().path).availableBytes
        status("A limpar a cache de todas as apps…")
        withContext(Dispatchers.IO) {
            try { Adb.shell("pm trim-caches 999G") } catch (_: Exception) { }
        }
        val gained = StatFs(Environment.getDataDirectory().path).availableBytes - before
        status("Cache limpa: ${formatSize(gained.coerceAtLeast(0))} libertados na memória interna.")
    }

    private suspend fun toggleAnim() {
        if (!Adb.isConnected) {
            status("Alterar as animações precisa do ADB ligado.")
            return
        }
        val v = if (animFast) "1.0" else "0.5"
        withContext(Dispatchers.IO) {
            listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale").forEach {
                try { Adb.shell("settings put global $it $v") } catch (_: Exception) { }
            }
        }
        status(if (v == "0.5") "Animações mais rápidas ativadas: os menus abrem mais depressa." else "Animações repostas.")
    }

    private fun optimizeAll() {
        job {
            freeRam()
            val ramMsg = tvStatus.text.toString()
            if (Adb.isConnected) {
                clearCache()
                val cacheMsg = tvStatus.text.toString()
                if (!animFast) toggleAnim()
                status("Otimização completa ✓\n$ramMsg\n$cacheMsg")
            }
        }
    }

    private fun confirmStop(r: Running) {
        AlertDialog.Builder(this)
            .setTitle("Fechar ${r.label}?")
            .setMessage(
                "Usa ${formatSize(r.kb * 1024)} de RAM. A app é fechada por completo e volta a abrir normalmente " +
                    "quando a escolher. Se estiver a tocar música ou vídeo, isso para."
            )
            .setPositiveButton("Fechar app") { _, _ ->
                job {
                    withContext(Dispatchers.IO) {
                        try { Adb.shell("am force-stop ${r.pkg}") } catch (_: Exception) { }
                    }
                    delay(800)
                    status("${r.label} fechada.")
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun status(msg: String) {
        tvStatus.text = msg
    }
}
