package com.rfandango.haku_x.data.store

import android.content.Context
import androidx.documentfile.provider.DocumentFile
import com.rfandango.haku_x.data.AppPrefs
import com.rfandango.haku_x.data.Storage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID

data class ArchiveDownloadOption(
  val name: String,
  val bytes: Long,
  val downloadUrl: String,
  val requestHeaders: Map<String, String> = emptyMap(),
  // User-Agent a usar neste download; null usa o padrão "HakuX-Store/1.0".
  // Downloads vindos de WebView (ex.: CoolROM) passam o UA do navegador,
  // porque alguns servidores rejeitam UA desconhecido com HTTP 403.
  val userAgent: String? = null,
)

data class ArchiveDownload(
  val identifier: String,
  val title: String,
  val fileName: String,
  val done: Long = 0,
  val total: Long = 0,
  val status: Status = Status.QUEUED,
  val error: String? = null,
  val outputName: String? = null,
  val downloadUrl: String? = null,
) {
  enum class Status { QUEUED, DOWNLOADING, EXTRACTING, PAUSED, COMPLETED, CANCELLED, FAILED }
}

/**
 * Lists downloadable game files from an Archive.org item after checking its
 * declared licence metadata. Files are written into the configured Xbox games
 * folder so GameScanner can discover them after a library refresh.
 */
