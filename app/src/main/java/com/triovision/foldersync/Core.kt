package com.triovision.foldersync

import android.content.Context
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Network + sign-in objects shared by the screen and the background upload service. */
class Core private constructor(ctx: Context) {
    // High-throughput HTTP/2 connection pool + dispatcher for maximum parallel upload speed.
    val http: OkHttpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply { maxRequests = 192; maxRequestsPerHost = 96 })
        .connectionPool(ConnectionPool(64, 5, TimeUnit.MINUTES))
        .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    val store = TokenStore(ctx)
    val auth = AuthManager(store, http)
    val graph = GraphClient(http, auth)

    companion object {
        @Volatile private var inst: Core? = null

        fun get(c: Context): Core =
            inst ?: synchronized(this) { inst ?: Core(c.applicationContext).also { inst = it } }
    }
}

/** State of the current / last upload, shared between the service (writer) and the screen (reader). */
object UploadHub {
    @Volatile var running = false
    @Volatile var uploader: Uploader? = null
    @Volatile var plan: Uploader.Plan? = null
    @Volatile var speed = 0.0
    @Volatile var message = ""
    @Volatile var logText = ""
    @Volatile var finishedClean = false

    // Foreground tracking & one-shot in-app alert event when upload succeeds while app is open
    @Volatile var isAppOpen = false
    val alertSeq = AtomicInteger(0)
    @Volatile var alertTitle = ""
    @Volatile var alertBody = ""

    private val lines = ArrayDeque<String>()

    @Synchronized
    fun prepare() {
        running = true
        finishedClean = false
        uploader = null
        plan = null
        speed = 0.0
        message = ""
        lines.clear()
        logText = ""
    }

    @Synchronized
    fun addLog(newLines: List<String>) {
        if (newLines.isEmpty()) return
        lines.addAll(newLines)
        while (lines.size > 120) lines.removeFirst()
        logText = lines.joinToString("\n")
    }

    fun postSuccessEvent(title: String, body: String) {
        alertTitle = title
        alertBody = body
        alertSeq.incrementAndGet()
    }
}
