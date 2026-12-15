package li.gkd.db

import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.Insert
import androidx.room3.PrimaryKey
import androidx.room3.Query

/** One in-flight restore. Only file names and hashes belong in the database. */
@Entity(tableName = "pending_settings_restore")
data class PendingSettingsRestore(
    val manifest: String,
    @PrimaryKey val slot: Int = 1,
) {
    @Dao
    interface RestoreDao {
        // Never replace a pending commit whose files have not yet been published.
        @Insert
        suspend fun insert(restore: PendingSettingsRestore)

        @Query("SELECT * FROM pending_settings_restore WHERE slot = 1")
        suspend fun pending(): PendingSettingsRestore?

        @Query("DELETE FROM pending_settings_restore WHERE slot = 1 AND manifest = :manifest")
        suspend fun finish(manifest: String): Int
    }
}
