package echo.music.iad1tya.extensions

import echo.music.iad1tya.models.MediaMetadata
import echo.music.iad1tya.models.PersistQueue
import echo.music.iad1tya.models.QueueItemSource
import echo.music.iad1tya.models.QUEUE_SOURCE_EXTRA
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class QueueItemSourcePersistenceTest {
  @Test
  fun manualQueueSourcesSurvivePersistenceAndRestore() {
    val metadata =
      MediaMetadata(
        id = "track-id",
        title = "Track",
        artists = emptyList(),
        duration = 180,
      )

    listOf(QueueItemSource.QUEUE, QueueItemSource.PLAY_NEXT).forEach { source ->
      val queuedItem = metadata.toMediaItem().withQueueSource(source)
      val savedQueue =
        PersistQueue(
          title = null,
          items = listOfNotNull(queuedItem.metadata),
          mediaItemIndex = 0,
          position = 0,
        )
      val restoredQueue =
        ByteArrayOutputStream().use { output ->
          ObjectOutputStream(output).use { it.writeObject(savedQueue) }
          ObjectInputStream(ByteArrayInputStream(output.toByteArray())).use {
            it.readObject() as PersistQueue
          }
        }

      val restoredItem = restoredQueue.items.single().toMediaItem()
      assertEquals(source, restoredItem.metadata?.source)
      assertEquals(
        source.queueSource,
        restoredItem.mediaMetadata.extras?.getString(QUEUE_SOURCE_EXTRA),
      )
    }
  }
}
