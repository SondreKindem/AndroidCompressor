package dev.compressor

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

object Status {
    const val PENDING = 0
    const val RUNNING = 1
    const val DONE = 2
    const val SKIPPED = 3
    const val FAILED = 4
}

@Entity(tableName = "item", indices = [Index("path", unique = true), Index("status")])
data class Item(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val path: String,
    val ext: String,
    val size: Long,
    val status: Int = Status.PENDING,
    val message: String? = null,
    /** Written before the output file is moved into place, so a crash can be untangled. */
    val outPath: String? = null,
    val outSize: Long = 0,
    /** How many times work was started. Repeated starts without a result mean the item kills the app. */
    val attempts: Int = 0,
)

data class StatusTotal(val status: Int, val count: Int, val size: Long, val outSize: Long)

private const val MATCH = """status != 1 AND (:status IS NULL OR status = :status)
    AND ext IN (:exts) AND size BETWEEN :min AND :max
    AND (:text = '' OR instr(lower(path), lower(:text)) > 0)"""

@Dao
interface QueueDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(items: List<Item>): List<Long>

    @Query("SELECT * FROM item WHERE (:status IS NULL OR status = :status) ORDER BY id")
    fun page(status: Int?): PagingSource<Int, Item>

    @Query("SELECT status, COUNT(*) AS count, SUM(size) AS size, SUM(outSize) AS outSize FROM item GROUP BY status")
    fun totals(): Flow<List<StatusTotal>>

    @Query("SELECT * FROM item WHERE status = 0 ORDER BY id LIMIT 1")
    suspend fun nextPending(): Item?

    @Query("UPDATE item SET status = 1, attempts = attempts + 1, message = NULL, outPath = NULL, outSize = 0 WHERE id = :id")
    suspend fun markRunning(id: Long)

    @Transaction
    suspend fun claimNext(): Item? = nextPending()?.also { markRunning(it.id) }

    @Query("UPDATE item SET outPath = :outPath, outSize = :outSize WHERE id = :id")
    suspend fun recordOutput(id: Long, outPath: String, outSize: Long)

    @Query("UPDATE item SET status = :status, message = :message WHERE id = :id")
    suspend fun finish(id: Long, status: Int, message: String?)

    /** Back to the queue without counting as an attempt. */
    @Query("UPDATE item SET status = 0, attempts = MAX(attempts - 1, 0), outPath = NULL, outSize = 0 WHERE id = :id")
    suspend fun release(id: Long)

    @Query("UPDATE item SET status = 0, attempts = 0, message = NULL, outPath = NULL, outSize = 0 WHERE status = :status")
    suspend fun requeue(status: Int)

    @Query("SELECT * FROM item WHERE status = 1")
    suspend fun running(): List<Item>

    @Query("UPDATE item SET status = 0, outPath = NULL, outSize = 0 WHERE id = :id")
    suspend fun retryAfterCrash(id: Long)

    @Query("SELECT outPath FROM item WHERE status = 2 AND outPath IS NOT NULL")
    suspend fun outputs(): List<String>

    @Query("SELECT * FROM item WHERE status = 0 ORDER BY RANDOM() LIMIT :n")
    suspend fun randomPending(n: Int): List<Item>

    @Query("SELECT * FROM item WHERE id = :id")
    suspend fun get(id: Long): Item?

    @Query("DELETE FROM item WHERE id = :id AND status != 1")
    suspend fun remove(id: Long)

    @Query("DELETE FROM item WHERE status IN (:statuses)")
    suspend fun removeByStatus(statuses: List<Int>)

    @Query("SELECT COUNT(*) FROM item WHERE $MATCH")
    fun countMatching(status: Int?, exts: Set<String>, min: Long, max: Long, text: String): Flow<Int>

    @Query("DELETE FROM item WHERE $MATCH")
    suspend fun removeMatching(status: Int?, exts: Set<String>, min: Long, max: Long, text: String): Int
}

@Database(entities = [Item::class], version = 1, exportSchema = false)
abstract class QueueDb : RoomDatabase() {
    abstract fun queue(): QueueDao
}
