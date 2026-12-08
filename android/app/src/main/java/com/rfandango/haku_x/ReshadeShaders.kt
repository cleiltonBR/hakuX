package com.rfandango.haku_x

import android.content.Context
import android.util.Log
import com.rfandango.haku_x.data.AppPrefs
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream

/**
 * The official ReShade shader collection, downloaded and installed
 * automatically like the PC ReShade installer does — the user never picks
 * a file or a folder.
 *
 * The packs are the ones the PC installer's EffectPackages.ini downloads
 * by default: "Standard effects" (required) + "SweetFX" + "Legacy effects"
 * (Bloom lives there). The zips land in the app's internal storage
 * (filesDir/reshade-shaders, Shaders/ + Textures/), with visible progress
 * in the quick menu. A failed download shows an error in PT-BR and can be
 * retried; there is no file-picker fallback.
 *
 * v1 runs native GLSL equivalents of the curated color-only effects
 * (bloom, vibrance, color grading, vignette) — the .fx files themselves
 * are not compiled yet (a real FX compiler is future work). The installed
 * files are what gates the effects in the quick menu, and what a future
 * version will execute.
 */
object ReshadeShaders {
  private const val TAG = "hakuX-reshade"

  private data class Pack(val name: String, val url: String, val marker: String)

  private val PACKS = listOf(
    Pack("Standard effects", "https://github.com/crosire/reshade-shaders/archive/slim.zip", "Shaders/LUT.fx"),
    Pack("SweetFX", "https://github.com/CeeJayDK/SweetFX/archive/master.zip", "Shaders/SweetFX/Vibrance.fx"),
    Pack("Legacy effects", "https://github.com/crosire/reshade-shaders/archive/legacy.zip", "Shaders/Bloom.fx"),
  )

  const val DIR_NAME = "reshade-shaders"
  val packCount: Int get() = PACKS.size

  enum class State { NOT_STARTED, DOWNLOADING, INSTALLED, FAILED }

  /** Download state, read by the quick menu (updated on the download thread). */
  @Volatile var state: State = State.NOT_STARTED
  @Volatile var packIndex: Int = 0
  @Volatile var phase: String = ""
  @Volatile var downloadedMB: Float = 0f
  @Volatile var totalMB: Float = -1f
  @Volatile var error: String? = null

  fun dir(context: Context): File = File(context.filesDir, DIR_NAME)

  /** Installed means the flag is set and every pack's marker .fx is on disk. */
  fun isInstalled(context: Context): Boolean {
    if (!AppPrefs(context).reshadeShadersInstalled) return false
    val root = dir(context)
    return PACKS.all { File(root, it.marker).isFile }
  }

  /** Best-effort check whether a failure message points to a network problem. */
  private fun isNetworkError(message: String): Boolean {
    val m = message.lowercase()
    return m.contains("http ") || m.contains("unknownhost") || m.contains("connect") ||
      m.contains("socket") || m.contains("timeout") || m.contains("timed out") ||
      m.contains("resolve") || m.contains("network") || m.contains("ssl") ||
      m.contains("econnrefused") || m.contains("ehostunreach")
  }

  /** One-line PT-BR status for the quick menu's download UI. */
  fun progressText(): String = when (state) {
    State.DOWNLOADING -> {
      val pack = PACKS.getOrNull(packIndex)
      val where = if (pack != null) "Pacote ${packIndex + 1} de ${PACKS.size} (${pack.name})" else ""
      val mb = if (totalMB > 0) "%.1f de %.1f MB".format(downloadedMB, totalMB)
        else "%.1f MB".format(downloadedMB)
      "$phase $where — $mb"
    }
    State.FAILED -> {
      val e = error
      if (e != null && !isNetworkError(e)) "Falha: $e"
      else "Falha ao baixar os shaders. Verifique a sua internet e tente de novo."
    }
    State.INSTALLED -> "Shaders do ReShade instalados."
    State.NOT_STARTED -> "Os shaders do ReShade serão baixados automaticamente."
  }

  /**
   * Downloads and installs all packs on a background thread. Callbacks run
   * on that thread: the caller posts them to the UI thread. A second call
   * while a download runs is ignored.
   */
  fun install(context: Context, onUpdate: () -> Unit, onDone: (Boolean) -> Unit) {
    if (state == State.DOWNLOADING) return
    state = State.DOWNLOADING
    error = null
    Thread {
      val ok = try {
        downloadAll(context, onUpdate)
      } catch (e: Exception) {
        Log.w(TAG, "ReShade shader download failed", e)
        error = e.message ?: "erro desconhecido"
        state = State.FAILED
        false
      }
      onDone(ok)
    }.start()
  }

  private fun downloadAll(context: Context, onUpdate: () -> Unit): Boolean {
    val root = dir(context)
    val tmp = File(context.cacheDir, "reshade-shaders-install")
    tmp.deleteRecursively()
    tmp.mkdirs()
    try {
      PACKS.forEachIndexed { index, pack ->
        packIndex = index
        phase = "Baixando"
        downloadedMB = 0f
        totalMB = -1f
        onUpdate()
        val zip = File(tmp, "pack$index.zip")
        download(pack.url, zip, onUpdate)
        phase = "Instalando"
        onUpdate()
        extract(zip, root)
        zip.delete()
      }
      if (!PACKS.all { File(root, it.marker).isFile }) {
        throw IOException("instalação incompleta: faltam arquivos do pacote")
      }
      AppPrefs(context).reshadeShadersInstalled = true
      state = State.INSTALLED
      onUpdate()
      return true
    } catch (e: Exception) {
      Log.w(TAG, "ReShade shader download failed", e)
      error = e.message ?: "erro desconhecido"
      state = State.FAILED
      return false
    } finally {
      tmp.deleteRecursively()
    }
  }

  private fun download(url: String, dest: File, onUpdate: () -> Unit) {
    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
      connectTimeout = 30000
      readTimeout = 60000
      setRequestProperty("User-Agent", "HakuX")
      instanceFollowRedirects = true
    }
    try {
      if (conn.responseCode != HttpURLConnection.HTTP_OK) {
        throw IOException("HTTP ${conn.responseCode} em $url")
      }
      totalMB = if (conn.contentLength > 0) conn.contentLength / 1048576f else -1f
      conn.inputStream.use { input ->
        FileOutputStream(dest).use { out ->
          val buf = ByteArray(64 * 1024)
          var read: Int
          var total = 0L
          var lastUpdate = 0L
          while (input.read(buf).also { read = it } != -1) {
            out.write(buf, 0, read)
            total += read
            val now = System.currentTimeMillis()
            if (now - lastUpdate > 250) {
              downloadedMB = total / 1048576f
              onUpdate()
              lastUpdate = now
            }
          }
          downloadedMB = total / 1048576f
        }
      }
    } finally {
      conn.disconnect()
    }
  }

  /** Extracts a GitHub zip, dropping its top-level folder (reshade-shaders-slim/...). */
  private fun extract(zip: File, root: File) {
    val rootPath = root.canonicalPath + File.separator
    ZipInputStream(zip.inputStream().buffered()).use { zin ->
      var entry = zin.nextEntry
      while (entry != null) {
        val rel = entry.name.substringAfter('/', "")
        if (rel.isNotEmpty()) {
          val out = File(root, rel)
          if (out.canonicalPath.startsWith(rootPath)) {
            if (entry.isDirectory) {
              out.mkdirs()
            } else {
              out.parentFile?.mkdirs()
              out.outputStream().use { o -> zin.copyTo(o) }
            }
          }
        }
        zin.closeEntry()
        entry = zin.nextEntry
      }
    }
  }
}
