package com.optimo.chat

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File

/**
 * Chat SIN red con un contacto cercano: Wi-Fi Direct (rapido) o Bluetooth LE (lento, mas compatible). Los dos moviles
 * pulsan el mismo boton a la vez, a pocos metros. Va por el mismo TLS con huellas fijadas que el resto, y los mensajes
 * se guardan cifrados (AlmacenCifrado) y se reenvian en la siguiente sesion si no llegaron. Sin compilar.
 */
class OfflineActivity : Activity() {

    companion object {
        const val EXTRA_ID = "contacto"
        private const val PEDIR_PERMISOS = 41
        private const val ELEGIR_ARCHIVO = 51
        private const val GUARDAR_ARCHIVO = 52
    }

    private lateinit var estado: TextView
    private lateinit var conversacion: TextView
    private lateinit var scroll: ScrollView
    private lateinit var campo: EditText
    private lateinit var botonEnviar: Button
    private lateinit var botonWifi: Button
    private lateinit var botonBle: Button
    private lateinit var botonCancelar: Button

    private lateinit var archivoEstado: TextView
    private lateinit var botonArchivo: Button
    private lateinit var botonCancelarArchivo: Button
    private lateinit var botonGuardar: Button
    private var archivos: Archivos? = null
    private val recibidos = java.util.Collections.synchronizedList(ArrayList<Pair<String, File>>())
    private var guardando: Pair<String, File>? = null
    @Volatile private var idArchivo: String? = null

