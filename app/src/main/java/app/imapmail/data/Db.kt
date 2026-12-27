package app.imapmail.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
abstract class MailDao {

    // ------------------------------------------------------------ header cache

    @Query("SELECT * FROM headers WHERE accountId = :a AND folder = :f ORDER BY uid DESC")
    abstract suspend fun headers(a: String, f: String): List<MailHeader>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun upsertHeaders(h: List<MailHeader>)

    @Query("DELETE FROM headers WHERE accountId = :a AND folder = :f")
    abstract suspend fun clearFolder(a: String, f: String)

    @Transaction
    open suspend fun replaceHeaders(a: String, f: String, h: List<MailHeader>) {
        clearFolder(a, f)
        upsertHeaders(h)
    }

    @Query("DELETE FROM headers WHERE accountId = :a AND folder = :f AND uid IN (:uids)")
    abstract suspend fun deleteHeaders(a: String, f: String, uids: List<Long>)

    @Query("UPDATE headers SET seen = :seen WHERE accountId = :a AND folder = :f AND uid IN (:uids)")
    abstract suspend fun setSeen(a: String, f: String, uids: List<Long>, seen: Boolean)

    @Query("UPDATE headers SET flagged = :flagged WHERE accountId = :a AND folder = :f AND uid IN (:uids)")
    abstract suspend fun setFlagged(a: String, f: String, uids: List<Long>, flagged: Boolean)

    // ------------------------------------------------------------- body cache

    @Query("SELECT * FROM bodies WHERE accountId = :a AND folder = :f AND uid = :uid")
    abstract suspend fun body(a: String, f: String, uid: Long): CachedBody?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putBody(b: CachedBody)

    @Query("DELETE FROM bodies WHERE rowid NOT IN (SELECT rowid FROM bodies ORDER BY cachedAt DESC LIMIT 300)")
    abstract suspend fun trimBodies()

    // ----------------------------------------------------------------- outbox

    @Insert
    abstract suspend fun insertOutbox(item: OutboxItem): Long

    @Query("SELECT * FROM outbox ORDER BY sendAt")
    abstract fun outboxFlow(): Flow<List<OutboxItem>>

    @Query("SELECT * FROM outbox WHERE id = :id")
    abstract suspend fun outbox(id: Long): OutboxItem?

    @Query("SELECT * FROM outbox WHERE state = 'PENDING' AND sendAt <= :now ORDER BY sendAt")
    abstract suspend fun dueOutbox(now: Long): List<OutboxItem>

    /** Returns 1 when this caller won the right to send the item, 0 otherwise. */
    @Query("UPDATE outbox SET state = 'SENDING' WHERE id = :id AND state = 'PENDING'")
    abstract suspend fun claimOutbox(id: Long): Int

    @Query("UPDATE outbox SET state = :state, error = :error WHERE id = :id")
    abstract suspend fun setOutboxState(id: Long, state: String, error: String?)

    @Query("UPDATE outbox SET state = 'PENDING', error = NULL, sendAt = :sendAt WHERE id = :id")
    abstract suspend fun requeueOutbox(id: Long, sendAt: Long)

    @Query("DELETE FROM outbox WHERE id = :id")
    abstract suspend fun deleteOutbox(id: Long)

    @Query("SELECT MIN(sendAt) FROM outbox WHERE state = 'PENDING'")
    abstract suspend fun nextOutboxTime(): Long?

    @Query("UPDATE outbox SET state = 'FAILED', error = 'Interrupted. Check your Sent folder before retrying.' WHERE state = 'SENDING'")
    abstract suspend fun failInterruptedSends()

    // ---------------------------------------------------------------- snoozes

    @Insert
    abstract suspend fun insertSnooze(s: Snooze): Long

    @Query("SELECT * FROM snoozes ORDER BY until")
    abstract fun snoozesFlow(): Flow<List<Snooze>>

    @Query("SELECT * FROM snoozes WHERE until <= :now")
    abstract suspend fun dueSnoozes(now: Long): List<Snooze>

    @Query("SELECT uid FROM snoozes WHERE accountId = :a AND folder = :f")
    abstract suspend fun snoozedUids(a: String, f: String): List<Long>

    @Query("DELETE FROM snoozes WHERE id = :id")
    abstract suspend fun deleteSnooze(id: Long)

    @Query("SELECT MIN(until) FROM snoozes")
    abstract suspend fun nextSnoozeTime(): Long?

    // --------------------------------------------------------------- contacts

    @Query("SELECT * FROM contacts WHERE email = :email")
    abstract suspend fun contact(email: String): Contact?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putContact(c: Contact)

    @Query(
        "SELECT * FROM contacts WHERE email LIKE '%' || :q || '%' OR name LIKE '%' || :q || '%' " +
            "ORDER BY uses DESC, lastUsed DESC LIMIT 5"
    )
    abstract suspend fun suggest(q: String): List<Contact>

    @Transaction
    open suspend fun bumpContact(email: String, name: String, weight: Int) {
        val e = email.trim().lowercase()
        if (e.isEmpty() || !e.contains('@')) return
        val old = contact(e)
        putContact(
            Contact(
                email = e,
                name = if (name.isNotBlank() && name != e) name else old?.name.orEmpty(),
                lastUsed = System.currentTimeMillis(),
                uses = (old?.uses ?: 0) + weight,
            )
        )
    }

    // ------------------------------------------------------------ housekeeping

    @Query("DELETE FROM headers WHERE accountId = :a")
    abstract suspend fun deleteAccountHeaders(a: String)

    @Query("DELETE FROM bodies WHERE accountId = :a")
    abstract suspend fun deleteAccountBodies(a: String)

    @Query("DELETE FROM outbox WHERE accountId = :a")
    abstract suspend fun deleteAccountOutbox(a: String)

    @Query("DELETE FROM snoozes WHERE accountId = :a")
    abstract suspend fun deleteAccountSnoozes(a: String)

    @Transaction
    open suspend fun deleteAccountData(a: String) {
        deleteAccountHeaders(a)
        deleteAccountBodies(a)
        deleteAccountOutbox(a)
        deleteAccountSnoozes(a)
    }
}

@Database(
    entities = [MailHeader::class, CachedBody::class, OutboxItem::class, Snooze::class, Contact::class],
    version = 1,
    exportSchema = true,
)
abstract class AppDb : RoomDatabase() {
    abstract fun dao(): MailDao

    companion object {
        /**
         * One entry per schema change (version N -> N+1). Rules for adding one:
         *  - `headers` and `bodies` are only a cache of the server: a migration may drop and recreate them.
         *  - `outbox` (queued and scheduled mail), `snoozes` and `contacts` hold data that exists nowhere else:
         *    a migration must keep their rows (ALTER TABLE ... ADD COLUMN, or copy into a new table).
         *  - Bump `version` above, keep `exportSchema = true`, and commit the generated file in `app/schemas/`.
         */
        val MIGRATIONS: Array<Migration> = emptyArray()

        @Volatile
        private var instance: AppDb? = null

        fun get(ctx: Context): AppDb =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(ctx.applicationContext, AppDb::class.java, "mail.db")
                    .addMigrations(*MIGRATIONS)
                    // An upgrade without a migration must fail loudly rather than erase queued mail.
                    .fallbackToDestructiveMigrationOnDowngrade()
                    .build()
                    .also { instance = it }
            }
    }
}
