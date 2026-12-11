package com.rfandango.haku_x.ui

import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.ShoppingBag
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import android.content.res.Configuration
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavType
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.rfandango.haku_x.BuildConfig
import com.rfandango.haku_x.GpuDriverHelper
import com.rfandango.haku_x.R
import com.rfandango.haku_x.data.AppPrefs
import com.rfandango.haku_x.data.Game
import com.rfandango.haku_x.data.GameOverrides
import com.rfandango.haku_x.data.SaveStateStore
import com.rfandango.haku_x.data.Updates
import com.rfandango.haku_x.ui.common.BluishNavBackground
import com.rfandango.haku_x.ui.common.BluishNavBorder
import com.rfandango.haku_x.ui.common.BluishNavGlow
import com.rfandango.haku_x.ui.common.BluishNavSelectedBackground
import com.rfandango.haku_x.ui.common.HakuXGreen
import com.rfandango.haku_x.ui.common.XboxSphere
import com.rfandango.haku_x.ui.controllers.ControllerMappingScreen
import com.rfandango.haku_x.ui.controllers.ControllersScreen
import com.rfandango.haku_x.ui.common.ConfirmDialog
import com.rfandango.haku_x.ui.controls.ControlsEditorScreen
import com.rfandango.haku_x.ui.driver.GpuDriverScreen
import com.rfandango.haku_x.ui.hdd.HddScreen
import com.rfandango.haku_x.ui.files.FileManagerScreen
import com.rfandango.haku_x.ui.insignia.InsigniaWizard
import com.rfandango.haku_x.ui.library.LibraryFilter
import com.rfandango.haku_x.ui.library.LibraryScreen
import com.rfandango.haku_x.ui.store.DownloadRow
import com.rfandango.haku_x.ui.store.DownloadsScreen
import com.rfandango.haku_x.ui.store.StoreScreen
import com.rfandango.haku_x.ui.mods.ModsScreen
import com.rfandango.haku_x.ui.settings.GameSettingsScreen
import com.rfandango.haku_x.ui.settings.SettingsScreen
import com.rfandango.haku_x.ui.setup.MigrateScreen
import com.rfandango.haku_x.ui.setup.SetupScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private object Routes {
  const val MIGRATE = "migrate"
  /** The migration again, from the settings: back there when done. */
  const val MIGRATE_AGAIN = "migrate_again"
  const val SETUP = "setup"
  const val LIBRARY = "library"
  const val STORE = "store"
  const val DOWNLOADS = "downloads"
  const val SETTINGS = "settings"
  const val CONTROLS = "controls"
  const val CONTROLLERS = "controllers"
  const val HDD = "hdd"
  const val FILE_MANAGER = "file_manager"
  const val GPU_DRIVER = "gpu_driver"
  /** Insignia's setup wizard (Xbox Live). */
  const val INSIGNIA = "insignia"
  /** One controller's mapping: its input device id. */
  const val MAPPING = "mapping/{id}"

  fun mapping(id: Int) = "mapping/$id"
  /** One game's settings: its override key and its title. */
  const val GAME = "game?key={key}&title={title}"

  fun game(key: String, title: String) = "game?key=${Uri.encode(key)}&title=${Uri.encode(title)}"
  /** One disc's mods and cheats: its game key and title. */
  const val MODS = "mods?key={key}&title={title}"

  fun mods(key: String, title: String) = "mods?key=${Uri.encode(key)}&title=${Uri.encode(title)}"
}

/**
 * The app's screens: the first start after the update from the xemu-based release (its data brought
 * over), first-run setup, the game library, the settings, a game's settings.
 *
 * Navigation follows the approved redesign: a bluish sidebar in landscape
 * (Início, Meus Jogos, Explorador, Favoritos, Histórico, Loja, Downloads,
 * Configurações, Sobre) and a bluish bottom bar in portrait (Início, Meus
 * Jogos, Loja, Ajustes). The home shows only the library: no tech settings
 * there; those live in Configurações / per-game options.
 */
