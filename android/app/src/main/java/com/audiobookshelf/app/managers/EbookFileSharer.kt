package com.audiobookshelf.app.managers

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.audiobookshelf.app.BuildConfig
import com.audiobookshelf.app.data.Book
import com.audiobookshelf.app.data.ebookFormatToMimeType
import com.audiobookshelf.app.device.DeviceManager
import com.audiobookshelf.app.plugins.AbsLogger
import com.audiobookshelf.app.server.ApiHandler
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Hands a single ebook file to another app, through the share sheet or "open with".
 *
 * The file is copied from the downloaded book, or fetched from the server, into
 * cacheDir/shared-ebooks, which the FileProvider exposes to the receiving app.
 */
class EbookFileSharer(private val context: Context, private val apiHandler: ApiHandler) {
  private val tag = "EbookFileSharer"

  private val client =
          OkHttpClient.Builder()
                  .connectTimeout(30, TimeUnit.SECONDS)
                  .readTimeout(60, TimeUnit.SECONDS)
                  .build()

  private val rootDir
    get() = File(context.cacheDir, "shared-ebooks")

  /**
   * Calls [onResult] on a background thread with the file ready to be shared.
   * An empty [libraryItemId] means only the downloaded copy is used.
   */
  fun prepare(
          libraryItemId: String,
          fileIno: String,
          filename: String,
          localLibraryItemId: String,
          onResult: (Result<File>) -> Unit
  ) {
    thread {
      try {
        deleteOldFiles()
        val itemId = libraryItemId.ifEmpty { localLibraryItemId }
        val folder = File(rootDir, "${safeName(itemId)}/${safeName(fileIno)}")
        val target = File(folder, safeName(filename))
        if (copyDownloadedFile(localLibraryItemId, fileIno, target)) {
          onResult(Result.success(target))
        } else if (libraryItemId.isEmpty()) {
          throw IOException("The downloaded file is missing")
        } else {
          fetchFromServer(libraryItemId, fileIno, target, null, onResult)
        }
      } catch (e: Exception) {
        onResult(Result.failure(e))
      }
    }
  }

  fun launch(activity: Activity, file: File, openWith: Boolean) {
    val uri = FileProvider.getUriForFile(activity, "${BuildConfig.APPLICATION_ID}.fileprovider", file)
    val mimeType = ebookFormatToMimeType(file.extension)
    val intent =
            if (openWith) Intent(Intent.ACTION_VIEW).setDataAndType(uri, mimeType)
            else Intent(Intent.ACTION_SEND).setType(mimeType).putExtra(Intent.EXTRA_STREAM, uri)
    // The clip data carries the read permission through the chooser
    intent.clipData = ClipData.newRawUri(file.name, uri)
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    activity.startActivity(Intent.createChooser(intent, file.name))
  }

  private fun copyDownloadedFile(localLibraryItemId: String, fileIno: String, target: File): Boolean {
    if (localLibraryItemId.isEmpty()) return false
    val localItem = DeviceManager.dbManager.getLocalLibraryItem(localLibraryItemId) ?: return false
    val ebook = (localItem.media as? Book)?.ebookFile?.takeIf { it.ino == fileIno } ?: return false
    val localFile = localItem.localFiles.find { it.id == ebook.localFileId } ?: return false
    if (!localFile.exists(context)) return false

    return try {
      val input =
              if (localFile.contentUrl.startsWith("content:"))
                      context.contentResolver.openInputStream(Uri.parse(localFile.contentUrl))
              else File(localFile.absolutePath).inputStream()
      input?.use { write(it, target) } != null
    } catch (e: Exception) {
      AbsLogger.error(tag, "Could not copy the downloaded file ${target.name}: ${e.message}")
      false
    }
  }

  /** [refreshedToken] is set on the retry after the access token was refreshed */
  private fun fetchFromServer(
          libraryItemId: String,
          fileIno: String,
          target: File,
          refreshedToken: String?,
          onResult: (Result<File>) -> Unit
  ) {
    val config = DeviceManager.serverConnectionConfig ?: throw IOException("Not connected to a server")
    val request =
            Request.Builder()
                    .url("${config.address}/api/items/$libraryItemId/file/$fileIno/download")
                    .addHeader("Authorization", "Bearer ${refreshedToken ?: config.token}")
                    .build()

    client.newCall(request).execute().use { response ->
      if (response.code == 401 && refreshedToken == null) {
        apiHandler.refreshAuthTokens(config.id) { result ->
          if (result is ApiHandler.RefreshResult.Success) {
            thread {
              try {
                fetchFromServer(libraryItemId, fileIno, target, result.accessToken, onResult)
              } catch (e: Exception) {
                onResult(Result.failure(e))
              }
            }
          } else {
            onResult(Result.failure(IOException("Authentication failed - login again")))
          }
        }
        return
      }
      if (!response.isSuccessful) throw IOException("Server returned code ${response.code}")

      // OkHttp throws if the connection ends before the announced content length
      response.body!!.byteStream().use { write(it, target) }
      onResult(Result.success(target))
    }
  }

  /** Writes to a temporary file first so a broken transfer never leaves a partial book behind */
  private fun write(input: InputStream, target: File) {
    val folder = target.parentFile!!
    folder.mkdirs()
    val temporary = File.createTempFile("share", ".part", folder)
    try {
      temporary.outputStream().use { input.copyTo(it) }
      if (!temporary.renameTo(target)) throw IOException("Could not save the file")
    } finally {
      temporary.delete()
    }
  }

  /** The receiving app may still be reading a shared file, so only day old ones are removed */
  private fun deleteOldFiles() {
    val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1)
    rootDir.walkBottomUp()
            .filter { it != rootDir && it.lastModified() < cutoff }
            .forEach { it.delete() }
  }

  private fun safeName(name: String): String {
    val cleaned = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
    return if (cleaned.isBlank() || cleaned == "." || cleaned == "..") "ebook" else cleaned
  }
}
