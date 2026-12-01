package com.optimo.chat

import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Context
import android.os.ParcelUuid
import java.util.UUID

class BleManager(private val contexto: Context) {
    companion object {
        val SERVICIO_UUID: UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb")
        val CARACTERISTICA_UUID: UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
    }

    private val adapter = BluetoothAdapter.getDefaultAdapter()
    @Volatile var gatt: BluetoothGatt? = null
    @Volatile var caracteristica: BluetoothGattCharacteristic? = null

    fun escanear(alEncontrado: (ScanResult) -> Unit) {
        val scanner = adapter?.bluetoothLeScanner ?: return
        val filtro = android.bluetooth.le.ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(SERVICIO_UUID)).build()
        val settings = android.bluetooth.le.ScanSettings.Builder()
            .setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(listOf(filtro), settings, object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) { alEncontrado(result) }
        })
    }

    fun conectar(dispositivo: BluetoothDevice, alListo: (BluetoothGatt?) -> Unit) {
        gatt = dispositivo.connectGatt(contexto, false, object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) g.requestMtu(185)
                else if (newState == BluetoothProfile.STATE_DISCONNECTED) alListo(null)
            }
            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { g.discoverServices() }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                val servicio = g.getService(SERVICIO_UUID) ?: return alListo(null)
                val car = servicio.getCharacteristic(CARACTERISTICA_UUID) ?: return alListo(null)
                caracteristica = car
                g.setCharacteristicNotification(car, true)
                alListo(g)
            }
        })
    }

    fun enviar(datos: ByteArray): Boolean {
        val car = caracteristica ?: return false
        car.value = datos
        return gatt?.writeCharacteristic(car) == true
    }

    fun cerrar() {
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null; caracteristica = null
    }
}