@Composable
fun HakuXApp(
  needsMigration: Boolean,
  needsSetup: Boolean,
  onLaunchGame: (Game) -> Unit,
  /** Start a game right into one of its savestates (the library's Load state). */
  onLaunchState: (Game, SaveStateStore, Int) -> Unit,
  /** Start the dashboard (installed on C:), with no disc. */
  onLaunchDashboard: () -> Unit,
  /** Start a disc image that isn't a library game (Insignia's Setup Assistant). */
  onLaunchSetup: (Uri) -> Unit,
  /** Insignia's setup started a game that has closed: the setup opens again, over the library. */
  openInsignia: Boolean = false,
) {
  val nav = rememberNavController()
  // A newer release on GitHub, looked for once as the app's screens start: told in a toast, the
  // library's update button then shows it (Updates).
  val context = LocalContext.current
  val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
  LaunchedEffect(Unit) {
    Updates.checkAtStart(context)?.let {
      Toast.makeText(context, context.getString(R.string.update_toast, it.version), Toast.LENGTH_LONG).show()
    }
  }
  val start = when {
    needsMigration -> Routes.MIGRATE
    needsSetup -> Routes.SETUP
    else -> Routes.LIBRARY
  }
  LaunchedEffect(Unit) {
    if (openInsignia && start == Routes.LIBRARY) nav.navigate(Routes.INSIGNIA)
  }
  val backStack by nav.currentBackStackEntryAsState()
  val currentRoute = backStack?.destination?.route
  // Which library view the sidebar / bottom bar asked for, and which tab is
  // selected (Início and Meus Jogos both show the library, so the route
  // alone cannot tell them apart).
  var libraryFilter by remember { mutableStateOf(LibraryFilter.ALL) }
  var mainTab by remember { mutableStateOf("inicio") }
  var aboutDialog by remember { mutableStateOf(false) }
  // The game whose settings are open, so "Salvar e jogar" can launch it.
  var pendingGame by remember { mutableStateOf<Game?>(null) }
  val showMainTabs = currentRoute in setOf(Routes.LIBRARY, Routes.STORE, Routes.DOWNLOADS, Routes.SETTINGS)

  fun goLibrary(filter: LibraryFilter, tab: String) {
    libraryFilter = filter
    mainTab = tab
    nav.navigate(Routes.LIBRARY) { launchSingleTop = true; restoreState = true }
  }

  fun go(route: String, tab: String) {
    mainTab = tab
    nav.navigate(route) { launchSingleTop = true; restoreState = true }
  }

  Scaffold(
    bottomBar = {
      if (showMainTabs && !landscape) {
        Column(Modifier.fillMaxWidth()) {
          // A linha de download, quando há um em andamento, fica logo acima
          // da navegação inferior; na própria tela Downloads ela é redundante.
          if (currentRoute != Routes.DOWNLOADS) {
            DownloadRow(onOpenDownloads = { go(Routes.DOWNLOADS, "downloads") })
          }
          BluishBottomBar(
          items = listOf(
            BottomNavItem("Início", Icons.Filled.Home, mainTab == "inicio" && currentRoute == Routes.LIBRARY) { goLibrary(LibraryFilter.ALL, "inicio") },
            BottomNavItem("Meus Jogos", Icons.Filled.SportsEsports, mainTab == "meus_jogos" && currentRoute == Routes.LIBRARY) { goLibrary(LibraryFilter.ALL, "meus_jogos") },
            BottomNavItem("Loja", Icons.Filled.ShoppingBag, currentRoute == Routes.STORE) { go(Routes.STORE, "loja") },
            BottomNavItem("Ajustes", Icons.Filled.Settings, currentRoute == Routes.SETTINGS) { go(Routes.SETTINGS, "ajustes") },
          ),
        )
        }
      }
    },
  ) { contentPadding ->
  Row(Modifier.fillMaxSize()) {
    if (showMainTabs && landscape) {
      BluishSidebar(
        selectedTab = mainTab,
        currentRoute = currentRoute,
        onLibrary = { filter, tab -> goLibrary(filter, tab) },
        onRoute = { route, tab -> go(route, tab) },
        onAbout = { aboutDialog = true },
      )
    }
    Column(Modifier.weight(1f)) {
    NavHost(nav, startDestination = start, modifier = Modifier.weight(1f).padding(contentPadding)) {
    composable(Routes.MIGRATE) {
      MigrateScreen(onDone = {
        nav.navigate(if (needsSetup) Routes.SETUP else Routes.LIBRARY) { popUpTo(Routes.MIGRATE) { inclusive = true } }
      })
    }
    composable(Routes.SETUP) {
      SetupScreen(onDone = {
        nav.navigate(Routes.LIBRARY) { popUpTo(Routes.SETUP) { inclusive = true } }
      })
    }
    composable(Routes.LIBRARY) {
      // once, on a Qualcomm phone running on its own driver older than Vulkan 1.3: Turnip recommended
      var turnipNote by remember { mutableStateOf(false) }
      LaunchedEffect(Unit) {
        val prefs = AppPrefs(context)
        if (!prefs.turnipNoteShown && withContext(Dispatchers.IO) { GpuDriverHelper.turnipRecommended(context) }) {
          prefs.turnipNoteShown = true
          turnipNote = true
        }
      }
      if (turnipNote) {
        ConfirmDialog(
          title = stringResource(R.string.turnip_note_title),
          text = stringResource(R.string.turnip_note_text),
          confirm = stringResource(R.string.turnip_note_open),
          dismiss = stringResource(R.string.turnip_note_later),
          onConfirm = {
            turnipNote = false
            nav.navigate(Routes.GPU_DRIVER)
          },
          onDismiss = { turnipNote = false },
        )
      }
      LibraryScreen(
        filter = libraryFilter,
        onLaunch = onLaunchGame,
        onOpenSettings = { nav.navigate(Routes.SETTINGS) },
        onLoadState = onLaunchState,
        onDashboard = onLaunchDashboard,
        onGameSettings = { game, disc ->
          pendingGame = game
          val key = GameOverrides.gameKey(disc?.titleId ?: 0L, disc?.version ?: 0L, game.relativePath)
          nav.navigate(Routes.game(key, game.title))
        },
        onMods = { game, disc ->
          val key = GameOverrides.gameKey(disc.titleId, disc.version, game.relativePath)
          nav.navigate(Routes.mods(key, game.title))
        },
      )
    }
    composable(Routes.STORE) { StoreScreen(onOpenDownloads = { go(Routes.DOWNLOADS, "downloads") }) }
    composable(Routes.DOWNLOADS) { DownloadsScreen() }
    composable(
      Routes.MODS,
      arguments = listOf(
        navArgument("key") { type = NavType.StringType; defaultValue = "" },
        navArgument("title") { type = NavType.StringType; defaultValue = "" },
      ),
    ) { entry ->
      ModsScreen(
        gameKey = entry.arguments?.getString("key").orEmpty(),
        title = entry.arguments?.getString("title").orEmpty(),
        onBack = { nav.popBackStack() },
      )
    }
    composable(Routes.SETTINGS) {
      SettingsScreen(
        onBack = { nav.popBackStack() },
        onEditControls = { nav.navigate(Routes.CONTROLS) },
        onControllers = { nav.navigate(Routes.CONTROLLERS) },
        onHardDisk = { nav.navigate(Routes.HDD) },
        onFileManager = { nav.navigate(Routes.FILE_MANAGER) },
        onGpuDriver = { nav.navigate(Routes.GPU_DRIVER) },
        onMigrate = { nav.navigate(Routes.MIGRATE_AGAIN) },
        onInsignia = { nav.navigate(Routes.INSIGNIA) },
      )
    }
    composable(Routes.INSIGNIA) {
      InsigniaWizard(
        onBack = { nav.popBackStack() },
        onLaunchDashboard = onLaunchDashboard,
        onLaunchSetup = onLaunchSetup,
      )
    }
    composable(Routes.GPU_DRIVER) {
      GpuDriverScreen(onBack = { nav.popBackStack() })
    }
    composable(Routes.MIGRATE_AGAIN) {
      MigrateScreen(onDone = { nav.popBackStack() })
    }
    composable(Routes.HDD) {
      HddScreen(onBack = { nav.popBackStack() })
    }
    composable(Routes.FILE_MANAGER) {
      FileManagerScreen(onBack = { nav.popBackStack() })
    }
    composable(Routes.CONTROLLERS) {
      ControllersScreen(onBack = { nav.popBackStack() }, onMap = { nav.navigate(Routes.mapping(it)) })
    }
    composable(Routes.MAPPING, arguments = listOf(navArgument("id") { type = NavType.IntType })) { entry ->
      ControllerMappingScreen(deviceId = entry.arguments?.getInt("id") ?: -1, onBack = { nav.popBackStack() })
    }
    composable(Routes.CONTROLS) {
      ControlsEditorScreen(onClose = { nav.popBackStack() })
    }
    composable(
      Routes.GAME,
      arguments = listOf(
        navArgument("key") { type = NavType.StringType; defaultValue = "" },
        navArgument("title") { type = NavType.StringType; defaultValue = "" },
      ),
    ) { entry ->
      GameSettingsScreen(
        gameKey = entry.arguments?.getString("key").orEmpty(),
        title = entry.arguments?.getString("title").orEmpty(),
        onBack = { nav.popBackStack() },
        onPlay = { pendingGame?.let(onLaunchGame) },
      )
    }
  }
    // Em paisagem a linha fica no pé da coluna de conteúdo, acima da
    // navegação do sistema; na própria tela Downloads ela é redundante.
    if (showMainTabs && landscape && currentRoute != Routes.DOWNLOADS) {
      DownloadRow(
        onOpenDownloads = { go(Routes.DOWNLOADS, "downloads") },
        modifier = Modifier.navigationBarsPadding(),
      )
    }
    }
  }
  }
  if (aboutDialog) {
    AlertDialog(
      onDismissRequest = { aboutDialog = false },
      title = { Text("Sobre o HakuX") },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          Row(verticalAlignment = Alignment.CenterVertically) {
            XboxSphere(size = 40.dp)
            Spacer(Modifier.width(12.dp))
            Column {
              Text("HakuX FSR", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
              Text("Emulador de Xbox Clássico", style = MaterialTheme.typography.bodySmall, color = Color(0xFF9AA5B1))
            }
          }
          Text("Build 420 SGSR2 · versão ${BuildConfig.VERSION_NAME}")
          Text("Reviva os clássicos. Com qualidade ainda maior.", color = HakuXGreen, fontWeight = FontWeight.Medium)
        }
      },
      confirmButton = { TextButton(onClick = { aboutDialog = false }) { Text("OK") } },
    )
  }
}

