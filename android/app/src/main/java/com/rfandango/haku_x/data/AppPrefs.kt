package com.rfandango.haku_x.data

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import com.rfandango.haku_x.NativeCoreActivity
import java.util.Locale

/**
 * The app's settings, in the shared preferences file the core's activity
 * reads too (x1box_prefs: the name predates the native core).
 */
class AppPrefs(context: Context) {
  private val sp = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)

  /**
   * The folders the library lists, in the order they were added (one line
   * each). Before there could be several, the one folder was
   * KEY_GAMES_FOLDER, which still holds the first.
   */
  var gamesFolders: List<Uri>
    get() {
      val list = sp.getString(KEY_GAMES_FOLDERS, null)
        ?: return listOfNotNull(sp.getString(KEY_GAMES_FOLDER, null)?.let(Uri::parse))
      return list.lines().filter { it.isNotBlank() }.map(Uri::parse)
    }
    set(value) = sp.edit {
      val folders = value.distinct()
      putString(KEY_GAMES_FOLDERS, folders.joinToString("\n"))
      putString(KEY_GAMES_FOLDER, folders.firstOrNull()?.toString())
    }

  /** The first games folder; setting it replaces the first (the setup's choice). */
  var gamesFolderUri: Uri?
    get() = gamesFolders.firstOrNull()
    set(value) {
      gamesFolders = listOfNotNull(value) + gamesFolders.drop(1)
    }

  /** Game keys (GameOverrides.gameKey) the user marked as favorites. */
  var favoriteGameKeys: Set<String>
    get() = sp.getString(KEY_FAVORITE_GAMES, null)
      ?.lines()?.filter { it.isNotBlank() }?.toSet() ?: emptySet()
    set(value) = sp.edit { putString(KEY_FAVORITE_GAMES, value.joinToString("\n")) }

  /** Game keys most recently launched, newest first (max 20). */
  var recentGameKeys: List<String>
    get() = sp.getString(KEY_RECENT_GAMES, null)
      ?.lines()?.filter { it.isNotBlank() } ?: emptyList()
    set(value) = sp.edit { putString(KEY_RECENT_GAMES, value.distinct().take(20).joinToString("\n")) }

  /** Prepend a game key to the recently played list. */
  fun recordRecentGame(key: String) {
    recentGameKeys = listOf(key) + recentGameKeys.filter { it != key }
  }

  /** SAF destination for per-game texture dumps. */
  var textureDumpFolderUri: Uri?
    get() = sp.getString(KEY_TEXTURE_DUMP_FOLDER, null)?.let(Uri::parse)
    set(value) = sp.edit { if (value == null) remove(KEY_TEXTURE_DUMP_FOLDER) else putString(KEY_TEXTURE_DUMP_FOLDER, value.toString()) }

  /** Texture dumping is opt-in; native capture is wired separately. */
  var textureDumpEnabled: Boolean
    get() = sp.getBoolean(KEY_TEXTURE_DUMP_ENABLED, false)
    set(value) = sp.edit { putBoolean(KEY_TEXTURE_DUMP_ENABLED, value) }

  /** Global custom PNG texture replacement switch and SAF source folder. */
  var customTexturesEnabled: Boolean
    get() = sp.getBoolean(KEY_CUSTOM_TEXTURES_ENABLED, false)
    set(value) = sp.edit { putBoolean(KEY_CUSTOM_TEXTURES_ENABLED, value) }

  var customTexturesFolderUri: Uri?
    get() = sp.getString(KEY_CUSTOM_TEXTURES_FOLDER, null)?.let(Uri::parse)
    set(value) = sp.edit { if (value == null) remove(KEY_CUSTOM_TEXTURES_FOLDER) else putString(KEY_CUSTOM_TEXTURES_FOLDER, value.toString()) }

  /** dds, png or both. */
  var textureDumpFormat: String
    get() = sp.getString(KEY_TEXTURE_DUMP_FORMAT, TEXTURE_DUMP_DDS)?.takeIf { it in TEXTURE_DUMP_FORMATS } ?: TEXTURE_DUMP_DDS
    set(value) = sp.edit { putString(KEY_TEXTURE_DUMP_FORMAT, value.takeIf { it in TEXTURE_DUMP_FORMATS } ?: TEXTURE_DUMP_DDS) }

  /** Destination chosen for games downloaded from the integrated store. */
  var downloadFolderUri: Uri?
    get() = sp.getString(KEY_DOWNLOAD_FOLDER, null)?.let(Uri::parse) ?: gamesFolderUri
    set(value) = sp.edit { if (value == null) remove(KEY_DOWNLOAD_FOLDER) else putString(KEY_DOWNLOAD_FOLDER, value.toString()) }

  var setupComplete: Boolean
    get() = sp.getBoolean(KEY_SETUP_COMPLETE, false)
    set(value) = sp.edit { putBoolean(KEY_SETUP_COMPLETE, value) }

  /** The previous release's data brought over, or declined (PreviousVersion): the migration screen ran. */
  var previousMigrated: Boolean
    get() = sp.getBoolean(KEY_PREVIOUS_MIGRATED, false)
    set(value) = sp.edit { putBoolean(KEY_PREVIOUS_MIGRATED, value) }

  /** Every frame presented at once, no vblank wait (read at game start). */
  var uncapped: Boolean
    get() = sp.getBoolean(NativeCoreActivity.PREF_UNCAP, false)
    set(value) = sp.edit { putBoolean(NativeCoreActivity.PREF_UNCAP, value) }

  /** Shaders compiled off the render thread, draws needing one skipped meanwhile (read at game start). */
  var asyncShaders: Boolean
    get() = sp.getBoolean(NativeCoreActivity.PREF_ASYNC_SHADERS, true)
    set(value) = sp.edit { putBoolean(NativeCoreActivity.PREF_ASYNC_SHADERS, value) }

  /** The game's cached shaders built before it starts (read at game start). */
  var prebuildShaders: Boolean
    get() = sp.getBoolean(NativeCoreActivity.PREF_PREBUILD_SHADERS, true)
    set(value) = sp.edit { putBoolean(NativeCoreActivity.PREF_PREBUILD_SHADERS, value) }

  /** Reads take a quarter of the console's drives' time, the game's other threads running meanwhile (read at game start). */
  var consoleTiming: Boolean
    get() = sp.getBoolean(KEY_CONSOLE_TIMING, true)
    set(value) = sp.edit { putBoolean(KEY_CONSOLE_TIMING, value) }

  var showFps: Boolean
    get() = sp.getBoolean(KEY_SHOW_FPS, true)
    set(value) = sp.edit { putBoolean(KEY_SHOW_FPS, value) }

  /** Send each game's rumble to connected physical controllers (including supported Bluetooth pads). */
  var controllerVibration: Boolean
    get() = sp.getBoolean(KEY_CONTROLLER_VIBRATION, true)
    set(value) = sp.edit { putBoolean(KEY_CONTROLLER_VIBRATION, value) }

  /** Automatically fetch and cache original Xbox box-front artwork for the game library. */
  var automatic3dCovers: Boolean
    get() = sp.getBoolean(KEY_AUTOMATIC_3D_COVERS, true)
    set(value) = sp.edit { putBoolean(KEY_AUTOMATIC_3D_COVERS, value) }

  /** User-selected library layout: grid, list or carousel. */
  var libraryViewMode: String
    get() = sp.getString(KEY_LIBRARY_VIEW_MODE, "grid")?.takeIf { it in setOf("grid", "list", "carousel") } ?: "grid"
    set(value) = sp.edit { putString(KEY_LIBRARY_VIEW_MODE, value.takeIf { it in setOf("grid", "list", "carousel") } ?: "grid") }

  /** User-selected size multiplier for game covers across grid, list and carousel. */
  var libraryCoverScale: Float
    get() = sp.getFloat(KEY_LIBRARY_COVER_SCALE, 1.0f).coerceIn(0.5f, 2.0f)
    set(value) = sp.edit { putFloat(KEY_LIBRARY_COVER_SCALE, value.coerceIn(0.5f, 2.0f)) }

  /** Public user-selected source for custom Xbox cover artwork. */
  var custom3dCoverSource: String
    get() = sp.getString(KEY_CUSTOM_3D_COVER_SOURCE, "") ?: ""
    set(value) = sp.edit { putString(KEY_CUSTOM_3D_COVER_SOURCE, value.trim()) }

  /** The library's note recommending a Turnip driver was shown (once: GpuDriverHelper.turnipRecommended). */
  var turnipNoteShown: Boolean
    get() = sp.getBoolean(KEY_TURNIP_NOTE, false)
    set(value) = sp.edit { putBoolean(KEY_TURNIP_NOTE, value) }

  /** The app's look: the phone's (light or dark as it is), light or dark (ui/theme AppTheme). */
  var theme: String
    get() = sp.getString(KEY_THEME, THEME_DARK) ?: THEME_DARK
    set(value) = sp.edit { putString(KEY_THEME, value) }

  /** Debug builds: the HLE GPU's stutter and hang monitor over the game (NativeCoreActivity). */
  var showHitches: Boolean
    get() = sp.getBoolean(NativeCoreActivity.PREF_SHOW_HITCHES, true)
    set(value) = sp.edit { putBoolean(NativeCoreActivity.PREF_SHOW_HITCHES, value) }

  /** The HLE GPU's render scale, 1-8x the title's resolution (read at game start). */
  var renderScale: Int
    get() = sp.getInt(NativeCoreActivity.PREF_SCALE, NativeCoreActivity.DEFAULT_SCALE).coerceIn(1, 8)
    set(value) { renderScaleHalfSteps = value.coerceIn(1, 8) * 2; sp.edit { putInt(NativeCoreActivity.PREF_SCALE, value.coerceIn(1, 8)) } }

  /**
   * Fixed-point render scale: 1 = 0.5x, 2 = 1x, ... 16 = 8x.
   * Existing installations migrate their whole-number setting without changing it.
   */
  var renderScaleHalfSteps: Int
    get() {
      if (sp.contains(KEY_RENDER_SCALE_HALF)) {
        return sp.getInt(KEY_RENDER_SCALE_HALF, 2).coerceIn(1, 16)
      }
      val migrated = sp.getInt(NativeCoreActivity.PREF_SCALE, NativeCoreActivity.DEFAULT_SCALE)
        .coerceIn(1, 8) * 2
      sp.edit { putInt(KEY_RENDER_SCALE_HALF, migrated) }
      return migrated
    }
    set(value) = sp.edit { putInt(KEY_RENDER_SCALE_HALF, value.coerceIn(1, 16)) }

  /** The picture's shape: auto, 4:3, 16:9 or stretch (read at game start). */
  var aspectRatio: String
    get() = sp.getString(NativeCoreActivity.PREF_ASPECT, NativeCoreActivity.ASPECT_AUTO) ?: NativeCoreActivity.ASPECT_AUTO
    set(value) = sp.edit { putString(NativeCoreActivity.PREF_ASPECT, value) }

  /** FXAA over each frame before it's scaled to the screen (read at game start). */
  var fxaa: Boolean
    get() = sp.getBoolean(NativeCoreActivity.PREF_FXAA, false)
    set(value) = sp.edit { putBoolean(NativeCoreActivity.PREF_FXAA, value) }

  /** Enable RCAS (FSR's Contrast Adaptive Sharpening), only when FSR is selected. */
  var cas: Boolean
    get() = sp.getBoolean(NativeCoreActivity.PREF_CAS, true)
    set(value) = sp.edit { putBoolean(NativeCoreActivity.PREF_CAS, value) }

  /** RCAS intensity, 0.0-2.0, higher = sharper (read at game start; the
   * native side inverts it to the shader's stops). Default 1.8 keeps the
   * previous default's strength. */
  var casSharpness: Float
    get() = sp.getFloat(NativeCoreActivity.PREF_CAS_SHARPNESS, 1.8f)
    set(value) = sp.edit { putFloat(NativeCoreActivity.PREF_CAS_SHARPNESS, value.coerceIn(0.0f, 2.0f)) }

  /** NVIDIA Image Scaling: independent compute upscaler (applied at next game start). */
  var nis: Boolean
    get() = sp.getBoolean(NativeCoreActivity.PREF_NIS, false)
    set(value) = sp.edit { putBoolean(NativeCoreActivity.PREF_NIS, value) }

  /** NIS SDK sharpness, 0-100 percent represented as 0.0-1.0. */
  var nisSharpness: Float
    get() = sp.getFloat(NativeCoreActivity.PREF_NIS_SHARPNESS, 0.5f).coerceIn(0.0f, 1.0f)
    set(value) = sp.edit { putFloat(NativeCoreActivity.PREF_NIS_SHARPNESS, value.coerceIn(0.0f, 1.0f)) }

  /** ReShade-style post-processing (color-only): master switch, read at game start and live in the quick menu. */
  var postfxEnabled: Boolean
    get() = sp.getBoolean(NativeCoreActivity.PREF_POSTFX, false)
    set(value) = sp.edit { putBoolean(NativeCoreActivity.PREF_POSTFX, value) }

  /** Bloom (bright-pass + blur + add), one pass. */
  var postfxBloom: Boolean
    get() = sp.getBoolean(NativeCoreActivity.PREF_POSTFX_BLOOM, false)
    set(value) = sp.edit { putBoolean(NativeCoreActivity.PREF_POSTFX_BLOOM, value) }

  /** Bloom threshold, 0.0-1.0. */
  var postfxBloomThreshold: Float
    get() = sp.getFloat(NativeCoreActivity.PREF_POSTFX_BLOOM_THRESHOLD, 0.75f).coerceIn(0.0f, 1.0f)
    set(value) = sp.edit { putFloat(NativeCoreActivity.PREF_POSTFX_BLOOM_THRESHOLD, value.coerceIn(0.0f, 1.0f)) }

  /** Bloom strength, 0.0-2.0. */
  var postfxBloomStrength: Float
    get() = sp.getFloat(NativeCoreActivity.PREF_POSTFX_BLOOM_STRENGTH, 0.6f).coerceIn(0.0f, 2.0f)
    set(value) = sp.edit { putFloat(NativeCoreActivity.PREF_POSTFX_BLOOM_STRENGTH, value.coerceIn(0.0f, 2.0f)) }

  /** Vibrance (saturation up where it is low). */
  var postfxVibrance: Boolean
    get() = sp.getBoolean(NativeCoreActivity.PREF_POSTFX_VIBRANCE, false)
    set(value) = sp.edit { putBoolean(NativeCoreActivity.PREF_POSTFX_VIBRANCE, value) }

  /** Vibrance strength, 0.0-2.0. */
  var postfxVibranceStrength: Float
    get() = sp.getFloat(NativeCoreActivity.PREF_POSTFX_VIBRANCE_STRENGTH, 0.5f).coerceIn(0.0f, 2.0f)
    set(value) = sp.edit { putFloat(NativeCoreActivity.PREF_POSTFX_VIBRANCE_STRENGTH, value.coerceIn(0.0f, 2.0f)) }

  /** Color grading (saturation, contrast, temperature) + vignette. */
  var postfxColor: Boolean
    get() = sp.getBoolean(NativeCoreActivity.PREF_POSTFX_COLOR, false)
    set(value) = sp.edit { putBoolean(NativeCoreActivity.PREF_POSTFX_COLOR, value) }

  /** Saturation, 0.0-2.0 (1.0 = as the game renders it). */
  var postfxSaturation: Float
    get() = sp.getFloat(NativeCoreActivity.PREF_POSTFX_SATURATION, 1.0f).coerceIn(0.0f, 2.0f)
    set(value) = sp.edit { putFloat(NativeCoreActivity.PREF_POSTFX_SATURATION, value.coerceIn(0.0f, 2.0f)) }

  /** Contrast, 0.0-2.0 (1.0 = as the game renders it). */
  var postfxContrast: Float
    get() = sp.getFloat(NativeCoreActivity.PREF_POSTFX_CONTRAST, 1.0f).coerceIn(0.0f, 2.0f)
    set(value) = sp.edit { putFloat(NativeCoreActivity.PREF_POSTFX_CONTRAST, value.coerceIn(0.0f, 2.0f)) }

  /** Temperature, -1.0 (cool) to 1.0 (warm). */
  var postfxTemperature: Float
    get() = sp.getFloat(NativeCoreActivity.PREF_POSTFX_TEMPERATURE, 0.0f).coerceIn(-1.0f, 1.0f)
    set(value) = sp.edit { putFloat(NativeCoreActivity.PREF_POSTFX_TEMPERATURE, value.coerceIn(-1.0f, 1.0f)) }

  /** Vignette (darkened corners), 0.0-1.0. */
  var postfxVignette: Float
    get() = sp.getFloat(NativeCoreActivity.PREF_POSTFX_VIGNETTE, 0.0f).coerceIn(0.0f, 1.0f)
    set(value) = sp.edit { putFloat(NativeCoreActivity.PREF_POSTFX_VIGNETTE, value.coerceIn(0.0f, 1.0f)) }

  /** The official ReShade shader packs were downloaded and installed
   * (ReshadeShaders.kt): the postfx effects are only offered once they are. */
  var reshadeShadersInstalled: Boolean
    get() = sp.getBoolean(KEY_RESHADE_SHADERS_INSTALLED, false)
    set(value) = sp.edit { putBoolean(KEY_RESHADE_SHADERS_INSTALLED, value) }

  /** How a picture smaller than the screen is scaled up: bilinear, SGSR or FSR. */
  var upscaleFilter: String
    get() = sp.getString(NativeCoreActivity.PREF_UPSCALE, NativeCoreActivity.UPSCALE_BILINEAR)
      ?: NativeCoreActivity.UPSCALE_BILINEAR
    set(value) = sp.edit { putString(NativeCoreActivity.PREF_UPSCALE, value) }

  /** Vulkan anisotropic texture filtering (applied when the next game starts). */
  var anisotropyEnabled: Boolean
    get() = sp.getBoolean(NativeCoreActivity.PREF_ANISO, true)
    set(value) = sp.edit { putBoolean(NativeCoreActivity.PREF_ANISO, value) }

  /** Requested anisotropy level: 1, 2, 4, 8 or 16 (clamped to GPU support). */
  var anisotropyLevel: Int
    get() = sp.getInt(NativeCoreActivity.PREF_ANISO_LEVEL, 16).coerceIn(1, 16)
    set(value) = sp.edit { putInt(NativeCoreActivity.PREF_ANISO_LEVEL, value.coerceIn(1, 16)) }

  /** Whether LSFG frame generation is passed to the native core on the next game start. */
  var lsfgEnabled: Boolean
    get() = sp.getBoolean(KEY_LSFG_ENABLED, true)
    set(value) = sp.edit { putBoolean(KEY_LSFG_ENABLED, value) }

  /** LSFG output multiplier selected on the setup screen. */
  var lsfgMultiplier: Int
    get() = sp.getInt(KEY_LSFG_MULTIPLIER, 2).coerceIn(2, 4)
    set(value) = sp.edit { putInt(KEY_LSFG_MULTIPLIER, value.coerceIn(2, 4)) }

  /** LSFG performance mode; true favors lower GPU cost. */
  var lsfgPerformanceMode: Boolean
    get() = sp.getBoolean(KEY_LSFG_PERFORMANCE, true)
    set(value) = sp.edit { putBoolean(KEY_LSFG_PERFORMANCE, value) }

  /** LSFG optical-flow scale, normalized to 25, 50, 75 or 100 percent. */
  var lsfgFlowScalePercent: Int
    get() = (((sp.getInt(KEY_LSFG_FLOW_SCALE, 100).coerceIn(25, 100) + 12) / 25) * 25).coerceIn(25, 100)
    set(value) = sp.edit { putInt(KEY_LSFG_FLOW_SCALE, (((value.coerceIn(25, 100) + 12) / 25) * 25).coerceIn(25, 100)) }

  /** LSFG shader source imported by the user; the executable DLL is never loaded. */
  var lsfgDllPath: String
    get() = sp.getString(KEY_LSFG_DLL_PATH, "") ?: ""
    set(value) = sp.edit { if (value.isBlank()) remove(KEY_LSFG_DLL_PATH) else putString(KEY_LSFG_DLL_PATH, value) }

  // The console's video settings, as its dashboard keeps them (EEPROM video
  // flags and the AV cable): games choose their display modes from these.

  /** normal (4:3), letterbox or widescreen. */
  var screenFormat: String
    get() = sp.getString(KEY_SCREEN_FORMAT, FORMAT_NORMAL) ?: FORMAT_NORMAL
    set(value) = sp.edit { putString(KEY_SCREEN_FORMAT, value) }

  var video480p: Boolean
    get() = sp.getBoolean(KEY_480P, true)
    set(value) = sp.edit { putBoolean(KEY_480P, value) }

  var video720p: Boolean
    get() = sp.getBoolean(KEY_720P, false)
    set(value) = sp.edit { putBoolean(KEY_720P, value) }

  var video1080i: Boolean
    get() = sp.getBoolean(KEY_1080I, false)
    set(value) = sp.edit { putBoolean(KEY_1080I, value) }

  /** PAL titles at 60 Hz where they offer it. */
  var pal60: Boolean
    get() = sp.getBoolean(KEY_PAL60, false)
    set(value) = sp.edit { putBoolean(KEY_PAL60, value) }

  /** The AV cable: hdtv (component: HD modes), standard (composite) or svideo. */
  var avPack: String
    get() = sp.getString(KEY_AV_PACK, AV_HDTV) ?: AV_HDTV
    set(value) = sp.edit { putString(KEY_AV_PACK, value) }

  /**
   * The console's network: off, lan (system link with consoles on this network), kai (XLink Kai) or
   * insignia (the Internet through NAT: Xbox Live via Insignia).
   */
  var networkMode: String
    get() = sp.getString(KEY_NETWORK, NET_OFF) ?: NET_OFF
    set(value) = sp.edit { putString(KEY_NETWORK, value) }

  /** LAN: consoles reached directly as well (another subnet, a VPN): "ip[:port], ...". */
  var lanPeers: String
    get() = sp.getString(KEY_LAN_PEERS, "") ?: ""
    set(value) = sp.edit { putString(KEY_LAN_PEERS, value) }

  /** XLink Kai: the engine's address on this network, "ip[:port]". */
  var kaiEngine: String
    get() = sp.getString(KEY_KAI_ENGINE, "") ?: ""
    set(value) = sp.edit { putString(KEY_KAI_ENGINE, value) }

  /** Insignia: the DNS server the console is given, "" Insignia's own (another: insigniaDNS on this network). */
  var insigniaDns: String
    get() = sp.getString(KEY_INSIGNIA_DNS, "") ?: ""
    set(value) = sp.edit { putString(KEY_INSIGNIA_DNS, value) }

  /** Insignia's setup wizard: the user said the Setup Assistant registered this console. */
  var insigniaRegistered: Boolean
    get() = sp.getBoolean(KEY_INSIGNIA_REGISTERED, false)
    set(value) = sp.edit { putBoolean(KEY_INSIGNIA_REGISTERED, value) }

  /** Insignia's setup wizard: the Setup Assistant ISO the user chose (a document URI), "" none. */
  var insigniaSetupUri: String
    get() = sp.getString(KEY_INSIGNIA_SETUP_URI, "") ?: ""
    set(value) = sp.edit { putString(KEY_INSIGNIA_SETUP_URI, value) }

  /** Insignia's setup wizard started the Setup Assistant or the dashboard: the app opens it again after. */
  var insigniaWizardResume: Boolean
    get() = sp.getBoolean(KEY_INSIGNIA_RESUME, false)
    set(value) = sp.edit { putBoolean(KEY_INSIGNIA_RESUME, value) }

  /** The console's language: auto (the phone's, where the Xbox has it) or one of XBOX_LANGUAGES. */
  var language: String
    get() = sp.getString(KEY_LANGUAGE, LANG_AUTO) ?: LANG_AUTO
    set(value) = sp.edit { putString(KEY_LANGUAGE, value) }

  /**
   * The console's clock: null, the phone's time; set by hand, its distance from the phone's (ms),
   * so that it runs on from what was set, as a console's does.
   */
  var clockOffset: Long?
    get() = if (sp.contains(KEY_CLOCK_OFFSET)) sp.getLong(KEY_CLOCK_OFFSET, 0L) else null
    set(value) = sp.edit { if (value == null) remove(KEY_CLOCK_OFFSET) else putLong(KEY_CLOCK_OFFSET, value) }

  /** The game about to run: NativeCoreActivity falls back to dvdUri. */
  fun rememberLaunch(uri: Uri, relativePath: String?, title: String?) {
    sp.edit(commit = true) {
      putString(KEY_DVD_URI, uri.toString())
      remove(KEY_DVD_PATH)
      putString("current_game_relative_path", relativePath)
      putString("current_game_title", title)
    }
  }

  /**
   * Startup housekeeping: the old core's BIOS, flash and disk image keys
   * (once its data is brought over: PreviousVersion reads them) and the cover
   * grid's go, and a last game or games folders whose access was revoked are
   * forgotten (with none left, the setup runs again).
   */
  fun dropStale(lastGameUsable: Boolean, usableFolders: List<Uri>) {
    val folders = gamesFolders
    if (usableFolders.size != folders.size) {
      gamesFolders = folders.filter { it in usableFolders }
    }
    val oldFiles = if (previousMigrated) listOf("mcpxUri", "mcpxPath", "flashUri", "flashPath", "hddUri", "hddPath") else emptyList()
    sp.edit {
      for (key in oldFiles + listOf("library_cover_grid", "library_box_art_lookup")) {
        remove(key)
      }
      if (!lastGameUsable) {
        remove(KEY_DVD_URI)
        remove(KEY_DVD_PATH)
      }
      if (usableFolders.isEmpty() && folders.isNotEmpty()) {
        remove(KEY_GAMES_FOLDER)
        remove(KEY_GAMES_FOLDERS)
        putBoolean(KEY_SETUP_COMPLETE, false)
      }
    }
  }

  val lastGameUri: Uri? get() = sp.getString(KEY_DVD_URI, null)?.let(Uri::parse)
  val lastGamePath: String? get() = sp.getString(KEY_DVD_PATH, null)

  companion object {
    const val NAME = "x1box_prefs"
    private const val KEY_GAMES_FOLDER = "gamesFolderUri"
    private const val KEY_GAMES_FOLDERS = "gamesFolders"
    private const val KEY_DOWNLOAD_FOLDER = "store_download_folder"
    private const val KEY_TEXTURE_DUMP_FOLDER = "texture_dump_folder_uri"
    private const val KEY_TEXTURE_DUMP_ENABLED = "texture_dump_enabled"
    private const val KEY_TEXTURE_DUMP_FORMAT = "texture_dump_format"
    private const val KEY_CUSTOM_TEXTURES_ENABLED = "custom_textures_enabled"
    private const val KEY_CUSTOM_TEXTURES_FOLDER = "custom_textures_folder_uri"
    const val TEXTURE_DUMP_DDS = "dds"
    const val TEXTURE_DUMP_PNG = "png"
    const val TEXTURE_DUMP_BOTH = "both"
    val TEXTURE_DUMP_FORMATS = setOf(TEXTURE_DUMP_DDS, TEXTURE_DUMP_PNG, TEXTURE_DUMP_BOTH)
    private const val KEY_SETUP_COMPLETE = "setup_complete"
    private const val KEY_PREVIOUS_MIGRATED = "previous_version_migrated"
    private const val KEY_SHOW_FPS = "show_fps"
    private const val KEY_CONTROLLER_VIBRATION = "controller_vibration_enabled"
    private const val KEY_AUTOMATIC_3D_COVERS = "automatic_3d_covers"
    private const val KEY_CUSTOM_3D_COVER_SOURCE = "custom_3d_cover_source"
    private const val KEY_LIBRARY_VIEW_MODE = "library_view_mode"
    private const val KEY_FAVORITE_GAMES = "favorite_games"
    private const val KEY_RECENT_GAMES = "recent_games"
    private const val KEY_LIBRARY_COVER_SCALE = "library_cover_scale"
    private const val KEY_RENDER_SCALE_HALF = "render_scale_half"
    private const val KEY_LSFG_DLL_PATH = "lsfg_dll_path"
    private const val KEY_RESHADE_SHADERS_INSTALLED = "reshade_shaders_installed"
    private const val KEY_LSFG_ENABLED = "lsfg_enabled"
    private const val KEY_LSFG_MULTIPLIER = "lsfg_multiplier"
    private const val KEY_LSFG_PERFORMANCE = "lsfg_performance"
    private const val KEY_LSFG_FLOW_SCALE = "lsfg_flow_scale"
    private const val KEY_CONSOLE_TIMING = "console_timing"
    private const val KEY_THEME = "app_theme"
    private const val KEY_TURNIP_NOTE = "turnip_note_shown"
    const val THEME_SYSTEM = "system"
    const val THEME_LIGHT = "light"
    const val THEME_DARK = "dark"
    private const val KEY_DVD_URI = "dvdUri"
    private const val KEY_DVD_PATH = "dvdPath"
    private const val KEY_SCREEN_FORMAT = "video_screen_format"
    private const val KEY_480P = "video_480p"
    private const val KEY_720P = "video_720p"
    private const val KEY_1080I = "video_1080i"
    private const val KEY_PAL60 = "video_pal60"
    private const val KEY_AV_PACK = "video_av_pack"
    const val FORMAT_NORMAL = "normal"
    const val FORMAT_LETTERBOX = "letterbox"
    const val FORMAT_WIDESCREEN = "widescreen"
    const val AV_HDTV = "hdtv"
    const val AV_STANDARD = "standard"
    const val AV_SVIDEO = "svideo"
    private const val KEY_NETWORK = "console_network"
    private const val KEY_LAN_PEERS = "network_lan_peers"
    private const val KEY_KAI_ENGINE = "network_kai_engine"
    private const val KEY_INSIGNIA_DNS = "network_insignia_dns"
    private const val KEY_INSIGNIA_REGISTERED = "insignia_registered"
    private const val KEY_INSIGNIA_SETUP_URI = "insignia_setup_uri"
    private const val KEY_INSIGNIA_RESUME = "insignia_wizard_resume"
    const val NET_OFF = "off"
    const val NET_LAN = "lan"
    const val NET_KAI = "kai"
    const val NET_INSIGNIA = "insignia"
    /** Insignia's DNS server (insignia.live/connect): the console's primary. */
    const val INSIGNIA_DNS = "46.101.64.175"
    private const val KEY_LANGUAGE = "console_language"
    const val LANG_AUTO = "auto"
    private const val KEY_CLOCK_OFFSET = "console_clock_offset"

    /** The Xbox's languages, in XC_LANGUAGE order (1 English ... 9 Portuguese). */
    val XBOX_LANGUAGES = listOf("en", "ja", "de", "fr", "es", "it", "ko", "zh", "pt")

    /** The EEPROM's video flags (XC_VIDEO_FLAGS) for these video settings. */
    fun videoFlags(format: String, p480: Boolean, p720: Boolean, i1080: Boolean, pal60: Boolean): Int {
      var f = 0
      when (format) {
        FORMAT_WIDESCREEN -> f = f or 0x00010000
        FORMAT_LETTERBOX -> f = f or 0x00100000
      }
      if (p720) f = f or 0x00020000
      if (i1080) f = f or 0x00040000
      if (p480) f = f or 0x00080000
      if (pal60) f = f or 0x00400000
      return f
    }

    /** The language auto stands for: the phone's, or English when the Xbox lacks it. */
    fun autoLanguage(): String =
      Locale.getDefault().language.takeIf { it in XBOX_LANGUAGES } ?: XBOX_LANGUAGES[0]

    /** The EEPROM's language (XC_LANGUAGE: 1 English ... 9 Portuguese) for a language setting. */
    fun xboxLanguage(language: String): Int {
      val code = if (language == LANG_AUTO) autoLanguage() else language
      return XBOX_LANGUAGES.indexOf(code).coerceAtLeast(0) + 1
    }
  }
}
