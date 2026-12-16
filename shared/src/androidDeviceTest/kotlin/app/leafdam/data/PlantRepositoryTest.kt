package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class PlantRepositoryTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = context.getDatabasePath("plant-repository-test.db")

    private fun open(): LeafdamDatabase =
        Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath).buildLeafdamDatabase()

    @BeforeTest
    @AfterTest
    fun deleteDatabase() {
        context.deleteDatabase(dbFile.absolutePath)
    }

    @Test
    fun savedNamesAreReadBackInSaveOrder() = runBlocking {
        val db = open()
        val repository = PlantRepository(db)

        val monstera = repository.add("몬스테라")
        val stucky = repository.add("스투키 🌵 (거실)")

        assertEquals(
            listOf(Plant(monstera.id, "몬스테라"), Plant(stucky.id, "스투키 🌵 (거실)")),
            repository.getAll(),
        )
        db.close()
    }

    @Test
    fun daoInsertsAndReadsRows() = runBlocking {
        val db = open()

        val id = db.plantDao().insert(PlantEntity(name = "고무나무"))

        assertEquals(listOf(PlantEntity(id, "고무나무")), db.plantDao().getAll())
        db.close()
    }

    @Test
    fun namesSurviveClosingAndReopeningTheDatabase() = runBlocking {
        val first = open()
        val saved = listOf(PlantRepository(first).add("몬스테라"), PlantRepository(first).add("스투키"))
        first.close()

        val reopened = open()
        assertEquals(saved, PlantRepository(reopened).getAll())
        reopened.close()
    }

    @Test
    fun blankNameIsRejectedAndNothingIsStored() = runBlocking {
        val db = open()
        val repository = PlantRepository(db)

        assertFailsWith<IllegalArgumentException> { repository.add("") }
        assertFailsWith<IllegalArgumentException> { repository.add(" \n\t") }

        assertEquals(emptyList(), repository.getAll())
        db.close()
    }
}
