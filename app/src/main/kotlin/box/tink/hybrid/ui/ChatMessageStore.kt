package box.tink.hybrid.ui

import box.tink.hybrid.data.MessageDao
import box.tink.hybrid.data.MessageEntity

interface ChatMessageStore {
  suspend fun getAll(): List<MessageEntity>

  suspend fun insert(message: MessageEntity)

  suspend fun updateContent(id: String, content: String)

  suspend fun deleteById(id: String)

  suspend fun clear()
}

class RoomChatMessageStore(private val dao: MessageDao) : ChatMessageStore {
  override suspend fun getAll(): List<MessageEntity> = dao.getAll()

  override suspend fun insert(message: MessageEntity) = dao.insert(message)

  override suspend fun updateContent(id: String, content: String) = dao.updateContent(id, content)

  override suspend fun deleteById(id: String) = dao.deleteById(id)

  override suspend fun clear() = dao.clear()
}
