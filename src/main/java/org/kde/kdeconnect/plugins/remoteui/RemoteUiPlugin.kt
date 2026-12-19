/*
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.remoteui

import android.content.Intent
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.KdeConnectAccessibilityService
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.plugins.Plugin
import org.kde.kdeconnect.plugins.PluginFactory.LoadablePlugin
import org.kde.kdeconnect_tp.R

/**
 * Lets a paired device read and press another app's UI by view id, through [KdeConnectAccessibilityService].
 * Complements the mouse receiver, which only knows blind coordinates and the global buttons.
 *
 * Requests ([PACKET_TYPE_REQUEST]) carry an `action` and the `package` it is about:
 *  - `watch`: answer with the package's UI now, and again whenever it changes in the next [WATCH_LEASE_MS].
 *    With `ids` (a list of view ids) the answer has only those nodes and the ones with a text.
 *  - `click`: press the node with view id `viewId` (without the `package:id/` prefix).
 *    For a toggle, `ifVisible` or `ifHidden` names a view that tells its current state. The press is left out when
 *    that does not hold, or when the same press was just made: a late or repeated request cannot toggle it back.
 *  - `launch`: bring the package to the front.
 *
 * A request can carry a number `seq`. States repeat the last one handled, so the other side knows which of its
 * presses a state already shows.
 *
 * Bluetooth can be slower than a UI changes, so only one state is on its way at a time, and the next one is read
 * when it has left: a state is never older than one transfer.
 *
 * The UI is sent as [PACKET_TYPE_STATE]: `seq`, `package`, `accessibility` (our service runs), `installed`, `open` (has a
 * window on screen) and `nodes`, the nodes that have an id or a text: `{id, text, visible, parent}`, where
 * `parent` is the index of the closest ancestor in the same list.
 */
@LoadablePlugin
class RemoteUiPlugin : Plugin() {
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    // Only touched from the handler thread, except watched (read for every accessibility event)
    @Volatile
    private var watched: String? = null
    private var watchUntil = 0L
    private var lastSent: JsonObject? = null
    private var lastSeq = 0
    private var wantedIds: Set<String>? = null
    private var lastGuard: String? = null
    private var lastGuardedClickMs = 0L
    private var sending = false
    private var sendAgain = false
    private var forceAgain = false

    private val eventListener: (AccessibilityEvent) -> Unit = { event ->
        val packageName = watched
        if (packageName != null && event.packageName == packageName) {
            handler?.let { if (!it.hasCallbacks(sendIfChanged)) it.postDelayed(sendIfChanged, CHANGE_DEBOUNCE_MS) }
        }
    }

    private val sendIfChanged = Runnable {
        if (SystemClock.elapsedRealtime() > watchUntil) watched = null
        watched?.let { sendState(it, force = false) }
    }

    // A single instance, so that requests arriving faster than the UI can be read are answered once
    private val answerWatch = Runnable { watched?.let { sendState(it, force = true) } }

    override fun onCreate() {
        val thread = HandlerThread("RemoteUiPlugin").also { it.start() }
        this.thread = thread
        handler = Handler(thread.looper)
        KdeConnectAccessibilityService.eventListeners.add(eventListener)
    }

    override fun onDestroy() {
        KdeConnectAccessibilityService.eventListeners.remove(eventListener)
        watched = null
        handler = null
        thread?.quitSafely()
        thread = null
    }

    override fun onPacketReceived(np: NetworkPacket): Boolean {
        if (np.type != PACKET_TYPE_REQUEST) return false // States are for the apps using RemoteApiService
        val packageName = np.getStringOrNull("package") ?: return false
        val action = np.getString("action")
        val seq = np.getInt("seq", 0)
        handler?.post {
            lastSeq = seq
            when (action) {
                "watch" -> {
                    watched = packageName
                    wantedIds = np.getStringList("ids")?.toSet()
                    watchUntil = SystemClock.elapsedRealtime() + WATCH_LEASE_MS
                    handler?.removeCallbacks(answerWatch)
                    handler?.post(answerWatch)
                }
                "click" -> click(
                    packageName, np.getString("viewId"), np.getStringOrNull("ifVisible"), np.getStringOrNull("ifHidden")
                )
                "launch" -> launch(packageName)
                else -> Log.w(TAG, "Unknown action $action")
            }
        }
        return true
    }

    private fun onSent() {
        sending = false
        if (!sendAgain) return
        val force = forceAgain
        sendAgain = false
        forceAgain = false
        watched?.let { sendState(it, force) }
    }

