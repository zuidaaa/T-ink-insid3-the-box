package box.tink.hybrid.data

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "messages")
data class MessageEntity(
  @PrimaryKey val id: String,
  val role: String,
  val content: String,
  val backendName: String?,
  val createdAt: Long,
)

@Dao
interface MessageDao {
  @Query("SELECT * FROM messages ORDER BY createdAt ASC")
  fun observeAll(): Flow<List<MessageEntity>>

  @Query("SELECT * FROM messages ORDER BY createdAt ASC")
  suspend fun getAll(): List<MessageEntity>

  @Insert
  suspend fun insert(message: MessageEntity)

  @Query("UPDATE messages SET content = :content WHERE id = :id")
  suspend fun updateContent(id: String, content: String)

  @Query("DELETE FROM messages WHERE id = :id")
  suspend fun deleteById(id: String)

  @Query("DELETE FROM messages")
  suspend fun clear()
}

@Database(entities = [MessageEntity::class], version = 1, exportSchema = false)
abstract class ChatDatabase : RoomDatabase() {
  abstract fun messages(): MessageDao
}
