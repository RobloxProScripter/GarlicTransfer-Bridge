package com.garlictransfer.android.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.garlictransfer.android.MainActivity
import com.garlictransfer.android.R
import com.garlictransfer.android.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

sealed interface BridgeStatus {
    val message: String
    data object Disconnected : BridgeStatus { override val message = "Desconectado" }
    data class Progress(override val message: String) : BridgeStatus
    data class Prepared(val fireStickIp: String, val phoneIp: String) : BridgeStatus {
        override val message = "Auxiliar remoto iniciado; aguardando servidor de transferência"
    }
    data class Ready(val fireStickIp: String, val phoneIp: String) : BridgeStatus {
        override val message = "Bridge pronta"
    }
    data object Transferring : BridgeStatus { override val message = "Transferência em andamento" }
    data class Failed(override val message: String) : BridgeStatus
}

data class BridgeEndpoint(val fireStickIp: String, val phoneIp: String)
fun BridgeStatus.endpoint(): BridgeEndpoint? = when (this) {
    is BridgeStatus.Prepared -> BridgeEndpoint(fireStickIp, phoneIp)
    is BridgeStatus.Ready -> BridgeEndpoint(fireStickIp, phoneIp)
    else -> null
}

object BridgeConnection {
    private val mutex = Mutex()
    private val _state = kotlinx.coroutines.flow.MutableStateFlow<BridgeStatus>(BridgeStatus.Disconnected)
    val state: kotlinx.coroutines.flow.StateFlow<BridgeStatus> = _state

