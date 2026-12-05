package com.optimo.chat

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Transferencia de archivos dentro de la sesion de [Chat] (mismo TLS, por tanto tambien sin red). Logica pura.
 *
 * Tramas (tipos 0x10..0x16, el resto de [Protocolo] no cambia; id = 8 bytes al azar que pone quien envia):
 *   OFERTA id | tamano u64 | n u16 | nombre UTF-8      (quiere enviarte un archivo)
 *   ACEPTA id | [desde u64 | SHA-256 de lo ya recibido]  (si, empieza; con "desde" > 0 es una reanudacion)
 *   RECHAZA id | motivo u8
 *   DATOS id | desplazamiento u64 | bytes              (estrictamente en orden)
 *   FIN id | SHA-256 de todo el archivo
 *   HECHO id | ok u8                                   (el receptor verifico tamano y hash)
 *   CANCELA id                                         (cualquiera de los dos, en cualquier momento)
 *   REINICIA id                                        (el emisor: lo que tenias no es este archivo, empieza de cero)
 *
 * Reanudacion: si la conexion se corta, el receptor conserva el archivo parcial (clave = nombre + tamano). Al volver a
 * ofrecerse el mismo archivo, el receptor dice cuanto tiene y la huella de ese trozo; el emisor la comprueba contra su
 * archivo y sigue desde ahi, o manda REINICIA si no coincide. El SHA-256 final cubre siempre el archivo entero.
 *
 * Reglas: el receptor SIEMPRE decide (nada se guarda sin aceptar), un archivo entrante y uno saliente a la vez, tope de
 * tamano, nombre limpiado (sin rutas), lo recibido va a un archivo temporal privado de la app y solo se da por bueno si
 * coinciden tamano y SHA-256. Los envios van a ritmo limitado para no disparar el limite de tramas de [Chat].
 */
object ProtocoloArchivos {
    const val T_OFERTA = 0x10
    const val T_ACEPTA = 0x11
    const val T_RECHAZA = 0x12
    const val T_DATOS = 0x13
    const val T_FIN = 0x14
    const val T_HECHO = 0x15
    const val T_CANCELA = 0x16
    const val T_REINICIA = 0x17

    const val RECHAZO_USUARIO = 0
    const val RECHAZO_TAMANO = 1
    const val RECHAZO_OCUPADO = 2
    const val RECHAZO_INVALIDO = 3
    const val RECHAZO_ESPACIO = 4

    /** Margen de disco libre que se deja al recibir. */
    const val MARGEN_DISCO = 16L * 1024 * 1024

    const val TAM_ID = 8
    /** Limite por defecto; se puede cambiar en ajustes ([Archivos.maxTamano]). */
    const val MAX_TAMANO = 200L * 1024 * 1024
    const val TROZO = 32 * 1024
    const val MAX_NOMBRE = 120

    /** Ultimo componente de ruta, sin caracteres de control ni los que algunos sistemas de archivos prohiben. */
    fun limpiarNombre(bruto: String): String {
        var n = bruto.substringAfterLast('/').substringAfterLast('\\')
        n = n.filter { it.code >= 32 && it !in ":*?\"<>|" }.trim().trim('.')
        if (n.length > MAX_NOMBRE) {
            val punto = n.lastIndexOf('.')
            val ext = if (punto >= 0 && n.length - punto <= 12) n.substring(punto) else ""
            n = n.take(MAX_NOMBRE - ext.length) + ext
        }
        return n.ifEmpty { "archivo" }
    }
}

/** [yaRecibido] > 0 si hay un parcial de este mismo nombre y tamano que se reanudara al aceptar. */
class OfertaArchivo(val id: String, val nombre: String, val tamano: Long, val yaRecibido: Long = 0)
class ProgresoArchivo(val id: String, val nombre: String, val hecho: Long, val total: Long, val saliente: Boolean)

/** [archivo] solo existe si el archivo recibido es correcto: lo gestiona (guardar y borrar) quien lo recibe. */
class ResultadoArchivo(
    val id: String, val nombre: String, val saliente: Boolean, val ok: Boolean, val motivo: String, val archivo: File?
)

