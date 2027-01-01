package com.music.bitchord.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.ui.player.playerBarSurface
import dev.chrisbanes.haze.HazeState

/** A unique queue result, so repeating the same action restarts its lifetime. */
data class QueueActionNotice(
    val id: Int,
    val message: String,
)

/** Brief queue confirmation shown immediately above the mini player. */
@Composable
fun QueueActionNoticeHost(
    notice: QueueActionNotice?,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    hazeState: HazeState? = null,
    useChromeSurface: Boolean = false,
) {
    val reduceAnimation by AppSettings.reduceAnimation.collectAsStateWithLifecycle()

    AnimatedContent(
        targetState = notice,
        transitionSpec = {
            if (reduceAnimation) {
                EnterTransition.None togetherWith ExitTransition.None
            } else {
                (fadeIn(ExpressiveMotion.fastEffects()) +
                    slideInVertically(ExpressiveMotion.fastSpatial()) { height -> height / 2 }) togetherWith
                    (fadeOut(ExpressiveMotion.fastEffects()) +
                        slideOutVertically(ExpressiveMotion.fastSpatial()) { height -> height / 2 })
            }
        },
        contentKey = { it?.id },
        label = "queueActionNotice",
        modifier = modifier.fillMaxWidth(),
    ) { current ->
        if (current != null) {
            val shape = RoundedCornerShape(24.dp)
            val glassTint = LocalGlassTintOverride.current
            val usesHaze = hazeState != null
            val surfaceColor = when {
                usesHaze -> Color.Transparent
                glassTint != null -> glassTint.tint
                else -> MaterialTheme.colorScheme.inverseSurface
            }
            val contentColor = when {
                useChromeSurface -> glassTint?.onTint ?: glassContentColor()
                usesHaze -> Color.White
                glassTint != null -> glassTint.onTint ?: glassContentColor()
                else -> MaterialTheme.colorScheme.inverseOnSurface
            }
            Surface(
                color = surfaceColor,
                contentColor = contentColor,
                shape = shape,
                shadowElevation = if (usesHaze) 0.dp else 4.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 8.dp)
                    .then(
                        when {
                            hazeState != null && useChromeSurface -> Modifier.frostedBarSurface(shape, hazeState)
                            hazeState != null -> Modifier.playerBarSurface(shape, hazeState)
                            else -> Modifier
                        },
                    )
                    .semantics { liveRegion = LiveRegionMode.Polite },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = current.message,
                        style = MaterialTheme.typography.bodyLarge,
                        color = contentColor.copy(alpha = if (usesHaze && !useChromeSurface) 0.75f else 1f),
                        modifier = Modifier.weight(1f).padding(vertical = 16.dp),
                    )
                    if (actionLabel != null && onAction != null) {
                        val actionInteraction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                        TextButton(
                            onClick = onAction,
                            interactionSource = actionInteraction,
                            modifier = Modifier.expressivePressScale(actionInteraction, targetScale = 0.93f),
                        ) {
                            Text(actionLabel, color = contentColor)
                        }
                    }
                }
            }
        }
    }
}
