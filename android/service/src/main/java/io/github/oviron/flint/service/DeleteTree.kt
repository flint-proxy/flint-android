package io.github.oviron.flint.service

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption

/** Deletes [target] with all in it, if it is there. A link goes itself, never what it leads to. */
internal fun deleteTree(target: File) {
    val path = target.toPath()
    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) target.listFiles()?.forEach(::deleteTree)
    Files.deleteIfExists(path)
}
