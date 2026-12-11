package com.rfandango.haku_x.data.store

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regressão dos favoritos antigos do CoolROM: a URL só com id cai na
 * listagem da letra "#" e o título dela ("Xbox ROMs (ISOs) - #") foi
 * gravado como título de todos os favoritos, sem capa. A resolução tem
 * de rejeitar página de listagem e casar o id na listagem completa.
 */
class CoolRomRepositoryTest {
  private val letterPage = """
    <html><head><title>Xbox ROMs (ISOs) - # - CoolROM.com</title></head>
    <body>
      <h1>Xbox ROMs (ISOs) - #</h1>
      <a href="/roms/xbox/76501/007_Agent_Under_Fire.php">007: Agent Under Fire</a>
      <a href="/roms/xbox/76502/50_Cent_Bulletproof.php">50 Cent: Bulletproof</a>
    </body></html>
  """.trimIndent()

  private val allPage = """
    <html><head><title>Xbox ROMs (ISOs) - View List - CoolROM.com</title></head>
    <body>
      <h1>Xbox ROMs (ISOs) - View List</h1>
      <a href="/roms/xbox/76497/Blowout.php">Blowout</a>
      <a href="https://coolrom.com/roms/xbox/76503/Batman_Begins.php">Batman Begins (Europe)</a>
    </body></html>
  """.trimIndent()

  private val gamePage = """
    <html><head><title>Blowout ROM (ISO) Download for Xbox - CoolROM.com</title></head>
    <body>
      <h1>Blowout</h1>
      <p>Blowout.7z · 151.16 MB</p>
    </body></html>
  """.trimIndent()

  @Test
  fun idUrlLandingOnLetterPageDoesNotIdentifyGame() {
    // URL por id redirecionada para a listagem da letra "#": nem o
    // título da listagem nem um .7z solto nela identificam o jogo.
    val html = letterPage.replace("</body>", "<p>Outro_Jogo.7z</p></body>")
    assertNull(
      CoolRomRepository.parseGamePage(
        id = "76497",
        html = html,
        finalUrl = "https://coolrom.com/roms/xbox/0/",
      ),
    )
  }

  @Test
  fun canonicalGamePageIdentifiesGame() {
    val game = CoolRomRepository.parseGamePage(
      id = "76497",
      html = gamePage,
      finalUrl = "https://coolrom.com/roms/xbox/76497/Blowout.php",
    )
    assertEquals("Blowout", game?.title)
    assertEquals("Blowout", game?.cleanTitle)
    assertEquals("https://coolrom.com/roms/xbox/76497/Blowout.php", game?.pageUrl)
  }

  @Test
  fun fullListingResolvesFavoriteById() {
    val game = CoolRomRepository.findGameInListing("76503", allPage)
    assertEquals("Batman Begins (Europe)", game?.title)
    assertEquals("Batman Begins", game?.cleanTitle)
    assertEquals("Europa", game?.region)
    assertNull(CoolRomRepository.findGameInListing("99999", allPage))
  }

  @Test
  fun badPersistedMetadataIsInvalidAndGoodMetadataIsValid() {
    // O que a identificação antiga gravou para os 25 favoritos.
    assertFalse(
      CoolRomRepository.isValidGameMetadata(
        CoolRomGame(
          id = "76497",
          title = "Xbox ROMs (ISOs) - #",
          pageUrl = "https://coolrom.com/roms/xbox/76497/",
          region = null,
        ),
      ),
    )
    // Título certo, mas URL de outro jogo também não vale.
    assertFalse(
      CoolRomRepository.isValidGameMetadata(
        CoolRomGame(
          id = "76497",
          title = "Blowout",
          pageUrl = "https://coolrom.com/roms/xbox/76503/Batman_Begins.php",
          region = null,
        ),
      ),
    )
    assertTrue(
      CoolRomRepository.isValidGameMetadata(
        CoolRomGame(
          id = "76497",
          title = "Blowout",
          pageUrl = "https://coolrom.com/roms/xbox/76497/Blowout.php",
          region = null,
        ),
      ),
    )
  }

  @Test
  fun listingTitlesAreNotGameTitles() {
    assertFalse(CoolRomRepository.isPlausibleGameTitle("Xbox ROMs (ISOs) - #"))
    assertFalse(CoolRomRepository.isPlausibleGameTitle("Xbox ROMs (ISOs) - B"))
    assertTrue(CoolRomRepository.isPlausibleGameTitle("Blowout"))
    assertTrue(CoolRomRepository.isPlausibleGameTitle("Batman Begins (Europe)"))
  }
}
