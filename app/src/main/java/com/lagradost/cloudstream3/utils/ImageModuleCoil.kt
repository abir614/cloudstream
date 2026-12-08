package com.lagradost.cloudstream3.utils

import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build.VERSION.SDK_INT
import android.util.Log
import android.widget.ImageView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import coil3.asDrawable
import coil3.EventListener
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.decode.BitmapFactoryDecoder
import coil3.disk.DiskCache
import coil3.dispose
import coil3.load
import coil3.memory.MemoryCache
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.CachePolicy
import coil3.request.Disposable
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.request.bitmapConfig
import coil3.request.crossfade
import coil3.request.target
import coil3.size.Precision
import coil3.util.DebugLogger
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.domain.engine.NsfwFilterEngine
import com.lagradost.cloudstream3.domain.engine.NsfwFilterLevel
import com.lagradost.cloudstream3.domain.engine.OnDeviceNsfwClassifier
import com.lagradost.cloudstream3.utils.AppContextUtils.isNsfwEnabled
import com.lagradost.cloudstream3.utils.AppContextUtils.shouldCensorPosters
import kotlinx.coroutines.Dispatchers
import com.lagradost.cloudstream3.network.SafeDns
import com.lagradost.cloudstream3.network.applyDnsPreference
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okio.Path.Companion.toOkioPath
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

object ImageLoader {
    private const val TAG = "CoilImgLoader"

    @Volatile
    private var imageHttpClient: OkHttpClient? = null

    fun isInitialized(): Boolean = imageHttpClient != null

    internal fun getImageHttpClient(context: PlatformContext): OkHttpClient =
        imageHttpClient ?: synchronized(this) {
            imageHttpClient ?: buildImageHttpClient(context).also { imageHttpClient = it }
        }

    internal fun resetImageClient() {
        val old = imageHttpClient
        imageHttpClient = null
        try {
            old?.connectionPool?.evictAll()
        } catch (_: Throwable) {
        }
        try {
            old?.dispatcher?.executorService?.shutdown()
        } catch (_: Throwable) {
        }
    }

    internal fun evictConnections() {
        try {
            imageHttpClient?.connectionPool?.evictAll()
        } catch (_: Throwable) {
        }
    }

    @OptIn(coil3.annotation.DelicateCoilApi::class)
    internal fun reconfigure(context: PlatformContext) {
        resetImageClient()
        evictConnections()
        try {
            SingletonImageLoader.get(context).memoryCache?.clear()
        } catch (_: Throwable) {
        }
        try {
            SingletonImageLoader.get(context).diskCache?.clear()
        } catch (_: Throwable) {
        }
        try {
            SingletonImageLoader.reset()
        } catch (_: Throwable) {
        }
    }

