package com.optimo.chat

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Enlace Bluetooth LE entre dos moviles cercanos, sin red. Quien tiene la huella menor hace de PERIFERICO (servidor
 * GATT que anuncia un servicio cuyo UUID sale del secreto del contacto); el otro escanea con ese UUID, conecta,
 * negocia MTU y activa notificaciones. Los bytes viajan en una sola caracteristica: el central escribe (sin respuesta)
 * y el periferico notifica. Encima va el TLS de siempre, asi que la privacidad no depende de Bluetooth.
 *
 * Permisos (los pide OfflineActivity): API 31+ BLUETOOTH_SCAN/ADVERTISE/CONNECT; antes, ubicacion. Sin compilar.
 * La velocidad es baja (unos pocos KB/s): vale para texto, no para ficheros.
 */
@SuppressLint("MissingPermission")
class BleEnlace(private val ctx: Context, secreto: ByteArray) : EnlaceOffline {

    private val uuidServicio: UUID = UUID.fromString(Etiquetas.uuidBle(secreto))
    private val uuidCaracteristica: UUID = UUID.fromString(Etiquetas.uuidBle(secreto + byteArrayOf(1)))
    private val uuidCccd: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private val manager = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

    @Volatile private var canal: CanalPaquetes? = null
    @Volatile private var servidorGatt: BluetoothGattServer? = null
    @Volatile private var clienteGatt: BluetoothGatt? = null
    @Volatile private var anunciante: android.bluetooth.le.BluetoothLeAdvertiser? = null
    @Volatile private var escaner: android.bluetooth.le.BluetoothLeScanner? = null
    @Volatile private var callbackAnuncio: AdvertiseCallback? = null
    @Volatile private var callbackEscaneo: ScanCallback? = null
    @Volatile private var cerrado = false

    /** Tamano util de paquete: MTU negociada menos 3 bytes de cabecera ATT (23 por defecto -> 20). */
    @Volatile private var carga = 20

    override fun abrir(plazoMs: Long, servidor: Boolean, cancelar: () -> Boolean): Canal? {
        val adaptador = manager.adapter ?: throw IOException("Este movil no tiene Bluetooth")
        if (!adaptador.isEnabled) throw IOException("El Bluetooth esta apagado")
        return if (servidor) abrirPeriferico(plazoMs, cancelar) else abrirCentral(plazoMs, cancelar)
    }

    // ---------------------------------------------------------------- periferico

