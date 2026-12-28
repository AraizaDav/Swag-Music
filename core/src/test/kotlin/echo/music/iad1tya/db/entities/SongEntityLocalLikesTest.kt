package echo.music.iad1tya.db.entities

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SongEntityLocalLikesTest {
  @Test
  fun removingFromLibraryPreservesLocalLikeWhenEnabled() {
    val likedAt = LocalDateTime.of(2025, 1, 1, 12, 0)
    val song =
      SongEntity(
        id = "song-id",
        title = "Song",
        liked = true,
        likedDate = likedAt,
        inLibrary = LocalDateTime.of(2025, 1, 1, 10, 0),
      )

    val updated = song.toggleLibrary(syncToYouTube = false, preserveLike = true)

    assertTrue(updated.liked)
    assertEquals(likedAt, updated.likedDate)
    assertNull(updated.inLibrary)
  }
}
