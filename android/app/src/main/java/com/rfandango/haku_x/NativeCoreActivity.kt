package com.rfandango.haku_x

import android.animation.ValueAnimator
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RelativeLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import androidx.documentfile.provider.DocumentFile
import com.rfandango.haku_x.data.AppPrefs
import com.rfandango.haku_x.data.CheatInfo
import com.rfandango.haku_x.data.Controllers
import com.rfandango.haku_x.data.GameOverrides
import com.rfandango.haku_x.data.Logs
import com.rfandango.haku_x.data.ModCatalog
import com.rfandango.haku_x.data.ModChoices
import com.rfandango.haku_x.data.ModRun
import com.rfandango.haku_x.data.Network
import com.rfandango.haku_x.data.PlayerSlot
import com.rfandango.haku_x.data.RunSettings
import com.rfandango.haku_x.data.SaveStateStore
import com.rfandango.haku_x.data.XboxDisc
import com.rfandango.haku_x.data.hdd.Dashboard
import com.rfandango.haku_x.input.PadRouter
import com.rfandango.haku_x.overlay.OverlayEditorBar
import com.rfandango.haku_x.ui.theme.AppTheme
import java.io.File
import java.util.TimeZone
import org.json.JSONObject
import org.libsdl.app.SDLActivity

/**
 * The QEMU-free core: libhakuxcore.so (FEX JIT, reimplemented kernel and
 * devices, the HLE GPU) on SDL3, in its own process. SDL_main gets the disc as
 * a descriptor opened here and the core's hard disk folder in app storage.
 * The on-screen controller feeds the core directly; physical gamepads come
 * through SDL3.
 */
class NativeCoreActivity : SDLActivity(), InputManager.InputDeviceListener {
  private var discArg = ""
  private var onScreenController: OnScreenController? = null
  private var fpsView: TextView? = null
  private var hitchView: TextView? = null
  private var nisView: TextView? = null
  private var lsfgView: TextView? = null
  private var texView: TextView? = null
  /* the settings' overlays, read as the game comes back (onResume) */
  private var fpsOn = false
  private var ramOn = false
  private var fsrOn = true
  private var nisOn = true
  private var casOn = true
  private var gpuOn = true
  private var lsfgOverlayOn = true
  private var customTexOn = true
  /* Transient "N texturas personalizadas carregadas" toast: the count the
   * last poll saw, and the count already toasted for (0: none yet). */
  private var customTexLastSeen = 0
  private var customTexToastedFor = 0
  private var hitchesOn = false
  private val fpsHandler = Handler(Looper.getMainLooper())
  /** The overlays' redraws and the game's GPU work (the controls' and the lines below). */
  private val overlayPacer = OverlayPacer({ nativeGpuBusyMs() }, { nativeGpuGap() })
  /** The FPS and stutter lines' update waiting on overlayPacer since (uptime ms), 0: none. */
  private var linesWantedSince = 0L
  private val fpsRunnable = object : Runnable {
    override fun run() {
      if (linesWantedSince == 0L) {
        linesWantedSince = SystemClock.uptimeMillis()
      }
      if (!overlayPacer.mayDraw(linesWantedSince)) {
        fpsHandler.postDelayed(this, LINES_RETRY_MS)
        return
      }
      linesWantedSince = 0L
      val s = nativeGetFrameStats()
      val metrics = mutableListOf<String>()
      if (fpsOn && s != null && s.size >= 3) {
        var fpsText = "FPS: %.0f | %.1fms médio / %.1fms último".format(java.util.Locale.US, s[0], s[1], s[2])
        if (s[1] > 0f && s[2] > 2f * s[1]) fpsText += " *"
        metrics += fpsText
      }
      if (ramOn) {
        val memory = ActivityManager.MemoryInfo()
        (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memory)
        val usedMb = (memory.totalMem - memory.availMem).coerceAtLeast(0L) / (1024f * 1024f)
        val totalMb = memory.totalMem / (1024f * 1024f)
        metrics += "RAM: %.0f / %.0f MB".format(java.util.Locale.US, usedMb, totalMb)
      }
      fpsView?.let { v ->
        v.text = metrics.joinToString("   |   ")
        v.setTextColor(Color.rgb(16, 124, 16))
      }
      lsfgView?.let { v ->
        val prefs = AppPrefs(this@NativeCoreActivity)
        val available = prefs.lsfgDllPath.isNotBlank() && File(prefs.lsfgDllPath).isFile
        val lsfgStats = if (prefs.lsfgEnabled && available) nativeGetLsfgStats() else null
        v.text = if (prefs.lsfgEnabled && available) {
          if (lsfgStats != null && lsfgStats.size >= 2 && lsfgStats[0] > 0f && lsfgStats[1] > 0f) {
            "LSFG: ATIVADO • ${prefs.lsfgMultiplier}×\nENTRADA: ${lsfgStats[0].toInt()} FPS • SAÍDA: ${lsfgStats[1].toInt()} FPS"
          } else {
            "LSFG: ATIVADO • ${prefs.lsfgMultiplier}×\nENTRADA: -- FPS • SAÍDA: -- FPS"
          }
        } else if (prefs.lsfgEnabled) {
          "LSFG: ATIVADO • DLL AUSENTE"
        } else {
          "LSFG: DESATIVADO"
        }
        v.setTextColor(Color.rgb(16, 124, 16))
      }
      nisView?.let { v ->
        val n = nativeGetNisStatus()
        if (n != null && n.size >= 14) {
          val reason = when (n[3]) { 1 -> "recursos/pipeline"; 2 -> "dimensões"; 3 -> "imagem de saída"; 4 -> "configuração"; 5 -> "escala fora de 0,5–1,0"; else -> "nenhum" }
          val path = when (n[8]) {
            8 -> "FSR 1.0 (sem EASU necessário)"
            7 -> "FSR 1.0 (RCAS)"
            6 -> "FSR 1.0 (EASU + RCAS)"
            5 -> "FSR 1.0 (EASU)"
            4 -> "não aplicado"
            3 -> "NIS"
            2 -> "SGSR"
            1 -> "redução"
            else -> "Bilinear"
          }
          val nisState = if (n[1] == 1) {
            if (n[2] == 1) { if (n[8] == 4) "ON (apenas nitidez aplicada)" else "ON (executado)" } else "ON (não executado)"
          } else "OFF"
          val casState = when {
            n[9] == 0 -> "OFF"
            n[11] == 1 -> "ON / RCAS aplicado"
            else -> "ON / RCAS não aplicado"
          }
          /* n[10] is the native RCAS sharpness in stops x100; the slider
           * stores intensity (higher = sharper), so show that instead. */
          val sharpness = "%.2f".format(java.util.Locale.US, 2.0 - n[10] / 100.0)
          val status = mutableListOf<String>()
          if (fsrOn) status += if (path.startsWith("FSR")) "FILTRO: $path • ${n[12]}x${n[13]}" else "FILTRO: $path"
          if (nisOn) status += if (n[1] == 1) "NIS: $nisState • ${n[4]}x${n[5]} → ${n[6]}x${n[7]}" else "NIS: OFF"
          if (casOn) status += "CAS: $casState • nitidez $sharpness"
          if (gpuOn) status += "GPU: ${if (n[0] == 1) "OK" else "INDISPONÍVEL"} • motivo: $reason"
          v.text = status.joinToString("\n")
        } else {
          v.text = ""
        }
        v.setTextColor(Color.rgb(16, 124, 16))
      }
      texView?.let { v ->
        val t = nativeGetCustomTexStats()
        val count = if (t != null && t.size >= 1) t[0].toInt() else 0
        v.text = getString(R.string.custom_tex_counter, count)
        v.setTextColor(Color.rgb(16, 124, 16))
        /* Transient message: once the count settles (same value on two
         * consecutive polls), show it once for that count. The fixed
         * counter above keeps showing; the toast does not repeat. */
        if (count > 0 && count == customTexLastSeen && count != customTexToastedFor) {
          customTexToastedFor = count
          Toast.makeText(this@NativeCoreActivity, getString(R.string.custom_tex_loaded, count), Toast.LENGTH_LONG).show()
        }
        if (count == 0) customTexToastedFor = 0
        customTexLastSeen = count
      }
      hitchView?.takeIf { hitchesOn }?.let { v ->
        v.setTextColor(Color.rgb(16, 124, 16))
        val hitches = nativeGetHleHitches()
        if (hitches.isNotEmpty()) {
          v.text = hitches
          if (v.visibility != View.VISIBLE) v.visibility = View.VISIBLE
        } else if (v.visibility != View.GONE) {
          v.visibility = View.GONE
        }
      }
      fpsHandler.postDelayed(this, FPS_INTERVAL_MS)
    }
  }

  /* A game that can't run here: the GPU driver lacks what the HLE GPU needs,
   * or the HLE GPU does not support the game. Say which and go back, instead
   * of a black screen. */
  private var fatalShown = false
  private val fatalRunnable = object : Runnable {
    override fun run() {
      val why = nativeGetFatal()
      if (why != null && !fatalShown) {
        fatalShown = true
        val kind = nativeGetFatalKind()
        val driver = kind == FATAL_DRIVER
        /* another driver can be chosen on Adreno and Mali (elsewhere the
         * system's); the advice that names Turnip is Adreno's alone */
        val custom = GpuDriverHelper.supportsCustomDriverLoading()
        val turnip = GpuDriverHelper.isAdreno()
        AlertDialog.Builder(this@NativeCoreActivity)
          .setTitle(
            when (kind) {
              FATAL_DRIVER -> R.string.native_fatal_title
              FATAL_STATE -> R.string.state_load_failed_title
              FATAL_GPU_LOST -> R.string.native_gpu_lost_title
              FATAL_BOOT -> R.string.native_boot_failed_title
              else -> R.string.native_incompatible_title
            }
          )
          .setMessage(
            when {
              driver -> getString(if (turnip) R.string.native_fatal_gpu else R.string.native_fatal_gpu_system, why)
              kind == FATAL_STATE -> why
              kind == FATAL_GPU_LOST ->
                getString(if (custom) R.string.native_gpu_lost else R.string.native_gpu_lost_system, why)
              kind == FATAL_BOOT -> getString(R.string.native_boot_failed, why)
              else -> getString(R.string.native_incompatible)
            }
          )
          .setCancelable(false)
          .setPositiveButton(android.R.string.ok) { _, _ -> exitGame() }
          .show()
        return
      }
      /* The title quick-rebooted into another of its XBEs (XLaunchNewImage:
       * Morrowind's New Game starts morrowind.xbe): the core lives for one
       * run, so it starts again in a new process with "relaunch". */
      if (nativeGetRelaunch()) {
        relaunchCore()
        return
      }
      /* The title left (to the dashboard, a reboot, a shutdown): the game
       * closes, as on a console. */
      if (nativeGetQuit()) {
        Log.i(TAG, "the title left: closing the game")
        exitGame()
        return
      }
      nativeTakeTwinConsole()?.let(::showTwinConsole)
      fpsHandler.postDelayed(this, FPS_INTERVAL_MS)
    }
  }

  /**
   * Another console on the network has this one's identity (the app's hard
   * disk copied from one device to the other: the same serial number and MAC
   * address), and neither sees the other's system link games. Said once a
   * run, with the way out: a new identity for this console (its HD key kept,
   * so its saves stay valid), from the game's start, at once.
   */
  private var twinShown = false

  private fun showTwinConsole(address: String) {
    if (twinShown) return
    twinShown = true
    Log.i(TAG, "network: the console at $address has this one's identity")
    showMenuDialog(
      AlertDialog.Builder(this)
        .setTitle(R.string.network_twin_title)
        .setMessage(getString(R.string.network_twin_message, address))
        .setPositiveButton(R.string.network_twin_renew) { _, _ -> renewIdentity() }
        .setNegativeButton(R.string.network_twin_later, null)
    )
  }

  /** The core gives the console a new identity as it next loads the EEPROM (native/kernel/ex.c eeprom_renew). */
  private fun renewIdentity() {
    val marker = File(hddDir(), "eeprom.renew")
    if (runCatching { marker.writeText("") }.isFailure) {
      Toast.makeText(this, R.string.network_twin_failed, Toast.LENGTH_LONG).show()
      return
    }
    Log.i(TAG, "network: a new identity asked; the game starts again")
    restartGame()
  }

  /** The emulated hard disk's folder (the core's <hdd>). */
  private fun hddDir() = File(filesDir, "native/hdd")

  /** The game from its start again, in a new core process (RelaunchActivity, no frame held). */
  private fun restartGame() {
    if (relaunchStarted) return
    relaunchStarted = true
    RelaunchActivity.heldFrame(this).delete()
    startActivity(
      Intent(this, RelaunchActivity::class.java)
        .putExtra(EXTRA_DVD_URI, discUri?.toString() ?: intent.getStringExtra(EXTRA_DVD_URI))
        .putExtra(EXTRA_RESTART, true)
        .putExtra(
          LauncherActivity.EXTRA_LAUNCHED_EXTERNALLY,
          intent.getBooleanExtra(LauncherActivity.EXTRA_LAUNCHED_EXTERNALLY, false),
        )
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
      RelaunchActivity.noTransition(this).toBundle(),
    )
    finish()
    RelaunchActivity.noCloseTransition(this)
    android.os.Process.killProcess(android.os.Process.myPid())
  }

  override fun getLibraries(): Array<String> = arrayOf("SDL3", "hakuxcore")