    private var contacto: Contacto? = null
    private var almacen: AlmacenCifrado? = null
    private var chat: Chat? = null
    @Volatile private var cancelado = false
    @Volatile private var enlace: EnlaceOffline? = null
    @Volatile private var enCurso = false
    private var pendienteBle = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val raiz = Ui.raiz(this)
        raiz.addView(Ui.titulo(this, "Chat sin red"))
        raiz.addView(Ui.texto(this, "Cargando contacto…").also { estado = it })
        botonWifi = Ui.boton(this, "Conectar por Wi‑Fi Direct (rápido)") { iniciar(false) }.apply { isEnabled = false }
        botonBle = Ui.boton(this, "Conectar por Bluetooth (lento)") { iniciar(true) }.apply { isEnabled = false }
        botonCancelar = Ui.boton(this, "Cancelar") { cancelado = true; enlace?.cerrar() }.apply { isEnabled = false }
        raiz.addView(botonWifi, Ui.ancho())
        raiz.addView(botonBle, Ui.ancho())
        raiz.addView(botonCancelar, Ui.ancho())
        botonArchivo = Ui.boton(this, "Enviar un archivo") { elegirArchivo() }.apply { isEnabled = false }
        botonCancelarArchivo = Ui.boton(this, "Cancelar el archivo en curso") { idArchivo?.let { id -> archivos?.cancelar(id) } }.apply { isEnabled = false }
        botonGuardar = Ui.boton(this, "Guardar archivos recibidos") { guardarSiguiente() }.apply { visibility = android.view.View.GONE }
        raiz.addView(botonArchivo, Ui.ancho())
        raiz.addView(botonCancelarArchivo, Ui.ancho())
        raiz.addView(botonGuardar, Ui.ancho())
        raiz.addView(Ui.texto(this, "", 13f).also { archivoEstado = it })
        conversacion = Ui.texto(this, "", 15f)
        scroll = ScrollView(this).apply { addView(conversacion) }
        raiz.addView(scroll, LinearLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val fila = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        campo = Ui.campo(this, "Escribe un mensaje", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        botonEnviar = Ui.boton(this, "Enviar") { enviar() }.apply { isEnabled = false }
        fila.addView(campo, LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        fila.addView(botonEnviar)
        raiz.addView(fila, Ui.ancho())
        setContentView(raiz)

        val id = intent.getStringExtra(EXTRA_ID)
        Thread {
            try {
                val c = id?.let { Servicios.contactos(this).obtener(it) }
                if (c != null) {
                    val a = AlmacenCifrado(FilasSqlite(applicationContext, "chat_${c.id}.db"), SelladorAesGcm(ClaveAlmacen.obtener()))
                    val carpeta = File(cacheDir, "recibidos_${c.id}")
                    carpeta.mkdirs()
                    // Restos de una sesion anterior: lo parcial se borra; lo completo sin guardar se vuelve a ofrecer.
                    carpeta.listFiles().orEmpty().forEach { f ->
                        if (f.name.endsWith(".parte")) f.delete()
                        else if (f.name.contains('-')) recibidos.add(f.name.substringAfter('-') to f)
                    }
                    val ar = Archivos(carpeta, alOferta = { o -> ofertaRecibida(o) }, alProgreso = { p -> progreso(p) }, alTerminar = { r -> terminado(r) })
                    val ch = Chat(a, alRecibir = { refrescar() }, alCambiarEstado = { _, _ -> refrescar() }, confirmarLectura = false, archivos = ar)
                    almacen = a; chat = ch; archivos = ar
                }
                contacto = c
            } catch (e: Exception) {
                runOnUiThread { estado.text = "No se pudo abrir la conversación: ${e.javaClass.simpleName}" }
                return@Thread
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                val c = contacto
                if (c == null) { estado.text = "No se encontró el contacto."; return@runOnUiThread }
                estado.text = "Contacto: ${c.nombre}. Acercad los móviles y pulsad el mismo botón en los dos."
                botonWifi.isEnabled = true; botonBle.isEnabled = true; botonEnviar.isEnabled = true; botonArchivo.isEnabled = true
                actualizarGuardar()
            }
            refrescar()
        }.start()
    }

    private fun permisosNecesarios(ble: Boolean): Array<String> = when {
        ble && Build.VERSION.SDK_INT >= 31 -> arrayOf(
            "android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_ADVERTISE", "android.permission.BLUETOOTH_CONNECT"
        )
        !ble && Build.VERSION.SDK_INT >= 33 -> arrayOf("android.permission.NEARBY_WIFI_DEVICES")
        else -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    private fun iniciar(ble: Boolean) {
        if (enCurso) return
        val faltan = permisosNecesarios(ble).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (faltan.isNotEmpty()) {
            pendienteBle = ble
            requestPermissions(faltan.toTypedArray(), PEDIR_PERMISOS)
            return
        }
        conectar(ble)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != PEDIR_PERMISOS) return
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) conectar(pendienteBle)
        else estado.text = "Sin el permiso no se puede buscar al contacto cerca. " +
            (if (Build.VERSION.SDK_INT < 31 || !pendienteBle) "(Android lo pide como «ubicación»; OptimoChat no la usa ni la guarda.)" else "")
    }

    private fun conectar(ble: Boolean) {
        val c = contacto ?: return
        val ch = chat ?: return
        enCurso = true; cancelado = false
        botonWifi.isEnabled = false; botonBle.isEnabled = false; botonCancelar.isEnabled = true
        val app = applicationContext
        Thread {
            val e: EnlaceOffline = if (ble) BleEnlace(app, c.secreto) else WifiDirectEnlace(app, c.secreto)
            enlace = e
            val motivo = try {
                SesionOffline.ejecutar(
                    e, ch, TlsFijado.contexto(c.huella), Identidad.huella(), c.huella,
                    alEstado = { t -> runOnUiThread { if (!isDestroyed) estado.text = t } },
                    cancelar = { cancelado }
                )
            } catch (ex: Exception) {
                "error: ${ex.javaClass.simpleName}: ${ex.message}"
            } finally {
                try { e.cerrar() } catch (_: Exception) {}
                enlace = null
            }
            enCurso = false
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                estado.text = "Sesión terminada: $motivo. Los mensajes pendientes se enviarán la próxima vez."
                botonWifi.isEnabled = true; botonBle.isEnabled = true; botonCancelar.isEnabled = false
            }
            refrescar()
        }.start()
    }

    private fun tam(n: Long) = Formatter.formatShortFileSize(this, n)

