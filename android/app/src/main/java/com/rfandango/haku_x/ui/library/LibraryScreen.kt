package com.rfandango.haku_x.ui.library

import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.absoluteValue
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.rfandango.haku_x.R
import com.rfandango.haku_x.data.AppPrefs
import com.rfandango.haku_x.data.DiscInfo
import com.rfandango.haku_x.data.Game
import com.rfandango.haku_x.data.GameOverrides
import com.rfandango.haku_x.data.ModCatalog
import com.rfandango.haku_x.data.SaveStateStore
import com.rfandango.haku_x.data.Updates
import com.rfandango.haku_x.data.XisoConverter
import com.rfandango.haku_x.ui.common.ConfirmDialog
import com.rfandango.haku_x.ui.common.HakuXGreen
import com.rfandango.haku_x.ui.common.ProgressBlock
import com.rfandango.haku_x.ui.common.XboxSphere
import com.rfandango.haku_x.ui.common.fractionOf
import com.rfandango.haku_x.ui.common.rememberFocusOnShow
import com.rfandango.haku_x.ui.update.UpdateDialog

/** Which library view the navigation asked for (sidebar / bottom bar). */
enum class LibraryFilter { ALL, FAVORITES, HISTORY }

/**
 * The home, following the approved redesign: the logo and the green X sphere
 * up top (wifi only, no settings gear, no tech on the home), the hero of the
 * game the "Em destaque" carousel has selected, with Jogar / Mais Opções,
 * the carousel itself, the "Biblioteca" grid, and the slogan at the bottom.
 * Configuration lives in the sidebar / bottom bar, not here.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
  filter: LibraryFilter = LibraryFilter.ALL,
  onLaunch: (Game) -> Unit,
  /** Only used when no games folder is set yet (the empty message's action). */
  onOpenSettings: () -> Unit,
  onGameSettings: (Game, DiscInfo?) -> Unit,
  /** Start the game right into a savestate: its store and slot. */
  onLoadState: (Game, SaveStateStore, Int) -> Unit,
  /** The game's mods and cheats (a disc whose title has some, mods/). */
  onMods: (Game, DiscInfo) -> Unit,
  /** The dashboard started (installed on C:, Dashboard). */
  onDashboard: () -> Unit,
  vm: LibraryViewModel = viewModel(),
) {
  val state by vm.state.collectAsStateWithLifecycle()
  val context = LocalContext.current
  val prefs = remember { AppPrefs(context) }
  val coverScale = prefs.libraryCoverScale
  val update by Updates.available.collectAsStateWithLifecycle()
  var updateDialog by remember { mutableStateOf(false) }
  var dashboardAsk by remember { mutableStateOf(false) }
  val pickDashboard = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
    if (uri != null) vm.installDashboard(uri)
  }
  LifecycleResumeEffect(Unit) {
    vm.onResume()
    onPauseOrDispose {}
  }

  val screenLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
  val info = state.info
  fun gameKeyFor(game: Game) =
    GameOverrides.gameKey(info[game.uri]?.titleId ?: 0L, info[game.uri]?.version ?: 0L, game.relativePath)
  var favoritesTick by remember { mutableStateOf(0) }
  val favoriteKeys = remember(favoritesTick) { prefs.favoriteGameKeys }
  val games = when (filter) {
    LibraryFilter.ALL -> state.visibleGames
    LibraryFilter.FAVORITES -> state.visibleGames.filter { gameKeyFor(it) in favoriteKeys }
    LibraryFilter.HISTORY -> prefs.recentGameKeys.mapNotNull { key -> state.visibleGames.find { gameKeyFor(it) == key } }
  }
  // Launching records the game as recently played (the Histórico filter).
  val launch: (Game) -> Unit = { game ->
    prefs.recordRecentGame(gameKeyFor(game))
    onLaunch(game)
  }

  Scaffold(contentWindowInsets = WindowInsets(0, 0, 0, 0)) { padding ->
    Column(Modifier.padding(padding).fillMaxSize()) {
      Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        XboxSphere(size = 38.dp)
        Spacer(Modifier.width(10.dp))
        Column {
          Text("HakuX", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = Color.White)
          Text("Emulador de Xbox Clássico", style = MaterialTheme.typography.labelSmall, color = Color(0xFF9BFF91))
        }
        Spacer(Modifier.weight(1f))
        if (!screenLandscape) {
          IconButton(onClick = { if (state.dashboard) onDashboard() else dashboardAsk = true }) {
            Icon(Icons.Filled.Home, contentDescription = stringResource(R.string.library_dashboard))
          }
        }
        if (update != null) IconButton(onClick = { updateDialog = true }) {
          Icon(painterResource(R.drawable.ic_update), contentDescription = stringResource(R.string.update_available_icon), tint = MaterialTheme.colorScheme.primary)
        }
        // the folders listed again, as a pull does (a controller can't pull)
        IconButton(onClick = vm::refresh) {
          Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.library_refresh))
        }
        Icon(Icons.Filled.Wifi, contentDescription = null, tint = Color(0xFF9AA5B1), modifier = Modifier.padding(horizontal = 6.dp))
      }
      // The pull's indicator follows the refresh (under the loading dialog):
      // it only goes once isRefreshing has been true.
      PullToRefreshBox(
        isRefreshing = state.loading,
        onRefresh = vm::refresh,
        modifier = Modifier.weight(1f).fillMaxWidth(),
      ) {
        when {
          state.loading -> Unit
          !state.folderReady -> Message(stringResource(R.string.library_no_folder)) {
            TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.settings_games_folder_title)) }
          }
          games.isEmpty() -> Message(
            when (filter) {
              LibraryFilter.FAVORITES -> "Nenhum jogo favorito ainda — segure um jogo para adicioná-lo aos favoritos."
              LibraryFilter.HISTORY -> "Nenhum jogo jogado recentemente."
              else -> stringResource(R.string.library_empty_games)
            },
          )
          else -> HomeLibrary(
            games = games,
            info = state.info,
            icons = state.icons,
            covers = state.covers,
            coverScale = coverScale,
            landscape = screenLandscape,
            favoriteKeys = favoriteKeys,
            onToggleFavorite = { game ->
              val key = gameKeyFor(game)
              prefs.favoriteGameKeys = if (key in favoriteKeys) favoriteKeys - key else favoriteKeys + key
              favoritesTick++
            },
            onLaunch = launch,
            onGameSettings = onGameSettings,
            onLoadState = onLoadState,
            onMods = onMods,
            onConvert = vm::askConvert,
            onSetCustomCover = vm::setCustomCover,
          )
        }
      }
    }
  }

  val conversion = state.conversion
  when {
    conversion != null -> ConversionDialog(conversion, vm)
    // The refresh after a conversion shows once its dialog is closed.
    state.loading -> LoadingDialog(state.read, state.toRead)
  }
  if (updateDialog) {
    update?.let { UpdateDialog(it, onDismiss = { updateDialog = false }) }
  }
  if (dashboardAsk) {
    ConfirmDialog(
      title = stringResource(R.string.library_dashboard_install_title),
      text = stringResource(R.string.library_dashboard_install_text),
      confirm = stringResource(R.string.library_dashboard_choose),
      onConfirm = {
        dashboardAsk = false
        pickDashboard.launch(arrayOf("application/zip", "application/x-zip-compressed"))
      },
      onDismiss = { dashboardAsk = false },
    )
  }
  state.dashboardInstall?.let { DashboardInstallDialog(it, onStart = onDashboard, onDismiss = vm::dismissDashboardInstall) }
}

