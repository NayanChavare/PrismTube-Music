package com.music.bitchord.ui.components

import com.music.bitchord.ui.icons.BrokenHeart
import com.music.bitchord.ui.icons.SfIcons
import com.music.bitchord.ui.components.trackArtSize
import androidx.compose.ui.layout.ContentScale
import com.music.bitchord.R

import android.net.Uri
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.rememberHaptics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import com.music.bitchord.ui.player.ExpressivePlayerSlider
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.music.bitchord.data.model.LikeStatus
import com.music.bitchord.data.model.ROW_ART_PX
import com.music.bitchord.data.model.Song
import com.music.bitchord.data.model.usesDeviceLikes
import com.music.bitchord.data.model.artworkAt
import com.music.bitchord.data.webdav.WebDavUploads
import com.music.bitchord.download.DownloadState
import com.music.bitchord.download.Downloads
import com.music.bitchord.playback.SleepTimer
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.ui.components.thumbnailBorder
import com.music.bitchord.ui.theme.ArtworkPalette
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Long-press menu for a track, in the shape music apps normally use.
 *
 * The account actions lead — rating, playlists, library — because they are
 * what the menu is opened for; the queue and navigation rows below it were
 * always the fallback for "I meant to do something with this song".
 *
 * Everything that writes to the account is hidden outright when [signedIn] is
 * false rather than shown and refused. Device files and downloaded source tracks
 * without a YouTube identity get the offline player's rows instead:
 * Like and Add to playlist against the device's own playlists (see
 * [com.music.bitchord.data.OfflinePlaylists]), signed in or not.
 *
 * [showSleepTimer] and [onShare] are the player's extras: a sleep timer isn't a
 * property of some row in a list, so it only appears where it means something.
 *
 * [onDownload] is only the *start* of a download — cancelling one and deleting
 * a saved file are answered here, because neither needs anything the caller
 * has. Starting one might: below API 29 it needs a storage permission that only
 * an Activity can ask for.
 *
 * Only the rows, in the iOS panel's own colours: the frame is the host's —
 * [IosMenuPopover] hung off the ⋮ or the player's ⋯ that opened it, or
 * [HeldContextMenu] under the row a hold lifted.
 */
