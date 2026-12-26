package io.yamsergey.dta.sidekick.network.nv

import io.yamsergey.dta.protocol.network.Direction
import io.yamsergey.dta.protocol.network.Header
import io.yamsergey.dta.protocol.network.InitiatorSite
import io.yamsergey.dta.protocol.network.MessageOpcode
import io.yamsergey.dta.protocol.network.NetworkLibraries
import io.yamsergey.dta.sidekick.network.EntryHooks
import io.yamsergey.dta.sidekick.network.NetworkEvents
import io.yamsergey.dta.sidekick.network.Initiators
import io.yamsergey.dta.sidekick.network.LibraryState
import io.yamsergey.dta.sidekick.network.NetworkRecorder
import io.yamsergey.dta.sidekick.network.PushMessage
import io.yamsergey.dta.sidekick.network.WsDelivery
import io.yamsergey.dta.sidekick.network.WsInjector
import io.yamsergey.dta.sidekick.network.WsScripting
import io.yamsergey.dta.sidekick.network.WsSockets
import io.yamsergey.dta.shim.HookDispatcher
import io.yamsergey.dta.sidekick.hooks.Hooks
import io.yamsergey.dta.sidekick.network.HookSignature
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.WeakHashMap
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * nv-websocket-client capture: entry hooks on `WebSocket#connect`, `WebSocket#sendFrame`,
 * `HandshakeReader#parseHttpHeader` (the response head in wire order) and the `ListenerManager` callbacks. The library is not a compile dependency: its
 * objects are read reflectively.
 */
internal object NvWebSocketCapture {

    private const val SOCKET = "com.neovisionaries.ws.client.WebSocket"
    private const val LISTENERS = "com.neovisionaries.ws.client.ListenerManager"
    private const val FRAME = "Lcom/neovisionaries/ws/client/WebSocketFrame;"
    private const val FRAME_CLASS = "com.neovisionaries.ws.client.WebSocketFrame"
    private const val READER = "com.neovisionaries.ws.client.HandshakeReader"

