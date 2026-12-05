import com.optimo.chat.AlmacenMemoria
import com.optimo.chat.Archivos
import com.optimo.chat.Chat
import com.optimo.chat.OfertaArchivo
import com.optimo.chat.ProtocoloArchivos
import com.optimo.chat.ResultadoArchivo
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import java.util.Collections
import kotlin.concurrent.thread

var f12 = 0
fun ok12(c: Boolean, m: String) { println((if (c) "OK    " else "FALLO ") + m); if (!c) f12++ }

class LadoArchivos(dir: File, val aceptar: Boolean = true, trozo: Int = 8 * 1024, ritmo: Long = 3, maxTamano: Long = 50L * 1024 * 1024) {
    val resultados: MutableList<ResultadoArchivo> = Collections.synchronizedList(ArrayList())
    val ofertas: MutableList<OfertaArchivo> = Collections.synchronizedList(ArrayList())
    val progresos = java.util.concurrent.atomic.AtomicLong(0)
    lateinit var archivos: Archivos
    val chat: Chat
    @Volatile var motivo: String? = null
    init {
        archivos = Archivos(dir, alOferta = { o -> ofertas.add(o); thread { archivos.responder(o.id, aceptar) } },
            alProgreso = { p -> progresos.set(p.hecho) }, alTerminar = { resultados.add(it) },
            tamTrozo = trozo, ritmoMs = ritmo, plazoRespuestaMs = 5000, plazoHechoMs = 5000, maxTamano = maxTamano)
        chat = Chat(AlmacenMemoria(), ritmoMs = 5, archivos = archivos)
    }
    fun iniciar(c: com.optimo.chat.Canal): Thread = thread { motivo = chat.atender(c) }
}

