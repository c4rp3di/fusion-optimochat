package com.optimo.chat

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.ConnectivityManager
import android.os.Bundle
import android.text.InputType
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Diagnostico de conectividad en un toque: tipo de red, NAT, CGNAT, si el router deja abrir un puerto (UPnP y NAT-PMP),
 * y sondas directas entre dos moviles para comprobar de verdad que se llega desde fuera. Todo se escribe con las IPs
 * enmascaradas, listo para copiar. Sin compilar.
 */
class DiagnosticoActivity : Activity() {

    companion object { const val PUERTO_PRUEBA = 47477 }

    private lateinit var registro: TextView
    private lateinit var scroll: ScrollView
    private val informe = StringBuilder()
    private val hora = SimpleDateFormat("HH:mm:ss", Locale.US)
    @Volatile private var cancelarEscucha = false
    @Volatile private var ocupado = false
    private var igdAbierto: Igd? = null
    private var puertoAbierto: Int? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val raiz = Ui.raiz(this)
        raiz.addView(Ui.titulo(this, "Diagnóstico de conexión"))
        raiz.addView(Ui.texto(this, "Comprueba tu red, si estás detrás de CGNAT y si el router deja abrir un puerto. Pulsa «Comprobar todo» con Wi‑Fi (casa) y luego con datos."))
        raiz.addView(Ui.boton(this, "Comprobar todo") { enHilo { comprobarTodo() } }, Ui.ancho())
        raiz.addView(Ui.boton(this, "Cerrar el puerto abierto en el router") { enHilo { cerrarPuerto() } }, Ui.ancho())

        val campoPuerto = Ui.campo(this, "Puerto para escuchar (por defecto $PUERTO_PRUEBA)", InputType.TYPE_CLASS_NUMBER)
        raiz.addView(campoPuerto, Ui.ancho())
        raiz.addView(Ui.boton(this, "Escuchar sondas (5 min)") {
            val p = campoPuerto.text.toString().trim().toIntOrNull() ?: PUERTO_PRUEBA
            enHilo { escuchar(p) }
        }, Ui.ancho())
        raiz.addView(Ui.boton(this, "Parar de escuchar") { cancelarEscucha = true }, Ui.ancho())

        val campoDestino = Ui.campo(this, "IP:puerto del otro móvil (ej. 203.0.113.5:$PUERTO_PRUEBA)", InputType.TYPE_CLASS_TEXT)
        raiz.addView(campoDestino, Ui.ancho())
        raiz.addView(Ui.boton(this, "Enviar sonda") { enHilo { enviarSonda(campoDestino.text.toString().trim()) } }, Ui.ancho())
        raiz.addView(Ui.boton(this, "Copiar informe") { copiar() }, Ui.ancho())

        registro = TextView(this).apply { textSize = 12f; typeface = android.graphics.Typeface.MONOSPACE; setTextIsSelectable(true) }
        scroll = ScrollView(this).apply { addView(registro) }
        raiz.addView(scroll, LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(raiz)
    }