/**
 * The home's content: the featured hero, the "Em destaque" cover carousel,
 * the "Biblioteca" grid, and the slogan. Cards stay cheap to compose (a
 * bare cover with a soft shadow in the grid, a bitmap the view model
 * decoded, the long-press menu composed only while it is open); with a
 * controller the focused card is outlined in green, A starts its game, Y
 * or select (or holding A) opens its menu.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeLibrary(
  games: List<Game>,
  info: Map<Uri, DiscInfo>,
  icons: Map<Uri, ImageBitmap>,
  covers: Map<Uri, ImageBitmap>,
  coverScale: Float,
  landscape: Boolean,
  favoriteKeys: Set<String>,
  onToggleFavorite: (Game) -> Unit,
  onLaunch: (Game) -> Unit,
  onGameSettings: (Game, DiscInfo?) -> Unit,
  onLoadState: (Game, SaveStateStore, Int) -> Unit,
  onMods: (Game, DiscInfo) -> Unit,
  onConvert: (Game) -> Unit,
  onSetCustomCover: (Game, DiscInfo?, Uri) -> Unit,
) {
  var menuFor by remember { mutableStateOf<Uri?>(null) }
  var statesFor by remember { mutableStateOf<Pair<Game, SaveStateStore>?>(null) }
  val context = LocalContext.current
  var coverTarget by remember { mutableStateOf<Pair<Game, DiscInfo?>?>(null) }
  val coverPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    val target = coverTarget
    coverTarget = null
    if (uri != null && target != null) onSetCustomCover(target.first, target.second, uri)
  }
  val haptics = LocalHapticFeedback.current
  val colors = MaterialTheme.colorScheme
  val carouselState = rememberLazyListState()
  var carouselIndex by remember { mutableStateOf(0) }
  LaunchedEffect(carouselState, games.size) {
    snapshotFlow { carouselState.firstVisibleItemIndex }.collect { carouselIndex = it }
  }
  // The hero follows the carousel: the selected cover's game (the snapped
  // first visible item) is the hero's game, so sliding the carousel changes
  // the hero's cover, title, description and Jogar / Mais Opções with it.
  // Launching is unchanged: tapping a card still starts its game.
  val featured = games.getOrNull(carouselIndex) ?: games.firstOrNull()
  fun gameKeyFor(game: Game) =
    GameOverrides.gameKey(info[game.uri]?.titleId ?: 0L, info[game.uri]?.version ?: 0L, game.relativePath)

  LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
    if (featured != null) {
      item(key = "hero") {
        HeroCard(
          game = featured,
          disc = info[featured.uri],
          cover = covers[featured.uri],
          icon = icons[featured.uri],
          landscape = landscape,
          onLaunch = onLaunch,
          onGameSettings = onGameSettings,
          onLongClick = {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            menuFor = featured.uri
          },
        )
      }
    }
    item(key = "featured-label") {
      Text("EM DESTAQUE", Modifier.padding(start = 16.dp, top = 16.dp, bottom = 8.dp), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
    }
    item(key = "featured-carousel") {
      BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cardWidth = if (landscape) 200.dp else 150.dp
        val side = ((maxWidth - cardWidth) / 2).coerceAtLeast(12.dp)
        LazyRow(
          state = carouselState,
          flingBehavior = rememberSnapFlingBehavior(carouselState),
          modifier = Modifier.fillMaxWidth().height(if (landscape) 250.dp else 210.dp),
          contentPadding = PaddingValues(horizontal = side),
          horizontalArrangement = Arrangement.spacedBy(18.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          itemsIndexed(games, key = { _, game -> game.uri.toString() }) { index, game ->
            FeaturedCard(
              game = game,
              disc = info[game.uri],
              cover = covers[game.uri],
              icon = icons[game.uri],
              index = index,
              selectedIndex = carouselIndex,
              landscape = landscape,
              coverScale = coverScale,
              onLaunch = onLaunch,
              onLongClick = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                menuFor = game.uri
              },
            )
          }
        }
      }
    }
    item(key = "library-label") {
      Text("BIBLIOTECA", Modifier.padding(start = 16.dp, top = 16.dp, bottom = 8.dp), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
    }
    val columns = if (landscape) 4 else 3
    items(games.chunked(columns), key = { row -> row.first().uri.toString() }) { row ->
      Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (game in row) {
          GridCard(
            game = game,
            disc = info[game.uri],
            cover = covers[game.uri],
            icon = icons[game.uri],
            coverScale = coverScale,
            modifier = Modifier.weight(1f),
            onLaunch = onLaunch,
            onLongClick = {
              haptics.performHapticFeedback(HapticFeedbackType.LongPress)
              menuFor = game.uri
            },
          )
        }
        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
      }
      Spacer(Modifier.height(12.dp))
    }
    item(key = "footer") {
      Text(
        "Reviva os clássicos. Com qualidade ainda maior.",
        Modifier.fillMaxWidth().padding(top = 20.dp, bottom = 8.dp),
        style = MaterialTheme.typography.bodyMedium.copy(color = HakuXGreen),
        textAlign = TextAlign.Center,
      )
    }
  }

  menuFor?.let { uri ->
    val game = games.find { it.uri == uri } ?: return@let
    val disc = info[uri]
    GameMenu(
      game = game,
      disc = disc,
      context = context,
      isFavorite = gameKeyFor(game) in favoriteKeys,
      onDismiss = { menuFor = null },
      onToggleFavorite = { onToggleFavorite(game) },
      onPickCover = { coverTarget = game to disc; coverPicker.launch(arrayOf("image/*")) },
      onSettings = { onGameSettings(game, disc) },
      onLoadState = { store -> statesFor = game to store },
      onMods = { if (disc != null) onMods(game, disc) },
      onConvert = { onConvert(game) },
    )
  }
  statesFor?.let { (game, store) ->
    LoadStatesDialog(
      title = game.title,
      store = store,
      onLoad = { slot -> statesFor = null; onLoadState(game, store, slot) },
      onDismiss = { statesFor = null },
    )
  }
}

/** The featured game's hero: its cover full-bleed, title, Jogar / Mais Opções. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HeroCard(
  game: Game,
  disc: DiscInfo?,
  cover: ImageBitmap?,
  icon: ImageBitmap?,
  landscape: Boolean,
  onLaunch: (Game) -> Unit,
  onGameSettings: (Game, DiscInfo?) -> Unit,
  onLongClick: () -> Unit,
) {
  Box(
    Modifier.fillMaxWidth().padding(horizontal = 16.dp)
      .height(if (landscape) 200.dp else 240.dp)
      .clip(RoundedCornerShape(18.dp))
      .background(Color(0xFF0B170E))
      .combinedClickable(onClick = { onLaunch(game) }, onLongClick = onLongClick),
  ) {
    if (cover != null) {
      Image(cover, contentDescription = "${game.title} — capa", contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    } else if (icon != null) {
      Image(icon, contentDescription = "${game.title} — ícone", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize().padding(24.dp))
    }
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x99000000), Color(0xE6000000)))))
    Column(Modifier.align(Alignment.BottomStart).padding(16.dp)) {
      Text(
        game.title,
        style = if (landscape) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleLarge,
        color = Color.White,
        fontWeight = FontWeight.Bold,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
      )
      if (disc != null && disc.titleId != 0L) {
        IdLine(disc, SMALL_PRINT.copy(fontFamily = FontFamily.Monospace, color = Color(0xFFB8C8B8)))
      }
      Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Button(
          onClick = { onLaunch(game) },
          colors = ButtonDefaults.buttonColors(containerColor = HakuXGreen, contentColor = Color.White),
          shape = RoundedCornerShape(10.dp),
        ) {
          Icon(Icons.Filled.PlayArrow, contentDescription = null)
          Spacer(Modifier.width(6.dp))
          Text("Jogar", fontWeight = FontWeight.Bold)
        }
        OutlinedButton(
          onClick = { onGameSettings(game, disc) },
          colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
          border = BorderStroke(1.dp, Color.White.copy(alpha = 0.7f)),
          shape = RoundedCornerShape(10.dp),
        ) {
          Text("Mais Opções")
        }
      }
    }
  }
}

/** One card of the "Em destaque" carousel, with the 3D perspective of the old cover flow. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FeaturedCard(
  game: Game,
  disc: DiscInfo?,
  cover: ImageBitmap?,
  icon: ImageBitmap?,
  index: Int,
  selectedIndex: Int,
  landscape: Boolean,
  coverScale: Float,
  onLaunch: (Game) -> Unit,
  onLongClick: () -> Unit,
) {
  val colors = MaterialTheme.colorScheme
  val shape = remember { RoundedCornerShape(16.dp) }
  val offset = index - selectedIndex
  var focused by remember { mutableStateOf(false) }
  val selected = index == selectedIndex
  Box(
    Modifier.width(if (landscape) 200.dp else 150.dp).height(if (landscape) 250.dp else 210.dp)
      .graphicsLayer {
        rotationY = (-offset * 24f).coerceIn(-48f, 48f)
        val depthScale = 1f - (offset.absoluteValue * 0.10f).coerceAtMost(0.30f)
        scaleX = depthScale
        scaleY = depthScale
        cameraDistance = 18f * density
      }
      .clip(shape)
      .background(Color(0xFF080D09))
      .border(if (selected || focused) 2.dp else 1.dp, if (selected || focused) HakuXGreen else colors.outlineVariant, shape)
      .onFocusChanged { focused = it.isFocused }
      .onKeyEvent { e ->
        if (e.key != Key.ButtonY && e.key != Key.Menu) return@onKeyEvent false
        if (e.type == KeyEventType.KeyUp) onLongClick()
        true
      }
      .combinedClickable(onClick = { onLaunch(game) }, onLongClick = onLongClick),
  ) {
    Column(Modifier.fillMaxSize()) {
      Box(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 8.dp, vertical = 6.dp), contentAlignment = Alignment.Center) {
        SeriesXGameCover(game, cover, icon, Modifier.width((if (landscape) 52.dp else 41.dp) * coverScale).height((if (landscape) 45.dp else 58.dp) * coverScale))
      }
      Column(
        Modifier.fillMaxWidth()
          .background(Color(0xE908100B))
          .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
      ) {
        Text(game.title, style = MaterialTheme.typography.titleSmall, color = Color.White, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        if (disc != null && disc.titleId != 0L) {
          IdLine(disc, SMALL_PRINT.copy(fontFamily = FontFamily.Monospace, color = Color(0xFFB8C8B8)))
        }
        Text(
          if (selected) "A  •  INICIAR JOGO" else "SELECIONAR",
          style = MaterialTheme.typography.labelSmall,
          color = Color(0xFF9BE69A),
          modifier = Modifier.padding(top = 3.dp),
        )
      }
    }
  }
}

/** One card of the "Biblioteca" grid: the bare cover (no card background, no
 * green frame), the bold title and the ID + region flags below it — the
 * approved compact grid image (three columns in portrait, tight spacing). */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GridCard(
  game: Game,
  disc: DiscInfo?,
  cover: ImageBitmap?,
  icon: ImageBitmap?,
  coverScale: Float,
  modifier: Modifier,
  onLaunch: (Game) -> Unit,
  onLongClick: () -> Unit,
) {
  val colors = MaterialTheme.colorScheme
  var focused by remember { mutableStateOf(false) }
  val idStyle = SMALL_PRINT.copy(fontFamily = FontFamily.Monospace, color = colors.onSurfaceVariant)
  Column(
    modifier
      .onFocusChanged { focused = it.isFocused }
      .onKeyEvent { e ->
        if (e.key != Key.ButtonY && e.key != Key.Menu) return@onKeyEvent false
        if (e.type == KeyEventType.KeyUp) onLongClick()
        true
      }
      .combinedClickable(onClick = { onLaunch(game) }, onLongClick = onLongClick),
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    // Just the cover, flat, with a small rounded corner and a soft shadow.
    // A controller's focus keeps a green outline so navigation stays visible.
    Box(
      Modifier.fillMaxWidth(coverScale.coerceIn(0.5f, 1f))
        .aspectRatio(0.71f)
        .then(if (focused) Modifier.border(2.dp, HakuXGreen, RoundedCornerShape(6.dp)) else Modifier),
      contentAlignment = Alignment.Center,
    ) {
      SeriesXGameCover(game, cover, icon, Modifier.fillMaxSize(), flat = true, corner = 6.dp, shadow = 6.dp)
    }
    Text(
      game.title,
      Modifier.fillMaxWidth().padding(top = 6.dp),
      style = MaterialTheme.typography.labelLarge.copy(color = Color.White, fontWeight = FontWeight.Bold),
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
      textAlign = TextAlign.Center,
    )
    if (disc != null && disc.titleId != 0L) IdLine(disc, idStyle, prefix = "ID: ")
  }
}