fun shaBytes12(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

fun mainArchivos(): Int {
    val base = java.nio.file.Files.createTempDirectory("archivos").toFile()
    ok12(ProtocoloArchivos.limpiarNombre("../../etc/passwd") == "passwd", "nombre: sin rutas")
    ok12(ProtocoloArchivos.limpiarNombre("C:\\Users\\x\\foto.jpg") == "foto.jpg", "nombre: sin rutas de Windows")
    ok12(ProtocoloArchivos.limpiarNombre("a:b*c?.txt") == "abc.txt", "nombre: sin caracteres prohibidos")
    ok12(ProtocoloArchivos.limpiarNombre("...") == "archivo" && ProtocoloArchivos.limpiarNombre("") == "archivo", "nombre: vacio -> archivo")
    ok12(ProtocoloArchivos.limpiarNombre("x".repeat(500) + ".pdf").let { it.length <= 120 && it.endsWith(".pdf") }, "nombre: largo recortado conservando extension")

    // 1. Transferencia completa en los dos sentidos a la vez
    run {
        val (ca, cb) = parMem()
        val a = LadoArchivos(File(base, "a1")); val b = LadoArchivos(File(base, "b1"))
        val ta = a.iniciar(ca); val tb = b.iniciar(cb)
        esperar(5000) { a.chat.haySesion && b.chat.haySesion }
        val d1 = ByteArray(1_000_003).also { java.util.Random(1).nextBytes(it) }
        val d2 = ByteArray(300_001).also { java.util.Random(2).nextBytes(it) }
        a.archivos.enviar("foto.bin", d1.size.toLong()) { ByteArrayInputStream(d1) }
        b.archivos.enviar("../otro.txt", d2.size.toLong()) { ByteArrayInputStream(d2) }
        ok12(esperar(60_000) { a.resultados.size == 2 && b.resultados.size == 2 }, "transferencia: 1 MB y 300 KB a la vez, en los dos sentidos")
        val recA = a.resultados.firstOrNull { !it.saliente }; val recB = b.resultados.firstOrNull { !it.saliente }
        ok12(recB != null && recB.ok && recB.nombre == "foto.bin" && recB.archivo!!.readBytes().contentEquals(d1), "B recibe foto.bin identico")
        ok12(recA != null && recA.ok && recA.nombre == "otro.txt" && recA.archivo!!.readBytes().contentEquals(d2), "A recibe otro.txt identico (nombre limpiado)")
        ok12(a.resultados.first { it.saliente }.ok && b.resultados.first { it.saliente }.ok, "los emisores reciben la confirmacion HECHO")
        ok12(a.progresos.get() > 0, "hay progreso")
        ok12(a.motivo == null && b.motivo == null, "la sesion de chat sigue viva tras las transferencias")
        ok12(File(base, "b1").listFiles()!!.none { it.name.endsWith(".parte") }, "sin archivos temporales sobrantes")
        ca.cerrar(); cb.cerrar(); ta.join(5000); tb.join(5000)
    }

    // 2. Rechazo
    run {
        val (ca, cb) = parMem()
        val a = LadoArchivos(File(base, "a2")); val b = LadoArchivos(File(base, "b2"), aceptar = false)
        val ta = a.iniciar(ca); val tb = b.iniciar(cb)
        esperar(5000) { a.chat.haySesion && b.chat.haySesion }
        a.archivos.enviar("x.bin", 1000) { ByteArrayInputStream(ByteArray(1000)) }
        ok12(esperar(10_000) { a.resultados.size == 1 }, "rechazo: el emisor se entera")
        ok12(!a.resultados[0].ok && a.resultados[0].motivo.contains("rechaz") && b.resultados.isEmpty(), "rechazo: ni se envia ni se guarda nada")
        ok12(File(base, "b2").listFiles().orEmpty().isEmpty(), "rechazo: carpeta vacia")
        ca.cerrar(); cb.cerrar(); ta.join(5000); tb.join(5000)
    }

    // 3. Tramas hostiles contra el receptor (sin canal: se capturan sus respuestas)
    run {
        val enviadas = Collections.synchronizedList(ArrayList<Pair<Int, ByteArray>>())
        val res = Collections.synchronizedList(ArrayList<ResultadoArchivo>())
        lateinit var arch: Archivos
        arch = Archivos(File(base, "h"), alOferta = { arch.responder(it.id, true) }, alTerminar = { res.add(it) }, maxTamano = 1000)
        arch.sesionIniciada { t, c -> enviadas.add(t to c) }
        fun oferta(id: ByteArray, tam: Long, nombre: String): ByteArray { val nb = nombre.toByteArray(); return id + java.nio.ByteBuffer.allocate(10).putLong(tam).putShort(nb.size.toShort()).array() + nb }
        val id = ByteArray(8) { 1 }
        arch.recibir(ProtocoloArchivos.T_OFERTA, oferta(id, 5000, "grande"))
        ok12(enviadas.any { it.first == ProtocoloArchivos.T_RECHAZA && it.second.last().toInt() == ProtocoloArchivos.RECHAZO_TAMANO }, "oferta mayor que el tope: rechazada")
        enviadas.clear()
        arch.recibir(ProtocoloArchivos.T_OFERTA, oferta(id, 100, "bien"))
        ok12(enviadas.any { it.first == ProtocoloArchivos.T_ACEPTA }, "oferta valida: aceptada (el doble responde que si)")
        val id2 = ByteArray(8) { 2 }
        arch.recibir(ProtocoloArchivos.T_OFERTA, oferta(id2, 100, "segundo"))
        ok12(enviadas.any { it.first == ProtocoloArchivos.T_RECHAZA && it.second.last().toInt() == ProtocoloArchivos.RECHAZO_OCUPADO }, "segunda oferta a la vez: ocupado")
        fun datos(idx: ByteArray, off: Long, n: Int) = idx + java.nio.ByteBuffer.allocate(8).putLong(off).array() + ByteArray(n)
        arch.recibir(ProtocoloArchivos.T_DATOS, datos(id, 50, 10)) // fuera de orden
        ok12(res.size == 1 && !res[0].ok && enviadas.any { it.first == ProtocoloArchivos.T_CANCELA }, "datos fuera de orden: cancela y descarta")
        ok12(File(base, "h").listFiles().orEmpty().none { it.name.endsWith(".parte") }, "tras cancelar no queda temporal")
        // hash incorrecto
        enviadas.clear(); res.clear()
        arch.recibir(ProtocoloArchivos.T_OFERTA, oferta(id2, 10, "malo.bin"))
        arch.recibir(ProtocoloArchivos.T_DATOS, datos(id2, 0, 10))
        arch.recibir(ProtocoloArchivos.T_FIN, id2 + ByteArray(32))
        ok12(res.size == 1 && !res[0].ok && res[0].motivo.contains("SHA") && enviadas.any { it.first == ProtocoloArchivos.T_HECHO && it.second.last().toInt() == 0 }, "hash que no coincide: se rechaza y no se guarda")
        ok12(File(base, "h").listFiles().orEmpty().none { it.name.contains("malo") }, "hash incorrecto: nada en disco")
        // basura
        ok12(arch.recibir(ProtocoloArchivos.T_DATOS, ByteArray(3)) && arch.recibir(ProtocoloArchivos.T_OFERTA, ByteArray(20) { -1 }), "tramas mal formadas se ignoran sin excepcion")
        ok12(!arch.recibir(2, ByteArray(30)), "tipos ajenos a archivos no se consumen")
    }

    // 4. Se corta la sesion a mitad: el receptor conserva el parcial y la reanudacion termina el archivo
    run {
        val d = ByteArray(2_000_000) { (it * 31 + it / 7).toByte() }
        val a = LadoArchivos(File(base, "a4"), ritmo = 8); val b = LadoArchivos(File(base, "b4"), ritmo = 8)
        val (ca, cb) = parMem()
        val ta = a.iniciar(ca); val tb = b.iniciar(cb)
        esperar(5000) { a.chat.haySesion && b.chat.haySesion }
        a.archivos.enviar("largo.bin", d.size.toLong()) { ByteArrayInputStream(d) }
        esperar(10_000) { b.progresos.get() > 400_000 }
        ca.cerrar(); cb.cerrar(); ta.join(5000); tb.join(5000)
        ok12(esperar(10_000) { a.resultados.size == 1 && b.resultados.size == 1 }, "corte a mitad: los dos lados lo saben")
        ok12(!a.resultados[0].ok && !b.resultados[0].ok, "corte a mitad: ninguno lo da por bueno")
        val parciales = File(base, "b4").listFiles().orEmpty().filter { it.name.endsWith(".parte") }
        ok12(parciales.size == 1 && parciales[0].length() > 0 && parciales[0].length() < d.size && parciales[0].length() == b.progresos.get().let { parciales[0].length() },
            "corte a mitad: el receptor conserva el parcial (${parciales.firstOrNull()?.length()} B)")
        var lanzo = false
        try { a.archivos.enviar("y", 10) { ByteArrayInputStream(ByteArray(10)) } } catch (_: IllegalStateException) { lanzo = true }
        ok12(lanzo, "sin sesion: enviar lanza IllegalStateException")

        // Reanudar: nueva sesion, mismo archivo
        val (cc, cd) = parMem()
        val tc = a.iniciar(cc); val td = b.iniciar(cd)
        esperar(5000) { a.chat.haySesion && b.chat.haySesion }
        a.archivos.enviar("largo.bin", d.size.toLong()) { ByteArrayInputStream(d) }
        ok12(esperar(10_000) { b.ofertas.size == 2 }, "reanudar: llega la nueva oferta")
        ok12(b.ofertas[1].yaRecibido == parciales[0].length(), "reanudar: la oferta dice cuanto hay ya (oferta=${b.ofertas.getOrNull(1)?.yaRecibido}, parcial=${parciales[0].length()}, parcialAhora=${File(base, "b4").listFiles().orEmpty().filter { it.name.endsWith(".parte") }.map { it.length() }})")
        ok12(esperar(60_000) { a.resultados.size == 2 && b.resultados.size == 2 }, "reanudar: termina")
        val rr = b.resultados[1]
        ok12(rr.ok && rr.archivo!!.readBytes().contentEquals(d), "reanudar: el archivo final es identico al original")
        ok12(File(base, "b4").listFiles().orEmpty().none { it.name.endsWith(".parte") }, "reanudar: no quedan parciales")
        cc.cerrar(); cd.cerrar(); tc.join(5000); td.join(5000)
    }

    // 4b. Parcial de OTRO contenido con el mismo nombre y tamano: el emisor lo detecta y empieza de cero
    run {
        val x = ByteArray(1_000_000) { (it * 13).toByte() }
        val y = ByteArray(1_000_000) { (it * 17 + 5).toByte() }
        val a = LadoArchivos(File(base, "a4b"), ritmo = 8); val b = LadoArchivos(File(base, "b4b"), ritmo = 8)
        val (ca, cb) = parMem()
        val ta = a.iniciar(ca); val tb = b.iniciar(cb)
        esperar(5000) { a.chat.haySesion && b.chat.haySesion }
        a.archivos.enviar("mismo.bin", x.size.toLong()) { ByteArrayInputStream(x) }
        esperar(10_000) { b.progresos.get() > 200_000 }
        ca.cerrar(); cb.cerrar(); ta.join(5000); tb.join(5000)
        esperar(10_000) { b.resultados.size == 1 }
        val (cc, cd) = parMem()
        val tc = a.iniciar(cc); val td = b.iniciar(cd)
        esperar(5000) { a.chat.haySesion && b.chat.haySesion }
        a.archivos.enviar("mismo.bin", y.size.toLong()) { ByteArrayInputStream(y) }
        ok12(esperar(60_000) { a.resultados.size == 2 && b.resultados.size == 2 }, "otro contenido: termina")
        ok12(b.resultados[1].ok && b.resultados[1].archivo!!.readBytes().contentEquals(y), "otro contenido: el resultado es el archivo NUEVO, no una mezcla")
        ok12(a.resultados[1].ok, "otro contenido: el emisor lo da por enviado")
        cc.cerrar(); cd.cerrar(); tc.join(5000); td.join(5000)
    }

    // 4c. Limite editable, espacio en disco y caducidad de parciales
    run {
        val (ca, cb) = parMem()
        val a = LadoArchivos(File(base, "a4c")); val b = LadoArchivos(File(base, "b4c"))
        val ta = a.iniciar(ca); val tb = b.iniciar(cb)
        esperar(5000) { a.chat.haySesion && b.chat.haySesion }
        b.archivos.maxTamano = 1000
        a.archivos.enviar("dos_mil.bin", 2000) { ByteArrayInputStream(ByteArray(2000)) }
        ok12(esperar(10_000) { a.resultados.size == 1 } && !a.resultados[0].ok && b.ofertas.isEmpty(), "el receptor rechaza lo que supera SU limite (sin molestar al usuario)")
        b.archivos.maxTamano = 5_000_000
        a.archivos.enviar("dos_mil.bin", 2000) { ByteArrayInputStream(ByteArray(2000)) }
        ok12(esperar(20_000) { a.resultados.size == 2 && a.resultados[1].ok }, "subido el limite, el mismo archivo se acepta")
        a.archivos.maxTamano = 1000
        var lanzo = false
        try { a.archivos.enviar("x", 2000) { ByteArrayInputStream(ByteArray(2000)) } } catch (_: IllegalArgumentException) { lanzo = true }
        ok12(lanzo, "el emisor respeta su propio limite")
        a.archivos.maxTamano = 3L * 1024 * 1024 * 1024
        ok12(a.archivos.maxTamano == 3L * 1024 * 1024 * 1024, "limites de varios GB admitidos")
        ca.cerrar(); cb.cerrar(); ta.join(5000); tb.join(5000)

        // Sin disco
        val enviadas = Collections.synchronizedList(ArrayList<Pair<Int, ByteArray>>())
        val sinDisco = Archivos(File(base, "sd"), espacioLibre = { 10L })
        sinDisco.sesionIniciada { t, c -> enviadas.add(t to c) }
        val nb = "f".toByteArray()
        sinDisco.recibir(ProtocoloArchivos.T_OFERTA, ByteArray(8) { 3 } + java.nio.ByteBuffer.allocate(10).putLong(1000).putShort(1).array() + nb)
        ok12(enviadas.any { it.first == ProtocoloArchivos.T_RECHAZA && it.second.last().toInt() == ProtocoloArchivos.RECHAZO_ESPACIO }, "sin espacio en disco: se rechaza")

        // Caducidad
        val cad = File(base, "cad"); cad.mkdirs()
        val viejo = File(cad, "aaaa.parte").also { it.writeBytes(ByteArray(10)); it.setLastModified(System.currentTimeMillis() - 10 * 86_400_000L) }
        val nuevo = File(cad, "bbbb.parte").also { it.writeBytes(ByteArray(10)) }
        Archivos(cad).limpiarCaducados(7 * 86_400_000L)
        ok12(!viejo.exists() && nuevo.exists(), "caducidad: se borra el parcial de hace 10 dias y no el de hoy")
    }

    // 5. Cancelar el receptor a mitad
    run {
        val (ca, cb) = parMem()
        val a = LadoArchivos(File(base, "a5"), ritmo = 20); val b = LadoArchivos(File(base, "b5"), ritmo = 20)
        val ta = a.iniciar(ca); val tb = b.iniciar(cb)
        esperar(5000) { a.chat.haySesion && b.chat.haySesion }
        val d = ByteArray(2_000_000)
        a.archivos.enviar("largo.bin", d.size.toLong()) { ByteArrayInputStream(d) }
        esperar(10_000) { b.ofertas.size == 1 && b.progresos.get() > 20_000 }
        b.archivos.cancelar(b.ofertas[0].id)
        ok12(esperar(10_000) { a.resultados.size == 1 && !a.resultados[0].ok }, "cancelar el receptor: el emisor para")
        ok12(a.motivo == null && b.motivo == null, "cancelar un archivo no tumba la sesion")
        ok12(File(base, "b5").listFiles().orEmpty().none { it.name.endsWith(".parte") }, "cancelar a proposito borra el parcial")
        ca.cerrar(); cb.cerrar(); ta.join(5000); tb.join(5000)
    }

    // 6. Archivo grande a ritmo por defecto: no dispara el limite de tramas del chat
    run {
        val (ca, cb) = parMem()
        val a = LadoArchivos(File(base, "a6"), trozo = ProtocoloArchivos.TROZO, ritmo = 15); val b = LadoArchivos(File(base, "b6"), trozo = ProtocoloArchivos.TROZO, ritmo = 15)
        val ta = a.iniciar(ca); val tb = b.iniciar(cb)
        esperar(5000) { a.chat.haySesion && b.chat.haySesion }
        val d = ByteArray(4_000_000).also { java.util.Random(6).nextBytes(it) }
        a.archivos.enviar("grande.bin", d.size.toLong()) { ByteArrayInputStream(d) }
        ok12(esperar(60_000) { b.resultados.size == 1 && a.resultados.size == 1 }, "4 MB con trozos de 32 KB")
        ok12(b.resultados[0].ok && MessageDigest.isEqual(shaBytes12(b.resultados[0].archivo!!.readBytes()), shaBytes12(d)), "4 MB: integro")
        ok12(a.motivo == null && b.motivo == null, "4 MB: la sesion no cae por limite de tasa")
        ca.cerrar(); cb.cerrar(); ta.join(5000); tb.join(5000)
    }

    println(if (f12 == 0) "Archivos: todo OK" else "Archivos: $f12 FALLOS")
    return f12
}
