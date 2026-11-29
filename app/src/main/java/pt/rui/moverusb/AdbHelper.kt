package pt.rui.moverusb

import android.content.Context
import dadb.AdbKeyPair
import dadb.Dadb
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/**
 * Liga-se ao adbd da própria TV (por rede, porta 5555) e corre comandos de shell.
 * A shell do ADB tem a permissão MOVE_PACKAGE, que nenhuma app normal pode ter.
 */
class AdbHelper(private val ctx: Context) {

    @Volatile
    private var dadb: Dadb? = null

    var host: String? = null
        private set

    val isConnected: Boolean get() = dadb != null

    private fun keyPair(): AdbKeyPair {
        val priv = File(ctx.filesDir, "adbkey")
        val pub = File(ctx.filesDir, "adbkey.pub")
        if (!priv.exists() || !pub.exists()) {
            AdbKeyPair.generate(priv, pub)
        }
        return AdbKeyPair.read(priv, pub)
    }

    private fun candidateHosts(): List<String> {
        val list = mutableListOf("127.0.0.1")
        try {
            NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { ni ->
                if (!ni.isUp || ni.isLoopback) return@forEach
                ni.inetAddresses.toList().filterIsInstance<Inet4Address>().forEach {
                    it.hostAddress?.let { a -> list.add(a) }
                }
            }
        } catch (_: Exception) { }
        return list.distinct()
    }

    private fun portOpen(h: String, port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(h, port), 1500); true }
    } catch (_: Exception) {
        false
    }

    /** Bloqueia até a TV aceitar a chave (o utilizador tem de carregar em "Permitir"). */
    fun connect(port: Int = 5555): String {
        close()
        val kp = keyPair()
        var last: Exception? = null
        var anyPortOpen = false
        for (h in candidateHosts()) {
            if (!portOpen(h, port)) continue
            anyPortOpen = true
            try {
                val d = Dadb.create(h, port, kp)
                val r = d.shell("echo ok")
                if (r.output.trim() == "ok") {
                    dadb = d
                    host = h
                    return h
                }
                d.close()
            } catch (e: Exception) {
                last = e
            }
        }
        if (!anyPortOpen) {
            throw IOException(
                "A porta $port não está aberta. Ative a \"Depuração USB\" nas Opções de programador."
            )
        }
        throw IOException("A TV recusou a ligação ADB: ${last?.message ?: "sem resposta"}")
    }

    fun shell(cmd: String): String {
        val d = dadb ?: throw IOException("ADB desligado")
        return try {
            val r = d.shell(cmd)
            (r.output + "\n" + r.errorOutput).trim()
        } catch (e: Exception) {
            close()
            throw IOException("Ligação ADB perdida: ${e.message}", e)
        }
    }

    fun close() {
        try { dadb?.close() } catch (_: Exception) { }
        dadb = null
        host = null
    }
}
