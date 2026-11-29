package pt.rui.moverusb

import android.content.Context
import android.os.Build
import android.sun.security.x509.AlgorithmId
import android.sun.security.x509.CertificateAlgorithmId
import android.sun.security.x509.CertificateExtensions
import android.sun.security.x509.CertificateIssuerName
import android.sun.security.x509.CertificateSerialNumber
import android.sun.security.x509.CertificateSubjectName
import android.sun.security.x509.CertificateValidity
import android.sun.security.x509.CertificateVersion
import android.sun.security.x509.CertificateX509Key
import android.sun.security.x509.KeyIdentifier
import android.sun.security.x509.PrivateKeyUsageExtension
import android.sun.security.x509.SubjectKeyIdentifierExtension
import android.sun.security.x509.X500Name
import android.sun.security.x509.X509CertImpl
import android.sun.security.x509.X509CertInfo
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.android.AdbMdns
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Lançada quando é preciso emparelhar primeiro (Depuração sem fios). */
class NeedPairingException(msg: String) : IOException(msg)

/**
 * Gestor da ligação ao adbd do próprio aparelho.
 * - TV (Android TV): ADB clássico por rede na porta 5555.
 * - Telemóvel (Android 11+): "Depuração sem fios" (TLS), com emparelhamento por código.
 */
private class Manager(ctx: Context) : AbsAdbConnectionManager() {
    private val privKey: PrivateKey
    private val cert: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)
        setTimeout(90, TimeUnit.SECONDS) // tempo para o utilizador aceitar o pedido no ecrã
        val keyFile = File(ctx.filesDir, "adb_private.key")
        val certFile = File(ctx.filesDir, "adb_cert.der")
        if (keyFile.exists() && certFile.exists()) {
            privKey = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
            cert = ByteArrayInputStream(certFile.readBytes()).use {
                CertificateFactory.getInstance("X.509").generateCertificate(it)
            }
        } else {
            val gen = KeyPairGenerator.getInstance("RSA")
            gen.initialize(2048, SecureRandom())
            val kp = gen.generateKeyPair()
            privKey = kp.private
            val alg = "SHA512withRSA"
            val notBefore = Date()
            val notAfter = Date(System.currentTimeMillis() + 10L * 365 * 24 * 3600 * 1000)
            val ext = CertificateExtensions()
            ext.set("SubjectKeyIdentifier", SubjectKeyIdentifierExtension(KeyIdentifier(kp.public).identifier))
            ext.set("PrivateKeyUsage", PrivateKeyUsageExtension(notBefore, notAfter))
            val name = X500Name("CN=Mover para USB")
            val info = X509CertInfo()
            info.set("version", CertificateVersion(2))
            info.set("serialNumber", CertificateSerialNumber(Random().nextInt() and Int.MAX_VALUE))
            info.set("algorithmID", CertificateAlgorithmId(AlgorithmId.get(alg)))
            info.set("subject", CertificateSubjectName(name))
            info.set("key", CertificateX509Key(kp.public))
            info.set("validity", CertificateValidity(notBefore, notAfter))
            info.set("issuer", CertificateIssuerName(name))
            info.set("extensions", ext)
            val impl = X509CertImpl(info)
            impl.sign(privKey, alg)
            cert = impl
            keyFile.writeBytes(privKey.encoded)
            certFile.writeBytes(cert.encoded)
        }
    }

    override fun getPrivateKey(): PrivateKey = privKey
    override fun getCertificate(): Certificate = cert
    override fun getDeviceName(): String = "MoverUSB"
}

object Adb {
    private var mgr: Manager? = null
    private val lock = Any()

    @Volatile
    var host: String? = null
        private set

    /** "TV" (porta 5555) ou "sem fios". */
    @Volatile
    var mode: String? = null
        private set

    @Volatile
    private var appCtx: Context? = null

    private fun manager(ctx: Context): Manager = synchronized(lock) {
        appCtx = ctx.applicationContext
        mgr ?: Manager(ctx.applicationContext).also { mgr = it }
    }

    /** Verifica se a ligação ainda responde (pode ficar "pendurada" depois de comandos longos). */
    private fun alive(m: Manager): Boolean = try {
        readAll(m, "shell:echo ok").trim() == "ok"
    } catch (_: Exception) { false }

    /**
     * Lê toda a resposta de um comando. A libadb lança "Stream closed." quando o comando
     * termina (em vez de devolver fim de ficheiro), por isso isso é tratado como fim normal.
     */
    private fun readAll(m: Manager, dest: String): String {
        val out = java.io.ByteArrayOutputStream()
        m.openStream(dest).use { stream ->
            val ins = stream.openInputStream()
            val buf = ByteArray(8192)
            try {
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            } catch (e: IOException) {
                if (e.message?.contains("Stream closed") != true) throw e
            }
        }
        return out.toString("UTF-8")
    }

    val isConnected: Boolean
        get() = try { mgr?.isConnected == true } catch (_: Exception) { false }

    fun localIpv4(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .mapNotNull { it.hostAddress }
    } catch (_: Exception) { emptyList() }

