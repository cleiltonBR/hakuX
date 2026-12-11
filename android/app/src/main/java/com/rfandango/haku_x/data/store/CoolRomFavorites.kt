package com.rfandango.haku_x.data.store

import android.content.Context
import org.json.JSONObject

/**
 * Favoritos do CoolROM com metadados persistidos.
 *
 * Antes, só o id era guardado (chave "coolrom:<id>" no conjunto "ids" de
 * hakux_store_favorites, compartilhado com a Loja archive.org) e não
 * havia tela que os listasse: a aba CoolROM só mostrava a letra/busca
 * atual e o filtro Favoritos da Loja archive.org só casa com chaves do
 * catálogo dela. Resultado: o usuário favoritava e os jogos sumiam.
 *
 * Agora, ao favoritar, título/URL/região são gravados junto (conjunto
 * "coolrom_favorites_meta", um JSON por jogo), então a lista de
 * favoritos funciona sem rede e fora da letra do jogo. Favoritos
 * antigos, só com id, continuam válidos: quem lê resolve os metadados
 * que faltam via CoolRomRepository.fetchGamesByIds e grava aqui —
 * nenhum favorito é descartado na migração.
 *
 * A primeira identificação dos favoritos antigos gravou metadados
 * errados (título da listagem "Xbox ROMs (ISOs) - #" e URL só com id,
 * porque a URL por id redireciona para a página da letra). Essas
 * entradas são inválidas: metadata() as ignora, então elas voltam a
 * ser tratadas como não resolvidas e são reidentificadas ao abrir os
 * Favoritos — sem desfavoritar/refavoritar e sem perder nenhum id.
 */
object CoolRomFavorites {
  private const val PREFS = "hakux_store_favorites"
  private const val IDS_KEY = "ids"
  private const val META_KEY = "coolrom_favorites_meta"
  private const val PREFIX = "coolrom:"

  fun key(id: String): String = PREFIX + id

  /** Ids CoolROM favoritados (sem o prefixo), na ordem gravada. */
  fun favoriteIds(context: Context): List<String> =
    prefs(context).getStringSet(IDS_KEY, emptySet()).orEmpty()
      .filter { it.startsWith(PREFIX) }
      .map { it.removePrefix(PREFIX) }
      .filter { it.isNotBlank() }

  /**
   * Metadados já persistidos e válidos, por id. Entradas inválidas —
   * incluindo as gravadas pela identificação antiga, com título de
   * listagem e URL só com id — são ignoradas de propósito: o favorito
   * continua existindo pelo id e é reidentificado na próxima abertura
   * dos Favoritos.
   */
  fun metadata(context: Context): Map<String, CoolRomGame> {
    val raw = prefs(context).getStringSet(META_KEY, emptySet()).orEmpty()
    val result = linkedMapOf<String, CoolRomGame>()
    for (entry in raw) {
      val game = runCatching {
        val json = JSONObject(entry)
        CoolRomGame(
          id = json.getString("id"),
          title = json.getString("title"),
          pageUrl = json.getString("pageUrl"),
          region = json.optString("region").takeIf { it.isNotBlank() },
        )
      }.getOrNull() ?: continue
      if (CoolRomRepository.isValidGameMetadata(game)) {
        result[game.id] = game
      }
    }
    return result
  }

  /**
   * Grava/atualiza os metadados de um favorito (sem mexer no conjunto
   * de ids). Metadados inválidos nunca são gravados — é a trava que
   * impede a identificação errada de voltar a se persistir.
   */
  fun saveMetadata(context: Context, game: CoolRomGame) {
    if (!CoolRomRepository.isValidGameMetadata(game)) return
    val current = metadata(context).toMutableMap()
    current[game.id] = game
    writeMetadata(context, current.values)
  }

  /** Remove metadados de ids que não são mais favoritos. */
  fun pruneMetadata(context: Context, keepIds: Set<String>) {
    val current = metadata(context)
    val kept = current.filterKeys { it in keepIds }
    if (kept.size != current.size) writeMetadata(context, kept.values)
  }

  private fun writeMetadata(context: Context, games: Collection<CoolRomGame>) {
    val entries = games.map { game ->
      JSONObject()
        .put("id", game.id)
        .put("title", game.title)
        .put("pageUrl", game.pageUrl)
        .put("region", game.region ?: "")
        .toString()
    }.toSet()
    prefs(context).edit().putStringSet(META_KEY, entries).apply()
  }

  private fun prefs(context: Context) =
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
