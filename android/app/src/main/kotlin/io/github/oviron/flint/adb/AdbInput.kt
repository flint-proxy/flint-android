package io.github.oviron.flint.adb

import android.content.Context
import android.os.ParcelFileDescriptor
import java.io.File

// What a command takes besides its parameters, written before it as
// input/<name>. In a file of the app's own and not in the URI, which shows in
// the list of processes; the command that names it takes it away.
internal object AdbInput {
    private const val PREFIX = "input/"
    private const val KEPT_MS = 10 * 60_000L

    private fun folder(context: Context) = File(context.cacheDir, "adb")

    fun write(context: Context, path: String): ParcelFileDescriptor {
        val name = inputName(path.removePrefix(PREFIX))
        if (!path.startsWith(PREFIX) || name == null) throw noSuchInput(path)
        val folder = folder(context).apply { mkdirs() }
        dropOld(folder)
        return ParcelFileDescriptor.open(
            File(folder, name),
            ParcelFileDescriptor.MODE_WRITE_ONLY or ParcelFileDescriptor.MODE_CREATE or
                ParcelFileDescriptor.MODE_TRUNCATE,
        )
    }

    // The text written as [name], once; null when there is none.
    fun take(context: Context, name: String): String? {
        val file = File(folder(context), inputName(name) ?: return null)
        if (!file.isFile) return null
        return try {
            file.readText()
        } finally {
            file.delete()
        }
    }

    // Written for a command that never came.
    private fun dropOld(folder: File) {
        val before = System.currentTimeMillis() - KEPT_MS
        folder.listFiles()?.filter { it.lastModified() < before }?.forEach { it.delete() }
    }
}

// A file name and nothing that leads out of the folder.
internal fun inputName(name: String): String? = name.takeIf { Regex("[A-Za-z0-9_-]{1,64}").matches(it) }
