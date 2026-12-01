package com.optimo.chat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class WifiDirectManager(private val contexto: Context) {
    private val manager = contexto.getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
    private val canal = manager.initialize(contexto, contexto.mainLooper, null)
    private val latch = CountDownLatch(1)
    @Volatile private var socketResultado: Socket? = null
    @Volatile private var error: String? = null

    private val receptor = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val info = i.getParcelableExtra<WifiP2pInfo>(WifiP2pManager.EXTRA_WIFI_P2P_INFO)
                    if (info?.groupFormed == true) {
                        if (info.isGroupOwner) abrirServidor(info.groupOwnerAddress)
                        else conectarCliente(info.groupOwnerAddress)
                    }
                }
            }
        }
    }

    init {
        val filtro = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
        }
        contexto.registerReceiver(receptor, filtro)
    }

    fun descubrir(alEncontrado: (WifiP2pDevice) -> Unit) {
        manager.discoverPeers(canal, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {}
            override fun onFailure(reason: Int) { error = "fallo discoverPeers: $reason" }
        })
        manager.requestPeers(canal) { lista -> lista.deviceList.forEach { alEncontrado(it) } }
    }

    fun conectar(dispositivo: WifiP2pDevice, plazoMs: Long, alListo: (Socket?) -> Unit) {
        val config = WifiP2pConfig().apply { deviceAddress = dispositivo.deviceAddress }
        manager.connect(canal, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Thread {
                    val ok = latch.await(plazoMs, TimeUnit.MILLISECONDS)
                    alListo(if (ok) socketResultado else null)
                }.start()
            }
            override fun onFailure(reason: Int) {
                error = "fallo connect: $reason"
                alListo(null)
            }
        })
    }

    private fun abrirServidor(ipGrupo: InetAddress) {
        Thread {
            try {
                val server = ServerSocket(PUERTO, 1, ipGrupo)
                val s = server.accept()
                socketResultado = s
                latch.countDown()
            } catch (e: Exception) { error = "servidor P2P: ${e.message}" }
        }.start()
    }

    private fun conectarCliente(ipGrupo: InetAddress) {
        Thread {
            try {
                val s = Socket()
                s.connect(InetSocketAddress(ipGrupo, PUERTO), 10000)
                socketResultado = s
                latch.countDown()
            } catch (e: Exception) { error = "cliente P2P: ${e.message}" }
        }.start()
    }

    fun cerrar() {
        try { contexto.unregisterReceiver(receptor) } catch (_: Exception) {}
        try { manager.removeGroup(canal, null) } catch (_: Exception) {}
    }

    companion object { const val PUERTO = 47476 }
}