class Archivos(
    private val carpeta: File,
    private val alOferta: (OfertaArchivo) -> Unit = {},
    private val alProgreso: (ProgresoArchivo) -> Unit = {},
    private val alTerminar: (ResultadoArchivo) -> Unit = {},
    private val tamTrozo: Int = ProtocoloArchivos.TROZO,
    private val ritmoMs: Long = 15,
    private val plazoRespuestaMs: Long = 120_000,
    private val plazoHechoMs: Long = 60_000,
    maxTamano: Long = ProtocoloArchivos.MAX_TAMANO,
    /** Bytes libres para guardar lo que llegue. */
    private val espacioLibre: () -> Long = { carpeta.usableSpace }
) {
    /** Tamano maximo que se envia o se acepta. Editable en cualquier momento (afecta a las ofertas siguientes). */
    @Volatile var maxTamano: Long = maxTamano
    private class Entrante(val id: String, val nombre: String, val tamano: Long) {
        var salida: OutputStream? = null
        var archivoParte: File? = null
        var aceptado = false
        var recibido = 0L
        var resumen: MessageDigest = MessageDigest.getInstance("SHA-256")
        var ultimoAviso = 0L
    }

    private class Saliente(val id: String, val nombre: String, val tamano: Long) {
        @Volatile var decision = 0 // 0 pendiente, 1 aceptado, 2 rechazado
        @Volatile var cancelado = false
        @Volatile var ok = false
        @Volatile var desde = 0L
        @Volatile var hashPrefijo: ByteArray? = null
        val respondido = CountDownLatch(1)
        val hecho = CountDownLatch(1)
    }

    private val azar = SecureRandom()
    private val candado = Any()
    @Volatile private var escritor: ((Int, ByteArray) -> Unit)? = null
    private var entrante: Entrante? = null
    private var saliente: Saliente? = null

    fun hayEnCurso(): Boolean = synchronized(candado) { entrante != null || saliente != null }

    // ---- Ciclo de vida (lo llama Chat) ----

    fun sesionIniciada(escribir: (Int, ByteArray) -> Unit) {
        carpeta.mkdirs()
        escritor = escribir
    }

    /** La sesion se cae: todo lo que estaba a medias se descarta (los archivos parciales se borran). */
    fun sesionTerminada() {
        escritor = null
        val e: Entrante?; val s: Saliente?
        synchronized(candado) { e = entrante; s = saliente; entrante = null; saliente = null }
        if (e != null) { conservar(e); alTerminar(ResultadoArchivo(e.id, e.nombre, false, false, "se cortó la conexión (lo recibido se conserva para reanudar)", null)) }
        if (s != null) { s.cancelado = true; s.respondido.countDown(); s.hecho.countDown() }
    }

    // ---- API para la interfaz ----

    /**
     * Ofrece un archivo al contacto. [abrir] da el flujo de lectura (se llama en un hilo propio). Lanza
     * IllegalStateException si no hay sesion o ya hay un envio, e IllegalArgumentException si el tamano no es valido.
     */
    fun enviar(nombre: String, tamano: Long, abrir: () -> InputStream): String {
        require(tamano in 1..maxTamano) { "El archivo debe pesar entre 1 byte y ${maxTamano / (1024 * 1024)} MB" }
        val esc = escritor ?: throw IllegalStateException("Sin conexión con el contacto")
        val idB = ByteArray(ProtocoloArchivos.TAM_ID).also { azar.nextBytes(it) }
        val id = hex(idB)
        val limpio = ProtocoloArchivos.limpiarNombre(nombre)
        val s = Saliente(id, limpio, tamano)
        synchronized(candado) {
            if (saliente != null) throw IllegalStateException("Ya hay un archivo enviándose")
            saliente = s
        }
        val nb = limpio.toByteArray(Charsets.UTF_8)
        try {
            esc(ProtocoloArchivos.T_OFERTA, ByteBuffer.allocate(8 + 8 + 2 + nb.size).put(idB).putLong(tamano).putShort(nb.size.toShort()).put(nb).array())
        } catch (e: IOException) {
            synchronized(candado) { if (saliente === s) saliente = null }
            throw IllegalStateException("Sin conexión con el contacto")
        }
        Thread({ enviarDatos(s, idB, abrir) }, "archivo-envio").apply { isDaemon = true; start() }
        return id
    }

    /** Respuesta del usuario a [alOferta]. Si hay un parcial del mismo archivo, se reanuda. */
    fun responder(id: String, aceptar: Boolean) {
        val e: Entrante
        synchronized(candado) { e = entrante?.takeIf { it.id == id && !it.aceptado } ?: return }
        val idB = unhex(id)
        val parte = File(carpeta, "${clave(e.nombre, e.tamano)}.parte")
        if (!aceptar) {
            synchronized(candado) { if (entrante === e) entrante = null }
            parte.delete() // un «no» explicito tambien borra lo que hubiera a medias
            enviarTrama(ProtocoloArchivos.T_RECHAZA, idB + byteArrayOf(ProtocoloArchivos.RECHAZO_USUARIO.toByte()))
            return
        }
        var desde = 0L
        var hashPrefijo: ByteArray? = null
        val md = MessageDigest.getInstance("SHA-256")
        try {
            if (parte.isFile && parte.length() in 1 until e.tamano) {
                try {
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    parte.inputStream().use { ent ->
                        while (true) { val k = ent.read(buf); if (k < 0) break; md.update(buf, 0, k); total += k }
                    }
                    desde = total
                    hashPrefijo = (md.clone() as MessageDigest).digest()
                } catch (_: IOException) { desde = 0; md.reset(); parte.delete() }
            }
            e.resumen = md
            e.archivoParte = parte
            e.recibido = desde
            e.salida = java.io.FileOutputStream(parte, desde > 0).buffered()
            e.aceptado = true
        } catch (ex: IOException) {
            synchronized(candado) { if (entrante === e) entrante = null }
            enviarTrama(ProtocoloArchivos.T_CANCELA, idB)
            alTerminar(ResultadoArchivo(id, e.nombre, false, false, "no se pudo guardar en el móvil", null))
            return
        }
        val carga = if (desde > 0 && hashPrefijo != null) idB + ByteBuffer.allocate(8).putLong(desde).array() + hashPrefijo else idB
        enviarTrama(ProtocoloArchivos.T_ACEPTA, carga)
    }

    /** Cancela el archivo [id] (entrante o saliente) y avisa al otro. */
    fun cancelar(id: String) {
        val idB = unhex(id)
        var e: Entrante? = null
        var s: Saliente? = null
        synchronized(candado) {
            if (entrante?.id == id) { e = entrante; entrante = null }
            if (saliente?.id == id) s = saliente
        }
        e?.let {
            descartar(it); enviarTrama(ProtocoloArchivos.T_CANCELA, idB)
            alTerminar(ResultadoArchivo(id, it.nombre, false, false, "cancelado", null))
        }
        s?.let { it.cancelado = true; it.respondido.countDown(); it.hecho.countDown() }
    }

    // ---- Tramas recibidas (lo llama Chat) ----

    /** True si el tipo es de archivos (aunque se ignore). Una trama mal formada se descarta sin tumbar la sesion. */
    fun recibir(tipo: Int, carga: ByteArray): Boolean {
        if (tipo < ProtocoloArchivos.T_OFERTA || tipo > ProtocoloArchivos.T_REINICIA) return false
        if (carga.size < ProtocoloArchivos.TAM_ID) return true
        val idB = carga.copyOf(ProtocoloArchivos.TAM_ID)
        val id = hex(idB)
        try {
            when (tipo) {
                ProtocoloArchivos.T_OFERTA -> ofertaRecibida(id, idB, carga)
                ProtocoloArchivos.T_ACEPTA -> synchronized(candado) { saliente?.takeIf { it.id == id } }?.let {
                    if (carga.size >= 48) { it.desde = ByteBuffer.wrap(carga, 8, 8).long; it.hashPrefijo = carga.copyOfRange(16, 48) }
                    it.decision = 1; it.respondido.countDown()
                }
                ProtocoloArchivos.T_REINICIA -> reiniciarEntrante(id)
                ProtocoloArchivos.T_RECHAZA -> synchronized(candado) { saliente?.takeIf { it.id == id } }?.let { it.decision = 2; it.respondido.countDown() }
                ProtocoloArchivos.T_DATOS -> datosRecibidos(id, idB, carga)
                ProtocoloArchivos.T_FIN -> finRecibido(id, idB, carga)
                ProtocoloArchivos.T_HECHO -> synchronized(candado) { saliente?.takeIf { it.id == id } }?.let { it.ok = carga.size >= 9 && carga[8].toInt() == 1; it.hecho.countDown() }
                ProtocoloArchivos.T_CANCELA -> canceladoPorElOtro(id)
            }
        } catch (_: RuntimeException) {
            // Trama con campos absurdos: se ignora.
        }
        return true
    }

    private fun ofertaRecibida(id: String, idB: ByteArray, carga: ByteArray) {
        if (carga.size < 18) return
        val b = ByteBuffer.wrap(carga, 8, carga.size - 8)
        val tam = b.long
        val n = b.short.toInt() and 0xFFFF
        if (n > b.remaining() || n > 512) { enviarTrama(ProtocoloArchivos.T_RECHAZA, idB + byteArrayOf(ProtocoloArchivos.RECHAZO_INVALIDO.toByte())); return }
        val nombre = ProtocoloArchivos.limpiarNombre(String(carga, 18, n, Charsets.UTF_8))
        if (tam < 1 || tam > maxTamano) { enviarTrama(ProtocoloArchivos.T_RECHAZA, idB + byteArrayOf(ProtocoloArchivos.RECHAZO_TAMANO.toByte())); return }
        val parcial = File(carpeta, "${clave(nombre, tam)}.parte")
        val previo = if (parcial.isFile && parcial.length() in 1 until tam) parcial.length() else 0L
        if (espacioLibre() < tam - previo + ProtocoloArchivos.MARGEN_DISCO) {
            enviarTrama(ProtocoloArchivos.T_RECHAZA, idB + byteArrayOf(ProtocoloArchivos.RECHAZO_ESPACIO.toByte())); return
        }
        val e = Entrante(id, nombre, tam)
        synchronized(candado) {
            if (entrante != null) {
                enviarTrama(ProtocoloArchivos.T_RECHAZA, idB + byteArrayOf(ProtocoloArchivos.RECHAZO_OCUPADO.toByte()))
                return
            }
            entrante = e
        }
        alOferta(OfertaArchivo(id, nombre, tam, previo))
    }

    private fun datosRecibidos(id: String, idB: ByteArray, carga: ByteArray) {
        val e = synchronized(candado) { entrante?.takeIf { it.id == id && it.aceptado } } ?: return
        if (carga.size < 16) { abortarEntrante(e, idB, "datos inválidos"); return }
        val desp = ByteBuffer.wrap(carga, 8, 8).long
        val n = carga.size - 16
        if (desp != e.recibido || e.recibido + n > e.tamano) { abortarEntrante(e, idB, "datos fuera de orden o de más"); return }
        try {
            e.salida!!.write(carga, 16, n)
        } catch (ex: IOException) { abortarEntrante(e, idB, "no se pudo escribir en el móvil"); return }
        e.resumen.update(carga, 16, n)
        e.recibido += n
        val ahora = System.currentTimeMillis()
        if (ahora - e.ultimoAviso > 250 || e.recibido == e.tamano) {
            e.ultimoAviso = ahora
            alProgreso(ProgresoArchivo(id, e.nombre, e.recibido, e.tamano, false))
        }
    }

    private fun finRecibido(id: String, idB: ByteArray, carga: ByteArray) {
        val e = synchronized(candado) { entrante?.takeIf { it.id == id && it.aceptado } } ?: return
        synchronized(candado) { entrante = null }
        val hashOk = carga.size >= 40 && MessageDigest.isEqual(e.resumen.digest(), carga.copyOfRange(8, 40))
        val completo = e.recibido == e.tamano
        try { e.salida?.close() } catch (_: IOException) {}
        if (!hashOk || !completo) {
            e.archivoParte?.delete()
            enviarTrama(ProtocoloArchivos.T_HECHO, idB + byteArrayOf(0))
            alTerminar(ResultadoArchivo(id, e.nombre, false, false, if (!completo) "llegó incompleto" else "no coincide la huella (SHA-256)", null))
            return
        }
        val final = File(carpeta, "$id-${e.nombre}")
        val ok = e.archivoParte!!.renameTo(final)
        enviarTrama(ProtocoloArchivos.T_HECHO, idB + byteArrayOf(if (ok) 1 else 0))
        alTerminar(
            if (ok) ResultadoArchivo(id, e.nombre, false, true, "recibido", final)
            else ResultadoArchivo(id, e.nombre, false, false, "no se pudo guardar en el móvil", null)
        )
    }

    private fun reiniciarEntrante(id: String) {
        val e = synchronized(candado) { entrante?.takeIf { it.id == id && it.aceptado } } ?: return
        try {
            e.salida?.close()
            e.salida = java.io.FileOutputStream(e.archivoParte!!, false).buffered()
            e.resumen = MessageDigest.getInstance("SHA-256")
            e.recibido = 0
        } catch (ex: IOException) { abortarEntrante(e, unhex(id), "no se pudo reiniciar el archivo") }
    }

    private fun canceladoPorElOtro(id: String) {
        var e: Entrante? = null
        var s: Saliente? = null
        synchronized(candado) {
            if (entrante?.id == id) { e = entrante; entrante = null }
            if (saliente?.id == id) s = saliente
        }
        e?.let { conservar(it); alTerminar(ResultadoArchivo(id, it.nombre, false, false, "cancelado por el contacto (lo recibido se conserva)", null)) }
        s?.let { it.cancelado = true; it.respondido.countDown(); it.hecho.countDown() }
    }

    private fun abortarEntrante(e: Entrante, idB: ByteArray, motivo: String) {
        synchronized(candado) { if (entrante === e) entrante = null }
        descartar(e)
        enviarTrama(ProtocoloArchivos.T_CANCELA, idB)
        alTerminar(ResultadoArchivo(e.id, e.nombre, false, false, motivo, null))
    }

    // ---- Envio ----

    private fun enviarDatos(s: Saliente, idB: ByteArray, abrir: () -> InputStream) {
        fun fin(ok: Boolean, motivo: String) {
            synchronized(candado) { if (saliente === s) saliente = null }
            alTerminar(ResultadoArchivo(s.id, s.nombre, true, ok, motivo, null))
        }
        if (!s.respondido.await(plazoRespuestaMs, TimeUnit.MILLISECONDS) && s.decision == 0) {
            enviarTrama(ProtocoloArchivos.T_CANCELA, idB); fin(false, "el contacto no respondió"); return
        }
        if (s.cancelado) { fin(false, "se cortó la conexión o se canceló"); return }
        if (s.decision != 1) { fin(false, "el contacto lo rechazó"); return }
        var md = MessageDigest.getInstance("SHA-256")
        var enviado = 0L
        var ultimoAviso = 0L
        var ent: InputStream? = null
        try {
            ent = abrir()
            val buf = ByteArray(tamTrozo)
            if (s.desde > 0) {
                // Reanudacion: el receptor dice cuanto tiene y su huella; se comprueba contra nuestro archivo.
                var leido = 0L
                while (leido < s.desde) {
                    val k = ent.read(buf, 0, minOf(buf.size.toLong(), s.desde - leido).toInt())
                    if (k < 0) break
                    md.update(buf, 0, k); leido += k
                }
                val coincide = leido == s.desde && s.desde < s.tamano && s.hashPrefijo != null &&
                    MessageDigest.isEqual((md.clone() as MessageDigest).digest(), s.hashPrefijo)
                if (coincide) enviado = s.desde
                else {
                    try { ent.close() } catch (_: IOException) {}
                    escribirOLanzar(ProtocoloArchivos.T_REINICIA, idB)
                    md = MessageDigest.getInstance("SHA-256")
                    ent = abrir()
                }
            }
            while (true) {
                if (s.cancelado) { enviarTrama(ProtocoloArchivos.T_CANCELA, idB); fin(false, "cancelado"); return }
                var n = 0
                while (n < buf.size) { val k = ent.read(buf, n, buf.size - n); if (k < 0) break; n += k }
                if (n == 0) break
                if (enviado + n > s.tamano) { enviarTrama(ProtocoloArchivos.T_CANCELA, idB); fin(false, "el archivo cambió mientras se enviaba"); return }
                md.update(buf, 0, n)
                val trama = ByteBuffer.allocate(16 + n).put(idB).putLong(enviado).put(buf, 0, n).array()
                escribirOLanzar(ProtocoloArchivos.T_DATOS, trama)
                enviado += n
                val ahora = System.currentTimeMillis()
                if (ahora - ultimoAviso > 250) { ultimoAviso = ahora; alProgreso(ProgresoArchivo(s.id, s.nombre, enviado, s.tamano, true)) }
                if (ritmoMs > 0) Thread.sleep(ritmoMs)
                if (n < buf.size) break
            }
        } catch (e: IOException) {
            fin(false, "error al enviar: ${e.message}"); return
        } catch (e: InterruptedException) {
            fin(false, "interrumpido"); return
        } catch (e: RuntimeException) {
            fin(false, "no se pudo leer el archivo"); return
        } finally {
            try { ent?.close() } catch (_: IOException) {}
        }
        if (enviado != s.tamano) { enviarTrama(ProtocoloArchivos.T_CANCELA, idB); fin(false, "el archivo cambió mientras se enviaba"); return }
        alProgreso(ProgresoArchivo(s.id, s.nombre, enviado, s.tamano, true))
        try { escribirOLanzar(ProtocoloArchivos.T_FIN, idB + md.digest()) } catch (e: IOException) { fin(false, "error al enviar: ${e.message}"); return }
        if (!s.hecho.await(plazoHechoMs, TimeUnit.MILLISECONDS) || s.cancelado) { fin(false, "el contacto no confirmó la recepción"); return }
        fin(s.ok, if (s.ok) "enviado" else "el contacto lo recibió dañado")
    }

    /** Borra los parciales sin tocar desde hace mas de [edadMaxMs] (o todos con 0). */
    fun limpiarCaducados(edadMaxMs: Long) {
        val ahora = System.currentTimeMillis()
        carpeta.listFiles().orEmpty().forEach { f ->
            if (f.name.endsWith(".parte") && ahora - f.lastModified() >= edadMaxMs) f.delete()
        }
    }

    // ---- Utilidades ----

    /** Cierra (vaciando a disco) y deja el parcial para reanudar. */
    private fun conservar(e: Entrante) {
        try { e.salida?.close() } catch (_: IOException) {}
    }

    /** Identifica un archivo parcial: mismo nombre y tamano. */
    private fun clave(nombre: String, tamano: Long): String =
        MessageDigest.getInstance("SHA-256").digest("$nombre\u0000$tamano".toByteArray(Charsets.UTF_8)).copyOf(8).joinToString("") { "%02x".format(it) }

    private fun descartar(e: Entrante) {
        try { e.salida?.close() } catch (_: IOException) {}
        e.archivoParte?.delete()
    }

    private fun escribirOLanzar(tipo: Int, carga: ByteArray) {
        val esc = escritor ?: throw IOException("sin conexión")
        esc(tipo, carga)
    }

    private fun enviarTrama(tipo: Int, carga: ByteArray) {
        try { escritor?.invoke(tipo, carga) } catch (_: IOException) {}
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
