package com.lagradost.cloudstream3.services

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Thread-safe client for the isolated ExtensionSandboxService.
 * Handles binding, reconnecting, and asynchronous IPC calls.
 */
object ExtensionSandboxClient {
    private const val TAG = "SandboxClient"
    private const val IPC_TIMEOUT_MS = 5_000L
    private const val BIND_WAIT_MS = 1_500L

    @Volatile
    private var serviceMessenger: Messenger? = null
    private val isBound = AtomicBoolean(false)
    private val isConnecting = AtomicBoolean(false)
    private val pendingBindWaiters = CopyOnWriteArrayList<CompletableDeferred<Messenger?>>()

    private val replyThread by lazy {
        HandlerThread("SandboxReplyThread", Process.THREAD_PRIORITY_BACKGROUND).apply {
            isDaemon = true
            start()
        }
    }

    private fun completeWaiters(messenger: Messenger?) {
        val snapshot = ArrayList(pendingBindWaiters)
        pendingBindWaiters.removeAll(snapshot.toSet())
        for (waiter in snapshot) {
            waiter.complete(messenger)
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val messenger = service?.let { Messenger(it) }
            serviceMessenger = messenger
            isBound.set(messenger != null)
            isConnecting.set(false)
            completeWaiters(messenger)
            Log.i(TAG, "Connected to isolated ExtensionSandboxService")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceMessenger = null
            isBound.set(false)
            isConnecting.set(false)
            completeWaiters(null)
            Log.w(TAG, "Disconnected from ExtensionSandboxService")
        }

        override fun onBindingDied(name: ComponentName?) {
            serviceMessenger = null
            isBound.set(false)
            isConnecting.set(false)
            completeWaiters(null)
            Log.w(TAG, "ExtensionSandboxService binding died")
        }

        override fun onNullBinding(name: ComponentName?) {
            serviceMessenger = null
            isBound.set(false)
            isConnecting.set(false)
            completeWaiters(null)
            Log.w(TAG, "ExtensionSandboxService returned null binding")
        }
    }

    /**
     * Binds to the sandbox service if not already connected.
     */
    fun bind(context: Context) {
        if (isBound.get() && serviceMessenger != null) return
        if (!isConnecting.compareAndSet(false, true)) return
        val appCtx = context.applicationContext ?: context
        try {
            val intent = Intent(appCtx, ExtensionSandboxService::class.java)
            val bound = appCtx.bindService(intent, connection, Context.BIND_AUTO_CREATE)
            if (!bound) {
                isConnecting.set(false)
                completeWaiters(null)
            }
        } catch (t: Throwable) {
            isConnecting.set(false)
            completeWaiters(null)
            Log.e(TAG, "Failed to bind to ExtensionSandboxService: ${t.message}")
        }
    }

    private suspend fun bindAndAwait(context: Context): Messenger? {
        serviceMessenger?.let { return it }
        val waiter = CompletableDeferred<Messenger?>()
        pendingBindWaiters.add(waiter)
        bind(context)
        serviceMessenger?.let {
            pendingBindWaiters.remove(waiter)
            return it
        }
        return withTimeoutOrNull(BIND_WAIT_MS) { waiter.await() }.also {
            pendingBindWaiters.remove(waiter)
        } ?: serviceMessenger
    }

    /**
     * Disconnects from the sandbox service.
     */
    fun unbind(context: Context) {
        val appCtx = context.applicationContext ?: context
        if (isBound.compareAndSet(true, false) || isConnecting.compareAndSet(true, false)) {
            try {
                appCtx.unbindService(connection)
            } catch (_: Throwable) {}
            serviceMessenger = null
            completeWaiters(null)
        }
    }

    /**
     * Checks if the device is a low-memory / potato hardware tier.
     */
    fun isPotatoDevice(context: Context): Boolean {
        return com.lagradost.cloudstream3.utils.DeviceProfile.isLowEnd(context)
    }

    /**
     * Unbinds the sandbox service to reclaim ~35MB of resident memory for video playback.
     * On potato/low-RAM devices (<= 768MB RAM or isLowRamDevice), this ensures the isolated process
     * can be trimmed or collected by Android LMK, granting full hardware buffer headroom to ExoPlayer.
     */
    fun releaseForPlayback(context: Context) {
        if (isPotatoDevice(context) || com.lagradost.cloudstream3.utils.DeviceProfile.isUltraPotato(context)) {
            val messenger = serviceMessenger
            if (messenger != null) {
                Log.i(TAG, "Low-RAM device detected: stopping ExtensionSandboxService to reclaim playback RAM")
                try {
                    messenger.send(Message.obtain().apply { what = ExtensionSandboxService.CMD_SHUTDOWN })
                } catch (_: Throwable) {
                }
            }
            unbind(context)
        }
    }

