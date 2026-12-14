package com.nuvio.app.features.player

import android.content.Context
import android.os.Build
import android.util.Log
import android.view.Surface
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import `is`.xyz.mpv.MPV
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val LEGACY_SURFACE_DETACH_TIMEOUT_MS = 2_000L

internal abstract class MpvSurfaceView(context: Context, private val vo: String) : FrameLayout(context) {
    private val mpvInstance = lazy { MPV(context) }
    val mpv by mpvInstance
    protected val mpvDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "NuvioLibmpv").apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val mpvScope = CoroutineScope(SupervisorJob() + mpvDispatcher)
    protected val surfaceReady = CompletableDeferred<Unit>()
    protected val released = AtomicBoolean(false)
    private val destroyDetachLatch = CountDownLatch(1)
    @Volatile
    private var destroyJob: Job? = null
    private var surfaceAttached = false
    @Volatile
    internal var attachedSurface: Surface? = null
        private set

    protected abstract fun initOptions()
    protected abstract fun observeProperties()

    fun initialize(configDir: String, cacheDir: String) {
        mpv.setConfigDir(configDir)
        mpv.setCacheDir(cacheDir)
        mpv.setOptionString("vo", vo)
        initOptions()
        mpv.setOptionString("force-window", "no")
        mpv.setOptionString("idle", "once")
        observeProperties()
        addView(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) createSurfaceView() else createLegacySurfaceView())
    }

    protected fun executeMpv(block: () -> Unit) {
        if (released.get()) return
        mpvScope.launch {
            if (!released.get()) runCatching(block).onFailure(::logFailure)
        }
    }

    private fun attach(surface: Surface) = executeMpv {
        attachedSurface = surface
        mpv.attachSurface(surface)
        surfaceAttached = true
        mpv.setOptionString("force-window", "yes")
        mpv.setPropertyString("vo", vo)
        surfaceReady.complete(Unit)
    }

    private fun resize(width: Int, height: Int) = executeMpv {
        mpv.setPropertyString("android-surface-size", "${width}x$height")
    }

    private fun detach(releaseSurface: () -> Unit) {
        val job = destroyJob ?: mpvScope.launch { detachSurface() }
        job.invokeOnCompletion { releaseSurface() }
    }

    /**
     * Synchronously waits for [detachSurface] on [mpvDispatcher] to finish before
     * `SurfaceHolder.Callback.surfaceDestroyed` returns on API < 29. Otherwise Android destroys
     * `holder.surface` immediately while libmpv's EGL/ANativeWindow thread is still rendering to
     * it, causing a native SIGSEGV.
     */
    private fun detachSynchronously() {
        val latch = if (released.get()) {
            // releaseMpv() runs detachSurface() on mpvDispatcher before mpv.close().
            // Wait only for detachSurface() so slow network teardown in mpv.close()
            // never stalls the main thread inside surfaceDestroyed().
            destroyDetachLatch
        } else {
            CountDownLatch(1).also { localLatch ->
                val job = runCatching {
                    mpvScope.launch { detachSurface() }
                }.getOrElse { error ->
                    logFailure(error)
                    return
                }
                job.invokeOnCompletion { localLatch.countDown() }
            }
        }
        val completed = runCatching {
            latch.await(LEGACY_SURFACE_DETACH_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (!completed) {
            Log.w("MpvSurfaceView", "Timed out waiting ${LEGACY_SURFACE_DETACH_TIMEOUT_MS}ms for libmpv surface detach")
        }
    }

    private fun detachSurface() {
        attachedSurface = null
        if (!surfaceAttached) return
        surfaceAttached = false
        runCatching {
            try {
                mpv.setPropertyString("vo", "null")
                mpv.setPropertyString("force-window", "no")
            } finally {
                mpv.detachSurface()
            }
        }.onFailure(::logFailure)
    }

    fun releaseMpv() {
        if (!released.compareAndSet(false, true)) return
        surfaceReady.cancel()
        val job = runCatching {
            mpvScope.launch {
                try {
                    try {
                        detachSurface()
                    } finally {
                        destroyDetachLatch.countDown()
                    }
                    if (mpvInstance.isInitialized()) runCatching { mpv.close() }.onFailure(::logFailure)
                } finally {
                    destroyDetachLatch.countDown()
                    mpvDispatcher.close()
                }
            }
        }.getOrElse { error ->
            destroyDetachLatch.countDown()
            logFailure(error)
            return
        }
        destroyJob = job
        job.invokeOnCompletion { destroyDetachLatch.countDown() }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun createSurfaceView() = SurfaceView(context).apply {
        holder.addCallback(object : SurfaceHolder.Callback {
            private lateinit var layer: SurfaceControl
            private lateinit var output: Surface

            override fun surfaceCreated(holder: SurfaceHolder) {
                val frame = holder.surfaceFrame
                layer = SurfaceControl.Builder()
                    .setName("MPV video")
                    .setParent(surfaceControl)
                    .setBufferSize(frame.width(), frame.height())
                    .build()
                output = Surface(layer)
                SurfaceControl.Transaction().use {
                    it.setLayer(layer, 1).setVisibility(layer, true).apply()
                }
                attach(output)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                SurfaceControl.Transaction().use { it.setBufferSize(layer, width, height).apply() }
                resize(width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                val oldLayer = layer
                val oldOutput = output
                SurfaceControl.Transaction().use { it.reparent(oldLayer, null).apply() }
                detach {
                    oldOutput.release()
                    oldLayer.release()
                }
            }
        })
    }

    private fun createLegacySurfaceView() = SurfaceView(context).apply {
        holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                attach(holder.surface)
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                resize(width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                detachSynchronously()
            }
        })
    }

    private fun logFailure(error: Throwable) {
        Log.w("MpvSurfaceView", "libmpv operation failed", error)
    }
}
