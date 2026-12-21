package app.leafdam.data

import app.leafdam.auth.AccountState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Whose records the screens, reminders and repositories see (docs/account-partition.md). */
sealed interface Partition {
    /** Records made while no account was signed in. */
    data object Guest : Partition

    data class Account(val userId: String) : Partition
}

/**
 * Splits this device's records by account. A plant belongs to the account that was active when it
 * was made, or to no account (guest); its schedule, watering history and growth records follow it.
 * Every repository reads and writes only the active partition, which is kept in the database so
 * reminders started by the system see the same one. Switching never deletes or moves another
 * account's records: they stay on the device until that account signs in again (CF-5, AB-3). Only
 * an account the server deleted is removed ([removeAccount], docs/withdrawal.md).
 */
class AccountPartitions(private val database: LeafdamDatabase) {
    private val dao = database.partitionDao()

    suspend fun active(): Partition = dao.active().toPartition()

    /** The active partition now and after every change. */
    fun activeFlow(): Flow<Partition> = dao.observeActive().map { it.toPartition() }.distinctUntilChanged()

    /**
     * [userId] signed in: records made without an account become theirs first (AB-1), then their
     * partition is shown, in one transaction. Every record of theirs that never went to the change
     * queue (taken over now, or saved before it existed) is queued in the same transaction. Returns
     * how many plants moved. Safe to repeat.
     */
    suspend fun signedIn(userId: String): Int {
        require(userId.isNotBlank()) { "user id must not be blank" }
        return database.write {
            val moved = dao.adoptGuestPlants(userId)
            dao.setActive(ActiveAccountEntity(userId = userId))
            database.queueNeverSent(userId)
            moved
        }
    }

    /** Shows [partition] and moves nothing. Signing out shows [Partition.Guest]. */
    suspend fun show(partition: Partition) {
        dao.setActive(ActiveAccountEntity(userId = (partition as? Partition.Account)?.userId))
    }

    /**
     * Shows the partition [state] stands for: a signed-in account (taking over guest records), the
     * account waiting to sign in again (its own records, AB-2 kept as before), or guest when signed
     * out. An account the server deleted shows guest and is removed ([removeAccount]); the caller
     * deletes the photo files whose ids this returns. Loading changes nothing, so the last
     * partition stays until the stored session is read.
     */
    suspend fun follow(state: AccountState): List<String> {
        when (state) {
            AccountState.Loading -> Unit
            AccountState.SignedOut -> show(Partition.Guest)
            is AccountState.SignedIn -> if (state.userId.isNotBlank()) signedIn(state.userId)
            is AccountState.ReauthRequired -> show(Partition.Account(state.account.userId))
            is AccountState.Deleted -> return removeAccount(state.account.userId)
        }
        return emptyList()
    }

    /**
     * Removes every record of [userId] from this device, for an account the server deleted (TW-2,
     * CF-6): plants, schedules, watering history, growth records, photo metadata, the changes still
     * waiting to be sent, which can therefore never bring the account back, and the server ids. One
     * transaction; guest is shown if [userId] was. Returns the ids of the photos whose files must
     * go too. Safe to repeat.
     */
    suspend fun removeAccount(userId: String): List<String> {
        require(userId.isNotBlank()) { "user id must not be blank" }
        return database.write {
            val photos = dao.photoIdsOf(userId)
            if (dao.active()?.userId == userId) dao.setActive(ActiveAccountEntity(userId = null))
            dao.forgetServerIdsOf(userId)
            dao.deleteChangesOf(userId)
            dao.deletePhotosOf(userId)
            dao.deleteGrowthRecordsOf(userId)
            dao.deleteEventsOf(userId)
            dao.deleteSchedulesOf(userId)
            dao.deletePlantsOf(userId)
            photos
        }
    }

    private fun ActiveAccountEntity?.toPartition(): Partition = this?.userId?.let { Partition.Account(it) } ?: Partition.Guest
}

/**
 * Changes of one account saved on this device that the server has not confirmed yet (CF-5).
 * [ChangeQueue] implements it; [None] answers 0 when no server is configured.
 *
 * Callers ask only for the account whose session is active: before that account signs out, and
 * after it signs in. An implementation sends [userId]'s changes with [userId]'s session only and
 * never another account's (I-2).
 */
interface UnsentChanges {
    /** How many of [userId]'s changes wait to be sent. */
    suspend fun count(userId: String): Int

    /** Tries to send [userId]'s waiting changes now; returns how many still wait. */
    suspend fun send(userId: String): Int

    /** The user asks to upload photo [photoId] again now, after it failed or the server refused it. */
    suspend fun retryPhoto(photoId: String) {}

    companion object {
        val None: UnsentChanges = object : UnsentChanges {
            override suspend fun count(userId: String) = 0

            override suspend fun send(userId: String) = 0
        }
    }
}
