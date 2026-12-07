package com.nuvio.app

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.memory.MemoryCache
import coil3.network.cachecontrol.CacheControlCacheStrategy
import coil3.network.ktor3.KtorNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.crossfade
import coil3.size.Precision
import coil3.svg.SvgDecoder
import com.nuvio.app.core.diagnostics.AppDiagnostics
import com.nuvio.app.core.diagnostics.AppDiagnosticsPlatform
import com.nuvio.app.core.network.NetworkErrorInterceptor
import com.nuvio.app.core.poster.CustomPosterFallbackInterceptor
import com.nuvio.app.features.servers.plex.PlexArtworkInterceptor
import com.nuvio.app.features.servers.silo.SiloArtworkInterceptor
import com.nuvio.app.features.servers.smb.SmbIndexStorage
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp

/**
 * Custom Application class that implements [SingletonImageLoader.Factory] to guarantee
 * the Coil ImageLoader (with [CustomPosterFallbackInterceptor]) is created before any
 * image request. Without this, Coil's auto-init ContentProvider creates the singleton
 * before MainActivity.onCreate, and interceptors registered later are ignored.
 */
class NuvioApplication : Application(), SingletonImageLoader.Factory {

    override fun onCreate() {
        super.onCreate()
        AppDiagnosticsPlatform.initialize(this)
        AppDiagnostics.install()
        SmbIndexStorage.initialize(this)
    }

    override fun newImageLoader(context: Context): ImageLoader {
        val maxCacheBytes = computeCoilMemoryCacheBytes(context)
        return ImageLoader.Builder(context)
            .crossfade(true)
            .precision(Precision.INEXACT)
            .diskCachePolicy(CachePolicy.ENABLED)
            .memoryCachePolicy(CachePolicy.ENABLED)
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizeBytes(maxCacheBytes)
                    .build()
            }
            .components {
                add(CustomPosterFallbackInterceptor())
                add(PlexArtworkInterceptor())
                add(SiloArtworkInterceptor())
                add(SvgDecoder.Factory())
                add(
                    KtorNetworkFetcherFactory(
                        httpClient = {
                            HttpClient(OkHttp) {
                                engine {
                                    addInterceptor(NetworkErrorInterceptor())
                                }
                            }
                        },
                        cacheStrategy = { CacheControlCacheStrategy() },
                    ),
                )
                if (Build.VERSION.SDK_INT >= 28) {
                    add(AnimatedImageDecoder.Factory())
                } else {
                    add(GifDecoder.Factory())
                }
            }
            .build()
    }

    private fun computeCoilMemoryCacheBytes(context: Context): Long {
        val maxHeap = Runtime.getRuntime().maxMemory().coerceAtLeast(32L * 1024L * 1024L)
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        val totalRamBytes = runCatching {
            am?.getMemoryInfo(memInfo)
            memInfo.totalMem
        }.getOrDefault(0L)
        val isLowRamOrTv = (am?.isLowRamDevice == true) ||
            (totalRamBytes in 1L..2_500_000_000L) ||
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)

        return if (isLowRamOrTv) {
            // Strict budget for 1-2 GB Android TV boxes (e.g. TX-3 Mini): 10% of heap, capped at 24 MB.
            minOf(24L * 1024L * 1024L, (maxHeap * 10L) / 100L).coerceAtLeast(8L * 1024L * 1024L)
        } else {
            // Phones/tablets with >= 3 GB RAM: 15% of heap, capped at 48 MB.
            minOf(48L * 1024L * 1024L, (maxHeap * 15L) / 100L).coerceAtLeast(16L * 1024L * 1024L)
        }
    }
}
