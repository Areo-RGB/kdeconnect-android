/*
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.remoteapi

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.util.Log
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.kde.kdeconnect.BackgroundService
import org.kde.kdeconnect.KdeConnect
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.helpers.ThreadHelper
import java.util.concurrent.ConcurrentHashMap

/**
 * Lets Training Hub ([CLIENT_PACKAGE]) on this device use KDE Connect's paired devices: list them, send them any
 * packet and receive theirs. Bind with action [ACTION] and talk through a [Messenger]; packets cross as KDE
 * Connect's own JSON. Every message a client sends has its [Messenger] in `replyTo`.
 *
 * In:  [MSG_REGISTER] (`types`: packet types to receive), [MSG_REFRESH] (look for devices again; with
 *      `device`, drop that device's links first: one over a Wi-Fi the device left looks alive for a minute),
 *      [MSG_SEND] (`device`: id, `packet`: JSON).
 * Out: [MSG_DEVICES] (`devices`: JSON array of `{id, name, reachable, accepts}`, on registering and on changes),
 *      [MSG_PACKET] (`device`, `packet`).
 */
class RemoteApiService : Service() {
    private val handler = Handler(Looper.getMainLooper()) { message ->
        onMessage(message)
        true
    }
    private val messenger = Messenger(handler)

    override fun onCreate() {
        super.onCreate()
        BackgroundService.Start(this)
        KdeConnect.getInstance().addDeviceListChangedCallback(TAG) { handler.post(::sendDevicesToAll) }
    }

    override fun onBind(intent: Intent): IBinder? = messenger.binder

    override fun onUnbind(intent: Intent): Boolean {
        clients.clear()
        return false
    }

    override fun onDestroy() {
        KdeConnect.getInstance().removeDeviceListChangedCallback(TAG)
        clients.clear()
        super.onDestroy()
    }

    private fun onMessage(message: Message) {
        if (packageManager.getPackagesForUid(message.sendingUid)?.contains(CLIENT_PACKAGE) != true) {
            Log.w(TAG, "Ignoring message from uid ${message.sendingUid}")
            return
        }
        val client = message.replyTo ?: return
        when (message.what) {
            MSG_REGISTER -> {
                clients[client] = message.data.getStringArray("types").orEmpty().toSet()
                send(client, MSG_DEVICES, devicesBundle())
            }
            MSG_REFRESH -> {
                val device = KdeConnect.getInstance().getDevice(message.data.getString("device"))
                ThreadHelper.runOnNewThread {
                    device?.disconnect()
                    BackgroundService.ForceRefreshConnections(this)
                }
            }
            MSG_SEND -> {
                val device = KdeConnect.getInstance().getDevice(message.data.getString("device"))
                val packet = message.data.getString("packet")
                if (device == null || !device.isPaired || packet == null) return
                try {
                    device.sendPacket(NetworkPacket.unserialize(packet))
                } catch (e: SerializationException) {
                    Log.e(TAG, "Not a packet: $packet", e)
                }
            }
        }
    }

    private fun sendDevicesToAll() {
        val devices = devicesBundle()
        clients.keys.forEach { send(it, MSG_DEVICES, devices) }
    }

    private fun devicesBundle(): Bundle {
        val devices = KdeConnect.getInstance().devices.values.filter { it.isPaired }.map { device ->
            buildJsonObject {
                put("id", device.deviceId)
                put("name", device.name)
                put("reachable", device.isReachable)
                put("accepts", JsonArray(device.deviceInfo.incomingCapabilities.orEmpty().map(::JsonPrimitive)))
            }
        }
        return Bundle().apply { putString("devices", JsonArray(devices).toString()) }
    }

    companion object {
        private const val TAG = "RemoteApiService"
        const val ACTION = "org.kde.kdeconnect.REMOTE_API"
        private const val CLIENT_PACKAGE = "com.paul.combined"

        private const val MSG_REGISTER = 1
        private const val MSG_REFRESH = 2
        private const val MSG_SEND = 3
        private const val MSG_DEVICES = 10
        private const val MSG_PACKET = 11

        /** Registered clients and the packet types they receive. */
        private val clients = ConcurrentHashMap<Messenger, Set<String>>()

        /** Forwards a packet received from a paired device to the clients that asked for its type. */
        fun onPacketReceived(deviceId: String, np: NetworkPacket) {
            val receivers = clients.filterValues { np.type in it }.keys
            if (receivers.isEmpty()) return
            val data = Bundle().apply {
                putString("device", deviceId)
                putString("packet", np.serialize())
            }
            receivers.forEach { send(it, MSG_PACKET, data) }
        }

        private fun send(client: Messenger, what: Int, data: Bundle) {
            try {
                client.send(Message.obtain(null, what).apply { this.data = data })
            } catch (e: RemoteException) {
                clients.remove(client) // The app is gone
            }
        }
    }
}