/** One item of the bluish bottom bar (portrait). */
private data class BottomNavItem(
  val label: String,
  val icon: ImageVector,
  val selected: Boolean,
  val onClick: () -> Unit,
)

/** One item of the bluish sidebar (landscape). */
private data class SidebarItem(
  val label: String,
  val icon: ImageVector,
  val selected: Boolean,
  val onClick: () -> Unit,
)

/**
 * Portrait bottom navigation: dark blue translucent, with a blue glow on
 * its top edge. Início, Meus Jogos, Loja, Ajustes — no settings gear on
 * the home header; configuration lives here.
 */
@Composable
private fun BluishBottomBar(items: List<BottomNavItem>) {
  // The bar sits ABOVE the Android system navigation buttons, never over
  // them: the app is edge-to-edge, so the system navigation-bar inset is
  // applied here (the Scaffold's bottomBar slot does not add it).
  Column(Modifier.fillMaxWidth().background(BluishNavBackground).navigationBarsPadding()) {
    Box(
      Modifier.fillMaxWidth().height(2.dp).background(
        Brush.horizontalGradient(
          listOf(Color.Transparent, BluishNavGlow, BluishNavGlow, Color.Transparent),
        ),
      ),
    )
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
      for (item in items) {
        val color = if (item.selected) HakuXGreen else Color(0xFF9AA5B1)
        Column(
          Modifier.weight(1f).clickable { item.onClick() }.padding(vertical = 4.dp),
          horizontalAlignment = Alignment.CenterHorizontally,
        ) {
          Icon(item.icon, contentDescription = item.label, tint = color)
          Text(item.label, fontSize = 11.sp, color = color, fontWeight = if (item.selected) FontWeight.Bold else FontWeight.Normal)
        }
      }
    }
  }
}