@Composable
fun SongActionsMenu(
    song: Song,
    signedIn: Boolean,
    likeStatus: LikeStatus,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onStartRadio: () -> Unit,
    onDownload: () -> Unit,
    /**
     * Copies this track to the WebDAV server. Null hides the row — the caller
     * passes one only for a readable device file while a server is
     * configured. Uploading while another upload of the same track runs just
     * re-runs it; the conflict dialog keeps that idempotent.
     */
    onUploadToWebDav: (() -> Unit)? = null,
    onToggleLike: () -> Unit,
    onToggleDislike: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onOpenAlbum: (String) -> Unit,
    onOpenArtist: (String) -> Unit,
    modifier: Modifier = Modifier,
    onRemoveFromPlaylist: (() -> Unit)? = null,
    /**
     * Removes this track from the account's listening history. Null hides the
     * row — the History screen passes one only when the menu is opened there.
     */
    onRemoveFromHistory: (() -> Unit)? = null,
    showSleepTimer: Boolean = false,
    /**
     * Switches the playing video to its audio-only cut. Null hides the row
     * (for audio tracks and non-playing rows). See
     * [com.music.bitchord.playback.PlaybackService.smoothSwapCurrentTrackVersion].
     */
    onToggleAudioVersion: (() -> Unit)? = null,
    /**
     * A switch already looked for the audio cut and found none: the row says
     * so, greyed out, rather than offering the same dead end again.
     */
    audioVersionMissing: Boolean = false,
    onShare: (() -> Unit)? = null,
    resolvingLinks: Boolean = false,
    /** Queue rows already belong to the queue, so hide its insertion actions. */
    fromQueue: Boolean = false,
    /** Optional accent override (e.g. the player's artwork accent when opened there). */
    accentColor: Color? = null,
    /** Like is hidden inside the player's own ⋯ menu where the star button sits right beside it. */
    showLike: Boolean = true,
    /** Dislike is shown on library/feed menus, hidden inside the player. */
    showDislike: Boolean = true,
) {
    var showingSongInfo by remember(song.videoId) { mutableStateOf(false) }
    var pickingSleepTimer by remember { mutableStateOf(false) }
    // A menu has no pages to swap, so Song Info opens as a dialog.
    if (showingSongInfo) SongInfoDialog(song) { showingSongInfo = false }
    // Neutral by default so feed/library menus match the panel; the player
    // passes its artwork accent so active glyphs harmonize with the sleeve.
    val palette = neutralMenuPalette(accentColor)
    val liked = likeStatus == LikeStatus.LIKE
    val disliked = likeStatus == LikeStatus.DISLIKE
    // This is about the rating identity, not whether local bytes exist.
    val isOffline = song.usesDeviceLikes(signedIn)
    val canRate = !song.isVideo && (isOffline || signedIn)
    val shareAction = onShare?.takeIf { !isOffline }
    val insideDrawer = LocalInsidePlayerDrawer.current

    val versionGroup = buildList<M3eActionItem> {
        onToggleAudioVersion?.let { action ->
            add(
                M3eActionItem(
                    icon = SfIcons.MusicNote,
                    label = stringResource(
                        if (audioVersionMissing) R.string.no_audio_version else R.string.convert_to_audio,
                    ),
                    enabled = !audioVersionMissing,
                    onClick = action,
                ),
            )
        }
    }

    val showQuickRow = (showLike && canRate) || (showDislike && signedIn && !isOffline)
    val saveGroup = buildList<M3eActionItem> {
        if (canRate) {
            add(
                M3eActionItem(
                    icon = Icons.Rounded.BookmarkAdd,
                    label = stringResource(R.string.add_to_playlist),
                    onClick = onAddToPlaylist,
                ),
            )
        }
        if (!showQuickRow && shareAction != null) {
            add(
                M3eActionItem(
                    icon = Icons.Rounded.Share,
                    label = stringResource(R.string.share),
                    onClick = shareAction,
                ),
            )
        }
        onRemoveFromPlaylist?.let { remove ->
            add(
                M3eActionItem(
                    icon = SfIcons.RemoveFromPlaylist,
                    label = stringResource(R.string.remove_from_playlist),
                    onClick = remove,
                ),
            )
        }
    }

    val downloadItem = rememberDownloadActionItem(song, isOffline, onDownload)
    val webDavItem = rememberWebDavUploadActionItem(song, song.localUri != null, onUploadToWebDav)
    val playbackGroup = buildList<M3eActionItem> {
        add(
            M3eActionItem(
                icon = SfIcons.Radio,
                label = stringResource(R.string.start_radio),
                onClick = onStartRadio,
            ),
        )
        if (!fromQueue) {
            add(
                M3eActionItem(
                    icon = SfIcons.PlayNext,
                    label = stringResource(R.string.play_next),
                    onClick = onPlayNext,
                ),
            )
            add(
                M3eActionItem(
                    icon = SfIcons.PlayLast,
                    label = stringResource(R.string.add_to_queue),
                    onClick = onAddToQueue,
                ),
            )
        }
        downloadItem?.let(::add)
        webDavItem?.let(::add)
        onRemoveFromHistory?.let { remove ->
            add(
                M3eActionItem(
                    icon = SfIcons.History,
                    label = stringResource(R.string.remove_from_history),
                    onClick = remove,
                ),
            )
        }
    }

    val infoGroup = buildList<M3eActionItem> {
        when (val id = song.albumId) {
            null -> if (resolvingLinks) {
                add(M3eActionItem(icon = SfIcons.Album, label = stringResource(R.string.open_album), enabled = false, loading = true))
            }
            else -> add(
                M3eActionItem(
                    icon = SfIcons.Album,
                    label = stringResource(R.string.open_album),
                    description = song.albumName,
                    onClick = { onOpenAlbum(id) },
                ),
            )
        }
        when (val id = song.artistId) {
            null -> if (resolvingLinks) {
                add(M3eActionItem(icon = SfIcons.Artist, label = stringResource(R.string.open_artist), enabled = false, loading = true))
            }
            else -> add(
                M3eActionItem(
                    icon = SfIcons.Artist,
                    label = stringResource(R.string.open_artist),
                    description = song.artist.takeIf { it.isNotBlank() },
                    onClick = { onOpenArtist(id) },
                ),
            )
        }
        add(
            M3eActionItem(
                icon = SfIcons.Info,
                label = stringResource(R.string.song_info),
                onClick = { showingSongInfo = true },
            ),
        )
    }

    val timerStatus = if (showSleepTimer) sleepTimerStatus() else null
    val utilityGroup = buildList<M3eActionItem> {
        if (showSleepTimer) {
            add(
                M3eActionItem(
                    icon = SfIcons.SleepTimer,
                    label = stringResource(R.string.sleep_timer),
                    value = timerStatus,
                    onClick = { pickingSleepTimer = true },
                ),
            )
        }
    }

    val quickActions = if (!showQuickRow) {
        emptyList()
    } else buildList<M3eQuickAction> {
        if (showLike && canRate) {
            add(
                M3eQuickAction(
                    icon = if (liked) SfIcons.StarFill else SfIcons.Star,
                    label = stringResource(R.string.like),
                    active = liked,
                    onClick = onToggleLike,
                ),
            )
        }
        if (showDislike && signedIn && !isOffline) {
            add(
                M3eQuickAction(
                    icon = if (disliked) BrokenHeart.Fill else BrokenHeart.Outline,
                    label = stringResource(R.string.dislike),
                    active = disliked,
                    onClick = onToggleDislike,
                ),
            )
        }
        shareAction?.let { share ->
            add(
                M3eQuickAction(
                    icon = Icons.Rounded.Share,
                    label = stringResource(R.string.share),
                    active = false,
                    onClick = share,
                ),
            )
        }
    }

    CompositionLocalProvider(LocalActionRowStyle provides ActionRowStyle.Menu) {
        val scrollMod = if (insideDrawer) {
            Modifier
        } else {
            Modifier.verticalScroll(rememberScrollState())
        }
        Column(
            modifier = modifier
                .fillMaxWidth()
                .then(scrollMod),
        ) {
            // The player's menu has the sleep timer, and swaps its rows for
            // the picker in place.
            if (pickingSleepTimer) {
                SleepTimerPicker(palette = palette, onBack = { pickingSleepTimer = false })
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (insideDrawer) Modifier else Modifier.padding(horizontal = 10.dp, vertical = 4.dp)),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (song.artist.isNotBlank() && insideDrawer) {
                        Text(
                            text = song.artist,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(start = 4.dp, bottom = 2.dp),
                        )
                    }
                    if (quickActions.isNotEmpty()) M3eQuickActionsRow(quickActions, palette.accent)
                    if (versionGroup.isNotEmpty()) M3eMenuGroup(versionGroup, palette.accent)
                    if (saveGroup.isNotEmpty()) M3eMenuGroup(saveGroup, palette.accent)
                    if (playbackGroup.isNotEmpty()) M3eMenuGroup(playbackGroup, palette.accent)
                    if (infoGroup.isNotEmpty()) M3eMenuGroup(infoGroup, palette.accent)
                    if (utilityGroup.isNotEmpty()) M3eMenuGroup(utilityGroup, palette.accent)
                }
            }
        }
    }
}

