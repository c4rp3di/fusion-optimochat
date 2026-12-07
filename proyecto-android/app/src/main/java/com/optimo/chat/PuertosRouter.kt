package com.optimo.chat

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Socket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.nio.ByteBuffer

/**
 * Comprobaciones de conectividad que no necesitan ningun servidor: CGNAT, abrir un puerto en el router (UPnP y NAT-PMP)
 * y sondas directas entre dos moviles. Logica pura (se prueba en la JVM contra un router falso); lo de Android esta en
 * DiagnosticoActivity.
 */
object Cgnat {
    /** Direcciones que NO son publicas: privadas, compartidas del operador (CGNAT, 100.64/10), locales... */
    fun noPublica(ip: InetAddress): Boolean {
        if (ip.isLoopbackAddress || ip.isLinkLocalAddress || ip.isSiteLocalAddress || ip.isAnyLocalAddress) return true
        val b = ip.address
        if (b.size == 4) {
            val p = b[0].toInt() and 0xFF
            val s = b[1].toInt() and 0xFF
            if (p == 100 && s in 64..127) return true // 100.64.0.0/10: espacio de CGNAT
            if (p == 0 || p >= 224) return true
        }
        return false
    }
}

/**
 * HTTP minimo por socket para hablar con el router de la red local. No se usa HttpURLConnection para que la app siga
 * prohibiendo el trafico HTTP sin cifrar en general (usesCleartextTraffic=false); esto solo va a la IP privada del router.
 */
object HttpLocal {
    const val MAX = 256 * 1024

    class Respuesta(val codigo: Int, val cuerpo: String)

    fun peticion(url: URL, metodo: String, cabeceras: Map<String, String>, cuerpo: ByteArray?, timeoutMs: Int): Respuesta {
        val puerto = if (url.port > 0) url.port else 80
        Socket().use { s ->
            s.soTimeout = timeoutMs
            s.connect(InetSocketAddress(InetAddress.getByName(url.host), puerto), timeoutMs)
            val ruta = (url.path.ifEmpty { "/" }) + (url.query?.let { "?$it" } ?: "")
            val sb = StringBuilder("$metodo $ruta HTTP/1.1\r\nHost: ${url.host}:$puerto\r\nConnection: close\r\n")
            cabeceras.forEach { (k, v) -> sb.append("$k: $v\r\n") }
            if (cuerpo != null) sb.append("Content-Length: ${cuerpo.size}\r\n")
            sb.append("\r\n")
            val o = s.getOutputStream()
            o.write(sb.toString().toByteArray(Charsets.ISO_8859_1)); if (cuerpo != null) o.write(cuerpo); o.flush()
            val bruto = java.io.ByteArrayOutputStream()
            val buf = ByteArray(4096)
            val ent = s.getInputStream()
            while (bruto.size() < MAX) {
                val k = try { ent.read(buf) } catch (_: java.net.SocketTimeoutException) { break }
                if (k < 0) break
                bruto.write(buf, 0, k)
            }
            return interpretar(bruto.toByteArray())
        }
    }

    fun interpretar(b: ByteArray): Respuesta {
        val texto = String(b, Charsets.ISO_8859_1)
        val corte = texto.indexOf("\r\n\r\n")
        if (corte < 0) throw IOException("respuesta HTTP incompleta")
        val cab = texto.substring(0, corte)
        val codigo = cab.lineSequence().first().split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("respuesta HTTP no valida")
        var cuerpo = b.copyOfRange(corte + 4, b.size)
        if (cab.lineSequence().any { it.startsWith("Transfer-Encoding:", true) && it.contains("chunked", true) }) cuerpo = deshacerChunked(cuerpo)
        return Respuesta(codigo, String(cuerpo, Charsets.UTF_8))
    }