    /**
     * Validates a URL against SSRF and private network attacks inside the isolated process.
     * Falls back to in-process native validation if sandbox IPC is unavailable.
     */
    suspend fun validateUrl(context: Context, url: String): Boolean = withContext(Dispatchers.IO) {
        val messenger = bindAndAwait(context)
        if (messenger == null) {
            // In-process fallback
            return@withContext if (NativeCoreBridge.isNativeReady()) {
                NativeCoreBridge.validateUrlSafety(url)
            } else {
                com.lagradost.cloudstream3.network.SafeDns.isUrlSafe(url)
            }
        }

        val deferred = CompletableDeferred<Boolean>()
        val replyMessenger = Messenger(object : Handler(replyThread.looper) {
            override fun handleMessage(msg: Message) {
                if (msg.what == ExtensionSandboxService.RESP_URL_RESULT) {
                    val safe = msg.data?.getBoolean(ExtensionSandboxService.KEY_IS_SAFE, false) ?: false
                    deferred.complete(safe)
                } else {
                    deferred.complete(false)
                }
            }
        })

        val req = Message.obtain().apply {
            what = ExtensionSandboxService.CMD_VALIDATE_URL
            replyTo = replyMessenger
            data = Bundle().apply {
                putString(ExtensionSandboxService.KEY_URL, url)
            }
        }

        try {
            messenger.send(req)
            withTimeoutOrNull(IPC_TIMEOUT_MS) { deferred.await() } ?: false
        } catch (t: Throwable) {
            serviceMessenger = null
            isBound.set(false)
            isConnecting.set(false)
            Log.w(TAG, "IPC URL validation failed: ${t.message}, falling back to local")
            if (NativeCoreBridge.isNativeReady()) NativeCoreBridge.validateUrlSafety(url) else com.lagradost.cloudstream3.network.SafeDns.isUrlSafe(url)
        }
    }

    /**
     * Runs untrusted WebAssembly bytecode inside the isolated process.
     */
    suspend fun executeWasm(
        context: Context,
        wasmBytes: ByteArray,
        fuel: Long = 500_000L,
        maxMemoryBytes: Long = 16 * 1024 * 1024L
    ): NativeCoreBridge.WasmExecutionResult = withContext(Dispatchers.IO) {
        val messenger = bindAndAwait(context)
        if (messenger == null) {
            return@withContext NativeCoreBridge.WasmExecutionResult(false, emptyList(), "Sandbox process unavailable / not bound")
        }

        val deferred = CompletableDeferred<NativeCoreBridge.WasmExecutionResult>()
        val replyMessenger = Messenger(object : Handler(replyThread.looper) {
            override fun handleMessage(msg: Message) {
                if (msg.what == ExtensionSandboxService.RESP_WASM_RESULT) {
                    val success = msg.data?.getBoolean(ExtensionSandboxService.KEY_SUCCESS, false) ?: false
                    val error = msg.data?.getString(ExtensionSandboxService.KEY_ERROR)
                    val logs = msg.data?.getStringArrayList(ExtensionSandboxService.KEY_LOGS) ?: ArrayList()
                    deferred.complete(NativeCoreBridge.WasmExecutionResult(success, logs, error))
                } else {
                    deferred.complete(NativeCoreBridge.WasmExecutionResult(false, emptyList(), "Unknown IPC response: ${msg.what}"))
                }
            }
        })

        val req = Message.obtain().apply {
            what = ExtensionSandboxService.CMD_EXECUTE_WASM
            replyTo = replyMessenger
            data = Bundle().apply {
                putByteArray(ExtensionSandboxService.KEY_WASM_BYTES, wasmBytes)
                putLong(ExtensionSandboxService.KEY_FUEL, fuel)
                putLong(ExtensionSandboxService.KEY_MAX_MEMORY, maxMemoryBytes)
            }
        }

        try {
            messenger.send(req)
            withTimeoutOrNull(IPC_TIMEOUT_MS) { deferred.await() }
                ?: NativeCoreBridge.WasmExecutionResult(false, emptyList(), "IPC timeout after ${IPC_TIMEOUT_MS}ms")
        } catch (t: Throwable) {
            serviceMessenger = null
            isBound.set(false)
            isConnecting.set(false)
            Log.w(TAG, "IPC WASM execution failed: ${t.message}")
            NativeCoreBridge.WasmExecutionResult(false, emptyList(), "Sandbox IPC error: ${t.message}")
        }
    }
}