    private fun sendState(packageName: String, force: Boolean) {
        if (sending) {
            sendAgain = true
            forceAgain = forceAgain || force
            return
        }
        val roots = roots(packageName)
        val nodes = mutableListOf<JsonObject>()
        roots.forEach { collect(it, packageName, -1, nodes) }
        val state = buildJsonObject {
            put("seq", lastSeq)
            put("package", packageName)
            put("accessibility", KdeConnectAccessibilityService.instance != null)
            put("installed", context.packageManager.getLaunchIntentForPackage(packageName) != null)
            put("open", roots.isNotEmpty())
            put("nodes", JsonArray(nodes))
        }
        if (!force && state == lastSent) return
        lastSent = state
        sending = true
        device.sendPacket(NetworkPacket(PACKET_TYPE_STATE, state), object : Device.SendPacketStatusCallback() {
            override fun onSuccess() {
                handler?.post(::onSent)
            }

            override fun onFailure(e: Throwable) {
                handler?.post(::onSent)
            }
        })
    }

    private fun roots(packageName: String): List<AccessibilityNodeInfo> =
        KdeConnectAccessibilityService.instance?.windows.orEmpty()
            .mapNotNull { it.root }
            .filter { it.packageName == packageName }

    private fun collect(node: AccessibilityNodeInfo, packageName: String, parent: Int, out: MutableList<JsonObject>) {
        if (out.size >= MAX_NODES) return
        val id = node.viewIdResourceName?.removePrefix("$packageName:id/")?.takeIf { wantedIds?.contains(it) != false }
        val text = node.text?.toString()?.takeIf { it.isNotBlank() }?.take(MAX_TEXT)
        var index = parent
        if (id != null || text != null) {
            index = out.size
            out.add(buildJsonObject {
                id?.let { put("id", it) }
                text?.let { put("text", it) }
                put("visible", node.isVisibleToUser)
                put("parent", parent)
            })
        }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collect(it, packageName, index, out) }
        }
    }

    private fun find(packageName: String, viewId: String) =
        roots(packageName).flatMap { it.findAccessibilityNodeInfosByViewId("$packageName:id/$viewId") }

    private fun click(packageName: String, viewId: String, ifVisible: String?, ifHidden: String?) {
        fun visible(id: String) = find(packageName, id).any { it.isVisibleToUser }
        if (ifVisible != null || ifHidden != null) {
            val guard = "$viewId/$ifVisible/$ifHidden"
            val now = SystemClock.elapsedRealtime()
            val repeated = guard == lastGuard && now - lastGuardedClickMs < REPEATED_CLICK_MS
            if (repeated || ifVisible?.let(::visible) == false || ifHidden?.let(::visible) == true) {
                Log.i(TAG, "click: $viewId left out (${if (repeated) "repeated" else "already in that state"})")
                return
            }
            lastGuard = guard
            lastGuardedClickMs = now
        }
        val nodes = find(packageName, viewId)
        val node = nodes.firstOrNull { it.isVisibleToUser } ?: nodes.firstOrNull()
        if (node == null) {
            Log.w(TAG, "click: $viewId is not on screen")
            return
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            Log.i(TAG, "clicked $viewId")
            return
        }
        val bounds = Rect().also(node::getBoundsInScreen)
        val tapped = KdeConnectAccessibilityService.instance?.click(bounds.centerX(), bounds.centerY())
        Log.i(TAG, "tapped $viewId: $tapped")
    }

    private fun launch(packageName: String) {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
        if (intent == null) {
            Log.w(TAG, "launch: $packageName is not installed")
            return
        }
        Log.i(TAG, "launching $packageName")
        // From the accessibility service, which is allowed to start activities from the background
        (KdeConnectAccessibilityService.instance ?: context).startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    override val displayName: String
        get() = context.getString(R.string.remote_ui_plugin_name)

    override val description: String
        get() = context.getString(R.string.remote_ui_plugin_description)

    override val supportedPacketTypes: Array<String> = arrayOf(PACKET_TYPE_REQUEST, PACKET_TYPE_STATE)

    override val outgoingPacketTypes: Array<String> = arrayOf(PACKET_TYPE_REQUEST, PACKET_TYPE_STATE)

    companion object {
        private const val TAG = "RemoteUiPlugin"
        const val PACKET_TYPE_REQUEST = "kdeconnect.remoteui.request"
        const val PACKET_TYPE_STATE = "kdeconnect.remoteui.state"
        private const val WATCH_LEASE_MS = 5_000L
        private const val CHANGE_DEBOUNCE_MS = 100L
        private const val REPEATED_CLICK_MS = 3_000L
        private const val MAX_NODES = 400
        private const val MAX_TEXT = 200
    }
}
