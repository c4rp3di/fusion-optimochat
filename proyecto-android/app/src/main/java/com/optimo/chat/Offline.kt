package com.optimo.chat

import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext

/**
 * Comunicacion SIN red de datos ni router: Bluetooth LE o Wi-Fi Direct entre dos moviles cercanos. Esta parte es
 * logica pura (se prueba en la JVM); el hardware esta en BleEnlace y WifiDirectEnlace (solo Android).
 *
 * Seguridad: lo que viaja es el mismo TLS con huellas fijadas que por Internet. Las etiquetas de descubrimiento se
 * derivan del secreto del contacto, asi que solo ese contacto reconoce el anuncio, y quien observa no puede enlazar
 * un anuncio con otro (no llevan nombre ni huella).
 */
object Etiquetas {
    private fun hmac(secreto: ByteArray, texto: String): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(secreto, "HmacSHA256"))
        return m.doFinal(texto.toByteArray(Charsets.UTF_8))
    }

    /** UUID de 128 bits del servicio BLE de este contacto. */
    fun uuidBle(secreto: ByteArray): String {
        val h = hmac(secreto, "optimochat-ble-v1")
        val hex = h.copyOf(16).joinToString("") { "%02x".format(it) }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20, 32)}"
    }

    /** Nombre de instancia del servicio Wi-Fi Direct (DNS-SD) de este contacto: 12 hex. */
    fun instanciaWifi(secreto: ByteArray): String =
        hmac(secreto, "optimochat-p2p-v1").copyOf(6).joinToString("") { "%02x".format(it) }
}

/**
 * Flujo de bytes sobre paquetes de tamano limitado (las escrituras/notificaciones BLE). [enviarPaquete] debe bloquear
 * hasta que el paquete salga (control de flujo) y lanzar IOException si falla. Los paquetes recibidos se entregan con
 * [recibirPaquete]; el orden lo garantiza el enlace. Seguro con una lectura y una escritura simultaneas.
 */
class CanalPaquetes(
    private val tamanoPaquete: () -> Int,
    /** Tope de bytes recibidos y aun sin leer: un par que inunda sin que nadie lea no agota la memoria. */
    private val maxPendiente: Int = 1 shl 20,
    /** Va la ultima para poder pasarla como lambda final. */
    private val enviarPaquete: (ByteArray) -> Unit
) : Canal {
    private val entrada = LinkedBlockingQueue<ByteArray>()
    private val pendiente = java.util.concurrent.atomic.AtomicInteger(0)
    private val FIN = ByteArray(0)
    private var actual: ByteArray? = null
    private var pos = 0
    @Volatile private var cerrado = false
    @Volatile private var finRemoto = false
    private val lockEscritura = Any()

    /** Lo llama el enlace al recibir un paquete. Si la cola se desborda el canal se cierra (par que no lee). */
    fun recibirPaquete(datos: ByteArray) {
        if (cerrado || datos.isEmpty()) return
        if (pendiente.addAndGet(datos.size) > maxPendiente) { cerrar(); return }
        entrada.offer(datos)
    }

    /** El enlace se ha perdido: la lectura termina con -1 cuando se vacie lo ya recibido. */
    fun finRemoto() {
        finRemoto = true
        entrada.offer(FIN)
    }

    override fun leer(b: ByteArray, desde: Int, largo: Int): Int {
        if (largo == 0) return 0
        while (true) {
            val a = actual
            if (a != null && pos < a.size) {
                val n = minOf(largo, a.size - pos)
                System.arraycopy(a, pos, b, desde, n)
                pos += n
                return n
            }
            if (cerrado) throw IOException("canal cerrado")
            val sig = entrada.poll(500, TimeUnit.MILLISECONDS) ?: continue
            if (sig === FIN) {
                if (cerrado) throw IOException("canal cerrado")
                entrada.offer(FIN); return -1
            }
            pendiente.addAndGet(-sig.size)
            actual = sig; pos = 0
        }
    }

    override fun escribir(b: ByteArray, desde: Int, largo: Int) {
        synchronized(lockEscritura) {
            var o = desde
            val fin = desde + largo
            while (o < fin) {
                if (cerrado || finRemoto) throw IOException("canal cerrado")
                val n = minOf(maxOf(1, tamanoPaquete()), fin - o)
                enviarPaquete(b.copyOfRange(o, o + n))
                o += n
            }
        }
    }

    override fun cerrar() {
        cerrado = true
        entrada.offer(FIN)
    }
}

/** Enlace fisico offline. Lo implementan BleEnlace y WifiDirectEnlace (y un doble en las pruebas). */
interface EnlaceOffline {
    /**
     * Busca al contacto y devuelve un canal de bytes, o null si no aparece en [plazoMs] o se cancela. [servidor] es
     * quien tiene la huella menor (en BLE hace de periferico: anuncia; el otro escanea).
     */
    fun abrir(plazoMs: Long, servidor: Boolean, cancelar: () -> Boolean): Canal?

    fun cerrar()
}

/** Una sesion de chat por un [EnlaceOffline]: enlace -> TLS con huella fijada (con plazo) -> [Chat.atender]. */
object SesionOffline {
    fun ejecutar(
        enlace: EnlaceOffline,
        chat: Chat,
        contexto: SSLContext,
        miHuella: ByteArray,
        huellaPar: ByteArray,
        plazoEnlaceMs: Long = 90_000,
        plazoTlsMs: Long = 30_000,
        protocolos: Array<String>? = null,
        alEstado: (String) -> Unit = {},
        cancelar: () -> Boolean = { false }
    ): String {
        if (miHuella.contentEquals(huellaPar)) return "no se puede conectar consigo mismo"
        val servidor = GestorConexion.menor(miHuella, huellaPar)
        alEstado(if (servidor) "Esperando al contacto (cerca de ti)" else "Buscando al contacto cercano")
        val canal = try { enlace.abrir(plazoEnlaceMs, servidor, cancelar) } catch (e: Exception) {
            return "no se pudo abrir el enlace (${e.javaClass.simpleName}: ${e.message})"
        }
        if (canal == null) return if (cancelar()) "cancelado" else "no se encontro al contacto"
        try {
            alEstado("Contacto cerca; negociando TLS")
            val tls = TlsCanal(canal, contexto, servidor = servidor, protocolos = protocolos)
            val terminado = AtomicBoolean(false)
            val vencido = AtomicBoolean(false)
            val vigilante = Thread({
                try {
                    Thread.sleep(plazoTlsMs)
                    if (!terminado.get()) { vencido.set(true); tls.cerrar() }
                } catch (_: InterruptedException) {}
            }, "offline-vigilante-tls").apply { isDaemon = true; start() }
            try {
                tls.apretonDeManos()
            } catch (e: Exception) {
                return if (vencido.get()) "TLS sin respuesta" else "TLS rechazado (${e.javaClass.simpleName})"
            } finally {
                terminado.set(true)
                vigilante.interrupt()
            }
            alEstado("Conectado sin red")
            return chat.atender(tls)
        } finally {
            try { canal.cerrar() } catch (_: Exception) {}
            try { enlace.cerrar() } catch (_: Exception) {}
        }
    }
}