    private fun buildImageHttpClient(context: PlatformContext): OkHttpClient {
        SafeDns.registerConnectivityMonitor(context)
        val tier = DeviceProfile.tier(context)
        val isPotato = DeviceProfile.isUltraPotato(context)
        val dispatcher = Dispatcher().apply {
            when (tier) {
                DeviceTier.LOW -> if (isPotato) {
                    // Poster responses otherwise compete with rendering and classification on TV sticks.
                    maxRequests = 8
                    maxRequestsPerHost = 4
                } else {
                    maxRequests = 48
                    maxRequestsPerHost = 18
                }
                DeviceTier.MID -> {
                    maxRequests = 80
                    maxRequestsPerHost = 24
                }
                DeviceTier.HIGH -> {
                    maxRequests = 128
                    maxRequestsPerHost = 48
                }
            }
        }

        val connectionPool = ConnectionPool(
            maxIdleConnections = when (tier) {
                DeviceTier.LOW -> if (isPotato) 4 else 16
                DeviceTier.MID -> 24
                DeviceTier.HIGH -> 48
            },
            keepAliveDuration = if (isPotato) 3L else 5L,
            timeUnit = TimeUnit.MINUTES
        )

        val settingsManager = PreferenceManager.getDefaultSharedPreferences(context)
        val dns = settingsManager.getInt(context.getString(R.string.dns_key), 10)

        return OkHttpClient.Builder()
            .dispatcher(dispatcher)
            .connectionPool(connectionPool)
            .connectTimeout(10L, TimeUnit.SECONDS)
            .readTimeout(15L, TimeUnit.SECONDS)
            .writeTimeout(15L, TimeUnit.SECONDS)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .followRedirects(true)
            .followSslRedirects(true)
            .eventListenerFactory(SafeDns.ipv6EventListenerFactory())
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                if (response.isSuccessful) {
                    // Enforce 30-day disk cache for remote images, bypassing restrictive CDN no-cache/no-store headers
                    response.newBuilder()
                        .removeHeader("Pragma")
                        .removeHeader("Vary")
                        .removeHeader("Expires")
                        .header("Cache-Control", "public, max-age=2592000")
                        .build()
                } else {
                    response
                }
            }
            .applyDnsPreference(
                dns = dns,
                enableDualThreadPrimary = tier != DeviceTier.LOW && !isPotato
            )
            .build()
    }

    internal fun buildImageLoader(context: PlatformContext): ImageLoader {
        val isBrokenHardware = hasPotentialBrokenHardware()
        val tier = DeviceProfile.tier(context)
        val isPotato = DeviceProfile.isUltraPotato(context)
        val config = DeviceProfile.getCoilConfig(context)
        val coilDispatcher = when {
            isPotato -> Dispatchers.IO.limitedParallelism(2)
            tier == DeviceTier.LOW -> Dispatchers.IO.limitedParallelism(8)
            else -> Dispatchers.IO.limitedParallelism(12)
        }

        return ImageLoader.Builder(context)
            .coroutineContext(coilDispatcher)
            .crossfade(config.crossfadeMs)
            .allowHardware(SDK_INT >= 28 && !isBrokenHardware && config.allowHardwareBitmaps)
            .diskCachePolicy(CachePolicy.ENABLED)
            .networkCachePolicy(CachePolicy.ENABLED)
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(context, config.memoryCachePercent)
                    .strongReferencesEnabled(true)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("cs3_image_cache").toOkioPath())
                    .maxSizeBytes(config.diskCacheMaxBytes)
                    .build()
            }
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { getImageHttpClient(context) }))
                if (isBrokenHardware || tier == DeviceTier.LOW) {
                    add(BitmapFactoryDecoder.Factory())
                }
            }
            .apply {
                if (config.useRgb565) {
                    // 50% RAM savings for ultra-low devices
                    bitmapConfig(Bitmap.Config.RGB_565)
                } else if (isBrokenHardware) {
                    // Pristine 32-bit ARGB_8888 TrueColor for rich OLED/4K displays
                    bitmapConfig(Bitmap.Config.ARGB_8888)
                }
                setupCoilLogger()
            }
            .build()
    }

    /** DebugLogger on debug builds which won't slow down release builds & use EventListener for
    Errors on release builds. **/
    internal fun ImageLoader.Builder.setupCoilLogger() {
        if (BuildConfig.DEBUG) {
            logger(DebugLogger())
        } else {
            eventListener(object : EventListener() {
                override fun onError(request: ImageRequest, result: ErrorResult) {
                    super.onError(request, result)
                    Log.w(TAG, "Image load error: ${result.throwable.message ?: result.throwable}")
                }
            })
        }
    }

    fun getCensoredDrawable(context: android.content.Context): Drawable? {
        return getCachedDrawable(context, R.drawable.censored_poster)
            ?: getCachedDrawable(context, R.drawable.default_cover)
    }

    fun applyCensoredPoster(imageView: ImageView, targetUrl: String? = null) {
        try {
            imageView.dispose()
        } catch (_: Throwable) {
        }
        val key = targetUrl ?: "censored_poster"
        imageView.setTag(R.id.coil_image_url_tag, key)
        imageView.setTag(R.id.coil_image_loaded_tag, key)
        imageView.setTag(R.id.coil_image_filter_version_tag, NsfwFilterEngine.configVersion.value)
        val d = getCensoredDrawable(imageView.context)
        try {
            imageView.scaleType = ImageView.ScaleType.CENTER_CROP
        } catch (_: Throwable) {
        }
        if (d != null) {
            imageView.setImageDrawable(d)
        } else {
            imageView.setImageResource(R.drawable.censored_poster)
        }
    }

    /** Disposes both Coil ViewTarget and custom target(...) requests tracked on an ImageView. */
    fun disposeRequest(imageView: ImageView?) {
        if (imageView == null) return
        try {
            (imageView.getTag(R.id.coil_image_disposable_tag) as? Disposable)?.dispose()
            imageView.setTag(R.id.coil_image_disposable_tag, null)
            imageView.dispose()
        } catch (_: Throwable) {
        }
    }

    /** coil's built in loader attached w/ global synchronized instance **/
    private fun ImageView.loadImageInternal(
        imageData: Any?,
        headers: Map<String, String>? = null,
        builder: ImageRequest.Builder.() -> Unit = {} // for placeholder, error & transformations
    ) {
        if (imageData == null) {
            disposeRequest(this)
            this.setImageDrawable(null)
            this.setTag(R.id.coil_image_url_tag, null)
            this.setTag(R.id.coil_image_loaded_tag, null)
            this.setTag(R.id.coil_image_filter_version_tag, null)
            return
        }
        // setImageResource is better than coil3 on resources due to attr
        if (imageData is Int) {
            disposeRequest(this)
            this.setImageResource(imageData)
            this.setTag(R.id.coil_image_url_tag, null)
            this.setTag(R.id.coil_image_loaded_tag, null)
            this.setTag(R.id.coil_image_filter_version_tag, null)
            return
        }

        val imageKey = (imageData as? String) ?: imageData.toString()
        val currentFilterVersion = NsfwFilterEngine.configVersion.value
        val isAdultAllowed = context.isNsfwEnabled()
        val shouldCensor = isAdultAllowed && shouldCensorPosters(context)

        // 1. Strict pre-load inspection: if content is already known NSFW via text or AI cache, censor or hide immediately
        if (shouldCensor) {
            val level = NsfwFilterEngine.getFilterLevel(context)
            if ((imageData is String && NsfwFilterEngine.isNsfwUrl(imageData, level)) ||
                OnDeviceNsfwClassifier.isCachedNsfw(imageKey, context, level)
            ) {
                disposeRequest(this)
                applyCensoredPoster(this, imageKey)
                return
            }
        } else if (!isAdultAllowed) {
            val level = NsfwFilterEngine.getFilterLevel(context)
            if (level == NsfwFilterLevel.EXTREME && (imageData is String)) {
                if (imageData.isBlank() || imageData == "null" || (!imageData.startsWith("http://") && !imageData.startsWith("https://") && !imageData.startsWith("/"))) {
                    disposeRequest(this)
                    this.setImageDrawable(null)
                    this.setTag(R.id.coil_image_url_tag, imageKey)
                    this.setTag(R.id.coil_image_loaded_tag, null)
                    this.setTag(R.id.coil_image_filter_version_tag, null)
                    OnDeviceNsfwClassifier.hideParentItem(this)
                    return
                }
            }
            if ((imageData is String && NsfwFilterEngine.isNsfwUrl(imageData, level)) ||
                OnDeviceNsfwClassifier.isCachedNsfw(imageKey, context, level)
            ) {
                disposeRequest(this)
                this.setImageDrawable(null)
                this.setTag(R.id.coil_image_url_tag, imageKey)
                this.setTag(R.id.coil_image_loaded_tag, null)
                this.setTag(R.id.coil_image_filter_version_tag, null)
                OnDeviceNsfwClassifier.hideParentItem(this)
                return
            }
        }

        val loadedKey = this.getTag(R.id.coil_image_loaded_tag)
        val loadedFilterVersion = this.getTag(R.id.coil_image_filter_version_tag) as? Int
        if (loadedKey == imageKey && loadedFilterVersion == currentFilterVersion && this.drawable != null) {
            return
        }

        disposeRequest(this)
        this.setTag(R.id.coil_image_url_tag, imageKey)
        this.setTag(R.id.coil_image_loaded_tag, null)
        this.setTag(R.id.coil_image_filter_version_tag, null)

        val isAlreadyCachedSafe = OnDeviceNsfwClassifier.isCachedSafe(imageKey, context)
        val needsInspection = (!isAdultAllowed || shouldCensor) && !isAlreadyCachedSafe

        val tier = DeviceProfile.tier(context)
        val isPotato = DeviceProfile.isUltraPotato(context)
        val config = DeviceProfile.getCoilConfig(context)
        val allowHw = tier != DeviceTier.LOW && !isPotato && !hasPotentialBrokenHardware() && config.allowHardwareBitmaps

        // headers can be overridden by extensions.
        val requestDisposable = this.load(imageData, SingletonImageLoader.get(context)) {
            this.diskCacheKey(imageKey)
            this.memoryCacheKey(imageKey)
            this.precision(Precision.INEXACT)
            val lp = this@loadImageInternal.layoutParams
            if (this@loadImageInternal.id == R.id.home_scroll_preview) {
                val dm = context.resources.displayMetrics
                if (tier == DeviceTier.LOW || isPotato) {
                    this.size(dm.widthPixels.coerceIn(480, 720), 360)
                } else {
                    this.size(dm.widthPixels.coerceIn(720, 1280), 640)
                }
            } else if (this@loadImageInternal.width <= 0 && (lp == null || lp.width <= 0)) {
                val baseW = com.lagradost.cloudstream3.ui.home.HomeChildItemAdapter.minPosterSize.coerceAtLeast(114)
                val baseH = com.lagradost.cloudstream3.ui.home.HomeChildItemAdapter.maxPosterSize.coerceAtLeast(180)
                if (tier == DeviceTier.LOW || isPotato) {
                    this.size(baseW.coerceAtMost(240), baseH.coerceAtMost(360))
                } else {
                    this.size(baseW.coerceAtMost(480), baseH.coerceAtMost(640))
                }
            }
            if (config.useRgb565) {
                this.bitmapConfig(Bitmap.Config.RGB_565)
            }
            if (needsInspection) {
                // Software bitmap required for zero-copy CPU pixel inspection by TFLite & Canvas
                this.allowHardware(false)
            } else {
                this.allowHardware(allowHw)
            }
            this.httpHeaders(NetworkHeaders.Builder().also { headerBuilder ->
                headerBuilder["User-Agent"] = USER_AGENT
                headers?.forEach { (key, value) ->
                    headerBuilder[key] = value
                }
            }.build())
            builder() // if passed
            if (needsInspection) {
                target(
                    onStart = { placeholder ->
                        val defaultPlaceholder = placeholder?.asDrawable(context.resources)
                            ?: getCachedDrawable(context, R.drawable.default_cover)
                        this@loadImageInternal.setImageDrawable(defaultPlaceholder)
                    },
                    onError = { error ->
                        val defaultError = getCachedDrawable(context, R.drawable.default_cover)
                        this@loadImageInternal.setImageDrawable(error?.asDrawable(context.resources) ?: defaultError)
                        if (!isAdultAllowed) {
                            val level = NsfwFilterEngine.getFilterLevel(context)
                            if (level == NsfwFilterLevel.EXTREME) {
                                OnDeviceNsfwClassifier.hideParentItem(this@loadImageInternal)
                            }
                        } else if (shouldCensor) {
                            applyCensoredPoster(this@loadImageInternal, imageKey)
                        }
                    },
                    onSuccess = { result ->
                        try {
                            val drawable = result.asDrawable(context.resources)
                            val currentActiveTag = this@loadImageInternal.getTag(R.id.coil_image_url_tag)
                            if (currentActiveTag == imageKey) {
                                if (OnDeviceNsfwClassifier.isCachedSafe(imageKey, context)) {
                                    this@loadImageInternal.setImageDrawable(drawable)
                                    this@loadImageInternal.setTag(R.id.coil_image_loaded_tag, imageKey)
                                    this@loadImageInternal.setTag(R.id.coil_image_filter_version_tag, NsfwFilterEngine.configVersion.value)
                                } else {
                                    OnDeviceNsfwClassifier.classifyAndApplyAsync(
                                        imageView = this@loadImageInternal,
                                        imageKey = imageKey,
                                        drawable = drawable
                                    )
                                }
                            }
                        } catch (_: Throwable) {
                            if (!isAdultAllowed) {
                                this@loadImageInternal.setImageDrawable(null)
                                this@loadImageInternal.setTag(R.id.coil_image_loaded_tag, null)
                                val level = NsfwFilterEngine.getFilterLevel(context)
                                if (level == NsfwFilterLevel.EXTREME) {
                                    OnDeviceNsfwClassifier.hideParentItem(this@loadImageInternal)
                                } else {
                                    this@loadImageInternal.setImageResource(R.drawable.default_cover)
                                }
                            } else if (shouldCensor) {
                                applyCensoredPoster(this@loadImageInternal, imageKey)
                            } else {
                                this@loadImageInternal.setImageResource(R.drawable.default_cover)
                            }
                        }
                    }
                )
            } else {
                listener(
                    onSuccess = { _, _ ->
                        this@loadImageInternal.setTag(R.id.coil_image_loaded_tag, imageKey)
                        this@loadImageInternal.setTag(R.id.coil_image_filter_version_tag, NsfwFilterEngine.configVersion.value)
                    }
                )
            }
        }
        this.setTag(R.id.coil_image_disposable_tag, requestDisposable)
    }

    private fun hasPotentialBrokenHardware(): Boolean = DeviceProfile.hasBrokenHardwareGpu()

    /** TYPE_SAFE_LOADERS **/
    fun ImageView.loadImage(
        imageData: UiImage?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = when (imageData) {
        is UiImage.Image -> loadImageInternal(
            imageData = imageData.url,
            headers = imageData.headers,
            builder = builder
        )

        is UiImage.Bitmap -> loadImageInternal(imageData = imageData.bitmap, builder = builder)
        is UiImage.Drawable -> loadImageInternal(imageData = imageData.resId, builder = builder)
        null -> loadImageInternal(null, builder = builder)
    }

    fun ImageView.loadImage(
        imageData: String?,
        headers: Map<String, String>? = null,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, headers = headers, builder = builder)

    fun ImageView.loadImage(
        imageData: Uri?,
        headers: Map<String, String>? = null,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, headers = headers, builder = builder)

    fun ImageView.loadImage(
        imageData: File?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)

    fun ImageView.loadImage(
        @DrawableRes imageData: Int?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)

    fun ImageView.loadImage(
        imageData: Drawable?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)

    fun ImageView.loadImage(
        imageData: Bitmap?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)

    fun ImageView.loadImage(
        imageData: ByteArray?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)

    fun ImageView.loadImage(
        imageData: ByteBuffer?,
        builder: ImageRequest.Builder.() -> Unit = {}
    ) = loadImageInternal(imageData = imageData, builder = builder)
}
