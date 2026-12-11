package com.rfandango.haku_x.ui.store
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.content.res.Configuration
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.DownloadListener
import androidx.compose.ui.viewinterop.AndroidView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.clickable
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.foundation.border
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.material3.CardDefaults
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import android.graphics.Bitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.rfandango.haku_x.data.CustomCoverSource
import com.rfandango.haku_x.data.XboxCoverCache
import com.rfandango.haku_x.ui.common.HakuXGreen
import com.rfandango.haku_x.ui.common.XboxSphere
import com.rfandango.haku_x.data.store.ArchiveDownload
import com.rfandango.haku_x.data.store.ArchiveDownloadOption
import com.rfandango.haku_x.data.store.ArchiveXboxDownloads
import com.rfandango.haku_x.data.store.ArchiveXboxItem
import com.rfandango.haku_x.data.store.InternetArchiveXboxRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Xbox Classic online library. The catalog loads automatically and is paginated. */
@Composable
fun StoreScreen(onOpenDownloads: () -> Unit = {}) {
  val context = LocalContext.current
  val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
  val scope = rememberCoroutineScope()
  var query by remember { mutableStateOf("") }
  var selectedStoreTab by remember { mutableStateOf("catalog") }
  // Ponte para os favoritos do CoolROM: o filtro Favoritos daqui só
  // lista jogos do catálogo archive.org; os do CoolROM (chaves
  // "coolrom:<id>") aparecem na aba CoolROM, no chip Favoritos dela.
  var coolRomOpenFavorites by remember { mutableStateOf(false) }
  var customUrl by remember { mutableStateOf("") }
  var activeCustomUrl by remember { mutableStateOf("") }
  var customPageError by remember { mutableStateOf<String?>(null) }
  var results by remember { mutableStateOf<List<ArchiveXboxItem>>(emptyList()) }
  var message by remember { mutableStateOf("Carregando biblioteca online do Xbox Clássico…") }
  var loading by remember { mutableStateOf(false) }
  var checkingId by remember { mutableStateOf<String?>(null) }
  var currentPage by remember { mutableStateOf(0) }
  var hasMore by remember { mutableStateOf(true) }
  var loadedQuery by remember { mutableStateOf("") }
  var selectedGenre by remember { mutableStateOf("Todos") }
  var favoritesOnly by remember { mutableStateOf(false) }
  var alphabetical by remember { mutableStateOf(false) }
  var favorites by remember { mutableStateOf(context.getSharedPreferences("hakux_store_favorites", android.content.Context.MODE_PRIVATE).getStringSet("ids", emptySet())?.toSet() ?: emptySet()) }
  var selectedGame by remember { mutableStateOf<ArchiveXboxItem?>(null) }
  var detailsGame by remember { mutableStateOf<ArchiveXboxItem?>(null) }
  var options by remember { mutableStateOf<List<ArchiveDownloadOption>>(emptyList()) }
  var selectedOption by remember { mutableStateOf<ArchiveDownloadOption?>(null) }
  val gridState = rememberLazyGridState()
  // The redesign's shared look: the theme's near-black surfaces and green.
  val colors = MaterialTheme.colorScheme

  fun toggleFavorite(id: String) {
    favorites = if (id in favorites) favorites - id else favorites + id
    context.getSharedPreferences("hakux_store_favorites", android.content.Context.MODE_PRIVATE).edit().putStringSet("ids", favorites.toSet()).apply()
  }

  fun loadCatalog(reset: Boolean, term: String) {
    if (loading) return
    scope.launch {
      loading = true
      message = if (reset) "Carregando catálogo do Xbox Clássico…" else "Carregando mais jogos…"
      try {
        if (reset) gridState.scrollToItem(0)
        val nextPage = if (reset) 1 else currentPage + 1
        val page = withContext(Dispatchers.IO) {
          InternetArchiveXboxRepository.searchPage(term, page = nextPage, rows = 100)
        }
        val merged = if (reset) {
          page.items
        } else {
          (results + page.items).distinctBy { game ->
            game.archiveFileName?.let { "${game.identifier}:$it" } ?: "${game.identifier}:${game.title.lowercase(java.util.Locale.ROOT)}"
          }
        }
        results = merged
        currentPage = page.page
        hasMore = page.hasMore && page.items.isNotEmpty()
        loadedQuery = term
        message = "${page.total} registros encontrados · ${merged.size} carregados"
      } catch (error: Exception) {
        message = error.message ?: "Não foi possível carregar a biblioteca online."
        if (reset) {
          results = emptyList()
          currentPage = 0
          hasMore = false
        }
      } finally {
        loading = false
      }
    }
  }
  val genres = listOf("Todos", "FPS", "Luta", "Corrida", "Ação", "Esportes", "RPG", "Plataforma", "Outros")
  val visibleGames = remember(results, selectedGenre, favoritesOnly, favorites, alphabetical) {
    val filtered = results.filter { game ->
      val favoriteKey = game.archiveFileName?.let { "${game.identifier}:$it" } ?: game.identifier
      (selectedGenre == "Todos" || game.genre == selectedGenre) && (!favoritesOnly || favoriteKey in favorites)
    }
    if (alphabetical) filtered.sortedBy { it.title.lowercase(java.util.Locale.ROOT) } else filtered
  }
  LaunchedEffect(Unit) { loadCatalog(reset = true, term = "") }
  // Favoritos podem mudar na aba CoolROM; relê ao voltar ao catálogo.
  LaunchedEffect(selectedStoreTab) {
    if (selectedStoreTab == "catalog") {
      favorites = context.getSharedPreferences("hakux_store_favorites", android.content.Context.MODE_PRIVATE)
        .getStringSet("ids", emptySet())?.toSet() ?: emptySet()
    }
  }
  LaunchedEffect(gridState, visibleGames.size, hasMore, loading, loadedQuery, query) {
    androidx.compose.runtime.snapshotFlow { gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
      .collect { lastVisible ->
        if (!loading && hasMore && loadedQuery == query.trim() && lastVisible >= visibleGames.size - 8 && visibleGames.isNotEmpty()) {
          loadCatalog(reset = false, term = loadedQuery)
        }
      }
  }

  if (detailsGame == null) {
  Column(
    modifier = Modifier.fillMaxSize()
      .background(Brush.verticalGradient(listOf(Color(0xFF0A140D), Color(0xFF050806), Color(0xFF050806))))
      .padding(horizontal = 12.dp, vertical = 8.dp),
    verticalArrangement = Arrangement.spacedBy(9.dp),
  ) {
    if (selectedStoreTab == "catalog") {
      Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        // The same glowing green X sphere as the home header.
        XboxSphere(size = 40.dp)
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(0.dp)) {
          Text("Loja", style = MaterialTheme.typography.titleLarge, color = Color.White, maxLines = 1, softWrap = false)
          Text("Xbox Clássico · ${results.size} jogos carregados", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, maxLines = 1, softWrap = false)
        }
      }
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        androidx.compose.material3.OutlinedButton(
          onClick = { selectedStoreTab = "minerva" },
          modifier = Modifier.weight(1f).height(40.dp),
          shape = RoundedCornerShape(20.dp),
          border = BorderStroke(1.dp, HakuXGreen),
          contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp),
        ) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("M", color = HakuXGreen, style = MaterialTheme.typography.titleMedium)
            Text("MiNERVA", color = Color.White, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
          }
        }
        androidx.compose.material3.OutlinedButton(
          onClick = { selectedStoreTab = "torrents" },
          modifier = Modifier.weight(1f).height(40.dp),
          shape = RoundedCornerShape(20.dp),
          border = BorderStroke(1.dp, HakuXGreen),
          contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp),
        ) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("⇩", color = HakuXGreen, style = MaterialTheme.typography.titleMedium)
            Text("Torrents P2P", color = Color.White, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
          }
        }
        androidx.compose.material3.OutlinedButton(
          onClick = { coolRomOpenFavorites = false; selectedStoreTab = "coolrom" },
          modifier = Modifier.weight(1f).height(40.dp),
          shape = RoundedCornerShape(20.dp),
          border = BorderStroke(1.dp, HakuXGreen),
          contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp),
        ) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("C", color = HakuXGreen, style = MaterialTheme.typography.titleMedium)
            Text("CoolROM", color = Color.White, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
          }
        }
        androidx.compose.material3.OutlinedButton(
          onClick = { selectedStoreTab = "link" },
          modifier = Modifier.weight(1.15f).height(40.dp),
          shape = RoundedCornerShape(20.dp),
          border = BorderStroke(1.dp, HakuXGreen),
          contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 4.dp),
        ) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("↗", color = HakuXGreen, style = MaterialTheme.typography.titleMedium)
            Text("Importar link", color = Color.White, style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
          }
        }
      }
      OutlinedTextField(
        value = query, onValueChange = { query = it },
        modifier = Modifier.fillMaxWidth().height(54.dp),
        singleLine = true, shape = RoundedCornerShape(30.dp),
        textStyle = MaterialTheme.typography.bodyMedium,
        label = { Text("⌕  Pesquisar jogos", style = MaterialTheme.typography.labelMedium) },
        placeholder = { Text("Nome do jogo...", style = MaterialTheme.typography.bodySmall) },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = {
          if (!loading && (query.isBlank() || query.trim().length >= 2)) loadCatalog(reset = true, term = query.trim())
        }),
        trailingIcon = {
          if (query.isNotEmpty()) {
            IconButton(onClick = {
              query = ""
              if (loadedQuery.isNotEmpty()) loadCatalog(reset = true, term = "")
            }) { Text("✕", color = colors.onSurfaceVariant, style = MaterialTheme.typography.titleMedium) }
          }
        },
      )
      val hasActiveFilter = selectedGenre != "Todos" || favoritesOnly || alphabetical || query.isNotBlank() || loadedQuery.isNotEmpty()
      Row(modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
        genres.forEach { genre ->
          val glyph = when (genre) { "Todos" -> "▦"; "FPS" -> "🎮"; "Luta" -> "★"; "Corrida" -> "🚘"; "Ação" -> "♟"; "Esportes" -> "⚽"; "RPG" -> "⚔"; "Plataforma" -> "◈"; else -> "•" }
          FilterChip(
            modifier = Modifier.height(38.dp), selected = selectedGenre == genre,
            onClick = { selectedGenre = genre },
            label = { Text("$glyph  $genre", style = MaterialTheme.typography.labelSmall) },
            colors = androidx.compose.material3.FilterChipDefaults.filterChipColors(
              selectedContainerColor = HakuXGreen, selectedLabelColor = Color(0xFF061006),
              containerColor = colors.surfaceContainerLow, labelColor = colors.onSurface,
            ),
            border = FilterChipDefaults.filterChipBorder(enabled = true, selected = selectedGenre == genre, borderColor = colors.outlineVariant, selectedBorderColor = HakuXGreen),
          )
        }
        FilterChip(
          modifier = Modifier.height(38.dp), selected = favoritesOnly,
          onClick = { favoritesOnly = !favoritesOnly },
          label = { Text("♥  Favoritos", style = MaterialTheme.typography.labelSmall) },
          colors = androidx.compose.material3.FilterChipDefaults.filterChipColors(selectedContainerColor = Color(0xFF18321D), selectedLabelColor = Color(0xFFFF5252), containerColor = colors.surfaceContainerLow, labelColor = colors.onSurface),
          border = FilterChipDefaults.filterChipBorder(enabled = true, selected = favoritesOnly, borderColor = colors.outlineVariant, selectedBorderColor = HakuXGreen),
        )
        FilterChip(
          modifier = Modifier.height(38.dp), selected = alphabetical,
          onClick = { alphabetical = !alphabetical },
          label = { Text("☷  ${if (alphabetical) "A–Z" else "Ordem"}", style = MaterialTheme.typography.labelSmall) },
          colors = androidx.compose.material3.FilterChipDefaults.filterChipColors(
            selectedContainerColor = HakuXGreen, selectedLabelColor = Color(0xFF061006),
            containerColor = colors.surfaceContainerLow, labelColor = colors.onSurface,
          ),
          border = FilterChipDefaults.filterChipBorder(enabled = true, selected = alphabetical, borderColor = colors.outlineVariant, selectedBorderColor = HakuXGreen),
        )
        if (hasActiveFilter) {
          FilterChip(
            modifier = Modifier.height(38.dp), selected = false,
            onClick = { selectedGenre = "Todos"; favoritesOnly = false; alphabetical = false; query = ""; if (loadedQuery.isNotEmpty()) loadCatalog(true, "") },
            label = { Text("✕  Limpar", style = MaterialTheme.typography.labelSmall) },
            colors = androidx.compose.material3.FilterChipDefaults.filterChipColors(containerColor = colors.surfaceContainerLow, labelColor = HakuXGreen),
            border = FilterChipDefaults.filterChipBorder(enabled = true, selected = false, borderColor = colors.outlineVariant, selectedBorderColor = colors.outlineVariant),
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
    val coolRomFavoriteCount = favorites.count { it.startsWith("coolrom:") }
    if (favoritesOnly && coolRomFavoriteCount > 0) {
      TextButton(
        onClick = { coolRomOpenFavorites = true; selectedStoreTab = "coolrom" },
        modifier = Modifier.fillMaxWidth(),
      ) {
        Text(
          "♥  $coolRomFavoriteCount favorito(s) do CoolROM — ver na aba CoolROM",
          color = HakuXGreen,
          style = MaterialTheme.typography.labelMedium,
        )
      }
    }
    if (loading && results.isEmpty()) {
      Column(modifier = Modifier.fillMaxWidth().weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        CircularProgressIndicator()
        Text("Buscando jogos do Xbox Clássico…", modifier = Modifier.padding(top = 12.dp))
      }
    } else {
      LazyVerticalGrid(state = gridState, columns = GridCells.Fixed(if (landscape) 5 else 3), modifier = Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 14.dp)) {
        items(visibleGames, key = { game -> game.archiveFileName?.let { "${game.identifier}:$it" } ?: "${game.identifier}:${game.title}" }) { game ->
          Card(
            modifier = Modifier.fillMaxWidth().clickable { detailsGame = game },
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerLow),
            border = BorderStroke(1.dp, colors.outlineVariant),
          ) {
            Column {
              Box(modifier = Modifier.fillMaxWidth()) {
                ArchiveGameCover(game = game, onClick = { detailsGame = game }, modifier = Modifier.fillMaxWidth().aspectRatio(3f / 4f))
                // Selo de favorito flutuante no canto da capa. O clique é consumido aqui e não abre a ficha do jogo.
                val favoriteKey = game.archiveFileName?.let { "${game.identifier}:$it" } ?: game.identifier
                val isFavorite = favoriteKey in favorites
                Box(
                  modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .size(34.dp)
                    .shadow(elevation = if (isFavorite) 8.dp else 2.dp, shape = CircleShape, ambientColor = if (isFavorite) HakuXGreen else Color.Black, spotColor = if (isFavorite) HakuXGreen else Color.Black)
                    .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                    .border(BorderStroke(1.dp, if (isFavorite) HakuXGreen else Color.White.copy(alpha = 0.35f)), CircleShape)
                    .clickable { toggleFavorite(favoriteKey) },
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
              Column(modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(game.title, style = MaterialTheme.typography.titleSmall, color = colors.onSurface, maxLines = 2, minLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                  game.genre + (game.year?.let { " · $it" } ?: "") + (if (game.region != "Região não identificada") " · ${game.region}" else ""),
                  style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Button(
                  modifier = Modifier.fillMaxWidth().height(36.dp)
                    .shadow(elevation = 6.dp, shape = RoundedCornerShape(20.dp), ambientColor = HakuXGreen, spotColor = HakuXGreen),
                    shape = RoundedCornerShape(20.dp),
                    colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = HakuXGreen, contentColor = Color.White),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 3.dp),
                    enabled = checkingId == null && !loading,
                    onClick = {
                      scope.launch {
                        checkingId = game.identifier
                        try {
                          val available = withContext(Dispatchers.IO) { ArchiveXboxDownloads.options(game.identifier, game.archiveFileName) }
                          if (available.isEmpty()) message = "Nenhum arquivo de jogo com licença aberta reconhecida foi encontrado para ${game.title}."
                          else { selectedGame = game; options = available; selectedOption = available.first() }
                        } catch (error: Exception) {
                          message = error.message ?: "Não foi possível verificar os arquivos deste item."
                        } finally { checkingId = null }
                      }
                    },
                ) { Text(if (checkingId == game.identifier) "Verificando…" else "↓  Baixar", style = MaterialTheme.typography.labelMedium) }
              }
            }
          }
        }
        if (visibleGames.isEmpty() && !loading) {
          item { Text(if (favoritesOnly) "Nenhum favorito do catálogo archive.org carregado aqui. Favoritos do CoolROM ficam no chip ♥ Favoritos da aba CoolROM." else "Nenhum jogo encontrado nesta categoria.", modifier = Modifier.padding(18.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        if (hasMore) {
          item {
            TextButton(
              modifier = Modifier.fillMaxWidth(),
              enabled = !loading,
              onClick = { loadCatalog(reset = false, term = loadedQuery) },
            ) {
              Text(if (loading) "Carregando…" else "Carregar mais jogos")
            }
          }
        }
      }
    }
    if (loading && results.isNotEmpty()) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    } else if (selectedStoreTab == "minerva") {
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("MiNERVA Archive · Xbox", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, color = Color.White)
        TextButton(onClick = { selectedStoreTab = "catalog" }) { Text("Voltar", color = HakuXGreen) }
      }
      MinervaArchiveStoreScreen(onOpenDownloads = { selectedStoreTab = "torrents" })
    } else if (selectedStoreTab == "coolrom") {
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
          Text("CoolROM · Xbox", style = MaterialTheme.typography.titleLarge, color = Color.White)
          Text("Catálogo CoolROM · jogos com capa", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
        TextButton(onClick = { selectedStoreTab = "catalog" }) { Text("Voltar", color = HakuXGreen) }
      }
      CoolRomStoreScreen(onOpenDownloads = onOpenDownloads, openFavorites = coolRomOpenFavorites)
    } else if (selectedStoreTab == "torrents") {
      TorrentDownloadsScreen(onBack = { selectedStoreTab = "catalog" })
    } else {
      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Importar por link", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, color = Color.White)
        TextButton(onClick = { selectedStoreTab = "catalog" }) { Text("Voltar ao catálogo", color = HakuXGreen) }
      }
      CustomLinkBrowser(
        url = customUrl,
        onUrlChange = { customUrl = it },
        activeUrl = activeCustomUrl,
        onLoad = { raw ->
          val candidate = raw.trim().let { if (it.startsWith("http://", true) || it.startsWith("https://", true)) it else "https://$it" }
          val parsed = runCatching { Uri.parse(candidate) }.getOrNull()
          if (parsed != null && parsed.scheme in listOf("http", "https") && !parsed.host.isNullOrBlank()) {
            activeCustomUrl = candidate
            customUrl = candidate
            customPageError = null
          } else customPageError = "Informe um endereço HTTP ou HTTPS válido."
        },
        error = customPageError,
        onDownload = { downloadUrl, fileName, mimeType, contentLength ->
          runCatching {
            ArchiveXboxDownloads.enqueueDirect(
              context = context,
              title = fileName?.substringBeforeLast('.')?.ifBlank { "Download da web" } ?: "Download da web",
              rawUrl = downloadUrl,
              suggestedFileName = fileName,
              totalBytes = contentLength,
            )
          }.onSuccess {
            customPageError = "Download adicionado à fila do HakuX. Acompanhe na tela Downloads."
          }.onFailure { failure ->
            customPageError = failure.message ?: "Não foi possível iniciar este download."
          }
        },
      )
    }
  }

  } else {
    detailsGame?.let { game -> ArchiveGameDetailsScreen(game = game, onBack = { detailsGame = null }) }
  }

  selectedGame?.let { game ->
    AlertDialog(
      onDismissRequest = { selectedGame = null; options = emptyList(); selectedOption = null },
      title = { Text("Download · ${game.title}") },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Text("Escolha um arquivo disponível com licença aberta reconhecida:")
          options.forEach { option ->
            Row(verticalAlignment = Alignment.CenterVertically) {
              RadioButton(selected = selectedOption == option, onClick = { selectedOption = option })
              Column {
                Text(option.name, style = MaterialTheme.typography.bodyMedium)
                Text(formatBytes(option.bytes), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
              }
            }
          }
          Text("ZIP, RAR e 7z são extraídos automaticamente para a pasta de destino (Configurações → Jogos).", style = MaterialTheme.typography.bodySmall)
        }
      },
      confirmButton = {
        TextButton(enabled = selectedOption != null, onClick = {
          selectedOption?.let { ArchiveXboxDownloads.enqueue(context, game.identifier, game.title, it) }
          message = "Download adicionado à fila. Acompanhe na tela Downloads."
          selectedGame = null; options = emptyList(); selectedOption = null
        }) { Text("Baixar para a Biblioteca") }
      },
      dismissButton = { TextButton(onClick = { selectedGame = null; options = emptyList(); selectedOption = null }) { Text("Cancelar") } },
    )
  }
}

