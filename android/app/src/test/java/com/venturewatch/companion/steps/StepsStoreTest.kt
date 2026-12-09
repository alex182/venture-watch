package com.venturewatch.companion.steps

import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class StepsStoreTest {
    @Test
    fun savesMergesAndReadsBack() = runTest {
        val dir = Files.createTempDirectory("steps").toFile()
        val file = File(dir, "steps.json")
        val day = LocalDate.of(2026, 12, 9)
        val store = StepsStore(file)
        store.put(day, List(24) { if (it == 9) 300 else 0 })
        store.put(day, List(24) { if (it == 10) 50 else 0 })
        assertEquals(350, store.total(day))
        // A new store (the app restarted) reads the same.
        assertEquals(350, StepsStore(file).total(day))
        // A broken file: start empty, don't crash.
        file.writeText("not json")
        assertEquals(0, StepsStore(file).total(day))
        dir.deleteRecursively()
    }
}
