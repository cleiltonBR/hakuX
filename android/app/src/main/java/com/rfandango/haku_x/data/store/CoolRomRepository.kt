package com.rfandango.haku_x.data.store

import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * Um jogo do catálogo Xbox do CoolROM. A listagem do site só traz título e
 * link; a região, quando existe, vem como sufixo do próprio título
 * (ex.: "Bad Boys II (Europe)").
 */
data class CoolRomGame(
  val id: String,
  val title: String,
  val pageUrl: String,
  val region: String?,
) {
  /** Título sem os sufixos entre parênteses (região/idiomas) do fim. */
  val cleanTitle: String
    get() {
      var result = title.trim()
      while (true) {
        val stripped = result.replace(Regex("\\s*\\([^)]*\\)\\s*$"), "").trim()
        if (stripped == result || stripped.isBlank()) break
        result = stripped
      }
      return result.ifBlank { title }
    }
}

/** Nome e tamanho do arquivo .7z mostrados na página do jogo (best-effort). */
data class CoolRomFileInfo(
  val fileName: String,
  val sizeLabel: String?,
)

/**
 * Catálogo nativo do CoolROM: as listagens por letra e a busca são HTML
 * renderizado no servidor, então basta baixar a página e extrair os links
 * das páginas dos jogos. O CoolROM não tem capa de Xbox (só placeholder),
 * por isso as capas vêm da mesma fonte 3D da Loja archive.org.
 *
 * Todas as funções são bloqueantes: chamar em Dispatchers.IO.
 */
object CoolRomRepository {
  private const val BASE = "https://coolrom.com"
  private const val USER_AGENT =
    "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

