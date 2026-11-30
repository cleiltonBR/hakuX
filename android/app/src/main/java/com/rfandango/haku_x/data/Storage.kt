package com.rfandango.haku_x.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import com.rfandango.haku_x.R

/** Storage Access Framework helpers: the games folders and the games in them. */
object Storage {
  fun persistPermission(context: Context, uri: Uri, write: Boolean = true) {
    var flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
    if (write) {
      flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
    try {
      context.contentResolver.takePersistableUriPermission(uri, flags)
    } catch (_: SecurityException) {
    }
  }

  fun hasReadPermission(context: Context, uri: Uri): Boolean =
    context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }

  /** A folder the app may still read, and that still exists. */
  fun isFolderReady(context: Context, uri: Uri?): Boolean {
    if (uri == null || !hasReadPermission(context, uri)) {
      return false
    }
    val root = DocumentFile.fromTreeUri(context, uri) ?: return false
    return root.exists() && root.isDirectory
  }

  fun folderLabel(context: Context, uri: Uri): String {
    val name = DocumentFile.fromTreeUri(context, uri)?.name
    return if (!name.isNullOrBlank()) name else uri.toString()
  }

  /**
   * Where a picked folder is, for telling two of the same name apart:
   * "Internal storage › ROMs/xbox" (the external storage provider's tree
   * IDs are volume:path; another provider's folder shows its own label).
   */
  fun folderPlace(context: Context, uri: Uri): String {
    val id = try {
      DocumentsContract.getTreeDocumentId(uri)
    } catch (_: IllegalArgumentException) {
      return folderLabel(context, uri)
    }
    if (uri.authority != EXTERNAL_STORAGE_AUTHORITY || ':' !in id) {
      return folderLabel(context, uri)
    }
    val volume = id.substringBefore(':')
    val where = context.getString(
      if (volume == "primary") R.string.storage_internal else R.string.storage_removable,
    )
    return "$where › ${id.substringAfter(':')}"
  }

  /** The app's access to a folder it no longer lists. */
  fun releasePermission(context: Context, uri: Uri) {
    try {
      context.contentResolver.releasePersistableUriPermission(
        uri,
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
      )
    } catch (_: SecurityException) {
    }
  }

  /** Copy native DDS/PNG captures from the native staging folder to the user-picked SAF folder. */
  fun exportTextureDumps(context: Context, treeUri: Uri): Int {
    val source = java.io.File(context.filesDir, "texture-dumps")
    if (!source.isDirectory) return 0
    val root = DocumentFile.fromTreeUri(context, treeUri)
      ?: throw IllegalStateException("A pasta de destino não está disponível")
    if (!root.exists() || !root.isDirectory || !root.canWrite()) {
      throw IllegalStateException("Sem permissão de gravação na pasta selecionada")
    }
    var copied = 0
    source.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(source).path }.forEach { file ->
      val relative = file.relativeTo(source)
      var parent = root
      relative.parentFile?.let { relativeParent ->
        relativeParent.path.split(java.io.File.separatorChar).filter { it.isNotBlank() }.forEach { name ->
          parent = parent.findFile(name)?.takeIf { it.isDirectory }
            ?: parent.createDirectory(name)
            ?: throw IllegalStateException("Não foi possível criar a pasta " + name)
        }
      }
      parent.findFile(file.name)?.delete()
      val target = parent.createFile("application/octet-stream", file.name)
        ?: throw IllegalStateException("Não foi possível criar " + file.name)
      context.contentResolver.openOutputStream(target.uri, "w").use { output ->
        if (output == null) throw IllegalStateException("Não foi possível abrir " + file.name)
        file.inputStream().use { input -> input.copyTo(output) }
      }
      copied++
    }
    return copied
  }

  private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
}
