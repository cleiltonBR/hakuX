package com.rfandango.haku_x.ui.store

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.URLUtil
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.rfandango.haku_x.data.store.ArchiveXboxDownloads
import java.util.Locale

private const val COOLROM_XBOX_URL = "https://coolrom.com/roms/xbox/"
private val COOLROM_EXTENSIONS = setOf("7z", "zip", "rar", "iso", "xiso", "cso", "cci")

private fun formatCoolRomBytes(bytes: Long): String {
  if (bytes <= 0L) return "Tamanho desconhecido"
  val units = listOf("B", "KB", "MB", "GB", "TB")
  var value = bytes.toDouble()
  var unit = 0
  while (value >= 1024.0 && unit < units.lastIndex) {
    value /= 1024.0
    unit++
  }
  return String.format(Locale.ROOT, "%.1f %s", value, units[unit])
}

private data class CapturedCoolRomDownload(
  val url: String,
  val fileName: String,
  val sizeBytes: Long,
  val referer: String,
  val cookie: String = "",
  val userAgent: String? = null,
)

/**
 * CoolROM · Xbox dentro da Loja HakuX.
 *
 * O CoolROM não admite catálogo nativo: o botão "Regular Download" da página
 * do jogo é acionado por JavaScript, abre um modal com oferta Premium e uma
 * espera de ~18 s, e só então revela um link tokenizado (dlc.coolrom.com)
 * que expira em horas. Por isso a navegação é em WebView — o mesmo padrão
 * da aba MiNERVA — e o download é interceptado pelo DownloadListener:
 * nada é baixado direto pela WebView. O link capturado fica guardado na
 * tela e o usuário escolhe baixar pelo gerenciador do HakuX (com pausa,
 * retomada e extração automática do .7z) ou abrir por fora (ex.: 1DM).
 */