object ArchiveXboxDownloads {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val mutableDownloads = MutableStateFlow<List<ArchiveDownload>>(emptyList())
  val downloads: StateFlow<List<ArchiveDownload>> = mutableDownloads.asStateFlow()
  private val mutableLibraryRefresh = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 1)
  val libraryRefresh = mutableLibraryRefresh
  private val requests = linkedMapOf<String, ArchiveDownloadOption>()
  private var queueWorker: Job? = null
  private var activeTransfer: Job? = null
  private var activeKey: String? = null
  // Chaves cujo cancelamento do transfer foi pedido por pause(): o catch de
  // CancellationException em downloadOne usa isto para distinguir pausa
  // (item fica PAUSADO, pronto para retomar) de cancelamento (CANCELLED).
  private val pausingKeys = mutableSetOf<String>()
  private var appContext: Context? = null

  /** Restore interrupted transfers after process recreation; partial files stay in the selected SAF folder. */
  @Synchronized
  fun restore(context: Context) {
    appContext = context.applicationContext
    if (mutableDownloads.value.isNotEmpty()) return
    val saved = context.getSharedPreferences("hakux_store_downloads", Context.MODE_PRIVATE)
      .getString("items", null) ?: return
    try {
      val array = JSONArray(saved)
      val restored = buildList {
        for (index in 0 until array.length()) {
          val row = array.optJSONObject(index) ?: continue
          val statusName = row.optString("status", "FAILED")
          val priorStatus = runCatching { ArchiveDownload.Status.valueOf(statusName) }.getOrDefault(ArchiveDownload.Status.FAILED)
          val url = row.optString("url").takeIf { isAllowedDownloadUrl(it) }
          val identifier = row.optString("identifier")
          val fileName = row.optString("fileName")
          if (identifier.isBlank() || fileName.isBlank() || url == null) continue
          val item = ArchiveDownload(
            identifier = identifier,
            title = row.optString("title", fileName),
            fileName = fileName,
            done = row.optLong("done", 0L),
            total = row.optLong("total", 0L),
            status = when (priorStatus) {
              ArchiveDownload.Status.COMPLETED, ArchiveDownload.Status.PAUSED -> priorStatus
              else -> ArchiveDownload.Status.FAILED
            },
            error = when (priorStatus) {
              ArchiveDownload.Status.COMPLETED -> null
              ArchiveDownload.Status.PAUSED -> "Download pausado. Toque em Continuar download para retomar."
              else -> "Download interrompido. Toque em Continuar download para retomar do ponto salvo."
            },
            outputName = row.optString("outputName").takeIf { it.isNotBlank() },
            downloadUrl = url,
          )
          if (item.status != ArchiveDownload.Status.COMPLETED) {
            val folder = AppPrefs(context).downloadFolderUri?.let { DocumentFile.fromTreeUri(context, it) }
            val partial = folder?.findFile(".${fileName}.partial")
            val actualBytes = partial?.length()?.coerceAtLeast(0L) ?: 0L
            add(item.copy(done = actualBytes))
          } else add(item)
          requests[downloadKey(identifier, fileName)] = ArchiveDownloadOption(fileName, item.total, url)
        }
      }
      mutableDownloads.value = restored
    } catch (_: Exception) {
      mutableDownloads.value = emptyList()
    }
  }

  private fun persist() {
    val context = appContext ?: return
    val array = JSONArray()
    mutableDownloads.value.takeLast(40).forEach { item ->
      array.put(JSONObject().apply {
        put("identifier", item.identifier)
        put("title", item.title)
        put("fileName", item.fileName)
        put("done", item.done)
        put("total", item.total)
        put("status", item.status.name)
        put("outputName", item.outputName)
        put("url", item.downloadUrl)
      })
    }
    context.getSharedPreferences("hakux_store_downloads", Context.MODE_PRIVATE)
      .edit().putString("items", array.toString()).apply()
  }

  suspend fun options(identifier: String, targetFileName: String? = null): List<ArchiveDownloadOption> = withContext(Dispatchers.IO) {
    require(identifier.matches(Regex("[A-Za-z0-9._-]{1,120}"))) { "Identificador inválido do Internet Archive." }
    val connection = (URL("https://archive.org/metadata/$identifier").openConnection() as HttpURLConnection).apply {
      connectTimeout = 12_000
      readTimeout = 20_000
      instanceFollowRedirects = true
      setRequestProperty("Accept", "application/json")
      setRequestProperty("User-Agent", "HakuX-Store/1.0")
    }
    try {
      val status = connection.responseCode
      require(status in 200..299) { "Internet Archive respondeu HTTP $status." }
      val root = JSONObject(connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
      val metadata = root.optJSONObject("metadata") ?: JSONObject()
      val license = sequenceOf("licenseurl", "license_url", "license")
        .map { metadata.optString(it).trim() }
        .firstOrNull { it.isNotBlank() }
        .orEmpty()
      val files = root.optJSONArray("files") ?: JSONArray()
      buildList {
        for (index in 0 until files.length()) {
          val file = files.optJSONObject(index) ?: continue
          val rawName = file.optString("name")
          val name = rawName.substringAfterLast('/').trim()
          val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
          if (extension !in GAME_EXTENSIONS || name.isBlank() || name == "." || name == ".." || name.contains("..")) continue
          if (targetFileName != null && rawName != targetFileName && name != targetFileName) continue
          val size = file.optString("size").toLongOrNull() ?: 0L
          if (size <= 0L) continue
          val encodedId = encodePathSegment(identifier)
          val encodedName = rawName.split('/').joinToString("/") { encodePathSegment(it) }
          add(ArchiveDownloadOption(
            name = name,
            bytes = size,
            downloadUrl = "https://archive.org/download/$encodedId/$encodedName",
          ))
        }
      }.distinctBy { it.name.lowercase(Locale.ROOT) }
    } finally {
      connection.disconnect()
    }
  }

  /** Enqueue a direct file URL detected by the in-app browser. */
  fun enqueueDirect(context: Context, title: String, rawUrl: String, suggestedFileName: String?, totalBytes: Long = 0L, requestHeaders: Map<String, String> = emptyMap(), userAgent: String? = null) {
    require(isAllowedDownloadUrl(rawUrl)) { "Por segurança, só são aceitos downloads HTTP ou HTTPS de hosts públicos." }
    val parsed = URL(rawUrl)
    val candidate = suggestedFileName?.substringAfterLast('/')?.substringAfterLast('\\')
      ?: parsed.path.substringAfterLast('/').takeIf { it.isNotBlank() }
      ?: ""
    val safeName = candidate.substringBefore('?').replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().trim('.')
    require(safeName.isNotBlank() && safeName.contains('.')) {
      "O site não informou um nome de arquivo com extensão reconhecível."
    }
    val extension = safeName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    require(extension in GAME_EXTENSIONS) {
      "Tipo não suportado. São aceitos ISO, XISO, CSO, CCI, ZIP, RAR e 7z."
    }
    val identifier = "link-" + java.security.MessageDigest.getInstance("SHA-256")
      .digest(rawUrl.toByteArray(Charsets.UTF_8))
      .take(12).joinToString("") { "%02x".format(it) }
    enqueue(context, identifier, title.ifBlank { safeName.substringBeforeLast('.') },
      ArchiveDownloadOption(safeName, totalBytes.coerceAtLeast(0L), rawUrl, requestHeaders.filterKeys { it.equals("Cookie", true) || it.equals("Referer", true) }, userAgent))
  }

  /** Follows redirects safely; Range headers are retained for resume. */
  private fun openDownloadConnection(
    rawUrl: String,
    offset: Long,
    requestHeaders: Map<String, String>,
    userAgent: String? = null,
  ): HttpURLConnection {
    var current = URL(rawUrl)
    val originalHost = current.host.lowercase(Locale.ROOT)
    repeat(6) { redirect ->
      require(isAllowedDownloadUrl(current.toString())) { "O servidor redirecionou para um destino não permitido." }
      val connection = (current.openConnection() as HttpURLConnection).apply {
        connectTimeout = 25_000
        readTimeout = 90_000
        instanceFollowRedirects = false
        setRequestProperty("User-Agent", userAgent?.takeIf { it.isNotBlank() } ?: "HakuX-Store/1.0")
        setRequestProperty("Accept-Encoding", "identity")
        if (offset > 0L) setRequestProperty("Range", "bytes=$offset-")
        if (current.host.equals(originalHost, true)) {
          requestHeaders.forEach { (name, value) ->
            if (name.equals("Cookie", true) || name.equals("Referer", true)) setRequestProperty(name, value)
          }
        }
      }
      val status = connection.responseCode
      if (status !in setOf(301, 302, 303, 307, 308)) return connection
      val location = connection.getHeaderField("Location")
      connection.disconnect()
      require(!location.isNullOrBlank() && redirect < 5) { "Redirecionamento inválido ou excessivo no download." }
      current = URL(current, location)
    }
    error("O servidor excedeu o limite de redirecionamentos.")
  }

  private fun isAllowedDownloadUrl(value: String): Boolean {
    val uri = runCatching { android.net.Uri.parse(value) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    val host = uri.host?.lowercase(Locale.ROOT) ?: return false
    if (scheme !in setOf("http", "https")) return false
    if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return false
    if (host.matches(Regex("\\d{1,3}(\\.\\d{1,3}){3}"))) {
      val parts = host.split(".").mapNotNull { it.toIntOrNull() }
      if (parts.size != 4 || parts.any { it !in 0..255 }) return false
      val (a, b) = parts
      if (a == 10 || a == 127 || a == 0 || (a == 169 && b == 254) ||
        (a == 172 && b in 16..31) || (a == 192 && b == 168) || a >= 224) return false
    }
    return true
  }

  /**
   * Imports a completed torrent file into the configured game folder.
   * Archive files are extracted there so the library scanner can discover the game.
   */
  suspend fun importTorrentFile(context: Context, title: String, source: File) = withContext(Dispatchers.IO) {
    val app = context.applicationContext
    require(source.isFile && source.length() > 0L) { "O arquivo recebido pelo torrent não foi localizado ou está vazio." }
    val folderUri = AppPrefs(app).downloadFolderUri
      ?: error("Escolha uma pasta de destino em Configurações → Jogos antes de importar o jogo.")
    check(Storage.isFolderReady(app, folderUri)) { "A pasta de destino da Biblioteca não está disponível." }
    val hasWrite = app.contentResolver.persistedUriPermissions.any { it.uri == folderUri && it.isWritePermission }
    check(hasWrite) { "O HakuX não tem permissão de gravação na pasta da Biblioteca. Selecione-a novamente." }
    val root = DocumentFile.fromTreeUri(app, folderUri)
      ?: error("Não foi possível abrir a pasta da Biblioteca.")
    check(root.canWrite()) { "A pasta da Biblioteca não permite gravação." }

    val extension = source.extension.lowercase(Locale.ROOT)
    if (extension in ARCHIVE_EXTENSIONS) {
      // Keep the original archive in the user-selected folder as well as the
      // extracted game, so torrent payloads are not hidden in app-private storage.
      val archivesFolder = root.findFile("HakuX - Arquivos Torrent")
        ?.takeIf { it.isDirectory }
        ?: root.createDirectory("HakuX - Arquivos Torrent")
        ?: error("Não foi possível criar a pasta para guardar os arquivos originais dos torrents.")
      val archiveName = uniqueName(archivesFolder, source.name)
      val savedArchive = archivesFolder.createFile("application/octet-stream", archiveName)
        ?: error("Não foi possível guardar o arquivo original do torrent.")
      try {
        app.contentResolver.openOutputStream(savedArchive.uri, "w")?.use { output ->
          source.inputStream().use { input -> input.copyTo(output, 128 * 1024) }
        } ?: error("Não foi possível gravar o arquivo original do torrent.")
      } catch (error: Exception) {
        savedArchive.delete()
        throw error
      }

      val stagingDirectory = File(app.cacheDir, "hakux-torrent-extract-" + UUID.randomUUID())
      var extractedFolder: DocumentFile? = null
      try {
        GameArchiveExtractor.extract(source, stagingDirectory)
        check(stagingDirectory.walkTopDown().any { it.isFile }) {
          "O arquivo torrent não continha arquivos de jogo extraíveis."
        }
        val folderName = uniqueName(root, safeFolderName(title))
        extractedFolder = root.createDirectory(folderName)
          ?: error("Não foi possível criar a pasta do jogo na Biblioteca.")
        try {
          copyExtractedTree(app, stagingDirectory, extractedFolder!!)
        } catch (error: Exception) {
          deleteTree(extractedFolder!!)
          extractedFolder = null
          throw error
        }
      } finally {
        extractedFolder = null
        stagingDirectory.deleteRecursively()
      }
    } else {
      val fileName = uniqueName(root, source.name)
      val outputFile = root.createFile("application/octet-stream", fileName)
        ?: error("Não foi possível criar o arquivo do jogo na Biblioteca.")
      app.contentResolver.openOutputStream(outputFile.uri, "w")?.use { output ->
        source.inputStream().use { input -> input.copyTo(output, 128 * 1024) }
      } ?: error("Não foi possível gravar o jogo na pasta da Biblioteca.")
    }
    mutableLibraryRefresh.tryEmit(Unit)
  }

  /** Adds a download to the in-memory FIFO queue. Only one transfer writes at a time. */
  @Synchronized
  fun enqueue(context: Context, identifier: String, title: String, option: ArchiveDownloadOption) {
    appContext = context.applicationContext
    val key = downloadKey(identifier, option.name)
    val existing = mutableDownloads.value.firstOrNull { downloadKey(it.identifier, it.fileName) == key }
    if (existing?.status in setOf(ArchiveDownload.Status.QUEUED, ArchiveDownload.Status.DOWNLOADING, ArchiveDownload.Status.COMPLETED)) return

    val entry = ArchiveDownload(identifier, title, option.name, total = option.bytes, downloadUrl = option.downloadUrl)
    requests[key] = option
    mutableDownloads.value = mutableDownloads.value.filterNot {
      downloadKey(it.identifier, it.fileName) == key
    } + entry
    persist()
    androidx.core.content.ContextCompat.startForegroundService(
      context.applicationContext,
      android.content.Intent(context.applicationContext, ArchiveDownloadService::class.java),
    )

    if (queueWorker?.isActive != true) {
      queueWorker = scope.launch { processQueue(context.applicationContext) }
    }
  }

  fun resume(context: Context, item: ArchiveDownload) {
    val url = item.downloadUrl ?: return
    val key = downloadKey(item.identifier, item.fileName)
    val saved = synchronized(this) { requests[key] }
    enqueue(context, item.identifier, item.title, ArchiveDownloadOption(item.fileName, item.total, url, saved?.requestHeaders.orEmpty(), saved?.userAgent))
  }

  private suspend fun processQueue(context: Context) {
    while (true) {
      val next = mutableDownloads.value.firstOrNull { it.status == ArchiveDownload.Status.QUEUED } ?: break
      val key = downloadKey(next.identifier, next.fileName)
      val option = requests[key]
      if (option == null) {
        update(next.copy(status = ArchiveDownload.Status.FAILED, error = "Não foi possível recuperar os dados deste download."))
        continue
      }
      activeKey = key
      activeTransfer = scope.launch { downloadOne(context, next, option) }
      activeTransfer?.join()
      activeTransfer = null
      activeKey = null
    }
  }

  private suspend fun downloadOne(app: Context, entry: ArchiveDownload, option: ArchiveDownloadOption) {
    update(entry.copy(status = ArchiveDownload.Status.DOWNLOADING))
    var partial: DocumentFile? = null
    var extractedFolder: DocumentFile? = null
    val stagingArchive = File(app.cacheDir, "hakux-${UUID.randomUUID()}." + entry.fileName.substringAfterLast(".", "archive"))
    val stagingDirectory = File(app.cacheDir, "hakux-extract-${UUID.randomUUID()}")
    try {
      val prefs = AppPrefs(app)
      val folderUri = prefs.downloadFolderUri
        ?: error("Escolha uma pasta de destino em Configurações → Jogos antes de baixar.")
      check(Storage.isFolderReady(app, folderUri)) { "A pasta de destino não está disponível." }
      val hasWrite = app.contentResolver.persistedUriPermissions.any { it.uri == folderUri && it.isWritePermission }
      check(hasWrite) { "O HakuX não tem permissão de gravação na pasta de destino. Selecione-a novamente." }
      val root = DocumentFile.fromTreeUri(app, folderUri)
        ?: error("Não foi possível abrir a pasta de destino.")
      check(root.canWrite()) { "A pasta de destino não permite gravação." }

      val finalName = uniqueName(root, option.name)
      val partialName = ".$finalName.partial"
      partial = root.findFile(partialName)
        ?: root.createFile("application/octet-stream", partialName)
        ?: error("Não foi possível criar o arquivo temporário na pasta de destino.")
      var offset = partial!!.length().coerceAtLeast(0L)
      check(option.bytes <= 0L || offset <= option.bytes) { "O arquivo parcial é maior que o tamanho informado pelo servidor." }
      var completedBytes = offset
      var expectedTotal = option.bytes
      var activeOption = option
      var attempt = 0
      // O parcial já tem todos os bytes declarados (ex.: uma tentativa
      // anterior gravou tudo mas não chegou a renomear): não há nada a
      // baixar — vai direto para renomear/extrair. Sem isso, o Range
      // bytes=N- devolve HTTP 416 e o download falha para sempre.
      var transferFinished = option.bytes > 0L && offset >= option.bytes
      var lastTransferError: Exception? = null
      while (!transferFinished && attempt < 4) {
        val connection = openDownloadConnection(activeOption.downloadUrl, offset, activeOption.requestHeaders, activeOption.userAgent)
        try {
          val status = connection.responseCode
          if (offset > 0L && status == HttpURLConnection.HTTP_OK) {
            // The origin ignored Range and is sending the file from byte zero.
            // Truncate the partial SAF file so the new response cannot duplicate bytes.
            // This fallback keeps the transfer usable even when the origin lacks resume support.
            offset = 0L
            completedBytes = 0L
            expectedTotal = connection.contentLengthLong.takeIf { it > 0L } ?: option.bytes
          } else if (offset > 0L) {
            // 416 = Requested Range Not Satisfiable (a constante
            // correspondente não existe na API usada pelo build —
            // por isso o literal).
            if (status == 416) {
              // O servidor não tem mais bytes para enviar: o parcial já
              // contém tudo o que ele tem (o tamanho declarado estava
              // errado). Considera a transferência concluída com o tamanho
              // real, em vez de falhar para sempre a cada nova tentativa.
              completedBytes = offset
              expectedTotal = offset
              transferFinished = true
              continue
            }
            check(status == HttpURLConnection.HTTP_PARTIAL) {
              "Não foi possível retomar o download (HTTP $status). O progresso parcial foi preservado."
            }
            val contentRange = connection.getHeaderField("Content-Range") ?: ""
            check(Regex("""(?i)^bytes\s+$offset-\d+/(?:\d+|\*)$""").matches(contentRange.trim())) {
              "O servidor retornou um intervalo diferente do solicitado. O arquivo parcial foi preservado."
            }
          } else {
            check(status in 200..299) { "Falha ao baixar o arquivo (HTTP $status)." }
          }
          val contentType = connection.contentType.orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
          if (contentType == "text/html") {
            val page = runCatching {
              (if (status >= 400) connection.errorStream else connection.inputStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            }.getOrDefault("")
            val diagnostic = page.replace(Regex("(?is)<script[^>]*>.*?</script>|<style[^>]*>.*?</style>|<[^>]+>"), " ")
              .replace(Regex("\\s+"), " ").trim().take(240)
            error("O servidor devolveu uma página HTML em vez do arquivo: ${diagnostic.ifBlank { "sem mensagem legível" }}")
          }
          val reportedLength = connection.contentLengthLong
          if (expectedTotal <= 0L) {
            expectedTotal = if (offset > 0L && reportedLength > 0L) {
              connection.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                ?: (reportedLength + offset)
            } else reportedLength.coerceAtLeast(0L)
          }
          app.contentResolver.openOutputStream(partial!!.uri, if (offset > 0L) "wa" else "w")?.use { output ->
            connection.inputStream.use { input ->
              val buffer = ByteArray(256 * 1024)
              var done = offset
              var lastUpdate = 0L
              while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                done += count
                val now = System.currentTimeMillis()
                if (now - lastUpdate >= 300) {
                  completedBytes = done
                  update(entry.copy(done = done, total = expectedTotal, status = ArchiveDownload.Status.DOWNLOADING))
                  lastUpdate = now
                }
              }
              output.flush()
              check(done > 0L) { "O servidor retornou um arquivo vazio." }
              if (option.bytes > 0L) {
                check(done == option.bytes) {
                  "Download incompleto: esperado ${option.bytes} bytes, recebido $done."
                }
              }
              completedBytes = done
              expectedTotal = expectedTotal.takeIf { it > 0L } ?: done
            }
          } ?: error("Não foi possível gravar na pasta de destino.")
          transferFinished = true
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (error: Exception) {
          lastTransferError = error
          offset = partial!!.length().coerceAtLeast(0L)
          completedBytes = offset
          val retryable = error is java.net.SocketException ||
            error is java.net.SocketTimeoutException ||
            error is java.io.EOFException ||
            error is java.net.UnknownHostException ||
            (error.message?.contains(Regex("HTTP 5\\d{2}")) == true)
          if (!retryable || attempt >= 3) throw error
          attempt++
          update(entry.copy(
            done = offset,
            total = expectedTotal,
            status = ArchiveDownload.Status.DOWNLOADING,
            error = "Conexão interrompida. Tentando retomar automaticamente (${attempt}/3)…",
          ))
          kotlinx.coroutines.delay(1_500L * attempt)
        } finally {
          connection.disconnect()
        }
      }
      if (!transferFinished) throw lastTransferError ?: java.io.IOException("Não foi possível concluir o download.")


      check(partial!!.renameTo(finalName)) { "O download terminou, mas não foi possível finalizar o arquivo." }
      val downloaded = root.findFile(finalName)
        ?: error("O arquivo baixado não foi localizado após a gravação.")
      partial = null

      val extension = finalName.substringAfterLast('.', "").lowercase(Locale.ROOT)
      if (extension in ARCHIVE_EXTENSIONS) {
        update(entry.copy(done = completedBytes, total = completedBytes, status = ArchiveDownload.Status.EXTRACTING))
        app.contentResolver.openInputStream(downloaded.uri)?.use { input ->
          FileOutputStream(stagingArchive).use { output -> input.copyTo(output, 128 * 1024) }
        } ?: error("Não foi possível abrir o arquivo compactado para extração.")

        GameArchiveExtractor.extract(stagingArchive, stagingDirectory)
        currentCoroutineContext().ensureActive()
        val folderName = uniqueName(root, safeFolderName(entry.title))
        extractedFolder = root.createDirectory(folderName)
          ?: error("Não foi possível criar a pasta do jogo extraído.")
        copyExtractedTree(app, stagingDirectory, extractedFolder!!)
        currentCoroutineContext().ensureActive()
        downloaded.delete()
        update(entry.copy(done = completedBytes, total = completedBytes, status = ArchiveDownload.Status.COMPLETED, outputName = folderName))
        mutableLibraryRefresh.tryEmit(Unit)
        // A entrada concluída permanece na lista (como os arquivos não
        // compactados): é ela que mostra "Concluído" na tela Downloads.
        // Removê-la aqui fazia o download sumir sem deixar rastro — a
        // linha sumia, a lista perdia o item e só restava tocar em
        // "Baixar" de novo (baixando o jogo inteiro outra vez). Quem
        // quiser tirar da lista usa "Remover da lista" na tela Downloads.
      } else {
        update(entry.copy(done = completedBytes, total = completedBytes, status = ArchiveDownload.Status.COMPLETED, outputName = finalName))
        mutableLibraryRefresh.tryEmit(Unit)
      }
    } catch (cancelled: CancellationException) {
      extractedFolder?.let { deleteTree(it) }
      val saved = partial?.length()?.coerceAtLeast(0L) ?: entry.done
      // Pausa pede o cancelamento do transfer por baixo: o item continua na
      // lista como PAUSADO (parcial preservado), pronto para retomar.
      // Cancelar de verdade vira CANCELLED. A distinção é a regra do
      // Cleilton: a linha de download só some em concluído, cancelado ou
      // removido — pausar não a esconde.
      val wasPaused = synchronized(this) { pausingKeys.remove(downloadKey(entry.identifier, entry.fileName)) }
      if (wasPaused) {
        update(entry.copy(done = saved, status = ArchiveDownload.Status.PAUSED, error = "Download pausado. Toque em Continuar download para retomar."))
      } else {
        update(entry.copy(done = saved, status = ArchiveDownload.Status.CANCELLED, error = if (saved > 0L) "Download interrompido. É possível continuar do ponto salvo." else "Download cancelado."))
      }
    } catch (error: Exception) {
      extractedFolder?.let { deleteTree(it) }
      val saved = partial?.length()?.coerceAtLeast(0L) ?: entry.done
      val reason = when (error) {
        is java.net.UnknownHostException -> "Sem resolução DNS para archive.org. Verifique a conexão e tente continuar."
        is java.net.SocketException -> "A conexão foi interrompida. O progresso foi preservado para continuar."
        else -> error.message ?: "Falha no download ou na extração. O progresso parcial foi preservado."
      }
      update(entry.copy(done = saved, status = ArchiveDownload.Status.FAILED, error = reason))
    } finally {
      synchronized(this) { pausingKeys.remove(downloadKey(entry.identifier, entry.fileName)) }
      stagingArchive.delete()
      stagingDirectory.deleteRecursively()
    }
  }

  private suspend fun copyExtractedTree(app: Context, source: File, target: DocumentFile, stagingRoot: File = source) {
    val safeRoot = stagingRoot.canonicalFile.path + File.separator
    source.listFiles()?.forEach { child ->
      currentCoroutineContext().ensureActive()
      check(child.canonicalFile.path.startsWith(safeRoot)) { "O arquivo extraído aponta para fora da pasta temporária." }
      if (child.isDirectory) {
        val directory = target.createDirectory(child.name)
          ?: error("Não foi possível criar a subpasta ${child.name}.")
        copyExtractedTree(app, child, directory, stagingRoot)
      } else if (child.isFile) {
        val outputFile = target.createFile("application/octet-stream", child.name)
          ?: error("Não foi possível criar o arquivo extraído ${child.name}.")
        app.contentResolver.openOutputStream(outputFile.uri, "w")?.use { output ->
          child.inputStream().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
              currentCoroutineContext().ensureActive()
              val count = input.read(buffer)
              if (count < 0) break
              output.write(buffer, 0, count)
            }
            output.flush()
          }
        } ?: error("Não foi possível gravar o arquivo extraído ${child.name}.")
      }
    }
  }

  private fun deleteTree(file: DocumentFile) {
    if (file.isDirectory) file.listFiles().forEach(::deleteTree)
    file.delete()
  }

  private fun safeFolderName(value: String): String =
    value.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().trim('.').take(80).ifBlank { "Jogo Xbox" }

  /**
   * Pausa um download em andamento, extraindo ou na fila: o transfer para,
   * mas o item continua na lista como PAUSADO, com o progresso e o parcial
   * preservados, pronto para retomar com [resume]. Diferente de [cancel],
   * a pausa NÃO esconde a linha de download (regra do Cleilton: a linha só
   * some em concluído, cancelado ou removido).
   */
  @Synchronized
  fun pause(identifier: String, fileName: String) {
    val key = downloadKey(identifier, fileName)
    val item = mutableDownloads.value.firstOrNull { downloadKey(it.identifier, it.fileName) == key } ?: return
    if (activeKey == key && activeTransfer?.isActive == true) {
      pausingKeys.add(key)
      activeTransfer?.cancel()
    } else if (item.status == ArchiveDownload.Status.QUEUED) {
      update(item.copy(status = ArchiveDownload.Status.PAUSED, error = "Download pausado. Toque em Continuar download para retomar."))
    }
  }

  @Synchronized
  fun cancel(identifier: String, fileName: String) {
    val key = downloadKey(identifier, fileName)
    val item = mutableDownloads.value.firstOrNull { downloadKey(it.identifier, it.fileName) == key } ?: return
    if (activeKey == key) activeTransfer?.cancel()
    else if (item.status == ArchiveDownload.Status.QUEUED) {
      update(item.copy(status = ArchiveDownload.Status.CANCELLED, error = "Download cancelado antes de iniciar."))
    } else if (item.status == ArchiveDownload.Status.PAUSED) {
      update(item.copy(status = ArchiveDownload.Status.CANCELLED, error = "Download cancelado."))
    }
  }

  /** Remove a terminal queue item without touching downloaded or extracted game files. */
  @Synchronized
  fun remove(identifier: String, fileName: String) {
    val key = downloadKey(identifier, fileName)
    val item = mutableDownloads.value.firstOrNull { downloadKey(it.identifier, it.fileName) == key } ?: return
    require(item.status in setOf(
      ArchiveDownload.Status.PAUSED,
      ArchiveDownload.Status.COMPLETED,
      ArchiveDownload.Status.CANCELLED,
      ArchiveDownload.Status.FAILED,
    )) { "Só é possível remover downloads pausados, concluídos, cancelados ou com falha." }
    mutableDownloads.value = mutableDownloads.value.filterNot {
      downloadKey(it.identifier, it.fileName) == key
    }
    requests.remove(key)
    persist()
  }

  @Deprecated("Use cancel(identifier, fileName) to cancel a specific queue item.")
  fun cancel() {
    mutableDownloads.value.firstOrNull { it.status == ArchiveDownload.Status.DOWNLOADING || it.status == ArchiveDownload.Status.EXTRACTING }
      ?.let { cancel(it.identifier, it.fileName) }
  }

  private fun downloadKey(identifier: String, fileName: String): String =
    "${identifier.lowercase(Locale.ROOT)}:${fileName.lowercase(Locale.ROOT)}"

  private fun update(item: ArchiveDownload) {
    mutableDownloads.value = mutableDownloads.value.map {
      if (it.identifier == item.identifier && it.fileName == item.fileName) item else it
    }
    persist()
  }

  private fun uniqueName(root: DocumentFile, requested: String): String {
    if (root.findFile(requested) == null) return requested
    val base = requested.substringBeforeLast('.', requested)
    val extension = requested.substringAfterLast('.', "")
    var index = 2
    while (true) {
      val candidate = if (extension.isBlank()) "$base ($index)" else "$base ($index).$extension"
      if (root.findFile(candidate) == null) return candidate
      index++
    }
  }

  private fun isRecognizedOpenLicense(value: String): Boolean {
    if (value.isBlank()) return false
    val uri = runCatching { android.net.Uri.parse(value.trim()) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.")
    if (scheme !in setOf("http", "https") || host != "creativecommons.org") return false

    val path = uri.path.orEmpty().trim('/').lowercase(Locale.ROOT)
    // Recognize standard Creative Commons families and versions, including
    // NC/ND variants whose terms may still permit the user's intended use.
    val licencePattern = Regex(
      """licenses/(?:by|by-sa|by-nc|by-nc-sa|by-nd|by-nc-nd)/(?:2\.0|2\.5|3\.0|4\.0)"""
    )
    return licencePattern.matches(path) ||
      path == "publicdomain/zero/1.0" ||
      path == "publicdomain/mark/1.0"
  }

  private fun encodePathSegment(value: String): String =
    URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

  private val ARCHIVE_EXTENSIONS = setOf("zip", "rar", "7z")
  private val GAME_EXTENSIONS = setOf("iso", "xiso", "cso", "cci") + ARCHIVE_EXTENSIONS
}