    fun install(loader: ClassLoader?, recorder: NetworkRecorder, initiators: Initiators, scripting: WsScripting, injector: WsInjector): LibraryState {
        val socketClass = EntryHooks.load(SOCKET, loader)
        val listenersClass = EntryHooks.load(LISTENERS, loader)
        if (socketClass == null || listenersClass == null) {
            return LibraryState(NetworkLibraries.NV_WEBSOCKET, present = false, installFailure = null)
        }
        val sockets = WsSockets()
        val owner: Field = listenersClass.getDeclaredField("mWebSocket").apply { isAccessible = true }
        fun idOfListeners(listeners: Any) = sockets[owner.get(listeners)]

        val socketHooks = EntryHooks(socketClass)
        socketHooks.on(NetworkEvents.CONNECTIONS, "connect", "()L${SOCKET.replace('.', '/')};") { self, _ ->
            if (sockets[self] != null) return@on
            val uri = self.javaClass.getMethod("getURI").invoke(self)
            val id = recorder.wsStarted(NetworkLibraries.NV_WEBSOCKET, uri.toString(), emptyList(), initiators.capture(InitiatorSite.CONNECT))
            sockets.put(self, id)
            injector.attach(id, Delivery(self, socketClass, listenersClass))
        }
        val frameClass = EntryHooks.load(FRAME_CLASS, loader)
        socketHooks.control(NetworkEvents.SENT, "sendFrame", "($FRAME)L${SOCKET.replace('.', '/')};") { self, params ->
            val id = sockets[self] ?: return@control EntryHooks.PROCEED
            val frame = params[0] ?: return@control EntryHooks.PROCEED
            val opcode = when {
                frame.call("isTextFrame") == true -> MessageOpcode.TEXT
                frame.call("isBinaryFrame") == true -> MessageOpcode.BINARY
                else -> return@control EntryHooks.PROCEED
            }
            val payload = frame.call("getPayload") as? ByteArray ?: ByteArray(0)
            val text = if (opcode == MessageOpcode.TEXT) String(payload, Charsets.UTF_8) else null
            val d = scripting.handle(id, Direction.OUT, opcode, text, if (text == null) payload else null, initiators.capture(InitiatorSite.SEND))
            if (d.dropped) return@control self
            when {
                d.text != null -> params[0] = frameClass!!.getMethod("createTextFrame", String::class.java).invoke(null, d.text)
                d.bytes != null -> params[0] = frameClass!!.getMethod("createBinaryFrame", ByteArray::class.java).invoke(null, d.bytes)
            }
            EntryHooks.PROCEED
        }

        // The handshake response head in wire order: nv-websocket keeps it in a map sorted by name,
        // so each line is taken as HandshakeReader parses it, by the socket it reads for.
        val heads: MutableMap<Any, MutableList<Header>> = Collections.synchronizedMap(WeakHashMap())
        val readerHooks = EntryHooks.load(READER, loader)?.let { readerClass ->
            val reading: Field? = runCatching { readerClass.getDeclaredField("mWebSocket").apply { isAccessible = true } }.getOrNull()
            EntryHooks(readerClass).apply {
                if (reading == null) {
                    missing(NetworkEvents.HANDSHAKE_ORDER, HookSignature("parseHttpHeader", "(Ljava/util/Map;Ljava/lang/String;)V"),
                        Hooks.Install.Failed("HandshakeReader has no mWebSocket field in this nv-websocket version"))
                } else {
                    on(NetworkEvents.HANDSHAKE_ORDER, "parseHttpHeader", "(Ljava/util/Map;Ljava/lang/String;)V") { self, params ->
                        val socket = reading.get(self) ?: return@on
                        val pair = (params[1] as? String)?.split(":", limit = 2)?.takeIf { it.size == 2 } ?: return@on
                        val name = pair[0].trim().takeIf { it.isNotEmpty() } ?: return@on
                        synchronized(heads) { heads.getOrPut(socket) { mutableListOf() } += Header(name, pair[1].trim()) }
                    }
                }
            }
        }

        val listenerHooks = EntryHooks(listenersClass)
        // connect() sets OPEN on the app's thread before it returns; callOnConnected comes later, from
        // the reading or writing thread, possibly after the app's first sends: the open time is the former.
        listenerHooks.on(NetworkEvents.OPEN, "callOnStateChanged", "(Lcom/neovisionaries/ws/client/WebSocketState;)V") { self, params ->
            if ((params[0] as? Enum<*>)?.name != "OPEN") return@on
            idOfListeners(self)?.let { recorder.wsOpened(it) }
        }
        listenerHooks.on(NetworkEvents.HANDSHAKE, "callOnConnected", "(Ljava/util/Map;)V") { self, params ->
            val id = idOfListeners(self) ?: return@on
            val inOrder = owner.get(self)?.let { heads.remove(it) }
            val headers = inOrder ?: (params[0] as? Map<*, *>)?.flatMap { (name, values) ->
                if (name == null) emptyList() else (values as? List<*>).orEmpty().map { Header(name.toString(), it.toString()) }
            }.orEmpty()
            recorder.wsOpened(id, headers)
        }
        listenerHooks.control(NetworkEvents.RECEIVED_TEXT, "callOnTextMessage", "(Ljava/lang/String;)V") { self, params ->
            val id = idOfListeners(self) ?: return@control EntryHooks.PROCEED
            val text = params[0] as? String ?: return@control EntryHooks.PROCEED
            val d = scripting.handle(id, Direction.IN, MessageOpcode.TEXT, text, null, initiator = null)
            if (d.dropped) return@control Unit
            d.text?.let { params[0] = it }
            EntryHooks.PROCEED
        }
        listenerHooks.control(NetworkEvents.RECEIVED_BINARY, "callOnBinaryMessage", "([B)V") { self, params ->
            val id = idOfListeners(self) ?: return@control EntryHooks.PROCEED
            val bytes = params[0] as? ByteArray ?: return@control EntryHooks.PROCEED
            val d = scripting.handle(id, Direction.IN, MessageOpcode.BINARY, null, bytes, initiator = null)
            if (d.dropped) return@control Unit
            d.bytes?.let { params[0] = it }
            EntryHooks.PROCEED
        }
        listenerHooks.on(NetworkEvents.CLOSE, "callOnDisconnected", "(${FRAME}${FRAME}Z)V") { self, params ->
            val id = idOfListeners(self) ?: return@on
            // The frame of the side that started the closing handshake is the connection's close.
            val closedByServer = params[2] as? Boolean ?: true
            val closeFrame = if (closedByServer) params[0] ?: params[1] else params[1] ?: params[0]
            if (closeFrame == null) scripting.broken(id) else scripting.settle(id)
            recorder.wsClosed(id, closeFrame?.call("getCloseCode") as? Int, closeFrame?.call("getCloseReason") as? String)
        }
        listenerHooks.on(NetworkEvents.FAILURES, "callOnConnectError", "(Lcom/neovisionaries/ws/client/WebSocketException;)V") { self, params ->
            val id = idOfListeners(self) ?: return@on
            recorder.wsFailed(id, params[0] as? Throwable ?: IllegalStateException("connect error"))
        }

        // Feature 020: ReadingThread reports every frame to callOnFrame before handling it,
        // outside any lock: pushed messages go to the app there (research R2).
        listenerHooks.on(NetworkEvents.PUSH_ON_READER, "callOnFrame", "($FRAME)V") { self, _ ->
            idOfListeners(self)?.let(injector::flush)
        }

        return EntryHooks.state(NetworkLibraries.NV_WEBSOCKET, *listOfNotNull(socketHooks, readerHooks, listenerHooks).toTypedArray())
    }

    /** `ListenerManager.callOnTextMessage/callOnBinaryMessage`, as ReadingThread calls them; ping by `sendPing()`. */
    private class Delivery(socket: Any, socketClass: Class<*>, listenersClass: Class<*>) : WsDelivery {
        private val ref = WeakReference(socket)
        private val listeners: Method = socketClass.getDeclaredMethod("getListenerManager").apply { isAccessible = true }
        private val onText: Method = listenersClass.getDeclaredMethod("callOnTextMessage", String::class.java).apply { isAccessible = true }
        private val onBinary: Method = listenersClass.getDeclaredMethod("callOnBinaryMessage", ByteArray::class.java).apply { isAccessible = true }
        private val sendPing: Method = socketClass.getMethod("sendPing")

        override fun alive() = ref.get() != null

        /** Closes the underlying `java.net.Socket`: no close frame; the app's listener sees the disconnect and an error. */
        override fun cut(): Boolean {
            val socket = ref.get() ?: return false
            HookDispatcher.unguarded {
                val raw = socket.javaClass.getMethod("getSocket").invoke(socket) as? java.net.Socket ?: return@unguarded
                raw.close()
            }
            return true
        }

        override fun ping(): Boolean {
            sendPing.invoke(ref.get() ?: return false)
            return true
        }

        override fun deliver(message: PushMessage) {
            val socket = ref.get() ?: throw IllegalStateException("the socket was collected")
            val manager = listeners.invoke(socket)
            HookDispatcher.unguarded {
                if (message.text != null) onText.invoke(manager, message.text) else onBinary.invoke(manager, message.bytes)
            }
        }
    }

    private fun Any.call(method: String): Any? = javaClass.getMethod(method).invoke(this)
}