    private fun abrirPeriferico(plazoMs: Long, cancelar: () -> Boolean): Canal? {
        val conectado = CountDownLatch(1)
        val listo = CountDownLatch(1) // el central activo las notificaciones (descriptor escrito)
        val salida = Semaphore(0)
        val dispositivo = java.util.concurrent.atomic.AtomicReference<BluetoothDevice?>(null)
        val servicioListo = CountDownLatch(1)
        val caract = BluetoothGattCharacteristic(
            uuidCaracteristica,
            BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_WRITE
        )
        caract.addDescriptor(BluetoothGattDescriptor(uuidCccd, BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE))
        val servicio = BluetoothGattService(uuidServicio, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply { addCharacteristic(caract) }

        val cb = object : BluetoothGattServerCallback() {
            override fun onConnectionStateChange(d: BluetoothDevice, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (dispositivo.compareAndSet(null, d)) conectado.countDown()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED && d == dispositivo.get()) {
                    salida.release(1000)
                    canal?.finRemoto()
                }
            }
            override fun onMtuChanged(d: BluetoothDevice, mtu: Int) { carga = maxOf(20, mtu - 3) }
            override fun onDescriptorWriteRequest(
                d: BluetoothDevice, requestId: Int, desc: BluetoothGattDescriptor, preparada: Boolean,
                responder: Boolean, offset: Int, valor: ByteArray?
            ) {
                if (responder) servidorGatt?.sendResponse(d, requestId, android.bluetooth.BluetoothGatt.GATT_SUCCESS, offset, valor)
                if (d == dispositivo.get() && valor != null && valor.isNotEmpty() && valor[0].toInt() != 0) listo.countDown()
            }
            override fun onCharacteristicWriteRequest(
                d: BluetoothDevice, requestId: Int, c: BluetoothGattCharacteristic, preparada: Boolean,
                responder: Boolean, offset: Int, valor: ByteArray?
            ) {
                if (responder) servidorGatt?.sendResponse(d, requestId, android.bluetooth.BluetoothGatt.GATT_SUCCESS, offset, valor)
                if (d == dispositivo.get() && valor != null) canal?.recibirPaquete(valor.copyOf())
            }
            override fun onNotificationSent(d: BluetoothDevice, status: Int) { salida.release() }
            override fun onServiceAdded(status: Int, s: BluetoothGattService) { servicioListo.countDown() }
        }

        val servidor = manager.openGattServer(ctx, cb) ?: throw IOException("No se pudo abrir el servidor Bluetooth")
        servidorGatt = servidor
        servidor.addService(servicio)
        if (!servicioListo.await(5, TimeUnit.SECONDS)) { cerrarTodo(); throw IOException("El servicio Bluetooth no se registro") }

        val anuncio = adaptador().bluetoothLeAdvertiser ?: throw IOException("Este movil no puede anunciar por Bluetooth LE")
        anunciante = anuncio
        val fallo = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val cbA = object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) { fallo.set("codigo $errorCode") }
        }
        callbackAnuncio = cbA
        anuncio.startAdvertising(
            AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setConnectable(true).setTimeout(0).build(),
            AdvertiseData.Builder().setIncludeDeviceName(false).addServiceUuid(ParcelUuid(uuidServicio)).build(),
            cbA
        )

        val fin = System.currentTimeMillis() + plazoMs
        while (!conectado.await(200, TimeUnit.MILLISECONDS)) {
            if (cancelar() || cerrado || System.currentTimeMillis() > fin) { cerrarTodo(); return null }
            fallo.get()?.let { cerrarTodo(); throw IOException("No se pudo anunciar por Bluetooth ($it)") }
        }
        try { anuncio.stopAdvertising(cbA) } catch (_: Exception) {}
        while (!listo.await(200, TimeUnit.MILLISECONDS)) {
            if (cancelar() || cerrado || System.currentTimeMillis() > fin) { cerrarTodo(); return null }
        }
        val dev = dispositivo.get() ?: run { cerrarTodo(); return null }
        val c = CanalPaquetes({ carga }) { p ->
            if (cerrado) throw IOException("Bluetooth cerrado")
            caract.value = p
            @Suppress("DEPRECATION")
            val ok = servidor.notifyCharacteristicChanged(dev, caract, false)
            if (!ok) throw IOException("Notificacion Bluetooth rechazada")
            if (!salida.tryAcquire(5, TimeUnit.SECONDS)) throw IOException("Bluetooth sin respuesta")
        }
        canal = c
        return c
    }

    private fun adaptador() = manager.adapter

    // ---------------------------------------------------------------- central

    private fun abrirCentral(plazoMs: Long, cancelar: () -> Boolean): Canal? {
        val escanner = adaptador().bluetoothLeScanner ?: throw IOException("Este movil no puede escanear Bluetooth LE")
        escaner = escanner
        val encontrado = java.util.concurrent.atomic.AtomicReference<BluetoothDevice?>(null)
        val cbE = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) { encontrado.compareAndSet(null, r.device) }
            override fun onScanFailed(errorCode: Int) { fallo = "codigo $errorCode" }
        }
        callbackEscaneo = cbE
        escanner.startScan(
            listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(uuidServicio)).build()),
            ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
            cbE
        )
        val fin = System.currentTimeMillis() + plazoMs
        while (encontrado.get() == null) {
            if (cancelar() || cerrado || System.currentTimeMillis() > fin) { cerrarTodo(); return null }
            fallo?.let { cerrarTodo(); throw IOException("No se pudo escanear por Bluetooth ($it)") }
            Thread.sleep(150)
        }
        try { escanner.stopScan(cbE) } catch (_: Exception) {}

        val listo = CountDownLatch(1)
        val error = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val escritura = Semaphore(0)
        val caractRef = java.util.concurrent.atomic.AtomicReference<BluetoothGattCharacteristic?>(null)
        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                    if (!g.requestMtu(247)) g.discoverServices()
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                    error.compareAndSet(null, "conexion Bluetooth perdida (estado $status)")
                    listo.countDown(); escritura.release(1000)
                    canal?.finRemoto()
                }
            }
            override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) carga = maxOf(20, mtu - 3)
                g.discoverServices()
            }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                val car = g.getService(uuidServicio)?.getCharacteristic(uuidCaracteristica)
                if (status != BluetoothGatt.GATT_SUCCESS || car == null) { error.compareAndSet(null, "servicio no encontrado"); listo.countDown(); return }
                caractRef.set(car)
                car.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                g.setCharacteristicNotification(car, true)
                val desc = car.getDescriptor(uuidCccd)
                if (desc == null) { error.compareAndSet(null, "sin descriptor de notificaciones"); listo.countDown(); return }
                @Suppress("DEPRECATION")
                run {
                    desc.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    if (!g.writeDescriptor(desc)) { error.compareAndSet(null, "no se pudieron activar las notificaciones"); listo.countDown() }
                }
            }
            override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) error.compareAndSet(null, "notificaciones rechazadas ($status)")
                listo.countDown()
            }
            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION")
                val v = c.value
                if (v != null) canal?.recibirPaquete(v.copyOf())
            }
            override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) error.compareAndSet(null, "escritura rechazada ($status)")
                escritura.release()
            }
        }
        // El canal debe existir antes de que lleguen notificaciones.
        val gattRef = java.util.concurrent.atomic.AtomicReference<BluetoothGatt?>(null)
        val c = CanalPaquetes({ carga }) { p ->
            val g = gattRef.get() ?: throw IOException("Bluetooth no conectado")
            val car = caractRef.get() ?: throw IOException("Bluetooth no listo")
            if (cerrado) throw IOException("Bluetooth cerrado")
            error.get()?.let { throw IOException(it) }
            @Suppress("DEPRECATION")
            car.value = p
            @Suppress("DEPRECATION")
            if (!g.writeCharacteristic(car)) throw IOException("Escritura Bluetooth rechazada")
            if (!escritura.tryAcquire(5, TimeUnit.SECONDS)) throw IOException("Bluetooth sin respuesta")
            error.get()?.let { throw IOException(it) }
        }
        canal = c
        val dispositivo = encontrado.get()!!
        val g = dispositivo.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
        gattRef.set(g)
        clienteGatt = g
        val restante = (fin - System.currentTimeMillis()).coerceAtLeast(10_000)
        var ok = false
        val limite = System.currentTimeMillis() + restante
        while (System.currentTimeMillis() < limite) {
            if (listo.await(200, TimeUnit.MILLISECONDS)) { ok = true; break }
            if (cancelar() || cerrado) break
        }
        if (!ok || error.get() != null) {
            val e = error.get()
            cerrarTodo()
            if (e != null) throw IOException(e)
            return null
        }
        return c
    }

    @Volatile private var fallo: String? = null

    private fun cerrarTodo() {
        cerrado = true
        try { callbackAnuncio?.let { anunciante?.stopAdvertising(it) } } catch (_: Exception) {}
        try { callbackEscaneo?.let { escaner?.stopScan(it) } } catch (_: Exception) {}
        try { clienteGatt?.disconnect() } catch (_: Exception) {}
        try { clienteGatt?.close() } catch (_: Exception) {}
        try { servidorGatt?.close() } catch (_: Exception) {}
        canal?.cerrar()
    }

    override fun cerrar() { cerrarTodo() }
}
