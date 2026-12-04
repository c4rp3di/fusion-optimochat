package com.optimo.chat

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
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
    }

    private lateinit var estado: TextView
    private lateinit var conversacion: TextView
    private lateinit var scroll: ScrollView
    private lateinit var campo: EditText
    private lateinit var botonEnviar: Button
    private lateinit var botonWifi: Button
    private lateinit var botonBle: Button
    private lateinit var botonCancelar: Button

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
                    val ch = Chat(a, alRecibir = { refrescar() }, alCambiarEstado = { _, _ -> refrescar() }, confirmarLectura = false)
                    almacen = a; chat = ch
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
                botonWifi.isEnabled = true; botonBle.isEnabled = true; botonEnviar.isEnabled = true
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