    private fun portOpen(h: String, port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(h, port), 1200); true }
    } catch (_: Exception) { false }

    /** Bloqueia (até 90 s) enquanto o utilizador aceita o pedido de depuração. */
    fun connect(ctx: Context): String {
        val m = manager(ctx)
        if (m.isConnected && alive(m)) return host ?: "?"
        try { m.disconnect() } catch (_: Exception) { }
        host = null; mode = null

        // 1) ADB clássico na porta 5555 (TVs, ou telemóvel depois de "adb tcpip 5555")
        for (h in (listOf("127.0.0.1") + localIpv4()).distinct()) {
            if (!portOpen(h, 5555)) continue
            try {
                if (m.connect(h, 5555) || m.isConnected) {
                    host = "$h:5555"; mode = "porta 5555"
                    return host!!
                }
            } catch (e: AdbPairingRequiredException) {
                break
            } catch (_: Exception) {
                try { m.disconnect() } catch (_: Exception) { }
            }
        }

        // 2) Depuração sem fios (Android 11+): descobre a porta por mDNS
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                if (m.connectTls(ctx.applicationContext, 6000) || m.isConnected) {
                    host = (m.hostAddress ?: "?"); mode = "sem fios"
                    return host!!
                }
            } catch (e: AdbPairingRequiredException) {
                throw NeedPairingException("É preciso emparelhar a app com a Depuração sem fios.")
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                try { m.disconnect() } catch (_: Exception) { }
                throw NeedPairingException(
                    "A Depuração sem fios não respondeu (${e.message}). Emparelhe a app com o código."
                )
            }
            throw NeedPairingException(
                "Não encontrei o ADB. Ative a \"Depuração sem fios\" (com Wi-Fi ligado) e emparelhe a app."
            )
        }
        throw IOException("A porta 5555 não está aberta. Ative a \"Depuração USB\" nas Opções de programador.")
    }

    /** Descobre a porta de emparelhamento por mDNS (quando o ecrã "Emparelhar com código" está aberto). */
    fun findPairingPort(ctx: Context, timeoutMs: Long = 12000): Pair<String, Int>? {
        val latch = CountDownLatch(1)
        val port = AtomicInteger(-1)
        val h = AtomicReference<String?>(null)
        val mdns = AdbMdns(ctx.applicationContext, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { addr, p ->
            if (addr != null && p > 0) {
                h.set(addr.hostAddress); port.set(p); latch.countDown()
            }
        }
        mdns.start()
        try { latch.await(timeoutMs, TimeUnit.MILLISECONDS) } finally { mdns.stop() }
        val host = h.get() ?: return null
        return host to port.get()
    }

    /** Emparelha com o código de 6 dígitos. Se a porta não for indicada, procura-a sozinho. */
    fun pair(ctx: Context, code: String, port: Int? = null, hostIn: String? = null) {
        val m = manager(ctx)
        val target = if (port != null && port > 0) {
            (hostIn ?: localIpv4().firstOrNull() ?: "127.0.0.1") to port
        } else {
            findPairingPort(ctx) ?: throw IOException(
                "Não encontrei o ecrã de emparelhamento. Abra \"Emparelhar dispositivo com código de sincronização\" e tente outra vez."
            )
        }
        try {
            m.pair(target.first, target.second, code.trim())
        } catch (e: Exception) {
            throw IOException("Emparelhamento falhou (código errado ou expirado?): ${e.message}", e)
        }
    }

    /** O utilizador desligou de propósito: não religar automaticamente nesta sessão. */
    @Volatile
    var userDisconnected = false

    /** Número de comandos em curso (para não desligar a meio de uma mudança). */
    @Volatile
    var activeOps = 0
        private set

    fun shell(cmd: String): String {
        synchronized(this) { activeOps++ }
        try {
            return try {
                runShell(cmd)
            } catch (e: Exception) {
                // Ligação realmente caída: volta a ligar uma vez e repete
                val ctx = appCtx
                if (ctx == null || userDisconnected || mgr?.isConnected == true) throw e
                try { mgr?.disconnect() } catch (_: Exception) { }
                host = null; mode = null
                try { connect(ctx) } catch (_: Exception) { throw IOException("Erro no ADB: ${e.message}", e) }
                runShell(cmd)
            }
        } finally {
            synchronized(this) { activeOps-- }
        }
    }

    private fun runShell(cmd: String): String {
        val m = mgr ?: throw IOException("ADB desligado")
        try {
            return readAll(m, "shell:$cmd").trim()
        } catch (e: Exception) {
            throw IOException("Erro no ADB: ${e.message}", e)
        }
    }

    /** Desliga a depuração USB e sem fios no aparelho (a ligação cai logo a seguir). */
    fun disableDebugging() {
        try { shell("settings put global adb_wifi_enabled 0") } catch (_: Exception) { }
        try { shell("settings put global adb_enabled 0") } catch (_: Exception) { }
        close()
    }

    fun close() {
        try { mgr?.disconnect() } catch (_: Exception) { }
        host = null; mode = null
    }
}
