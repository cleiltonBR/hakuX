package com.rfandango.haku_x.ui.store

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.rfandango.haku_x.data.XboxCoverCache
import com.rfandango.haku_x.data.store.ArchiveDownload
import com.rfandango.haku_x.data.store.ArchiveXboxDownloads
import com.rfandango.haku_x.ui.common.BluishNavBackground
import com.rfandango.haku_x.ui.common.HakuXGreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * A linha fina estilo Xbox que aparece acima da navegação inferior enquanto
 * há um download da Loja que ainda não terminou. Mostra a capa, o nome do
 * jogo, o progresso, a velocidade (quando baixando) e uma seta; o toque
 * abre a tela Downloads. A linha só some quando o download é concluído,
 * cancelado ou removido da lista — pausar, ficar na fila ou falhar NÃO a
 * esconde (regra do Cleilton). Só cobre downloads HTTP da Loja — torrents
 * não passam pelo fluxo observado aqui.
 */
@Composable
fun DownloadRow(
  onOpenDownloads: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val downloads by ArchiveXboxDownloads.downloads.collectAsState()
  // Só há um transfer por vez, então não há empate na prática. A linha só
  // some em concluído, cancelado ou removido: pausado, na fila ou com falha
  // continua visível, com o rótulo correspondente (regra do Cleilton).
  val active = downloads.firstOrNull { it.status == ArchiveDownload.Status.DOWNLOADING }
    ?: downloads.firstOrNull { it.status == ArchiveDownload.Status.EXTRACTING }
    ?: downloads.firstOrNull { it.status == ArchiveDownload.Status.PAUSED }
    ?: downloads.firstOrNull { it.status == ArchiveDownload.Status.QUEUED }
    ?: downloads.firstOrNull { it.status == ArchiveDownload.Status.FAILED }
    ?: return

  val context = LocalContext.current
  val downloading = active.status == ArchiveDownload.Status.DOWNLOADING

  // Capa do jogo, carregada como no cartão da Loja; sem capa, ícone genérico.
  var cover by remember(active.identifier) { mutableStateOf<Bitmap?>(null) }
  LaunchedEffect(active.identifier) {
    cover = withContext(Dispatchers.IO) {
      runCatching { XboxCoverCache.load(context, 0L, active.title) }.getOrNull()
    }
  }

  // Velocidade derivada na UI a partir das amostras de `done` (o fluxo emite
  // a cada ~300 ms): sem novo mecanismo, a notificação é o único outro lugar
  // que a mostra. Amostra anterior por download; reamostra se `done` regredir
  // ou o intervalo for inválido.
  var speedText by remember(active.identifier) { mutableStateOf("") }
  var lastSample by remember(active.identifier) { mutableStateOf<Pair<Long, Long>?>(null) }
  LaunchedEffect(active.done) {
    val now = System.currentTimeMillis()
    val previous = lastSample
    if (downloading && previous != null && active.done > previous.first) {
      val seconds = (now - previous.second) / 1000.0
      if (seconds in 0.2..2.0) {
        speedText = formatSpeed((active.done - previous.first) / seconds)
      }
    }
    lastSample = active.done to now
  }

  val fraction = if (active.total > 0L) (active.done.toFloat() / active.total).coerceIn(0f, 1f) else 0f
  val statusText = when (active.status) {
    ArchiveDownload.Status.DOWNLOADING -> if (active.total > 0L) "Baixando… ${(fraction * 100).toInt()}%" else "Baixando…"
    ArchiveDownload.Status.EXTRACTING -> "Extraindo…"
    ArchiveDownload.Status.PAUSED -> if (active.total > 0L) "Pausado · ${(fraction * 100).toInt()}%" else "Pausado"
    ArchiveDownload.Status.QUEUED -> "Na fila"
    ArchiveDownload.Status.FAILED -> "Falhou"
    else -> "Baixando…" // Inalcançável: concluído/cancelado nunca é selecionado.
  }

  Column(
    modifier
      .fillMaxWidth()
      .background(BluishNavBackground)
      .clickable(onClick = onOpenDownloads),
  ) {
    // Brilho verde na borda superior, como o da navegação inferior.
    Box(
      Modifier.fillMaxWidth().height(2.dp).background(
        Brush.horizontalGradient(
          listOf(Color.Transparent, HakuXGreen, HakuXGreen, Color.Transparent),
        ),
      ),
    )
    Row(
      Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
      verticalAlignment = Alignment.CenterVertically,
    ) {
      if (cover != null) {
        AsyncImage(
          model = cover,
          contentDescription = "Capa de ${active.title}",
          modifier = Modifier.size(40.dp),
          contentScale = ContentScale.Crop,
        )
      } else {
        Box(
          Modifier.size(40.dp).background(Color(0xFF1E2A3A)),
          contentAlignment = Alignment.Center,
        ) {
          Icon(Icons.Filled.Download, contentDescription = null, tint = Color(0xFF9AA5B1))
        }
      }
      Spacer(Modifier.width(10.dp))
      Column(Modifier.weight(1f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(
            active.title,
            Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            color = Color.White,
          )
          if (downloading && speedText.isNotEmpty()) {
            Spacer(Modifier.width(8.dp))
            Text(speedText, fontSize = 11.sp, color = HakuXGreen)
          }
        }
        Text(statusText, fontSize = 11.sp, color = HakuXGreen)
        if (active.status != ArchiveDownload.Status.EXTRACTING && active.total > 0L) {
          LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier.fillMaxWidth().height(3.dp).padding(top = 4.dp),
            color = HakuXGreen,
            trackColor = Color(0xFF1E2A3A),
          )
        } else {
          LinearProgressIndicator(
            modifier = Modifier.fillMaxWidth().height(3.dp).padding(top = 4.dp),
            color = HakuXGreen,
            trackColor = Color(0xFF1E2A3A),
          )
        }
      }
      Spacer(Modifier.width(8.dp))
      Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = Color(0xFF9AA5B1))
    }
  }
}

/** Velocidade em pt-BR ("12,4 MB/s"), com vírgula decimal. */
private fun formatSpeed(bytesPerSec: Double): String {
  if (bytesPerSec <= 0.0 || !bytesPerSec.isFinite()) return ""
  val units = listOf("B/s", "KB/s", "MB/s", "GB/s")
  var value = bytesPerSec
  var unit = 0
  while (value >= 1024.0 && unit < units.lastIndex) {
    value /= 1024.0
    unit++
  }
  return String.format(Locale("pt", "BR"), "%.1f %s", value, units[unit])
}
