package com.rfandango.haku_x

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Finite app tasks that must survive a Compose screen being removed while
 * the user navigates into a game (for example exporting texture dumps).
 */
object HakuXTaskScope {
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
}
