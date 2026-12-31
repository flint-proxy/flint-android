package io.github.oviron.flint.adb

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.ParcelFileDescriptor
import android.os.Process
import io.github.oviron.flint.common.GlobalState
import kotlinx.coroutines.launch
import java.io.FileNotFoundException
import java.io.IOException

// Flint for a computer on the other end of adb, with the screen off or in use:
//
//   adb shell "content read --uri 'content://<package>.adb/<command>?<name>=<value>'"
//
// prints one line of JSON (AdbReply); `help` lists the commands. What is long
// or secret, a profile above all, goes in first with `content write` and is
// named by the command that takes it (AdbInput). Android starts the process
// for a command and keeps it for as long as the command runs; nothing of this
// runs between commands.
class AdbProvider : ContentProvider() {

    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        // Read on the binder's thread: anywhere else it is this app's own.
        requireShell(Binder.getCallingUid())
        val path = uri.path.orEmpty().trim('/')
        if (mode != "r") return AdbInput.write(checkNotNull(context), path)
        val params = uri.queryParameterNames.associateWith { uri.getQueryParameter(it).orEmpty() }
        val (read, write) = ParcelFileDescriptor.createReliablePipe()
        GlobalState.launch {
            val reply = AdbCommands.run(path, params)
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(write).use { it.write("$reply\n".toByteArray()) }
            } catch (e: IOException) {
                GlobalState.log("adb $path: nobody reads the answer: ${e.message}")
            }
        }
        return read
    }

    // Only files are served.
    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<String>?) = 0
}

// adb's shell, or root, of whichever user of the phone. Apps have uids of
// their own and cannot pass for either.
internal fun isShell(uid: Int): Boolean = (uid % UIDS_PER_USER).let { it == Process.SHELL_UID || it == Process.ROOT_UID }

private const val UIDS_PER_USER = 100_000

private fun requireShell(uid: Int) {
    if (!isShell(uid)) throw SecurityException("only adb may control Flint")
}

internal fun noSuchInput(path: String) = FileNotFoundException("write to input/<name>, not to $path")
