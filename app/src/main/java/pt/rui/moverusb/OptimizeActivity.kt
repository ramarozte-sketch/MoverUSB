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
        if (!Adb.isConnected && !Adb.userDisconnected &&
            getSharedPreferences("cfg", MODE_PRIVATE).getBoolean("adbAuthorized", false)
        ) {
            connectQuiet(interactive = false)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    // ---------- Leitura ----------

    private fun refresh() {
        tvAdb.text = if (Adb.isConnected) "● ADB ligado — todas as otimizações disponíveis"
        else "● ADB desligado — toque numa otimização para ligar"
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

    /** Apps que podem ser fechadas: as instaladas pelo utilizador + as pré-instaladas que têm ícone (Chrome, YouTube…). */
    private fun candidateApps(): Map<String, String> {
        val pm = packageManager
        val launchable = HashSet<String>()
        listOf(Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_LEANBACK_LAUNCHER).forEach { cat ->
            pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(cat), 0)
                .forEach { launchable.add(it.activityInfo.packageName) }
        }
        @Suppress("DEPRECATION")
        return pm.getInstalledApplications(0)
            .filter { it.flags and ApplicationInfo.FLAG_PERSISTENT == 0 }
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 || it.packageName in launchable }
            .filter { it.packageName != packageName }
            .associate { it.packageName to it.loadLabel(pm).toString() }
    }

    private fun runningApps(): List<Running> {
        if (!Adb.isConnected) return emptyList()
        val apps = candidateApps()
        val sums = HashMap<String, Long>()
        for (cmd in listOf("ps -A -o RSS,NAME", "ps -A")) {
            val out = try { Adb.shell(cmd) } catch (_: Exception) { continue }
            val lines = out.lines().filter { it.isNotBlank() }
            if (lines.size < 2) continue
            val header = lines[0].trim().split(Regex("\\s+"))
            val rssIdx = header.indexOfFirst { it.equals("RSS", true) || it.equals("RES", true) }
            if (rssIdx < 0) continue
            for (line in lines.drop(1)) {
                val p = line.trim().split(Regex("\\s+"))
                if (p.size <= rssIdx) continue
                val kb = parseKb(p[rssIdx]) ?: continue
                val pkg = p.last().substringBefore(':')
                if (pkg in apps) sums[pkg] = (sums[pkg] ?: 0L) + kb
            }
            if (sums.isNotEmpty()) break
        }
        return sums.map { Running(it.key, apps[it.key] ?: it.key, it.value) }
            .sortedByDescending { it.kb }
    }

    /** RSS em KB; aceita "123456", "120M", "1.2G". */
    private fun parseKb(v: String): Long? {
        v.toLongOrNull()?.let { return it }
        val n = v.dropLast(1).toDoubleOrNull() ?: return null
        return when (v.last().uppercaseChar()) {
            'K' -> n.toLong()
            'M' -> (n * 1024).toLong()
            'G' -> (n * 1024 * 1024).toLong()
            else -> null
        }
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
        if (!Adb.isConnected) {
            needAdb("Desde o Android 14, uma app normal já não consegue fechar outras apps. Para libertar RAM é preciso o ADB.")
            return
        }
        val before = memInfo().availMem
        status("A libertar RAM…")
        val prot = protectedPkgs()
        val (count, kb) = withContext(Dispatchers.IO) {
            val targets = runningApps().filter { it.pkg !in prot }
            try { Adb.shell("am kill-all") } catch (_: Exception) { }
            // "am kill" termina os processos em segundo plano sem bloquear notificações e alarmes da app
            targets.forEach { try { Adb.shell("am kill ${it.pkg}") } catch (_: Exception) { } }
            targets.size to targets.sumOf { it.kb }
        }
        delay(2000)
        val gained = memInfo().availMem - before
        val after = withContext(Dispatchers.IO) { runningApps() }.filter { it.pkg !in prot }
        status(
            "RAM: fechados processos de $count app(s) (≈${formatSize(kb * 1024)}).\n" +
                "Memória livre agora: ${formatSize(memInfo().availMem)}" +
                (if (gained > 0) " (+${formatSize(gained)})" else "") +
                (if (after.isNotEmpty()) "\n${after.size} app(s) reabriram sozinhas (serviços em primeiro plano, ex.: música)." else "")
        )
    }

    private fun needAdb(msg: String) {
        AlertDialog.Builder(this)
            .setTitle("É preciso o ADB")
            .setMessage(msg)
            .setPositiveButton("Ligar ADB") { _, _ -> connectQuiet(interactive = true) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun connectQuiet(interactive: Boolean) {
        if (Adb.isConnected || busy) return
        busy = true
        status("A ligar ao ADB…")
        scope.launch {
            if (interactive) Adb.userDisconnected = false
            val err = withContext(Dispatchers.IO) {
                try { Adb.connect(applicationContext); null } catch (e: Exception) { e }
            }
            busy = false
            if (err == null) {
                status("ADB ligado ✓")
                refresh()
            } else if (interactive) {
                // O emparelhamento é feito no ecrã principal
                startActivity(
                    Intent(this@OptimizeActivity, MainActivity::class.java)
                        .putExtra(MainActivity.EXTRA_CONNECT, true)
                )
                finish()
            } else {
                status("ADB desligado. Toque em \"Libertar RAM\" para ligar.")
            }
        }
    }

    private suspend fun clearCache() {
        if (!Adb.isConnected) {
            needAdb("Limpar a cache de todas as apps precisa do ADB.")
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
            needAdb("Alterar as animações precisa do ADB.")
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
        if (!Adb.isConnected) {
            needAdb("A otimização precisa do ADB (no telemóvel: Depuração sem fios; na TV: Depuração USB).")
            return
        }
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
                    "quando a escolher. Até a voltar a abrir, não recebe notificações. Se estiver a tocar música ou vídeo, isso para."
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
