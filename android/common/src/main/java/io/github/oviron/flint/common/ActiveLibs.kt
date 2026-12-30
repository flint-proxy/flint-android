package io.github.oviron.flint.common

import android.content.Context
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest

// Pointer file (filesDir/active-libs.json) naming, per core label, the directory to
// System.load the core .so from. Written atomically by the main process (LibraryPlugin);
// read by :remote (mihomo). An absent/invalid label means the caller falls back to
// applicationInfo.nativeLibraryDir (the APK-bundled default), so a missing or corrupt
// pointer can never brick core loading. When :remote cannot load the selected dir it
// swaps the pointer for a failure record under "<label>-failed", kept until the user
// picks a core again or dismisses it.
//
// A core is loaded only as Flint installed it: AarInstaller checks a download's
// signatures, extracts it under filesDir/libs and records each .so's SHA-256
// under "verified". :remote hashes the files again before it loads them, so a
// file put there or changed by anything else is refused, not run.
object ActiveLibs {
    const val MIHOMO = "mihomo"
    const val CONCORD = "concord"

    val MIHOMO_SO = listOf("libclash.so", "libmihomo-jni.so")
    val CONCORD_SO = listOf("libconcord.so", "libconcord-jni.so")

    fun requiredSoFor(label: String): List<String> = when (label) {
        CONCORD -> CONCORD_SO
        MIHOMO -> MIHOMO_SO
        else -> throw IllegalArgumentException("Unknown core label: $label")
    }

    private fun of(context: Context) = ActiveLibsFile(context.filesDir)

    // The selected dir as written, whether or not it may be loaded.
    fun pointerFor(context: Context, label: String): String? = of(context).pointerFor(label)

    // The selected dir while it is one Flint installed and its files are there,
    // for the UI; the loader checks their hashes too ([rejection]).
    fun dirFor(context: Context, label: String, requiredSo: List<String>, bridgeAbi: Int): String? =
        of(context).dirFor(label, requiredSo, bridgeAbi)

    // The bridge an installed core was made for; null when it was not recorded.
    fun bridgeAbi(context: Context, dir: File): Int? = of(context).bridgeAbi(dir)

    // Whether [dir] may be loaded: the folder to load from, or why not.
    fun check(context: Context, dir: String, requiredSo: List<String>, bridgeAbi: Int): ActiveLibsFile.Check =
        of(context).check(dir, requiredSo, bridgeAbi)

    fun recordVerified(context: Context, dir: File, requiredSo: List<String>, filesIn: File, bridgeAbi: Int) =
        of(context).recordVerified(dir, requiredSo, filesIn, bridgeAbi)

    fun installed(context: Context): List<File> = of(context).installed()

    fun setActive(context: Context, label: String, dir: String?) = of(context).setActive(label, dir)

    fun markFailed(context: Context, label: String, dir: String, reason: String) =
        of(context).markFailed(label, dir, reason)

    fun failure(context: Context, label: String): LoadFailure? = of(context).failure(label)

    fun clearFailure(context: Context, label: String) = of(context).clearFailure(label)

    fun selectedEngine(context: Context, defaultIfUnset: String): String =
        of(context).selectedEngine(defaultIfUnset)

    fun setSelectedEngine(context: Context, label: String) = of(context).setSelectedEngine(label)

    fun recordRunning(context: Context, label: String, dir: String?) = of(context).recordRunning(label, dir)

    fun running(context: Context): RunningCore? = of(context).running()

    // The engine until the person picks one: canary and dev try the Concord they carry.
    fun defaultEngine(context: Context): String {
        val tries = context.packageName.endsWith(".canary") || context.packageName.endsWith(".dev")
        return if (tries && isBundled(context, CONCORD)) CONCORD else MIHOMO
    }

    // Whether the APK carries the core; the stable one leaves Concord to a download.
    fun isBundled(context: Context, label: String): Boolean =
        requiredSoFor(label).all { File(context.applicationInfo.nativeLibraryDir, it).isFile }
}

// A selection that :remote could not load: which ("" for a core with no folder
// of its own), why, and when (epoch ms).
data class LoadFailure(val dir: String, val reason: String, val at: Long)

// The core :remote loaded last: [dir] is a downloaded core's folder, null for the APK's own copy.
data class RunningCore(val label: String, val dir: String?) {
    // A downloaded core's folder is named "<label>-v<version>".
    val downloadedVersion: String?
        get() = dir?.let { File(it).name.removePrefix("$label-v") }
}

// [ActiveLibs] on one files folder.
class ActiveLibsFile(private val filesDir: File) {
    val root = File(filesDir, LIBS_DIR)

    private val file = File(filesDir, "active-libs.json")

    private fun failedKey(label: String) = "$label-failed"

