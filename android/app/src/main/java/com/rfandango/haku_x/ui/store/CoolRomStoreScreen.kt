package com.rfandango.haku_x.ui.store

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.URLUtil
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.rfandango.haku_x.data.AppPrefs
import com.rfandango.haku_x.data.CustomCoverSource
import com.rfandango.haku_x.data.Storage
import com.rfandango.haku_x.data.XboxCoverCache
import com.rfandango.haku_x.data.store.ArchiveXboxDownloads
import com.rfandango.haku_x.data.store.CoolRomFavorites
import com.rfandango.haku_x.data.store.CoolRomFileInfo
import com.rfandango.haku_x.data.store.CoolRomGame
import com.rfandango.haku_x.data.store.CoolRomRepository
import com.rfandango.haku_x.ui.common.HakuXGreen
import java.util.Locale
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

private enum class CoolRomPrepTarget { HAKUX, EXTERNAL }

private data class CoolRomPrepState(
  val game: CoolRomGame,
  val target: CoolRomPrepTarget,
  val secondsLeft: Int,
  val session: Int,
)

// Clica no botão de download gratuito da página do jogo. O botão laranja
// Premium/anúncio ("Download Premium", "Download rápido") não casa com
// nenhum dos textos procurados.
private const val COOLROM_CLICK_JS =
  "(function(){var els=document.querySelectorAll('button,a,input');" +
    "for(var i=0;i<els.length;i++){" +
    "var t=((els[i].innerText||els[i].value||'')+'').toLowerCase();" +
    "if(t.indexOf('download normal')>=0||t.indexOf('regular download')>=0||" +
    "(t.indexOf('download')>=0&&t.indexOf('1 mb/s')>=0))" +
    "{els[i].click();return 'clicked';}}" +
    "return 'notfound';})()"

// O link dlc.coolrom.com só existe no DOM depois da contagem do modal.
private const val COOLROM_POLL_JS =
  "(function(){var a=document.querySelectorAll('a[href]');" +
    "for(var i=0;i<a.length;i++){" +
    "if(a[i].href.indexOf('dlc.coolrom.com')>=0){return a[i].href;}}" +
    "return '';})()"

/** Avalia JavaScript na WebView e devolve o resultado já desembrulhado. */
private suspend fun WebView.evalJs(script: String): String? =
  suspendCancellableCoroutine { continuation ->
    evaluateJavascript(script) { value ->
      if (continuation.isActive) {
        val decoded = runCatching {
          if (value.isNullOrBlank() || value == "null") null
          else org.json.JSONArray("[$value]").optString(0).takeIf { it.isNotBlank() }
        }.getOrNull()
        continuation.resume(decoded)
      }
    }
  }

// Junta os cookies da WebView do link de download e da página do jogo
// (sem duplicar nomes). O HttpURLConnection não compartilha os cookies
// da WebView, e o dlc.coolrom.com rejeita o pedido sem a sessão
// criada durante a espera da contagem (HTTP 403).
private fun mergeCoolRomCookies(vararg rawCookies: String?): String {
  val byName = linkedMapOf<String, String>()
  rawCookies.forEach { raw ->
    raw?.split(';')?.forEach { part ->
      val trimmed = part.trim()
      val name = trimmed.substringBefore('=', "").trim()
      if (name.isNotEmpty() && name !in byName) byName[name] = trimmed
    }
  }
  return byName.values.joinToString("; ")
}

private fun isCoolRomHost(host: String): Boolean {
  val lower = host.lowercase(Locale.ROOT)
  return lower == "coolrom.com" || lower.endsWith(".coolrom.com")
}

/**
 * Nome do arquivo a partir do link tokenizado. O link do CoolROM é
 * dlc.coolrom.com/roms/xbox/<Arquivo>.7z/<token>/... — o nome real está
 * no meio do caminho, não no fim. URLUtil.guessFileName devolve o último
 * segmento (o token, sem extensão) e o enqueueDirect rejeitava o download
 * sem nada aparecer na tela: sem fila, sem linha de progresso, sem
 * notificação. Aqui procuramos o segmento com extensão de jogo; se não
 * houver, usamos o título do jogo com .7z.
 */
private fun coolRomFileName(url: String, suggested: String?, title: String): String {
  val extensions = setOf("7z", "zip", "rar", "iso", "xiso", "cso", "cci")
  fun usable(name: String?): String? {
    val clean = name?.substringAfterLast('/')?.substringBefore('?')?.trim().orEmpty()
    val ext = clean.substringAfterLast('.', "").lowercase(Locale.ROOT)
    return clean.takeIf { it.isNotBlank() && ext in extensions }
  }
  usable(suggested)?.let { return it }
  val segments = runCatching { Uri.parse(url).pathSegments }.getOrDefault(emptyList())
  segments.firstNotNullOfOrNull { usable(Uri.decode(it)) }?.let { return it }
  val base = title.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifBlank { "jogo" }
  return "$base.7z"
}

