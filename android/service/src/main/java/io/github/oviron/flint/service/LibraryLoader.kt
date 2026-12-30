package io.github.oviron.flint.service

import android.content.Context
import io.github.oviron.flint.common.ActiveLibs
import io.github.oviron.flint.common.Logger
import java.io.File
import java.io.IOException

object LibraryLoader {
    private const val NOT_INSTALLED = "not installed"

    private var attempted: Boolean = false
    private var missing: Boolean = false

    // The active dir the core was loaded from; null when it came from the APK.
    @Volatile
    var loadedFrom: String? = null
        private set

    @Synchronized
    fun load(context: Context) {
        if (attempted) return
        val selected = ActiveLibs.selectedEngine(context, ActiveLibs.defaultEngine(context))
        val adapter = CoreRegistry.forLabel(selected)
        CoreRegistry.use(adapter)
        if (tryLoad(context, adapter)) return
        // Fall back to Mihomo (respecting its verified ActiveLibs pointer) if Concord fails to load.
        if (adapter === ConcordAdapter) {
            val concordReason = if (missing) NOT_INSTALLED else adapter.loadFailureReason()
            Logger.e("LibraryLoader", "concord load failed ($concordReason); falling back to mihomo")
            CoreRegistry.use(MihomoAdapter)
            if (tryLoad(context, MihomoAdapter)) return
            throw IllegalStateException(
                "concord.load failed ($concordReason); mihomo.load failed (${MihomoAdapter.loadFailureReason()})",
            )
        }
        throw IllegalStateException("${adapter.label}.load failed (${adapter.loadFailureReason()})")
    }

    private fun tryLoad(context: Context, adapter: CoreAdapter): Boolean {
        val label = adapter.label
        val selected = ActiveLibs.pointerFor(context, label)
        // Only a core as Flint installed it runs: under its libs folder, each .so
        // as hashed when its signatures checked. One that lost a file (deleted,
        // storage cleared) or changed would otherwise be skipped without a word,
        // or worse, loaded, while the user thinks it is the one they picked.
        val check = selected?.let {
            ActiveLibs.check(context, it, adapter.requiredSo, adapter.expectedBridgeAbi)
        }
        val rejection = check?.rejection
        if (selected != null && rejection != null) {
            markFailed(context, label, selected, rejection)
            Logger.e("LibraryLoader", "active $label dir refused ($rejection); pointer cleared")
        }
        val active = selected.takeIf { rejection == null }
        // The folder as checked, links resolved: what was hashed is what loads.
        val folder = check?.folder?.takeIf { active != null }
        // The stable APK carries no Concord of its own: with none installed there is nothing to try.
        if (folder == null && !ActiveLibs.isBundled(context, label)) {
            missing = true
            if (ActiveLibs.failure(context, label) == null) markFailed(context, label, "", NOT_INSTALLED)
            return false
        }
        // Target 37 refuses to System.load a writable .so; installs before that were writable.
        folder?.let { adapter.requiredSo.forEach { so -> File(it, so).setReadOnly() } }
        val dir = folder?.path ?: context.applicationInfo.nativeLibraryDir
        Logger.i("LibraryLoader", "loading core=$label from=$dir")
        adapter.load(dir)
        if (adapter.isLoaded()) {
            loadedFrom = active
            attempted = true
            recordRunning(context, label, active)
            Logger.i("LibraryLoader", "loaded core=$label from=$dir")
            return true
        }
        // A validated active dir that failed to load (e.g. ABI mismatch) has already mapped
        // a bad .so into this process; retrying bundled in-process can't recover it (the
        // linker caches by soname). Clear the pointer so the next launch loads bundled
        // cleanly. attempted stays false so a transient bundled failure can still retry.
        markFailed(context, label, active.orEmpty(), adapter.loadFailureReason())
        Logger.e("LibraryLoader", "$label failed to load from $dir")
        return false
    }

    // Tells the main process, which counts statistics, the core that runs.
    private fun recordRunning(context: Context, label: String, dir: String?) {
        try {
            ActiveLibs.recordRunning(context, label, dir)
        } catch (e: IOException) {
            Logger.e("LibraryLoader", "running core not recorded: ${e.javaClass.simpleName}")
        }
    }

    // A failure that cannot be written is logged: the bundled core still loads,
    // and the next start checks the selection again.
    private fun markFailed(context: Context, label: String, dir: String, reason: String) {
        try {
            ActiveLibs.markFailed(context, label, dir, reason)
        } catch (e: IOException) {
            Logger.e("LibraryLoader", "load failure not recorded: ${e.javaClass.simpleName}")
        }
    }
}