    private fun read(): JsonObject = try {
        if (file.exists()) JsonParser.parseString(file.readText()).asJsonObject else JsonObject()
    } catch (e: IOException) {
        unreadable(e)
    } catch (e: RuntimeException) {
        // Gson's parse fails with runtime exceptions of its own.
        unreadable(e)
    }

    private fun unreadable(e: Exception): JsonObject {
        GlobalState.log("active-libs.json does not read: ${e.javaClass.simpleName}")
        return JsonObject()
    }

    // The main process and :remote both write the file: each change reads,
    // changes and replaces it holding a lock on active-libs.lock, which the
    // other process waits for (a FileLock is held per process, so threads of
    // one take turns on [lock] first). The temp file is this write's own, and a
    // replace that does not happen is an error, not a quiet success.
    private fun update(change: (JsonObject) -> Unit): Unit = synchronized(lock) {
        RandomAccessFile(File(filesDir, LOCK_FILE), "rw").use { locked ->
            val held = locked.channel.lock()
            try {
                val json = read().also(change)
                val tmp = File.createTempFile("active-libs", ".tmp", filesDir)
                try {
                    tmp.writeText(json.toString())
                    if (!tmp.renameTo(file)) throw IOException("active-libs.json was not replaced")
                } finally {
                    tmp.delete()
                }
            } finally {
                held.release()
            }
        }
    }

    private fun JsonObject.string(name: String): String? =
        get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

    fun pointerFor(label: String): String? = read().string(label)?.takeIf { it.isNotEmpty() }

    fun bridgeAbi(dir: File): Int? =
        installedFolder(dir.path)?.let { recorded(it) }?.get(BRIDGE_ABI)?.toIntOrNull()

    fun dirFor(label: String, requiredSo: List<String>, bridgeAbi: Int? = null): String? {
        val dir = pointerFor(label) ?: return null
        val folder = installedFolder(dir) ?: return null
        val installedAbi = bridgeAbi(folder)
        if (bridgeAbi != null && installedAbi != null && installedAbi != bridgeAbi) return null
        return dir.takeIf { recorded(folder) != null && requiredSo.all { File(folder, it).isFile } }
    }

    // Whether [dir] may be loaded: the folder to load from, resolved, or why not.
    data class Check(val folder: File?, val rejection: String?)

    fun check(dir: String, requiredSo: List<String>, bridgeAbi: Int? = null): Check {
        val folder = installedFolder(dir) ?: return Check(null, "not a core Flint installed")
        val hashes = recorded(folder) ?: return Check(null, "not checked at install; install it again")
        // An app update may speak another bridge than the core it finds installed.
        // Cores installed by older versions have no record of theirs.
        val installedAbi = bridgeAbi(folder)
        if (bridgeAbi != null && installedAbi != null && installedAbi != bridgeAbi) {
            return Check(null, "made for another version of Flint")
        }
        val rejection = requiredSo.firstNotNullOfOrNull { fileRejection(File(folder, it), hashes[it]) }
        return Check(folder.takeIf { rejection == null }, rejection)
    }

    fun rejection(dir: String, requiredSo: List<String>): String? = check(dir, requiredSo).rejection

    private fun fileRejection(lib: File, recorded: String?): String? {
        // The loader opens the name; a link would let it open other bytes than were hashed.
        if (Files.isSymbolicLink(lib.toPath())) return "${lib.name} is a link"
        if (!lib.isFile) return "missing ${lib.name}"
        val hash = try {
            sha256(lib)
        } catch (e: IOException) {
            return "${lib.name} does not read: ${e.javaClass.simpleName}"
        }
        return "${lib.name} changed since its install".takeIf { hash != recorded }
    }

    // [dir], extracted from a download whose signatures checked, may be loaded
    // with the files as they are now in [filesIn]: the installer records them
    // while they are still unpacked apart, before it moves them to [dir], so
    // [dir] never exists without its record. Records of folders since deleted go.
    fun recordVerified(dir: File, requiredSo: List<String>, filesIn: File = dir, bridgeAbi: Int? = null) {
        val folder = installedFolder(dir.path) ?: throw IOException("${dir.path} is outside ${root.path}")
        val hashes = JsonObject().apply {
            requiredSo.forEach { addProperty(it, sha256(File(filesIn, it))) }
            bridgeAbi?.let { addProperty(BRIDGE_ABI, it) }
        }
        update { json ->
            val verified = json.getAsJsonObject(VERIFIED)?.deepCopy() ?: JsonObject()
            verified.keySet().filterNot { File(it).isDirectory }.forEach(verified::remove)
            verified.add(folder.path, hashes)
            json.add(VERIFIED, verified)
        }
    }

