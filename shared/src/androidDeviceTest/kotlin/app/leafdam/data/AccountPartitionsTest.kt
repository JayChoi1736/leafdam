package app.leafdam.data

import android.content.Context
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import app.leafdam.auth.AccountState
import app.leafdam.auth.ReauthAccount
import app.leafdam.data.WateringEventKind.COMPLETED
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

/**
 * Account partitions against the real Room file (docs/account-partition.md): one device, account
 * A with "몬스테라" and account B with "스투키" (account-data-boundary ACC-05), and records made
 * before any sign-in (AB-1).
 */
class AccountPartitionsTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val dbFile = context.getDatabasePath("account-partitions-test.db")
    private val seoul = TimeZone.of("Asia/Seoul")
    private val due = LocalDate.parse("2027-01-12").toEpochDays()

    /** 2027-01-12 08:00 in Seoul. */
    private val morning = Instant.parse("2027-01-11T23:00:00Z").toEpochMilliseconds()

    private fun open(): LeafdamDatabase =
        Room.databaseBuilder<LeafdamDatabase>(context, dbFile.absolutePath).buildLeafdamDatabase()

    @BeforeTest
    @AfterTest
    fun deleteDatabase() {
        context.deleteDatabase(dbFile.absolutePath)
    }

    /** Everything one account sees, read through the repositories the screens use. */
    private data class Seen(
        val plants: List<Plant>,
        val schedules: List<WateringSchedule>,
        val history: Map<Long, List<String>>,
        val growth: Map<Long, List<String>>,
    )

    /** What the active partition shows, plus what it shows for [probeIds] it should not know about. */
    private suspend fun seen(db: LeafdamDatabase, vararg probeIds: Long): Seen {
        val plants = PlantRepository(db).getAll()
        val ids = (plants.map { it.id } + probeIds.toList()).distinct()
        return Seen(
            plants,
            WateringScheduleRepository(db).getAll(),
            ids.associateWith { id -> WateringRepository(db).historyFor(id).map { it.id } }.filterValues { it.isNotEmpty() },
            ids.associateWith { id -> GrowthRepository(db).recordsFor(id).map { it.id } }.filterValues { it.isNotEmpty() },
        )
    }

    /** A plant with a schedule, one closed watering and one growth record, in the active partition. */
    private suspend fun plantWithHistory(db: LeafdamDatabase, name: String, tag: String): Plant {
        val plant = PlantRepository(db).add(name, "거실")
        WateringScheduleRepository(db).save(WateringSchedule(plant.id, 3, due))
        assertIs<CloseResult.Closed>(WateringRepository(db).close(plant.id, due, COMPLETED, "w-$tag", morning, seoul))
        assertIs<GrowthSaveResult.Saved>(GrowthRepository(db).save("g-$tag", plant.id, due, "$name 새 잎", null, morning))
        return plant
    }

    @Test
    fun eachAccountSeesOnlyItsOwnPlantsScheduleHistoryAndGrowthRecords() = runBlocking {
        val db = open()
        val partitions = AccountPartitions(db)
        partitions.signedIn("user-a")
        val monstera = plantWithHistory(db, "몬스테라", "a")
        val seenByA = seen(db)
        assertEquals(listOf("몬스테라"), seenByA.plants.map { it.name })
        assertEquals(mapOf(monstera.id to listOf("w-a")), seenByA.history)
        assertEquals(mapOf(monstera.id to listOf("g-a")), seenByA.growth)

        // A signs out: nothing of A is visible, not even by id.
        partitions.show(Partition.Guest)
        assertEquals(Seen(emptyList(), emptyList(), emptyMap(), emptyMap()), seen(db, monstera.id))
        assertNull(PlantRepository(db).get(monstera.id))

        partitions.signedIn("user-b")
        val stucky = plantWithHistory(db, "스투키", "b")
        val seenByB = seen(db, monstera.id)
        assertEquals(listOf(Plant(stucky.id, "스투키", "거실")), seenByB.plants)
        assertEquals(listOf(stucky.id), seenByB.schedules.map { it.plantId })
        assertEquals(mapOf(stucky.id to listOf("w-b")), seenByB.history)
        assertEquals(mapOf(stucky.id to listOf("g-b")), seenByB.growth)
        assertNull(WateringRepository(db).editableEvent(monstera.id))
        assertNull(GrowthRepository(db).get(monstera.id, "g-a"))

        // Back to A: A's records are all there, unchanged, and B's are not.
        partitions.signedIn("user-a")
        assertEquals(seenByA, seen(db, stucky.id))
        assertEquals("w-a", WateringRepository(db).editableEvent(monstera.id)?.id)
        db.close()

        // The partition is kept in the file: a restart opens on A again.
        val reopened = open()
        assertEquals(Partition.Account("user-a"), AccountPartitions(reopened).active())
        assertEquals(seenByA, seen(reopened, stucky.id))
        reopened.close()
    }

    @Test
    fun anAccountCannotChangeOrAddToAnotherAccountsRecords() = runBlocking {
        val db = open()
        val partitions = AccountPartitions(db)
        partitions.signedIn("user-a")
        val monstera = plantWithHistory(db, "몬스테라", "a")
        val before = seen(db)

        partitions.signedIn("user-b")
        val plants = PlantRepository(db)
        val watering = WateringRepository(db)
        assertFailsWith<IllegalStateException> { plants.update(monstera.copy(name = "B가 바꾼 이름")) }
        assertFailsWith<IllegalStateException> { WateringScheduleRepository(db).save(WateringSchedule(monstera.id, 1, due)) }
        val anotherDay = morning + 3 * 86_400_000L
        assertEquals(CloseResult.NoSchedule, watering.close(monstera.id, due + 3, COMPLETED, "w-b-on-a", anotherDay, seoul))
        assertFailsWith<IllegalStateException> {
            watering.record(WateringEvent("w-b-raw", monstera.id, COMPLETED, morning, RecordedDate.Fixed(due, "Asia/Seoul")))
        }
        assertEquals(EditResult.Refused(EditRefusal.NOT_FOUND), watering.cancel("w-a", anotherDay))
        assertEquals(EditResult.Refused(EditRefusal.NOT_FOUND), watering.correct("w-a", WateringEventKind.SKIPPED, anotherDay))
        assertFailsWith<IllegalStateException> { GrowthRepository(db).save("g-b-on-a", monstera.id, due, "B의 메모", null, morning) }
        // Editing A's growth record by its id from B fails too; it is A's plant.
        assertFailsWith<IllegalStateException> { GrowthRepository(db).save("g-a", monstera.id, due, "B가 고친 메모", null, morning) }

        partitions.signedIn("user-a")
        assertEquals(before, seen(db))
        assertEquals("몬스테라 새 잎", GrowthRepository(db).get(monstera.id, "g-a")?.memo)
        db.close()
    }

    @Test
    fun recordsMadeWithoutAnAccountGoToTheAccountThatSignsInNext() = runBlocking {
        val db = open()
        val partitions = AccountPartitions(db)
        assertEquals(Partition.Guest, partitions.active(), "a new install starts without an account")
        val guestPlant = plantWithHistory(db, "고무나무", "guest")
        val beforeSignIn = seen(db)

        assertEquals(1, partitions.signedIn("user-a"))
        assertEquals(beforeSignIn, seen(db), "A sees what was made before signing in, unchanged")
        assertEquals(0, partitions.signedIn("user-a"), "signing in again moves nothing")

        partitions.show(Partition.Guest)
        assertEquals(Seen(emptyList(), emptyList(), emptyMap(), emptyMap()), seen(db, guestPlant.id))
        assertEquals(0, partitions.signedIn("user-b"), "B gets nothing of what A took over")
        assertEquals(Seen(emptyList(), emptyList(), emptyMap(), emptyMap()), seen(db, guestPlant.id))

        // Made after B signed out, so it is B's to take when B signs in, not A's.
        partitions.show(Partition.Guest)
        PlantRepository(db).add("새 화분")
        assertEquals(1, partitions.signedIn("user-b"))
        assertEquals(listOf("새 화분"), PlantRepository(db).getAll().map { it.name })
        partitions.signedIn("user-a")
        assertEquals(listOf("고무나무"), PlantRepository(db).getAll().map { it.name })
        db.close()
    }

    @Test
    fun theAccountStateDecidesThePartition() = runBlocking {
        val db = open()
        val partitions = AccountPartitions(db)
        PlantRepository(db).add("고무나무")

        partitions.follow(AccountState.Loading)
        assertEquals(Partition.Guest, partitions.active())

        // Waiting for A to sign in again shows A's records and takes over nothing.
        partitions.follow(AccountState.ReauthRequired(ReauthAccount("user-a", "a@example.com")))
        assertEquals(Partition.Account("user-a"), partitions.active())
        assertEquals(emptyList(), PlantRepository(db).getAll())

        partitions.follow(AccountState.SignedIn("user-a", "a@example.com"))
        assertEquals(listOf("고무나무"), PlantRepository(db).getAll().map { it.name })
        assertEquals(Partition.Account("user-a"), partitions.activeFlow().first())

        partitions.follow(AccountState.Loading)
        assertEquals(Partition.Account("user-a"), partitions.active(), "loading keeps the last partition")

        partitions.follow(AccountState.SignedOut)
        assertEquals(Partition.Guest, partitions.activeFlow().first())
        assertEquals(emptyList(), PlantRepository(db).getAll())
        db.close()
    }
}