    private fun ofertaRecibida(o: OfertaArchivo) {
        idArchivo = o.id
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            AlertDialog.Builder(this)
                .setTitle("Archivo entrante")
                .setMessage("${contacto?.nombre ?: "Tu contacto"} quiere enviarte «${o.nombre}» (${tam(o.tamano)}).\n\n" +
                    "Solo acepta si lo esperas. No se abre ni se ejecuta; luego eliges dónde guardarlo.")
                .setCancelable(false)
                .setPositiveButton("Aceptar") { _, _ -> Thread { archivos?.responder(o.id, true) }.start() }
                .setNegativeButton("Rechazar") { _, _ -> Thread { archivos?.responder(o.id, false) }.start() }
                .show()
        }
    }

    private fun progreso(p: ProgresoArchivo) {
        idArchivo = p.id
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            botonCancelarArchivo.isEnabled = true
            archivoEstado.text = "${if (p.saliente) "Enviando" else "Recibiendo"} «${p.nombre}»: ${p.hecho * 100 / p.total} % (${tam(p.hecho)} de ${tam(p.total)})"
        }
    }

    private fun terminado(r: ResultadoArchivo) {
        if (r.ok && !r.saliente && r.archivo != null) recibidos.add(r.nombre to r.archivo)
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            botonCancelarArchivo.isEnabled = false
            archivoEstado.text = when {
                r.ok && r.saliente -> "«${r.nombre}» enviado y comprobado."
                r.ok -> "«${r.nombre}» recibido y comprobado. Pulsa «Guardar archivos recibidos»."
                else -> "«${r.nombre}»: ${r.motivo}."
            }
            actualizarGuardar()
        }
    }

    private fun actualizarGuardar() {
        val n = recibidos.size
        botonGuardar.visibility = if (n == 0) android.view.View.GONE else android.view.View.VISIBLE
        botonGuardar.text = "Guardar archivos recibidos ($n)"
    }

    private fun elegirArchivo() {
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), ELEGIR_ARCHIVO
        )
    }

    private fun guardarSiguiente() {
        val siguiente = synchronized(recibidos) { recibidos.firstOrNull() } ?: return
        guardando = siguiente
        startActivityForResult(
            Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, siguiente.first), GUARDAR_ARCHIVO
        )
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri: Uri = data?.data ?: return
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            ELEGIR_ARCHIVO -> {
                var nombre = "archivo"; var tamano = -1L
                try {
                    contentResolver.query(uri, null, null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME); if (i >= 0) nombre = c.getString(i) ?: nombre
                            val j = c.getColumnIndex(OpenableColumns.SIZE); if (j >= 0 && !c.isNull(j)) tamano = c.getLong(j)
                        }
                    }
                } catch (_: Exception) {}
                if (tamano <= 0) { Toast.makeText(this, "No se pudo saber el tamaño del archivo", Toast.LENGTH_LONG).show(); return }
                val ar = archivos ?: return
                Thread {
                    try {
                        ar.enviar(nombre, tamano) { contentResolver.openInputStream(uri) ?: throw java.io.IOException("no se puede abrir") }
                        runOnUiThread { archivoEstado.text = "Ofreciendo «$nombre» a ${contacto?.nombre ?: "tu contacto"}; esperando que acepte…" }
                    } catch (ex: IllegalStateException) {
                        runOnUiThread { Toast.makeText(this, ex.message, Toast.LENGTH_LONG).show() }
                    } catch (ex: IllegalArgumentException) {
                        runOnUiThread { Toast.makeText(this, ex.message, Toast.LENGTH_LONG).show() }
                    }
                }.start()
            }
            GUARDAR_ARCHIVO -> {
                val g = guardando ?: return
                guardando = null
                Thread {
                    val ok = try {
                        contentResolver.openOutputStream(uri)?.use { out -> g.second.inputStream().use { it.copyTo(out) } } != null
                    } catch (_: Exception) { false }
                    if (ok) { g.second.delete(); recibidos.remove(g) }
                    runOnUiThread {
                        Toast.makeText(this, if (ok) "Guardado" else "No se pudo guardar", Toast.LENGTH_SHORT).show()
                        actualizarGuardar()
                    }
                }.start()
            }
        }
    }

    private fun enviar() {
        val ch = chat ?: return
        val t = campo.text.toString().trim()
        if (t.isEmpty()) return
        try {
            Thread { try { ch.enviar(t); refrescar() } catch (ex: IllegalArgumentException) {
                runOnUiThread { Toast.makeText(this, ex.message, Toast.LENGTH_SHORT).show() } } }.start()
            campo.setText("")
        } catch (_: Exception) {}
    }

    private fun refrescar() {
        val a = almacen ?: return
        val nombre = contacto?.nombre ?: "Contacto"
        Thread {
            val texto = try {
                a.historial(300).joinToString("\n\n") { en ->
                    if (en.propio) {
                        val marca = when (en.estado) {
                            Estado.PENDIENTE -> "  (pendiente)"
                            Estado.ENVIADO -> "  ✓"
                            Estado.ENTREGADO, Estado.LEIDO -> "  ✓✓"
                        }
                        "Yo: ${en.mensaje.cuerpo}$marca"
                    } else "$nombre: ${en.mensaje.cuerpo}"
                }
            } catch (_: Exception) { "" }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                conversacion.text = texto
                scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
            }
        }.start()
    }

    override fun onDestroy() {
        cancelado = true
        try { enlace?.cerrar() } catch (_: Exception) {}
        super.onDestroy()
    }
}