/** The long-press menu of one game: cover, settings, load state, mods, convert, favorites. */
@Composable
private fun GameMenu(
  game: Game,
  disc: DiscInfo?,
  context: Context,
  isFavorite: Boolean,
  onDismiss: () -> Unit,
  onToggleFavorite: () -> Unit,
  onPickCover: () -> Unit,
  onSettings: () -> Unit,
  onLoadState: (SaveStateStore) -> Unit,
  onMods: () -> Unit,
  onConvert: () -> Unit,
) {
  val key = remember(game.uri, disc) { GameOverrides.gameKey(disc?.titleId ?: 0L, disc?.version ?: 0L, game.relativePath) }
  val store = remember(key) { SaveStateStore(context, key, game.uri.toString()) }
  val hasStates = remember(store) { store.saved().isNotEmpty() }
  DropdownMenu(expanded = true, onDismissRequest = onDismiss) {
    DropdownMenuItem(
      text = { Text(if (isFavorite) "Remover dos favoritos" else "Adicionar aos favoritos") },
      leadingIcon = { Icon(Icons.Filled.Star, contentDescription = null) },
      onClick = { onDismiss(); onToggleFavorite() },
    )
    DropdownMenuItem(
      text = { Text("Escolher capa personalizada") },
      leadingIcon = { Icon(Icons.Filled.Star, contentDescription = null) },
      onClick = { onDismiss(); onPickCover() },
    )
    DropdownMenuItem(
      text = { Text(stringResource(R.string.library_menu_settings)) },
      leadingIcon = { Icon(Icons.Filled.Settings, contentDescription = null) },
      modifier = Modifier.focusRequester(rememberFocusOnShow()),
      onClick = { onDismiss(); onSettings() },
    )
    if (hasStates) DropdownMenuItem(
      text = { Text(stringResource(R.string.library_menu_load_state)) },
      leadingIcon = { Icon(Icons.Filled.PlayArrow, contentDescription = null) },
      onClick = { onDismiss(); onLoadState(store) },
    )
    if (disc != null && disc.titleId != 0L) DropdownMenuItem(
      text = { Text(if (ModCatalog.has(context, key)) "Mods e patches / atualizar catálogo" else "Baixar mods e patches") },
      leadingIcon = { Icon(Icons.Filled.Star, contentDescription = null) },
      onClick = { onDismiss(); onMods() },
    )
    if (disc?.isFullDump == true) DropdownMenuItem(
      text = { Text(stringResource(R.string.library_menu_convert)) },
      leadingIcon = { Icon(Icons.Filled.Build, contentDescription = null) },
      onClick = { onDismiss(); onConvert() },
    )
  }
}

