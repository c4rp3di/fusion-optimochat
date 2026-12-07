import com.optimo.chat.Cgnat
import com.optimo.chat.NatPmp
import com.optimo.chat.SondaDirecta
import com.optimo.chat.Upnp
import com.optimo.chat.Veredicto
import com.sun.net.httpserver.HttpServer
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import kotlin.concurrent.thread

var f13 = 0
fun ok13(c: Boolean, m: String) { println((if (c) "OK    " else "FALLO ") + m); if (!c) f13++ }

class IgdFalso(val aceptar: Boolean = true, val ipExterna: String = "203.0.113.5", ubicacionAjena: String? = null) {
    val http: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val mapeos = java.util.concurrent.ConcurrentHashMap<Int, String>()
    val ssdp = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
    val puertoHttp get() = http.address.port
    @Volatile var activo = true
    init {
        http.createContext("/desc.xml") { ex ->
            val xml = """<root><URLBase>http://127.0.0.1:${puertoHttp}/</URLBase><device><serviceList>
                <service><serviceType>urn:schemas-upnp-org:service:Layer3Forwarding:1</serviceType><controlURL>/otro</controlURL></service>
                <service><serviceType>urn:schemas-upnp-org:service:WANIPConnection:1</serviceType><controlURL>/ctl</controlURL></service>
                </serviceList></device></root>""".toByteArray()
            ex.sendResponseHeaders(200, xml.size.toLong()); ex.responseBody.use { it.write(xml) }
        }
        http.createContext("/ctl") { ex ->
            val accion = ex.requestHeaders.getFirst("SOAPAction").trim('"').substringAfter('#')
            val cuerpo = ex.requestBody.readBytes().toString(Charsets.UTF_8)
            fun puerto() = Regex("<NewExternalPort>(\\d+)</NewExternalPort>").find(cuerpo)!!.groupValues[1].toInt()
            var codigo = 200
            var salida = "<s:Envelope><s:Body><u:${accion}Response/></s:Body></s:Envelope>"
            when (accion) {
                "GetExternalIPAddress" -> salida = "<s:Envelope><s:Body><u:GetExternalIPAddressResponse><NewExternalIPAddress>$ipExterna</NewExternalIPAddress></u:GetExternalIPAddressResponse></s:Body></s:Envelope>"
                "AddPortMapping" -> if (aceptar) mapeos[puerto()] = Regex("<NewInternalClient>([^<]*)</NewInternalClient>").find(cuerpo)!!.groupValues[1]
                    else { codigo = 500; salida = "<s:Envelope><s:Body><s:Fault><detail><UPnPError><errorCode>718</errorCode><errorDescription>ConflictInMappingEntry</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>" }
                "DeletePortMapping" -> mapeos.remove(puerto())
                "GetSpecificPortMappingEntry" -> if (!mapeos.containsKey(puerto())) { codigo = 500; salida = "<errorDescription>NoSuchEntryInArray</errorDescription>" }
            }
            val b = salida.toByteArray(); ex.sendResponseHeaders(codigo, b.size.toLong()); ex.responseBody.use { it.write(b) }
        }
        http.start()
        thread(isDaemon = true) {
            val buf = ByteArray(1024)
            while (activo) {
                val p = DatagramPacket(buf, buf.size)
                try { ssdp.receive(p) } catch (_: Exception) { break }
                if (!String(p.data, 0, p.length).startsWith("M-SEARCH")) continue
                val loc = ubicacionAjena ?: "http://127.0.0.1:$puertoHttp/desc.xml"
                val r = "HTTP/1.1 200 OK\r\nCACHE-CONTROL: max-age=120\r\nLOCATION: $loc\r\nST: urn:schemas-upnp-org:device:InternetGatewayDevice:1\r\n\r\n".toByteArray()
                ssdp.send(DatagramPacket(r, r.size, p.socketAddress))
            }
        }
    }
    val destino get() = InetSocketAddress("127.0.0.1", ssdp.localPort)
    fun cerrar() { activo = false; ssdp.close(); http.stop(0) }
}