/**
 * CoolROM · Xbox como catálogo nativo, igual à Loja archive.org: grade de
 * cartões com capa 3D, título, região e botão "↓ Baixar", letras A–Z e
 * busca. A página do site nunca aparece.
 *
 * O CoolROM não tem capa de Xbox, então a arte vem da mesma fonte 3D da
 * Loja e só entram na grade os jogos com capa. O link de download só é
 * liberado depois da contagem de ~18–20 s do modal do site; ao tocar em
 * Baixar, uma WebView invisível abre a página do jogo, clica no download
 * gratuito, espera a contagem (mostrada num diálogo cancelável) e captura
 * o link tokenizado com cookies + User-Agent + Referer da página do jogo,
 * que é o que o servidor exige (sem isso, HTTP 403).
 */
@Composable
internal fun CoolRomStoreScreen(onOpenDownloads: () -> Unit = {}, openFavorites: Boolean = false) {
  val context = LocalContext.current
  val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
  val scope = rememberCoroutineScope()
  val colors = MaterialTheme.colorScheme

  var query by remember { mutableStateOf("") }
  var letter by remember { mutableStateOf("a") }
  var searchTerm by remember { mutableStateOf("") }
  var games by remember { mutableStateOf<List<CoolRomGame>>(emptyList()) }
  var message by remember { mutableStateOf("Carregando catálogo do CoolROM…") }
  var error by remember { mutableStateOf<String?>(null) }
  var loading by remember { mutableStateOf(false) }
  var favorites by remember {
    mutableStateOf(
      context.getSharedPreferences("hakux_store_favorites", android.content.Context.MODE_PRIVATE)
        .getStringSet("ids", emptySet())?.toSet() ?: emptySet()
    )
  }
  // Favoritos: lista própria, independente de letra/busca. Metadados
  // persistidos (CoolRomFavorites) fazem a lista funcionar sem rede;
  // favoritos antigos só com id são resolvidos e gravados na entrada.
  var favoritesOnly by remember { mutableStateOf(openFavorites) }
  var favoriteGames by remember { mutableStateOf<List<CoolRomGame>>(emptyList()) }
  var unresolvedFavoriteIds by remember { mutableStateOf<Set<String>>(emptySet()) }
  var favoritesLoading by remember { mutableStateOf(false) }
  val favoriteResolveAttempted = remember { mutableSetOf<String>() }
  var favoritesJob by remember { mutableStateOf<Job?>(null) }
  var detailsGame by remember { mutableStateOf<CoolRomGame?>(null) }
  var fileInfo by remember { mutableStateOf<CoolRomFileInfo?>(null) }
  var loadJob by remember { mutableStateOf<Job?>(null) }
  // Cache de "tem capa" por id do jogo, para reentrar numa letra ser rápido.
  val coverCache = remember { mutableMapOf<String, Boolean>() }

  // Estado da preparação do download (WebView invisível + contagem).
  var prep by remember { mutableStateOf<CoolRomPrepState?>(null) }
  var prepWebView by remember { mutableStateOf<WebView?>(null) }
  var prepPageReady by remember { mutableStateOf(false) }
  var prepFinished by remember { mutableStateOf(false) }
  var prepJob by remember { mutableStateOf<Job?>(null) }
  var prepSession by remember { mutableStateOf(0) }
  // Destino do download: mesma pasta/pref da Loja archive.org
  // (Configurações → Jogos). Antes de preparar o link, o usuário vê a
  // pasta e pode escolher/trocar — igual à estrutura da outra loja.
  val prefs = remember { AppPrefs(context) }
  var downloadFolder by remember { mutableStateOf(prefs.downloadFolderUri) }
  var pendingGame by remember { mutableStateOf<CoolRomGame?>(null) }
  var folderError by remember { mutableStateOf<String?>(null) }
  // Falha de preparação/enfileiramento em diálogo, não só na linha de
  // status pequena (fácil de não ver — foi o relato do usuário).
  var prepError by remember { mutableStateOf<String?>(null) }
  val notificationPermission = rememberLauncherForActivityResult(
    ActivityResultContracts.RequestPermission(),
  ) { }
  val pickDownloadFolder = rememberLauncherForActivityResult(
    ActivityResultContracts.OpenDocumentTree(),
  ) { uri: Uri? ->
    if (uri != null) {
      Storage.persistPermission(context, uri)
      val folder = DocumentFile.fromTreeUri(context, uri)
      if (Storage.isFolderReady(context, uri) && folder?.canWrite() == true) {
        prefs.downloadFolderUri = uri
        if (uri !in prefs.gamesFolders) prefs.gamesFolders = prefs.gamesFolders + uri
        downloadFolder = uri
        folderError = null
      } else {
        folderError = "Não foi possível acessar essa pasta para leitura e gravação. Escolha outra pasta."
      }
    }
  }

  fun toggleFavorite(game: CoolRomGame) {
    val key = CoolRomFavorites.key(game.id)
    val adding = key !in favorites
    favorites = if (adding) favorites + key else favorites - key
    context.getSharedPreferences("hakux_store_favorites", android.content.Context.MODE_PRIVATE)
      .edit().putStringSet("ids", favorites.toSet()).apply()
    if (adding) {
      // Metadados junto do id: é o que faz o favorito aparecer na lista
      // de Favoritos sem depender da letra/busca nem de rede.
      CoolRomFavorites.saveMetadata(context, game)
      if (favoriteGames.none { it.id == game.id }) {
        favoriteGames = (favoriteGames + game)
          .sortedBy { it.cleanTitle.lowercase(Locale.ROOT) }
      }
      unresolvedFavoriteIds = unresolvedFavoriteIds - game.id
    } else {
      favoriteGames = favoriteGames.filterNot { it.id == game.id }
      unresolvedFavoriteIds = unresolvedFavoriteIds - game.id
      CoolRomFavorites.pruneMetadata(
        context,
        favorites.filter { it.startsWith("coolrom:") }
          .map { it.removePrefix("coolrom:") }.toSet(),
      )
    }
    if (favoritesOnly) {
      message = "Favoritos do CoolROM · ${favoriteGames.size} jogo(s)"
    }
  }

  // Monta a lista de favoritos a partir dos ids gravados. Quem tem
  // metadados entra direto (sem rede); favorito antigo só com id entra
  // como placeholder visível e é resolvido em segundo plano — se a
  // resolução falhar, ele continua na lista, nunca some.
  fun loadFavorites(retryUnresolved: Boolean = false) {
    if (retryUnresolved) favoriteResolveAttempted.clear()
    favoritesJob?.cancel()
    favoritesJob = scope.launch {
      favoritesLoading = true
      error = null
      try {
        val ids = CoolRomFavorites.favoriteIds(context)
        val metadata = CoolRomFavorites.metadata(context)
        fun placeholder(id: String) = CoolRomGame(
          id = id,
          title = "Jogo do CoolROM #$id",
          pageUrl = "https://coolrom.com/roms/xbox/$id/",
          region = null,
        )
        favoriteGames = ids.map { metadata[it] ?: placeholder(it) }
          .sortedBy { it.cleanTitle.lowercase(Locale.ROOT) }
        unresolvedFavoriteIds = ids.filter { it !in metadata }.toSet()
        message = "Favoritos do CoolROM · ${ids.size} jogo(s)" +
          if (unresolvedFavoriteIds.isNotEmpty()) " · identificando favoritos antigos…" else ""
        // Resolve em lote: uma única listagem completa casa todos os
        // ids sem metadados válidos (antigos ou gravados errados pela
        // identificação anterior), em vez de uma requisição por jogo.
        val missing = unresolvedFavoriteIds.filter { it !in favoriteResolveAttempted }
        if (missing.isNotEmpty()) {
          favoriteResolveAttempted += missing
          val resolved = withContext(Dispatchers.IO) {
            runCatching { CoolRomRepository.fetchGamesByIds(missing) }
              .getOrDefault(emptyMap())
          }
          val stillFavorites = resolved.filterValues {
            CoolRomFavorites.key(it.id) in favorites
          }
          stillFavorites.values.forEach { CoolRomFavorites.saveMetadata(context, it) }
          if (stillFavorites.isNotEmpty()) {
            favoriteGames = favoriteGames
              .map { stillFavorites[it.id] ?: it }
              .sortedBy { it.cleanTitle.lowercase(Locale.ROOT) }
            unresolvedFavoriteIds = unresolvedFavoriteIds - stillFavorites.keys
          }
        }
        if (unresolvedFavoriteIds.isNotEmpty()) {
          message = "Favoritos do CoolROM · ${favoriteGames.size} jogo(s) · " +
            "${unresolvedFavoriteIds.size} ainda sem identificação"
        } else {
          message = "Favoritos do CoolROM · ${favoriteGames.size} jogo(s)"
        }
      } finally {
        favoritesLoading = false
      }
    }
  }

  // Só jogos com capa 3D entram na grade. Se nenhum resolver (manifesto de
  // capas indisponível, ex.: offline), mostra todos com aviso no status em
  // vez de uma grade vazia sem explicação — e não grava o "sem capa" no
  // cache, para tentar de novo na próxima entrada.
  fun filterWithCover(fetched: List<CoolRomGame>): Pair<List<CoolRomGame>, Boolean> {
    val results = fetched.map { game ->
      val hasCover = coverCache[game.id]
        ?: (CustomCoverSource.resolveUrl(context, game.cleanTitle) != null)
      game to hasCover
    }
    val withCover = results.filter { it.second }.map { it.first }
    if (withCover.isEmpty() && fetched.isNotEmpty()) return fetched to true
    results.forEach { coverCache[it.first.id] = it.second }
    return withCover to false
  }

  fun loadGames(statusPrefix: String, fetch: () -> List<CoolRomGame>) {
    loadJob?.cancel()
    loadJob = scope.launch {
      loading = true
      error = null
      message = "Carregando $statusPrefix…"
      try {
        val fetched = withContext(Dispatchers.IO) { fetch() }
        // Favorito antigo reencontrado na letra/busca: grava os
        // metadados para ele aparecer na lista de Favoritos.
        val knownMetadata = CoolRomFavorites.metadata(context)
        fetched.filter {
          CoolRomFavorites.key(it.id) in favorites && it.id !in knownMetadata
        }.forEach { CoolRomFavorites.saveMetadata(context, it) }
        val (visible, coversUnavailable) = withContext(Dispatchers.IO) { filterWithCover(fetched) }
        games = visible
        message = when {
          fetched.isEmpty() -> "Nenhum jogo encontrado em $statusPrefix."
          coversUnavailable ->
            "$statusPrefix · ${fetched.size} jogos · capas indisponíveis no momento, mostrando todos"
          else -> "$statusPrefix · ${fetched.size} jogos · ${visible.size} com capa"
        }
      } catch (cancelled: CancellationException) {
        throw cancelled
      } catch (failure: Exception) {
        games = emptyList()
        error = failure.message ?: "Não foi possível carregar o catálogo do CoolROM."
        message = error ?: message
      } finally {
        loading = false
      }
    }
  }

  fun loadLetter(selected: String) {
    favoritesOnly = false
    letter = selected
    searchTerm = ""
    val label = if (selected == "#") "letra #" else "letra ${selected.uppercase(Locale.ROOT)}"
    loadGames(label) { CoolRomRepository.fetchLetter(selected) }
  }

  fun loadSearch(term: String) {
    favoritesOnly = false
    searchTerm = term
    loadGames("busca por \"$term\"") { CoolRomRepository.search(term) }
  }

  LaunchedEffect(Unit) {
    if (openFavorites) loadFavorites() else loadLetter("a")
  }

  LaunchedEffect(detailsGame?.id) {
    fileInfo = null
    val game = detailsGame ?: return@LaunchedEffect
    fileInfo = withContext(Dispatchers.IO) { CoolRomRepository.fetchFileInfo(game.pageUrl) }
  }

  fun cleanupPrep() {
    prepJob?.cancel()
    prepJob = null
    prep = null
    prepPageReady = false
    // A WebView invisível sai da composição junto com o prep e é destruída
    // no DisposableEffect dela.
  }

  fun cancelPrep() {
    if (prep == null) return
    prepFinished = true
    cleanupPrep()
    message = "Preparação do download cancelada."
  }

  fun failPrep(reason: String) {
    if (prepFinished) return
    prepFinished = true
    cleanupPrep()
    message = reason
    prepError = reason
  }

  // Link tokenizado capturado: enfileira no HakuX ou abre por fora,
  // sempre com cookies + User-Agent da WebView e Referer da página do
  // jogo — sem isso o dlc.coolrom.com responde HTTP 403.
  fun finishPrep(url: String, fileName: String, sizeBytes: Long) {
    val current = prep ?: return
    if (prepFinished) return
    prepFinished = true
    val game = current.game
    val view = prepWebView
    val cookie = runCatching {
      mergeCoolRomCookies(
        CookieManager.getInstance().getCookie(url),
        CookieManager.getInstance().getCookie(game.pageUrl),
      )
    }.getOrDefault("")
    val userAgent = view?.settings?.userAgentString
    cleanupPrep()
    when (current.target) {
      CoolRomPrepTarget.HAKUX -> {
        runCatching {
          ArchiveXboxDownloads.enqueueDirect(
            context = context,
            title = game.cleanTitle,
            rawUrl = url,
            suggestedFileName = coolRomFileName(url, fileName, game.cleanTitle),
            totalBytes = sizeBytes.coerceAtLeast(0L),
            requestHeaders = buildMap {
              put("Referer", game.pageUrl)
              if (cookie.isNotBlank()) put("Cookie", cookie)
            },
            userAgent = userAgent,
          )
        }.onSuccess {
          message = "Download adicionado à fila. Acompanhe na tela Downloads."
          Toast.makeText(
            context,
            "Baixando ${game.cleanTitle} — acompanhe o progresso em Downloads.",
            Toast.LENGTH_LONG,
          ).show()
          // Progresso visível de imediato: mesma tela da Loja archive.org,
          // com barra, porcentagem e Pausar/Cancelar. A linha fina e a
          // notificação continuam valendo fora dela.
          onOpenDownloads()
        }.onFailure { failure ->
          val reason = failure.message ?: "Não foi possível iniciar este download no HakuX."
          message = reason
          prepError = reason
        }
      }
      CoolRomPrepTarget.EXTERNAL -> {
        runCatching {
          val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
          context.startActivity(Intent.createChooser(intent, "Abrir download com…"))
          message = "Download aberto por fora. Por fora não há extração automática nem entrada na biblioteca."
        }.onFailure {
          message = "Nenhum aplicativo disponível para abrir este link."
        }
      }
    }
  }

  // Baixar no HakuX passa antes pela confirmação de destino (pasta
  // atual, escolher/trocar), como na Loja archive.org. Sem pasta, o
  // usuário escolhe ali mesmo em vez de o download falhar sem aviso.
  fun requestDownload(game: CoolRomGame) {
    if (prep != null) return
    detailsGame = null
    downloadFolder = prefs.downloadFolderUri
    folderError = null
    pendingGame = game
  }

  fun startPrep(game: CoolRomGame, target: CoolRomPrepTarget) {
    if (prep != null) return
    if (target == CoolRomPrepTarget.HAKUX &&
      Build.VERSION.SDK_INT >= 33 &&
      ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
      PackageManager.PERMISSION_GRANTED
    ) {
      notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    detailsGame = null
    prepFinished = false
    prepPageReady = false
    prepSession += 1
    prep = CoolRomPrepState(game = game, target = target, secondsLeft = 20, session = prepSession)
    prepJob = scope.launch {
      val startedAt = System.currentTimeMillis()
      var clicked = false
      var clickAttempts = 0
      var lastClickAt = 0L
      while (isActive && !prepFinished) {
        val elapsedSeconds = ((System.currentTimeMillis() - startedAt) / 1000).toInt()
        if (elapsedSeconds > 45) {
          failPrep("O CoolROM não liberou o link desta vez. Tente novamente.")
          break
        }
        prep = prep?.copy(secondsLeft = (20 - elapsedSeconds).coerceAtLeast(0))
        val view = prepWebView
        if (view != null && prepPageReady) {
          val href = view.evalJs(COOLROM_POLL_JS)
          if (!href.isNullOrBlank() && href.contains("dlc.coolrom.com")) {
            finishPrep(href, URLUtil.guessFileName(href, null, null), 0L)
            break
          }
          if (!clicked && clickAttempts < 5 &&
            System.currentTimeMillis() - lastClickAt >= 2_000
          ) {
            lastClickAt = System.currentTimeMillis()
            clickAttempts += 1
            if (view.evalJs(COOLROM_CLICK_JS) == "clicked") clicked = true
          }
        }
        delay(1_000)
      }
    }
  }

  val displayedGames = if (favoritesOnly) favoriteGames else games

  Column(
    modifier = Modifier.fillMaxSize(),
    verticalArrangement = Arrangement.spacedBy(9.dp),
  ) {
    OutlinedTextField(
      value = query,
      onValueChange = { query = it },
      modifier = Modifier.fillMaxWidth().height(54.dp),
      singleLine = true,
      shape = RoundedCornerShape(30.dp),
      textStyle = MaterialTheme.typography.bodyMedium,
      label = { Text("⌕  Pesquisar jogos", style = MaterialTheme.typography.labelMedium) },
      placeholder = { Text("Nome do jogo...", style = MaterialTheme.typography.bodySmall) },
      keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
      keyboardActions = KeyboardActions(onSearch = {
        val term = query.trim()
        if (!loading && term.length >= 2) loadSearch(term)
      }),
      trailingIcon = {
        if (query.isNotEmpty()) {
          IconButton(onClick = {
            query = ""
            if (searchTerm.isNotEmpty()) loadLetter(letter)
          }) { Text("✕", color = colors.onSurfaceVariant, style = MaterialTheme.typography.titleMedium) }
        }
      },
    )
    Row(
      modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
      horizontalArrangement = Arrangement.spacedBy(7.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      FilterChip(
        modifier = Modifier.height(38.dp),
        selected = favoritesOnly,
        onClick = {
          if (!favoritesOnly) {
            favoritesOnly = true
            searchTerm = ""
            loadFavorites()
          }
        },
        label = {
          Text(
            "♥  Favoritos" + favorites.count { it.startsWith("coolrom:") }
              .takeIf { it > 0 }?.let { " ($it)" }.orEmpty(),
            style = MaterialTheme.typography.labelSmall,
          )
        },
        colors = FilterChipDefaults.filterChipColors(
          selectedContainerColor = Color(0xFF18321D),
          selectedLabelColor = Color(0xFFFF5252),
          containerColor = colors.surfaceContainerLow,
          labelColor = colors.onSurface,
        ),
        border = FilterChipDefaults.filterChipBorder(
          enabled = true,
          selected = favoritesOnly,
          borderColor = colors.outlineVariant,
          selectedBorderColor = HakuXGreen,
        ),
      )
      val letters = listOf("#") + ('A'..'Z').map { it.toString() }
      letters.forEach { label ->
        val value = if (label == "#") "#" else label.lowercase(Locale.ROOT)
        val selected = !favoritesOnly && searchTerm.isEmpty() && letter == value
        FilterChip(
          modifier = Modifier.height(38.dp),
          selected = selected,
          onClick = { if (!loading || favoritesOnly) loadLetter(value) },
          label = { Text(label, style = MaterialTheme.typography.labelSmall) },
          colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = HakuXGreen,
            selectedLabelColor = Color(0xFF061006),
            containerColor = colors.surfaceContainerLow,
            labelColor = colors.onSurface,
          ),
          border = FilterChipDefaults.filterChipBorder(
            enabled = true,
            selected = selected,
            borderColor = colors.outlineVariant,
            selectedBorderColor = HakuXGreen,
          ),
        )
      }
    }
    Text(
      message,
      color = colors.onSurfaceVariant,
      style = MaterialTheme.typography.labelSmall,
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
      modifier = Modifier.fillMaxWidth(),
    )
    if ((loading || favoritesLoading) && displayedGames.isEmpty() && !favoritesOnly) {
      Column(
        modifier = Modifier.fillMaxWidth().weight(1f),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
      ) {
        CircularProgressIndicator()
        Text("Buscando jogos do Xbox Clássico…", modifier = Modifier.padding(top = 12.dp))
      }
    } else if (error != null && displayedGames.isEmpty() && !favoritesOnly) {
      Column(
        modifier = Modifier.fillMaxWidth().weight(1f),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
      ) {
        Text(
          error ?: "Não foi possível carregar o catálogo do CoolROM.",
          color = colors.onSurfaceVariant,
          modifier = Modifier.padding(horizontal = 18.dp),
        )
        Button(
          onClick = { if (searchTerm.isNotEmpty()) loadSearch(searchTerm) else loadLetter(letter) },
          modifier = Modifier.padding(top = 12.dp),
          shape = RoundedCornerShape(20.dp),
          colors = ButtonDefaults.buttonColors(containerColor = HakuXGreen, contentColor = Color.White),
        ) { Text("Tentar novamente") }
      }
    } else {
      LazyVerticalGrid(
        columns = GridCells.Fixed(if (landscape) 5 else 3),
        modifier = Modifier.fillMaxWidth().weight(1f),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(bottom = 14.dp),
      ) {
        items(displayedGames, key = { it.id }) { game ->
          Card(
            modifier = Modifier.fillMaxWidth().clickable { detailsGame = game },
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
            border = BorderStroke(1.dp, colors.outlineVariant),
          ) {
            Column {
              Box(modifier = Modifier.fillMaxWidth()) {
                CoolRomGameCover(
                  title = game.cleanTitle,
                  modifier = Modifier.fillMaxWidth().aspectRatio(3f / 4f),
                )
                // Selo de favorito flutuante no canto da capa. O clique é
                // consumido aqui e não abre a ficha do jogo.
                val isFavorite = "coolrom:${game.id}" in favorites
                Box(
                  modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .size(34.dp)
                    .shadow(
                      elevation = if (isFavorite) 8.dp else 2.dp,
                      shape = CircleShape,
                      ambientColor = if (isFavorite) HakuXGreen else Color.Black,
                      spotColor = if (isFavorite) HakuXGreen else Color.Black,
                    )
                    .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                    .border(
                      BorderStroke(1.dp, if (isFavorite) HakuXGreen else Color.White.copy(alpha = 0.35f)),
                      CircleShape,
                    )
                    .clickable { toggleFavorite(game) },
                  contentAlignment = Alignment.Center,
                ) {
                  Icon(
                    imageVector = if (isFavorite) Icons.Filled.Favorite else Icons.Outlined.Favorite,
                    contentDescription = if (isFavorite) "Remover dos favoritos" else "Adicionar aos favoritos",
                    tint = if (isFavorite) HakuXGreen else Color.White.copy(alpha = 0.85f),
                    modifier = Modifier.size(18.dp),
                  )
                }
              }
              Column(
                modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
              ) {
                Text(
                  game.cleanTitle,
                  style = MaterialTheme.typography.titleSmall,
                  color = colors.onSurface,
                  maxLines = 2,
                  minLines = 2,
                  overflow = TextOverflow.Ellipsis,
                )
                Text(
                  if (game.id in unresolvedFavoriteIds) {
                    "Favorito antigo · identificando…"
                  } else {
                    (game.region ?: "Xbox") + " · CoolROM · .7z"
                  },
                  style = MaterialTheme.typography.labelMedium,
                  color = colors.onSurfaceVariant,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                )
                Button(
                  modifier = Modifier.fillMaxWidth().height(36.dp)
                    .shadow(
                      elevation = 6.dp,
                      shape = RoundedCornerShape(20.dp),
                      ambientColor = HakuXGreen,
                      spotColor = HakuXGreen,
                    ),
                  shape = RoundedCornerShape(20.dp),
                  colors = ButtonDefaults.buttonColors(containerColor = HakuXGreen, contentColor = Color.White),
                  contentPadding = PaddingValues(horizontal = 3.dp),
                  enabled = prep == null,
                  onClick = { requestDownload(game) },
                ) {
                  Text(
                    if (prep?.game?.id == game.id) "Preparando…" else "↓  Baixar",
                    style = MaterialTheme.typography.labelMedium,
                  )
                }
              }
            }
          }
        }
        if (displayedGames.isEmpty() && !loading && !favoritesLoading) {
          item {
            Text(
              if (favoritesOnly) {
                "Você ainda não tem favoritos do CoolROM. Toque no coração de um jogo para ele aparecer aqui."
              } else {
                "Nenhum jogo com capa encontrado aqui."
              },
              modifier = Modifier.padding(18.dp),
              color = colors.onSurfaceVariant,
            )
          }
        }
        if (favoritesOnly && unresolvedFavoriteIds.isNotEmpty() && !favoritesLoading) {
          item {
            TextButton(onClick = { loadFavorites(retryUnresolved = true) }) {
              Text("Tentar identificar novamente", color = HakuXGreen)
            }
          }
        }
      }
    }
    if ((loading || favoritesLoading) && displayedGames.isNotEmpty()) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
  }

  pendingGame?.let { game ->
    AlertDialog(
      onDismissRequest = { pendingGame = null },
      title = { Text("Baixar · ${game.cleanTitle}") },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(
            "Pasta de destino: " + (downloadFolder?.let { Storage.folderPlace(context, it) }
              ?: "nenhuma pasta selecionada"),
            style = MaterialTheme.typography.bodyMedium,
          )
          Text(
            if (downloadFolder == null) {
              "Escolha a pasta onde o jogo será baixado e extraído para poder baixar."
            } else {
              "O .7z é baixado e extraído automaticamente nessa pasta, a mesma da Loja archive.org " +
                "(Configurações → Jogos). Ao confirmar, a tela Downloads abre com o progresso."
            },
            style = MaterialTheme.typography.bodySmall,
          )
          folderError?.let {
            Text(it, color = colors.error, style = MaterialTheme.typography.bodySmall)
          }
          OutlinedButton(
            onClick = { pickDownloadFolder.launch(downloadFolder) },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, HakuXGreen),
          ) {
            Text(
              if (downloadFolder == null) "Escolher pasta de destino" else "Trocar pasta de destino",
              color = Color.White,
            )
          }
        }
      },
      confirmButton = {
        TextButton(
          enabled = downloadFolder != null,
          onClick = {
            pendingGame = null
            startPrep(game, CoolRomPrepTarget.HAKUX)
          },
        ) { Text("Baixar agora", color = HakuXGreen) }
      },
      dismissButton = {
        TextButton(onClick = { pendingGame = null }) { Text("Cancelar") }
      },
    )
  }

  prepError?.let { reason ->
    AlertDialog(
      onDismissRequest = { prepError = null },
      title = { Text("Download não iniciado") },
      text = { Text(reason, style = MaterialTheme.typography.bodyMedium) },
      confirmButton = {
        TextButton(onClick = { prepError = null }) { Text("Entendi", color = HakuXGreen) }
      },
    )
  }

  detailsGame?.let { game ->
    AlertDialog(
      onDismissRequest = { detailsGame = null },
      title = { Text(game.cleanTitle) },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(
            (game.region?.let { "Região: $it · " } ?: "") +
              (fileInfo?.let { info ->
                info.fileName + (info.sizeLabel?.let { " · $it" } ?: "")
              } ?: "Arquivo .7z do CoolROM"),
            style = MaterialTheme.typography.bodyMedium,
          )
          Text(
            "O CoolROM libera o link após uma contagem de cerca de 20 segundos. " +
              "Baixando no HakuX, o .7z é extraído automaticamente para a pasta de jogos.",
            style = MaterialTheme.typography.bodySmall,
          )
          OutlinedButton(
            onClick = { startPrep(game, CoolRomPrepTarget.EXTERNAL) },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, HakuXGreen),
          ) { Text("Abrir no 1DM / navegador", color = Color.White) }
          Text(
            "Por fora não há extração automática nem entrada na biblioteca.",
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
          )
        }
      },
      confirmButton = {
        TextButton(onClick = { requestDownload(game) }) {
          Text("Baixar no HakuX", color = HakuXGreen)
        }
      },
      dismissButton = {
        TextButton(onClick = { detailsGame = null }) { Text("Cancelar") }
      },
    )
  }

  // WebView invisível da preparação: abre a página do jogo sem mostrar o
  // site, clica no download gratuito e espera o link aparecer no DOM.
  // Links externos (anúncios) são bloqueados, nunca abertos por fora.
  prep?.let { current ->
    key(current.session) {
      Box(modifier = Modifier.size(1.dp)) {
        AndroidView(
          modifier = Modifier.size(1.dp),
          factory = { ctx ->
            WebView(ctx).apply {
              settings.javaScriptEnabled = true
              settings.domStorageEnabled = true
              settings.loadsImagesAutomatically = false
              settings.allowFileAccess = false
              settings.allowContentAccess = false
              settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
              webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                  view: WebView,
                  request: WebResourceRequest,
                ): Boolean {
                  val host = request.url.host?.lowercase(Locale.ROOT).orEmpty()
                  return !isCoolRomHost(host)
                }

                override fun onPageFinished(view: WebView, url: String?) {
                  if (url != null && url.contains("/roms/xbox/${current.game.id}/")) {
                    prepPageReady = true
                  }
                }
              }
              setDownloadListener(
                DownloadListener { url, _, contentDisposition, mimeType, contentLength ->
                  if (url.contains("dlc.coolrom.com")) {
                    finishPrep(
                      url,
                      URLUtil.guessFileName(url, contentDisposition, mimeType),
                      contentLength,
                    )
                  }
                }
              )
              loadUrl(current.game.pageUrl)
              prepWebView = this
            }
          },
          update = { prepWebView = it },
        )
      }
      DisposableEffect(current.session) {
        onDispose {
          prepWebView?.stopLoading()
          prepWebView?.destroy()
          prepWebView = null
        }
      }
    }

    AlertDialog(
      onDismissRequest = { },
      properties = DialogProperties(
        dismissOnBackPress = false,
        dismissOnClickOutside = false,
      ),
      title = { Text("Preparando download") },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text(current.game.cleanTitle, style = MaterialTheme.typography.bodyMedium)
          Text(
            if (current.secondsLeft > 0) {
              "Aguardando o CoolROM liberar o link… ${current.secondsLeft} s"
            } else {
              "Quase lá… liberando o link do CoolROM."
            },
            style = MaterialTheme.typography.bodySmall,
          )
          LinearProgressIndicator(
            progress = { ((20 - current.secondsLeft).toFloat() / 20f).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth(),
          )
          Text(
            "Não feche esta tela. Quando o link liberar, o download entra na fila automaticamente.",
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
          )
        }
      },
      confirmButton = {
        TextButton(onClick = { cancelPrep() }) { Text("Cancelar") }
      },
    )
  }
}

/** Mesma capa 3D em cache usada pela grade da Loja archive.org. */
@Composable
private fun CoolRomGameCover(title: String, modifier: Modifier = Modifier) {
  val context = LocalContext.current
  var cover by remember(title) { mutableStateOf<Bitmap?>(null) }
  LaunchedEffect(title) {
    cover = withContext(Dispatchers.IO) { XboxCoverCache.load(context, 0L, title) }
  }
  AsyncImage(
    model = cover,
    contentDescription = "Capa de $title",
    modifier = modifier,
    contentScale = ContentScale.Fit,
  )
}
