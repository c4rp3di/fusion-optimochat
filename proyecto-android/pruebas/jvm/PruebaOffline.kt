import com.optimo.chat.Canal
import com.optimo.chat.CanalPaquetes
import com.optimo.chat.Confianza
import com.optimo.chat.EnlaceOffline
import com.optimo.chat.Estado
import com.optimo.chat.Etiquetas
import com.optimo.chat.SesionOffline
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

var f11 = 0
fun ok11(c: Boolean, m: String) { println((if (c) "OK    " else "FALLO ") + m); if (!c) f11++ }

/** Par de CanalPaquetes unidos como un enlace BLE: paquetes de [mtu] bytes, con retardo opcional por paquete. */
fun parPaquetes(mtu: () -> Int, retrasoMs: Long = 0): Pair<CanalPaquetes, CanalPaquetes> {
    lateinit var a: CanalPaquetes
    lateinit var b: CanalPaquetes
    a = CanalPaquetes(mtu, enviarPaquete = { p -> if (retrasoMs > 0) Thread.sleep(retrasoMs); if (p.size > mtu()) throw IOException("paquete grande"); b.recibirPaquete(p) })
    b = CanalPaquetes(mtu, enviarPaquete = { p -> if (retrasoMs > 0) Thread.sleep(retrasoMs); if (p.size > mtu()) throw IOException("paquete grande"); a.recibirPaquete(p) })
    return a to b
}

/** Enlace de pruebas: entrega el canal que se le da, o null (no aparece nadie). */
class EnlaceDoble(private val canal: Canal?, private val retrasoMs: Long = 0) : EnlaceOffline {
    @Volatile var servidorVisto: Boolean? = null
    @Volatile var cerrado = false
    override fun abrir(plazoMs: Long, servidor: Boolean, cancelar: () -> Boolean): Canal? {
        servidorVisto = servidor
        if (canal == null) { val fin = System.currentTimeMillis() + minOf(plazoMs, 3000); while (System.currentTimeMillis() < fin && !cancelar()) Thread.sleep(20) }
        return canal
    }
    override fun cerrar() { cerrado = true }
}