  override fun getArguments(): Array<String> {
    val args = mutableListOf(discArg, hddDir().absolutePath)
    /* the dashboard: C:\xboxdash.xbe with no disc (discArg "none") */
    if (dashboard) args += "dash"
    val state = intent.getStringExtra(EXTRA_LOADSTATE)
    if (state != null) {
      args += "loadstate=$state"
    } else if (intent.getBooleanExtra(EXTRA_RELAUNCH, false)) {
      args += "relaunch"
    }
    runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()?.let {
      args += "version=$it"
    }
    /* The app's settings, under this game's overrides. */
    val prefs = AppPrefs(this)
    val settings = RunSettings(prefs, gameOverrides())
    /* Import only the selected custom PNG source (global or per-game): native fopen()
     * cannot read SAF content:// URIs. The per-game folder wins in RunSettings. */
    if (settings.customTexturesEnabled) {
      settings.customTexturesFolderUri?.let { folder ->
        runCatching {
          val sourceUri = Uri.parse(folder)
          val source = DocumentFile.fromTreeUri(this, sourceUri)
            ?: throw IllegalStateException("A pasta PNG selecionada não está mais disponível. Selecione-a novamente.")
          if (!source.exists() || !source.isDirectory) {
            throw IllegalStateException("A pasta PNG foi movida ou renomeada. Selecione o novo diretório nas configurações.")
          }
          val target = File(filesDir, "custom-textures/${gameKey()}")
          /* SAF folders can contain one or more nested directories. The old
           * top-level-only scan silently imported zero PNGs in that layout. */
          target.deleteRecursively()
          if (!target.mkdirs() && !target.isDirectory) {
            throw IllegalStateException("Não foi possível preparar a pasta interna de texturas.")
          }
          val documents = mutableListOf<DocumentFile>()
          val visited = mutableSetOf<String>()
          fun collectPngs(directory: DocumentFile, depth: Int) {
            if (depth > 32 || !visited.add(directory.uri.toString())) return
            directory.listFiles().forEach { child ->
              when {
                child.isDirectory -> collectPngs(child, depth + 1)
                child.isFile && (child.name?.endsWith(".png", true) == true ||
                  child.name?.equals("texture_aliases.txt", true) == true ||
                  child.name?.equals("texture_hashes.txt", true) == true) -> documents += child
              }
            }
          }
          collectPngs(source, 0)
          var importedPngs = 0
          var importedBytes = 0L
          var importFailed = false
          val importedNames = mutableListOf<String>()
          val outputNames = mutableSetOf<String>()
          documents.forEach { document ->
            val name = document.name ?: throw IllegalStateException("Um arquivo PNG selecionado não possui nome.")
            if (!outputNames.add(name.lowercase(java.util.Locale.ROOT))) {
              importFailed = true
              Log.e(TAG, "CUSTOMTEX_IMPORT duplicate filename=$name; refusing to overwrite another texture")
            } else {
              val input = contentResolver.openInputStream(document.uri)
                ?: throw IllegalStateException("Não foi possível ler $name da pasta selecionada.")
              var copied = 0L
              input.use { stream ->
                File(target, name).outputStream().use { output ->
                  val buffer = ByteArray(64 * 1024)
                  while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    copied += count
                  }
                }
              }
              if (name.endsWith(".png", true)) {
                if (copied <= 0L) importFailed = true
                else {
                  importedPngs++
                  importedBytes += copied
                  if (importedNames.size < 24) importedNames += name
                }
              }
            }
          }
          val mirrorPngs = target.listFiles()?.count { it.isFile && it.extension.equals("png", true) } ?: 0
          Log.i(TAG, "CUSTOMTEX_IMPORT source=$sourceUri scanned=${visited.size} selected=${documents.size} imported=$importedPngs mirror=$mirrorPngs bytes=$importedBytes dir=${target.absolutePath}")
          importedNames.forEach { Log.i(TAG, "CUSTOMTEX_FILE $it") }
          if (!importFailed && importedPngs > 0 && mirrorPngs == importedPngs && importedBytes > 0L) {
            args += "customtex_dir=${target.absolutePath}"
            Log.i(TAG, "CUSTOMTEX_ARG added=${target.absolutePath}")
          } else {
            Log.e(TAG, "CUSTOMTEX_IMPORT invalid mirror: imported=$importedPngs mirror=$mirrorPngs bytes=$importedBytes failed=$importFailed source=$sourceUri")
          }
        }.onFailure { Log.e(TAG, "custom PNG texture import failed; reselect the current folder in settings", it) }
      } ?: Log.w(TAG, "custom PNG textures enabled but no source folder is configured")
    }
    /* Native capture is opt-in globally, with a per-game override. */
    if (settings.textureDumpEnabled) {
      val dumpDir = File(filesDir, "texture-dumps/${gameKey()}").apply { mkdirs() }
      args += "texdump_dir=${dumpDir.absolutePath}"
      args += "texdump_format=${prefs.textureDumpFormat}"
    }
    /* Every frame presented at once, no vblank wait: on by default. */
    if (settings.uncapped) {
      args += "uncap"
    }
    /* The HLE GPU's fixed-point render scale: 1..16 means 0.5x..8x. */
    args += "scale2=${settings.renderScaleHalfSteps}"
    /* The picture's shape: auto (the game's), 4:3, 16:9 or stretch. */
    args += "aspect=${settings.aspectRatio}"
    /* Anti-aliasing: FXAA over each frame, and how a picture smaller than
     * the screen is scaled up (a larger one is averaged down). */
    args += "fxaa=${if (settings.fxaa) 1 else 0}"
    args += "upscale=${settings.upscaleFilter}"
    args += "cas=${if (settings.cas) 1 else 0}"
    args += "cas_sharpness=${settings.casSharpness}"
    args += "nis=${if (settings.nis) 1 else 0}"
    args += "nis_sharpness=${settings.nisSharpness}"
    /* ReShade-style post-processing (color-only): the effects run in the
     * present stage; the shader packs are installed by the app itself
     * (ReshadeShaders.kt), the user never picks a file. */
    args += "postfx_enabled=${if (settings.postfxEnabled) 1 else 0}"
    args += "postfx_bloom=${if (settings.postfxBloom) 1 else 0}"
    args += "postfx_bloom_threshold=${settings.postfxBloomThreshold}"
    args += "postfx_bloom_strength=${settings.postfxBloomStrength}"
    args += "postfx_vibrance=${if (settings.postfxVibrance) 1 else 0}"
    args += "postfx_vibrance_strength=${settings.postfxVibranceStrength}"
    args += "postfx_color=${if (settings.postfxColor) 1 else 0}"
    args += "postfx_saturation=${settings.postfxSaturation}"
    args += "postfx_contrast=${settings.postfxContrast}"
    args += "postfx_temperature=${settings.postfxTemperature}"
    args += "postfx_vignette=${settings.postfxVignette}"
    /* ReShade FX runtime: the folder holding the downloaded shader packs
     * (the runtime is created from it when the swapchain is created). */
    args += "reshade_dir=${ReshadeShaders.dir(this).absolutePath}"
    /* LSFG shader resources are read from the user's private app-storage copy.
     * The DLL itself is never loaded as executable code. */
    val lsfgPrefs = AppPrefs(this)
    if (lsfgPrefs.lsfgEnabled && lsfgPrefs.lsfgDllPath.isNotBlank()) {
      args += "lsfg_dll=${lsfgPrefs.lsfgDllPath}"
      args += "lsfg_multiplier=${lsfgPrefs.lsfgMultiplier}"
      args += "lsfg_performance=${if (lsfgPrefs.lsfgPerformanceMode) 1 else 0}"
      args += "lsfg_flow_scale=${lsfgPrefs.lsfgFlowScalePercent}"
    }
    args += "aniso=${if (AppPrefs(this).anisotropyEnabled) 1 else 0}"
    args += "aniso_level=${AppPrefs(this).anisotropyLevel}"
    /* The console's video settings (widescreen, 480p/720p/1080i, the cable)
     * and its language. */
    args += "video=%x".format(settings.videoFlags())
    args += "avpack=${settings.avPack}"
    args += "lang=${settings.xboxLanguage()}"
    /* The console's clock (the phone's time, or as set in the settings) and
     * the phone's time zone. */
    AppPrefs(this).clockOffset?.let { args += "clock=$it" }
    args += "tz=${TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60_000}"
    /* Shaders compiled off the render thread (draws needing one skipped
     * meanwhile), and the ones cached built before the game starts. */
    args += "asyncpipe=${if (settings.asyncShaders) 1 else 0}"
    args += "prebuild=${if (settings.prebuildShaders) 1 else 0}"
    /* Reads take a quarter of the console's drives' time, their thread
     * waiting (the game's other threads run meanwhile, as on the console). */
    args += "devtime=${if (settings.consoleTiming) 1 else 0}"
    /* The console's network (native/net): system link with the consoles on
     * this network (their broadcasts reach it under the multicast lock), or
     * through an XLink Kai engine; the Internet through NAT, Insignia's DNS
     * server given by DHCP (Xbox Live); off, no cable. */
    when (prefs.networkMode) {
      AppPrefs.NET_LAN -> {
        args += "net=lan"
        Network.broadcastAddress(this)?.let { args += "lanbcast=$it" }
        prefs.lanPeers.replace(" ", "").takeIf { it.isNotEmpty() }?.let { args += "lanpeers=$it" }
      }
      AppPrefs.NET_KAI -> prefs.kaiEngine.trim().takeIf { it.isNotEmpty() }?.let {
        args += "net=kai"
        args += "kai=$it"
      }
      AppPrefs.NET_INSIGNIA -> {
        args += "net=nat"
        args += "dns=${prefs.insigniaDns.trim().ifEmpty { AppPrefs.INSIGNIA_DNS }}"
      }
    }
    /* The game's mods (their files and XBE patches) and cheats (mods/):
     * the manifest the core reads as the disc opens. */
    modsArg()?.let { args += it }
    /* The players with a controller plugged in at boot: player 1 and those a
     * connected controller plays as (later ones: syncPads). */
    plugged = Controllers.load(this).padMask(Controllers.connected())
    args += "pads=%x".format(plugged)
    /* The custom Vulkan driver installed in the settings (Turnip), loaded
     * by the core through adrenotools; none: the system driver. */
    GpuDriverHelper.init(this)
    val driverLib = GpuDriverHelper.getInstalledDriverLibrary()
    if (!driverLib.isNullOrEmpty() && GpuDriverHelper.supportsCustomDriverLoading()) {
      args += "vkdriver=${GpuDriverHelper.driverInstallDir}|$driverLib|${GpuDriverHelper.hookLibDir}"
    }
    return args.toTypedArray()
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    /* the in-game menus (framework dialogs) light or dark, as the app's theme is */
    setTheme(R.style.Theme_HakuX_Game_Dark)
    discArg = openDisc()
    Logs.startGame(this, gameName(), when {
      intent.getBooleanExtra(EXTRA_RELAUNCH, false) -> "relaunched into another XBE"
      intent.hasExtra(EXTRA_LOADSTATE) -> "loading a savestate"
      else -> "started"
    })
    super.onCreate(savedInstanceState)
    if (AppPrefs(this).networkMode == AppPrefs.NET_LAN) {
      multicastLock = Network.multicastLock(this)
    }
    setupOnScreenController()
    setupFpsOverlay()
    setupShaderBuildLine()
    if (intent.getBooleanExtra(EXTRA_RELAUNCH, false) || intent.hasExtra(EXTRA_LOADSTATE)) {
      showHeldFrame(intent.getStringExtra(EXTRA_LOADSTATE))
    }
    router = PadRouter(
      this,
      send = { p, o -> nativeSetPad(p, o.buttons, o.packedAnalog(), o.lx, o.ly, o.rx, o.ry) },
      rumbleOf = { p -> nativeGetRumble(p) },
      vibrationEnabled = { AppPrefs(this).controllerVibration },
    ).also { it.reassign() }
    (getSystemService(Context.INPUT_SERVICE) as InputManager).registerInputDeviceListener(this, null)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { onBack() }
    }
  }

  /**
   * The emulation stops while the activity is paused (the device suspends,
   * another app in front) or the menu is open, and goes on where it stopped
   * when neither is (nativeSetPaused).
   */
  private var activityPaused = false
  /** Menu dialogs currently open: the emulation stops while one is open. A
   * set, not a counter: if a dialog's window goes away without its dismiss
   * listener firing, the stale entry is pruned in onResume instead of
   * holding the game paused forever (the 23:04:24 freeze: paused, and no
   * resume was ever requested). */
  private val menuDialogs = mutableSetOf<AlertDialog>()
  private var nativePaused: Boolean? = null

  private fun syncPause() {
    val want = activityPaused || menuDialogs.isNotEmpty()
    if (nativePaused != want) {
      nativePaused = want
      nativeSetPaused(want)
    }
  }

  /**
   * A dialog of the menu (the menu, Controllers, a player's controller): the
   * emulation stops while one is open. The next one opens before the one
   * chosen from closes, so the game stays stopped from one to the next.
   */
  private fun showMenuDialog(
    b: AlertDialog.Builder,
    beforeShow: ((AlertDialog) -> Unit)? = null,
    /** Translucent like the quick menu's panels (the game shows faintly through): the window itself is transparent and the content view carries the panel background. */
    translucent: Boolean = false,
  ): AlertDialog {
    val dialog = b.create()
    dialog.setOnDismissListener {
      menuDialogs.remove(dialog)
      syncPause()
    }
    menuDialogs.add(dialog)
    syncPause()
    // Configure the dialog window before show() attaches its decor hierarchy.
    // ComposeView's WindowRecomposer walks up to this root to find LifecycleOwner.
    beforeShow?.invoke(dialog)
    dialog.show()
    if (translucent) {
      dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
      dialog.window?.attributes = dialog.window?.attributes?.apply { dimAmount = 0.35f }
    } else {
      dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
        setColor(Color.rgb(15, 18, 16))
        cornerRadius = dp(18).toFloat()
        setStroke(dp(1), Color.rgb(48, 112, 58))
      })
    }
    val alertTitleId = resources.getIdentifier("alertTitle", "id", "android")
    if (alertTitleId != 0) dialog.findViewById<TextView>(alertTitleId)?.setTextColor(Color.WHITE)
    dialog.findViewById<TextView>(android.R.id.message)?.setTextColor(Color.rgb(190, 200, 192))
    if (!translucent) dialog.listView?.setBackgroundColor(Color.rgb(4, 9, 6))
    listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)
      .forEach { which -> dialog.getButton(which)?.setTextColor(Color.rgb(57, 255, 20)) }
    return dialog
  }

  /** Savestates (push-buffer mode): the menu's Save state and Load state. */
  private val saveStates by lazy {
    SaveStates(
      this,
      gameKey(),
      discUri?.toString() ?: intent.getStringExtra(EXTRA_DVD_URI),
      ::showMenuDialog,
      ::captureFrame,
      showSlotsDialog = { b -> showMenuDialog(b, translucent = true) },
    )
  }

  /** debug: debug.hakux.state=save:<slot> / load:<slot>, as the menu's (scripted runs). */
  private val stateRequestRunnable = object : Runnable {
    override fun run() {
      nativeTakeStateRequest()?.let { req ->
        val slot = req.substringAfter(':').toIntOrNull()
        if (slot != null && slot in 1..SaveStateStore.SLOTS && nativeStatesAvailable()) {
          when (req.substringBefore(':')) {
            "save" -> saveStates.save(slot)
            "load" -> if (saveStates.state(slot).exists()) saveStates.load(slot)
          }
        }
      }
      fpsHandler.postDelayed(this, STATE_POLL_MS)
    }
  }

  /** The frame on screen, copied from the game's surface (null: it couldn't be). */
  private fun captureFrame(done: (Bitmap?) -> Unit) {
    val surface = mSurface
    if (surface == null || surface.width <= 0 || surface.height <= 0) {
      done(null)
      return
    }
    val frame = Bitmap.createBitmap(surface.width, surface.height, Bitmap.Config.ARGB_8888)
    try {
      PixelCopy.request(surface, frame, { result -> done(if (result == PixelCopy.SUCCESS) frame else null) }, fpsHandler)
    } catch (e: IllegalArgumentException) {
      done(null)
    }
  }

  /** Starts the core again into the savestate at path (SaveStates' Load state). */
  fun restartInto(path: String) {
    if (relaunchStarted) return
    relaunchStarted = true
    Log.i(TAG, "savestate: starting the core again into $path")
    val uri = discUri?.toString() ?: intent.getStringExtra(EXTRA_DVD_URI)
    startActivity(
      Intent(this, RelaunchActivity::class.java)
        .putExtra(EXTRA_DVD_URI, uri)
        .putExtra(EXTRA_LOADSTATE, path)
        .putExtra(
          LauncherActivity.EXTRA_LAUNCHED_EXTERNALLY,
          intent.getBooleanExtra(LauncherActivity.EXTRA_LAUNCHED_EXTERNALLY, false),
        )
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
      RelaunchActivity.noTransition(this).toBundle(),
    )
    finish()
    RelaunchActivity.noCloseTransition(this)
    android.os.Process.killProcess(android.os.Process.myPid())
  }

  override fun onResume() {
    super.onResume()
    activityPaused = false
    /* A dialog whose window went away without its dismiss listener firing
     * must not hold the game paused: drop entries that are not showing,
     * then resume if none is open. */
    menuDialogs.removeAll { !it.isShowing }
    syncPause() /* where it stopped (onPause), unless the menu is open */
    hideSystemBars()
    val prefs = getSharedPreferences("x1box_prefs", Context.MODE_PRIVATE)
    reloadOverlayPreferences()
    hitchesOn = BuildConfig.DEBUG && prefs.getBoolean(PREF_SHOW_HITCHES, true)
    if (!hitchesOn) hitchView?.visibility = View.GONE
    fpsHandler.removeCallbacks(fpsRunnable)
    if (fpsOn || ramOn || fsrOn || nisOn || casOn || gpuOn || lsfgOverlayOn || hitchesOn || BuildConfig.DEBUG) {
      fpsHandler.postDelayed(fpsRunnable, FPS_INTERVAL_MS)
    }
    fpsHandler.removeCallbacks(fatalRunnable)
    if (!fatalShown) {
      fpsHandler.postDelayed(fatalRunnable, FPS_INTERVAL_MS)
    }
    fpsHandler.removeCallbacks(stateRequestRunnable)
    if (BuildConfig.DEBUG) {
      fpsHandler.postDelayed(stateRequestRunnable, STATE_POLL_MS)
    }
    router?.let {
      it.reload()
      fpsHandler.removeCallbacks(rumbleRunnable)
      fpsHandler.postDelayed(rumbleRunnable, RUMBLE_INTERVAL_MS)
    }
  }

  /**
   * The status and navigation bars stay hidden (a swipe shows them for a
   * while). SDL hides them only once its window is fullscreen; started again
   * after a relaunch, the activity got focus before that and the status bar
   * stayed over the top of the game (and the FPS line).
   */
  override fun onWindowFocusChanged(hasFocus: Boolean) {
    super.onWindowFocusChanged(hasFocus)
    if (hasFocus) hideSystemBars()
  }

  /** SDL's window style stays full screen: its windowed start showed the status bar for a moment. */
  override fun keepFullscreen() = true

  private fun hideSystemBars() {
    if (Build.VERSION.SDK_INT >= 30) {
      window.insetsController?.let {
        it.hide(WindowInsets.Type.systemBars())
        it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
      }
    }
  }

  override fun onPause() {
    fpsHandler.removeCallbacks(fpsRunnable)
    fpsHandler.removeCallbacks(fatalRunnable)
    fpsHandler.removeCallbacks(rumbleRunnable)
    router?.stopRumble()
    activityPaused = true
    syncPause() /* the emulation stops (the device suspends, another app in front) */
    super.onPause()
  }

  override fun onDestroy() {
    fpsHandler.removeCallbacks(fpsRunnable)
    fpsHandler.removeCallbacks(fatalRunnable)
    fpsHandler.removeCallbacks(rumbleRunnable)
    loadingDialog?.dismiss()
    (getSystemService(Context.INPUT_SERVICE) as InputManager).unregisterInputDeviceListener(this)
    multicastLock?.release()
    super.onDestroy()
  }

  /**
   * "Building shaders n / N" in the middle of the start screen while the core
   * builds the game's cached shaders, before the game runs. Polled until the
   * build is over (or 30 s without one).
   */
  private fun setupShaderBuildLine() {
    val line = TextView(this).apply {
      visibility = View.GONE
      setTextColor(Color.WHITE)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
      setShadowLayer(2f, 1f, 1f, Color.BLACK)
      setPadding(24, 12, 24, 12)
      setBackgroundColor(Color.argb(140, 0, 0, 0))
    }
    val params = RelativeLayout.LayoutParams(
      RelativeLayout.LayoutParams.WRAP_CONTENT,
      RelativeLayout.LayoutParams.WRAP_CONTENT,
    ).apply { addRule(RelativeLayout.CENTER_IN_PARENT) }
    mLayout?.addView(line, params)
    val started = SystemClock.uptimeMillis()
    var seen = false
    fpsHandler.post(object : Runnable {
      override fun run() {
        val p = nativeGetShaderBuild()
        val total = p?.getOrNull(1) ?: 0
        val loading = loadingDialog         /* a savestate's load: the progress goes in its dialog */
        if (total > 0) {
          seen = true
          val progress = getString(R.string.shader_build_progress, p!![0], total)
          if (loading != null) {
            loading.say(progress)
          } else {
            line.text = progress
            line.visibility = View.VISIBLE
          }
        } else {
          line.visibility = View.GONE
          loading?.say(null)
          if (seen || SystemClock.uptimeMillis() - started > 30_000) {
            return
          }
        }
        fpsHandler.postDelayed(this, 200)
      }
    })
  }

  /**
   * The title's frame rate and pacing, top left ("show_fps"), and under it,
   * in debug builds, the HLE GPU's stutter and hang monitor ("show_hitches"):
   * counts, the ongoing or last hang and the last stutter, with their causes.
   * Each has its own switch; the monitor takes the top with the FPS off.
   */
  private fun setupFpsOverlay() {
    val fps = TextView(this).apply {
      id = View.generateViewId()
      text = "FPS: --"
      setTextColor(Color.rgb(16, 124, 16))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
      letterSpacing = 0.025f
      setPadding(0, 0, 0, 0)
      maxLines = 2
    }
    val params = RelativeLayout.LayoutParams(
      RelativeLayout.LayoutParams.WRAP_CONTENT,
      RelativeLayout.LayoutParams.WRAP_CONTENT,
    ).apply {
      addRule(RelativeLayout.ALIGN_PARENT_TOP)
      addRule(RelativeLayout.ALIGN_PARENT_START)
    }
    mLayout?.addView(fps, params)
    fpsView = fps

    var statusAnchorId = fps.id
    if (BuildConfig.DEBUG) {
      val hitch = TextView(this).apply {
        id = View.generateViewId()
        text = ""
        visibility = View.GONE
        setTextColor(Color.rgb(16, 124, 16))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        letterSpacing = 0.025f
        setPadding(0, 0, 0, 0)
        maxLines = 3
      }
      val hitchParams = RelativeLayout.LayoutParams(
        RelativeLayout.LayoutParams.WRAP_CONTENT,
        RelativeLayout.LayoutParams.WRAP_CONTENT,
      ).apply {
        addRule(RelativeLayout.BELOW, fps.id)
        addRule(RelativeLayout.ALIGN_PARENT_START)
        alignWithParent = true
        topMargin = 4
      }
      mLayout?.addView(hitch, hitchParams)
      hitchView = hitch
      statusAnchorId = hitch.id
    }

    val nis = TextView(this).apply {
      id = View.generateViewId()
      text = ""
      visibility = View.VISIBLE
      setTextColor(Color.rgb(16, 124, 16))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
      letterSpacing = 0.025f
      setPadding(0, 0, 0, 0)
      maxLines = 6
    }
    val nisParams = RelativeLayout.LayoutParams(
      RelativeLayout.LayoutParams.WRAP_CONTENT,
      RelativeLayout.LayoutParams.WRAP_CONTENT,
    ).apply {
      addRule(RelativeLayout.BELOW, statusAnchorId)
      addRule(RelativeLayout.ALIGN_PARENT_START)
      topMargin = 4
    }
    mLayout?.addView(nis, nisParams)
    nisView = nis

    /* Custom-texture counter (T0): one line under the FSR/NIS/CAS/GPU
     * block, same style. Hidden by the quick menu's "Informações na
     * tela" toggle; the transient toast does not depend on it. */
    val tex = TextView(this).apply {
      id = View.generateViewId()
      text = getString(R.string.custom_tex_counter, 0)
      setTextColor(Color.rgb(16, 124, 16))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
      letterSpacing = 0.025f
      setPadding(0, 0, 0, 0)
      maxLines = 1
    }
    val texParams = RelativeLayout.LayoutParams(
      RelativeLayout.LayoutParams.WRAP_CONTENT,
      RelativeLayout.LayoutParams.WRAP_CONTENT,
    ).apply {
      addRule(RelativeLayout.BELOW, nis.id)
      addRule(RelativeLayout.ALIGN_PARENT_START)
      topMargin = 4
    }
    mLayout?.addView(tex, texParams)
    texView = tex

    // Match the existing performance overlays and anchor LSFG at the upper-right.
    val lsfg = TextView(this).apply {
      id = View.generateViewId()
      text = "LSFG: --"
      setTextColor(Color.rgb(16, 124, 16))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
      letterSpacing = 0.025f
      setPadding(0, 0, 0, 0)
      maxLines = 2
      gravity = android.view.Gravity.END
      textAlignment = View.TEXT_ALIGNMENT_VIEW_END
    }
    val lsfgParams = RelativeLayout.LayoutParams(
      RelativeLayout.LayoutParams.WRAP_CONTENT,
      RelativeLayout.LayoutParams.WRAP_CONTENT,
    ).apply {
      addRule(RelativeLayout.ALIGN_PARENT_TOP)
      addRule(RelativeLayout.ALIGN_PARENT_END)
      marginEnd = (8f * resources.displayMetrics.density).toInt()
    }
    mLayout?.addView(lsfg, lsfgParams)
    lsfgView = lsfg
    reloadOverlayPreferences()
  }

  /** Reloads the per-device choices for the in-game performance/status overlay. */
  private fun reloadOverlayPreferences() {
    val prefs = getSharedPreferences("x1box_prefs", Context.MODE_PRIVATE)
    fpsOn = prefs.getBoolean("show_fps", true)
    ramOn = prefs.getBoolean("overlay_show_ram", false)
    fsrOn = prefs.getBoolean("overlay_show_fsr", true)
    nisOn = prefs.getBoolean("overlay_show_nis", true)
    casOn = prefs.getBoolean("overlay_show_cas", true)
    gpuOn = prefs.getBoolean("overlay_show_gpu", true)
    lsfgOverlayOn = prefs.getBoolean("overlay_show_lsfg", true)
    customTexOn = prefs.getBoolean("overlay_show_custom_tex", true)
    hitchesOn = BuildConfig.DEBUG && prefs.getBoolean(PREF_SHOW_HITCHES, true)
    fpsView?.visibility = if (fpsOn || ramOn) View.VISIBLE else View.GONE
    nisView?.visibility = if (fsrOn || nisOn || casOn || gpuOn) View.VISIBLE else View.GONE
    lsfgView?.visibility = if (lsfgOverlayOn) View.VISIBLE else View.GONE
    texView?.visibility = if (customTexOn) View.VISIBLE else View.GONE
    hitchView?.visibility = if (hitchesOn) View.VISIBLE else View.GONE
  }

  @Volatile private var runCheats: List<CheatInfo> = emptyList()
  @Volatile private var runKey = ""

  /** "mods=<manifest>" when the disc's title has mods or cheats (SDL's thread: may extract a mod's files). */
  private fun modsArg(): String? {
    if (discUri == null) return null
    val key = gameKey()
    if (!ModCatalog.has(this, key)) return null
    return runCatching { ModRun.write(this, key) }
      .onFailure { Log.e(TAG, "mods: ${it.message}") }
      .getOrNull()
      ?.let { (file, cheats) ->
        runKey = key
        runCheats = cheats
        "mods=${file.absolutePath}"
      }
  }


  /** HakuX FSR-styled, scrollable panel used by every in-game menu. */
  private fun showSeriesXMenu(
    title: String,
    entries: List<Pair<String, String>>,
    onSelect: (Int) -> Unit,
  ) {
    val quickGrid = title.contains("MENU RÁPIDO", ignoreCase = true)
    val root = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      // The quick-menu panel must reserve real room for its tile grid instead
      // of clipping the tiles against the dialog's outer frame.
      setPadding(dp(if (quickGrid) 12 else 18), dp(if (quickGrid) 12 else 16),
        dp(if (quickGrid) 12 else 18), dp(if (quickGrid) 10 else 12))
      clipChildren = false
      clipToPadding = false
      setBackgroundColor(Color.rgb(15, 18, 16))
    }
    val heading = TextView(this).apply {
      text = if (title.contains("MENU RÁPIDO", ignoreCase = true)) "HAKUX FSR" else title.uppercase(java.util.Locale.getDefault())
      setTextColor(Color.WHITE)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
      typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
      setTextColor(Color.rgb(183, 255, 176))
      setPadding(dp(2), dp(4), dp(2), dp(10))
    }
    root.addView(heading)
    val scroll = ScrollView(this).apply { isFillViewport = quickGrid; clipChildren = false; clipToPadding = false; overScrollMode = View.OVER_SCROLL_NEVER }
    val list = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(0, 0, 0, dp(6))
      clipChildren = false
      clipToPadding = false
    }
    scroll.addView(list)
    lateinit var dialog: AlertDialog
    fun makeTile(index: Int, entry: Pair<String, String>): LinearLayout =
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = if (quickGrid) Gravity.CENTER else Gravity.CENTER_VERTICAL
        setPadding(dp(if (quickGrid) 2 else 12), dp(if (quickGrid) 4 else 12), dp(if (quickGrid) 2 else 12), dp(if (quickGrid) 4 else 12))
        val active = entry.first.contains("✓") || entry.second.contains("ATIVADO", ignoreCase = true)
        background = GradientDrawable().apply {
          setColor(if (quickGrid && active) Color.rgb(8, 72, 24) else Color.rgb(10, 20, 13))
          cornerRadius = dp(if (quickGrid) 9 else 12).toFloat()
          setStroke(dp(if (quickGrid && active) 2 else 1),
            if (quickGrid && active) Color.rgb(57, 255, 20) else Color.rgb(48, 112, 58))
        }
        isFocusable = true
        isClickable = true
        minimumHeight = dp(if (quickGrid) 78 else 64)
        setOnClickListener { onSelect(index); dialog.dismiss() }
        if (quickGrid) {
          val label = entry.first.lowercase(java.util.Locale.ROOT)
          addView(object : View(this@NativeCoreActivity) {
            private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
              style = Paint.Style.STROKE
              strokeWidth = 2.1f
              strokeCap = Paint.Cap.ROUND
              strokeJoin = Paint.Join.ROUND
            }
            private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            override fun onDraw(canvas: Canvas) {
              super.onDraw(canvas)
              val sx = width / 32f
              val sy = height / 32f
              canvas.save()
              canvas.scale(sx, sy)
              val main = if (active) Color.rgb(57, 255, 20) else Color.rgb(238, 245, 240)
              val accent = if (active) Color.rgb(190, 255, 170) else Color.rgb(130, 190, 145)
              line.color = main
              fill.color = main
              when {
                "resolu" in label || "imagem" in label -> {
                  canvas.drawRoundRect(RectF(3f, 5f, 29f, 23f), 3f, 3f, line)
                  canvas.drawLine(12f, 27f, 20f, 27f, line)
                  canvas.drawLine(16f, 23f, 16f, 27f, line)
                  canvas.drawLine(8f, 10f, 24f, 10f, line)
                  canvas.drawLine(8f, 14f, 19f, 14f, line)
                  canvas.drawCircle(24f, 18f, 2f, fill)
                }
                "fsr" in label || "fidelity" in label -> {
                  val path = Path().apply { moveTo(4f, 10f); lineTo(13f, 10f); lineTo(13f, 6f); lineTo(21f, 16f); lineTo(13f, 26f); lineTo(13f, 22f); lineTo(4f, 22f) }
                  canvas.drawPath(path, line)
                  canvas.drawLine(18f, 7f, 28f, 7f, Paint(line).apply { color = accent })
                  canvas.drawLine(22f, 12f, 28f, 12f, Paint(line).apply { color = accent })
                }
                "cas" in label -> {
                  canvas.drawRoundRect(RectF(5f, 5f, 27f, 27f), 4f, 4f, line)
                  canvas.drawLine(16f, 2f, 16f, 9f, line); canvas.drawLine(16f, 23f, 16f, 30f, line)
                  canvas.drawLine(2f, 16f, 9f, 16f, line); canvas.drawLine(23f, 16f, 30f, 16f, line)
                  canvas.drawCircle(16f, 16f, 5f, Paint(line).apply { color = accent })
                }
                "nis" in label || "nitidez" in label -> {
                  canvas.drawCircle(13f, 13f, 8f, line)
                  canvas.drawLine(19f, 19f, 28f, 28f, line)
                  canvas.drawLine(13f, 8f, 13f, 18f, Paint(line).apply { color = accent })
                  canvas.drawLine(8f, 13f, 18f, 13f, Paint(line).apply { color = accent })
                }
                "gráfico" in label || "filtro" in label || "modo" in label -> {
                  canvas.drawRoundRect(RectF(4f, 4f, 28f, 28f), 4f, 4f, line)
                  canvas.drawPath(Path().apply { moveTo(8f, 23f); lineTo(13f, 16f); lineTo(18f, 20f); lineTo(24f, 10f) }, line)
                  canvas.drawCircle(24f, 10f, 2f, fill)
                }
                "salvar" in label || "save" in label -> {
                  canvas.drawRoundRect(RectF(5f, 4f, 27f, 28f), 3f, 3f, line)
                  canvas.drawRect(RectF(9f, 4f, 23f, 13f), line)
                  canvas.drawRoundRect(RectF(10f, 18f, 22f, 27f), 1f, 1f, line)
                  canvas.drawLine(12f, 21f, 20f, 21f, Paint(line).apply { color = accent })
                }
                "carregar" in label || "load" in label -> {
                  canvas.drawPath(Path().apply { moveTo(4f, 18f); lineTo(4f, 26f); lineTo(28f, 26f); lineTo(28f, 18f) }, line)
                  canvas.drawLine(16f, 3f, 16f, 19f, line)
                  canvas.drawPath(Path().apply { moveTo(10f, 13f); lineTo(16f, 19f); lineTo(22f, 13f) }, line)
                  canvas.drawLine(9f, 22f, 23f, 22f, Paint(line).apply { color = accent })
                }
                "captura" in label || "tela" in label -> {
                  canvas.drawRoundRect(RectF(3f, 8f, 29f, 26f), 4f, 4f, line)
                  canvas.drawCircle(16f, 17f, 6f, line)
                  canvas.drawCircle(16f, 17f, 2f, Paint(line).apply { color = accent })
                  canvas.drawRoundRect(RectF(9f, 4f, 17f, 9f), 1f, 1f, line)
                }
                "config" in label -> {
                  canvas.drawCircle(16f, 16f, 10f, line)
                  canvas.drawCircle(16f, 16f, 4f, line)
                  for (a in 0..7) {
                    val angle = Math.toRadians((a * 45).toDouble())
                    val x1 = 16f + (10f * kotlin.math.cos(angle)).toFloat()
                    val y1 = 16f + (10f * kotlin.math.sin(angle)).toFloat()
                    val x2 = 16f + (14f * kotlin.math.cos(angle)).toFloat()
                    val y2 = 16f + (14f * kotlin.math.sin(angle)).toFloat()
                    canvas.drawLine(x1, y1, x2, y2, line)
                  }
                }
                "sair" in label || "fechar" in label || "exit" in label -> {
                  canvas.drawPath(Path().apply { moveTo(18f, 4f); lineTo(27f, 4f); lineTo(27f, 28f); lineTo(18f, 28f) }, line)
                  canvas.drawPath(Path().apply { moveTo(5f, 16f); lineTo(20f, 16f); moveTo(14f, 10f); lineTo(20f, 16f); lineTo(14f, 22f) }, line)
                }
                else -> {
                  canvas.drawRoundRect(RectF(3f, 7f, 29f, 25f), 8f, 8f, line)
                  canvas.drawCircle(10f, 16f, 2f, fill); canvas.drawCircle(22f, 16f, 2f, fill)
                  canvas.drawLine(13f, 16f, 19f, 16f, line)
                }
              }
              canvas.restore()
            }
          }, LinearLayout.LayoutParams(dp(25), dp(25)).apply { bottomMargin = dp(2) })
        }
        addView(TextView(this@NativeCoreActivity).apply {
          text = entry.first
          gravity = if (quickGrid) Gravity.CENTER else Gravity.START
          setTextColor(if (quickGrid && active) Color.rgb(183, 255, 176) else Color.WHITE)
          setTextSize(TypedValue.COMPLEX_UNIT_SP, if (quickGrid) 8f else 15f)
          typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
          maxLines = if (quickGrid) 2 else 3
          ellipsize = android.text.TextUtils.TruncateAt.END
        })
        if (entry.second.isNotBlank()) addView(TextView(this@NativeCoreActivity).apply {
          text = entry.second
          gravity = if (quickGrid) Gravity.CENTER else Gravity.START
          setTextColor(if (quickGrid && active) Color.rgb(57, 255, 20) else Color.rgb(183, 196, 185))
          setTextSize(TypedValue.COMPLEX_UNIT_SP, if (quickGrid) 7f else 11f)
          maxLines = if (quickGrid) 1 else 5
          ellipsize = android.text.TextUtils.TruncateAt.END
          setPadding(0, dp(if (quickGrid) 1 else 3), 0, 0)
        })
      }
    if (quickGrid) {
      // Match the reference layout: five compact tiles per row on phone-sized screens.
      val columns = 5
      entries.chunked(columns).forEachIndexed { rowIndex, rowEntries ->
        val row = LinearLayout(this).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.CENTER
        }
        rowEntries.forEachIndexed { column, entry ->
          val index = rowIndex * columns + column
          row.addView(makeTile(index, entry), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
          ).apply {
            if (column > 0) leftMargin = dp(3)
            if (column < rowEntries.lastIndex) rightMargin = dp(3)
            bottomMargin = dp(5)
          })
        }
        repeat(columns - rowEntries.size) {
          row.addView(android.view.View(this), LinearLayout.LayoutParams(0, 1, 1f))
        }
        list.addView(row, LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
      }
    } else {
      entries.forEachIndexed { index, entry ->
        list.addView(makeTile(index, entry), LinearLayout.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })
      }
    }
    root.addView(scroll, LinearLayout.LayoutParams(
      ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
    ).apply { weight = 1f })
    val resume = TextView(this).apply {
      text = "RETOMAR JOGO"
      gravity = Gravity.CENTER
      setTextColor(Color.rgb(57, 255, 20))
      textSize = 13f
      typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
      setPadding(dp(12), dp(14), dp(12), dp(8))
      setOnClickListener { dialog.dismiss() }
    }
    root.addView(resume)
    dialog = showMenuDialog(AlertDialog.Builder(this).setView(root).setCancelable(true))
    dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
    val dialogWidth = minOf(resources.displayMetrics.widthPixels - dp(if (quickGrid) 24 else 32), dp(620))
    val availableHeight = resources.displayMetrics.heightPixels - dp(if (quickGrid) 32 else 48)
    // Reserve enough height for the actual tile rows; ScrollView handles any
    // overflow on short screens without shrinking/cropping the outer panel.
    val contentHeight = dp(if (quickGrid) 154 + ((entries.size + 4) / 5) * 86 else 124 + entries.size * 78)
    val dialogHeight = if (quickGrid) minOf(availableHeight, dp(760), contentHeight)
      else minOf(availableHeight, dp(760), contentHeight)
    dialog.window?.setLayout(dialogWidth, dialogHeight)
  }

  private fun dp(value: Int): Int =
    (value * resources.displayMetrics.density + 0.5f).toInt()

  private fun showSeriesXChoices(
    title: String,
    labels: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
  ) = showSeriesXMenu(title, labels.mapIndexed { i, label ->
    (if (i == selected) "✓  " else "") + label to if (i == selected) "SELECIONADO" else ""
  }) { onSelect(it) }

  /** Native Android slider styled to match the Material 3 graphics card without embedding Compose in SDL dialogs. */
  private fun showSeriesXSlider(
    title: String,
    initial: Int,
    max: Int,
    valueLabel: (Int) -> String,
    startLabel: String = "",
    endLabel: String = "",
    onConfirm: (Int) -> Unit,
  ) {
    val panel = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(14), dp(8), dp(14), dp(8))
      background = GradientDrawable().apply {
        setColor(Color.rgb(16, 27, 18))
        cornerRadius = dp(12).toFloat()
        setStroke(dp(1), Color.rgb(57, 122, 64))
      }
    }
    val header = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    val titleView = TextView(this).apply {
      text = title
      setTextColor(Color.rgb(184, 232, 184))
      textSize = 14f
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
      layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    val value = TextView(this).apply {
      text = valueLabel(initial.coerceIn(0, max))
      setTextColor(Color.rgb(155, 230, 154))
      textSize = 14f
      typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
      gravity = Gravity.END or Gravity.CENTER_VERTICAL
    }
    header.addView(titleView)
    header.addView(value)
    panel.addView(header)

    var selected = initial.coerceIn(0, max.coerceAtLeast(1))
    val seek = object : View(this) {
      private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
      private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG)
      private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
      private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)

      init {
        contentDescription = title
        isFocusable = true
        minimumHeight = dp(48)
      }

      override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = paddingLeft + dp(8).toFloat()
        val right = width - paddingRight - dp(8).toFloat()
        val centerY = height / 2f
        val radius = dp(4).toFloat()
        val fraction = selected.toFloat() / max.coerceAtLeast(1)
        val thumbX = left + (right - left) * fraction

        trackPaint.color = Color.rgb(35, 59, 43)
        canvas.drawRoundRect(left, centerY - radius, right, centerY + radius, radius, radius, trackPaint)

        activePaint.color = Color.rgb(57, 255, 20)
        canvas.drawRoundRect(left, centerY - radius, thumbX, centerY + radius, radius, radius, activePaint)

        dotPaint.color = Color.rgb(57, 255, 20)
        val dotRadius = dp(2).toFloat()
        for (index in 0..11) {
          val x = left + (right - left) * index / 11f
          if (x > thumbX + dp(5)) canvas.drawCircle(x, centerY, dotRadius, dotPaint)
        }

        thumbPaint.color = Color.rgb(57, 255, 20)
        val thumbWidth = dp(4).toFloat()
        val thumbHeight = dp(26).toFloat()
        canvas.drawRoundRect(
          thumbX - thumbWidth / 2f, centerY - thumbHeight / 2f,
          thumbX + thumbWidth / 2f, centerY + thumbHeight / 2f,
          dp(2).toFloat(), dp(2).toFloat(), thumbPaint
        )
      }

      override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
          MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
            val left = paddingLeft + dp(8).toFloat()
            val right = width - paddingRight - dp(8).toFloat()
            val fraction = ((event.x - left) / (right - left).coerceAtLeast(1f)).coerceIn(0f, 1f)
            selected = (fraction * max.coerceAtLeast(1)).toInt()
            value.text = valueLabel(selected)
            invalidate()
            if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            return true
          }
          MotionEvent.ACTION_CANCEL -> return true
        }
        return true
      }

      override fun performClick(): Boolean {
        super.performClick()
        return true
      }
    }
    seek.setPadding(dp(8), 0, dp(8), 0)
    panel.addView(seek, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))

    val labels = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    labels.addView(TextView(this).apply {
      text = startLabel
      setTextColor(Color.rgb(170, 190, 170))
      textSize = 11f
      layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    })
    labels.addView(TextView(this).apply {
      text = endLabel
      setTextColor(Color.rgb(170, 190, 170))
      textSize = 11f
      gravity = Gravity.END
    })
    panel.addView(labels)

    val dialog = showMenuDialog(
      AlertDialog.Builder(this).setView(panel)
        .setNegativeButton("CANCELAR", null)
        .setPositiveButton("APLICAR") { _, _ -> onConfirm(selected) }
    )
    dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
    dialog.window?.setLayout(minOf(resources.displayMetrics.widthPixels - dp(40), dp(520)), ViewGroup.LayoutParams.WRAP_CONTENT)
  }

  /** The menu's cheats: toggled immediately and persisted per game. */
  private fun showCheats() {
    val cheats = runCheats
    val choices = ModChoices(this, runKey)
    fun render() {
      val entries = cheats.map { cheat ->
        val on = choices.cheat(cheat.name)
        (if (on) "✓  " else "○  ") + cheat.name to if (on) "ATIVADO" else "DESATIVADO"
      }
      showSeriesXMenu(getString(R.string.overlay_menu_cheats), entries) { i ->
        val on = !choices.cheat(cheats[i].name)
        nativeSetCheat(i, on)
        choices.setCheat(cheats[i].name, on)
        render()
      }
    }
    render()
  }

  /** The game's content URI, opened in this process; the core reads it by descriptor. */
  /** The running game's overrides: by its disc's title ID and version, else its path. */
  private fun gameOverrides(): GameOverrides? = discUri?.let { GameOverrides(this, gameKey()) }

  /**
   * The game's key for its per-game settings and its savestates (the library's
   * too): the disc opened and its XBE read once (it was three times before boot).
   */
  private fun gameKey(): String {
    if (dashboard) return GameOverrides.gameKey(DASHBOARD_TITLE_ID, 0L, null)
    gameKeyMemo?.let { (uri, key) -> if (uri == discUri) return key }
    val (titleId, version) = discUri?.let { uri -> XboxDisc.open(this, uri) { it.titleId to it.version } } ?: (0L to 0L)
    val path = getSharedPreferences(AppPrefs.NAME, Context.MODE_PRIVATE).getString("current_game_relative_path", null)
    val key = GameOverrides.gameKey(titleId, version, path)
    gameKeyMemo = discUri to key
    return key
  }

  private var gameKeyMemo: Pair<Uri?, String>? = null

  private var discUri: Uri? = null

  /** The dashboard runs (EXTRA_DVD_URI Dashboard.URI, kept by every relaunch): no disc. */
  private var dashboard = false

  /** The disc image's name without its extension (the game's log is named by it). */
  private fun gameName(): String =
    if (dashboard) "Dashboard"
    else discUri?.let { DocumentFile.fromSingleUri(this, it)?.name }
      ?.replace(Regex("(\\.xiso)?\\.iso$", RegexOption.IGNORE_CASE), "") ?: "game"

  private fun openDisc(): String {
    val uri = intent.getStringExtra(EXTRA_DVD_URI)
      ?: getSharedPreferences("x1box_prefs", Context.MODE_PRIVATE).getString("dvdUri", null)
    if (uri == Dashboard.URI) {
      dashboard = true
      return "none"
    }
    discUri = uri?.takeIf { it.isNotBlank() }?.let(Uri::parse)
    if (uri.isNullOrBlank()) {
      Log.e(TAG, "no game to run")
      return ""
    }
    return try {
      val pfd = contentResolver.openFileDescriptor(Uri.parse(uri), "r")
      "fd:${pfd!!.detachFd()}"
    } catch (e: Exception) {
      Log.e(TAG, "can't open $uri: ${e.message}")
      ""
    }
  }

  private fun setupOnScreenController() {
    val overlay = OnScreenController(this).apply {
      layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }
    overlay.setControllerListener(OverlayBridge())
    overlay.onMenuButtonTapped = { showMenu() }
    overlay.drawGate = overlayPacer::mayDraw
    mLayout?.addView(overlay)
    overlayPacer.attach(overlay)
    onScreenController = overlay
    updateControllerVisibility()
  }

  /**
   * All the controls while no physical gamepad is attached; with one, none,
   * not even the jewel (the swipe up and back open the menu). The menu shows
   * or hides them whatever is attached, for the rest of the session; hidden
   * without a gamepad, the jewel stays.
   */
  private fun updateControllerVisibility() {
    val hasPad = hasGamepad()
    val shown = controlsShown ?: !hasPad
    onScreenController?.minimal = !shown
    onScreenController?.jewelHidden = hasPad && !shown
  }

  private fun hasGamepad() = Controllers.connected().isNotEmpty()

  /** The physical controllers to their players (null: the legacy SDL input). */
  private var router: PadRouter? = null
  private val rumbleRunnable = object : Runnable {
    override fun run() {
      router?.pollRumble()
      fpsHandler.postDelayed(this, RUMBLE_INTERVAL_MS)
    }
  }

  /** The user's choice from the menu; null: by whether a gamepad is attached. */
  private var controlsShown: Boolean? = null
  private var editorBar: View? = null

  /**
   * The jewel, the swipe up and the back key: edit, show or hide the controls,
   * or leave the game. The game stops while it is open; Resume, a tap outside
   * it or back closes it and the game goes on (showMenuDialog).
   */
  /** Downloads the curated catalog for the currently running disc release. */
  private fun downloadModsForCurrentGame() {
    val key = gameKey()
    if (key.startsWith("path:")) {
      Toast.makeText(this, "Este jogo não possui Title ID para localizar patches compatíveis.", Toast.LENGTH_LONG).show()
      return
    }
    val dialog = showMenuDialog(
      AlertDialog.Builder(this)
        .setTitle("Mods e patches")
        .setMessage("Baixar ou atualizar o catálogo deste jogo? Os patches serão aplicados na próxima inicialização.")
        .setNegativeButton("Cancelar", null)
        .setPositiveButton("Baixar", null)
    )
    val downloadButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
    downloadButton.setOnClickListener {
      downloadButton.isEnabled = false
      downloadButton.text = "Baixando..."
      Thread {
        val result = ModCatalog.download(this, key)
        runOnUiThread {
          dialog.dismiss()
          Toast.makeText(
            this,
            when (result) {
              ModCatalog.DownloadResult.OK -> "Download concluído. Reinicie o jogo para aplicar os patches."
              ModCatalog.DownloadResult.NO_CONTENT -> "Não há conteúdo publicado para esta versão do jogo."
              ModCatalog.DownloadResult.RATE_LIMITED -> "Limite de consultas do GitHub atingido (60 por hora). Tente novamente mais tarde."
              ModCatalog.DownloadResult.NETWORK_ERROR -> "Sem conexão com a internet. Verifique a rede e tente novamente."
              ModCatalog.DownloadResult.FAILED -> "O download falhou. Tente novamente."
            },
            Toast.LENGTH_LONG,
          ).show()
        }
      }.start()
    }
    dialog.show()
  }

  /** HakuX FSR quick menu; the full list scrolls on compact screens. */
  /** A switch row: title, green Switch on the right. */
  private class SwitchRow(val view: LinearLayout, val switch: Switch) {
    internal var guard = false
    fun setChecked(checked: Boolean) {
      guard = true
      switch.isChecked = checked
      guard = false
    }
  }

  /** A thin divider between quick-panel rows (the approved mockup's lines). */
  private fun quickDivider(): View = View(this).apply {
    tag = "divider"
    setBackgroundColor(Color.rgb(32, 61, 41))
  }

  /** Adds a row and its divider to a submenu container. */
  private fun addQuickRow(container: LinearLayout, view: View) {
    container.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    container.addView(quickDivider(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
      leftMargin = dp(4)
      rightMargin = dp(4)
    })
  }

  /**
   * A compact quick-panel row: one line — the label on the left, the Switch
   * on the right — no card, no summary. The label is a single ellipsized
   * line, so it can never run under the switch or be cut in half by another
   * row while scrolling (the #1081 video bug: the LSFG switch sat on top of
   * its description, the NIS row was cut mid-line at the top).
   */
  private fun quickSwitch(title: String, checked: Boolean, onChange: (Boolean) -> Unit): SwitchRow {
    val row = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(4), dp(10), dp(4), dp(10))
      isClickable = true
      isFocusable = true
    }
    val label = TextView(this).apply {
      text = title
      setTextColor(Color.WHITE)
      textSize = 14f
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
      maxLines = 1
      ellipsize = android.text.TextUtils.TruncateAt.END
      layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    val holder = SwitchRow(row, Switch(this))
    holder.switch.apply {
      isChecked = checked
      thumbTintList = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
        intArrayOf(Color.rgb(57, 255, 20), Color.rgb(150, 160, 150)),
      )
      trackTintList = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
        intArrayOf(Color.rgb(24, 63, 32), Color.rgb(60, 70, 60)),
      )
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(12) }
      setOnCheckedChangeListener { _, isChecked -> if (!holder.guard) onChange(isChecked) }
    }
    row.addView(label)
    row.addView(holder.switch)
    row.setOnClickListener { holder.switch.toggle() }
    return holder
  }

  /** A row that cycles its value on tap: label left, green pill value right. */
  private class CycleRow(val view: LinearLayout, val valueView: TextView)

  private fun quickCycle(title: String, value: String, onClick: () -> Unit): CycleRow {
    val row = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(4), dp(10), dp(4), dp(10))
      isClickable = true
      isFocusable = true
    }
    val label = TextView(this).apply {
      text = title
      setTextColor(Color.WHITE)
      textSize = 14f
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
      maxLines = 1
      ellipsize = android.text.TextUtils.TruncateAt.END
      layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    val valueView = TextView(this).apply {
      text = value
      setTextColor(Color.rgb(155, 230, 154))
      textSize = 14f
      typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
      gravity = Gravity.CENTER
      maxLines = 1
      background = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        cornerRadius = dp(14).toFloat()
        setStroke(dp(1), Color.rgb(82, 176, 67))
      }
      setPadding(dp(10), dp(4), dp(10), dp(4))
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(12) }
    }
    row.addView(label)
    row.addView(valueView)
    row.setOnClickListener { onClick() }
    return CycleRow(row, valueView)
  }

  /** A plain action row: label left, chevron on the right. */
  private fun quickAction(title: String, destructive: Boolean = false, onClick: () -> Unit): LinearLayout {
    val row = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(4), dp(10), dp(4), dp(10))
      isClickable = true
      isFocusable = true
    }
    val label = TextView(this).apply {
      text = title
      setTextColor(if (destructive) Color.rgb(255, 90, 90) else Color.WHITE)
      textSize = 14f
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
      maxLines = 1
      ellipsize = android.text.TextUtils.TruncateAt.END
      layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    row.addView(label)
    row.addView(TextView(this).apply {
      text = "›"
      setTextColor(Color.rgb(170, 190, 170))
      textSize = 20f
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(12) }
    })
    row.setOnClickListener { onClick() }
    return row
  }

  /**
   * The dotted slider row (title + pill value, track, start/end labels), the
   * View twin of the Compose GraphicsSlider: a thin track with the step
   * dots and a round green thumb, like the Material 3 slider's. No card.
   * onDragStart/onDragEnd bracket a drag: while dragging, the caller fades
   * the rest of the menu out so the effect is visible on the game behind it.
   */
  private class SliderRow(val view: LinearLayout, val seekView: View) {
    fun setEnabled(enabled: Boolean) {
      view.alpha = if (enabled) 1f else 0.45f
      seekView.isEnabled = enabled
    }
  }

  private fun makeSliderRow(
    title: String,
    initial: Int,
    max: Int,
    valueLabel: (Int) -> String,
    startLabel: String = "",
    endLabel: String = "",
    enabled: Boolean = true,
    onValueChange: (Int) -> Unit = {},
    onCommit: ((Int) -> Unit)? = null,
    onDragStart: () -> Unit = {},
    onDragEnd: () -> Unit = {},
  ): SliderRow {
    val row = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(dp(4), dp(6), dp(4), dp(6))
    }
    val header = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    val titleView = TextView(this).apply {
      text = title
      setTextColor(Color.rgb(184, 232, 184))
      textSize = 14f
      typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
      maxLines = 1
      ellipsize = android.text.TextUtils.TruncateAt.END
      layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    val value = TextView(this).apply {
      text = valueLabel(initial.coerceIn(0, max))
      setTextColor(Color.rgb(155, 230, 154))
      textSize = 14f
      typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
      gravity = Gravity.CENTER
      maxLines = 1
      background = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        cornerRadius = dp(14).toFloat()
        setStroke(dp(1), Color.rgb(82, 176, 67))
      }
      setPadding(dp(10), dp(4), dp(10), dp(4))
      layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(12) }
    }
    header.addView(titleView)
    header.addView(value)
    row.addView(header)

    var selected = initial.coerceIn(0, max.coerceAtLeast(1))
    var dragging = false
    val seek = object : View(this) {
      private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
      private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG)
      private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
      private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG)

      init {
        contentDescription = title
        isFocusable = true
        minimumHeight = dp(40)
      }

      override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val left = paddingLeft + dp(10).toFloat()
        val right = width - paddingRight - dp(10).toFloat()
        val centerY = height / 2f
        val radius = dp(2).toFloat()
        val fraction = selected.toFloat() / max.coerceAtLeast(1)
        val thumbX = left + (right - left) * fraction

        trackPaint.color = Color.rgb(35, 59, 43)
        canvas.drawRoundRect(left, centerY - radius, right, centerY + radius, radius, radius, trackPaint)

        activePaint.color = Color.rgb(57, 255, 20)
        canvas.drawRoundRect(left, centerY - radius, thumbX, centerY + radius, radius, radius, activePaint)

        dotPaint.color = Color.rgb(57, 255, 20)
        val dotRadius = dp(2).toFloat()
        for (index in 0..11) {
          val x = left + (right - left) * index / 11f
          if (x > thumbX + dp(5)) canvas.drawCircle(x, centerY, dotRadius, dotPaint)
        }

        thumbPaint.color = Color.rgb(57, 255, 20)
        canvas.drawCircle(thumbX, centerY, dp(9).toFloat(), thumbPaint)
      }

      private fun updateFromTouch(event: MotionEvent) {
        val left = paddingLeft + dp(10).toFloat()
        val right = width - paddingRight - dp(10).toFloat()
        val fraction = ((event.x - left) / (right - left).coerceAtLeast(1f)).coerceIn(0f, 1f)
        selected = (fraction * max.coerceAtLeast(1)).toInt()
        value.text = valueLabel(selected)
        invalidate()
        onValueChange(selected)
      }

      override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return true
        when (event.actionMasked) {
          MotionEvent.ACTION_DOWN -> {
            if (!dragging) { dragging = true; onDragStart() }
            updateFromTouch(event)
            return true
          }
          MotionEvent.ACTION_MOVE -> {
            updateFromTouch(event)
            return true
          }
          MotionEvent.ACTION_UP -> {
            updateFromTouch(event)
            performClick()
            onCommit?.invoke(selected)
            if (dragging) { dragging = false; onDragEnd() }
            return true
          }
          MotionEvent.ACTION_CANCEL -> {
            if (dragging) { dragging = false; onDragEnd() }
            return true
          }
        }
        return true
      }

      override fun performClick(): Boolean {
        super.performClick()
        return true
      }
    }
    seek.setPadding(dp(10), 0, dp(10), 0)
    row.addView(seek, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)))

    val labels = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    labels.addView(TextView(this).apply {
      text = startLabel
      setTextColor(Color.rgb(170, 190, 170))
      textSize = 11f
      layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    })
    labels.addView(TextView(this).apply {
      text = endLabel
      setTextColor(Color.rgb(170, 190, 170))
      textSize = 11f
      gravity = Gravity.END
    })
    row.addView(labels)

    val sliderRow = SliderRow(row, seek)
    if (!enabled) sliderRow.setEnabled(false)
    return sliderRow
  }

  /**
   * The glowing green X sphere from the HakuX identity, as an Android View
   * (the quick menu is Views, not Compose): the same silver ball with a
   * green X the Compose XboxSphere draws, so no raster asset is needed.
   */
  internal class XboxSphereView(context: Context) : View(context) {
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ballPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.rgb(46, 125, 50)
      style = Paint.Style.STROKE
    }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      color = Color.argb(140, 255, 255, 255)
    }

    override fun onDraw(canvas: Canvas) {
      super.onDraw(canvas)
      val size = minOf(width, height).toFloat()
      if (size <= 0f) return
      val radius = size / 2f
      val cx = width / 2f
      val cy = height / 2f
      // Green outer glow.
      glowPaint.shader = RadialGradient(cx, cy, radius * 1.15f,
        intArrayOf(Color.argb(128, 82, 176, 67), Color.TRANSPARENT),
        floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
      canvas.drawCircle(cx, cy, radius * 1.15f, glowPaint)
      // Silver ball.
      ballPaint.shader = RadialGradient(cx - radius * 0.35f, cy - radius * 0.4f, radius * 1.25f,
        intArrayOf(Color.rgb(244, 246, 244), Color.rgb(201, 210, 201), Color.rgb(138, 150, 138), Color.rgb(90, 102, 90)),
        floatArrayOf(0f, 0.45f, 0.8f, 1f), Shader.TileMode.CLAMP)
      canvas.drawCircle(cx, cy, radius * 0.92f, ballPaint)
      // Green X: two rounded bars rotated ±45°.
      barPaint.shader = LinearGradient(cx - radius * 0.64f, cy - radius * 0.64f, cx + radius * 0.64f, cy + radius * 0.64f,
        intArrayOf(Color.rgb(126, 217, 87), Color.rgb(46, 125, 50), Color.rgb(27, 94, 32)),
        floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
      val barWidth = radius * 0.34f
      val barLength = radius * 1.28f
      val barRect = RectF(cx - barWidth / 2f, cy - barLength / 2f, cx + barWidth / 2f, cy + barLength / 2f)
      canvas.save()
      canvas.rotate(45f, cx, cy)
      canvas.drawRoundRect(barRect, barWidth / 2f, barWidth / 2f, barPaint)
      canvas.restore()
      canvas.save()
      canvas.rotate(-45f, cx, cy)
      canvas.drawRoundRect(barRect, barWidth / 2f, barWidth / 2f, barPaint)
      canvas.restore()
      // Thin rim + highlight dot.
      rimPaint.strokeWidth = radius * 0.05f
      canvas.drawCircle(cx, cy, radius * 0.92f, rimPaint)
      canvas.drawCircle(cx - radius * 0.42f, cy - radius * 0.48f, radius * 0.18f, highlightPaint)
    }
  }

  /**
   * The quick menu's line icons, drawn as thin light-green strokes like the
   * approved reference image (no raster assets in the repo): chip, diamond,
   * gear, info, monitor, download arrow (down for save, up for load), cube,
   * power, layers, sparkle, trash, check — and the "LSFG" text, which the
   * image shows as text, not an icon.
   */
  internal enum class MenuIconKind { CHIP, DIAMOND, GEAR, GEAR_PLUS, INFO, MONITOR, DOWNLOAD, UP_ARROW, CUBE, POWER, LAYERS, SPARKLE, TRASH, CHECK, TEXT_LSFG }

  internal class MenuIconView(context: Context, kind: MenuIconKind, color: Int = Color.rgb(155, 230, 154)) : View(context) {
    var kind: MenuIconKind = kind
      set(value) { field = value; invalidate() }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      this.color = color
      style = Paint.Style.STROKE
      strokeCap = Paint.Cap.ROUND
      strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
      this.color = color
      style = Paint.Style.FILL
      textAlign = Paint.Align.CENTER
      typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    override fun onDraw(canvas: Canvas) {
      super.onDraw(canvas)
      val size = minOf(width, height).toFloat()
      if (size <= 0f) return
      val s = size / 24f
      canvas.save()
      canvas.translate((width - 24f * s) / 2f, (height - 24f * s) / 2f)
      canvas.scale(s, s)
      strokePaint.strokeWidth = 1.8f
      when (kind) {
        MenuIconKind.CHIP -> {
          canvas.drawRoundRect(6f, 6f, 18f, 18f, 2f, 2f, strokePaint)
          canvas.drawRoundRect(9.5f, 9.5f, 14.5f, 14.5f, 1f, 1f, strokePaint)
          for (p in listOf(9f, 12f, 15f)) {
            canvas.drawLine(p, 2.5f, p, 6f, strokePaint)
            canvas.drawLine(p, 18f, p, 21.5f, strokePaint)
            canvas.drawLine(2.5f, p, 6f, p, strokePaint)
            canvas.drawLine(18f, p, 21.5f, p, strokePaint)
          }
        }
        MenuIconKind.DIAMOND -> {
          canvas.drawPath(Path().apply {
            moveTo(12f, 3f); lineTo(21f, 12f); lineTo(12f, 21f); lineTo(3f, 12f); close()
          }, strokePaint)
        }
        MenuIconKind.GEAR -> drawGear(canvas, 12f, 12f, 3.4f, 6.2f, 8.4f)
        MenuIconKind.GEAR_PLUS -> {
          drawGear(canvas, 10.5f, 10.5f, 3f, 5.4f, 7.4f)
          canvas.drawLine(18f, 15f, 18f, 21f, strokePaint)
          canvas.drawLine(15f, 18f, 21f, 18f, strokePaint)
        }
        MenuIconKind.INFO -> {
          canvas.drawCircle(12f, 12f, 8.5f, strokePaint)
          canvas.drawCircle(12f, 7.6f, 1f, fillPaint)
          canvas.drawLine(12f, 11f, 12f, 17f, strokePaint)
        }
        MenuIconKind.MONITOR -> {
          canvas.drawRoundRect(3f, 4.5f, 21f, 15.5f, 1.5f, 1.5f, strokePaint)
          canvas.drawLine(12f, 15.5f, 12f, 18.5f, strokePaint)
          canvas.drawLine(8f, 18.5f, 16f, 18.5f, strokePaint)
        }
        MenuIconKind.DOWNLOAD -> {
          canvas.drawPath(Path().apply {
            moveTo(6.5f, 9.5f); lineTo(12f, 15f); lineTo(17.5f, 9.5f)
          }, strokePaint)
          canvas.drawLine(12f, 4f, 12f, 14f, strokePaint)
          canvas.drawLine(4.5f, 20f, 19.5f, 20f, strokePaint)
        }
        // The same arrow, pointing up: load. Save uses DOWNLOAD (down).
        MenuIconKind.UP_ARROW -> {
          canvas.drawPath(Path().apply {
            moveTo(6.5f, 14.5f); lineTo(12f, 9f); lineTo(17.5f, 14.5f)
          }, strokePaint)
          canvas.drawLine(12f, 10f, 12f, 20f, strokePaint)
          canvas.drawLine(4.5f, 20f, 19.5f, 20f, strokePaint)
        }
        MenuIconKind.CUBE -> {
          canvas.drawPath(Path().apply {
            moveTo(12f, 3.5f); lineTo(20f, 8f); lineTo(12f, 12.5f); lineTo(4f, 8f); close()
          }, strokePaint)
          canvas.drawPath(Path().apply {
            moveTo(4f, 8f); lineTo(12f, 12.5f); lineTo(12f, 20f); lineTo(4f, 15.5f); close()
          }, strokePaint)
          canvas.drawPath(Path().apply {
            moveTo(20f, 8f); lineTo(12f, 12.5f); lineTo(12f, 20f); lineTo(20f, 15.5f); close()
          }, strokePaint)
        }
        MenuIconKind.POWER -> {
          canvas.drawArc(RectF(5.5f, 5.5f, 18.5f, 18.5f), -60f, 300f, false, strokePaint)
          canvas.drawLine(12f, 3.5f, 12f, 9.5f, strokePaint)
        }
        MenuIconKind.LAYERS -> {
          canvas.drawPath(Path().apply {
            moveTo(12f, 4f); lineTo(21f, 8.5f); lineTo(12f, 13f); lineTo(3f, 8.5f); close()
          }, strokePaint)
          canvas.drawPath(Path().apply {
            moveTo(3f, 12.5f); lineTo(12f, 17f); lineTo(21f, 12.5f)
          }, strokePaint)
          canvas.drawPath(Path().apply {
            moveTo(3f, 16.5f); lineTo(12f, 21f); lineTo(21f, 16.5f)
          }, strokePaint)
        }
        MenuIconKind.SPARKLE -> {
          canvas.drawPath(Path().apply {
            moveTo(12f, 2f); lineTo(13.8f, 10.2f); lineTo(22f, 12f); lineTo(13.8f, 13.8f)
            lineTo(12f, 22f); lineTo(10.2f, 13.8f); lineTo(2f, 12f); lineTo(10.2f, 10.2f); close()
          }, strokePaint)
        }
        MenuIconKind.TRASH -> {
          canvas.drawLine(8f, 6.5f, 16f, 6.5f, strokePaint)
          canvas.drawPath(Path().apply {
            moveTo(10f, 6.5f); lineTo(10f, 4.5f); lineTo(14f, 4.5f); lineTo(14f, 6.5f)
          }, strokePaint)
          canvas.drawPath(Path().apply {
            moveTo(6f, 6.5f); lineTo(18f, 6.5f); lineTo(17f, 20f); lineTo(7f, 20f); close()
          }, strokePaint)
          canvas.drawLine(10.5f, 10f, 10.5f, 16.5f, strokePaint)
          canvas.drawLine(13.5f, 10f, 13.5f, 16.5f, strokePaint)
        }
        MenuIconKind.CHECK -> {
          canvas.drawPath(Path().apply {
            moveTo(4.5f, 12.5f); lineTo(9.5f, 17.5f); lineTo(19.5f, 6.5f)
          }, strokePaint)
        }
        MenuIconKind.TEXT_LSFG -> {
          fillPaint.textSize = 7.5f
          canvas.drawText("LSFG", 12f, 14.8f, fillPaint)
        }
      }
      canvas.restore()
    }

    private fun drawGear(canvas: Canvas, cx: Float, cy: Float, hole: Float, toothFrom: Float, toothTo: Float) {
      canvas.drawCircle(cx, cy, hole, strokePaint)
      for (deg in 0 until 360 step 45) {
        val rad = Math.toRadians(deg.toDouble())
        val cos = Math.cos(rad).toFloat()
        val sin = Math.sin(rad).toFloat()
        canvas.drawLine(cx + cos * toothFrom, cy + sin * toothFrom, cx + cos * toothTo, cy + sin * toothTo, strokePaint)
      }
    }
  }

  /** One entry of the quick menu's left list: icon, title, description. */
  private fun quickMenuItem(
    icon: MenuIconKind,
    title: String,
    description: String,
    selected: Boolean,
    destructive: Boolean = false,
    onClick: () -> Unit,
  ): LinearLayout {
    val row = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(dp(10), dp(9), dp(10), dp(9))
      background = if (selected) GradientDrawable().apply {
        setColor(Color.rgb(18, 39, 26))
        cornerRadius = dp(12).toFloat()
        setStroke(dp(1), Color.rgb(82, 176, 67))
      } else null
      isClickable = true
      isFocusable = true
    }
    // The icon is drawn as a thin light-green stroke (or the LSFG text);
    // exit is red. Single icon + two text lines, one row — no wrap.
    row.addView(MenuIconView(this, icon, if (destructive) Color.rgb(255, 90, 90) else Color.rgb(155, 230, 154)).apply {
      layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(8) }
    })
    val texts = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    texts.addView(TextView(this).apply {
      text = title
      setTextColor(if (destructive) Color.rgb(255, 90, 90) else if (selected) Color.rgb(155, 230, 154) else Color.WHITE)
      textSize = 14f
      typeface = Typeface.create("sans-serif-medium", if (selected) Typeface.BOLD else Typeface.NORMAL)
      maxLines = 1
      ellipsize = android.text.TextUtils.TruncateAt.END
    })
    texts.addView(TextView(this).apply {
      text = description
      setTextColor(Color.rgb(170, 190, 170))
      textSize = 11f
      maxLines = 1
      ellipsize = android.text.TextUtils.TruncateAt.END
    })
    row.addView(texts)
    row.setOnClickListener { onClick() }
    return row
  }

  /**
   * The quick menu as TWO panels side by side, like the approved reference:
   * the left panel lists every option (title + description, the selected one
   * with a green border); the right panel shows the selected item's submenu.
   * Both panels are translucent (the game shows faintly through the dark
   * background) with a thin green border and rounded corners, and the game
   * stays visible behind them (no dim). While a slider is dragged, both
   * panels fade to fully transparent except the slider's own row, so the
   * effect is visible on the game in real time; on release the menu fades
   * back to its translucency. Rows are compact single lines with thin
   * dividers (no cards), so nothing is cut in half or overlaps while
   * scrolling (#1081 video).
   */
  private fun showQuickPanel() {
    val prefs = AppPrefs(this)
    var dialog: AlertDialog? = null
    fun dismissPanel() { dialog?.dismiss() }

    val modes = listOf(UPSCALE_BILINEAR, UPSCALE_SGSR, UPSCALE_FSR)
    val modeNames = listOf("Bilinear", "SGSR1", "FidelityFX FSR 1.0")
    fun refreshGraphics() {
      nativeSetUpscale(modes.indexOf(prefs.upscaleFilter).coerceAtLeast(0))
      nativeSetCas(prefs.cas, prefs.casSharpness)
      nativeSetNis(prefs.nis, prefs.nisSharpness)
      nativeSetPostFx(
        prefs.postfxEnabled, prefs.postfxBloom, prefs.postfxBloomThreshold, prefs.postfxBloomStrength,
        prefs.postfxVibrance, prefs.postfxVibranceStrength,
        prefs.postfxColor, prefs.postfxSaturation, prefs.postfxContrast, prefs.postfxTemperature, prefs.postfxVignette,
      )
    }

    // --- ReShade shader download (ReshadeShaders.kt) ---
    // The download runs on a background thread and outlives the menu: its
    // progress views are kept here while the postfx submenu is showing, and
    // postfxRows is built after showSubmenu (it calls showSubmenuRef), so
    // the submenu reaches it through this reference, like showSubmenuRef.
    var postfxStatusView: TextView? = null
    var postfxProgressView: ProgressBar? = null
    // ReShade FX runtime list: structure signature (effect files +
    // technique names + enabled flags) of the last dynamic list built;
    // the poll rebuilds the submenu only when it changes, never on
    // uniform-value changes (a rebuild mid-drag would drop the drag).
    var reshadeListSignature: String? = null
    var reshadePolling = false
    // True while the submenu shows the loading/status note instead of
    // the dynamic list: the poll rebuilds the submenu when the list
    // finally appears (or fails for good).
    var reshadeWaiting = false
    // True while "Atualizar lista de efeitos" is retrying the runtime
    // creation: the status line shows a transient state until the
    // retry returns and the submenu is rebuilt with the fresh status.
    var reshadeRetrying = false
    lateinit var postfxRowsRef: (LinearLayout) -> Unit

    // --- the two panels ---
    // Translucent like the reference image: the dark background lets the
    // game show faintly through (alpha 215/255), it is neither opaque nor
    // fully transparent. While a slider is dragged they fade to fully
    // transparent instead (see setMenuDimmed).
    val panelBgAlpha = 215
    fun panelBackground() = GradientDrawable().apply {
      setColor(Color.argb(panelBgAlpha, 15, 18, 16))
      cornerRadius = dp(18).toFloat()
      setStroke(dp(1), Color.rgb(48, 112, 58))
    }
    val leftPanel = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      background = panelBackground()
      setPadding(dp(14), dp(12), dp(14), dp(12))
    }
    val rightPanelBg = panelBackground()
    val rightPanel = LinearLayout(this).apply {
      orientation = LinearLayout.VERTICAL
      background = rightPanelBg
      setPadding(dp(14), dp(12), dp(14), dp(12))
    }
    val root = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    root.addView(leftPanel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.42f))
    root.addView(View(this), LinearLayout.LayoutParams(dp(12), ViewGroup.LayoutParams.MATCH_PARENT))
    root.addView(rightPanel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.58f))

    // Left panel header: the X sphere + "HakuX FSR • Menu rápido".
    val leftHeader = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    leftHeader.addView(XboxSphereView(this).apply {
      layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply { rightMargin = dp(10) }
    })
    leftHeader.addView(TextView(this).apply {
      text = "HakuX FSR • Menu rápido"
      setTextColor(Color.WHITE)
      textSize = 16f
      typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
      maxLines = 1
      ellipsize = android.text.TextUtils.TruncateAt.END
      layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    })
    leftPanel.addView(leftHeader)
    // Blue glow line under the header (the reference menu's blue edge).
    leftPanel.addView(View(this).apply {
      setBackgroundColor(Color.rgb(61, 123, 255))
      alpha = 0.8f
    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2)).apply {
      topMargin = dp(8)
      bottomMargin = dp(8)
    })
    val leftScroll = ScrollView(this).apply {
      overScrollMode = View.OVER_SCROLL_NEVER
      isVerticalScrollBarEnabled = false
    }
    val leftItems = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    leftScroll.addView(leftItems)
    leftPanel.addView(leftScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

    // Right panel header: submenu icon + title + the X that closes the menu.
    val rightHeader = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    // The submenu's icon (gear / LSFG text / info): swapped on selection.
    val rightIcon = MenuIconView(this, MenuIconKind.GEAR).apply {
      layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { rightMargin = dp(8) }
    }
    val rightTitle = TextView(this).apply {
      setTextColor(Color.WHITE)
      textSize = 16f
      typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
      maxLines = 1
      ellipsize = android.text.TextUtils.TruncateAt.END
      layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    val rightClose = TextView(this).apply {
      text = "✕"
      setTextColor(Color.WHITE)
      textSize = 16f
      gravity = Gravity.CENTER
      background = GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        cornerRadius = dp(16).toFloat()
        setStroke(dp(1), Color.rgb(120, 130, 120))
      }
      setPadding(dp(8), dp(4), dp(8), dp(4))
      isClickable = true
      isFocusable = true
      setOnClickListener { dismissPanel() }
    }
    rightHeader.addView(rightIcon)
    rightHeader.addView(rightTitle)
    rightHeader.addView(rightClose)
    rightPanel.addView(rightHeader)
    rightPanel.addView(View(this).apply {
      setBackgroundColor(Color.rgb(61, 123, 255))
      alpha = 0.8f
    }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2)).apply {
      topMargin = dp(8)
      bottomMargin = dp(8)
    })
    val rightScroll = ScrollView(this).apply {
      overScrollMode = View.OVER_SCROLL_NEVER
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        verticalScrollbarThumbDrawable = GradientDrawable().apply {
          setColor(Color.rgb(82, 176, 67))
          cornerRadius = dp(2).toFloat()
        }
      }
    }
    val rightContent = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    rightScroll.addView(rightContent)
    rightPanel.addView(rightScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

    // Right panel footer (graphics submenu only): reset / apply.
    val rightFooter = LinearLayout(this).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
    }
    // A footer button: a thin-stroke icon + label, in a bordered pill
    // (reset) or a filled green pill (apply).
    fun footerButton(label: String, kind: MenuIconKind, filled: Boolean): LinearLayout {
      val button = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        setPadding(dp(8), dp(4), dp(8), dp(4))
        background = GradientDrawable().apply {
          if (filled) setColor(Color.rgb(82, 176, 67)) else setColor(Color.TRANSPARENT)
          cornerRadius = dp(12).toFloat()
          if (!filled) setStroke(dp(1), Color.rgb(82, 176, 67))
        }
        isClickable = true
        isFocusable = true
      }
      button.addView(MenuIconView(this, kind, if (filled) Color.WHITE else Color.rgb(155, 230, 154)).apply {
        layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { rightMargin = dp(6) }
      })
      button.addView(TextView(this).apply {
        text = label
        setTextColor(if (filled) Color.WHITE else Color.rgb(155, 230, 154))
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        maxLines = 1
      })
      return button
    }
    val resetButton = footerButton("Redefinir padrões", MenuIconKind.TRASH, false)
    val applyButton = footerButton("Aplicar", MenuIconKind.CHECK, true)
    rightFooter.addView(resetButton, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(8) })
    rightFooter.addView(applyButton, LinearLayout.LayoutParams(0, dp(48), 1f))
    rightPanel.addView(rightFooter, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

    // --- fading the menu out while a slider is dragged ---
    // Everything fades except the slider row being dragged, so the effect
    // (NIS/CAS apply live) is visible on the game behind it in real time.
    // On release the menu fades back in with a short smooth transition.
    var dragDimmed = false
    var bgAnimator: ValueAnimator? = null
    fun setMenuDimmed(dimmed: Boolean, activeRow: View?) {
      if (dimmed == dragDimmed) return
      dragDimmed = dimmed
      if (dialog?.isShowing != true) return
      val target = if (dimmed) 0f else 1f
      val duration = 180L
      leftPanel.animate().alpha(target).setDuration(duration).start()
      bgAnimator?.cancel()
      bgAnimator = ValueAnimator.ofInt(if (dimmed) panelBgAlpha else 0, if (dimmed) 0 else panelBgAlpha).apply {
        this.duration = duration
        addUpdateListener { rightPanelBg.alpha = it.animatedValue as Int }
        start()
      }
      rightHeader.animate().alpha(target).setDuration(duration).start()
      rightFooter.animate().alpha(target).setDuration(duration).start()
      rightScroll.isVerticalScrollBarEnabled = !dimmed
      for (i in 0 until rightContent.childCount) {
        val child = rightContent.getChildAt(i)
        val keep = child === activeRow ||
          (child.tag == "divider" && i > 0 && rightContent.getChildAt(i - 1) === activeRow)
        child.animate().alpha(if (keep) 1f else target).setDuration(duration).start()
      }
    }

    // --- submenus (right panel) ---
    fun graphicsRows(container: LinearLayout) {
      lateinit var scaleRow: SliderRow
      scaleRow = makeSliderRow(
        title = "Escala de resolução",
        initial = prefs.renderScaleHalfSteps - 1,
        max = 15,
        valueLabel = { progress ->
          String.format(java.util.Locale.getDefault(), "%.1fx", (progress + 1) / 2f)
        },
        startLabel = "0,5x",
        endLabel = "8,0x",
        onValueChange = { prefs.renderScaleHalfSteps = it + 1 },
        onDragStart = { setMenuDimmed(true, scaleRow.view) },
        onDragEnd = { setMenuDimmed(false, null) },
      )
      addQuickRow(container, scaleRow.view)
      lateinit var upscaleRow: CycleRow
      upscaleRow = quickCycle(
        "Filtro de imagem",
        modeNames[modes.indexOf(prefs.upscaleFilter).coerceAtLeast(0)],
      ) {
        val next = (modes.indexOf(prefs.upscaleFilter).coerceAtLeast(0) + 1) % modes.size
        prefs.upscaleFilter = modes[next]
        refreshGraphics()
        upscaleRow.valueView.text = modeNames[next]
      }
      addQuickRow(container, upscaleRow.view)
      lateinit var nisRow: SliderRow
      addQuickRow(container, quickSwitch(
        "NIS",
        prefs.nis,
      ) { on ->
        prefs.nis = on
        refreshGraphics()
        nisRow.setEnabled(on)
      }.view)
      nisRow = makeSliderRow(
        title = "Nitidez NIS",
        initial = (prefs.nisSharpness * 100f).toInt().coerceIn(0, 100),
        max = 100,
        valueLabel = { "$it%" },
        startLabel = "0%",
        endLabel = "100%",
        enabled = prefs.nis,
        onValueChange = {
          prefs.nisSharpness = it / 100f
          refreshGraphics()
        },
        onDragStart = { setMenuDimmed(true, nisRow.view) },
        onDragEnd = { setMenuDimmed(false, null) },
      )
      addQuickRow(container, nisRow.view)
      lateinit var casRow: SliderRow
      addQuickRow(container, quickSwitch(
        "CAS",
        prefs.cas,
      ) { on ->
        prefs.cas = on
        refreshGraphics()
        casRow.setEnabled(on)
      }.view)
      casRow = makeSliderRow(
        title = "Intensidade CAS",
        initial = (prefs.casSharpness * 10f).toInt().coerceIn(0, 20),
        max = 20,
        valueLabel = { "%.1f".format(java.util.Locale.US, it / 10f) },
        startLabel = "0,0",
        endLabel = "2,0",
        enabled = prefs.cas,
        onValueChange = {
          prefs.casSharpness = it / 10f
          refreshGraphics()
        },
        onDragStart = { setMenuDimmed(true, casRow.view) },
        onDragEnd = { setMenuDimmed(false, null) },
      )
      addQuickRow(container, casRow.view)
      lateinit var anisoRow: SliderRow
      val anisoLevels = listOf(1, 2, 4, 8, 16)
      addQuickRow(container, quickSwitch(
        "Filtro anisotrópico",
        prefs.anisotropyEnabled,
      ) { on ->
        prefs.anisotropyEnabled = on
        anisoRow.setEnabled(on)
      }.view)
      anisoRow = makeSliderRow(
        title = "Nível anisotrópico",
        initial = anisoLevels.indexOf(prefs.anisotropyLevel).coerceAtLeast(0),
        max = anisoLevels.lastIndex,
        valueLabel = { "${anisoLevels[it.coerceIn(0, anisoLevels.lastIndex)]}x" },
        startLabel = "1x",
        endLabel = "16x",
        enabled = prefs.anisotropyEnabled,
        // Anisotropy has no live native setter: it is a launch argument
        // (aniso=/aniso_level=), so it still applies on the next game start.
        onValueChange = { prefs.anisotropyLevel = anisoLevels[it.coerceIn(0, anisoLevels.lastIndex)] },
        onDragStart = { setMenuDimmed(true, anisoRow.view) },
        onDragEnd = { setMenuDimmed(false, null) },
      )
      addQuickRow(container, anisoRow.view)
    }

    fun lsfgRows(container: LinearLayout) {
      addQuickRow(container, quickSwitch(
        "Geração de quadros LSFG",
        prefs.lsfgEnabled,
      ) { prefs.lsfgEnabled = it }.view)
      lateinit var lsfgMultiplierRow: CycleRow
      lsfgMultiplierRow = quickCycle(
        "Multiplicador de quadros",
        "${prefs.lsfgMultiplier}×",
      ) {
        val next = if (prefs.lsfgMultiplier >= 4) 2 else prefs.lsfgMultiplier + 1
        prefs.lsfgMultiplier = next
        lsfgMultiplierRow.valueView.text = "${next}×"
      }
      addQuickRow(container, lsfgMultiplierRow.view)
      lateinit var lsfgModeRow: CycleRow
      lsfgModeRow = quickCycle(
        "Modo de desempenho",
        if (prefs.lsfgPerformanceMode) "Desempenho" else "Qualidade",
      ) {
        prefs.lsfgPerformanceMode = !prefs.lsfgPerformanceMode
        lsfgModeRow.valueView.text = if (prefs.lsfgPerformanceMode) "Desempenho" else "Qualidade"
      }
      addQuickRow(container, lsfgModeRow.view)
      val flowValues = listOf(25, 50, 75, 100)
      lateinit var flowRow: SliderRow
      flowRow = makeSliderRow(
        title = "Flow Scale",
        initial = flowValues.indexOf(prefs.lsfgFlowScalePercent).coerceAtLeast(0),
        max = flowValues.lastIndex,
        valueLabel = { "${flowValues[it.coerceIn(0, flowValues.lastIndex)]}%" },
        startLabel = "25%",
        endLabel = "100%",
        onValueChange = { prefs.lsfgFlowScalePercent = flowValues[it.coerceIn(0, flowValues.lastIndex)] },
        onDragStart = { setMenuDimmed(true, flowRow.view) },
        onDragEnd = { setMenuDimmed(false, null) },
      )
      addQuickRow(container, flowRow.view)
    }

    fun overlayRows(container: LinearLayout) {
      val overlayPrefs = getSharedPreferences(AppPrefs.NAME, Context.MODE_PRIVATE)
      data class OverlayChoice(val title: String, val key: String, val default: Boolean)
      val overlayChoices = listOf(
        OverlayChoice("FPS e tempo de quadro", "show_fps", true),
        OverlayChoice("Uso de RAM", "overlay_show_ram", false),
        OverlayChoice("FSR", "overlay_show_fsr", true),
        OverlayChoice("NIS", "overlay_show_nis", true),
        OverlayChoice("CAS", "overlay_show_cas", true),
        OverlayChoice("GPU e diagnóstico", "overlay_show_gpu", true),
        OverlayChoice("Overlay do LSFG", "overlay_show_lsfg", true),
        OverlayChoice("Texturas personalizadas", "overlay_show_custom_tex", true),
      )
      val overlayRows = mutableListOf<SwitchRow>()
      var hitchesRow: SwitchRow? = null
      addQuickRow(container, quickAction("Ativar todas") {
        overlayChoices.forEach { overlayPrefs.edit().putBoolean(it.key, true).apply() }
        if (BuildConfig.DEBUG) overlayPrefs.edit().putBoolean(PREF_SHOW_HITCHES, true).apply()
        overlayRows.forEach { it.setChecked(true) }
        hitchesRow?.setChecked(true)
        reloadOverlayPreferences()
      })
      addQuickRow(container, quickAction("Desativar todas") {
        overlayChoices.forEach { overlayPrefs.edit().putBoolean(it.key, false).apply() }
        if (BuildConfig.DEBUG) overlayPrefs.edit().putBoolean(PREF_SHOW_HITCHES, false).apply()
        overlayRows.forEach { it.setChecked(false) }
        hitchesRow?.setChecked(false)
        reloadOverlayPreferences()
      })
      for (choice in overlayChoices) {
        val row = quickSwitch(choice.title, overlayPrefs.getBoolean(choice.key, choice.default)) { on ->
          overlayPrefs.edit().putBoolean(choice.key, on).apply()
          reloadOverlayPreferences()
        }
        overlayRows += row
        addQuickRow(container, row.view)
      }
      if (BuildConfig.DEBUG) {
        hitchesRow = quickSwitch(
          "Monitor de travamentos",
          overlayPrefs.getBoolean(PREF_SHOW_HITCHES, true),
        ) { on ->
          overlayPrefs.edit().putBoolean(PREF_SHOW_HITCHES, on).apply()
          reloadOverlayPreferences()
        }
        addQuickRow(container, hitchesRow.view)
      }
    }

    // --- the left menu ---
    data class MenuEntry(val id: String, val icon: MenuIconKind, val title: String, val description: String, val destructive: Boolean = false)
    fun buildEntries(): List<MenuEntry> {
      val shown = controlsShown ?: !hasGamepad()
      return buildList {
        add(MenuEntry("edit", MenuIconKind.CHIP, getString(R.string.overlay_menu_edit), "Posição e tamanho dos controles"))
        add(MenuEntry("showControls", MenuIconKind.DIAMOND, "Mostrar controles", if (shown) "Ocultar os controles na tela" else "Mostrar os controles na tela"))
        add(MenuEntry("players", MenuIconKind.GEAR_PLUS, getString(R.string.overlay_menu_controllers), "Configurar jogadores conectados"))
        add(MenuEntry("overlay", MenuIconKind.INFO, "Informações na tela", "FPS, RAM, FSR, NIS, CAS, GPU e texturas"))
        add(MenuEntry("graphics", MenuIconKind.MONITOR, "Imagem e gráficos", "FSR 1.0, CAS, NIS, resolução e filtros"))
        add(MenuEntry("postfx", MenuIconKind.SPARKLE, "Pós-processamento", "ReShade: efeitos .fx com parâmetros"))
        add(MenuEntry("lsfg", MenuIconKind.TEXT_LSFG, "LSFG • Geração de quadros", "Multiplicador, desempenho e Flow Scale"))
        if (nativeStatesAvailable()) {
          add(MenuEntry("save", MenuIconKind.DOWNLOAD, getString(R.string.overlay_menu_save_state), "Salvar o progresso em um slot"))
          add(MenuEntry("load", MenuIconKind.UP_ARROW, getString(R.string.overlay_menu_load_state), "Carregar ou excluir um estado salvo"))
        }
        if (discUri != null && !gameKey().startsWith("path:")) {
          add(MenuEntry("mods", MenuIconKind.CUBE, "Baixar mods e patches", "Conteúdo compatível deste jogo"))
        }
        if (runCheats.isNotEmpty()) {
          add(MenuEntry("cheats", MenuIconKind.SPARKLE, getString(R.string.overlay_menu_cheats), "Ativar ou desativar trapaças do jogo"))
        }
        val exit = if (launchedExternally) R.string.overlay_menu_exit_frontend else R.string.overlay_menu_exit
        add(MenuEntry("exit", MenuIconKind.POWER, getString(exit), "Fechar o jogo", destructive = true))
      }
    }

    var selectedId = "graphics"
    // onMenuEntry and showSubmenu call each other, but a local function is
    // only visible after its declaration: the calls from onMenuEntry go
    // through this reference, assigned right after showSubmenu is declared.
    lateinit var showSubmenuRef: (String) -> Unit
    fun onMenuEntry(entry: MenuEntry) {
      when (entry.id) {
        "graphics", "lsfg", "overlay", "postfx" -> showSubmenuRef(entry.id)
        "showControls" -> {
          val on = !(controlsShown ?: !hasGamepad())
          controlsShown = on
          updateControllerVisibility()
          showSubmenuRef(selectedId)
        }
        "edit" -> { editControls(); dismissPanel() }
        "players" -> { showPlayers(); dismissPanel() }
        "save" -> { saveStates.showSlots(save = true); dismissPanel() }
        "load" -> { saveStates.showSlots(save = false); dismissPanel() }
        "mods" -> { downloadModsForCurrentGame(); dismissPanel() }
        "cheats" -> { showCheats(); dismissPanel() }
        "exit" -> { exitGame(); dismissPanel() }
      }
    }

    fun showSubmenu(id: String) {
      selectedId = id
      leftItems.removeAllViews()
      for (entry in buildEntries()) {
        leftItems.addView(quickMenuItem(entry.icon, entry.title, entry.description, entry.id == selectedId, entry.destructive) {
          onMenuEntry(entry)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })
      }
      rightContent.removeAllViews()
      when (id) {
        "graphics" -> {
          rightIcon.kind = MenuIconKind.GEAR
          rightTitle.text = "Imagem e gráficos"
          graphicsRows(rightContent)
          rightFooter.visibility = View.VISIBLE
        }
        "lsfg" -> {
          rightIcon.kind = MenuIconKind.TEXT_LSFG
          rightTitle.text = "LSFG • Geração de quadros"
          lsfgRows(rightContent)
          rightFooter.visibility = View.GONE
        }
        "overlay" -> {
          rightIcon.kind = MenuIconKind.INFO
          rightTitle.text = "Informações na tela"
          overlayRows(rightContent)
          rightFooter.visibility = View.GONE
        }
        "postfx" -> {
          rightIcon.kind = MenuIconKind.SPARKLE
          rightTitle.text = "Pós-processamento"
          postfxRowsRef(rightContent)
          rightFooter.visibility = View.VISIBLE
        }
      }
    }
    showSubmenuRef = ::showSubmenu

    // --- ReShade post-processing submenu (right panel) ---
    // The official shader packs download automatically on first opening
    // (ReshadeShaders.kt): no file or folder picker, ever. While the
    // download runs, the status and progress update in place; when it
    // finishes, the submenu rebuilds (effects, or the error + retry).
    fun refreshPostfxDownloadUi() {
      if (selectedId != "postfx" || dialog?.isShowing != true) return
      postfxStatusView?.text = ReshadeShaders.progressText()
      postfxProgressView?.let { bar ->
        if (ReshadeShaders.totalMB > 0) {
          bar.isIndeterminate = false
          bar.max = 100
          bar.progress = ((ReshadeShaders.downloadedMB / ReshadeShaders.totalMB) * 100).toInt().coerceIn(0, 100)
        } else {
          bar.isIndeterminate = true
        }
      }
      if (ReshadeShaders.state == ReshadeShaders.State.INSTALLED ||
          ReshadeShaders.state == ReshadeShaders.State.FAILED) {
        if (ReshadeShaders.state == ReshadeShaders.State.INSTALLED) {
          // Fresh shaders on disk: (re)create the runtime if it never
          // started, and recompile the effects, so the list appears
          // without restarting the game.
          try { nativeReshadeRetryCreate() } catch (e: UnsatisfiedLinkError) { }
          try { nativeReshadeReloadEffects() } catch (e: UnsatisfiedLinkError) { }
        }
        showSubmenuRef("postfx")
      }
    }
    fun startReshadeDownload() {
      ReshadeShaders.install(
        this,
        onUpdate = { runOnUiThread { refreshPostfxDownloadUi() } },
        onDone = { runOnUiThread { refreshPostfxDownloadUi() } },
      )
    }
    // Download UI (status + progress bar + retry): used both on first
    // install and while a re-download runs with shaders already
    // installed. postfxStatusView/postfxProgressView are kept so the
    // background download can update them in place.
    fun postfxDownloadRows(container: LinearLayout) {
      addQuickRow(container, TextView(this).apply {
        text = "Os shaders do ReShade são baixados automaticamente e instalados no armazenamento do app — não é preciso escolher nenhum arquivo."
        setTextColor(Color.rgb(184, 232, 184))
        textSize = 14f
        setPadding(dp(4), dp(6), dp(4), dp(6))
      })
      val statusView = TextView(this).apply {
        text = ReshadeShaders.progressText()
        setTextColor(Color.rgb(155, 230, 154))
        textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setPadding(dp(4), dp(6), dp(4), dp(6))
      }
      addQuickRow(container, statusView)
      val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
          leftMargin = dp(4)
          rightMargin = dp(4)
          topMargin = dp(4)
          bottomMargin = dp(4)
        }
      }
      addQuickRow(container, progress)
      postfxStatusView = statusView
      postfxProgressView = progress
      if (ReshadeShaders.state == ReshadeShaders.State.FAILED) {
        val retry = footerButton("Tentar novamente", MenuIconKind.CHECK, true)
        retry.setOnClickListener { startReshadeDownload() }
        addQuickRow(container, retry)
      } else if (ReshadeShaders.state != ReshadeShaders.State.DOWNLOADING) {
        startReshadeDownload()
      }
    }

    // Structure signature of a runtime effect list (effect files +
    // technique names + enabled flags). Uniform values are excluded on
    // purpose: a slider drag changes them, and rebuilding the submenu
    // on every drag step would drop the drag.
    fun reshadeSignature(list: JSONObject): String {
      val sb = StringBuilder()
      val effects = list.optJSONArray("effects") ?: return ""
      for (ei in 0 until effects.length()) {
        val effect = effects.optJSONObject(ei) ?: continue
        sb.append(effect.optString("file")).append(':')
        val techniques = effect.optJSONArray("techniques") ?: continue
        for (ti in 0 until techniques.length()) {
          val tech = techniques.optJSONObject(ti) ?: continue
          sb.append(tech.optString("name")).append('=')
            .append(if (tech.optBoolean("enabled", false)) '1' else '0').append(',')
        }
        sb.append(';')
      }
      return sb.toString()
    }

    // While the FX runtime is still compiling its effects, re-query the
    // list once a second and rebuild the submenu when it appears (or
    // its structure changes). Stops by itself when the submenu closes
    // or the list is ready; the native rows stay usable meanwhile.
    fun refreshPostfxRuntimeUi() {
      if (selectedId != "postfx" || dialog?.isShowing != true) {
        reshadePolling = false
        return
      }
      val json = try { nativeReshadeList() } catch (e: UnsatisfiedLinkError) { null }
      val list = try { json?.let { JSONObject(it) } } catch (e: Exception) { null }
      val status = list?.optString("status", "")
      // Stop polling once the list is settled: ready (with or without
      // effects) or failed for good. While "carregando", keep polling.
      if (list != null && (list.optBoolean("ready", false) ||
          status == "falhou" || status == "nao_criado")) {
        reshadePolling = false
        val effects = list.optJSONArray("effects")
        if ((effects != null && effects.length() > 0 &&
            reshadeSignature(list) != reshadeListSignature) || reshadeWaiting) {
          showSubmenuRef("postfx")
        }
        return
      }
      rightContent.postDelayed({ refreshPostfxRuntimeUi() }, 1000)
    }
    // Dynamic ReShade FX runtime rows: the real .fx techniques with
    // their float uniforms, toggle then adjust (same pattern as
    // NIS/CAS). Sliders apply live (JNI set on every step, preset
    // saved once when the drag ends). Depth effects never reach this
    // list: the native side hides them until depth is wired.
    fun postfxRuntimeRows(container: LinearLayout, list: JSONObject) {
      reshadeListSignature = reshadeSignature(list)
      addQuickRow(container, quickSwitch(
        "ReShade",
        prefs.postfxEnabled,
      ) { on ->
        prefs.postfxEnabled = on
        refreshGraphics()
        showSubmenuRef("postfx")
      }.view)
      val effects = list.optJSONArray("effects") ?: return
      for (ei in 0 until effects.length()) {
        val effect = effects.optJSONObject(ei) ?: continue
        val file = effect.optString("file")
        addQuickRow(container, TextView(this).apply {
          text = file
          setTextColor(Color.rgb(155, 230, 154))
          textSize = 14f
          typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
          setPadding(dp(4), dp(10), dp(4), dp(2))
        })
        val techniques = effect.optJSONArray("techniques") ?: continue
        for (ti in 0 until techniques.length()) {
          val tech = techniques.optJSONObject(ti) ?: continue
          val techName = tech.optString("name")
          val enabled = tech.optBoolean("enabled", false)
          addQuickRow(container, quickSwitch(
            techName,
            enabled,
          ) { on ->
            nativeReshadeSetTechnique(file, techName, on)
            showSubmenuRef("postfx")
          }.view)
          val uniforms = tech.optJSONArray("uniforms") ?: continue
          for (ui in 0 until uniforms.length()) {
            val u = uniforms.optJSONObject(ui) ?: continue
            val varName = u.optString("name")
            val label = u.optString("label", varName)
            val min = u.optDouble("min", 0.0).toFloat()
            val max = u.optDouble("max", 1.0).toFloat()
            val value = u.optDouble("value", min.toDouble()).toFloat()
            if (max <= min) continue
            val steps = 1000
            val initial = (((value - min) / (max - min)) * steps).toInt().coerceIn(0, steps)
            lateinit var sliderRow: SliderRow
            sliderRow = makeSliderRow(
              title = label,
              initial = initial,
              max = steps,
              valueLabel = { "%.2f".format(java.util.Locale.US, min + (max - min) * it / steps) },
              startLabel = "%.2f".format(java.util.Locale.US, min),
              endLabel = "%.2f".format(java.util.Locale.US, max),
              enabled = prefs.postfxEnabled && enabled,
              onValueChange = {
                nativeReshadeSetUniform(file, varName, min + (max - min) * it / steps)
              },
              onCommit = { _ -> nativeReshadeSavePreset() },
              onDragStart = { setMenuDimmed(true, sliderRow.view) },
              onDragEnd = { setMenuDimmed(false, null); nativeReshadeSavePreset() },
            )
            addQuickRow(container, sliderRow.view)
          }
        }
      }
      addQuickRow(container, TextView(this).apply {
        text = "Efeitos ReShade (.fx) compilados pelo runtime. Efeitos de profundidade ficam escondidos até a ligação da profundidade. Os 4 efeitos nativos continuam como alternativa quando nenhum efeito do runtime está ativo."
        setTextColor(Color.rgb(184, 232, 184))
        textSize = 13f
        setPadding(dp(4), dp(10), dp(4), dp(6))
      })
    }

    fun postfxRows(container: LinearLayout) {
      if (!ReshadeShaders.isInstalled(this)) {
        postfxDownloadRows(container)
        return
      }
      // A re-download runs with shaders already installed: show its
      // progress instead of the effect rows until it finishes.
      if (ReshadeShaders.state == ReshadeShaders.State.DOWNLOADING) {
        postfxDownloadRows(container)
        return
      }
      // Installed: the FX runtime's dynamic list when it has effects.
      // Two actions are always available: refresh the list (retry the
      // runtime creation / recompile the effects) and re-download the
      // shader packs. While the list is not ready, a status line says
      // why instead of silently showing only the 4 native effects.
      val reshadeJson = try { nativeReshadeList() } catch (e: UnsatisfiedLinkError) { null }
      val reshadeObj = try { reshadeJson?.let { JSONObject(it) } } catch (e: Exception) { null }
      val reshadeStatus = reshadeObj?.optString("status", "")
      val dynamicReady = reshadeObj != null && reshadeObj.optBoolean("ready", false) &&
          (reshadeObj.optJSONArray("effects")?.length() ?: 0) > 0
      if (!dynamicReady) {
        // The native list JSON carries the failure reason ("detail"):
        // show it, so the next test says why the runtime did not load
        // without needing a log.
        val reshadeDetail = reshadeObj?.optString("detail", "")
        val detailText = when (reshadeDetail) {
          "dir_nao_configurado" -> " (pasta não configurada)"
          "shaders_nao_instalados" -> " (shaders não instalados)"
          "dispositivo" -> " (dispositivo Vulkan)"
          "swapchain_imagens" -> " (imagens da tela)"
          "on_init" -> " (falha ao iniciar os efeitos)"
          else -> ""
        }
        val statusText = when {
          reshadeRetrying -> "A tentar criar o runtime ReShade…"
          reshadeObj == null -> "Lista de efeitos indisponível nesta build."
          reshadeStatus == "carregando" -> "A carregar os efeitos ReShade…"
          reshadeStatus == "nao_criado" -> "Runtime ReShade ainda não carregado$detailText — toque em “Atualizar lista” para tentar de novo."
          reshadeStatus == "falhou" -> "Runtime ReShade não carregou$detailText — toque em “Atualizar lista” para tentar de novo."
          reshadeStatus == "sem_efeitos" -> "Nenhum efeito ReShade encontrado — toque em “Atualizar lista” para recarregar."
          else -> "A carregar os efeitos ReShade…"
        }
        addQuickRow(container, TextView(this).apply {
          text = statusText
          setTextColor(Color.rgb(155, 230, 154))
          textSize = 14f
          typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
          setPadding(dp(4), dp(6), dp(4), dp(6))
        })
        // A re-download that just failed: show the real reason.
        if (ReshadeShaders.state == ReshadeShaders.State.FAILED) {
          addQuickRow(container, TextView(this).apply {
            text = ReshadeShaders.progressText()
            setTextColor(Color.rgb(255, 150, 150))
            textSize = 14f
            setPadding(dp(4), dp(6), dp(4), dp(6))
          })
        }
        reshadeWaiting = true
        if (reshadeStatus == "carregando" && !reshadePolling) {
          reshadePolling = true
          container.postDelayed({ refreshPostfxRuntimeUi() }, 1000)
        }
      } else {
        reshadeWaiting = false
      }
      addQuickRow(container, quickAction("Atualizar lista de efeitos") {
        // Retry only: reload_effects() needs an existing runtime (it
        // returns false with none) and refuses while one is loading,
        // so calling it here could only destroy a runtime the retry
        // just created. Show a transient state while the retry runs,
        // then rebuild: the poll takes over while the list is
        // "carregando".
        reshadeRetrying = true
        showSubmenuRef("postfx")
        container.postDelayed({
          try { nativeReshadeRetryCreate() } catch (e: UnsatisfiedLinkError) { }
          reshadeRetrying = false
          showSubmenuRef("postfx")
        }, 100)
      })
      addQuickRow(container, quickAction("Baixar shaders novamente") {
        startReshadeDownload()
        showSubmenuRef("postfx")
      })
      if (dynamicReady) {
        postfxRuntimeRows(container, reshadeObj!!)
        return
      }
      // Installed: the curated color-only effects, toggle then adjust (the
      // same pattern as NIS/CAS). They apply live; the master switch
      // rebuilds the submenu so the rows enable/disable at once.
      lateinit var bloomThresholdRow: SliderRow
      lateinit var bloomStrengthRow: SliderRow
      lateinit var vibranceStrengthRow: SliderRow
      lateinit var saturationRow: SliderRow
      lateinit var contrastRow: SliderRow
      lateinit var temperatureRow: SliderRow
      lateinit var vignetteRow: SliderRow
      fun setEffectRowsEnabled() {
        val on = prefs.postfxEnabled
        bloomThresholdRow.setEnabled(on && prefs.postfxBloom)
        bloomStrengthRow.setEnabled(on && prefs.postfxBloom)
        vibranceStrengthRow.setEnabled(on && prefs.postfxVibrance)
        saturationRow.setEnabled(on && prefs.postfxColor)
        contrastRow.setEnabled(on && prefs.postfxColor)
        temperatureRow.setEnabled(on && prefs.postfxColor)
        vignetteRow.setEnabled(on && prefs.postfxColor)
      }
      addQuickRow(container, quickSwitch(
        "ReShade",
        prefs.postfxEnabled,
      ) { on ->
        prefs.postfxEnabled = on
        refreshGraphics()
        showSubmenuRef("postfx")
      }.view)
      addQuickRow(container, quickSwitch(
        "Bloom",
        prefs.postfxBloom,
      ) { on ->
        prefs.postfxBloom = on
        refreshGraphics()
        setEffectRowsEnabled()
      }.view)
      bloomThresholdRow = makeSliderRow(
        title = "Limiar do bloom",
        initial = (prefs.postfxBloomThreshold * 100f).toInt().coerceIn(0, 100),
        max = 100,
        valueLabel = { "$it%" },
        startLabel = "0%",
        endLabel = "100%",
        enabled = prefs.postfxEnabled && prefs.postfxBloom,
        onValueChange = {
          prefs.postfxBloomThreshold = it / 100f
          refreshGraphics()
        },
        onDragStart = { setMenuDimmed(true, bloomThresholdRow.view) },
        onDragEnd = { setMenuDimmed(false, null) },
      )
      addQuickRow(container, bloomThresholdRow.view)
      bloomStrengthRow = makeSliderRow(
        title = "Intensidade do bloom",
        initial = (prefs.postfxBloomStrength * 10f).toInt().coerceIn(0, 20),
        max = 20,
        valueLabel = { "%.1f".format(java.util.Locale.US, it / 10f) },
        startLabel = "0,0",
        endLabel = "2,0",
        enabled = prefs.postfxEnabled && prefs.postfxBloom,
        onValueChange = {
          prefs.postfxBloomStrength = it / 10f
          refreshGraphics()
        },
        onDragStart = { setMenuDimmed(true, bloomStrengthRow.view) },
        onDragEnd = { setMenuDimmed(false, null) },
      )
      addQuickRow(container, bloomStrengthRow.view)
      addQuickRow(container, quickSwitch(
        "Vibrância",
        prefs.postfxVibrance,
      ) { on ->
        prefs.postfxVibrance = on
        refreshGraphics()
        setEffectRowsEnabled()
      }.view)
      vibranceStrengthRow = makeSliderRow(
        title = "Intensidade da vibrância",
        initial = (prefs.postfxVibranceStrength * 10f).toInt().coerceIn(0, 20),
        max = 20,
        valueLabel = { "%.1f".format(java.util.Locale.US, it / 10f) },
        startLabel = "0,0",
        endLabel = "2,0",
        enabled = prefs.postfxEnabled && prefs.postfxVibrance,
        onValueChange = {
          prefs.postfxVibranceStrength = it / 10f
          refreshGraphics()
        },
        onDragStart = { setMenuDimmed(true, vibranceStrengthRow.view) },
        onDragEnd = { setMenuDimmed(false, null) },
      )
      addQuickRow(container, vibranceStrengthRow.view)
      addQuickRow(container, quickSwitch(
        "Correção de cor",
        prefs.postfxColor,
      ) { on ->
        prefs.postfxColor = on
        refreshGraphics()
        setEffectRowsEnabled()
      }.view)
      saturationRow = makeSliderRow(
        title = "Saturação",
        initial = (prefs.postfxSaturation * 10f).toInt().coerceIn(0, 20),
        max = 20,
        valueLabel = { "%.1f".format(java.util.Locale.US, it / 10f) },
        startLabel = "0,0",
        endLabel = "2,0",
        enabled = prefs.postfxEnabled && prefs.postfxColor,
        onValueChange = {
          prefs.postfxSaturation = it / 10f
          refreshGraphics()
        },
        onDragStart = { setMenuDimmed(true, saturationRow.view) },
        onDragEnd = { setMenuDimmed(false, null) },
      )
      addQuickRow(container, saturationRow.view)
      contrastRow = makeSliderRow(
        title = "Contraste",
        initial = (prefs.postfxContrast * 10f).toInt().coerceIn(0, 20),
        max = 20,
        valueLabel = { "%.1f".format(java.util.Locale.US, it / 10f) },
        startLabel = "0,0",
        endLabel = "2,0",
        enabled = prefs.postfxEnabled && prefs.postfxColor,
        onValueChange = {
          prefs.postfxContrast = it / 10f
          refreshGraphics()
        },
        onDragStart = { setMenuDimmed(true, contrastRow.view) },
        onDragEnd = { setMenuDimmed(false, null) },
      )
      addQuickRow(container, contrastRow.view)
      temperatureRow = makeSliderRow(
        title = "Temperatura",
        initial = ((prefs.postfxTemperature + 1.0f) * 10f).toInt().coerceIn(0, 20),
        max = 20,
        valueLabel = { "%.1f".format(java.util.Locale.US, (it - 10) / 10f) },
        startLabel = "-1,0",
        endLabel = "+1,0",
        enabled = prefs.postfxEnabled && prefs.postfxColor,
        onValueChange = {
          prefs.postfxTemperature = (it - 10) / 10f
          refreshGraphics()
        },
        onDragStart = { setMenuDimmed(true, temperatureRow.view) },
        onDragEnd = { setMenuDimmed(false, null) },
      )
      addQuickRow(container, temperatureRow.view)
      vignetteRow = makeSliderRow(
        title = "Vinheta",
        initial = (prefs.postfxVignette * 10f).toInt().coerceIn(0, 10),
        max = 10,
        valueLabel = { "%.1f".format(java.util.Locale.US, it / 10f) },
        startLabel = "0,0",
        endLabel = "1,0",
        enabled = prefs.postfxEnabled && prefs.postfxColor,
        onValueChange = {
          prefs.postfxVignette = it / 10f
          refreshGraphics()
        },
        onDragStart = { setMenuDimmed(true, vignetteRow.view) },
        onDragEnd = { setMenuDimmed(false, null) },
      )
      addQuickRow(container, vignetteRow.view)
      addQuickRow(container, TextView(this).apply {
        text = "Efeitos de cor nativos — a alternativa quando o runtime ReShade não está ativo. Os efeitos .fx aparecem acima quando o runtime carrega; toque em “Atualizar lista” para tentar de novo."
        setTextColor(Color.rgb(184, 232, 184))
        textSize = 13f
        setPadding(dp(4), dp(10), dp(4), dp(6))
      })
    }
    postfxRowsRef = ::postfxRows

    resetButton.setOnClickListener {
      prefs.renderScaleHalfSteps = DEFAULT_SCALE * 2
      prefs.upscaleFilter = UPSCALE_BILINEAR
      prefs.nis = false
      prefs.nisSharpness = 0.5f
      prefs.cas = true
      prefs.casSharpness = 1.8f
      prefs.anisotropyEnabled = true
      prefs.anisotropyLevel = 16
      prefs.postfxEnabled = false
      prefs.postfxBloom = false
      prefs.postfxBloomThreshold = 0.75f
      prefs.postfxBloomStrength = 0.6f
      prefs.postfxVibrance = false
      prefs.postfxVibranceStrength = 0.5f
      prefs.postfxColor = false
      prefs.postfxSaturation = 1.0f
      prefs.postfxContrast = 1.0f
      prefs.postfxTemperature = 0.0f
      prefs.postfxVignette = 0.0f
      // Runtime effects too: all techniques off, uniforms to defaults.
      try { nativeReshadeReset() } catch (e: UnsatisfiedLinkError) { }
      refreshGraphics()
      showSubmenu(selectedId)
    }
    applyButton.setOnClickListener { dismissPanel() }

    showSubmenu("graphics")

    dialog = showMenuDialog(AlertDialog.Builder(this).setView(root))
    dialog.window?.apply {
      setBackgroundDrawableResource(android.R.color.transparent)
      setGravity(Gravity.CENTER)
      clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
      val metrics = resources.displayMetrics
      val width = (metrics.widthPixels * 0.88f).toInt().coerceIn(dp(620), dp(1100))
      val height = (metrics.heightPixels * 0.92f).toInt()
      setLayout(width, height)
    }
  }

  private fun showMenu() {
    if (editorBar != null) return
    showQuickPanel()
  }




  /** The players and their currently assigned controllers. */
  /** The players the core has a controller plugged in for (bit n: player n + 1). */
  private var plugged = 1

  /**
   * The players' controllers plugged in and pulled out as the connected ones
   * and the controller settings change: player 1 and each player a
   * connected controller plays as (the router's assignment).
   */
  private fun syncPads() {
    val r = router ?: return
    var mask = 1
    for (p in r.assignment.values) mask = mask or (1 shl p)
    if (mask != plugged) {
      plugged = mask
      nativeSetPads(mask)
    }
  }

  /**
   * The menu's Controllers: which controller plays as which player, changed
   * at once (and kept, as the settings' Players), its controller plugged in
   * or pulled out at once as well.
   */
  private fun showPlayers() {
    val r = router ?: return
    val config = Controllers.load(this)
    val devices = Controllers.connected()
    val byId = devices.associateBy { it.id }
    val entries = (0 until Controllers.PLAYERS).map { p ->
      val slot = config.slots[p]
      val device = r.assignment.entries.firstOrNull { it.value == p }?.let { byId[it.key]?.name }
      val status = when (slot.mode) {
        PlayerSlot.OFF -> getString(R.string.controllers_off)
        PlayerSlot.DEVICE -> device ?: getString(R.string.controllers_not_connected, slot.name)
        else -> device?.let { getString(R.string.controllers_auto_is, it) } ?: getString(R.string.controllers_auto)
      }
      getString(R.string.controllers_player, p + 1) to status
    }
    showSeriesXMenu("Jogadores e controles", entries) { pickController(it, config, devices) }
  }

  private fun pickController(player: Int, config: Controllers.Config, devices: List<InputDevice>) {
    val options = mutableListOf(PlayerSlot() to getString(R.string.controllers_auto))
    for (device in devices) options += PlayerSlot(PlayerSlot.DEVICE, Controllers.unitKey(device), device.name ?: "") to (device.name ?: "?")
    if (player > 0) options += PlayerSlot(PlayerSlot.OFF) to getString(R.string.controllers_off)
    showSeriesXChoices(getString(R.string.controllers_player, player + 1),
      options.map { it.second }, options.indexOfFirst { it.first == config.slots[player] }.coerceAtLeast(0)) { index ->
      val slot = options[index].first
      val slots = config.slots.mapIndexed { p, current ->
        when {
          p == player -> slot
          slot.mode == PlayerSlot.DEVICE && current.mode == PlayerSlot.DEVICE && current.key == slot.key -> PlayerSlot()
          else -> current
        }
      }
      Controllers.save(this, config.copy(slots = slots))
      router?.reload()
      syncPads()
    }
  }

  /** The layout editor over the running game (input to the game pauses meanwhile). */
  private fun editControls() {
    val overlay = onScreenController ?: return
    overlay.minimal = false
    overlay.editing = true
    val bar = OverlayEditorBar(this, overlay) { closeEditor() }
    val params = RelativeLayout.LayoutParams(
      RelativeLayout.LayoutParams.WRAP_CONTENT,
      RelativeLayout.LayoutParams.WRAP_CONTENT,
    ).apply {
      addRule(RelativeLayout.ALIGN_PARENT_TOP)
      addRule(RelativeLayout.CENTER_HORIZONTAL)
    }
    mLayout?.addView(bar, params)
    editorBar = bar
  }

  /** A frontend (ES-DE...) launched the game: there's no library to go back to. */
  private val launchedExternally
    get() = intent.getBooleanExtra(LauncherActivity.EXTRA_LAUNCHED_EXTERNALLY, false)

  /**
   * The game closes: back to the frontend that launched it (Android shows
   * what was under the game, its own task or this one), or to the library.
   * The core keeps its state in this process for one run, so the process
   * goes with the game.
   */
  private var exitStarted = false

  private fun exitGame() {
    if (exitStarted) return
    exitStarted = true

    /* Return to the library immediately. SAF export may take a long time for
     * large dumps and must never gate navigation away from the running game. */
    if (!launchedExternally) {
      startActivity(
        Intent(this, LauncherActivity::class.java)
          .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
      )
    }

    val appContext = applicationContext
    val dumpDestination = AppPrefs(this).textureDumpFolderUri
    if (dumpDestination != null) {
      Thread({
        try {
          val count = com.rfandango.haku_x.data.Storage.exportTextureDumps(
            appContext, dumpDestination
          )
          Log.i(TAG, "texture dump: exported $count file(s) to selected folder")
        } catch (error: Throwable) {
          Log.e(TAG, "texture dump: automatic export failed", error)
        }
      }, "hakuX-exit-export").start()
    }

    /* Do not wait for SAF I/O before navigating or tear down the process
     * forcibly; SDL must release its own surface through the normal lifecycle. */
    finish()
  }

  /**
   * The same disc again in a new core process, booting the XBE the title
   * launched (the core saved its launch data page). RelaunchActivity, in the
   * main process, starts it once this process is gone, showing the frame on
   * screen now (copied from the surface) until the new core shows its own.
   */
  private var relaunching = false

  private fun relaunchCore() {
    if (relaunching) return
    relaunching = true
    Log.i(TAG, "relaunch: the title launched another XBE; starting the core again")
    val surface = mSurface
    if (surface != null && surface.width > 0 && surface.height > 0) {
      val frame = Bitmap.createBitmap(surface.width, surface.height, Bitmap.Config.ARGB_8888)
      val timeout = Runnable { startRelaunch() }
      try {
        PixelCopy.request(surface, frame, { result ->
          fpsHandler.removeCallbacks(timeout)
          if (result != PixelCopy.SUCCESS) {
            startRelaunch()
          } else {
            Thread {
              val file = RelaunchActivity.heldFrame(this)
              runCatching { file.outputStream().use { frame.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
              runOnUiThread { startRelaunch() }
            }.start()
          }
        }, fpsHandler)
        fpsHandler.postDelayed(timeout, RELAUNCH_COPY_MS)
        return
      } catch (e: IllegalArgumentException) {
        Log.w(TAG, "relaunch: the frame can't be copied: ${e.message}")
      }
    }
    startRelaunch()
  }

  private var relaunchStarted = false

  private fun startRelaunch() {
    if (relaunchStarted) return
    relaunchStarted = true
    val uri = discUri?.toString() ?: intent.getStringExtra(EXTRA_DVD_URI)
    startActivity(
      Intent(this, RelaunchActivity::class.java)
        .putExtra(EXTRA_DVD_URI, uri)
        .putExtra(
          LauncherActivity.EXTRA_LAUNCHED_EXTERNALLY,
          intent.getBooleanExtra(LauncherActivity.EXTRA_LAUNCHED_EXTERNALLY, false),
        )
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
      RelaunchActivity.noTransition(this).toBundle(),
    )
    finish()
    RelaunchActivity.noCloseTransition(this)
    android.os.Process.killProcess(android.os.Process.myPid())
  }

  /**
   * After a relaunch: the frame the game left on screen, and over it for a
   * savestate's load its loading dialog, until this core shows a frame of its
   * own. Before that the core starts, builds its cached shaders and loads the
   * state, the game at 0 fps.
   */
  private var heldView: ImageView? = null
  private var loadingDialog: LoadingDialog? = null
  /** The Wi-Fi multicast lock, while the game runs on the LAN (data/Network.kt). */
  private var multicastLock: WifiManager.MulticastLock? = null
  private var heldSince = 0L
  private val heldRunnable = object : Runnable {
    override fun run() {
      if (heldView == null && loadingDialog == null) {
        return
      }
      if (nativeGetFrameShown() || SystemClock.uptimeMillis() - heldSince > HELD_MAX_MS) {
        heldView?.let { mLayout?.removeView(it) }
        loadingDialog?.dismiss()
        heldView = null
        loadingDialog = null
        RelaunchActivity.heldFrame(this@NativeCoreActivity).delete()
        return
      }
      fpsHandler.postDelayed(this, HELD_POLL_MS)
    }
  }

  /** state: the savestate being loaded, or null (the title's own reboot). */
  private fun showHeldFrame(state: String?) {
    val layout = mLayout ?: return
    BitmapFactory.decodeFile(RelaunchActivity.heldFrame(this).path)?.let { frame ->
      val v = ImageView(this).apply {
        scaleType = ImageView.ScaleType.FIT_XY
        setImageBitmap(frame)
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
      }
      layout.addView(v, minOf(1, layout.childCount))   /* over the game's surface, under the controls */
      heldView = v
    }
    if (state != null) {
      loadingDialog = LoadingDialog(this, state).also { it.show() }
    }
    if (heldView != null || loadingDialog != null) {
      heldSince = SystemClock.uptimeMillis()
      fpsHandler.postDelayed(heldRunnable, HELD_POLL_MS)
    }
  }

  private fun closeEditor() {
    onScreenController?.editing = false
    editorBar?.let { mLayout?.removeView(it) }
    editorBar = null
    updateControllerVisibility()
  }

  /* Back opens the menu instead of leaving the game; while editing, it cancels the edit. */
  private fun onBack() {
    if (editorBar != null) {
      onScreenController?.reloadLayout()
      closeEditor()
    } else {
      showMenu()
    }
  }

  @Deprecated("Android 12 and older; newer ones call the OnBackInvokedCallback.")
  override fun onBackPressed() = onBack()

  /*
   * The system's back (the navigation button, the back swipe, a keyboard's
   * key, a handheld's Back key: the RP5's is its built-in controller's) arrives
   * as KEYCODE_BACK before any callback: SDL took it, and its native side's
   * manualBackButton called Activity.onBackPressed past ours, closing the game.
   * It opens the menu here first. A controller's back key its mapping binds
   * stays the game's (the Xbox Back button of a controller whose select sends
   * it: Controllers.defaults).
   */
  override fun dispatchKeyEvent(event: KeyEvent): Boolean {
    if (event.keyCode == KeyEvent.KEYCODE_BACK && router?.bindsKey(event) != true) {
      if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
        onBack()
      }
      return true
    }
    /* A controller's keys go to its player through its mapping, before SDL
     * (which reads none with the router); its guide button, unbound, opens
     * the menu. */
    if (editorBar == null && router?.onKey(event) == true) {
      return true
    }
    if (event.keyCode == KeyEvent.KEYCODE_BUTTON_MODE && Controllers.isGameController(event.device)) {
      if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
        showMenu()
      }
      return true
    }
    return super.dispatchKeyEvent(event)
  }

  /* A controller's sticks, triggers and hat, likewise. */
  override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
    if (editorBar == null && router?.onMotion(event) == true) {
      return true
    }
    return super.dispatchGenericMotionEvent(event)
  }

  override fun onInputDeviceAdded(deviceId: Int) = onControllersChanged()
  override fun onInputDeviceRemoved(deviceId: Int) = onControllersChanged()
  override fun onInputDeviceChanged(deviceId: Int) = onControllersChanged()

  private fun onControllersChanged() {
    router?.reassign()
    syncPads()
    updateControllerVisibility()
  }

  /** The on-screen controller's whole state, sent to the core on every change. */
  private class OverlayBridge : OnScreenController.ControllerListener {
    private var buttons = 0
    private var analog = 0
    private var lt = 0f
    private var rt = 0f
    private var lx = 0f
    private var ly = 0f
    private var rx = 0f
    private var ry = 0f

    override fun onButtonPressed(button: OnScreenController.Button) = set(button, true)
    override fun onButtonReleased(button: OnScreenController.Button) = set(button, false)

    override fun onStickMoved(stick: OnScreenController.Stick, x: Float, y: Float) {
      if (stick == OnScreenController.Stick.LEFT) { lx = x; ly = y } else { rx = x; ry = y }
      send()
    }

    override fun onStickPressed(stick: OnScreenController.Stick) =
      bit(if (stick == OnScreenController.Stick.LEFT) PAD_LTHUMB else PAD_RTHUMB, true)

    override fun onStickReleased(stick: OnScreenController.Stick) =
      bit(if (stick == OnScreenController.Stick.LEFT) PAD_LTHUMB else PAD_RTHUMB, false)

    private fun set(button: OnScreenController.Button, down: Boolean) {
      when (button) {
        OnScreenController.Button.A -> analogBit(0, down)
        OnScreenController.Button.B -> analogBit(1, down)
        OnScreenController.Button.X -> analogBit(2, down)
        OnScreenController.Button.Y -> analogBit(3, down)
        OnScreenController.Button.BLACK -> analogBit(4, down)
        OnScreenController.Button.WHITE -> analogBit(5, down)
        OnScreenController.Button.LEFT_TRIGGER -> { lt = if (down) 1f else 0f; send() }
        OnScreenController.Button.RIGHT_TRIGGER -> { rt = if (down) 1f else 0f; send() }
        OnScreenController.Button.DPAD_UP -> bit(PAD_UP, down)
        OnScreenController.Button.DPAD_DOWN -> bit(PAD_DOWN, down)
        OnScreenController.Button.DPAD_LEFT -> bit(PAD_LEFT, down)
        OnScreenController.Button.DPAD_RIGHT -> bit(PAD_RIGHT, down)
        OnScreenController.Button.START -> bit(PAD_START, down)
        OnScreenController.Button.BACK -> bit(PAD_BACK, down)
        OnScreenController.Button.LEFT_STICK_BUTTON -> bit(PAD_LTHUMB, down)
        OnScreenController.Button.RIGHT_STICK_BUTTON -> bit(PAD_RTHUMB, down)
      }
    }

    private fun analogBit(i: Int, down: Boolean) {
      analog = if (down) analog or (1 shl i) else analog and (1 shl i).inv()
      send()
    }

    private fun bit(mask: Int, down: Boolean) {
      buttons = if (down) buttons or mask else buttons and mask.inv()
      send()
    }

    private fun send() = nativeSetOverlayPad(buttons, analog, lx, ly, rx, ry, lt, rt)
  }

  companion object {
    private const val TAG = "hakuX-native"
    const val EXTRA_DVD_URI = "dvdUri"
    /** Boot the XBE of the saved launch data page (a title's XLaunchNewImage). */
    const val EXTRA_RELAUNCH = "relaunch"
    /** Boot into the savestate at this path (SaveStates' Load state). */
    const val EXTRA_LOADSTATE = "loadstate"
    /** RelaunchActivity: the game started again from the start (no launch data, no savestate). */
    const val EXTRA_RESTART = "restart"
    /** The dashboard's title ID (xboxdash.xbe's certificate): its settings and savestates' key. */
    private const val DASHBOARD_TITLE_ID = 0xFFFE0000L

    /* native/dev/usb.h NC_PAD_* */
    private const val PAD_UP = 0x01
    private const val PAD_DOWN = 0x02
    private const val PAD_LEFT = 0x04
    private const val PAD_RIGHT = 0x08
    private const val PAD_START = 0x10
    private const val PAD_BACK = 0x20
    private const val PAD_LTHUMB = 0x40
    private const val PAD_RTHUMB = 0x80

    private const val FPS_INTERVAL_MS = 500L
    /** The FPS and stutter lines' update held back (OverlayPacer): tried again this soon. */
    private const val LINES_RETRY_MS = 50L
    private const val STATE_POLL_MS = 500L
    private const val RUMBLE_INTERVAL_MS = 50L
    /** The relaunch's frame copy: how long it may take before the restart goes on without it. */
    private const val RELAUNCH_COPY_MS = 1000L
    /** The held frame after a relaunch: checked this often, kept at most this long. */
    private const val HELD_POLL_MS = 30L
    private const val HELD_MAX_MS = 20000L
    const val PREF_UNCAP = "uncap_fps"
    const val PREF_ASYNC_SHADERS = "async_shaders"
    const val PREF_PREBUILD_SHADERS = "prebuild_shaders"
    const val PREF_SHOW_HITCHES = "show_hitches"
    const val PREF_SCALE = "render_scale"
    const val DEFAULT_SCALE = 1
    const val PREF_ASPECT = "aspect_ratio"
    const val ASPECT_AUTO = "auto"
    const val PREF_FXAA = "fxaa"
    const val PREF_CAS = "cas_enabled"
    const val PREF_CAS_SHARPNESS = "cas_sharpness"
    const val PREF_NIS = "nis_enabled"
    const val PREF_NIS_SHARPNESS = "nis_sharpness"
    const val PREF_UPSCALE = "upscale_filter"
    const val PREF_ANISO = "anisotropy_enabled"
    const val PREF_ANISO_LEVEL = "anisotropy_level"
    const val PREF_POSTFX = "postfx_enabled"
    const val PREF_POSTFX_BLOOM = "postfx_bloom"
    const val PREF_POSTFX_BLOOM_THRESHOLD = "postfx_bloom_threshold"
    const val PREF_POSTFX_BLOOM_STRENGTH = "postfx_bloom_strength"
    const val PREF_POSTFX_VIBRANCE = "postfx_vibrance"
    const val PREF_POSTFX_VIBRANCE_STRENGTH = "postfx_vibrance_strength"
    const val PREF_POSTFX_COLOR = "postfx_color"
    const val PREF_POSTFX_SATURATION = "postfx_saturation"
    const val PREF_POSTFX_CONTRAST = "postfx_contrast"
    const val PREF_POSTFX_TEMPERATURE = "postfx_temperature"
    const val PREF_POSTFX_VIGNETTE = "postfx_vignette"
    const val UPSCALE_BILINEAR = "bilinear"
    const val UPSCALE_SGSR = "sgsr"
    const val UPSCALE_FSR = "fsr"

    /** fps, average frame time (ms), last frame time (ms), 1 if push-buffer decoding renders. */
    @JvmStatic
    external fun nativeGetFrameStats(): FloatArray?
    /** Custom-texture load stats (T0): [replaced, total ms, resolve ms, hash ms, decode ms, mips ms, probes]. */
    @JvmStatic
    external fun nativeGetCustomTexStats(): FloatArray?

    /** Measured LSFG input and total output FPS from successful Vulkan presents. */
    @JvmStatic
    external fun nativeGetLsfgStats(): FloatArray?

    /** Why the game can't run on this device (the GPU driver, or the game), or null. */
    @JvmStatic
    external fun nativeGetFatal(): String?

    /** Whose fault that is: FATAL_DRIVER (1), the game (2), a savestate (3),
     * the driver losing the GPU while the game ran (4), or 0. */
    @JvmStatic
    external fun nativeGetFatalKind(): Int

    /** nativeGetFatalKind (native/hle/hle_native.h NC_FATAL_*). */
    private const val FATAL_DRIVER = 1
    private const val FATAL_STATE = 3
    private const val FATAL_GPU_LOST = 4
    private const val FATAL_BOOT = 5

    /** The core stopped to boot another of the title's XBEs. */
    @JvmStatic
    external fun nativeGetRelaunch(): Boolean

    /** The core stopped as the title left (to the dashboard, a reboot, a shutdown). */
    @JvmStatic
    external fun nativeGetQuit(): Boolean

    /** The players with a controller plugged in (bit n: player n + 1); the core plugs and pulls them. */
    @JvmStatic
    external fun nativeSetPads(mask: Int)

    /** A console on the network with this one's identity: its address, once each; null when no new one. */
    @JvmStatic
    external fun nativeTakeTwinConsole(): String?

    /** A title frame has been on screen. */
    @JvmStatic
    external fun nativeGetFrameShown(): Boolean

    /** The HLE GPU's stutter and hang monitor lines ("": nothing to show). */
    @JvmStatic
    external fun nativeGetHleHitches(): String

    /** How long the GPU has been on the game's work without running out of it, in ms (0: out now). */
    @JvmStatic
    external fun nativeGpuBusyMs(): Int

    /** A moment of idle GPU for a window frame waiting behind the game's work (OverlayPacer). */
    @JvmStatic
    external fun nativeGpuGap()

    /** The cached shaders' build before the game: {built, to build}, {0, 0} when none runs. */
    @JvmStatic
    external fun nativeGetShaderBuild(): IntArray?

    @JvmStatic
    external fun nativeSetOverlayPad(
      buttons: Int, analogMask: Int, lx: Float, ly: Float, rx: Float, ry: Float, lt: Float, rt: Float,
    )

    /** A player's Duke from its physical controller (PadRouter): NC_PAD_* buttons, analog bytes, sticks. */
    @JvmStatic
    external fun nativeSetPad(player: Int, buttons: Int, analog: Long, lx: Int, ly: Int, rx: Int, ry: Int)

    /** The rumble the title last sent to a player: left << 16 | right. */
    @JvmStatic
    external fun nativeGetRumble(player: Int): Int

    /** Change the running presenter's upscaling filter: 0 bilinear, 1 SGSR, 2 FSR. */
    @JvmStatic
    external fun nativeSetUpscale(mode: Int)

    /** Change FSR's RCAS enablement and strength while the game runs. */
    @JvmStatic
    external fun nativeSetCas(enabled: Boolean, sharpness: Float)

    /** Change NVIDIA Image Scaling while the game runs (sharpness 0-1). */
    @JvmStatic
    external fun nativeSetNis(enabled: Boolean, sharpness: Float)

    /** Change the ReShade-style post-processing while the game runs. */
    @JvmStatic
    external fun nativeSetPostFx(
      enabled: Boolean, bloom: Boolean, bloomThreshold: Float, bloomStrength: Float,
      vibrance: Boolean, vibranceStrength: Float,
      color: Boolean, saturation: Float, contrast: Float, temperature: Float, vignette: Float,
    )

    /** ReShade FX runtime (native/reshade_hakux.cpp): the real .fx effects.
     * list() returns the effects/techniques/uniforms as JSON; when the
     * runtime does not exist (yet) it still returns a JSON with
     * ready=false and a "status" ("nao_criado", "falhou", "carregando"
     * or "sem_efeitos") plus a "detail" code, so the menu can show why
     * the list is empty instead of silently showing only the 4 native
     * effects. Depth effects are already excluded from the list (hidden
     * until depth is wired). retryCreate() re-attempts the runtime
     * creation from the last swapchain; reloadEffects() recompiles all
     * effects from the search paths. */
    @JvmStatic
    external fun nativeReshadeList(): String?
    @JvmStatic
    external fun nativeReshadeRetryCreate(): Boolean
    @JvmStatic
    external fun nativeReshadeReloadEffects(): Boolean
    @JvmStatic
    external fun nativeReshadeSetTechnique(effectFile: String, technique: String, enabled: Boolean)
    @JvmStatic
    external fun nativeReshadeSetUniform(effectFile: String, variable: String, value: Float)
    @JvmStatic
    external fun nativeReshadeSavePreset()
    @JvmStatic
    external fun nativeReshadeReset()

    /** NIS GPU state: ready, enabled, executed, reason, input/output dimensions, final path. */
    @JvmStatic
    external fun nativeGetNisStatus(): IntArray?

    @JvmStatic
    external fun nativeSetRenderScale2(scale2: Int)

    /** The emulation paused (onPause) or resumed (onResume). */
    @JvmStatic
    external fun nativeSetPaused(paused: Boolean)

    /** Saves the running game to path (not on the UI thread): null, or why it couldn't. */
    @JvmStatic
    external fun nativeSaveState(path: String): String?

    /** Whether the savestate at path can load into this game: null, or why not. */
    @JvmStatic
    external fun nativeStateCheck(path: String): String?

    /** debug: a new debug.hakux.state request ("save:<slot>", "load:<slot>"), or null. */
    @JvmStatic
    external fun nativeTakeStateRequest(): String?

    /** Savestates work for the running game (push-buffer mode). */
    @JvmStatic
    external fun nativeStatesAvailable(): Boolean

    /** A cheat of the run's manifest (its index there) on or off. */
    @JvmStatic
    external fun nativeSetCheat(index: Int, on: Boolean)
  }
}
