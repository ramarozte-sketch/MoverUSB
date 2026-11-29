package pt.rui.moverusb

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.Notification

/**
 * Permite escrever o código de emparelhamento numa notificação, sem sair do ecrã
 * "Emparelhar com código" das Definições (se a janela fechar, o código deixa de valer).
 */
class PairingReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val code = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(KEY_CODE)?.toString()?.filter { it.isDigit() }
        if (code.isNullOrEmpty()) {
            notify(context, "Código vazio", "Escreva os 6 dígitos que aparecem nas Definições.", input = true)
            return
        }
        notify(context, "A emparelhar…", "A procurar a Depuração sem fios.", input = false)
        val pending = goAsync()
        Thread {
            try {
                Adb.pair(context, code)
                context.getSharedPreferences("cfg", Context.MODE_PRIVATE).edit()
                    .putBoolean("adbAuthorized", true).apply()
                notify(context, "Emparelhado ✓", "Volte à app Mover para USB e toque em \"Ligar ao ADB\".", input = false)
            } catch (e: Exception) {
                notify(context, "Emparelhamento falhou", e.message ?: "Erro desconhecido", input = true)
            } finally {
                pending.finish()
            }
        }.start()
    }

    companion object {
        const val KEY_CODE = "code"
        private const val CHANNEL = "pairing"
        private const val ID = 42

        fun notify(ctx: Context, title: String, text: String, input: Boolean) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Emparelhamento ADB", NotificationManager.IMPORTANCE_HIGH)
            )
            val open = PendingIntent.getActivity(
                ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE
            )
            val b = Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(!input)
                .setOnlyAlertOnce(false)
            if (input) {
                val ri = RemoteInput.Builder(KEY_CODE).setLabel("Código de 6 dígitos").build()
                val pi = PendingIntent.getBroadcast(
                    ctx, 1, Intent(ctx, PairingReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                b.addAction(
                    Notification.Action.Builder(null, "Escrever código", pi).addRemoteInput(ri).build()
                )
            }
            try { nm.notify(ID, b.build()) } catch (_: SecurityException) { }
        }
    }
}
