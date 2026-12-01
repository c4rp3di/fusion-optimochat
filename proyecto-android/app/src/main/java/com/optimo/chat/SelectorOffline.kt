package com.optimo.chat

import android.bluetooth.BluetoothGatt
import android.content.Context
import java.util.concurrent.TimeUnit

class SelectorOffline(private val contexto: Context, private val huellaPar: ByteArray) {
    private val wifiDirect = WifiDirectManager(contexto)
    private val ble = BleManager(contexto)

    fun abrirCanal(plazoMs: Long): Canal? {
        val socket = wifiDirect.conectarYEsperar(plazoMs / 2)
        if (socket != null) { wifiDirect.cerrar(); return CanalWifiDirect(socket) }
        wifiDirect.cerrar()

        val gatt = ble.conectarYEsperar(plazoMs / 2)
        if (gatt != null && ble.caracteristica != null) return CanalBle(gatt, ble.caracteristica!!)
        ble.cerrar()
        return null
    }

    fun cerrar() { wifiDirect.cerrar(); ble.cerrar() }
}

fun WifiDirectManager.conectarYEsperar(plazoMs: Long): java.net.Socket? {
    var resultado: java.net.Socket? = null
    val latch = java.util.concurrent.CountDownLatch(1)
    descubrir { dispositivo ->
        conectar(dispositivo, plazoMs) { s -> resultado = s; latch.countDown() }
    }
    latch.await(plazoMs, TimeUnit.MILLISECONDS)
    return resultado
}

fun BleManager.conectarYEsperar(plazoMs: Long): BluetoothGatt? {
    var resultado: BluetoothGatt? = null
    val latch = java.util.concurrent.CountDownLatch(1)
    escanear { r -> conectar(r.device) { g -> resultado = g; latch.countDown() } }
    latch.await(plazoMs, TimeUnit.MILLISECONDS)
    return resultado
}
