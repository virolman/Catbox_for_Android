package com.android.catboxclient

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.StringRes
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class UploadOptions(
    val service: ServiceType = ServiceType.CATBOX,
    val litterboxTime: LitterboxTime = LitterboxTime.HOUR_1
)

/**
 * 保存使用者選擇（服務、Litterbox 保存時間）
 * 送出上傳請求
 * 觀察 UploadStateHolder 的狀態給 UI
 */
class MainViewModel : ViewModel() {
    val uploadState: StateFlow<UploadState> = UploadStateHolder.state

    private val _options = MutableStateFlow(UploadOptions())
    val options: StateFlow<UploadOptions> = _options.asStateFlow()

    fun onServiceSelected(service: ServiceType) =
        _options.update { it.copy(service = service) }

    fun onLitterboxTimeSelected(time: LitterboxTime) =
        _options.update { it.copy(litterboxTime = time) }

    fun uploadFile(context: Context, uri: Uri) {
        if (uploadState.value is UploadState.Loading) return

        UploadStateHolder.set(UploadState.Loading(0f))
        val options = _options.value
        val scheduled = UploadScheduler.enqueue(
            context, UploadRequest(uri, options.service, options.litterboxTime)
        )
        if (!scheduled) {
            UploadStateHolder.set(UploadState.Error(R.string.error_schedule_failed))
        }
    }

    /** Archivo recibido desde el menú "Compartir" de Android, a la espera de que el usuario lo suba. */
    private val _sharedFile = MutableStateFlow<SharedFile?>(null)
    val sharedFile: StateFlow<SharedFile?> = _sharedFile.asStateFlow()

    fun onFileShared(context: Context, uri: Uri) {
        if (uploadState.value is UploadState.Loading) return
        if (uploadState.value !is UploadState.Idle) UploadStateHolder.reset()
        _sharedFile.value = SharedFile(uri, queryDisplayName(context, uri))
    }

    fun clearSharedFile() {
        _sharedFile.value = null
    }

    /**
     * El permiso de lectura que llega con el intent de "Compartir" sólo vale para esta Activity,
     * no para el servicio en segundo plano que hace la subida. Por eso primero copiamos el archivo
     * a la caché de la app y lo pasamos al servicio a través de nuestro propio FileProvider.
     */
    fun uploadSharedFile(context: Context) {
        val shared = _sharedFile.value ?: return
        if (uploadState.value is UploadState.Loading) return
        val app = context.applicationContext

        UploadStateHolder.set(UploadState.Loading(0f))
        viewModelScope.launch {
            val localUri = withContext(Dispatchers.IO) {
                runCatching { copyToCache(app, shared) }.getOrNull()
            }
            if (localUri == null) {
                UploadStateHolder.set(UploadState.Error(R.string.error_read_file))
                return@launch
            }
            _sharedFile.value = null
            val options = _options.value
            val scheduled = UploadScheduler.enqueue(
                app, UploadRequest(localUri, options.service, options.litterboxTime)
            )
            if (!scheduled) {
                UploadStateHolder.set(UploadState.Error(R.string.error_schedule_failed))
            }
        }
    }

    private fun copyToCache(context: Context, shared: SharedFile): Uri {
        val dir = File(context.cacheDir, "shared")
        // Borra copias de subidas anteriores para no acumular espacio
        dir.listFiles()?.forEach { it.deleteRecursively() }
        val target = File(File(dir, System.currentTimeMillis().toString()).apply { mkdirs() }, shared.name)
        val input = context.contentResolver.openInputStream(shared.uri)
            ?: throw IllegalStateException("No se pudo abrir el archivo")
        input.use { inp -> target.outputStream().use { out -> inp.copyTo(out) } }
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", target)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String {
        val raw = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
                }
        }.getOrNull() ?: uri.lastPathSegment
        var name = raw?.substringAfterLast('/')?.replace(Regex("[\\\\/:*?\"<>|\\r\\n]"), "_")
        if (name.isNullOrBlank()) name = "archivo_${System.currentTimeMillis()}"
        if (!name.contains('.')) {
            val mime = context.contentResolver.getType(uri)
            val ext = mime?.let { android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
            if (ext != null) name = "$name.$ext"
        }
        return name
    }

    fun cancelUpload(context: Context) = UploadScheduler.cancel(context)

    fun resetState() = UploadStateHolder.reset()
}

data class SharedFile(val uri: Uri, val name: String)

sealed interface UploadState {
    data object Idle : UploadState
    data class Loading(val progress: Float) : UploadState
    data class Success(val url: String, val qrBitmap: Bitmap) : UploadState
    data class Error(
        @StringRes val messageRes: Int,
        val args: List<Any> = emptyList()
    ) : UploadState
}