@Composable
internal fun CoolRomStoreScreen() {
  val context = LocalContext.current
  var message by remember { mutableStateOf("Navegue no CoolROM, abra o jogo e toque em Regular Download.") }
  // Última página do site (coolrom.com) — nunca o link dlc: o Referer tem
  // de ser a página do jogo. O pageUrl genérico podia virar o próprio link
  // dlc quando a WebView começava a carregá-lo, e o servidor rejeita
  // Referer que não seja a página do jogo (HTTP 403).
  var sitePageUrl by remember { mutableStateOf(COOLROM_XBOX_URL) }
  var webViewUa by remember { mutableStateOf<String?>(null) }
  var captured by remember { mutableStateOf<CapturedCoolRomDownload?>(null) }
  var webView by remember { mutableStateOf<WebView?>(null) }

  fun isCoolRomHost(host: String): Boolean {
    val lower = host.lowercase(Locale.ROOT)
    return lower == "coolrom.com" || lower.endsWith(".coolrom.com")
  }

  // Junta os cookies da WebView do link de download e da página do jogo
  // (sem duplicar nomes). O HttpURLConnection não compartilha os cookies
  // da WebView, e o dlc.coolrom.com rejeita o pedido sem a sessão
  // criada durante a espera de ~18 s (HTTP 403).
  fun mergeCoolRomCookies(vararg rawCookies: String?): String {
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

  fun acceptDownload(url: String, contentDisposition: String?, mimeType: String?, contentLength: Long) {
    val parsed = runCatching { Uri.parse(url) }.getOrNull()
    val host = parsed?.host?.lowercase(Locale.ROOT).orEmpty()
    if (!isCoolRomHost(host)) {
      message = "Link fora do CoolROM rejeitado."
      return
    }
    val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
    val extension = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
    if (extension !in COOLROM_EXTENSIONS) {
      message = "O CoolROM devolveu um arquivo não reconhecido ($fileName)."
      return
    }
    val referer = sitePageUrl
    val cookie = runCatching {
      mergeCoolRomCookies(
        CookieManager.getInstance().getCookie(url),
        CookieManager.getInstance().getCookie(referer),
      )
    }.getOrDefault("")
    captured = CapturedCoolRomDownload(
      url = url,
      fileName = fileName,
      sizeBytes = contentLength.coerceAtLeast(0L),
      referer = referer,
      cookie = cookie,
      userAgent = webViewUa,
    )
    message = "Link de download capturado. Escolha como baixar abaixo."
  }

  fun downloadInHakuX(item: CapturedCoolRomDownload) {
    runCatching {
      ArchiveXboxDownloads.enqueueDirect(
        context = context,
        title = item.fileName.substringBeforeLast('.').ifBlank { "Jogo Xbox" },
        rawUrl = item.url,
        suggestedFileName = item.fileName,
        totalBytes = item.sizeBytes,
        requestHeaders = buildMap {
          put("Referer", item.referer)
          if (item.cookie.isNotBlank()) put("Cookie", item.cookie)
        },
        userAgent = item.userAgent,
      )
    }.onSuccess {
      message = "Download adicionado à fila. Acompanhe na aba Downloads."
      captured = null
    }.onFailure { failure ->
      message = failure.message ?: "Não foi possível iniciar este download no HakuX."
    }
  }

  fun openExternally(item: CapturedCoolRomDownload) {
    runCatching {
      val intent = Intent(Intent.ACTION_VIEW, Uri.parse(item.url))
      context.startActivity(Intent.createChooser(intent, "Abrir download com…"))
      message = "Download aberto por fora. Por fora não há extração automática nem entrada na biblioteca."
    }.onFailure {
      message = "Nenhum aplicativo disponível para abrir este link."
    }
  }

  Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Text(
      "Abra o jogo, toque em Regular Download, aguarde a contagem (~18 s) e toque em “Continuar a transferência sem Premium”. O download gratuito é limitado a cerca de 1 MB/s.",
      color = Color(0xFFB9C5BC),
      style = MaterialTheme.typography.labelSmall,
    )
    Text(message, color = Color(0xFFBFE8C5), style = MaterialTheme.typography.labelSmall)
    captured?.let { item ->
      Column(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Text(item.fileName, color = Color.White, style = MaterialTheme.typography.titleSmall)
        if (item.sizeBytes > 0L) {
          Text(formatCoolRomBytes(item.sizeBytes), color = Color(0xFFB9C5BC), style = MaterialTheme.typography.labelSmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          Button(onClick = { downloadInHakuX(item) }) { Text("Baixar no HakuX") }
          OutlinedButton(onClick = { openExternally(item) }) { Text("Abrir no 1DM / navegador") }
        }
        Text(
          "Baixar no HakuX usa o gerenciador da Loja: pausa, retomada e extração automática do .7z para a pasta de jogos.",
          color = Color(0xFFB9C5BC),
          style = MaterialTheme.typography.labelSmall,
        )
      }
    }
    AndroidView(
      modifier = Modifier.fillMaxSize(),
      factory = { ctx ->
        WebView(ctx).apply {
          settings.javaScriptEnabled = true
          settings.domStorageEnabled = true
          settings.loadsImagesAutomatically = true
          settings.allowFileAccess = false
          settings.allowContentAccess = false
          settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
          webViewUa = settings.userAgentString
          webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
              val target = request.url
              val host = target.host?.lowercase(Locale.ROOT).orEmpty()
              if (isCoolRomHost(host)) return false
              runCatching {
                ctx.startActivity(Intent(Intent.ACTION_VIEW, target))
              }
              return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
              // Só a página do site vira Referer; o link dlc.coolrom.com
              // não pode virar Referer de si mesmo.
              val host = runCatching { Uri.parse(url) }.getOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
              if (!url.isNullOrBlank() && host == "coolrom.com") sitePageUrl = url
            }

            override fun onPageFinished(view: WebView, url: String?) {
              val host = runCatching { Uri.parse(url) }.getOrNull()?.host?.lowercase(Locale.ROOT).orEmpty()
              if (!url.isNullOrBlank() && host == "coolrom.com") sitePageUrl = url
              message = "Abra um jogo e toque em Regular Download."
            }
          }
          setDownloadListener(DownloadListener { url, _, contentDisposition, mimeType, contentLength ->
            acceptDownload(url, contentDisposition, mimeType, contentLength)
          })
          loadUrl(COOLROM_XBOX_URL)
          webView = this
        }
      },
      update = { webView = it },
    )
  }

  DisposableEffect(Unit) {
    onDispose { webView?.stopLoading(); webView?.destroy(); webView = null }
  }
}