/** The dashboard's install from its zip: its progress, then installed (to start now) or why not. */
@Composable
private fun DashboardInstallDialog(j: DashboardInstall, onStart: () -> Unit, onDismiss: () -> Unit) {
  val context = LocalContext.current
  AlertDialog(
    onDismissRequest = { if (j.finished) onDismiss() },
    properties = DialogProperties(dismissOnBackPress = j.finished, dismissOnClickOutside = j.finished),
    title = {
      Text(stringResource(when {
        j.error != null -> R.string.hdd_dashboard_failed
        j.finished -> R.string.hdd_dashboard_done
        else -> R.string.hdd_dashboard_installing
      }))
    },
    text = {
      when {
        j.error != null -> Text(j.error)
        j.finished -> Text(stringResource(R.string.library_dashboard_installed))
        else -> ProgressBlock(
          fractionOf(j.done, j.total),
          j.what.ifEmpty { "${Formatter.formatShortFileSize(context, j.done)} / ${Formatter.formatShortFileSize(context, j.total)}" },
        )
      }
    },
    confirmButton = {
      if (j.finished && j.error == null) {
        TextButton(onClick = { onDismiss(); onStart() }) { Text(stringResource(R.string.library_dashboard_start)) }
      } else if (j.finished) {
        TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) }
      }
    },
    dismissButton = {
      if (j.finished && j.error == null) {
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.library_dashboard_later)) }
      }
    },
  )
}