/** True when rendered inside a [com.music.bitchord.ui.player.PlayerDrawer] that already scrolls. */
internal val LocalInsidePlayerDrawer = staticCompositionLocalOf { false }

internal data class M3eQuickAction(
    val icon: ImageVector,
    val label: String,
    val active: Boolean,
    val onClick: () -> Unit,
)

internal data class M3eActionItem(
    val icon: ImageVector? = null,
    val label: String,
    val description: String? = null,
    val value: String? = null,
    val active: Boolean = false,
    val isError: Boolean = false,
    val enabled: Boolean = true,
    val loading: Boolean = false,
    val trailing: (@Composable () -> Unit)? = null,
    val onClick: (() -> Unit)? = null,
)

@Composable
internal fun M3eQuickActionsRow(actions: List<M3eQuickAction>, accent: Color) {
    val haptics = rememberHaptics()
    val scheme = MaterialTheme.colorScheme
    val override = LocalGlassTintOverride.current
    val baseFg = override?.onTint ?: scheme.onSurface
    val baseContainer = override?.menuFill?.let { lerp(it, baseFg, 0.10f) }
        ?: scheme.surfaceContainerHighest
    val baseBorder = override?.edge ?: scheme.outlineVariant.copy(alpha = 0.24f)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(2.5.dp),
    ) {
        actions.forEachIndexed { index, action ->
            val shape = when {
                actions.size <= 1 -> RoundedCornerShape(18.dp)
                index == 0 -> RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp, topEnd = 4.dp, bottomEnd = 4.dp)
                index == actions.lastIndex -> RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp, topEnd = 18.dp, bottomEnd = 18.dp)
                else -> RoundedCornerShape(4.dp)
            }
            val interaction = remember { MutableInteractionSource() }
            val pressed by interaction.collectIsPressedAsState()
            val scale by animateFloatAsState(
                targetValue = if (pressed) 0.96f else 1f,
                animationSpec = ExpressiveMotion.fastSpatial(),
                label = "songQuickScale",
            )
            val activeBg = if (override != null) {
                accent.copy(alpha = 0.26f)
            } else {
                lerp(scheme.primaryContainer, accent, 0.22f).copy(alpha = 0.92f)
            }
            val bg by animateColorAsState(
                targetValue = if (action.active) activeBg else baseContainer.copy(alpha = 0.56f),
                animationSpec = ExpressiveMotion.fastEffects(),
                label = "songQuickBg",
            )
            val border by animateColorAsState(
                targetValue = if (action.active) accent.copy(alpha = 0.42f) else baseBorder,
                animationSpec = ExpressiveMotion.fastEffects(),
                label = "songQuickBorder",
            )
            val tint = if (action.active) {
                if (override != null) accent else scheme.onPrimaryContainer
            } else {
                baseFg
            }
            val itemShape = if (action.active) RoundedCornerShape(12.dp) else shape
            Column(
                modifier = Modifier
                    .weight(1f)
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                    }
                    .clip(itemShape)
                    .background(bg)
                    .border(if (action.active) 1.dp else 0.75.dp, border, itemShape)
                    .clickable(interactionSource = interaction, indication = null) {
                        haptics.play(Haptic.Select)
                        action.onClick()
                    }
                    .padding(vertical = 9.dp, horizontal = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Icon(
                    imageVector = action.icon,
                    contentDescription = action.label,
                    tint = tint,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = action.label,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontWeight = if (action.active) FontWeight.SemiBold else FontWeight.Medium,
                    ),
                    color = tint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun M3eMenuGroup(
    items: List<M3eActionItem>,
    accent: Color = LocalGlassTintOverride.current?.onTint ?: MaterialTheme.colorScheme.primary,
) {
    val haptics = rememberHaptics()
    val scheme = MaterialTheme.colorScheme
    val override = LocalGlassTintOverride.current
    val baseFg = override?.onTint ?: scheme.onSurface
    val baseSubFg = override?.onTint?.copy(alpha = 0.68f) ?: scheme.onSurfaceVariant
    val baseContainer = override?.menuFill?.let { lerp(it, baseFg, 0.10f) }
        ?: scheme.surfaceContainerHighest
    val baseBorder = override?.edge ?: scheme.outlineVariant.copy(alpha = 0.24f)
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(2.5.dp),
    ) {
        items.forEachIndexed { index, item ->
            val top = if (index == 0) 18.dp else 4.dp
            val bottom = if (index == items.lastIndex) 18.dp else 4.dp
            val baseShape = if (items.size <= 1) {
                RoundedCornerShape(18.dp)
            } else {
                RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
            }
            val rowShape = if (item.active) RoundedCornerShape(12.dp) else baseShape
            val interaction = remember { MutableInteractionSource() }
            val pressed by interaction.collectIsPressedAsState()
            val scale by animateFloatAsState(
                targetValue = if (pressed && item.enabled) 0.96f else 1f,
                animationSpec = ExpressiveMotion.fastSpatial(),
                label = "songMenuRowScale",
            )
            val activeBg = if (override != null) {
                accent.copy(alpha = 0.26f)
            } else {
                lerp(scheme.primaryContainer, accent, 0.22f).copy(alpha = 0.92f)
            }
            val bg by animateColorAsState(
                targetValue = if (item.active) activeBg else baseContainer.copy(alpha = 0.56f),
                animationSpec = ExpressiveMotion.fastEffects(),
                label = "songMenuRowBg",
            )
            val border by animateColorAsState(
                targetValue = if (item.active) accent.copy(alpha = 0.42f) else baseBorder,
                animationSpec = ExpressiveMotion.fastEffects(),
                label = "songMenuRowBorder",
            )
            val alpha = if (item.enabled) 1f else 0.45f
            val fg = when {
                item.isError -> scheme.error
                item.active && override != null -> accent
                item.active -> scheme.onPrimaryContainer
                else -> baseFg
            }.copy(alpha = alpha)
            val subFg = (if (item.active && override == null) {
                scheme.onPrimaryContainer.copy(alpha = 0.80f)
            } else {
                baseSubFg
            }).copy(alpha = alpha)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                    }
                    .clip(rowShape)
                    .background(bg)
                    .border(if (item.active) 1.dp else 0.75.dp, border, rowShape)
                    .clickable(
                        enabled = item.enabled && item.onClick != null,
                        interactionSource = interaction,
                        indication = null,
                    ) {
                        haptics.play(Haptic.Select)
                        item.onClick?.invoke()
                    }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (item.icon != null) {
                    Icon(
                        imageVector = item.icon,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        text = item.label,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = if (item.active) FontWeight.SemiBold else FontWeight.Medium,
                        ),
                        color = fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!item.description.isNullOrBlank()) {
                        Text(
                            text = item.description,
                            style = MaterialTheme.typography.bodySmall,
                            color = subFg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                when {
                    item.trailing != null -> item.trailing.invoke()
                    item.loading -> ExpressiveLoadingIndicator(
                        size = 16.dp,
                        color = subFg,
                    )
                    item.value != null -> Text(
                        text = item.value,
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = if (item.isError) scheme.error else accent,
                        maxLines = 1,
                    )
                    item.active -> Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = fg,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

/**
 * Row density and layout, set by whichever surface the rows are drawn on: the
 * playlist picker's sheet, or a menu panel.
 */
internal enum class ActionRowStyle { Sheet, Menu }

internal val LocalActionRowStyle = staticCompositionLocalOf { ActionRowStyle.Sheet }

/**
 * The popup's colours: the iOS menu panel's own, so the menu reads the same in
 * light and dark whatever the artwork is. Shaped as an [ArtworkPalette] so every
 * row below takes it exactly as it takes a sleeve's.
 */
@Composable
private fun neutralMenuPalette(accentOverride: Color? = null): ArtworkPalette {
    val plain by AppSettings.disableBlendEffects.collectAsStateWithLifecycle()
    val accent = if (!plain && accentOverride != null) {
        accentOverride
    } else {
        MaterialTheme.colorScheme.primary
    }
    val colors = iosMenuColors()
    return remember(accent, colors) {
        ArtworkPalette(
            background = colors.fill,
            wash = colors.fill,
            elevated = colors.fill,
            accent = accent,
            onBackground = colors.label,
            onBackgroundVariant = colors.secondaryLabel,
            divider = colors.separator,
        )
    }
}

/**
 * One row carrying the whole life of a download: start it, watch it, cancel it,
 * and delete what it produced.
 *
 * A row rather than a screen because that is the size of the decision. The
 * files land in the device's own Music folder, which already has a manager
 * — the Files app — and building a second one inside this app would be
 * duplicating it in a worse place. What this app uniquely knows is which *song*
 * a file belongs to, and that is exactly what this row says.
 *
 * The state comes straight from [Downloads] rather than through the caller: it
 * changes while the menu is open, and threading a flow through the menu's
 * signature would buy nothing over reading it where it's drawn — the same
 * arrangement the sleep timer row already uses.
 */
@Composable
private fun rememberDownloadActionItem(song: Song, isOffline: Boolean, onDownload: () -> Unit): M3eActionItem? {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val active by Downloads.active.collectAsStateWithLifecycle()
    val saved by Downloads.saved.collectAsStateWithLifecycle()

    val recorded = saved[song.videoId]
    val file by produceState(recorded?.let(Uri::parse), song.videoId, recorded) {
        value = Downloads.savedUri(context, song.videoId)
    }

    DisposableEffect(song.videoId) {
        onDispose { Downloads.dismissFailure(song.videoId) }
    }

    return when (val state = active[song.videoId]) {
        is DownloadState.Queued -> M3eActionItem(
            icon = SfIcons.Download,
            label = stringResource(R.string.queued),
            value = stringResource(R.string.cancel),
            onClick = { Downloads.cancel(song.videoId) },
        )

        is DownloadState.Running -> M3eActionItem(
            icon = SfIcons.Download,
            label = stringResource(R.string.download_notification_title),
            value = if (state.fraction > 0f) "${(state.fraction * 100).toInt()}%" else null,
            onClick = { Downloads.cancel(song.videoId) },
        )

        is DownloadState.Failed -> M3eActionItem(
            icon = SfIcons.ErrorOutline,
            label = state.reason,
            value = stringResource(R.string.retry),
            isError = true,
            onClick = onDownload,
        )

        null -> if (file != null) {
            M3eActionItem(
                icon = SfIcons.Downloaded,
                label = stringResource(R.string.saved_to_downloads),
                value = stringResource(R.string.delete),
                active = true,
                onClick = { scope.launch { Downloads.delete(context, song.videoId) } },
            )
        } else if (!isOffline) {
            M3eActionItem(
                icon = SfIcons.Download,
                label = stringResource(R.string.download),
                onClick = onDownload,
            )
        } else {
            null
        }
    }
}

/**
 * Sends a device file to the WebDAV server. Sits beside the download row
 * because it is the same idea in the other direction — and like that row it
 * reads its state where it is drawn rather than threading it through the
 * menu's signature.
 *
 * Shown only for readable local files. A track already on the server, or a
 * stream with no bytes on this device, has nothing to send up.
 */
@Composable
private fun rememberWebDavUploadActionItem(
    song: Song,
    isOffline: Boolean,
    onUpload: (() -> Unit)?,
): M3eActionItem? {
    onUpload ?: return null
    if (!isOffline || !WebDavUploads.isUploadable(song)) return null
    val active by WebDavUploads.active.collectAsStateWithLifecycle()
    return when (val state = active[song.videoId]) {
        is WebDavUploads.TrackState.Running -> M3eActionItem(
            icon = SfIcons.Upload,
            label = stringResource(R.string.upload_to_webdav),
            value = "${(state.fraction * 100).toInt()}%",
            onClick = {},
        )
        is WebDavUploads.TrackState.Failed -> M3eActionItem(
            icon = SfIcons.Upload,
            label = state.reason,
            value = stringResource(R.string.try_again),
            isError = true,
            onClick = onUpload,
        )
        else -> M3eActionItem(
            icon = SfIcons.Upload,
            label = stringResource(R.string.upload_to_webdav),
            onClick = onUpload,
        )
    }
}

/** End of track or a duration, plus a way out once one is running. */
@Composable
private fun SleepTimerPicker(palette: ArtworkPalette, onBack: () -> Unit) {
    val chosen by SleepTimer.minutes.collectAsStateWithLifecycle()
    val afterTrack by SleepTimer.afterTrack.collectAsStateWithLifecycle()
    val countdown = sleepTimerCountdown()
    // A running timer no preset matches is a custom one: the row ticks and names it.
    val custom = chosen?.takeIf { it !in SleepTimer.PRESETS }
    var pickingCustom by remember { mutableStateOf(false) }

    if (pickingCustom) {
        CustomSleepTimerPage(
            palette = palette,
            initialMinutes = custom ?: 90,
            onBack = { pickingCustom = false },
            onStart = { minutes ->
                SleepTimer.start(minutes)
                onBack()
            },
        )
        return
    }

    Column(Modifier.fillMaxWidth()) {
        SleepTimerHeader(
            title = stringResource(R.string.sleep_timer),
            subtitle = when {
                countdown != null -> stringResource(R.string.pause_countdown, countdown)
                afterTrack -> stringResource(R.string.pause_after_song)
                else -> stringResource(R.string.pause_after_a_while)
            },
            onBack = onBack,
        )
        HorizontalDivider(thickness = 0.5.dp, color = palette.divider)

        // Finishing the song is the one people reach for at the end of a
        // listen, so it leads rather than sitting under the durations.
        SleepOption(
            label = stringResource(R.string.after_this_song),
            selected = afterTrack,
            accent = palette.accent,
        ) {
            SleepTimer.startAfterTrack()
            onBack()
        }
        SleepTimer.PRESETS.forEach { minutes ->
            SleepOption(
                label = if (minutes == 60) {
                    stringResource(R.string.one_hour)
                } else {
                    pluralStringResource(R.plurals.minute_count, minutes, minutes)
                },
                selected = minutes == chosen,
                accent = palette.accent,
            ) {
                SleepTimer.start(minutes)
                onBack()
            }
        }
        SleepOption(
            label = custom?.let {
                stringResource(R.string.sleep_timer_custom) + " · " + sleepDuration(it)
            } ?: stringResource(R.string.sleep_timer_custom),
            selected = custom != null,
            accent = palette.accent,
        ) { pickingCustom = true }

        HorizontalDivider(thickness = 0.5.dp, color = palette.divider)
        val fadeOut by AppSettings.sleepTimerFadeOut.collectAsStateWithLifecycle()
        IosMenuRow(
            label = stringResource(R.string.sleep_timer_fade_out),
            icon = if (fadeOut) SfIcons.Check else null,
            onClick = { AppSettings.setSleepTimerFadeOut(!fadeOut) },
            iconTint = palette.accent,
        )

        if (chosen != null || afterTrack) {
            ActionRow(SfIcons.Close, stringResource(R.string.turn_off_timer), accent = palette.accent) {
                SleepTimer.cancel()
                onBack()
            }
        }
    }
}

/**
 * Back arrow, title and a line under it — the top of both sleep timer pages.
 * The title at the size of a menu row's label, as the heading of a menu's own
 * sub-page, not a page's.
 */
@Composable
private fun SleepTimerHeader(title: String, subtitle: String, onBack: () -> Unit) {
    val colors = iosMenuColors()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 8.dp, end = 22.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBack) {
            Icon(
                SfIcons.ArrowBack,
                contentDescription = stringResource(R.string.back),
                tint = colors.label,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontSize = 17.sp,
                    lineHeight = 21.sp,
                    letterSpacing = (-0.3).sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = colors.label,
            )
            Text(
                text = subtitle,
                fontSize = 14.sp,
                lineHeight = 17.sp,
                color = colors.secondaryLabel,
            )
        }
    }
}

/**
 * Any length up to twelve hours, set the way the player's lyrics offset is:
 * a large readout over the player's own thin slider, with − and + for a
 * single step either way. A page of this menu rather than an alert on top
 * of it, so it stays on the panel like the presets it sits with.
 */
@Composable
private fun CustomSleepTimerPage(
    palette: ArtworkPalette,
    initialMinutes: Int,
    onBack: () -> Unit,
    onStart: (Int) -> Unit,
) {
    var minutes by remember { mutableIntStateOf(initialMinutes) }
    val foreground = MaterialTheme.colorScheme.onBackground
    val readout = iosMenuColors().label

    Column(Modifier.fillMaxWidth()) {
        SleepTimerHeader(
            title = stringResource(R.string.sleep_timer_custom),
            subtitle = stringResource(R.string.pause_after_a_while),
            onBack = onBack,
        )
        HorizontalDivider(thickness = 0.5.dp, color = palette.divider)

        Text(
            text = sleepDuration(minutes),
            style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.SemiBold),
            color = readout,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 24.dp, bottom = 8.dp),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StepButton(
                label = "−",
                contentDescription = stringResource(R.string.less),
                enabled = minutes > SleepTimer.STEP_MINUTES,
            ) { minutes -= SleepTimer.STEP_MINUTES }
            ExpressivePlayerSlider(
                value = SleepTimer.fractionOf(minutes),
                onValueChange = { minutes = SleepTimer.minutesAt(it) },
                activeColor = foreground.copy(alpha = 0.92f),
                inactiveColor = foreground.copy(alpha = 0.26f),
                modifier = Modifier.weight(1f),
            )
            StepButton(
                label = "+",
                contentDescription = stringResource(R.string.more),
                enabled = minutes < SleepTimer.MAX_MINUTES,
            ) { minutes += SleepTimer.STEP_MINUTES }
        }
        Spacer(Modifier.height(16.dp))
        HorizontalDivider(thickness = 0.5.dp, color = palette.divider)
        ActionRow(SfIcons.SleepTimer, stringResource(R.string.start_sleep_timer), accent = palette.accent) {
            onStart(minutes)
        }
    }
}

@Composable
private fun StepButton(
    label: String,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.semantics { this.contentDescription = contentDescription },
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.titleLarge,
            color = if (enabled) iosMenuColors().label else MaterialTheme.colorScheme.onBackground.copy(alpha = 0.25f),
        )
    }
}