    fun deshacerChunked(b: ByteArray): ByteArray {
        val sal = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < b.size) {
            var fin = i
            while (fin + 1 < b.size && !(b[fin] == '\r'.code.toByte() && b[fin + 1] == '\n'.code.toByte())) fin++
            if (fin + 1 >= b.size) break
            val tam = String(b, i, fin - i, Charsets.ISO_8859_1).substringBefore(';').trim().toIntOrNull(16) ?: break
            if (tam == 0) break
            val ini = fin + 2
            if (ini + tam > b.size) { sal.write(b, ini, b.size - ini); break }
            sal.write(b, ini, tam)
            i = ini + tam + 2
        }
        return sal.toByteArray()
    }
}

/** Respuesta de un intento de abrir un puerto. */
class ResultadoPuerto(val exito: Boolean, val texto: String)

/** Router con UPnP (Internet Gateway Device). */
class Igd(val urlControl: URL, val tipoServicio: String, private val timeoutMs: Int) {

    private fun soap(accion: String, cuerpoArgs: String): String {
        val xml = """<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body><u:$accion xmlns:u="$tipoServicio">$cuerpoArgs</u:$accion></s:Body></s:Envelope>"""
        val r = HttpLocal.peticion(
            urlControl, "POST",
            mapOf("Content-Type" to "text/xml; charset=\"utf-8\"", "SOAPAction" to "\"$tipoServicio#$accion\""),
            xml.toByteArray(Charsets.UTF_8), timeoutMs
        )
        if (r.codigo !in 200..299) throw IOException("HTTP ${r.codigo} ${Upnp.etiqueta(r.cuerpo, "errorDescription") ?: Upnp.etiqueta(r.cuerpo, "errorCode") ?: ""}".trim())
        return r.cuerpo
    }

    /** IP externa que el router dice tener (null si no la da). */
    fun ipExterna(): String? = try {
        Upnp.etiqueta(soap("GetExternalIPAddress", ""), "NewExternalIPAddress")?.trim()?.takeIf { it.isNotEmpty() }
    } catch (_: IOException) { null }

    fun anadirMapeo(puerto: Int, ipInterna: String, duracionS: Int, descripcion: String = "OptimoChat"): ResultadoPuerto = try {
        soap(
            "AddPortMapping",
            "<NewRemoteHost></NewRemoteHost><NewExternalPort>$puerto</NewExternalPort><NewProtocol>UDP</NewProtocol>" +
                "<NewInternalPort>$puerto</NewInternalPort><NewInternalClient>$ipInterna</NewInternalClient><NewEnabled>1</NewEnabled>" +
                "<NewPortMappingDescription>$descripcion</NewPortMappingDescription><NewLeaseDuration>$duracionS</NewLeaseDuration>"
        )
        ResultadoPuerto(true, "el router acepto abrir el puerto UDP $puerto")
    } catch (e: IOException) {
        ResultadoPuerto(false, "el router rechazo abrir el puerto: ${e.message}")
    }

    fun quitarMapeo(puerto: Int): Boolean = try {
        soap("DeletePortMapping", "<NewRemoteHost></NewRemoteHost><NewExternalPort>$puerto</NewExternalPort><NewProtocol>UDP</NewProtocol>"); true
    } catch (_: IOException) { false }

    /** El router confirma que el mapeo existe (no prueba que se pueda llegar desde fuera). */
    fun existeMapeo(puerto: Int): Boolean = try {
        soap("GetSpecificPortMappingEntry", "<NewRemoteHost></NewRemoteHost><NewExternalPort>$puerto</NewExternalPort><NewProtocol>UDP</NewProtocol>"); true
    } catch (_: IOException) { false }
}

object Upnp {
    const val SSDP = "239.255.255.250"
    const val SSDP_PUERTO = 1900

    fun etiqueta(xml: String, nombre: String): String? =
        Regex("<(?:[A-Za-z0-9]+:)?$nombre(?:\\s[^>]*)?>([^<]*)</(?:[A-Za-z0-9]+:)?$nombre>", RegexOption.IGNORE_CASE).find(xml)?.groupValues?.get(1)