/**
 * A full-front Xbox case with a subtle spine and perspective. Box art always uses Fit,
 * so the complete scan (including its edges and title) remains visible.
 * `flat` skips the 3D tilt for the compact library grid (bare cover, small
 * corner, soft shadow).
 */
@Composable
private fun SeriesXGameCover(
  game: Game,
  cover: ImageBitmap?,
  icon: ImageBitmap?,
  modifier: Modifier = Modifier,
  flat: Boolean = false,
  corner: Dp = 3.dp,
  shadow: Dp = 9.dp,
) {
  val density = androidx.compose.ui.platform.LocalDensity.current
  Box(
    modifier = modifier
      // The downloaded artwork already contains the complete 3D cover.
      // Do not draw an extra green plastic case behind it.
      .graphicsLayer {
        rotationY = if (flat) 0f else -9f
        cameraDistance = 18f * density.density
      },
    contentAlignment = Alignment.Center,
  ) {
    if (cover != null) {
      Image(
        bitmap = cover,
        contentDescription = "${game.title} — capa 3D",
        contentScale = ContentScale.Fit,
        modifier = Modifier.fillMaxSize()
          .shadow(shadow, RoundedCornerShape(corner))
          .clip(RoundedCornerShape(corner)),
      )
    } else if (icon != null) {
      Image(
        bitmap = icon,
        contentDescription = "${game.title} — ícone do jogo",
        contentScale = ContentScale.Fit,
        modifier = Modifier.fillMaxSize().padding(8.dp),
      )
    } else {
      Text(
        game.title.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?",
        style = MaterialTheme.typography.displayMedium,
        color = Color(0xFF9BE69A),
      )
    }
  }
}