/** "45 min", or "1h 25m" from an hour up. */
@Composable
private fun sleepDuration(minutes: Int): String = if (minutes >= 60) {
    stringResource(R.string.hours_minutes_short, minutes / 60, minutes % 60)
} else {
    stringResource(R.string.minutes_short, minutes)
}

@Composable
private fun SleepOption(
    label: String,
    selected: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    // The tick leads, in the glyph column, as a menu's picker marks its choice.
    IosMenuRow(
        label = label,
        icon = if (selected) SfIcons.Check else null,
        onClick = onClick,
        iconTint = accent,
    )
}

/** What the sleep timer row shows on the right, or null when none is armed. */
@Composable
private fun sleepTimerStatus(): String? {
    val afterTrack by SleepTimer.afterTrack.collectAsStateWithLifecycle()
    return sleepTimerCountdown() ?: stringResource(R.string.after_this_song).takeIf { afterTrack }
}

/** Live "m:ss" until the sleep timer fires, or null when none is running. */
@Composable
private fun sleepTimerCountdown(): String? {
    val deadline by SleepTimer.deadline.collectAsStateWithLifecycle()
    val remaining by produceState<Long?>(initialValue = SleepTimer.remainingMs(), deadline) {
        while (deadline != null) {
            value = SleepTimer.remainingMs()
            delay(1_000)
        }
        value = null
    }
    return remaining?.let {
        val seconds = it / 1000
        "%d:%02d".format(Locale.ROOT, seconds / 60, seconds % 60)
    }
}