    /** Cabecera LOCATION de una respuesta SSDP. */
    fun ubicacion(respuesta: String): String? =
        respuesta.lineSequence().firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }?.substringAfter(':')?.trim()

    /** Solo se aceptan routers de la red local por HTTP: una respuesta falsa no puede mandarnos a un sitio de Internet. */
    fun urlLocalValida(url: URL, desde: InetAddress): Boolean {
        if (url.protocol != "http") return false
        val h = try { InetAddress.getByName(url.host) } catch (_: Exception) { return false }
        val local = h.isLoopbackAddress || h.isSiteLocalAddress || h.isLinkLocalAddress
        return local && h == desde
    }

    /** Servicio WANIPConnection / WANPPPConnection de la descripcion del dispositivo y su URL de control. */
    fun servicioWan(descripcion: String, base: URL): Pair<String, URL>? {
        val bloques = Regex("<service>(.*?)</service>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).findAll(descripcion)
        for (b in bloques) {
            val tipo = etiqueta(b.groupValues[1], "serviceType")?.trim() ?: continue
            if (!tipo.contains("WANIPConnection") && !tipo.contains("WANPPPConnection")) continue
            val control = etiqueta(b.groupValues[1], "controlURL")?.trim() ?: continue
            val url = try { URL(base, control) } catch (_: Exception) { continue }
            if (url.host != base.host) continue // el control debe estar en el mismo router
            return tipo to url
        }
        return null
    }

    /**
     * Busca un router con UPnP en la red local. [destino] es la direccion SSDP (cambiable para pruebas). Devuelve null si
     * nadie responde, o la respuesta no es valida.
     */
    fun descubrir(
        destino: InetSocketAddress = InetSocketAddress(SSDP, SSDP_PUERTO),
        esperaMs: Int = 3000
    ): Igd? {
        val peticion = ("M-SEARCH * HTTP/1.1\r\nHOST: $SSDP:$SSDP_PUERTO\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\n" +
            "ST: urn:schemas-upnp-org:device:InternetGatewayDevice:1\r\n\r\n").toByteArray()
        DatagramSocket().use { s ->
            s.soTimeout = 500
            repeat(2) { try { s.send(DatagramPacket(peticion, peticion.size, destino)) } catch (_: IOException) {} }
            val fin = System.currentTimeMillis() + esperaMs
            val buf = ByteArray(2048)
            while (System.currentTimeMillis() < fin) {
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: java.net.SocketTimeoutException) { continue } catch (_: IOException) { return null }
                val texto = String(p.data, 0, p.length, Charsets.UTF_8)
                val loc = ubicacion(texto) ?: continue
                val url = try { URL(loc) } catch (_: Exception) { continue }
                if (!urlLocalValida(url, p.address)) continue
                val desc = try {
                    val r = HttpLocal.peticion(url, "GET", emptyMap(), null, 2000)
                    if (r.codigo != 200) continue
                    r.cuerpo
                } catch (_: IOException) { continue }
                val (tipo, ctl) = servicioWan(desc, url) ?: continue
                return Igd(ctl, tipo, 3000)
            }
        }
        return null
    }
}

/** NAT-PMP (RFC 6886): protocolo sencillo de muchos routers, por UDP al puerto 5351 de la puerta de enlace. */
object NatPmp {
    const val PUERTO = 5351

    fun peticionIp(): ByteArray = byteArrayOf(0, 0)

    fun peticionMapeo(puertoInterno: Int, puertoExterno: Int, duracionS: Int): ByteArray =
        ByteBuffer.allocate(12).put(0).put(1).putShort(0).putShort(puertoInterno.toShort()).putShort(puertoExterno.toShort()).putInt(duracionS).array()