/**
 * The title ID and the region flags as one text (one layout, wrapping the
 * flags onto a second line when they don't fit), read out by TalkBack as the
 * ID and the regions' labels.
 */
@Composable
private fun IdLine(disc: DiscInfo, style: TextStyle, prefix: String = "") {
  val line = remember(disc.titleId, disc.regions) {
    buildAnnotatedString {
      if (prefix.isNotEmpty()) append(prefix)
      append(disc.titleIdText)
      for (region in REGIONS) {
        if (disc.regions and region.bit != 0) {
          append(' ')
          withStyle(FLAG_SPAN) { append(region.flag) }
        }
      }
    }
  }
  val spoken = remember(disc.titleId, disc.regions) {
    (listOf(disc.titleIdText) + REGIONS.filter { disc.regions and it.bit != 0 }.map { it.label })
      .joinToString(", ")
  }
  Text(
    line,
    style = style,
    modifier = Modifier.padding(top = 2.dp).semantics { contentDescription = spoken },
  )
}

/** Converting a dump to an XISO: the question, the progress, the outcome. */
@Composable
private fun ConversionDialog(c: Conversion, vm: LibraryViewModel) {
  val context = LocalContext.current
  val title = c.game.title
  when (c.phase) {
    Conversion.Phase.CONFIRM -> ConfirmDialog(
      title = stringResource(R.string.library_convert_title),
      text = stringResource(R.string.library_convert_message, title, c.output, XisoConverter.ORIGINALS_FOLDER),
      confirm = stringResource(R.string.library_convert_action),
      onConfirm = vm::startConversion,
      onDismiss = vm::dismissConversion,
    )
    Conversion.Phase.RUNNING -> {
      // The screen stays on: leaving the app mid-conversion risks it being stopped.
      val view = LocalView.current
      DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
      }
      AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = { Text(stringResource(R.string.library_converting)) },
        text = {
          Column {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(12.dp))
            ProgressBlock(
              fractionOf(c.done, c.total),
              if (c.total > 0) {
                stringResource(
                  R.string.library_convert_progress,
                  Formatter.formatShortFileSize(context, c.done),
                  Formatter.formatShortFileSize(context, c.total),
                )
              } else null,
            )
          }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = vm::cancelConversion) { Text(stringResource(android.R.string.cancel)) } },
      )
    }
    Conversion.Phase.DONE -> AlertDialog(
      onDismissRequest = vm::dismissConversion,
      title = { Text(stringResource(R.string.library_convert_done_title)) },
      text = {
        Text(
          if (c.originalMoved) {
            stringResource(R.string.library_convert_done, c.output, XisoConverter.ORIGINALS_FOLDER)
          } else {
            stringResource(R.string.library_convert_done_kept, c.output)
          },
        )
      },
      confirmButton = { TextButton(onClick = vm::dismissConversion) { Text(stringResource(android.R.string.ok)) } },
    )
    Conversion.Phase.FAILED -> AlertDialog(
      onDismissRequest = vm::dismissConversion,
      title = { Text(stringResource(R.string.library_convert_failed_title)) },
      text = { Text(c.error.orEmpty()) },
      confirmButton = { TextButton(onClick = vm::dismissConversion) { Text(stringResource(android.R.string.ok)) } },
    )
  }
}

