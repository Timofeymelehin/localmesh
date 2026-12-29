package com.localmesh.messenger.transport

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.localmesh.messenger.protocol.TransportType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

/**
 * Offline LAN transport using Android NsdManager (mDNS) discovery + length-prefixed TCP sockets.
 * Works on any shared Wi-Fi router or phone hotspot with ZERO internet access.
 */
class LanTransport(private val context: Context) : MessageTransport {
    override val type: TransportType = TransportType.LAN

    private val _status = MutableStateFlow(TransportStatus.STOPPED)
    override val status: StateFlow<TransportStatus> = _status.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<Map<String, DiscoveredPeer>>(emptyMap())
    override val discoveredPeers: StateFlow<Map<String, DiscoveredPeer>> = _discoveredPeers.asStateFlow()

    private val _incomingPackets = MutableSharedFlow<IncomingPacket>(extraBufferCapacity = 64)
    override val incomingPackets: SharedFlow<IncomingPacket> = _incomingPackets.asSharedFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nsdManager: NsdManager? = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val serviceNameToPeerId = ConcurrentHashMap<String, String>()
    private val peerAddresses = ConcurrentHashMap<String, Pair<String, Int>>()

    private var serverSocket: ServerSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var localPeerId: String = ""
    private var registeredServiceName: String = ""