  // Link da página do jogo: /roms/xbox/{id}/{Titulo}.php (relativo ou absoluto).
  private val GAME_LINK = Regex(
    """<a\s+[^>]*href\s*=\s*["']([^"']*?/roms/xbox/(\d+)/[^"']+?\.php)["'][^>]*>(.*?)</a>""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
  )

  private val REGION_NAMES = listOf(
    "usa" to "EUA",
    "europe" to "Europa",
    "japan" to "Japão",
    "france" to "França",
    "germany" to "Alemanha",
    "italy" to "Itália",
    "spain" to "Espanha",
    "korea" to "Coreia",
    "australia" to "Austrália",
    "world" to "Mundial",
  )

  /** Jogos de uma letra ("a"–"z", "#" vira "0", "all" lista tudo). */
  fun fetchLetter(letter: String): List<CoolRomGame> {
    val segment = when {
      letter == "#" -> "0"
      letter == "all" -> "all"
      letter.length == 1 && letter[0].lowercaseChar() in 'a'..'z' -> letter.lowercase(Locale.ROOT)
      else -> throw IllegalArgumentException("Letra inválida do catálogo CoolROM.")
    }
    return parseGames(fetchHtml("$BASE/roms/xbox/$segment/"))
  }

  /** Busca no CoolROM restrita ao sistema Xbox. */
  fun search(query: String): List<CoolRomGame> {
    val term = query.trim()
    require(term.isNotBlank()) { "Informe um nome para pesquisar no CoolROM." }
    val encoded = URLEncoder.encode(term, Charsets.UTF_8.name())
    return parseGames(fetchHtml("$BASE/search?q=$encoded&system=xbox"))
  }

  /**
   * Nome/tamanho do .7z da página do jogo, só para rotular o diálogo de
   * download. Se o parse falhar, devolve null e o fluxo segue sem ele —
   * o tamanho real vem do servidor durante o download.
   */
  fun fetchFileInfo(pageUrl: String): CoolRomFileInfo? {
    if (!pageUrl.startsWith("$BASE/roms/xbox/")) return null
    val html = runCatching { fetchHtml(pageUrl) }.getOrNull() ?: return null
    val text = stripTags(html)
    val fileName = Regex("""[A-Za-z0-9_\-.]+\.7z""").find(text)?.value ?: return null
    val size = Regex("""(\d+(?:[.,]\d+)?)\s*(GB|MB|KB)\b""").find(text)
      ?.let { "${it.groupValues[1].replace('.', ',')} ${it.groupValues[2]}" }
    return CoolRomFileInfo(fileName = fileName, sizeLabel = size)
  }

  /**
   * Resolve um jogo só pelo id (favoritos antigos, gravados antes de os
   * metadados serem persistidos). Tenta a URL por id seguindo
   * redirecionamentos até a página canônica /roms/xbox/{id}/{Titulo}.php
   * e extrai o título do HTML/URL/nome do .7z. Devolve null se não
   * conseguir — quem chama mantém o favorito visível como placeholder.
   */
  fun fetchGameById(id: String): CoolRomGame? {
    val cleanId = id.trim()
    if (cleanId.isEmpty() || !cleanId.all { it.isDigit() }) return null
    val (html, finalUrl) = runCatching { fetchHtmlWithFinalUrl("$BASE/roms/xbox/$cleanId/") }
      .getOrNull() ?: return null
    // A própria página pode trazer o link canônico do jogo.
    parseGames(html).firstOrNull { it.id == cleanId }?.let { return it }
    val pageUrl = finalUrl.takeIf { it.startsWith("$BASE/roms/xbox/$cleanId/") }
      ?: "$BASE/roms/xbox/$cleanId/"
    val title = titleFromHtml(html)
      ?: titleFromPageUrl(pageUrl)
      ?: titleFromFileName(html)
      ?: return null
    return CoolRomGame(
      id = cleanId,
      title = title,
      pageUrl = pageUrl,
      region = parseRegion(title),
    )
  }

  private fun titleFromHtml(html: String): String? {
    val heading = Regex("""(?is)<h1[^>]*>(.*?)</h1>""").find(html)?.groupValues?.get(1)
    val fromHeading = heading?.let { decodeEntities(stripTags(it)).replace(Regex("\\s+"), " ").trim() }
    if (!fromHeading.isNullOrBlank()) return fromHeading
    val pageTitle = Regex("""(?is)<title[^>]*>(.*?)</title>""").find(html)?.groupValues?.get(1)
      ?.let { decodeEntities(stripTags(it)).replace(Regex("\\s+"), " ").trim() }
      ?: return null
    // Títulos do site vêm como "<Jogo> ROM (ISO) Download for Xbox - CoolROM.com"
    // ou variantes em português; corta nos marcadores conhecidos.
    val cut = listOf(" ROM ", " ROM(", " Download", " - CoolROM", " | CoolROM")
      .mapNotNull { marker -> pageTitle.indexOf(marker).takeIf { it > 0 } }
      .minOrNull()
    return (if (cut != null) pageTitle.substring(0, cut) else pageTitle)
      .trim().takeIf { it.isNotBlank() }
  }

  private fun titleFromPageUrl(pageUrl: String): String? {
    val slug = Regex("""/roms/xbox/\d+/([^/]+)\.php""").find(pageUrl)?.groupValues?.get(1)
      ?: return null
    return slug.replace('_', ' ').replace(Regex("\\s+"), " ").trim()
      .takeIf { it.isNotBlank() }
  }

  private fun titleFromFileName(html: String): String? {
    val fileName = Regex("""[A-Za-z0-9_\-.]+\.7z""").find(stripTags(html))?.value ?: return null
    return fileName.removeSuffix(".7z").replace('_', ' ')
      .replace(Regex("\\s+"), " ").trim().takeIf { it.isNotBlank() }
  }

  private fun fetchHtml(url: String): String = fetchHtmlWithFinalUrl(url).first

  private fun fetchHtmlWithFinalUrl(url: String): Pair<String, String> {
    val connection = (URL(url).openConnection() as HttpURLConnection).apply {
      connectTimeout = 15_000
      readTimeout = 30_000
      instanceFollowRedirects = true
      setRequestProperty("User-Agent", USER_AGENT)
      setRequestProperty("Accept", "text/html,application/xhtml+xml")
      setRequestProperty("Accept-Language", "pt-BR,pt;q=0.9,en;q=0.8")
    }
    try {
      val status = connection.responseCode
      require(status in 200..299) { "O CoolROM respondeu HTTP $status ao carregar o catálogo." }
      val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
      return body to connection.url.toString()
    } finally {
      connection.disconnect()
    }
  }

  private fun parseGames(html: String): List<CoolRomGame> {
    val byId = linkedMapOf<String, CoolRomGame>()
    for (match in GAME_LINK.findAll(html)) {
      val href = decodeEntities(match.groupValues[1].trim())
      val id = match.groupValues[2]
      val title = decodeEntities(stripTags(match.groupValues[3]))
        .replace(Regex("\\s+"), " ")
        .trim()
      if (title.isBlank()) continue
      val pageUrl = when {
        href.startsWith("$BASE/") -> href
        href.startsWith("/") -> BASE + href
        else -> continue
      }
      // Mantém a ordem do site; em duplicados (busca), o primeiro título vale.
      if (id !in byId) {
        byId[id] = CoolRomGame(
          id = id,
          title = title,
          pageUrl = pageUrl,
          region = parseRegion(title),
        )
      }
    }
    return byId.values.toList()
  }

  private fun parseRegion(title: String): String? {
    val suffix = Regex("""\(([^)]*)\)\s*$""").find(title)?.groupValues?.get(1)
      ?.lowercase(Locale.ROOT)
      ?: return null
    return REGION_NAMES.firstOrNull { (key, _) ->
      Regex("""\b$key\b""").containsMatchIn(suffix)
    }?.second
  }

  private fun stripTags(value: String): String =
    value.replace(Regex("(?is)<script[^>]*>.*?</script>|<style[^>]*>.*?</style>"), " ")
      .replace(Regex("<[^>]+>"), " ")

  private fun decodeEntities(value: String): String {
    var result = value
      .replace("&nbsp;", " ")
      .replace("&quot;", "\"")
      .replace("&#39;", "'")
      .replace("&apos;", "'")
      .replace("&lt;", "<")
      .replace("&gt;", ">")
    result = Regex("""&#(\d+);""").replace(result) { match ->
      match.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: match.value
    }
    result = Regex("""&#[xX]([0-9a-fA-F]+);""").replace(result) { match ->
      match.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: match.value
    }
    // &amp; por último para não decodificar duas vezes.
    return result.replace("&amp;", "&")
  }
}