/** The title ID's type: smaller than the theme's smallest. */
private val SMALL_PRINT = TextStyle(fontSize = 10.sp, lineHeight = 12.sp, letterSpacing = 0.2.sp)

/** A region's flag, in the ID's line (IdLine). */
private val FLAG_SPAN = SpanStyle(fontSize = 14.sp)

/** The certificate's region bits as the flags they're known by. */
private class Region(val bit: Int, val flag: String, val label: String)

private val REGIONS = listOf(
  Region(DiscInfo.REGION_NA, "\uD83C\uDDFA\uD83C\uDDF8", "NTSC"),
  Region(DiscInfo.REGION_JAPAN, "\uD83C\uDDEF\uD83C\uDDF5", "NTSC-J"),
  Region(DiscInfo.REGION_REST_OF_WORLD, "\uD83C\uDDEA\uD83C\uDDFA", "PAL"),
)

/** The library refreshing: the folder listed, then the discs not read before. */
@Composable
private fun LoadingDialog(read: Int, toRead: Int) {
  AlertDialog(
    onDismissRequest = {},
    properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
    title = { Text(stringResource(R.string.library_loading_games)) },
    text = {
      // Listing the folder: how many discs there are isn't known yet.
      ProgressBlock(
        fractionOf(read.toLong(), toRead.toLong()),
        if (toRead > 0) stringResource(R.string.library_loading_discs, read, toRead) else null,
      )
    },
    confirmButton = {},
  )
}

@Composable
private fun Message(text: String, action: @Composable () -> Unit = {}) {
  // Inside the pull-to-refresh box: a scrollable column so the gesture still works.
  LazyColumn(
    Modifier.fillMaxSize(),
    verticalArrangement = Arrangement.Center,
    horizontalAlignment = Alignment.CenterHorizontally,
  ) {
    item {
      Text(
        text,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.width(320.dp),
      )
      action()
    }
  }
}
