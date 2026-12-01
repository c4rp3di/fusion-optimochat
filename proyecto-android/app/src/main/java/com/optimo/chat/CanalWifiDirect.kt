package com.optimo.chat

import java.io.IOException
import java.net.Socket

class CanalWifiDirect(private val socket: Socket) : Canal {
    private val entrada = socket.getInputStream()
    private val salida = socket.getOutputStream()
    @Volatile private var cerrado = false

    override fun leer(b: ByteArray, desde: Int, largo: Int): Int {
        if (cerrado) return -1
        val n = entrada.read(b, desde, largo)
        if (n < 0) { cerrado = true; return -1 }
        return n
    }

    override fun escribir(b: ByteArray, desde: Int, largo: Int) {
        if (cerrado) throw IOException("CanalWifiDirect cerrado")
        salida.write(b, desde, largo)
        salida.flush()
    }

    override fun cerrar() {
        cerrado = true
        try { socket.close() } catch (_: Exception) {}
    }
}