    @Synchronized
    override fun start(localPeerId: String, displayName: String, publicKeyBase64: String) {
        if (_status.value == TransportStatus.ACTIVE || _status.value == TransportStatus.STARTING) return
        if (nsdManager == null) {
            _status.value = TransportStatus.UNAVAILABLE
            return
        }

        this.localPeerId = localPeerId
        _status.value = TransportStatus.STARTING

        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifiManager?.createMulticastLock("localmesh_mdns")?.apply {
                setReferenceCounted(false)
                acquire()
            }

            val server = ServerSocket(0)
            serverSocket = server
            val listenPort = server.localPort

            scope.launch { acceptLoop(server) }
            registerService(listenPort, localPeerId, displayName, publicKeyBase64)
            startDiscovery()
            _status.value = TransportStatus.ACTIVE
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start LAN transport", e)
            stop()
            _status.value = TransportStatus.ERROR
        }
    }

    @Synchronized
    override fun stop() {
        try {
            registrationListener?.let { nsdManager?.unregisterService(it) }
        } catch (_: Exception) {}
        try {
            discoveryListener?.let { nsdManager?.stopServiceDiscovery(it) }
        } catch (_: Exception) {}
        registrationListener = null
        discoveryListener = null

        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null

        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {}
        multicastLock = null

        serviceNameToPeerId.clear()
        peerAddresses.clear()
        _discoveredPeers.value = emptyMap()
        _status.value = TransportStatus.STOPPED
    }

    fun registerKnownLanAddress(peerId: String, host: String, port: Int) {
        if (peerId != localPeerId && host.isNotBlank() && port > 0) {
            peerAddresses[peerId] = host to port
        }
    }

    override suspend fun send(targetPeerId: String, messageId: String, packetJson: String): Boolean {
        val addr = peerAddresses[targetPeerId] ?: return false
        return withContext(Dispatchers.IO) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(addr.first, addr.second), CONNECT_TIMEOUT_MS)
                    socket.soTimeout = READ_WRITE_TIMEOUT_MS
                    val out = DataOutputStream(socket.getOutputStream())
                    val bytes = packetJson.toByteArray(StandardCharsets.UTF_8)
                    out.writeInt(bytes.size)
                    out.write(bytes)
                    out.flush()
                }
                true
            } catch (e: Exception) {
                Log.w(TAG, "LAN send to $targetPeerId (${addr.first}:${addr.second}) failed: ${e.message}")
                false
            }
        }
    }

    private fun acceptLoop(server: ServerSocket) {
        while (!server.isClosed) {
            try {
                val client = server.accept()
                scope.launch { handleClient(client) }
            } catch (_: Exception) {
                if (server.isClosed) break
            }
        }
    }

    private suspend fun handleClient(socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = READ_WRITE_TIMEOUT_MS
                val input = DataInputStream(s.getInputStream())
                val len = input.readInt()
                if (len <= 0 || len > MAX_FRAME_BYTES) return
                val buf = ByteArray(len)
                input.readFully(buf)
                val json = String(buf, StandardCharsets.UTF_8)
                _incomingPackets.emit(
                    IncomingPacket(
                        fromPeerId = null,
                        packetJson = json,
                        transport = TransportType.LAN,
                    )
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "LAN receive error: ${e.message}")
        }
    }

    private fun registerService(port: Int, peerId: String, displayName: String, publicKeyBase64: String) {
        val info = NsdServiceInfo().apply {
            serviceName = "LocalMesh_${peerId.replace("-", "").take(10)}"
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("peerId", peerId)
            setAttribute("name", displayName.take(40))
            // Keep TXT attribute compact; peers can also read pk from WireEnvelope or invite
            if (publicKeyBase64.length <= 200) {
                setAttribute("pk", publicKeyBase64)
            }
        }
        registeredServiceName = info.serviceName

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                registeredServiceName = serviceInfo.serviceName
                Log.i(TAG, "Registered mDNS service: ${serviceInfo.serviceName}")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS registration failed: $errorCode")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {}
            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = listener
        nsdManager?.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    private fun startDiscovery() {
        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS startDiscovery failed: $errorCode")
                _status.value = TransportStatus.ERROR
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String) {
                Log.i(TAG, "mDNS discovery started")
            }

            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType != SERVICE_TYPE && !serviceInfo.serviceType.startsWith("_localmesh._tcp")) return
                if (serviceInfo.serviceName == registeredServiceName) return
                resolveService(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val peerId = serviceNameToPeerId.remove(serviceInfo.serviceName) ?: return
                peerAddresses.remove(peerId)
                _discoveredPeers.value = _discoveredPeers.value - peerId
            }
        }
        discoveryListener = listener
        nsdManager?.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
    }

    @Suppress("DEPRECATION")
    private fun resolveService(serviceInfo: NsdServiceInfo) {
        try {
            nsdManager?.resolveService(
                serviceInfo,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                        Log.w(TAG, "mDNS resolve failed for ${info.serviceName}: $errorCode")
                    }

                    override fun onServiceResolved(info: NsdServiceInfo) {
                        val attrs = info.attributes
                        val peerId = attrs["peerId"]?.let { String(it, StandardCharsets.UTF_8) } ?: return
                        if (peerId == localPeerId) return
                        val name = attrs["name"]?.let { String(it, StandardCharsets.UTF_8) } ?: peerId
                        val pk = attrs["pk"]?.let { String(it, StandardCharsets.UTF_8) }
                        val host = info.host?.hostAddress ?: return
                        val port = info.port
                        if (port <= 0) return

                        serviceNameToPeerId[info.serviceName] = peerId
                        peerAddresses[peerId] = host to port
                        val peer = DiscoveredPeer(
                            peerId = peerId,
                            displayName = name,
                            publicKeyBase64 = pk,
                            transport = TransportType.LAN,
                            lanHost = host,
                            lanPort = port,
                            lastSeenMs = System.currentTimeMillis(),
                        )
                        _discoveredPeers.value = _discoveredPeers.value + (peerId to peer)
                    }
                },
            )
        } catch (e: Exception) {
            Log.w(TAG, "mDNS resolveService threw: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "LanTransport"
        private const val SERVICE_TYPE = "_localmesh._tcp."
        private const val CONNECT_TIMEOUT_MS = 4000
        private const val READ_WRITE_TIMEOUT_MS = 10000
        private const val MAX_FRAME_BYTES = 10 * 1024 * 1024
    }
}
