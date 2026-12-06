package com.rakazo.notifications.cover.npu

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Log
import com.rakazo.notifications.NotificationStorage
import com.rakazo.notifications.R
import com.rakazo.notifications.localizedContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.zip.ZipFile

/**
 * SenseVoice Small as sherpa-onnx compiles it for one Snapdragon's NPU: Korean, English, Japanese,
 * Chinese and Cantonese, [SECONDS] seconds at a time. It is fetched over Wi-Fi the first time the
 * cover assistant opens, and until then the phone's own recognizer listens.
 */
internal class SenseVoiceModel private constructor(private val context: Context, soc: String) {
  val name = "sherpa-onnx-qnn-$soc-binary-$SECONDS-seconds-sense-voice-zh-en-ja-ko-yue-2024-07-17-int8"
  private val dir = File(context.noBackupFilesDir, "speech/$name")
  val contextBinary = File(dir, "model.bin")
  val tokens = File(dir, "tokens.txt")
  val ready: Boolean get() = contextBinary.isFile && tokens.isFile

  private val prefs = context.getSharedPreferences("rakazo_npu_speech", Context.MODE_PRIVATE)

  /** This model on this install of the app; a new install tries the NPU again. */
  private val install: String by lazy {
    "$name@" + context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
  }

  /**
   * False once loading it ended the app: sherpa-onnx exits the process when the NPU refuses a
   * model, so [loading] is marked before each load and cleared after it.
   */
  fun usable(): Boolean {
    if (prefs.getString(LOADING, null) == install) {
      Log.w(TAG, "The NPU speech model stopped the app while loading; using the phone's recognizer")
      prefs.edit().remove(LOADING).putString(BROKEN, install).commit()
    }
    return prefs.getString(BROKEN, null) != install
  }

  fun loading() {
    prefs.edit().putString(LOADING, install).commit()
  }

  fun loaded(ok: Boolean) {
    prefs.edit().remove(LOADING).apply { if (!ok) putString(BROKEN, install) }.apply()
  }

  /** Starts, resumes or finishes fetching the model in the background. */
  fun fetch() {
    background.execute {
      runCatching { advanceFetch() }.onFailure { Log.w(TAG, "Could not fetch the NPU speech model", it) }
    }
  }

  private fun advanceFetch() {
    if (ready) return
    val manager = context.getSystemService(DownloadManager::class.java) ?: return
    val id = prefs.getLong(name, -1L)
    val status = if (id < 0) null else manager.query(DownloadManager.Query().setFilterById(id)).use {
      if (it.moveToFirst()) it.getInt(it.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)) else null
    }
    val archive = File(context.getExternalFilesDir(DOWNLOADS), "$name.tar.bz2")
    when (status) {
      DownloadManager.STATUS_PENDING, DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PAUSED -> return
      DownloadManager.STATUS_SUCCESSFUL -> {
        unpack(archive)
        // Also deletes the archive.
        manager.remove(id)
        prefs.edit().remove(name).apply()
      }
      else -> {
        if (id >= 0) manager.remove(id)
        archive.delete()
        val copy = localizedContext(context, NotificationStorage(context).locale)
        val request = DownloadManager.Request(Uri.parse("$RELEASES/$name.tar.bz2"))
          .setTitle(copy.getString(R.string.rakazo_npu_speech_model))
          .setAllowedOverMetered(false)
          .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
          .setDestinationInExternalFilesDir(context, DOWNLOADS, archive.name)
        prefs.edit().putLong(name, manager.enqueue(request)).apply()
      }
    }
  }

  /** Keeps only the compiled model and its tokens, and moves them in place only once both are whole. */
  private fun unpack(archive: File) {
    val partial = File(dir.path + ".partial").apply { deleteRecursively(); mkdirs() }
    TarArchiveInputStream(BZip2CompressorInputStream(archive.inputStream().buffered())).use { tar ->
      while (true) {
        val entry = tar.nextEntry ?: break
        val file = entry.name.substringAfterLast('/')
        if (!entry.isDirectory && (file == contextBinary.name || file == tokens.name)) {
          File(partial, file).outputStream().use { tar.copyTo(it) }
        }
      }
    }
    check(File(partial, contextBinary.name).isFile && File(partial, tokens.name).isFile) {
      "The NPU speech model archive is incomplete"
    }
    dir.deleteRecursively()
    check(partial.renameTo(dir)) { "Could not move the NPU speech model in place" }
  }

  /**
   * Where the NPU can read its HTP skeleton libraries. When the APK keeps native libraries
   * compressed in place, they are copied out once per install of the app.
   */
  fun skeletonDir(): String {
    val native = File(context.applicationInfo.nativeLibraryDir)
    if (native.list()?.any(SKELETON::matches) == true) return native.path
    val root = File(context.noBackupFilesDir, "qnn")
    val dir = File(root, install.substringAfter('@'))
    if (dir.isDirectory) return dir.path
    root.deleteRecursively()
    val partial = File(root, "partial").apply { mkdirs() }
    val apks = listOf(context.applicationInfo.sourceDir) + context.applicationInfo.splitSourceDirs.orEmpty()
    for (apk in apks) {
      ZipFile(apk).use { zip ->
        for (entry in zip.entries()) {
          val file = entry.name.substringAfterLast('/')
          if (entry.name.startsWith("lib/arm64-v8a/") && SKELETON.matches(file)) {
            zip.getInputStream(entry).use { input -> File(partial, file).outputStream().use(input::copyTo) }
          }
        }
      }
    }
    check(partial.renameTo(dir)) { "Could not copy the NPU libraries" }
    return dir.path
  }

  companion object {
    const val SECONDS = 10
    private const val TAG = "RakazoNpuSpeech"
    private const val RELEASES = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models-qnn-binary"
    private const val DOWNLOADS = "speech"
    private const val LOADING = "loading"
    private const val BROKEN = "broken"
    private val SKELETON = Regex("libQnnHtpV\\d+Skel\\.so")

    /** Snapdragons sherpa-onnx publishes the model for; the NPU engine stays off elsewhere. */
    private val SOCS = setOf("SM8350", "SM8450", "SM8475", "SM8550", "SM8650", "SM8750", "SM8850")
    private val background = Executors.newSingleThreadExecutor()

    fun forThisPhone(context: Context): SenseVoiceModel? {
      if (Build.VERSION.SDK_INT < 31) return null
      val soc = Build.SOC_MODEL.uppercase()
      return if (soc in SOCS) SenseVoiceModel(context.applicationContext, soc) else null
    }
  }
}
