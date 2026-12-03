package art.anjing.tigertv

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import art.anjing.tigertv.core.CoreService
import art.anjing.tigertv.core.USER_AGENT
import okio.Path.Companion.toPath

class TigerTVApplication : Application(), SingletonImageLoader.Factory {

    val core: CoreService by lazy {
        CoreService(
            cacheDir.resolve("shared-v1").absolutePath,
            historyDirectory = filesDir.resolve("shared-v1").absolutePath,
        )
    }

    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = {
                    OkHttpClient.Builder()
                        .dispatcher(Dispatcher().apply {
                            maxRequests = 8
                            maxRequestsPerHost = 4
                        })
                        .addNetworkInterceptor { chain ->
                            chain.proceed(chain.request().newBuilder().header("User-Agent", USER_AGENT).build())
                        }
                        .build()
                }))
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("cover_images").absolutePath.toPath())
                    .maxSizeBytes(64L * 1024 * 1024)
                    .build()
            }
            .build()
}
