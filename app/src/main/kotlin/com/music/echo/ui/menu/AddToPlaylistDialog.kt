package echo.music.iad1tya.ui.menu

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.music.innertube.YouTube
import com.music.innertube.utils.parseCookieString
import echo.music.iad1tya.LocalDatabase
import echo.music.iad1tya.R
import echo.music.iad1tya.constants.AddToPlaylistSortDescendingKey
import echo.music.iad1tya.constants.AddToPlaylistSortTypeKey
import echo.music.iad1tya.constants.InnerTubeCookieKey
import echo.music.iad1tya.constants.ListThumbnailSize
import echo.music.iad1tya.constants.PlaylistSortType
import echo.music.iad1tya.db.MusicDatabase
import echo.music.iad1tya.db.entities.Playlist
import echo.music.iad1tya.ui.component.CreatePlaylistDialog
import echo.music.iad1tya.ui.component.DefaultDialog
import echo.music.iad1tya.ui.component.ListDialog
import echo.music.iad1tya.ui.component.ListItem
import echo.music.iad1tya.ui.component.PlaylistListItem
import echo.music.iad1tya.ui.component.SortHeader
import echo.music.iad1tya.utils.listItemShape
import echo.music.iad1tya.utils.rememberEnumPreference
import echo.music.iad1tya.utils.rememberPreference
import echo.music.iad1tya.viewmodels.PlaylistsViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private suspend fun removeSongsFromPlaylist(
  database: MusicDatabase,
  playlist: Playlist,
  songIds: List<String>,
) {
  val maps =
    songIds
      .distinct()
      .flatMap(database::playlistSongMaps)
      .filter { it.playlistId == playlist.id }
      .sortedByDescending { it.position }
  if (maps.isEmpty()) return

  database.transaction {
    maps.forEach { map ->
      move(map.playlistId, map.position, Int.MAX_VALUE)
      delete(map.copy(position = Int.MAX_VALUE))
    }
  }
  playlist.playlist.browseId?.let { browseId ->
    maps.forEach { map ->
      map.setVideoId?.let { setVideoId ->
        YouTube.removeFromPlaylist(browseId, map.songId, setVideoId)
      }
    }
  }
}

