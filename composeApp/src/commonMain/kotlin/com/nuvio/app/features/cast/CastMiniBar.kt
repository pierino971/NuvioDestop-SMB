package com.nuvio.app.features.cast

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CastConnected
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.NuvioAsyncImage
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.nuvioFocusBorder
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.cast_casting_to
import org.jetbrains.compose.resources.stringResource

/**
 * Persistent app-wide compact remote bar displayed when casting outside [PlayerRoute].
 */
@Composable
internal fun CastMiniBar(
    onOpenRemote: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!isCastingUiAvailable()) return
    val state by CastSessionManager.state.collectAsStateWithLifecycle()
    val device = state.connectedDevice ?: return
    val media = state.activeMedia ?: return
    val tokens = MaterialTheme.nuvio
    val isPlaying = state.playback.status == CastPlaybackStatus.Playing ||
        state.playback.status == CastPlaybackStatus.Buffering
    val shape = RoundedCornerShape(16.dp)

    Surface(
        shape = shape,
        color = tokens.colors.surfaceSheet,
        tonalElevation = 6.dp,
        shadowElevation = 8.dp,
        modifier = modifier
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .widthIn(max = 540.dp)
            .fillMaxWidth()
            .clip(shape)
            .nuvioFocusBorder(shape, borderWidth = 2.dp)
            .clickable(onClick = onOpenRemote),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (!media.posterUrl.isNullOrBlank()) {
                NuvioAsyncImage(
                    model = media.posterUrl,
                    contentDescription = media.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(width = 36.dp, height = 48.dp)
                        .clip(RoundedCornerShape(8.dp)),
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.CastConnected,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp),
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = media.title,
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.colors.textPrimary,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = stringResource(Res.string.cast_casting_to, device.name),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            IconButton(
                onClick = { CastSessionManager.togglePlayPause() },
                modifier = Modifier.nuvioFocusBorder(CircleShape, borderWidth = 2.dp),
            ) {
                Icon(
                    imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = null,
                    tint = tokens.colors.textPrimary,
                )
            }

            IconButton(
                onClick = { CastSessionManager.stopCasting() },
                modifier = Modifier.nuvioFocusBorder(CircleShape, borderWidth = 2.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = null,
                    tint = tokens.colors.textMuted,
                )
            }
        }
    }
}
