package com.optimo.chat

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import java.io.IOException
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class CanalBle(
    private val gatt: BluetoothGatt,
    private val caracteristica: BluetoothGattCharacteristic
) : Canal {
    private val cola = ArrayDeque<ByteArray>()
    private val lock = ReentrantLock()
    private val hayDatos = lock.newCondition()
    private val bufferRx = java.io.ByteArrayOutputStream()
    @Volatile private var cerrado = false

    companion object {
        const val MTU = 180
        const val HEADER = 4
    }

    override fun escribir(b: ByteArray, desde: Int, largo: Int) {
        if (cerrado) throw IOException("CanalBle cerrado")
        var offset = desde
        var seq = 0
        while (offset < desde + largo) {
            val trozo = minOf(MTU - HEADER, desde + largo - offset)
            val paquete = ByteArray(HEADER + trozo)
            paquete[0] = (seq shr 8).toByte(); paquete[1] = seq.toByte()
            paquete[2] = (trozo shr 8).toByte(); paquete[3] = trozo.toByte()
            System.arraycopy(b, offset, paquete, HEADER, trozo)
            lock.withLock { cola.addLast(paquete); hayDatos.signalAll() }
            offset += trozo; seq++
        }
    }

    fun fragmentoRecibido(datos: ByteArray) {
        if (datos.size < HEADER) return
        val len = ((datos[2].toInt() and 0xFF) shl 8) or (datos[3].toInt() and 0xFF)
        if (datos.size < HEADER + len) return
        lock.withLock { bufferRx.write(datos, HEADER, len); hayDatos.signalAll() }
    }

    override fun leer(b: ByteArray, desde: Int, largo: Int): Int {
        lock.withLock {
            while (bufferRx.size() == 0 && !cerrado) hayDatos.await()
            if (cerrado && bufferRx.size() == 0) return -1
            val n = minOf(largo, bufferRx.size())
            val datos = bufferRx.toByteArray()
            System.arraycopy(datos, 0, b, desde, n)
            val resto = datos.copyOfRange(n, datos.size)
            bufferRx.reset()
            bufferRx.write(resto)
            return n
        }
    }

    override fun cerrar() {
        cerrado = true
        lock.withLock { hayDatos.signalAll() }
        try { gatt.close() } catch (_: Exception) {}
    }
}