    suspend fun connect(context: Context) = mutex.withLock {
        val app = context.applicationContext
        val settings = AppSettings.load(app)
        try {
            _state.value = BridgeStatus.Progress("Conectando ao Fire Stick")
            require(settings.sshAlias.matches(Regex("[A-Za-z0-9_.-]{1,64}"))) { "Alias SSH inválido." }
            require(settings.bridgeHost.matches(Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}"))) { "O endereço do Fire Stick deve ser IPv4." }
            require(app.checkSelfPermission("com.termux.permission.RUN_COMMAND") == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                "Permita ‘Run commands in Termux environment’ nas permissões do GarlicTransfer."
            }
            _state.value = BridgeStatus.Progress("Verificando root remoto")
            val alias = settings.sshAlias
            val sshConfig = TermuxCommand.run(app, "ssh -G ${q(alias)}")
            if (sshConfig.code != 0) throw IllegalStateException(termuxMessage(sshConfig, "Não foi possível ler a configuração SSH do Termux."))
            val resolved = sshConfig.out.lineSequence().associate { line -> line.substringBefore(' ') to line.substringAfter(' ', "") }
            val resolvedHost = resolved["hostname"]?.trim().orEmpty()
            val resolvedUser = resolved["user"]?.trim().orEmpty()
            val resolvedPort = resolved["port"]?.trim()?.toIntOrNull()
            val resolvedKeys = sshConfig.out.lineSequence().filter { it.startsWith("identityfile ") }.map { it.substringAfter(' ').trim() }.toList()
            if (resolvedHost != settings.bridgeHost || resolvedUser != settings.bridgeUser || resolvedPort != settings.bridgePort) {
                throw IllegalStateException("O alias ${settings.sshAlias} resolve para $resolvedUser@$resolvedHost:${resolvedPort ?: "?"}. Atualize os campos GarlicTransfer Bridge para corresponder ao ssh -G.")
            }
            if (resolvedKeys.isNotEmpty() && resolvedKeys.none { settings.bridgeKeyPath.substringAfter("~/") in it }) {
                throw IllegalStateException("A chave configurada pelo alias SSH não corresponde a ${settings.bridgeKeyPath}. O GarlicTransfer não copia nem lê a chave privada.")
            }
            val root = TermuxCommand.run(app, "ssh ${q(alias)} ${q("su -c 'id -u'")}")
            if (root.code != 0 || root.out.trim() != "0") throw IllegalStateException(termuxMessage(root, "O acesso SSH funcionou, mas o root remoto não foi confirmado."))

            val phoneIp = settings.phoneAddressOverride.takeIf { it.isNotBlank() }?.also(::requireIpv4)
                ?: routeAddress(settings.bridgeHost, settings.bridgePort)
            val route = TermuxCommand.run(app, "ssh ${q(alias)} ${q("su -c 'ip -4 route get $phoneIp'")}")
            val stickIp = Regex("\\bsrc\\s+((?:[0-9]{1,3}\\.){3}[0-9]{1,3})")
                .find(route.out)?.groupValues?.get(1)?.also(::requireIpv4) ?: settings.bridgeHost

            _state.value = BridgeStatus.Progress("Iniciando Garlic Bridge")
            installAndStart(app, alias, phoneIp)
            val status = TermuxCommand.run(app, "ssh ${q(alias)} ${q("su -c '/data/local/tmp/garlic-bridge-armv7 status'")}")
            if (status.code != 0) throw IllegalStateException(termuxMessage(status, "O auxiliar iniciou, mas o status remoto falhou."))
            _state.value = BridgeStatus.Progress("Verificando TCP 1004, TCP 1005 e UDP 1006")
            probeRemoteListeners(stickIp)
            _state.value = BridgeStatus.Prepared(stickIp, phoneIp)
            AppSettings.save(app, AppSettings.load(app).copy(bridgeEnabled = true, bridgeHost = settings.bridgeHost))
        } catch (cancel: CancellationException) {
            if (cancel is TimeoutCancellationException) {
                _state.value = BridgeStatus.Failed("Tempo excedido aguardando resposta do Termux/Fire Stick.")
                AppSettings.save(app, AppSettings.load(app).copy(bridgeEnabled = false))
                throw IllegalStateException("Tempo excedido aguardando resposta do Termux/Fire Stick.", cancel)
            }
            throw cancel
        } catch (failure: Exception) {
            _state.value = BridgeStatus.Failed(failure.message ?: "Falha ao iniciar Garlic Bridge.")
            AppSettings.save(app, AppSettings.load(app).copy(bridgeEnabled = false))
            throw failure
        }
    }

    suspend fun disconnect(context: Context) = mutex.withLock {
        val app = context.applicationContext
        val settings = AppSettings.load(app)
        if (settings.sshAlias.matches(Regex("[A-Za-z0-9_.-]{1,64}"))) {
            val result = TermuxCommand.run(app, "ssh ${q(settings.sshAlias)} ${q("su -c '/data/local/tmp/garlic-bridge-armv7 stop'")}", timeoutMs = 30_000)
            if (result.code != 0 && !result.out.contains("not running", true)) {
                throw IllegalStateException(termuxMessage(result, "Não foi possível parar o auxiliar root remoto."))
            }
        }
        AppSettings.save(app, settings.copy(bridgeEnabled = false))
        _state.value = BridgeStatus.Disconnected
    }

    suspend fun verifyUpload(context: Context, settings: AppSettings, fireStickIp: String, phoneIp: String) {
        try {
            withContext(Dispatchers.IO) {
                _state.value = BridgeStatus.Progress("Verificando TCP 1004")
                checkTcp(fireStickIp, 1004)
                _state.value = BridgeStatus.Progress("Verificando TCP 1005")
                checkTcp(fireStickIp, 1005)
                _state.value = BridgeStatus.Progress("Verificando UDP 1006")
                val responses = listOf(
                    udpExchange(fireStickIp, "SRCH * HTTP/1.1\ndevice-discovery-protocol-version:00030000\n"),
                    udpExchange(fireStickIp, "LAUNCH4 * HTTP/1.1\ndevice-discovery-protocol-version:00030000\n"),
                )
                check(responses[0].contains("host-request-port:1004")) { "A descoberta não anunciou TCP 1004." }
                check(responses[1].contains("host-request-port:1004")) { "LAUNCH4 não anunciou TCP 1004." }
                val addr = Regex("(?m)^host-address:([0-9a-fA-F]{32})$").find(responses[1])?.groupValues?.get(1)
                check(addr?.equals(ipv4MappedHex(fireStickIp), ignoreCase = true) == true) {
                    "O IP anunciado pelo DDP não corresponde ao Fire Stick ($fireStickIp)."
                }
            }
            _state.value = BridgeStatus.Ready(fireStickIp, phoneIp)
        } catch (failure: Exception) {
            _state.value = BridgeStatus.Failed(failure.message ?: "A verificação dos encaminhamentos falhou.")
            throw failure
        }
    }

    fun reportFailure(message: String) { _state.value = BridgeStatus.Failed(message) }
    suspend fun heartbeat(ip: String) = withContext(Dispatchers.IO) {
        val bytes = "GTBRIDGE/1 HEARTBEAT".toByteArray(StandardCharsets.US_ASCII)
        DatagramSocket().use { socket ->
            socket.soTimeout = 3000
            socket.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(ip), 1006))
            val reply = DatagramPacket(ByteArray(128), 128)
            socket.receive(reply)
            check(String(reply.data, reply.offset, reply.length, StandardCharsets.US_ASCII) == "GTBRIDGE/1 HEARTBEAT_ACK") {
                "O auxiliar não respondeu ao heartbeat."
            }
        }
    }
    fun transferStarted() { _state.value = BridgeStatus.Transferring }
    fun transferFinished() {
        val old = _state.value
        old.endpoint()?.let { _state.value = BridgeStatus.Ready(it.fireStickIp, it.phoneIp) }
    }

    private suspend fun installAndStart(context: Context, alias: String, phoneIp: String) {
        HelperHttpServer(context).use { server ->
            server.start()
            val remoteRoot = "dst=/data/local/tmp/garlic-bridge-armv7; incoming=/data/data/com.termux/files/home/garlic-bridge-armv7; mv \"\$incoming\" \"\$dst\"; chown 0:0 \"\$dst\"; chmod 700 \"\$dst\"; \"\$dst\" stop >/dev/null 2>&1 || true; nohup \"\$dst\" run --phone ${q(phoneIp)} --phone-ports 11004,11005,11006 --lease 90 >/data/local/tmp/garlic-bridge.log 2>&1 </dev/null & sleep 1; \"\$dst\" status"
            val script = "set -eu\nhelper=\"\$HOME/.cache/garlictransfer/garlic-bridge-armv7\"\ntmp=\"\$helper.tmp\"\nmkdir -p \"\$HOME/.cache/garlictransfer\"\ncurl --fail --silent --show-error ${q(server.url)} -o \"\$tmp\"\nchmod 700 \"\$tmp\"\nmv \"\$tmp\" \"\$helper\"\nscp -q \"\$helper\" ${q("$alias:garlic-bridge-armv7")}\nssh ${q(alias)} ${q("su -c ${q(remoteRoot)}")}\n"
            val result = TermuxCommand.run(context, script, timeoutMs = 120_000)
            if (result.code != 0) throw IllegalStateException(termuxMessage(result, "Deploy/start do auxiliar falhou. Confirme RUN_COMMAND, allow-external-apps e SSH."))
        }
    }

    private fun probeRemoteListeners(ip: String) {
        checkTcp(ip, 1004)
        checkTcp(ip, 1005)
        val packet = "GTBRIDGE/1 PING".toByteArray(StandardCharsets.US_ASCII)
        DatagramSocket().use { socket ->
            socket.soTimeout = 3000
            socket.send(DatagramPacket(packet, packet.size, InetAddress.getByName(ip), 1006))
            val data = ByteArray(128); val reply = DatagramPacket(data, data.size); socket.receive(reply)
            check(String(reply.data, reply.offset, reply.length, StandardCharsets.US_ASCII) == "GTBRIDGE/1 READY") {
                "O auxiliar não confirmou bind UDP 1006."
            }
        }
    }

    private fun checkTcp(ip: String, port: Int) {
        java.net.Socket().use { it.connect(InetSocketAddress(ip, port), 3000) }
    }

    private fun udpExchange(ip: String, text: String): String = DatagramSocket().use { socket ->
        socket.soTimeout = 5000
        val bytes = text.toByteArray(StandardCharsets.US_ASCII)
        socket.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName(ip), 1006))
        val response = DatagramPacket(ByteArray(4096), 4096)
        socket.receive(response)
        String(response.data, response.offset, response.length, StandardCharsets.US_ASCII)
    }

    private fun routeAddress(host: String, port: Int): String = DatagramSocket().use { socket ->
        socket.connect(InetSocketAddress(host, port))
        val address = socket.localAddress as? Inet4Address ?: error("Não foi possível detectar um IP IPv4 local. Defina ‘IP local do celular’ manualmente.")
        address.hostAddress
    }

    private fun ipv4MappedHex(text: String): String {
        val ip = InetAddress.getByName(text) as? Inet4Address ?: error("IP do Fire Stick inválido")
        return "00000000000000000000ffff" + ip.address.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun requireIpv4(text: String) { require(text.matches(Regex("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}")) && text.split('.').all { it.toInt() in 0..255 }) { "Endereço IPv4 inválido: $text" } }
    private fun q(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    private fun termuxMessage(result: CommandResult, fallback: String): String =
        result.err.ifBlank { result.out }.trim().takeIf { it.isNotBlank() } ?: fallback
}

private data class CommandResult(val code: Int, val out: String, val err: String)

private object TermuxCommand {
    private val ids = AtomicInteger(1000)
    private val waiting = ConcurrentHashMap<Int, CompletableDeferred<CommandResult>>()
    fun complete(id: Int, result: CommandResult) { waiting.remove(id)?.complete(result) }

    suspend fun run(context: Context, script: String, timeoutMs: Long = 45_000): CommandResult = withTimeout(timeoutMs) {
        val id = ids.incrementAndGet()
        val result = CompletableDeferred<CommandResult>()
        waiting[id] = result
        val callback = Intent(context, TermuxResultReceiver::class.java).putExtra(TermuxResultReceiver.EXTRA_ID, id)
        val flags = PendingIntent.FLAG_ONE_SHOT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val pending = PendingIntent.getBroadcast(context, id, callback, flags)
        val intent = Intent().apply {
            setClassName("com.termux", "com.termux.app.RunCommandService")
            action = "com.termux.RUN_COMMAND"
            putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/sh")
            putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-c", script))
            putExtra("com.termux.RUN_COMMAND_WORKDIR", "~/")
            putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
            putExtra("com.termux.RUN_COMMAND_COMMAND_LABEL", "GarlicTransfer Bridge")
            putExtra("com.termux.RUN_COMMAND_COMMAND_DESCRIPTION", "Controla somente o auxiliar fixo Garlic Bridge via SSH.")
            putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", pending)
        }
        try { context.startService(intent) } catch (failure: Exception) {
            waiting.remove(id); throw IllegalStateException("Não foi possível iniciar Termux RUN_COMMAND: ${failure.message ?: failure.javaClass.simpleName}", failure)
        }
        try { result.await() } finally { waiting.remove(id) }
    }
}

class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getIntExtra(EXTRA_ID, -1)
        val bundle = intent.getBundleExtra("result")
        if (id < 0 || bundle == null) return
        val internalError = bundle.getInt("err", -1)
        val out = bundle.getString("stdout").orEmpty()
        val err = bundle.getString("stderr").orEmpty().ifBlank { bundle.getString("errmsg").orEmpty() }
        val code = bundle.getInt("exitCode", if (internalError == -1) 0 else 255)
        TermuxCommand.complete(id, CommandResult(code, out, err))
    }
    companion object { const val EXTRA_ID = "bridge.execution_id" }
}

class BridgeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var heartbeatJob: Job? = null
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()
        when (intent?.action) {
            ACTION_STOP -> scope.launch {
                heartbeatJob?.cancel()
                try { BridgeConnection.disconnect(this@BridgeService) }
                catch (failure: Exception) { BridgeConnection.reportFailure(failure.message ?: "Falha ao desconectar Garlic Bridge.") }
                stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(startId)
            }
            else -> scope.launch {
                try {
                    BridgeConnection.connect(this@BridgeService)
                    val ip = (BridgeConnection.state.value as? BridgeStatus.Prepared)?.fireStickIp
                    if (ip != null) startHeartbeat(ip)
                } catch (_: Exception) { }
            }
        }
        return START_NOT_STICKY
    }
    override fun onTaskRemoved(rootIntent: Intent?) {
        heartbeatJob?.cancel()
        scope.launch {
            runCatching { BridgeConnection.disconnect(this@BridgeService) }
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }
    override fun onDestroy() { heartbeatJob?.cancel(); scope.cancel(); super.onDestroy() }
    private fun startHeartbeat(ip: String) {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(25_000)
                try { BridgeConnection.heartbeat(ip) }
                catch (failure: Exception) {
                    BridgeConnection.reportFailure("Heartbeat com Fire Stick perdido; a ponte será encerrada automaticamente. ${failure.message ?: ""}".trim())
                    break
                }
            }
        }
    }
    private fun startForegroundNotification() {
        val channel = NotificationChannel(CHANNEL, "GarlicTransfer Bridge", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val open = PendingIntent.getActivity(this, 20, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_upload).setContentTitle("GarlicTransfer Bridge")
            .setContentText("Gerenciando a ponte Fire Stick")
            .setContentIntent(open).setOngoing(true).build()
        ServiceCompat.startForeground(
            this,
            2004,
            notification,
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
    }
    companion object {
        const val ACTION_START = "com.garlictransfer.android.bridge.START"
        const val ACTION_STOP = "com.garlictransfer.android.bridge.STOP"
        private const val CHANNEL = "bridge"
        fun start(context: Context) { val i=Intent(context,BridgeService::class.java).setAction(ACTION_START); if(Build.VERSION.SDK_INT>=26) context.startForegroundService(i) else context.startService(i) }
        fun stop(context: Context) { val i=Intent(context,BridgeService::class.java).setAction(ACTION_STOP); if(Build.VERSION.SDK_INT>=26) context.startForegroundService(i) else context.startService(i) }
    }
}

private class HelperHttpServer(context: Context) : AutoCloseable {
    private val server = ServerSocket()
    private val token = ByteArray(24).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    val url: String get() = "http://127.0.0.1:${server.localPort}/$token"
    private val assetContext = context.applicationContext
    fun start() {
        server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 1)
        Thread({
            try {
                server.accept().use { client ->
                    client.soTimeout = 5000
                    val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII))
                    val request = reader.readLine().orEmpty()
                    while (reader.readLine().orEmpty().isNotEmpty()) { }
                    if (request != "GET /$token HTTP/1.1") return@Thread
                    val output = client.getOutputStream()
                    val asset = assetContext.assets.open("garlic-bridge-armv7")
                    val size = asset.available()
                    output.write("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: $size\r\nConnection: close\r\n\r\n".toByteArray(StandardCharsets.US_ASCII))
                    asset.use { it.copyTo(output) }; output.flush()
                }
            } catch (_: Exception) { }
        }, "garlic-bridge-asset").apply { isDaemon=true; start() }
    }
    override fun close() { runCatching { server.close() } }
}
