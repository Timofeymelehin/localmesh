package com.localmesh.messenger.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import com.localmesh.messenger.data.local.AppDatabase
import com.localmesh.messenger.data.local.AttachmentStorage
import com.localmesh.messenger.sync.MessengerEngine
import com.localmesh.messenger.transport.LanTransport
import com.localmesh.messenger.transport.NearbyP2pTransport
import com.localmesh.messenger.transport.RelayTransport
import com.localmesh.messenger.update.AppUpdater

class AppContainer(context: Context) {
    val database = AppDatabase.getInstance(context)
    val attachmentStorage = AttachmentStorage(context)
    val lanTransport = LanTransport(context)
    val nearbyTransport = NearbyP2pTransport(context)
    val relayTransport = RelayTransport(context)
    val appUpdater = AppUpdater(context)

    val engine = MessengerEngine(
        profileDao = database.profileDao(),
        peerDao = database.peerDao(),
        conversationDao = database.conversationDao(),
        messageDao = database.messageDao(),
        outboxDao = database.outboxDao(),
        meshRelayDao = database.meshRelayDao(),
        attachmentStorage = attachmentStorage,
        lanTransport = lanTransport,
        nearbyTransport = nearbyTransport,
        relayTransport = relayTransport,
    )

    init {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        try {
            cm?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    engine.onNetworkAvailable()
                }
            })
        } catch (_: Exception) {
            // Gracefully ignore if platform restricts network callback
        }
    }
}