    /** IP externa de una respuesta de tipo 128, o null si no es valida o el router dio un error. */
    fun leerIp(r: ByteArray): InetAddress? {
        if (r.size < 12 || r[0].toInt() != 0 || (r[1].toInt() and 0xFF) != 128) return null
        if (ByteBuffer.wrap(r, 2, 2).short.toInt() != 0) return null
        return InetAddress.getByAddress(r.copyOfRange(8, 12))
    }

    /** Puerto externo concedido por una respuesta de tipo 129, o null. */
    fun leerMapeo(r: ByteArray): Int? {
        if (r.size < 16 || r[0].toInt() != 0 || (r[1].toInt() and 0xFF) != 129) return null
        if (ByteBuffer.wrap(r, 2, 2).short.toInt() != 0) return null
        return ByteBuffer.wrap(r, 10, 2).short.toInt() and 0xFFFF
    }

    private fun preguntar(puerta: InetSocketAddress, datos: ByteArray, esperaMs: Int): ByteArray? {
        DatagramSocket().use { s ->
            s.soTimeout = 400
            val fin = System.currentTimeMillis() + esperaMs
            var envios = 0
            val buf = ByteArray(64)
            while (System.currentTimeMillis() < fin) {
                if (envios < 3) { try { s.send(DatagramPacket(datos, datos.size, puerta)) } catch (_: IOException) { return null }; envios++ }
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: java.net.SocketTimeoutException) { continue } catch (_: IOException) { return null }
                if (p.address == puerta.address) return p.data.copyOf(p.length)
            }
        }
        return null
    }

    fun ipExterna(puerta: InetSocketAddress, esperaMs: Int = 2500): InetAddress? = preguntar(puerta, peticionIp(), esperaMs)?.let { leerIp(it) }

    fun abrir(puerta: InetSocketAddress, puerto: Int, duracionS: Int, esperaMs: Int = 2500): Int? =
        preguntar(puerta, peticionMapeo(puerto, puerto, duracionS), esperaMs)?.let { leerMapeo(it) }
}

/** Sondas directas entre dos moviles: uno escucha en un puerto, el otro le manda paquetes y espera el eco. */
object SondaDirecta {
    private val MAGIA_PETICION = "OCHP".toByteArray()
    private val MAGIA_ECO = "OCHQ".toByteArray()

    /** Escucha [maxMs] y devuelve de quien llegaron sondas (cada una se responde con un eco). */
    fun escuchar(puerto: Int, maxMs: Long, cancelar: () -> Boolean = { false }, alRecibir: (InetSocketAddress) -> Unit = {}): List<InetSocketAddress> {
        val vistos = LinkedHashSet<InetSocketAddress>()
        DatagramSocket(puerto).use { s ->
            s.soTimeout = 300
            val fin = System.currentTimeMillis() + maxMs
            val buf = ByteArray(64)
            while (System.currentTimeMillis() < fin && !cancelar()) {
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: java.net.SocketTimeoutException) { continue } catch (_: IOException) { break }
                if (p.length < 8 || !p.data.copyOf(4).contentEquals(MAGIA_PETICION)) continue
                val eco = MAGIA_ECO + p.data.copyOfRange(4, p.length)
                try { s.send(DatagramPacket(eco, eco.size, p.socketAddress)) } catch (_: IOException) {}
                val de = p.socketAddress as InetSocketAddress
                if (vistos.add(de)) alRecibir(de)
            }
        }
        return vistos.toList()
    }

    /** Manda sondas durante [maxMs]; true si vuelve el eco (el camino funciona en los dos sentidos). */
    fun enviar(destino: InetSocketAddress, maxMs: Long, cancelar: () -> Boolean = { false }): Boolean {
        val nonce = ByteArray(4).also { java.security.SecureRandom().nextBytes(it) }
        val peticion = MAGIA_PETICION + nonce
        DatagramSocket().use { s ->
            s.soTimeout = 300
            val fin = System.currentTimeMillis() + maxMs
            val buf = ByteArray(64)
            while (System.currentTimeMillis() < fin && !cancelar()) {
                try { s.send(DatagramPacket(peticion, peticion.size, destino)) } catch (_: IOException) { return false }
                val p = DatagramPacket(buf, buf.size)
                try { s.receive(p) } catch (_: java.net.SocketTimeoutException) { continue } catch (_: IOException) { return false }
                if (p.length == 8 && p.data.copyOf(4).contentEquals(MAGIA_ECO) && p.data.copyOfRange(4, 8).contentEquals(nonce)) return true
            }
        }
        return false
    }
}