fun mainOffline(): Int {
    // 1. Etiquetas: deterministas, dependen del secreto, formato correcto
    val u1 = Etiquetas.uuidBle("a".toByteArray()); val u2 = Etiquetas.uuidBle("b".toByteArray())
    ok11(u1 == Etiquetas.uuidBle("a".toByteArray()) && u1 != u2, "etiquetas: UUID determinista y distinto por secreto")
    ok11(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(u1), "etiquetas: formato UUID ($u1)")
    ok11(java.util.UUID.fromString(u1).toString() == u1, "etiquetas: UUID aceptado por java.util.UUID")
    val w = Etiquetas.instanciaWifi("a".toByteArray())
    ok11(Regex("[0-9a-f]{12}").matches(w) && w != Etiquetas.instanciaWifi("b".toByteArray()), "etiquetas: instancia Wi-Fi Direct")

    // 2. Flujo de bytes sobre paquetes de 20 bytes (MTU minimo de BLE): 200 KB en los dos sentidos
    run {
        val (a, b) = parPaquetes({ 20 })
        val datosA = ByteArray(200_000).also { java.util.Random(1).nextBytes(it) }
        val datosB = ByteArray(77_777).also { java.util.Random(2).nextBytes(it) }
        fun leerTodo(c: Canal, n: Int): ByteArray { val o = ByteArray(n); var p = 0; while (p < n) { val r = c.leer(o, p, n - p); if (r < 0) break; p += r }; return o.copyOf(p) }
        var rb: ByteArray? = null; var ra: ByteArray? = null
        val t1 = thread { rb = leerTodo(b, datosA.size) }
        val t2 = thread { ra = leerTodo(a, datosB.size) }
        val t3 = thread { a.escribir(datosA, 0, datosA.size) }
        val t4 = thread { b.escribir(datosB, 0, datosB.size) }
        listOf(t1, t2, t3, t4).forEach { it.join(30_000) }
        ok11(rb != null && rb!!.contentEquals(datosA) && ra != null && ra!!.contentEquals(datosB), "paquetes de 20 B: 200 KB y 77 KB integros en los dos sentidos")
    }

    // 3. MTU que cambia a mitad de camino (negociacion): ningun paquete supera el tamano vigente
    run {
        val mtu0 = java.util.concurrent.atomic.AtomicInteger(20)
        val (a, b) = parPaquetes({ mtu0.get() })
        val d = ByteArray(50_000).also { java.util.Random(3).nextBytes(it) }
        var rec: ByteArray? = null
        val t = thread { val o = ByteArray(d.size); var p = 0; while (p < o.size) { val r = b.leer(o, p, o.size - p); if (r < 0) break; p += r; if (p > 1000) mtu0.set(180) }; rec = o.copyOf(p) }
        a.escribir(d, 0, d.size); t.join(20_000)
        ok11(rec != null && rec!!.contentEquals(d), "el tamano de paquete puede crecer en caliente sin romper el flujo")
    }

    // 4. Cierre: cerrar() despierta al lector; finRemoto da -1 tras vaciar lo recibido; escribir tras cerrar falla
    run {
        val (a, b) = parPaquetes({ 20 })
        var res: String? = null
        val t = thread { res = try { b.leer(ByteArray(10), 0, 10).toString() } catch (e: IOException) { "IOException" } }
        Thread.sleep(300); b.cerrar(); t.join(3000)
        ok11(res == "IOException", "cerrar() despierta una lectura bloqueada ($res)")
        val (c, d) = parPaquetes({ 20 })
        c.escribir(ByteArray(5) { 7 }, 0, 5); d.finRemoto()
        val buf = ByteArray(10)
        ok11(d.leer(buf, 0, 10) == 5 && d.leer(buf, 0, 10) == -1 && d.leer(buf, 0, 10) == -1, "finRemoto: primero los datos, luego -1 (repetible)")
        var fallo = false
        try { d.escribir(ByteArray(1), 0, 1) } catch (_: IOException) { fallo = true }
        ok11(fallo, "escribir con el enlace perdido lanza IOException")
        // Desbordamiento: un par que nunca lee no agota la memoria
        val e = CanalPaquetes({ 20 }, maxPendiente = 100) {}
        repeat(10) { e.recibirPaquete(ByteArray(20)) }
        var cerr = false
        try { while (true) { if (e.leer(ByteArray(20), 0, 20) < 0) break } } catch (_: IOException) { cerr = true }
        ok11(cerr, "desbordamiento: con mas de 100 B sin leer el canal se cierra")
    }

    // 5. Sesion completa: TLS con huellas + chat, sobre paquetes de 20 B con retardo (BLE lento)
    val dir = java.nio.file.Files.createTempDirectory("offline").toFile()
    val ia = crearIdentidad(dir, "oa"); val ib = crearIdentidad(dir, "ob"); val ic = crearIdentidad(dir, "oc")
    run {
        val (ca, cb) = parPaquetes({ 20 }, retrasoMs = 1)
        val ea = EnlaceDoble(ca); val eb = EnlaceDoble(cb)
        val la = Lado(ritmoMs = 5); val lb = Lado(ritmoMs = 5)
        val estados = java.util.Collections.synchronizedList(ArrayList<String>())
        val m = la.chat.enviar("hola sin red")
        var ma: String? = null; var mb: String? = null
        val ta = thread { ma = SesionOffline.ejecutar(ea, la.chat, Confianza.contexto(ia.claves, ib.huella), ia.huella, ib.huella, alEstado = { estados.add(it) }) }
        val tb = thread { mb = SesionOffline.ejecutar(eb, lb.chat, Confianza.contexto(ib.claves, ia.huella), ib.huella, ia.huella) }
        ok11(esperar(60_000) { la.almacen.estado(m.id).let { it == Estado.ENTREGADO || it == Estado.LEIDO } && lb.recibidos.size == 1 },
            "sesion offline: mensaje entregado por TLS sobre paquetes de 20 B")
        val m2 = lb.chat.enviar("respuesta")
        ok11(esperar(30_000) { la.recibidos.any { it.cuerpo == "respuesta" } }, "sesion offline: tambien en sentido contrario")
        ok11(ea.servidorVisto != eb.servidorVisto, "roles: uno es servidor y el otro no (${ea.servidorVisto}/${eb.servidorVisto})")
        ok11(ea.servidorVisto == (com.optimo.chat.GestorConexion.menor(ia.huella, ib.huella)), "roles: servidor = huella menor")
        ok11(estados.any { it.contains("Conectado sin red") }, "sesion offline: informa del estado")
        ca.cerrar(); cb.cerrar(); ta.join(10_000); tb.join(10_000)
        ok11(ma != null && mb != null && ea.cerrado && eb.cerrado, "sesion offline: termina y libera el enlace (A=$ma, B=$mb)")
    }

    // 6. Impostor: otra clave distinta de la fijada => rechazo y nada sale
    run {
        val (ca, cb) = parPaquetes({ 100 })
        val la = Lado(ritmoMs = 5); val lc = Lado(ritmoMs = 5)
        val m = la.chat.enviar("secreto")
        var ma: String? = null; var mc: String? = null
        val ta = thread { ma = SesionOffline.ejecutar(EnlaceDoble(ca), la.chat, Confianza.contexto(ia.claves, ib.huella), ia.huella, ib.huella, plazoTlsMs = 8000) }
        val tc = thread { mc = SesionOffline.ejecutar(EnlaceDoble(cb), lc.chat, Confianza.contexto(ic.claves, ia.huella), ic.huella, ia.huella, plazoTlsMs = 8000) }
        ta.join(30_000); tc.join(30_000)
        ok11(ma?.contains("TLS") == true, "impostor offline: A rechaza ($ma)")
        ok11(la.almacen.estado(m.id) == Estado.PENDIENTE && lc.recibidos.isEmpty(), "impostor offline: el mensaje no sale")
        ca.cerrar(); cb.cerrar()
    }

    // 7. Nadie aparece: plazo agotado y cancelacion
    run {
        val l = Lado()
        val r = SesionOffline.ejecutar(EnlaceDoble(null), l.chat, Confianza.contexto(ia.claves, ib.huella), ia.huella, ib.huella, plazoEnlaceMs = 500)
        ok11(r == "no se encontro al contacto", "sin contacto cerca: $r")
        val cancel = java.util.concurrent.atomic.AtomicBoolean(false)
        var r2: String? = null
        val t = thread { r2 = SesionOffline.ejecutar(EnlaceDoble(null), l.chat, Confianza.contexto(ia.claves, ib.huella), ia.huella, ib.huella, cancelar = { cancel.get() }) }
        Thread.sleep(200); cancel.set(true); t.join(5000)
        ok11(r2 == "cancelado", "cancelar durante la busqueda: $r2")
        val r3 = SesionOffline.ejecutar(EnlaceDoble(null), l.chat, Confianza.contexto(ia.claves, ia.huella), ia.huella, ia.huella)
        ok11(r3.contains("consigo mismo"), "no se conecta consigo mismo")
        val boom = object : EnlaceOffline { override fun abrir(plazoMs: Long, servidor: Boolean, cancelar: () -> Boolean): Canal? = throw SecurityException("sin permiso"); override fun cerrar() {} }
        val r4 = SesionOffline.ejecutar(boom, l.chat, Confianza.contexto(ia.claves, ib.huella), ia.huella, ib.huella)
        ok11(r4.contains("SecurityException"), "un fallo del hardware se devuelve como motivo ($r4)")
    }

    println(if (f11 == 0) "Offline: todo OK" else "Offline: $f11 FALLOS")
    return f11
}