/**
 * One line of an actions list: an iOS menu row on a menu panel, a full-width
 * row on the playlist picker's sheet — so the two read as the same control
 * rather than as two lists that happen to look alike.
 *
 * [tint] is for rows whose icon carries state — a filled heart on a liked
 * track — and is otherwise the ordinary foreground. [accent] colours the
 * trailing [value], and defaults to the app's own red; a surface with an
 * accent of its own passes that instead, so the row belongs to what it is
 * drawn on.
 */
@Composable
internal fun ActionRow(
    icon: ImageVector,
    label: String,
    value: String? = null,
    tint: Color? = null,
    accent: Color = MaterialTheme.colorScheme.primary,
    enabled: Boolean = true,
    /** A dimmer second line — only the popup draws it, as iOS menus do. */
    description: String? = null,
    onClick: () -> Unit,
) {
    if (LocalActionRowStyle.current == ActionRowStyle.Menu) {
        IosMenuRow(
            label = label,
            icon = icon,
            onClick = onClick,
            description = description,
            value = value,
            iconTint = tint,
            valueColor = accent,
            enabled = enabled,
        )
        return
    }
    val foreground = MaterialTheme.colorScheme.onBackground
    val alpha = if (enabled) 1f else 0.4f
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = (tint ?: foreground).copy(alpha = alpha),
            modifier = Modifier.size(22.dp),
        )
        Spacer(Modifier.width(18.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = foreground.copy(alpha = alpha),
            modifier = Modifier.weight(1f),
        )
        if (value != null) {
            Spacer(Modifier.width(12.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.bodyLarge,
                color = accent.copy(alpha = alpha),
                maxLines = 1,
            )
        }
    }
}

/**
 * The track the playlist picker is adding, drawn at its head — the same track
 * the menu it was opened from was about.
 *
 * [title] is set when that track's artwork and artist preview an album instead.
 *
 * [subtitleColor] is for ground other than the flat theme background, where
 * the usual dim grey may not hold.
 */
@Composable
internal fun SheetTrackHeader(
    song: Song,
    modifier: Modifier = Modifier,
    subtitleColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    title: String? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AsyncImage(
            model = song.artworkAt(ROW_ART_PX),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .trackArtSize(52.dp, song.isVideo)
                .clip(RoundedCornerShape(8.dp))
                .thumbnailBorder(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            if (title == null) {
                ExplicitSongTitle(
                    song = song,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                )
            } else {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = song.artist,
                style = MaterialTheme.typography.bodyMedium,
                color = subtitleColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The heading over a sheet's second half — "Add to playlist". */
@Composable
internal fun SheetHeading(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 22.dp, end = 22.dp, top = 16.dp, bottom = 4.dp),
    )
}
