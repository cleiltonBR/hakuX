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
   * metadados serem persistidos, e favoritos cuja identificação anterior
   * gravou metadados inválidos).
   *
   * A URL só com id (/roms/xbox/{id}/) NÃO cai na página do jogo: o site
   * redireciona para a listagem da letra "#" ("Xbox ROMs (ISOs) - #").
   * Aceitar o título dessa página foi o bug que deixou todos os
   * favoritos antigos com o mesmo nome e sem capa. Por isso a resolução
   * é estrita: só vale link canônico do próprio id no HTML ou URL final
   * canônica /roms/xbox/{id}/{Titulo}.php com título plausível; título
   * de listagem nunca é título de jogo. Se a URL por id não resolver,
   * procura o id na listagem completa ("all"), cujos links já trazem
   * título e URL canônica. Devolve null se não conseguir — quem chama
   * mantém o favorito visível como placeholder.
   */
  fun fetchGameById(id: String): CoolRomGame? {
    val cleanId = id.trim()
    if (cleanId.isEmpty() || !cleanId.all { it.isDigit() }) return null
    fetchGameByIdDirect(cleanId)?.let { return it }
    val html = runCatching { fetchHtml("$BASE/roms/xbox/all/") }.getOrNull() ?: return null
    return findGameInListing(cleanId, html)
  }

  /**
   * Resolve vários ids de uma vez (migração/reparo dos favoritos):
   * baixa a listagem completa uma única vez e casa os ids nela, em vez
   * de uma requisição por favorito. Ids que não estiverem na listagem
   * tentam a URL por id com a mesma validação estrita.
   */
  fun fetchGamesByIds(ids: Collection<String>): Map<String, CoolRomGame> {
    val cleanIds = ids.map { it.trim() }
      .filter { it.isNotEmpty() && it.all { char -> char.isDigit() } }
      .distinct()
    if (cleanIds.isEmpty()) return emptyMap()
    val found = linkedMapOf<String, CoolRomGame>()
    runCatching { fetchHtml("$BASE/roms/xbox/all/") }.getOrNull()?.let { html ->
      val wanted = cleanIds.toSet()
      parseGames(html).filter { it.id in wanted && isValidGameMetadata(it) }
        .forEach { found[it.id] = it }
    }
    for (id in cleanIds) {
      if (id !in found) fetchGameByIdDirect(id)?.let { found[id] = it }
    }
    return found
  }

  /** URL por id, aceita só se terminar na página canônica do jogo. */
  private fun fetchGameByIdDirect(id: String): CoolRomGame? {
    val (html, finalUrl) = runCatching { fetchHtmlWithFinalUrl("$BASE/roms/xbox/$id/") }
      .getOrNull() ?: return null
    return parseGamePage(id, html, finalUrl)
  }

  /**
   * Extrai o jogo de uma página que deveria ser a dele. Se a URL final
   * não for a canônica do id (ex.: redirecionou para a listagem da
   * letra), só aceita um link canônico do próprio id dentro do HTML —
   * título de listagem, slug de outra página e nome de .7z solto numa
   * listagem não identificam jogo nenhum.
   */
  internal fun parseGamePage(id: String, html: String, finalUrl: String): CoolRomGame? {
    findGameInListing(id, html)?.let { return it }
    if (!isCanonicalPageUrl(id, finalUrl)) return null
    val title = listOfNotNull(
      titleFromHtml(html),
      titleFromPageUrl(finalUrl),
      titleFromFileName(html),
    ).firstOrNull { isPlausibleGameTitle(it) } ?: return null
    return CoolRomGame(
      id = id,
      title = title,
      pageUrl = finalUrl,
      region = parseRegion(title),
    )
  }

  /** Acha o link canônico de um id numa listagem/busca do catálogo. */
  internal fun findGameInListing(id: String, html: String): CoolRomGame? =
    parseGames(html).firstOrNull { it.id == id && isValidGameMetadata(it) }

  /**
   * Metadados de favorito só valem com título de jogo e URL canônica do
   * próprio id. Entradas gravadas pela identificação antiga (título da
   * listagem "Xbox ROMs (ISOs) - #", URL só com id) são inválidas e
   * devem ser tratadas como não resolvidas, para serem reidentificadas
   * sem o usuário precisar desfavoritar/refavoritar.
   */
  internal fun isValidGameMetadata(game: CoolRomGame): Boolean =
    game.id.isNotBlank() && game.id.all { it.isDigit() } &&
      isPlausibleGameTitle(game.title) &&
      isCanonicalPageUrl(game.id, game.pageUrl)

  private fun isCanonicalPageUrl(id: String, pageUrl: String): Boolean =
    Regex("""^${Regex.escape(BASE)}/roms/xbox/$id/[^/]+\.php([?#].*)?$""")
      .matches(pageUrl.trim())

  /** Título de listagem do site nunca é título de jogo. */
  internal fun isPlausibleGameTitle(title: String): Boolean {
    val normalized = title.replace(Regex("\\s+"), " ").trim().lowercase(Locale.ROOT)
    if (normalized.isBlank()) return false
    if (normalized.contains("roms (isos)")) return false
    if (Regex("""^xbox roms\b""").containsMatchIn(normalized)) return false
    if (normalized.contains("browse by letter")) return false
    if (normalized.endsWith("view list")) return false
    if (normalized.startsWith("jogo do coolrom #")) return false
    return true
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
      if (title.isBlank() || !isPlausibleGameTitle(title)) continue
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
