package pt.rui.moverusb

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : Activity() {

    companion object {
        const val EXTRA_CONNECT = "connect"
    }

    private enum class Filter(val title: String) {
        INTERNAL("Apps na memória interna"),
        USB("Apps na pen USB"),
        ALL("Todas as apps"),
    }

    private data class UsbVolume(val id: String, val state: String, val uuid: String?)

    private val scope = MainScope()
    private lateinit var adapter: AppAdapter

    private lateinit var tvAdb: TextView
    private lateinit var tvUsb: TextView
    private lateinit var tvInternal: TextView
    private lateinit var tvListTitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var btnConnect: Button
    private lateinit var btnFilter: Button
    private lateinit var btnSelectAll: Button
    private lateinit var btnToUsb: Button
    private lateinit var btnToInternal: Button
    private lateinit var list: RecyclerView
    private lateinit var pbMove: android.widget.ProgressBar
    private lateinit var btnStop: Button
    @Volatile private var cancelMove = false

    private var allApps: List<AppItem> = emptyList()
    private val selected = linkedSetOf<String>()
    private var filter = Filter.INTERNAL
    private var usb: UsbVolume? = null
    private var busy = false

    private val prefs by lazy { getSharedPreferences("cfg", MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvAdb = findViewById(R.id.tvAdb)
        tvUsb = findViewById(R.id.tvUsb)
        tvInternal = findViewById(R.id.tvInternal)
        tvListTitle = findViewById(R.id.tvListTitle)
        tvStatus = findViewById(R.id.tvStatus)
        btnConnect = findViewById(R.id.btnConnect)
        btnFilter = findViewById(R.id.btnFilter)
        btnSelectAll = findViewById(R.id.btnSelectAll)
        btnToUsb = findViewById(R.id.btnToUsb)
        btnToInternal = findViewById(R.id.btnToInternal)
        list = findViewById(R.id.list)
        pbMove = findViewById(R.id.pbMove)
        btnStop = findViewById(R.id.btnStop)
        btnStop.setOnClickListener {
            if (!cancelMove) {
                cancelMove = true
                btnStop.text = "A parar depois da app atual…"
                btnStop.isEnabled = false
            }
        }

        adapter = AppAdapter(onClick = ::toggle, onLongClick = ::showAppOptions)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        list.itemAnimator = null

        btnConnect.setOnClickListener { if (Adb.isConnected) showAdbMenu() else connectAdb(interactive = true) }
        btnFilter.setOnClickListener {
            filter = Filter.entries[(filter.ordinal + 1) % Filter.entries.size]
            selected.clear()
            render()
        }
        btnSelectAll.setOnClickListener {
            val visible = visibleApps().map { it.pkg }
            if (visible.isNotEmpty() && selected.containsAll(visible)) selected.removeAll(visible.toSet())
            else selected.addAll(visible.filter { p -> allApps.first { it.pkg == p }.warning == null })
            updateSelectionUi()
        }
        btnToUsb.setOnClickListener { moveSelected(toUsb = true) }
        btnToInternal.setOnClickListener { moveSelected(toUsb = false) }
        findViewById<Button>(R.id.btnPrepare).setOnClickListener { prepareUsb() }
        findViewById<Button>(R.id.btnHelp).setOnClickListener { showHelp() }
        findViewById<Button>(R.id.btnOptimize).setOnClickListener {
            startActivity(Intent(this, OptimizeActivity::class.java))
        }

        updateStatusCard()
        status("A carregar a lista de apps…")
        reloadApps()

        if (intent.getBooleanExtra(EXTRA_CONNECT, false)) {
            intent.removeExtra(EXTRA_CONNECT)
            connectAdb(interactive = true)
        } else if (!prefs.getBoolean("adbAuthorized", false)) showHelp()

        btnConnect.requestFocus()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_CONNECT, false)) {
            intent.removeExtra(EXTRA_CONNECT)
            connectAdb(interactive = true)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!busy && allApps.isNotEmpty()) reloadApps()
        if (Adb.isConnected) {
            updateStatusCard()
        } else if (prefs.getBoolean("adbAuthorized", false) && !busy && !Adb.userDisconnected) {
            connectAdb(interactive = false)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    // ---------- Lista ----------

    private fun visibleApps(): List<AppItem> = when (filter) {
        Filter.INTERNAL -> allApps.filter { !it.onUsb }
        Filter.USB -> allApps.filter { it.onUsb }
        Filter.ALL -> allApps
    }

    private fun render() {
        val v = visibleApps()
        selected.retainAll(v.map { it.pkg }.toSet())
        val total = v.sumOf { it.sizeBytes }
        tvListTitle.text = "${filter.title} (${v.size}) · ${formatSize(total)}"
        btnFilter.text = "Mostrar: ${filter.title.removePrefix("Apps ").replaceFirstChar { it.uppercase() }}"
        adapter.submit(v, selected.toSet())
        updateSelectionUi()
    }

    private fun updateSelectionUi() {
        val sel = allApps.filter { it.pkg in selected }
        val toUsb = sel.filter { !it.onUsb }
        val toInt = sel.filter { it.onUsb }
        btnToUsb.text = "Mover para a pen (${toUsb.size}) · ${formatSize(toUsb.sumOf { it.sizeBytes })}"
        btnToInternal.text = "Trazer para a interna (${toInt.size})"
        btnToUsb.isEnabled = toUsb.isNotEmpty() && !busy
        btnToInternal.isEnabled = toInt.isNotEmpty() && !busy
        btnToInternal.visibility = if (filter == Filter.INTERNAL) View.GONE else View.VISIBLE
        adapter.updateSelection(selected.toSet())
    }

    private fun toggle(app: AppItem) {
        if (busy) return
        if (app.pkg in selected) selected.remove(app.pkg) else selected.add(app.pkg)
        updateSelectionUi()
        if (app.warning != null && app.pkg in selected) status("⚠ ${app.label}: ${app.warning}.")
    }

    private fun reloadApps(after: (() -> Unit)? = null) {
        scope.launch {
            allApps = withContext(Dispatchers.IO) { AppLoader.load(applicationContext) }
            render()
            if (!busy) status(
                if (Adb.isConnected) "Pronto. Selecione as apps e escolha \"Mover para a pen\"."
                else "Ligue o ADB para poder mover apps automaticamente."
            )
            after?.invoke()
        }
    }

    // ---------- ADB ----------

    private fun connectAdb(interactive: Boolean) {
        if (busy) return
        if (interactive) Adb.userDisconnected = false
        busy = true
        btnConnect.isEnabled = false
        status(
            if (interactive) "A ligar… Se aparecer \"Permitir depuração USB?\", marque \"Permitir sempre a partir deste computador\" e escolha OK."
            else "A ligar ao ADB…"
        )
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val host = Adb.connect(applicationContext)
                    // Dá à própria app acesso às estatísticas de tamanho das apps
                    Adb.shell("appops set $packageName GET_USAGE_STATS allow")
                    // Permite mover qualquer app (mesmo as que não declaram suporte a armazenamento externo)
                    Adb.shell("settings put global force_allow_on_external 1")
                    Result.success(host)
                } catch (e: Exception) {
                    Result.failure(e)
                }
            }
            busy = false
            btnConnect.isEnabled = true
            result.onSuccess {
                prefs.edit().putBoolean("adbAuthorized", true).apply()
                (getSystemService(android.app.NotificationManager::class.java)).cancel(42)
                detectUsb()
            }.onFailure { e ->
                updateStatusCard()
                status("Não foi possível ligar ao ADB: ${e.message}")
                if (interactive) {
                    if (e is NeedPairingException) showPairingHelp(e.message) else showAdbHelp(e.message)
                }
            }
        }
    }

    private fun detectUsb() {
        scope.launch {
            usb = withContext(Dispatchers.IO) {
                try {
                    Adb.shell("sm list-volumes private").lines()
                        .map { it.trim().split(Regex("\\s+")) }
                        .filter { it.size >= 3 && it[0].startsWith("private:") }
                        .map { UsbVolume(it[0], it[1], it[2].takeIf { u -> u != "null" }) }
                        .sortedByDescending { it.state == "mounted" }
                        .firstOrNull()
                } catch (_: Exception) { null }
            }
            updateStatusCard()
            reloadApps()
        }
    }

    private fun updateStatusCard() {
        btnConnect.text = if (Adb.isConnected) "ADB ligado ✓ (${Adb.mode}) · opções" else "Ligar ao ADB"
        tvAdb.text = if (Adb.isConnected) "● ADB: ligado (${Adb.host})" else "● ADB: desligado"
        tvAdb.setTextColor(getColor(if (Adb.isConnected) R.color.ok else R.color.bad))

        val st = StatFs(Environment.getDataDirectory().path)
        tvInternal.text = "Memória interna: ${formatSize(st.availableBytes)} livres de ${formatSize(st.totalBytes)}"

        val u = usb
        when {
            !Adb.isConnected -> {
                tvUsb.text = "● Pen USB: ligue o ADB para detetar"
                tvUsb.setTextColor(getColor(R.color.muted))
            }
            u == null -> {
                tvUsb.text = "● Pen USB: não preparada como armazenamento interno"
                tvUsb.setTextColor(getColor(R.color.warn))
            }
            u.state != "mounted" || u.uuid == null -> {
                tvUsb.text = "● Pen USB: ${u.state} (está ligada?)"
                tvUsb.setTextColor(getColor(R.color.bad))
            }
            else -> {
                tvUsb.text = "● Pen USB: pronta"
                tvUsb.setTextColor(getColor(R.color.ok))
                scope.launch {
                    val df = withContext(Dispatchers.IO) {
                        try { parseDf(Adb.shell("df -k /mnt/expand/${u.uuid}")) } catch (_: Exception) { null }
                    }
                    if (df != null) tvUsb.text = "● Pen USB: ${formatSize(df.second)} livres de ${formatSize(df.first)}"
                }
            }
        }
    }

    /** Devolve (total, livre) em bytes. */
    private fun parseDf(out: String): Pair<Long, Long>? {
        val line = out.lines().drop(1).firstOrNull { it.isNotBlank() } ?: return null
        val p = line.trim().split(Regex("\\s+"))
        if (p.size < 4) return null
        val total = p[1].toLongOrNull() ?: return null
        val avail = p[3].toLongOrNull() ?: return null
        return total * 1024 to avail * 1024
    }

    // ---------- Mover ----------

    private fun moveSelected(toUsb: Boolean) {
        if (busy) return
        val targets = allApps.filter { it.pkg in selected && it.onUsb != toUsb }
        if (targets.isEmpty()) return

        if (!Adb.isConnected) {
            AlertDialog.Builder(this)
                .setTitle("ADB desligado")
                .setMessage(
                    "Sem ADB, o Android só deixa mover cada app manualmente nas Definições " +
                        "(Armazenamento usado › Alterar).\n\nQuer ligar o ADB agora, ou abrir as definições da app \"${targets.first().label}\"?"
                )
                .setPositiveButton("Ligar ADB") { _, _ -> connectAdb(true) }
                .setNeutralButton("Abrir definições") { _, _ -> openAppSettings(targets.first().pkg) }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }
        val dest = if (toUsb) usb?.uuid else "internal"
        if (dest == null) {
            AlertDialog.Builder(this)
                .setTitle("Pen USB não preparada")
                .setMessage("Primeiro é preciso formatar a pen como armazenamento interno da TV. Use \"Preparar pen USB\".")
                .setPositiveButton("Preparar agora") { _, _ -> prepareUsb() }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }

        busy = true
        updateSelectionUi()
        scope.launch {
            val ok = mutableListOf<String>()
            val fail = mutableListOf<String>()
            val grandTotal = targets.sumOf { it.sizeBytes }.coerceAtLeast(1)
            var grandDone = 0L
            val skipped = mutableListOf<String>()
            cancelMove = false
            pbMove.progress = 0
            pbMove.visibility = View.VISIBLE
            btnStop.text = "■ Parar depois desta app"
            btnStop.isEnabled = true
            btnStop.visibility = View.VISIBLE
            btnStop.requestFocus()
            targets.forEachIndexed { i, app ->
                if (cancelMove) { skipped.add(app.label); return@forEachIndexed }
                val out = moveWithProgress(app, dest, toUsb, i, targets.size, grandDone, grandTotal)
                grandDone += app.sizeBytes
                if (out.contains("Success")) ok.add(app.label)
                else fail.add("${app.label}: ${explain(out)}")
            }
            pbMove.progress = 1000
            pbMove.visibility = View.GONE
            btnStop.visibility = View.GONE
            btnConnect.requestFocus()
            busy = false
            selected.clear()
            updateStatusCard()
            reloadApps {
                status(
                    "Concluído: ${ok.size} movida(s), ${fail.size} com erro" +
                        if (skipped.isNotEmpty()) ", ${skipped.size} não movida(s) por ter parado." else "."
                )
                if (fail.isNotEmpty()) {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("Algumas apps não foram movidas")
                        .setMessage(fail.joinToString("\n\n"))
                        .setPositiveButton("OK", null)
                        .show()
                }
            }
        }
    }

    /** Verifica no PackageManager se a app já está no destino (pen ou memória interna). */
    private fun isOnDestination(pkg: String, toUsb: Boolean): Boolean = try {
        @Suppress("DEPRECATION")
        val ai = packageManager.getApplicationInfo(pkg, 0)
        (ai.storageUuid != android.os.storage.StorageManager.UUID_DEFAULT) == toUsb
    } catch (_: Exception) { false }

    /** Lança um comando em segundo plano na TV sem ficar à espera que termine. */
    private suspend fun launchBackground(cmd: String): Boolean {
        val r = kotlinx.coroutines.withTimeoutOrNull(6_000) {
            kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                try { Adb.shell(cmd); true } catch (_: Exception) { false }
            }
        }
        // null = passou o tempo limite: o comando já está a correr na TV
        return r ?: true
    }

    /** Espaço livre (bytes) no destino: pen (via df no ADB) ou memória interna. */
    private fun freeBytes(toUsb: Boolean): Long? {
        if (!toUsb) return StatFs(Environment.getDataDirectory().path).availableBytes
        val uuid = usb?.uuid ?: return null
        return try { parseDf(Adb.shell("df -k /mnt/expand/$uuid"))?.second } catch (_: Exception) { null }
    }

    /**
     * Move uma app em segundo plano na TV e mostra o progresso em MB, medindo quanto
     * espaço livre o destino vai perdendo (o Android não indica o progresso da cópia).
     */
    private suspend fun moveWithProgress(
        app: AppItem, dest: String, toUsb: Boolean, index: Int, count: Int, grandDone: Long, grandTotal: Long,
    ): String {
        val log = "/data/local/tmp/moverusb_move.log"
        val size = app.sizeBytes.coerceAtLeast(1)
        val before = kotlinx.coroutines.withTimeoutOrNull(8_000) {
            kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                try { Adb.shell("rm -f $log") } catch (_: Exception) { }
                freeBytes(toUsb)
            }
        }
        // Fecha a app por completo antes de a mover (serviços, VPN, processos em segundo plano)
        status("A fechar ${app.label} antes de a mover (${index + 1}/$count)…")
        kotlinx.coroutines.withTimeoutOrNull(15_000) {
            kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                try { Adb.shell("am force-stop ${app.pkg}") } catch (_: Exception) { }
            }
        }
        kotlinx.coroutines.delay(800)
        // Arranca em segundo plano (stdin desligado, para o ADB não ficar à espera do fim da mudança)
        val started = launchBackground(
            "nohup sh -c 'am force-stop ${app.pkg}; pm move-package ${app.pkg} $dest; echo EXIT:\$?' </dev/null > $log 2>&1 &"
        )
        if (!started) return "Erro: não foi possível iniciar a mudança"
        val t0 = System.currentTimeMillis()
        var out = ""
        var lastCopied = 0L
        while (true) {
            kotlinx.coroutines.delay(1000)
            val elapsed = (System.currentTimeMillis() - t0) / 1000
            // 1) Fonte fiável: o próprio Android diz onde a app está instalada
            if (isOnDestination(app.pkg, toUsb)) { out = "Success"; break }
            // 2) Registo do comando (com tempo limite, para o ecrã nunca congelar)
            val polled = kotlinx.coroutines.withTimeoutOrNull(5_000) {
                kotlinx.coroutines.runInterruptible(Dispatchers.IO) {
                    freeBytes(toUsb) to (try { Adb.shell("cat $log") } catch (_: Exception) { "" })
                }
            }
            if (polled != null) {
                val (now, logOut) = polled
                if (logOut.isNotBlank()) out = logOut
                if (before != null && now != null) lastCopied = (before - now).coerceIn(0, size)
            }
            if ("EXIT:" in out) {
                // Dá 2 s ao Android para atualizar o registo da app
                kotlinx.coroutines.delay(2000)
                if (isOnDestination(app.pkg, toUsb)) out = "Success\n$out"
                break
            }
            if (elapsed > 15 * 60) { out = "Erro: sem resposta da TV ao fim de 15 minutos"; break }

            val pctApp = (lastCopied * 100 / size).toInt()
            pbMove.progress = ((grandDone + lastCopied) * 1000 / grandTotal).toInt().coerceIn(0, 1000)
            val finishing = lastCopied >= size * 95 / 100
            val speed = if (elapsed > 0) lastCopied.toDouble() / elapsed else 0.0
            val eta = if (speed > 0 && !finishing) ((size - lastCopied) / speed).toLong() else -1
            val head = if (finishing)
                "A finalizar ${app.label} (${index + 1}/$count): cópia feita, o Android está a instalar a app na pen"
            else
                "A mover ${app.label} (${index + 1}/$count): ${formatSize(lastCopied)} de ${formatSize(size)} ($pctApp%)" +
                    (if (speed > 0) " · ${String.format("%.1f", speed / 1048576)} MB/s" else "") +
                    (if (eta >= 0) " · faltam ~${eta / 60} min ${eta % 60} s" else "")
            status(
                head + " · ${elapsed / 60}:${String.format("%02d", elapsed % 60)}" +
                    (if (count > 1) "\nTotal: ${formatSize(grandDone + lastCopied)} de ${formatSize(grandTotal)}" else "") +
                    (if (cancelMove) "\nVai parar quando esta app terminar (não é seguro interromper a meio)."
                    else "\nNão desligue a pen.")
            )
        }
        return out
    }

    private fun explain(out: String): String = when {
        "INSUFFICIENT_STORAGE" in out -> "espaço insuficiente no destino"
        "MOVE_FAILED_SYSTEM_PACKAGE" in out || "SYSTEM_PACKAGE" in out -> "é uma app de sistema"
        "FORWARD_LOCKED" in out -> "app protegida, não pode ser movida"
        "INVALID_LOCATION" in out -> "a app não permite esta localização"
        "DEVICE_ADMIN" in out -> "é administradora do dispositivo"
        "OPERATION_PENDING" in out -> "já existe uma mudança em curso"
        "3rd party" in out || "INTERNAL_ONLY" in out -> "a app exige memória interna"
        else -> out.lines().lastOrNull { it.isNotBlank() }?.take(160) ?: "erro desconhecido"
    }

    private fun showAppOptions(app: AppItem) {
        if (busy) return
        val opts = mutableListOf<Pair<String, () -> Unit>>()
        if (!app.onUsb) opts += "Mover só esta app para a pen" to {
            selected.clear(); selected.add(app.pkg); moveSelected(true)
        }
        if (app.onUsb) opts += "Trazer esta app para a memória interna" to {
            selected.clear(); selected.add(app.pkg); moveSelected(false)
        }
        opts += "Abrir definições da app" to { openAppSettings(app.pkg) }
        opts += "Desinstalar" to { uninstall(app) }
        AlertDialog.Builder(this)
            .setTitle("${app.label} · ${formatSize(app.sizeBytes)}")
            .setItems(opts.map { it.first }.toTypedArray()) { _, i -> opts[i].second() }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun openAppSettings(pkg: String) {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")))
        } catch (_: Exception) {
            status("Não foi possível abrir as definições desta app.")
        }
    }

    // ---------- Menu do ADB ----------

    private fun showAdbMenu() {
        if (busy) return
        val autoOff = prefs.getBoolean("autoOff", true)
        val opts = listOf(
            "Desligar ADB agora",
            "Desativar a depuração no aparelho (mais seguro)",
            "Desligar ao sair da app: " + if (autoOff) "SIM (tocar para desativar)" else "NÃO (tocar para ativar)",
            "Religar",
        )
        AlertDialog.Builder(this)
            .setTitle("ADB ligado (${Adb.mode ?: ""})")
            .setItems(opts.toTypedArray()) { _, i ->
                when (i) {
                    0 -> disconnectAdb()
                    1 -> confirmDisableDebugging()
                    2 -> {
                        prefs.edit().putBoolean("autoOff", !autoOff).apply()
                        status(if (!autoOff) "O ADB vai desligar-se 30 s depois de sair da app." else "O ADB fica ligado enquanto a app estiver aberta em segundo plano.")
                    }
                    3 -> { scope.launch { withContext(Dispatchers.IO) { Adb.close() }; connectAdb(interactive = true) } }
                }
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun disconnectAdb() {
        scope.launch {
            withContext(Dispatchers.IO) { Adb.close() }
            Adb.userDisconnected = true
            usb = null
            btnConnect.text = "Ligar ao ADB"
            updateStatusCard()
            status("ADB desligado. A depuração continua ativa no aparelho; volte a ligar quando quiser.")
        }
    }

    private fun confirmDisableDebugging() {
        AlertDialog.Builder(this)
            .setTitle("Desativar a depuração?")
            .setMessage(
                "Desliga a \"Depuração USB\" e a \"Depuração sem fios\" nas Opções de programador. " +
                    "É o mais seguro: com a depuração ligada, outros aparelhos da rede podem tentar ligar-se.\n\n" +
                    "As apps já movidas continuam a funcionar. Para voltar a usar esta app, terá de reativar a depuração " +
                    "(no telemóvel, a Depuração sem fios pode pedir novo emparelhamento)."
            )
            .setPositiveButton("Desativar") { _, _ ->
                scope.launch {
                    withContext(Dispatchers.IO) { Adb.disableDebugging() }
                    Adb.userDisconnected = true
                    prefs.edit().putBoolean("adbAuthorized", false).apply()
                    usb = null
                    btnConnect.text = "Ligar ao ADB"
                    updateStatusCard()
                    status("Depuração desativada ✓")
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun uninstall(app: AppItem) {
        AlertDialog.Builder(this)
            .setTitle("Desinstalar ${app.label}?")
            .setMessage("Liberta ${formatSize(app.sizeBytes)}. A app e os seus dados são apagados.")
            .setPositiveButton("Desinstalar") { _, _ ->
                if (Adb.isConnected) {
                    scope.launch {
                        val out = withContext(Dispatchers.IO) {
                            try { Adb.shell("pm uninstall ${app.pkg}") } catch (e: Exception) { e.message ?: "erro" }
                        }
                        status(if ("Success" in out) "${app.label} desinstalada ✓" else "Não foi possível desinstalar: $out")
                        reloadApps()
                    }
                } else {
                    try {
                        @Suppress("DEPRECATION")
                        startActivity(Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.parse("package:${app.pkg}")))
                    } catch (_: Exception) { openAppSettings(app.pkg) }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ---------- Preparar pen ----------

    private fun prepareUsb() {
        if (busy) return
        if (!Adb.isConnected) {
            AlertDialog.Builder(this)
                .setTitle("Preparar pen USB")
                .setMessage(
                    "Pode fazê-lo nas Definições: Armazenamento › (a sua pen) › " +
                        "\"Apagar e formatar como armazenamento do dispositivo\".\n\n" +
                        "Ou ligue o ADB: a app faz o diagnóstico da pen e formata-a por si."
                )
                .setPositiveButton("Abrir Armazenamento") { _, _ -> openStorageSettings() }
                .setNeutralButton("Ligar ADB") { _, _ -> connectAdb(true) }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }
        busy = true
        status("A analisar a pen…")
        scope.launch {
            val d = withContext(Dispatchers.IO) { diagnose() }
            busy = false
            detectUsb()
            showDiagnosis(d)
        }
    }

    private data class Diagnosis(
        val disks: List<String>,
        val adoptable: List<String>,
        val volumes: List<String>,
        val raw: String,
    )

    private fun diagnose(): Diagnosis {
        fun sh(c: String) = try { Adb.shell(c) } catch (e: Exception) { "Erro: ${e.message}" }
        val disksOut = sh("sm list-disks")
        val adoptOut = sh("sm list-disks adoptable")
        val volsOut = sh("sm list-volumes all")
        val disks = disksOut.lines().map { it.trim() }.filter { it.startsWith("disk:") }
        val adopt = adoptOut.lines().map { it.trim() }.filter { it.startsWith("disk:") }
        val vols = volsOut.lines().map { it.trim() }.filter { it.isNotBlank() && !it.startsWith("emulated") }
        val raw = "sm list-disks:\n${disksOut.ifBlank { "(vazio)" }}\n\n" +
            "sm list-disks adoptable:\n${adoptOut.ifBlank { "(vazio)" }}\n\n" +
            "sm list-volumes all:\n${volsOut.ifBlank { "(vazio)" }}"
        return Diagnosis(disks, adopt, vols, raw)
    }

    private fun showDiagnosis(d: Diagnosis) {
        val u = usb
        val summary = when {
            u?.uuid != null && u.state == "mounted" ->
                "✅ A pen já está formatada como armazenamento do dispositivo e pronta. Pode mover apps."
            d.disks.isEmpty() ->
                "❌ O Android não vê nenhuma pen. Confirme que está bem ligada (tire e volte a pôr) e experimente outra porta USB."
            d.volumes.any { it.startsWith("private:") && !it.contains(" mounted ") } ->
                "⚠ Há uma pen formatada como armazenamento do dispositivo, mas não está montada " +
                    "(pode estar danificada ou a formatação ficou a meio). Formate de novo."
            d.adoptable.isEmpty() ->
                "⚠ O Android vê a pen (${d.disks.joinToString()}), mas não a marca como compatível. " +
                    "A app pode tentar formatá-la na mesma."
            else ->
                "ℹ A pen (${d.disks.first()}) está como armazenamento amovível. É preciso formatá-la como armazenamento do dispositivo."
        }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val tv = TextView(this).apply {
            text = summary + "\n\nDetalhes técnicos:\n" + d.raw
            setTextColor(getColor(R.color.text))
            textSize = 14f
            setPadding(pad, pad, pad, pad)
            setTextIsSelectable(false)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(tv); isFocusable = true }
        val b = AlertDialog.Builder(this)
            .setTitle("Diagnóstico da pen")
            .setView(scroll)
            .setNegativeButton("Fechar", null)
            .setNeutralButton("Abrir Armazenamento") { _, _ -> openStorageSettings() }
        val disk = (d.adoptable + d.disks).firstOrNull()
        if (disk != null && !(u?.uuid != null && u.state == "mounted")) {
            b.setPositiveButton("Formatar pela app") { _, _ -> confirmPartition(disk) }
        }
        b.show()
    }

    private fun confirmPartition(disk: String) {
        AlertDialog.Builder(this)
            .setTitle("Formatar a pen?")
            .setMessage(
                "ATENÇÃO: isto APAGA tudo o que está na pen ($disk).\n\n" +
                    "Depois de formatada, a pen fica encriptada e só funciona neste aparelho, e tem de ficar sempre ligada: " +
                    "as apps que estiverem nela não abrem sem a pen.\n\nPode demorar vários minutos."
            )
            .setPositiveButton("Apagar e formatar") { _, _ -> doPartition(disk) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun openStorageSettings() {
        try { startActivity(Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS)) }
        catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
    }

    private fun doPartition(disk: String) {
        busy = true
        status("A formatar a pen… pode demorar vários minutos. Não a desligue.")
        scope.launch {
            val log = "/data/local/tmp/moverusb_part.log"
            fun sh(c: String) = try { Adb.shell(c) } catch (e: Exception) { "Erro: ${e.message}" }
            // Corre em segundo plano na TV: a ligação ADB não fica presa durante minutos
            withContext(Dispatchers.IO) {
                sh("logcat -c")
                sh("rm -f $log")
            }
            launchBackground("nohup sh -c 'sm partition $disk private; echo EXIT:\$?' </dev/null > $log 2>&1 &")
            var ok = false
            var finished = false
            val start = System.currentTimeMillis()
            var afterExit = 0
            while (!finished && System.currentTimeMillis() - start < 20 * 60_000L) {
                kotlinx.coroutines.delay(4000)
                val secs = (System.currentTimeMillis() - start) / 1000
                status("A formatar a pen… ${secs / 60} min ${secs % 60} s. Não a desligue.")
                val (vol, exited) = withContext(Dispatchers.IO) {
                    sh("sm list-volumes private") to sh("cat $log").contains("EXIT:")
                }
                ok = vol.lines().any {
                    val p = it.trim().split(Regex("\\s+"))
                    p.size >= 3 && p[0].startsWith("private:") && p[1] == "mounted" && p[2] != "null"
                }
                if (ok) finished = true
                else if (exited) { afterExit++; if (afterExit >= 3) finished = true }
            }
            val (out, logcat) = withContext(Dispatchers.IO) {
                sh("cat $log") to sh("logcat -d -v brief -s vold:* StorageManagerService:* StorageManager:*")
                    .lines().filter { it.isNotBlank() }.takeLast(40).joinToString("\n")
            }
            busy = false
            detectUsb()
            if (ok) {
                status("Pen formatada ✓ Já pode mover apps para ela.")
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Pen pronta ✓")
                    .setMessage("A pen foi formatada como armazenamento do dispositivo. Selecione as apps e escolha \"Mover para a pen\".")
                    .setPositiveButton("OK", null)
                    .show()
            } else {
                status("A formatação falhou. Veja o motivo no ecrã.")
                val reason = explainPartition(out + "\n" + logcat)
                val pad = (16 * resources.displayMetrics.density).toInt()
                val tv = TextView(this@MainActivity).apply {
                    text = reason + "\n\nResposta do sistema:\n" + out.ifBlank { "(sem resposta)" } +
                        "\n\nRegisto (vold):\n" + logcat.ifBlank { "(vazio)" }
                    setTextColor(getColor(R.color.text)); textSize = 13f
                    setPadding(pad, pad, pad, pad)
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("A formatação falhou")
                    .setView(android.widget.ScrollView(this@MainActivity).apply { addView(tv); isFocusable = true })
                    .setPositiveButton("Tentar de novo") { _, _ -> doPartition(disk) }
                    .setNegativeButton("Fechar", null)
                    .show()
            }
        }
    }

    private fun explainPartition(text: String): String {
        val t = text.lowercase()
        return when {
            "benchmark" in t || "too slow" in t || "slow" in t ->
                "A pen é demasiado lenta para o Android a aceitar como armazenamento do dispositivo. Use uma pen USB 3.0 de marca ou um SSD."
            "i/o error" in t || "eio" in t || "input/output" in t || "read-only" in t ->
                "Erros de leitura/escrita: a pen parece danificada ou é de capacidade falsa. Experimente outra pen."
            "no space" in t || "too small" in t ->
                "A pen é pequena demais."
            "timeout" in t || "timed out" in t ->
                "A pen demorou demasiado a responder (pode ser falta de energia na porta USB ou pen lenta). Experimente outra porta ou outra pen."
            "ejected" in t || "removed" in t || "bad_removal" in t || "unmountable" in t ->
                "A pen desligou-se durante a formatação. Experimente outra porta USB (sem extensões/hubs) ou outra pen."
            else ->
                "Não consegui identificar o motivo exato. Envie uma foto deste ecrã."
        }
    }

    // ---------- Ajuda ----------

    private val isTv: Boolean by lazy {
        packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
    }

    private fun showHelp() {
        val steps = if (isTv)
            "1. Definições › Preferências do dispositivo › Acerca de › carregue 7 vezes em \"Compilação\" " +
                "para ativar as Opções de programador.\n\n" +
                "2. Opções de programador › ative \"Depuração USB\".\n\n" +
                "3. Aqui, carregue em \"Ligar ao ADB\" e aceite o pedido marcando \"Permitir sempre\".\n\n"
        else
            "1. Definições › Acerca do telefone › Informações do software › toque 7 vezes em \"Número de compilação\".\n\n" +
                "2. Opções de programador › ative \"Depuração sem fios\" (com Wi-Fi ligado).\n\n" +
                "3. Aqui, toque em \"Ligar ao ADB\" e siga os passos de emparelhamento (só é preciso uma vez).\n\n"
        AlertDialog.Builder(this)
            .setTitle("Como funciona")
            .setMessage(
                "O Android não deixa uma app normal mover outras apps. Esta app liga-se ao ADB do próprio aparelho " +
                    "(sem PC) para o fazer.\n\n" + steps +
                    "4. Ligue a pen USB (ou cartão SD) e use \"Preparar pen USB\" (apaga a pen).\n\n" +
                    "5. Selecione as apps maiores e escolha \"Mover para a pen\".\n\n" +
                    "Dicas: deixe na memória interna o launcher, o teclado e apps com widgets ou que arrancam sozinhas. " +
                    "A pen tem de ficar sempre ligada.\n\nSegurança: o ADB desliga-se sozinho 30 s depois de sair da app. Quando já não precisar, toque em \"ADB ligado › opções\" e desative a depuração."
            )
            .setPositiveButton("Percebi", null)
            .show()
    }

    private fun showPairingHelp(msg: String?) {
        AlertDialog.Builder(this)
            .setTitle("Emparelhar (Depuração sem fios)")
            .setMessage(
                "${msg ?: ""}\n\n" +
                    "1. Toque em \"Abrir Opções\". Vai aparecer uma notificação desta app.\n\n" +
                    "2. Em Opções de programador › \"Depuração sem fios\" (ative-a) › " +
                    "\"Emparelhar dispositivo com código de sincronização\".\n\n" +
                    "3. Sem fechar essa janela, puxe a barra de notificações e, na notificação \"Mover para USB\", " +
                    "toque em \"Escrever código\" e escreva os 6 dígitos.\n\n" +
                    "4. Volte aqui e toque em \"Ligar ao ADB\".\n\n" +
                    "Em tablets/TV com ecrã dividido pode usar \"Tenho o código\"."
            )
            .setPositiveButton("Abrir Opções") { _, _ -> startPairingFlow() }
            .setNeutralButton("Tenho o código") { _, _ -> enterCodeDialog() }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun startPairingFlow() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7)
            return
        }
        PairingReceiver.notify(
            this, "Código de emparelhamento",
            "Abra \"Emparelhar dispositivo com código de sincronização\" e escreva aqui o código de 6 dígitos.",
            input = true
        )
        try { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
        catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7) {
            if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) startPairingFlow()
            else enterCodeDialog()
        }
    }

    private fun enterCodeDialog() {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val code = android.widget.EditText(this).apply {
            hint = "Código (6 dígitos)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val port = android.widget.EditText(this).apply {
            hint = "Porta (opcional, ex.: 37099)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        box.addView(code); box.addView(port)
        AlertDialog.Builder(this)
            .setTitle("Código de emparelhamento")
            .setMessage("Veja o código e o IP:porta em \"Emparelhar dispositivo com código de sincronização\". A porta só é precisa se a deteção automática falhar.")
            .setView(box)
            .setPositiveButton("Emparelhar") { _, _ -> doPair(code.text.toString(), port.text.toString().toIntOrNull()) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun doPair(code: String, port: Int?) {
        if (busy) return
        busy = true
        status("A emparelhar…")
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                try { Adb.pair(applicationContext, code, port); null } catch (e: Exception) { e.message ?: "erro" }
            }
            busy = false
            if (r == null) {
                prefs.edit().putBoolean("adbAuthorized", true).apply()
                status("Emparelhado ✓ A ligar…")
                connectAdb(interactive = true)
            } else {
                status(r)
                showPairingHelp(r)
            }
        }
    }

    private fun showAdbHelp(msg: String?) {
        AlertDialog.Builder(this)
            .setTitle("Não consegui ligar ao ADB")
            .setMessage(
                "${msg ?: ""}\n\n" +
                    "• Confirme que a \"Depuração USB\" (TV) ou a \"Depuração sem fios\" (telemóvel) está ativa.\n" +
                    "• Se a TV perguntou \"Permitir depuração?\", escolha OK com \"Permitir sempre\".\n" +
                    "• Se recusou por engano, desative e volte a ativar a Depuração USB e tente de novo.\n" +
                    "• A TV tem de estar ligada à rede (Wi-Fi ou cabo)."
            )
            .setPositiveButton("Tentar de novo") { _, _ -> connectAdb(true) }
            .setNeutralButton("Abrir Definições") { _, _ ->
                try { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            }
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun status(msg: String) {
        tvStatus.text = msg
    }
}
