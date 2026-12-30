package echo.music.iad1tya.ui.component

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.offline.Download
import echo.music.iad1tya.R
import echo.music.iad1tya.ui.theme.isNothingTheme
import echo.music.iad1tya.ui.theme.nothing

/**
 * Collection action: it turns green only after every song is available offline.
 * While a collection is partial or still downloading it keeps the download icon.
 */
@Composable
fun CollectionDownloadButton(
  downloadState: Int,
  onDownloadMissing: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val isDownloaded = downloadState == Download.STATE_COMPLETED
  val isNothing = MaterialTheme.isNothingTheme
  val tokens = MaterialTheme.nothing
  val iconTint =
    if (isDownloaded) Color.White
    else if (isNothing) tokens.textPrimary else MaterialTheme.colorScheme.onSurfaceVariant
  val description = stringResource(if (isDownloaded) R.string.saved else R.string.action_download)

  Surface(
    onClick = onDownloadMissing,
    shape = CircleShape,
    color =
      if (isDownloaded) Color(0xFF2E7D32)
      else if (isNothing) tokens.surface1 else MaterialTheme.colorScheme.surfaceVariant,
    border = if (isNothing && !isDownloaded) BorderStroke(1.dp, tokens.border) else null,
    modifier =
      modifier
        .size(48.dp)
        .semantics { contentDescription = description },
  ) {
    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
      Icon(
        painter =
          painterResource(
            if (isDownloaded) R.drawable.offline else R.drawable.download,
          ),
        contentDescription = null,
        tint = iconTint,
        modifier = Modifier.size(20.dp),
      )
    }  }}
