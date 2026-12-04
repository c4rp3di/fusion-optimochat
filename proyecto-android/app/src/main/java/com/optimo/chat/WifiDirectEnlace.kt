package com.optimo.chat

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

/** Canal sobre un socket TCP (el del grupo Wi-Fi Direct). */
class CanalSocket(private val socket: Socket) : Canal {
    private val entrada = socket.getInputStream()
    private val salida = socket.getOutputStream()
    private val lockEscritura = Any()

    override fun leer(b: ByteArray, desde: Int, largo: Int): Int {
        val n = entrada.read(b, desde, largo)
        return if (n < 0) -1 else n
    }

    override fun escribir(b: ByteArray, desde: Int, largo: Int) {
        synchronized(lockEscritura) { salida.write(b, desde, largo); salida.flush() }
    }

    override fun cerrar() { try { socket.close() } catch (_: Exception) {} }
}

/**
 * Enlace Wi-Fi Direct: rapido (como un Wi-Fi local) y sin router ni datos, a decenas de metros. Cada movil registra
 * un servicio DNS-SD cuyo nombre de instancia sale del secreto del contacto y busca el del otro, asi solo se conecta
 * con ese contacto. Despues forma un grupo (el servidor TLS pide ser propietario del grupo) y se abre un socket TCP
 * entre ambos; encima va TLS con huellas fijadas.
 *
 * Aviso para el usuario: Android puede mostrar un aviso de "invitacion para conectar" en uno de los moviles; hay que
 * aceptarlo. Mientras dura el grupo, el Wi-Fi normal de ese movil puede desconectarse. Sin compilar.
 * Permisos: API 33+ NEARBY_WIFI_DEVICES; antes, ubicacion (y la ubicacion del sistema activada).
 */
@SuppressLint("MissingPermission")
class WifiDirectEnlace(private val ctx: Context, secreto: ByteArray) : EnlaceOffline {

    companion object { const val PUERTO = 47476 }

    private val instancia = Etiquetas.instanciaWifi(secreto)
    private val manager = ctx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
    private var canalP2p: WifiP2pManager.Channel? = null
    private var receptor: BroadcastReceiver? = null
    @Volatile private var cerrado = false
    @Volatile private var canal: Canal? = null
    @Volatile private var servidorTcp: ServerSocket? = null

    private val par = AtomicReference<WifiP2pDevice?>(null)
    private val infoGrupo = AtomicReference<WifiP2pInfo?>(null)
    @Volatile private var errorP2p: String? = null

    override fun abrir(plazoMs: Long, servidor: Boolean, cancelar: () -> Boolean): Canal? {
        val m = manager ?: throw IOException("Este movil no tiene Wi-Fi Direct")
        val c = m.initialize(ctx, ctx.mainLooper, null) ?: throw IOException("Wi-Fi Direct no disponible")
        canalP2p = c

        val r = object : BroadcastReceiver() {
            override fun onReceive(contexto: Context, i: Intent) {
                if (i.action == WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) {
                    m.requestConnectionInfo(c) { info -> if (info != null && info.groupFormed) infoGrupo.set(info) }
                }
            }
        }
        receptor = r
        ctx.registerReceiver(r, IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION))

        // Empezar limpio: grupo, servicios y peticiones anteriores (los resultados no importan).
        val ignorar = object : WifiP2pManager.ActionListener { override fun onSuccess() {}; override fun onFailure(reason: Int) {} }
        m.removeGroup(c, ignorar)
        m.clearLocalServices(c, ignorar)
        m.clearServiceRequests(c, ignorar)

        // Anunciar nuestro servicio.
        val info = WifiP2pDnsSdServiceInfo.newInstance(instancia, "_optimochat._tcp", HashMap<String, String>())
        m.addLocalService(c, info, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {}
            override fun onFailure(reason: Int) { errorP2p = "no se pudo registrar el servicio ($reason)" }
        })

        // Buscar el servicio del contacto.
        m.setDnsSdResponseListeners(c,
            { nombre, _, dispositivo -> if (nombre == instancia && dispositivo != null) par.compareAndSet(null, dispositivo) },
            { _, _, _ -> })
        m.addServiceRequest(c, WifiP2pDnsSdServiceRequest.newInstance(), ignorar)

        val fin = System.currentTimeMillis() + plazoMs
        var ultimaBusqueda = 0L
        var conectando = false
        while (infoGrupo.get() == null) {
            if (cancelar() || cerrado || System.currentTimeMillis() > fin) { cerrarTodo(); return null }
            errorP2p?.let { cerrarTodo(); throw IOException(it) }
            val ahora = System.currentTimeMillis()
            if (par.get() == null && ahora - ultimaBusqueda > 8000) {
                ultimaBusqueda = ahora
                m.discoverServices(c, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {}
                    override fun onFailure(reason: Int) { if (reason == WifiP2pManager.P2P_UNSUPPORTED) errorP2p = "Wi-Fi Direct no esta soportado" }
                })
            }
            val p = par.get()
            if (p != null && !conectando) {
                conectando = true
                val cfg = WifiP2pConfig().apply {
                    deviceAddress = p.deviceAddress
                    groupOwnerIntent = if (servidor) 15 else 0
                }
                m.connect(c, cfg, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {}
                    override fun onFailure(reason: Int) { conectando = false } // se reintenta en la vuelta siguiente
                })
            }
            Thread.sleep(200)
        }

        val g = infoGrupo.get()!!
        val socket: Socket = try {
            if (g.isGroupOwner) {
                val ss = ServerSocket(PUERTO)
                servidorTcp = ss
                ss.soTimeout = (fin - System.currentTimeMillis()).coerceIn(5_000, 60_000).toInt()
                ss.accept().also { try { ss.close() } catch (_: Exception) {} }
            } else {
                conectarConReintentos(InetSocketAddress(g.groupOwnerAddress, PUERTO), 20_000)
            }
        } catch (e: IOException) {
            cerrarTodo()
            throw IOException("grupo Wi-Fi Direct formado pero sin socket (${e.message})")
        }
        socket.tcpNoDelay = true
        val cs = CanalSocket(socket)
        canal = cs
        return cs
    }

    /** El propietario del grupo puede tardar en abrir su socket tras formarse el grupo. */
    private fun conectarConReintentos(dir: InetSocketAddress, plazoMs: Long): Socket {
        val fin = System.currentTimeMillis() + plazoMs
        var ultimo: IOException? = null
        while (System.currentTimeMillis() < fin && !cerrado) {
            val s = Socket()
            try { s.connect(dir, 3000); return s } catch (e: IOException) { ultimo = e; try { s.close() } catch (_: Exception) {}; Thread.sleep(500) }
        }
        throw ultimo ?: IOException("cancelado")
    }

    private fun cerrarTodo() {
        cerrado = true
        try { canal?.cerrar() } catch (_: Exception) {}
        try { servidorTcp?.close() } catch (_: Exception) {}
        val m = manager
        val c = canalP2p
        if (m != null && c != null) {
            val ignorar = object : WifiP2pManager.ActionListener { override fun onSuccess() {}; override fun onFailure(reason: Int) {} }
            try { m.removeGroup(c, ignorar) } catch (_: Exception) {}
            try { m.clearLocalServices(c, ignorar) } catch (_: Exception) {}
            try { m.clearServiceRequests(c, ignorar) } catch (_: Exception) {}
        }
        try { receptor?.let { ctx.unregisterReceiver(it) } } catch (_: Exception) {}
        receptor = null
    }

    override fun cerrar() { cerrarTodo() }
}
