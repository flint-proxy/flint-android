package io.github.oviron.flint.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ActiveLibsEngineSelectionTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun respectsExistingMihomoPointerAndPersistsDefaultOnce() {
        val file = ActiveLibsFile(tempFolder.root)
        val mihomoDir = File(file.root, "mihomo-1").apply { mkdirs() }.path
        file.setActive(ActiveLibs.MIHOMO, mihomoDir)

        // Even when canary asks for concord as default, an existing mihomo pointer wins once.
        assertEquals(ActiveLibs.MIHOMO, file.selectedEngine(ActiveLibs.CONCORD))

        // After markFailed clears the mihomo pointer, selectedEngine stays mihomo (no silent flip).
        file.markFailed(ActiveLibs.MIHOMO, mihomoDir, "abi mismatch")
        assertNull(file.pointerFor(ActiveLibs.MIHOMO))
        assertEquals(ActiveLibs.MIHOMO, file.selectedEngine(ActiveLibs.CONCORD))
    }

    @Test
    fun markFailedOnlyClearsPointerWhenItMatchesFailedDir() {
        val file = ActiveLibsFile(tempFolder.root)
        val oldDir = File(file.root, "mihomo-old").apply { mkdirs() }.path
        val newDir = File(file.root, "mihomo-new").apply { mkdirs() }.path
        file.setActive(ActiveLibs.MIHOMO, newDir)

        file.markFailed(ActiveLibs.MIHOMO, oldDir, "stale failure")
        assertEquals(newDir, file.pointerFor(ActiveLibs.MIHOMO))
        assertNull("a failure of a core no longer picked", file.failure(ActiveLibs.MIHOMO))

        file.markFailed(ActiveLibs.MIHOMO, newDir, "real failure")
        assertNull(file.pointerFor(ActiveLibs.MIHOMO))
    }

    @Test
    fun setSelectedEngineSwitchesExplicitly() {
        val file = ActiveLibsFile(tempFolder.root)
        assertEquals(ActiveLibs.CONCORD, file.selectedEngine(ActiveLibs.CONCORD))
        file.setSelectedEngine(ActiveLibs.MIHOMO)
        assertEquals(ActiveLibs.MIHOMO, file.selectedEngine(ActiveLibs.CONCORD))
        file.setSelectedEngine(ActiveLibs.CONCORD)
        assertEquals(ActiveLibs.CONCORD, file.selectedEngine(ActiveLibs.MIHOMO))
    }

    @Test
    fun runningCoreIsTheOneLoadedNotTheOneSelected() {
        val file = ActiveLibsFile(tempFolder.root)
        assertNull(file.running())

        file.setSelectedEngine(ActiveLibs.CONCORD)
        file.recordRunning(ActiveLibs.MIHOMO, null)
        assertEquals(RunningCore(ActiveLibs.MIHOMO, null), file.running())
        assertNull(file.running()?.downloadedVersion)
        assertEquals(ActiveLibs.CONCORD, file.selectedEngine(ActiveLibs.MIHOMO))

        val dir = File(file.root, "concord-v0.1.1-oviron.2").path
        file.recordRunning(ActiveLibs.CONCORD, dir)
        assertEquals("0.1.1-oviron.2", file.running()?.downloadedVersion)
    }
}