    private fun anotar(t: String) {
        val linea = "${hora.format(java.util.Date())} $t"
        synchronized(informe) { informe.append(linea).append('\n') }
        runOnUiThread { if (!isDestroyed) { registro.append(linea + "\n"); scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) } } }
    }

    private fun enHilo(trabajo: () -> Unit) {
        Thread {
            try { trabajo() } catch (e: Exception) { anotar("ERROR ${e.javaClass.simpleName}: ${e.message}") }
        }.start()
    }

    private fun m(ip: InetAddress?) = Informe.enmascarar(ip?.let { InetSocketAddress(it, 0) })

    /** IPv4 local y puerta de enlace de la red activa (solo tienen sentido en Wi-Fi o ethernet). */
    private fun datosDeRed(): Pair<InetAddress?, InetAddress?> {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null to null
        val local = lp.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
        val puerta = lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway
        return local to puerta
    }

    private fun comprobarTodo() {
        if (ocupado) { anotar("Ya hay una comprobación en curso"); return }
        ocupado = true
        try {
            val red = EstadoRed(this).actual
            anotar("Red: $red")
            val (local, puerta) = datosDeRed()
            anotar("IP local ${m(local)}, puerta de enlace ${m(puerta)}")

            // 1. NAT visto desde Internet
            var nat: String? = null
            var ipDht: InetAddress? = null
            val dht = Dht(Demux(DatagramSocket()))
            try {
                val t = SondaNat.clasificar(dht, log = { anotar(it) })
                anotar(t)
                nat = when { t.contains("ESTABLE") -> "estable"; t.contains("simetrico") -> "simetrico"; else -> null }
                ipDht = dht.resolverArranque().asSequence().mapNotNull { dht.buscarNodos(it)?.ip?.address }.firstOrNull()
            } finally { dht.puerto.cerrar() }

            // 2. Router: solo en Wi-Fi o ethernet
            var ipRouter: InetAddress? = null
            var usaUpnp = false
            var usaPmp = false
            var abierto = false
            var motivo: String? = null
            if (red.tipo != "datos" && local != null && puerta != null) {
                anotar("Buscando el router por UPnP…")
                val igd = Upnp.descubrir()
                if (igd != null) {
                    usaUpnp = true
                    val ip = igd.ipExterna()
                    anotar("UPnP: router encontrado; IP externa según el router: ${ip?.let { x -> try { m(InetAddress.getByName(x)) } catch (_: Exception) { "?" } } ?: "no la da"}")
                    ipRouter = ip?.let { try { InetAddress.getByName(it) } catch (_: Exception) { null } }
                    if (ipRouter == null || !Cgnat.noPublica(ipRouter)) {
                        val r = igd.anadirMapeo(PUERTO_PRUEBA, local.hostAddress ?: "", 600)
                        anotar("UPnP: ${r.texto}")
                        abierto = r.exito
                        if (!r.exito) motivo = r.texto
                        if (r.exito) { igdAbierto = igd; puertoAbierto = PUERTO_PRUEBA }
                    }
                } else {
                    anotar("UPnP: ningún router responde")
                    anotar("Probando NAT-PMP…")
                    val gw = InetSocketAddress(puerta, NatPmp.PUERTO)
                    val ip = NatPmp.ipExterna(gw)
                    if (ip != null) {
                        usaPmp = true; ipRouter = ip
                        anotar("NAT-PMP: IP externa según el router: ${m(ip)}")
                        if (!Cgnat.noPublica(ip)) {
                            val p = NatPmp.abrir(gw, PUERTO_PRUEBA, 600)
                            abierto = p != null
                            anotar(if (p != null) "NAT-PMP: puerto UDP abierto (externo $p)" else "NAT-PMP: el router no abrió el puerto")
                            if (p == null) motivo = "NAT-PMP sin respuesta al abrir"
                        }
                    } else anotar("NAT-PMP: sin respuesta")
                }
            } else if (red.tipo == "datos") {
                anotar("Con datos móviles no se prueba el router.")
            }

            // 3. Veredicto
            anotar("— Veredicto —")
            Veredicto.lineas(Veredicto.Datos(red.tipo, ipDht, nat, red.ipv6Global, puerta != null, ipRouter, usaUpnp, usaPmp, abierto, motivo))
                .forEach { anotar(it) }
            if (abierto) anotar("El puerto $PUERTO_PRUEBA/UDP queda abierto 10 minutos. Pulsa «Escuchar sondas» aquí y «Enviar sonda» desde otro móvil con datos (IP pública:$PUERTO_PRUEBA).")
        } finally { ocupado = false }
    }

    private fun cerrarPuerto() {
        val igd = igdAbierto; val p = puertoAbierto
        if (igd == null || p == null) { anotar("No hay ningún puerto abierto por esta pantalla"); return }
        anotar(if (igd.quitarMapeo(p)) "Puerto $p cerrado en el router" else "El router no confirmó el cierre (caduca solo a los 10 minutos)")
        igdAbierto = null; puertoAbierto = null
    }

    private fun escuchar(puerto: Int) {
        cancelarEscucha = false
        anotar("Escuchando sondas en el puerto $puerto/UDP durante 5 minutos…")
        val lista = try {
            SondaDirecta.escuchar(puerto, 5 * 60_000L, { cancelarEscucha || isDestroyed }) { de -> anotar("¡Sonda recibida de ${Informe.enmascarar(de)}! Se le ha respondido.") }
        } catch (e: Exception) { anotar("No se pudo escuchar: ${e.javaClass.simpleName}: ${e.message}"); return }
        anotar(if (lista.isEmpty()) "Fin: no llegó ninguna sonda." else "Fin: llegaron sondas de ${lista.size} origen(es).")
    }

    private fun enviarSonda(texto: String) {
        val partes = texto.split(":")
        val puerto = partes.getOrNull(1)?.toIntOrNull()
        val ip = partes.getOrNull(0)?.trim()
        if (partes.size != 2 || puerto == null || puerto !in 1..65535 || ip.isNullOrEmpty()) { anotar("Escribe IP:puerto, por ejemplo 203.0.113.5:$PUERTO_PRUEBA"); return }
        val dir = try { InetAddress.getByName(ip) } catch (_: Exception) { anotar("IP no válida"); return }
        anotar("Enviando sondas a ${Informe.enmascarar(InetSocketAddress(dir, puerto))} durante 8 s…")
        val ok = SondaDirecta.enviar(InetSocketAddress(dir, puerto), 8000) { isDestroyed }
        anotar(if (ok) "ÉXITO: llegó y volvió el eco. La conexión directa a ese puerto funciona." else "SIN RESPUESTA: el otro móvil no recibió la sonda o no la pudo contestar.")
    }

    private fun copiar() {
        val t = synchronized(informe) { informe.toString() }
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("Diagnostico OptimoChat", t))
        Toast.makeText(this, "Informe copiado", Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        cancelarEscucha = true
        super.onDestroy()
    }
}
