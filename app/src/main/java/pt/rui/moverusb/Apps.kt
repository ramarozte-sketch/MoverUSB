package pt.rui.moverusb

import android.app.AppOpsManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Process
import android.os.storage.StorageManager
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import java.io.File

data class AppItem(
    val pkg: String,
    val label: String,
    val icon: Drawable?,
    val sizeBytes: Long,
    val onUsb: Boolean,
    /** Launchers, teclados, etc. — devem ficar na memória interna. */
    val warning: String?,
)

object AppLoader {

    fun hasUsageAccess(ctx: Context): Boolean {
        val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        @Suppress("DEPRECATION")
        val mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), ctx.packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun load(ctx: Context): List<AppItem> {
        val pm = ctx.packageManager
        val stats = ctx.getSystemService(StorageStatsManager::class.java)
        val usage = hasUsageAccess(ctx)

        val homePkgs = pm.queryIntentActivities(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0
        ).map { it.activityInfo.packageName }.toSet()
        val imePkgs = try {
            (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .inputMethodList.map { it.packageName }.toSet()
        } catch (_: Exception) { emptySet() }

        @Suppress("DEPRECATION")
        val installed = pm.getInstalledApplications(0)
        return installed
            .filter { it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .filter { it.packageName != ctx.packageName }
            .map { ai ->
                val size = if (usage) {
                    try {
                        val s = stats.queryStatsForPackage(ai.storageUuid, ai.packageName, Process.myUserHandle())
                        s.appBytes + s.dataBytes
                    } catch (_: Exception) { apkSize(ai) }
                } else apkSize(ai)

                val warning = when {
                    ai.packageName in homePkgs -> "Launcher — deixe na memória interna"
                    ai.packageName in imePkgs -> "Teclado — deixe na memória interna"
                    else -> null
                }
                AppItem(
                    pkg = ai.packageName,
                    label = ai.loadLabel(pm).toString(),
                    icon = loadIcon(pm, ai),
                    sizeBytes = size,
                    onUsb = ai.storageUuid != StorageManager.UUID_DEFAULT,
                    warning = warning,
                )
            }
            .sortedByDescending { it.sizeBytes }
    }

    private fun loadIcon(pm: PackageManager, ai: ApplicationInfo): Drawable? = try {
        pm.getApplicationBanner(ai) ?: pm.getApplicationIcon(ai)
    } catch (_: Exception) { null }

    private fun apkSize(ai: ApplicationInfo): Long {
        var total = File(ai.sourceDir).length()
        ai.splitSourceDirs?.forEach { total += File(it).length() }
        return total
    }
}

fun formatSize(bytes: Long): String {
    if (bytes <= 0) return "—"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024) String.format("%.2f GB", mb / 1024) else String.format("%.0f MB", mb)
}

class AppAdapter(
    private val onClick: (AppItem) -> Unit,
    private val onLongClick: (AppItem) -> Unit,
) : RecyclerView.Adapter<AppAdapter.VH>() {

    var items: List<AppItem> = emptyList()
        private set
    private var selected: Set<String> = emptySet()

    fun submit(list: List<AppItem>, sel: Set<String>) {
        items = list
        selected = sel
        notifyDataSetChanged()
    }

    fun updateSelection(sel: Set<String>) {
        selected = sel
        notifyItemRangeChanged(0, items.size, "sel")
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val check: View = v.findViewById(R.id.check)
        val icon: ImageView = v.findViewById(R.id.icon)
        val name: TextView = v.findViewById(R.id.name)
        val sub: TextView = v.findViewById(R.id.sub)
        val size: TextView = v.findViewById(R.id.size)
        val badge: TextView = v.findViewById(R.id.badge)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_app, parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(h: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty()) {
            val sel = items[position].pkg in selected
            h.itemView.isActivated = sel
            h.check.isActivated = sel
        } else super.onBindViewHolder(h, position, payloads)
    }

    override fun onBindViewHolder(h: VH, position: Int) {
        val it = items[position]
        val sel = it.pkg in selected
        h.itemView.isActivated = sel
        h.check.isActivated = sel
        h.icon.setImageDrawable(it.icon)
        h.name.text = it.label
        h.sub.text = it.warning?.let { w -> "⚠ $w" } ?: it.pkg
        h.sub.setTextColor(h.itemView.context.getColor(if (it.warning != null) R.color.warn else R.color.muted))
        h.size.text = formatSize(it.sizeBytes)
        h.badge.text = if (it.onUsb) "PEN USB" else "INTERNA"
        h.badge.background.mutate().setTint(h.itemView.context.getColor(if (it.onUsb) R.color.ok else R.color.muted))
        h.itemView.setOnClickListener { _ -> onClick(it) }
        h.itemView.setOnLongClickListener { _ -> onLongClick(it); true }
    }
}
