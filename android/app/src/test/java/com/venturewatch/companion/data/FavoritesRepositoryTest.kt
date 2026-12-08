package com.venturewatch.companion.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FavoritesRepositoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    /** A fresh DataStore on [file] per call, like the app restarting. */
    private fun <T> withRepo(
        file: File = File(tmp.root, "settings.preferences_pb"),
        block: suspend (FavoritesRepository) -> T
    ): T {
        val scope = CoroutineScope(SupervisorJob())
        try {
            val ds = PreferenceDataStoreFactory.create(scope = scope) { file }
            return runBlocking { block(FavoritesRepository(ds)) }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun addKeepsOrderIgnoresDuplicatesAndSurvivesRestart() {
        val file = File(tmp.root, "a.preferences_pb")
        withRepo(file) {
            assertTrue(it.add("light.a"))
            assertTrue(it.add("light.b"))
            assertFalse(it.add("light.a"))
        }
        assertEquals(listOf("light.a", "light.b"), withRepo(file) { it.favorites.first() })
    }

    @Test
    fun refusesMoreThanMax() = withRepo { repo ->
        repeat(FavoritesRepository.MAX_FAVORITES) { assertTrue(repo.add("light.l$it")) }
        assertFalse(repo.add("light.extra"))
        assertEquals(FavoritesRepository.MAX_FAVORITES, repo.favorites.first().size)
        repo.remove("light.l0")
        assertTrue(repo.add("light.extra"))
        assertEquals("light.extra", repo.favorites.first().last())
    }

    @Test
    fun moveIsClampedAtTheEnds() = withRepo { repo ->
        listOf("light.a", "light.b", "light.c").forEach { repo.add(it) }
        repo.move("light.c", -1)
        assertEquals(listOf("light.a", "light.c", "light.b"), repo.favorites.first())
        repo.move("light.a", -1)
        assertEquals(listOf("light.a", "light.c", "light.b"), repo.favorites.first())
        repo.move("light.a", 5)
        assertEquals(listOf("light.c", "light.b", "light.a"), repo.favorites.first())
        repo.move("light.missing", 1)
        assertEquals(listOf("light.c", "light.b", "light.a"), repo.favorites.first())
    }

    @Test
    fun reorderIgnoresUnknownAndKeepsMissing() = withRepo { repo ->
        listOf("light.a", "light.b", "light.c").forEach { repo.add(it) }
        repo.reorder(listOf("light.c", "light.zzz", "light.a"))
        assertEquals(listOf("light.c", "light.a", "light.b"), repo.favorites.first())
    }
}
