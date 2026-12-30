package echo.music.iad1tya.ui.component

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.offline.Download
import echo.music.iad1tya.R
import echo.music.iad1tya.utils.isLocalMediaId

@Composable
fun CollectionMissingDownloadsButton(
  songs: List<Pair<String, String>>,
  downloads: Map<String, Download>,
  onRetry: () -> Unit,
) {
  val missingSongs = remember(songs, downloads) {
    songs.filter { song ->
      val id = song.second
      !id.isLocalMediaId() && downloads[id]?.state != Download.STATE_COMPLETED
    }
  }
  if (missingSongs.isEmpty()) return
  var showDialog by remember(missingSongs) { mutableStateOf(value = false) }
  IconButton(onClick = { showDialog = true }) {
    Icon(
      painter = painterResource(R.drawable.warning),
      contentDescription = stringResource(R.string.missing_downloads_title, missingSongs.size),
      tint = MaterialTheme.colorScheme.error,
    )
  }
  if (showDialog) {
    DefaultDialog(
      onDismiss = { showDialog = false },
      title = { Text(stringResource(R.string.missing_downloads_title, missingSongs.size)) },
      buttons = {
        TextButton(onClick = { showDialog = false; onRetry() }) {
          Text(stringResource(R.string.missing_downloads_retry))
        }
        TextButton(onClick = { showDialog = false }) { Text(stringResource(android.R.string.ok)) }
      },
    ) {
      LazyColumn(modifier = Modifier.fillMaxWidth().height(280.dp)) {
        items(missingSongs) { (title, _) ->
          Text(title, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp))
        }
      }
    }
  }
}
