package one.plaza.nightwaveplaza.player

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import one.plaza.nightwaveplaza.api.ApiClient
import timber.log.Timber

@UnstableApi
class ArtworkBitmapLoader(context: Context) : BitmapLoader {
    private val appContext = context.applicationContext
    private val fallbackUri: Uri = PlazaMediaLibrary.defaultArtworkUri(appContext)
    // Wrap OkHttpDataSource with DefaultDataSource so android.resource fallback URIs resolve locally
    private val delegate: BitmapLoader = DataSourceBitmapLoader.Builder(appContext)
        .setDataSourceFactory(
            DefaultDataSource.Factory(
                appContext,
                OkHttpDataSource.Factory(ApiClient.client)
            )
        )
        .build()

    override fun supportsMimeType(mimeType: String): Boolean = delegate.supportsMimeType(mimeType)

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> = delegate.decodeBitmap(data)

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
        val future = delegate.loadBitmap(uri)
        if (uri == fallbackUri) return future
        return Futures.catchingAsync(
            future,
            Exception::class.java,
            { error ->
                Timber.w(error, "Artwork load failed for %s, using fallback", uri)
                delegate.loadBitmap(fallbackUri)
            },
            MoreExecutors.directExecutor()
        )
    }
}