fun mainRouter(): Int {
    // CGNAT
    fun ip(s: String) = InetAddress.getByName(s)
    ok13(listOf("100.64.1.1", "100.127.255.1", "10.0.0.1", "192.168.1.1", "172.16.5.5", "169.254.1.1", "127.0.0.1").all { Cgnat.noPublica(ip(it)) }, "CGNAT: privadas y 100.64/10 se reconocen como no publicas")
    ok13(listOf("100.128.0.1", "172.32.0.1", "8.8.8.8", "203.0.113.5", "188.26.1.1").none { Cgnat.noPublica(ip(it)) }, "CGNAT: las publicas no se marcan")

    // UPnP contra un router falso
    run {
        val r = IgdFalso()
        val igd = Upnp.descubrir(r.destino, 3000)
        ok13(igd != null && igd.urlControl.path == "/ctl" && igd.tipoServicio.contains("WANIPConnection"), "UPnP: descubre el router y elige el servicio WAN (no el Layer3)")
        if (igd != null) {
            ok13(igd.ipExterna() == "203.0.113.5", "UPnP: lee la IP externa")
            val a = igd.anadirMapeo(47477, "192.168.1.50", 600)
            ok13(a.exito && r.mapeos[47477] == "192.168.1.50", "UPnP: abre el puerto hacia la IP interna correcta (${a.texto})")
            ok13(igd.existeMapeo(47477) && !igd.existeMapeo(47478), "UPnP: comprueba que el mapeo existe")
            ok13(igd.quitarMapeo(47477) && r.mapeos.isEmpty(), "UPnP: cierra el puerto")
        }
        r.cerrar()
    }
    run {
        val r = IgdFalso(aceptar = false)
        val igd = Upnp.descubrir(r.destino, 3000)
        val a = igd!!.anadirMapeo(47477, "192.168.1.50", 600)
        ok13(!a.exito && a.texto.contains("718") || a.texto.contains("Conflict"), "UPnP: el rechazo del router se explica (${a.texto})")
        r.cerrar()
    }
    run {
        val r = IgdFalso(ubicacionAjena = "http://8.8.8.8/desc.xml")
        ok13(Upnp.descubrir(r.destino, 1500) == null, "UPnP: una LOCATION fuera de la red local se ignora")
        r.cerrar()
        val muerto = DatagramSocket(0, InetAddress.getByName("127.0.0.1")); val d = InetSocketAddress("127.0.0.1", muerto.localPort)
        ok13(Upnp.descubrir(d, 1200) == null, "UPnP: sin router no hay resultado")
        muerto.close()
        val desc = """<service><serviceType>urn:schemas-upnp-org:service:WANIPConnection:1</serviceType><controlURL>http://6.6.6.6/ctl</controlURL></service>"""
        ok13(Upnp.servicioWan(desc, URL("http://192.168.1.1:5000/d.xml")) == null, "UPnP: un controlURL de otro host se rechaza")
        ok13(!Upnp.urlLocalValida(URL("https://192.168.1.1/x"), ip("192.168.1.1")) && !Upnp.urlLocalValida(URL("http://192.168.1.1/x"), ip("192.168.1.2")), "UPnP: solo http y solo el host que respondio")
    }

    // HTTP minimo
    run {
        val chunked = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhola \r\n6\r\nmundo!\r\n0\r\n\r\n".toByteArray()
        val r = com.optimo.chat.HttpLocal.interpretar(chunked)
        ok13(r.codigo == 200 && r.cuerpo == "hola mundo!", "HTTP minimo: cuerpo chunked (${r.cuerpo})")
        ok13(com.optimo.chat.HttpLocal.interpretar("HTTP/1.1 500 Error\r\nContent-Length: 3\r\n\r\nabc".toByteArray()).codigo == 500, "HTTP minimo: codigo de error")
        var fallo = false
        try { com.optimo.chat.HttpLocal.interpretar("basura".toByteArray()) } catch (_: java.io.IOException) { fallo = true }
        ok13(fallo, "HTTP minimo: respuesta incompleta lanza IOException")
    }

    // NAT-PMP
    run {
        ok13(NatPmp.peticionMapeo(47477, 47477, 600).let { it.size == 12 && it[1].toInt() == 1 }, "NAT-PMP: peticion de mapeo de 12 bytes")
        val gw = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val t = thread(isDaemon = true) {
            val buf = ByteArray(64)
            while (true) {
                val p = DatagramPacket(buf, buf.size)
                try { gw.receive(p) } catch (_: Exception) { break }
                val r = if (p.length == 2) byteArrayOf(0, 128.toByte(), 0, 0, 0, 0, 0, 1, 203.toByte(), 0, 113, 7)
                else java.nio.ByteBuffer.allocate(16).put(0).put(129.toByte()).putShort(0).putInt(1).putShort(p.data[4].toInt().shl(8).or(p.data[5].toInt() and 0xFF).toShort()).putShort(47999.toShort()).putInt(600).array()
                gw.send(DatagramPacket(r, r.size, p.socketAddress))
            }
        }
        val puerta = InetSocketAddress("127.0.0.1", gw.localPort)
        ok13(NatPmp.ipExterna(puerta, 2000)?.hostAddress == "203.0.113.7", "NAT-PMP: lee la IP externa")
        ok13(NatPmp.abrir(puerta, 47477, 600, 2000) == 47999, "NAT-PMP: devuelve el puerto externo concedido (el router puede cambiarlo)")
        ok13(NatPmp.leerIp(byteArrayOf(0, 128.toByte(), 0, 2, 0, 0, 0, 1, 1, 2, 3, 4)) == null && NatPmp.leerMapeo(ByteArray(3)) == null, "NAT-PMP: errores y respuestas cortas se descartan")
        gw.close(); t.join(1000)
        val sinPuerta = DatagramSocket(0, InetAddress.getByName("127.0.0.1")); val d = InetSocketAddress("127.0.0.1", sinPuerta.localPort)
        ok13(NatPmp.ipExterna(d, 800) == null, "NAT-PMP: sin respuesta devuelve null")
        sinPuerta.close()
    }

    // Sondas directas
    run {
        val libre = DatagramSocket(0).use { it.localPort }
        var vistos: List<InetSocketAddress> = emptyList()
        val t = thread { vistos = SondaDirecta.escuchar(libre, 4000) }
        Thread.sleep(300)
        ok13(SondaDirecta.enviar(InetSocketAddress("127.0.0.1", libre), 3000), "sonda directa: llega y vuelve el eco")
        t.join(6000)
        ok13(vistos.size == 1, "sonda directa: el oyente registra al emisor")
        val cerrado = DatagramSocket(0).use { it.localPort }
        ok13(!SondaDirecta.enviar(InetSocketAddress("127.0.0.1", cerrado), 1200), "sonda directa: sin oyente no hay eco")
    }

    // Veredicto
    run {
        fun d(red: String = "Wi-Fi", dht: String? = "188.26.1.1", nat: String? = "estable", router: String? = "188.26.1.1", upnp: Boolean = true, abierto: Boolean = true, motivo: String? = null) =
            Veredicto.Datos(red, dht?.let { ip(it) }, nat, false, red != "datos", router?.let { ip(it) }, upnp, false, abierto, motivo)
        ok13(Veredicto.lineas(d(router = "100.70.2.3", abierto = false)).any { it.startsWith("CGNAT") && it.contains("NO serviría") }, "veredicto: CGNAT detectado por la IP del router")
        ok13(Veredicto.lineas(d(router = "10.0.0.1", abierto = false)).any { it.startsWith("CGNAT") }, "veredicto: IP privada del router tambien es CGNAT")
        ok13(Veredicto.lineas(d(router = "203.0.113.9", dht = "188.26.1.1")).any { it.startsWith("Doble NAT") }, "veredicto: doble NAT")
        ok13(Veredicto.lineas(d()).any { it.contains("Puerto abierto") && it.contains("relé") }, "veredicto: puerto abierto y publico -> puede ser rele")
        ok13(Veredicto.lineas(d(abierto = false, motivo = "HTTP 500")).any { it.contains("no dejó abrir") && it.contains("HTTP 500") }, "veredicto: router que rechaza")
        ok13(Veredicto.lineas(d(router = null, upnp = false, abierto = false)).any { it.contains("no responde") }, "veredicto: sin UPnP ni NAT-PMP")
        ok13(Veredicto.lineas(d(red = "datos", nat = "simetrico", router = null)).any { it.contains("simétrico") && it.contains("relé") }, "veredicto: datos con NAT simetrico")
    }

    println(if (f13 == 0) "Router: todo OK" else "Router: $f13 FALLOS")
    return f13
}