/**
 * Landscape sidebar: dark blue translucent, with a blue glow on its right
 * edge. The logo and the version sit at the top and bottom; the items in
 * between.
 */
@Composable
private fun BluishSidebar(
  selectedTab: String,
  currentRoute: String?,
  onLibrary: (LibraryFilter, String) -> Unit,
  onRoute: (String, String) -> Unit,
  onAbout: () -> Unit,
) {
  Column(
    Modifier.fillMaxHeight().width(208.dp).background(BluishNavBackground)
      .border(width = 1.dp, color = BluishNavBorder)
      .navigationBarsPadding()
      .padding(vertical = 12.dp),
  ) {
    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
      XboxSphere(size = 40.dp)
      Spacer(Modifier.width(10.dp))
      Column {
        Text("HakuX", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = Color.White)
        Text("Emulador de Xbox Clássico", fontSize = 10.sp, color = Color(0xFF9AA5B1))
      }
    }
    Spacer(Modifier.height(16.dp))
    val items = listOf(
      SidebarItem("Início", Icons.Filled.Home, selectedTab == "inicio" && currentRoute == Routes.LIBRARY) { onLibrary(LibraryFilter.ALL, "inicio") },
      SidebarItem("Meus Jogos", Icons.Filled.SportsEsports, selectedTab == "meus_jogos" && currentRoute == Routes.LIBRARY) { onLibrary(LibraryFilter.ALL, "meus_jogos") },
      SidebarItem("Explorador", Icons.Filled.Folder, selectedTab == "explorador" && currentRoute == Routes.FILE_MANAGER) { onRoute(Routes.FILE_MANAGER, "explorador") },
      SidebarItem("Favoritos", Icons.Filled.Star, selectedTab == "favoritos" && currentRoute == Routes.LIBRARY) { onLibrary(LibraryFilter.FAVORITES, "favoritos") },
      SidebarItem("Histórico", Icons.Filled.History, selectedTab == "historico" && currentRoute == Routes.LIBRARY) { onLibrary(LibraryFilter.HISTORY, "historico") },
      SidebarItem("Loja", Icons.Filled.ShoppingBag, currentRoute == Routes.STORE) { onRoute(Routes.STORE, "loja") },
      SidebarItem("Downloads", Icons.Filled.Refresh, currentRoute == Routes.DOWNLOADS) { onRoute(Routes.DOWNLOADS, "downloads") },
      SidebarItem("Configurações", Icons.Filled.Settings, currentRoute == Routes.SETTINGS) { onRoute(Routes.SETTINGS, "configuracoes") },
      SidebarItem("Sobre", Icons.Filled.Info, false, onAbout),
    )
    for (item in items) {
      val color = if (item.selected) HakuXGreen else Color(0xFFC7D0DB)
      Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp)
          .background(
            if (item.selected) BluishNavSelectedBackground else Color.Transparent,
            MaterialTheme.shapes.small,
          )
          .clickable { item.onClick() }
          .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Icon(item.icon, contentDescription = item.label, tint = color)
        Spacer(Modifier.width(12.dp))
        Text(item.label, color = color, fontWeight = if (item.selected) FontWeight.Bold else FontWeight.Normal)
      }
    }
    Spacer(Modifier.weight(1f))
    Text(
      "HakuX FSR · Build 420 SGSR2",
      fontSize = 10.sp,
      color = Color(0xFF7C8AA0),
      textAlign = TextAlign.Center,
      modifier = Modifier.fillMaxWidth(),
    )
  }
}