/** Loads the same multi-source cached 3D artwork used by the main library. */
@Composable
private fun ArchiveGameCover(game: ArchiveXboxItem, onClick: () -> Unit, modifier: Modifier = Modifier) {
  val context = LocalContext.current
  var cover by remember(game.title) { mutableStateOf<Bitmap?>(null) }
  LaunchedEffect(game.title) {
    cover = withContext(Dispatchers.IO) { XboxCoverCache.load(context, 0L, game.title) }
  }
  AsyncImage(
    model = cover,
    contentDescription = "Capa de ${game.title}",
    modifier = modifier.fillMaxWidth().clickable(onClick = onClick),
    contentScale = ContentScale.Fit,
  )
}

/** Live view of downloads handled by ArchiveXboxDownloads. */
@Composable
fun DownloadsScreen() {
  val downloads by ArchiveXboxDownloads.downloads.collectAsState()
  val context = LocalContext.current
  val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
  LaunchedEffect(context) {
    ArchiveXboxDownloads.restore(context)
    if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
      notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
  }
  Column(
    modifier = Modifier.fillMaxSize().padding(20.dp),
    verticalArrangement = Arrangement.spacedBy(18.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
      Icon(Icons.Filled.Refresh, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
      Column {
        Text("Downloads", style = MaterialTheme.typography.headlineSmall)
        Text("Jogos baixados e extraídos para a Biblioteca", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    }
    if (downloads.isEmpty()) {
      Column(
        modifier = Modifier.fillMaxWidth().weight(1f),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(52.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("Nenhum download iniciado", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 12.dp))
        Text("Os downloads iniciados na Loja aparecerão aqui.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
      }
    } else {
      LazyColumn(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        items(downloads, key = { "${it.identifier}:${it.fileName}" }) { item ->
          Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(item.title, style = MaterialTheme.typography.titleMedium)
            Text(item.fileName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            when (item.status) {
              ArchiveDownload.Status.QUEUED -> {
                Text("Na fila")
                TextButton(onClick = { ArchiveXboxDownloads.cancel(item.identifier, item.fileName) }) { Text("Cancelar download") }
              }
              ArchiveDownload.Status.DOWNLOADING -> {
                val fraction = if (item.total > 0) (item.done.toFloat() / item.total).coerceIn(0f, 1f) else 0f
                if (item.total > 0L) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(if (item.total > 0L) "${formatBytes(item.done)} / ${formatBytes(item.total)} (${(fraction * 100).toInt()}%)" else "${formatBytes(item.done)} baixados", style = MaterialTheme.typography.labelSmall)
                Row {
                  TextButton(onClick = { ArchiveXboxDownloads.pause(item.identifier, item.fileName) }) { Text("Pausar") }
                  TextButton(onClick = { ArchiveXboxDownloads.cancel(item.identifier, item.fileName) }) { Text("Cancelar download") }
                }
              }
              ArchiveDownload.Status.EXTRACTING -> {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text("Extraindo arquivos compactados…")
                Row {
                  TextButton(onClick = { ArchiveXboxDownloads.pause(item.identifier, item.fileName) }) { Text("Pausar") }
                  TextButton(onClick = { ArchiveXboxDownloads.cancel(item.identifier, item.fileName) }) { Text("Cancelar extração") }
                }
              }
              ArchiveDownload.Status.PAUSED -> {
                val fraction = if (item.total > 0) (item.done.toFloat() / item.total).coerceIn(0f, 1f) else 0f
                if (item.total > 0L) LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(if (item.total > 0L) "Pausado · ${formatBytes(item.done)} / ${formatBytes(item.total)} (${(fraction * 100).toInt()}%)" else "Pausado", style = MaterialTheme.typography.labelSmall)
                Row {
                  if (item.downloadUrl != null) {
                    TextButton(onClick = { ArchiveXboxDownloads.resume(context, item) }) { Text("Continuar download") }
                  }
                  TextButton(onClick = { ArchiveXboxDownloads.remove(item.identifier, item.fileName) }) { Text("Remover") }
                }
              }
              ArchiveDownload.Status.COMPLETED -> {
                Text("Concluído", color = MaterialTheme.colorScheme.primary)
                item.outputName?.let { Text("Salvo em: $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                TextButton(onClick = { ArchiveXboxDownloads.remove(item.identifier, item.fileName) }) { Text("Remover da lista") }
              }
              ArchiveDownload.Status.CANCELLED -> {
                Text(item.error ?: "Download interrompido.", color = MaterialTheme.colorScheme.error)
                Row {
                  if (item.downloadUrl != null) {
                    TextButton(onClick = { ArchiveXboxDownloads.resume(context, item) }) { Text("Continuar download") }
                  }
                  TextButton(onClick = { ArchiveXboxDownloads.remove(item.identifier, item.fileName) }) { Text("Remover") }
                }
              }
              ArchiveDownload.Status.FAILED -> {
                Text(item.error ?: "Falha no download.", color = MaterialTheme.colorScheme.error)
                Row {
                  if (item.downloadUrl != null) {
                    TextButton(onClick = { ArchiveXboxDownloads.resume(context, item) }) { Text("Continuar download") }
                  }
                  TextButton(onClick = { ArchiveXboxDownloads.remove(item.identifier, item.fileName) }) { Text("Remover") }
                }
              }
            }
          }
        }
      }
    }
  }
}

private fun formatBytes(bytes: Long): String {
  if (bytes <= 0L) return "Tamanho desconhecido"
  val units = listOf("B", "KB", "MB", "GB", "TB")
  var value = bytes.toDouble()
  var unit = 0
  while (value >= 1024.0 && unit < units.lastIndex) {
    value /= 1024.0
    unit++
  }
  return String.format(java.util.Locale.ROOT, "%.1f %s", value, units[unit])
}


/** Optional in-app browser for user-supplied catalog pages. The original Xbox catalog remains untouched. */
@Composable
private fun CustomLinkBrowser(
  url: String,
  onUrlChange: (String) -> Unit,
  activeUrl: String,
  onLoad: (String) -> Unit,
  error: String?,
  onDownload: (String, String?, String?, Long) -> Unit,
) {
  Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Text("Abra uma página de catálogo ou uma fonte personalizada.", style = MaterialTheme.typography.bodySmall)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
      OutlinedTextField(
        value = url,
        onValueChange = onUrlChange,
        modifier = Modifier.weight(1f),
        singleLine = true,
        label = { Text("Endereço do site") },
        placeholder = { Text("https://exemplo.com/roms/xbox") },
      )
      Button(onClick = { onLoad(url) }, enabled = url.isNotBlank()) { Text("Abrir") }
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    if (activeUrl.isBlank()) {
      Column(modifier = Modifier.fillMaxWidth().weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text("Cole um link para carregar o conteúdo do site nesta aba.", color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    } else {
      AndroidView(
        modifier = Modifier.fillMaxWidth().weight(1f),
        factory = { context ->
          WebView(context).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setDownloadListener(DownloadListener { downloadUrl, userAgent, contentDisposition, mimeType, contentLength ->
              val fileName = android.webkit.URLUtil.guessFileName(downloadUrl, contentDisposition, mimeType)
              onDownload(downloadUrl, fileName, mimeType, contentLength)
            })
            webViewClient = object : WebViewClient() {
              override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme?.lowercase(java.util.Locale.ROOT)
                return scheme != "https" && scheme != "http"
              }
            }
          }
        },
        update = { view ->
          if (view.tag != activeUrl) {
            view.tag = activeUrl
            view.loadUrl(activeUrl)
          }
        },
      )
    }
  }
}