/** Convierte lo medido en un veredicto en lenguaje llano. Logica pura. */
object Veredicto {
    class Datos(
        val tipoRed: String,               // "Wi-Fi", "datos", ...
        val ipExternaDht: InetAddress?,    // la que ven los nodos de la DHT
        val nat: String?,                  // "estable", "simetrico" o null si no se midio
        val ipv6Global: Boolean,
        val hayPuerta: Boolean,            // se conoce la puerta de enlace (solo en Wi-Fi/ethernet)
        val ipExternaRouter: InetAddress?, // la que dice el router (UPnP o NAT-PMP)
        val usaUpnp: Boolean, val usaNatPmp: Boolean,
        val puertoAbierto: Boolean, val motivoRechazo: String?
    )

    fun lineas(d: Datos): List<String> {
        val l = ArrayList<String>()
        if (d.tipoRed == "datos") {
            l += "Estás con datos móviles: no se puede abrir puertos en la red del operador."
            l += when (d.nat) {
                "simetrico" -> "Tu operador usa un NAT simétrico: la conexión directa con otro móvil detrás de un NAT estable solo funciona con suerte, y con otro móvil en datos casi nunca. Hace falta un relé."
                "estable" -> "Tu operador mantiene el mismo puerto externo: la conexión directa es posible."
                else -> "No se midió el tipo de NAT (botón NAT)."
            }
            if (d.ipv6Global) l += "Tienes IPv6 global: se puede probar la conexión directa por IPv6 (aún no implementada)."
            return l
        }
        val router = d.ipExternaRouter
        if (router != null && Cgnat.noPublica(router)) {
            l += "CGNAT: la IP externa de tu router (${Informe.enmascarar(InetSocketAddress(router, 0))}) no es pública, es del operador. No puedes abrir puertos en esta conexión; un relé en esta casa NO serviría."
        } else if (router != null && d.ipExternaDht != null && router != d.ipExternaDht) {
            l += "Doble NAT: tu router dice tener ${Informe.enmascarar(InetSocketAddress(router, 0))} pero Internet te ve como ${Informe.enmascarar(InetSocketAddress(d.ipExternaDht, 0))}. Hay otro NAT por delante."
        } else if (d.puertoAbierto) {
            l += "Puerto abierto en el router automáticamente (${if (d.usaUpnp) "UPnP" else "NAT-PMP"}) y la IP del router es pública y coincide con la que ve Internet: este móvil puede ser alcanzable desde fuera y hacer de relé. Para confirmarlo, usa «Escuchar» aquí y «Enviar sonda» desde otro móvil en datos."
        } else if (router != null) {
            l += "El router responde pero no dejó abrir el puerto (${d.motivoRechazo ?: "sin motivo"}). Ábrelo a mano en el panel del router (reenvío de puertos UDP hacia este móvil) y confírmalo con «Escuchar» y «Enviar sonda»."
        } else {
            l += "El router no responde a UPnP ni a NAT-PMP: están desactivados o no existen. Puedes abrir el puerto a mano en el router (UDP hacia este móvil) y confirmarlo con «Escuchar» y «Enviar sonda»."
        }
        when (d.nat) {
            "estable" -> l += "NAT estable: la conexión directa por punching es posible con otro móvil que tampoco tenga NAT simétrico."
            "simetrico" -> l += "NAT simétrico: la conexión directa será difícil."
        }
        if (d.ipv6Global) l += "Tienes IPv6 global en esta red."
        return l
    }
}