@Composable
fun AddToPlaylistDialog(
  isVisible: Boolean,
  allowSyncing: Boolean = true,
  initialTextFieldValue: String? = null,
  initialSongIds: List<String>,
  onGetSong: suspend (Playlist) -> List<String>,
  onDismiss: () -> Unit,
  viewModel: PlaylistsViewModel = hiltViewModel(),
) {
  val database = LocalDatabase.current
  val context = LocalContext.current
  val coroutineScope = rememberCoroutineScope()
  val (sortType, onSortTypeChange) =
    rememberEnumPreference(AddToPlaylistSortTypeKey, PlaylistSortType.NAME)
  val (sortDescending, onSortDescendingChange) =
    rememberPreference(AddToPlaylistSortDescendingKey, false)
  val playlists by viewModel.allPlaylists.collectAsState()
  val (innerTubeCookie) = rememberPreference(InnerTubeCookieKey, "")
  val isLoggedIn = remember(innerTubeCookie) { "SAPISID" in parseCookieString(innerTubeCookie) }
  var showCreatePlaylistDialog by rememberSaveable { mutableStateOf(false) }

  var showDuplicateDialog by remember { mutableStateOf(false) }
  var selectedPlaylistIds by remember { mutableStateOf(emptySet<String>()) }
  var initiallySelectedPlaylistIds by remember { mutableStateOf(emptySet<String>()) }
  var membershipLoadedForSongIds by remember { mutableStateOf<Set<String>?>(null) }
  var pendingActions by remember {
    mutableStateOf<List<Triple<Playlist, List<String>, List<String>>>>(emptyList())
  }
  var pendingPlaylistRemovals by remember { mutableStateOf<List<Playlist>>(emptyList()) }
  var searchQuery by rememberSaveable { mutableStateOf("") }
  val trackedSongIds = remember(initialSongIds) { initialSongIds.distinct() }

  LaunchedEffect(isVisible) {
    if (!isVisible) {
      selectedPlaylistIds = emptySet()
      initiallySelectedPlaylistIds = emptySet()
      membershipLoadedForSongIds = null
      pendingActions = emptyList()
      pendingPlaylistRemovals = emptyList()
    }
  }

  LaunchedEffect(isVisible, playlists, trackedSongIds) {
    if (!isVisible) return@LaunchedEffect
    val songIds = trackedSongIds.toSet()
    if (membershipLoadedForSongIds == songIds) return@LaunchedEffect
    if (songIds.isNotEmpty() && playlists.isEmpty()) return@LaunchedEffect

    val existingPlaylistIds =
      withContext(Dispatchers.IO) {
        playlists
          .filter { playlist ->
            songIds.isNotEmpty() &&
              database.playlistDuplicates(playlist.id, songIds.toList()).containsAll(songIds)
          }
          .mapTo(mutableSetOf()) { it.id }
      }
    initiallySelectedPlaylistIds = existingPlaylistIds
    selectedPlaylistIds = existingPlaylistIds
    membershipLoadedForSongIds = songIds
  }

  val filteredPlaylists =
    remember(playlists, searchQuery) {
      if (searchQuery.isBlank()) {
        playlists
      } else {
        playlists.filter { it.playlist.name.contains(searchQuery, ignoreCase = true) }
      }
    }

  val totalDuplicatesCount =
    remember(pendingActions) {
      pendingActions.flatMap { it.third }.distinct().size
    }
  val selectionReady = membershipLoadedForSongIds == trackedSongIds.toSet()

  fun togglePlaylistSelection(playlistId: String) {
    selectedPlaylistIds =
      if (playlistId in selectedPlaylistIds) {
        selectedPlaylistIds - playlistId
      } else {
        selectedPlaylistIds + playlistId
      }
  }

  fun showAddedToast(targets: List<Playlist>) {
    if (targets.isEmpty()) return
    val label =
      if (targets.size == 1) targets.first().playlist.name else "${targets.size} playlists"
    Toast.makeText(
        context,
        context.getString(R.string.added_to_playlist, label),
        Toast.LENGTH_SHORT,
      )
      .show()
  }

  fun showRemovedToast(targets: List<Playlist>) {
    if (targets.isEmpty()) return
    val label =
      if (targets.size == 1) targets.first().playlist.name else "${targets.size} playlists"
    Toast.makeText(
        context,
        context.getString(R.string.removed_song_from_playlist, label),
        Toast.LENGTH_SHORT,
      )
      .show()
  }

  if (isVisible) {
    val totalItemsCount = 1 + filteredPlaylists.size
    ListDialog(
      onDismiss = onDismiss,
      bottomBar = {
        Row(
          horizontalArrangement = Arrangement.End,
          verticalAlignment = Alignment.CenterVertically,
          modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
        ) {
          TextButton(onClick = onDismiss) {
            Text(stringResource(android.R.string.cancel))
          }
          Spacer(Modifier.width(8.dp))
          Button(
            enabled = selectionReady && selectedPlaylistIds != initiallySelectedPlaylistIds,
            onClick = {
              val targets =
                playlists.filter {
                  it.id in selectedPlaylistIds && it.id !in initiallySelectedPlaylistIds
                }
              val removals =
                playlists.filter {
                  it.id in initiallySelectedPlaylistIds && it.id !in selectedPlaylistIds
                }
              if (targets.isEmpty() && removals.isEmpty()) return@Button
              coroutineScope.launch {
                val resolved =
                  withContext(Dispatchers.IO) {
                    var cachedIds: List<String>? = null
                    targets.map { playlist ->
                      val ids =
                        cachedIds ?: onGetSong(playlist).distinct().also { cachedIds = it }
                      val dupes =
                        if (ids.isEmpty()) emptyList()
                        else database.playlistDuplicates(playlist.id, ids)
                      Triple(playlist, ids, dupes)
                    }
                  }
                val hasDuplicates = resolved.any { it.third.isNotEmpty() }
                if (hasDuplicates) {
                  pendingActions = resolved
                  pendingPlaylistRemovals = removals
                  showDuplicateDialog = true
                } else {
                  onDismiss()
                  withContext(Dispatchers.IO) {
                    removals.forEach { removeSongsFromPlaylist(database, it, trackedSongIds) }
                    resolved.forEach { (playlist, ids, _) ->
                      if (ids.isEmpty()) return@forEach
                      database.addSongToPlaylist(playlist, ids)
                      playlist.playlist.browseId?.let { plist ->
                        ids.forEach { YouTube.addToPlaylist(plist, it) }
                      }
                    }
                  }
                  showAddedToast(resolved.filter { it.second.isNotEmpty() }.map { it.first })
                  showRemovedToast(removals)
                }
              }
            },
          ) {
            Text("${stringResource(R.string.done)} (${selectedPlaylistIds.size})")
          }
        }
      },
    ) {
      item {
        ListItem(
          title = stringResource(R.string.create_playlist),
          thumbnailContent = {
            Image(
              painter = painterResource(R.drawable.add),
              contentDescription = null,
              colorFilter = ColorFilter.tint(MaterialTheme.colorScheme.onBackground),
              modifier = Modifier.size(ListThumbnailSize),
            )
          },
          shape = listItemShape(index = 0, count = totalItemsCount),
          modifier = Modifier.clickable { showCreatePlaylistDialog = true },
        )
      }

      if (playlists.isNotEmpty()) {
        item {
          OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = {
              Text(
                text = stringResource(R.string.search),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
              )
            },
            leadingIcon = {
              Icon(
                painter = painterResource(R.drawable.search),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
              )
            },
            trailingIcon = {
              if (searchQuery.isNotEmpty()) {
                IconButton(onClick = { searchQuery = "" }) {
                  Icon(
                    painter = painterResource(R.drawable.close),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                }
              }
            },
            singleLine = true,
            shape = RoundedCornerShape(24.dp),
            colors =
              OutlinedTextFieldDefaults.colors(
                focusedBorderColor = MaterialTheme.colorScheme.primary,
                unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                unfocusedContainerColor =
                  MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                cursorColor = MaterialTheme.colorScheme.primary,
              ),
            textStyle = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
          )
        }
      }

      if (playlists.isNotEmpty()) {
        item {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 16.dp),
          ) {
            SortHeader(
              sortType = sortType,
              sortDescending = sortDescending,
              onSortTypeChange = onSortTypeChange,
              onSortDescendingChange = onSortDescendingChange,
              sortTypeText = { sortType ->
                when (sortType) {
                  PlaylistSortType.CREATE_DATE -> R.string.sort_by_create_date
                  PlaylistSortType.NAME -> R.string.sort_by_name
                  PlaylistSortType.SONG_COUNT -> R.string.sort_by_song_count
                  PlaylistSortType.LAST_UPDATED -> R.string.sort_by_last_updated
                }
              },
            )
          }
        }
      }

      if (filteredPlaylists.isEmpty() && searchQuery.isNotEmpty()) {
        item {
          Text(
            text = stringResource(R.string.no_results_found),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
            textAlign = TextAlign.Center,
          )
        }
      }

      itemsIndexed(filteredPlaylists) { index, playlist ->
        val isSelected = playlist.id in selectedPlaylistIds
        PlaylistListItem(
          playlist = playlist,
          shape = listItemShape(index = index + 1, count = totalItemsCount),
          trailingContent = {
            Checkbox(
              checked = isSelected,
              enabled = selectionReady,
              onCheckedChange = { togglePlaylistSelection(playlist.id) },
            )
          },
          modifier =
            Modifier.clickable(enabled = selectionReady) {
              togglePlaylistSelection(playlist.id)
            },
        )
      }
    }
  }

  if (showCreatePlaylistDialog) {
    CreatePlaylistDialog(
      onDismiss = { showCreatePlaylistDialog = false },
      initialTextFieldValue = initialTextFieldValue,
      allowSyncing = allowSyncing,
    )
  }

  if (showDuplicateDialog) {
    DefaultDialog(
      title = { Text(stringResource(R.string.duplicates)) },
      buttons = {
        TextButton(
          onClick = {
            showDuplicateDialog = false
            onDismiss()
            val actions = pendingActions
            val removals = pendingPlaylistRemovals
            coroutineScope.launch(Dispatchers.IO) {
              val affected = mutableListOf<Playlist>()
              actions.forEach { (playlist, _, dupes) ->
                if (dupes.isEmpty()) return@forEach
                affected.add(playlist)
                removeSongsFromPlaylist(database, playlist, dupes)
              }
              removals.forEach { removeSongsFromPlaylist(database, it, trackedSongIds) }
              withContext(Dispatchers.Main) {
                showRemovedToast((affected + removals).distinctBy { it.id })
              }
            }
          },
        ) {
          Text(
            text = stringResource(R.string.remove_from_playlist),
            color = MaterialTheme.colorScheme.error,
          )
        }

        TextButton(
          onClick = {
            showDuplicateDialog = false
            onDismiss()
            val actions = pendingActions
            val removals = pendingPlaylistRemovals
            coroutineScope.launch(Dispatchers.IO) {
              val added = mutableListOf<Playlist>()
              actions.forEach { (playlist, ids, dupes) ->
                val nonDuplicates = ids.filter { !dupes.contains(it) }
                if (nonDuplicates.isNotEmpty()) {
                  added.add(playlist)
                  database.transaction { addSongToPlaylist(playlist, nonDuplicates) }
                  playlist.playlist.browseId?.let { plist ->
                    nonDuplicates.forEach { YouTube.addToPlaylist(plist, it) }
                  }
                }
              }
              removals.forEach { removeSongsFromPlaylist(database, it, trackedSongIds) }
              withContext(Dispatchers.Main) {
                showAddedToast(added)
                showRemovedToast(removals)
              }
            }
          },
        ) {
          Text(stringResource(R.string.skip_duplicates))
        }

        TextButton(
          onClick = {
            showDuplicateDialog = false
            onDismiss()
            val actions = pendingActions
            val removals = pendingPlaylistRemovals
            coroutineScope.launch(Dispatchers.IO) {
              val added = mutableListOf<Playlist>()
              actions.forEach { (playlist, ids, _) ->
                if (ids.isNotEmpty()) {
                  added.add(playlist)
                  database.transaction { addSongToPlaylist(playlist, ids) }
                  playlist.playlist.browseId?.let { plist ->
                    ids.forEach { YouTube.addToPlaylist(plist, it) }
                  }
                }
              }
              removals.forEach { removeSongsFromPlaylist(database, it, trackedSongIds) }
              withContext(Dispatchers.Main) {
                showAddedToast(added)
                showRemovedToast(removals)
              }
            }
          },
        ) {
          Text(stringResource(R.string.add_anyway))
        }

        TextButton(onClick = { showDuplicateDialog = false }) {
          Text(stringResource(android.R.string.cancel))
        }
      },
      onDismiss = { showDuplicateDialog = false },
    ) {
      Text(
        text =
          if (totalDuplicatesCount == 1) {
            stringResource(R.string.duplicates_description_single)
          } else {
            stringResource(R.string.duplicates_description_multiple, totalDuplicatesCount)
          },
        textAlign = TextAlign.Start,
        modifier = Modifier.align(Alignment.Start),
      )
    }
  }
}