    // The cores installed and usable: folders under the libs folder with their
    // record. One without (left by an older version, or an install cut short)
    // cannot be loaded, so it is removed rather than offered. Folders still
    // being unpacked (.tmp) are left alone.
    fun installed(): List<File> {
        val folders = root.listFiles { f -> f.isDirectory && !f.name.endsWith(TMP) } ?: return emptyList()
        val (usable, unusable) = folders.partition { folder ->
            installedFolder(folder.path)?.let { recorded(it) } != null
        }
        unusable.forEach { folder ->
            GlobalState.log("Removing unverified core folder ${folder.name}")
            folder.deleteRecursively()
        }
        return usable
    }

    private fun recorded(folder: File): Map<String, String>? =
        read().getAsJsonObject(VERIFIED)?.getAsJsonObject(folder.path)
            ?.entrySet()?.associate { (so, hash) -> so to hash.asString }

    // [dir] as a folder right under the libs folder, links resolved; null when it is not one.
    private fun installedFolder(dir: String): File? {
        val folder = runCatching { File(dir).canonicalFile }.getOrNull() ?: return null
        val libs = runCatching { root.canonicalFile }.getOrNull() ?: return null
        return folder.takeIf { it.parentFile == libs }
    }

    // A new selection, the bundled default included, also forgets an earlier failure.
    fun setActive(label: String, dir: String?) = update { json ->
        if (dir == null) json.remove(label) else json.addProperty(label, dir)
        json.remove(failedKey(label))
    }

    // :remote could not load [dir] ("" for the APK's copy): drop the pointer and
    // record why, unless another core was picked meanwhile, which it says nothing of.
    // A download that does not load loses its record too, so it is no longer offered
    // as installed ([installed] deletes it) but to be downloaded again.
    fun markFailed(label: String, dir: String, reason: String) = update { json ->
        if (json.string(label).orEmpty() != dir) return@update
        json.remove(label)
        installedFolder(dir)?.let { json.getAsJsonObject(VERIFIED)?.remove(it.path) }
        json.add(
            failedKey(label),
            JsonObject().apply {
                addProperty("dir", dir)
                addProperty("reason", reason)
                addProperty("at", System.currentTimeMillis())
            },
        )
    }

    // Returns the active engine label ("concord" or "mihomo").
    // If unset, resolves once (respecting an existing mihomo pointer when concord has none)
    // and persists it so a later pointer cleanup on failure never flips the default.
    fun selectedEngine(defaultIfUnset: String): String {
        val snapshot = read()
        snapshot.string(SELECTED_ENGINE)?.takeIf { it == ActiveLibs.CONCORD || it == ActiveLibs.MIHOMO }
            ?.let { return it }
        val resolved = if (snapshot.string(ActiveLibs.MIHOMO) != null && snapshot.string(ActiveLibs.CONCORD) == null) {
            ActiveLibs.MIHOMO
        } else {
            validateEngine(defaultIfUnset)
        }
        runCatching {
            update { json ->
                if (json.string(SELECTED_ENGINE) == null) {
                    json.addProperty(SELECTED_ENGINE, resolved)
                }
            }
        }
        return read().string(SELECTED_ENGINE)
            ?.takeIf { it == ActiveLibs.CONCORD || it == ActiveLibs.MIHOMO }
            ?: resolved
    }

    fun setSelectedEngine(label: String) {
        val valid = validateEngine(label)
        update { json -> json.addProperty(SELECTED_ENGINE, valid) }
    }

    // What :remote loaded, which is not always what was selected: a core that
    // does not load gives way to another one.
    fun recordRunning(label: String, dir: String?) {
        val core = RunningCore(label, dir)
        if (running() == core) return
        update { json ->
            json.add(
                RUNNING,
                JsonObject().apply {
                    addProperty("label", label)
                    dir?.let { addProperty("dir", it) }
                },
            )
        }
    }

    fun running(): RunningCore? {
        val record = read().get(RUNNING)?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return record.string("label")?.let { RunningCore(it, record.string("dir")) }
    }

    private fun validateEngine(label: String): String = when (label) {
        ActiveLibs.CONCORD, ActiveLibs.MIHOMO -> label
        else -> throw IllegalArgumentException("Unknown core label: $label")
    }

    fun failure(label: String): LoadFailure? {
        val record = read().get(failedKey(label))?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        return runCatching {
            LoadFailure(record["dir"].asString, record["reason"].asString, record["at"].asLong)
        }.getOrNull()
    }

    fun clearFailure(label: String) = update { json -> json.remove(failedKey(label)) }

    private companion object {
        const val LIBS_DIR = "libs"
        const val VERIFIED = "verified"
        const val BRIDGE_ABI = "bridgeAbi"
        const val SELECTED_ENGINE = "selectedEngine"
        const val RUNNING = "running"
        const val LOCK_FILE = "active-libs.lock"
        const val TMP = ".tmp"

        // One process writes at a time; the main process and :remote may still
        // overlap, as before, and the rename keeps each write whole.
        val lock = Any()

        fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE * 16)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
