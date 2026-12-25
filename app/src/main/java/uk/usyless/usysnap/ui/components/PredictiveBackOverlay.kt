package uk.usyless.usysnap.ui.components

import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlin.math.abs

/**
 * Wraps an in-app full-page overlay (e.g. Mind Space Chat or Saved Chats) with Android 17 /
 * Material 3 Expressive predictive back gesture support.
 *
 * As the user drags from either screen edge, the overlay scales down, rounds its corners with
 * a crisp tonal border (so it remains distinct even in dark mode), shifts away from the swipe
 * edge, and reveals the live screen underneath. Releasing without completing springs back cleanly;
 * completing invokes [onBack].
 */
@Composable
fun PredictiveBackOverlay(
    enabled: Boolean = true,
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    val backProgress = remember { Animatable(0f) }
    var swipeEdge by remember { mutableIntStateOf(BackEventCompat.EDGE_LEFT) }
    var verticalOffsetFraction by remember { mutableFloatStateOf(0f) }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val widthPx = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val heightPx = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)

        PredictiveBackHandler(enabled = enabled) { progressFlow ->
            var startX = Float.NaN
            var startY = Float.NaN
            try {
                progressFlow.collect { event ->
                    if (startX.isNaN()) {
                        startX = event.touchX
                        startY = event.touchY
                    }
                    swipeEdge = event.swipeEdge
                    val rawProgress = event.progress.coerceIn(0f, 1f)
                    val touchFallback = (abs(event.touchX - startX) / (widthPx * 0.45f)).coerceIn(0f, 1f)
                    val resolved = if (rawProgress > 0.001f) rawProgress else touchFallback
                    val dyFrac = ((event.touchY - startY) / heightPx).coerceIn(-0.15f, 0.15f)
                    verticalOffsetFraction = dyFrac
                    backProgress.snapTo(resolved)
                }
                onBack()
            } catch (_: CancellationException) {
                verticalOffsetFraction = 0f
                backProgress.animateTo(
                    targetValue = 0f,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioNoBouncy,
                        stiffness = Spring.StiffnessMediumLow,
                    ),
                )
            }
        }

        val progress = backProgress.value
        val direction = if (swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
        val cornerDp = (progress * 32f).dp
        val scale = 1f - (progress * 0.14f)
        val shiftX = direction * (widthPx * 0.14f) * progress
        val shiftY = verticalOffsetFraction * heightPx * 0.18f * progress

        if (progress > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = (1f - progress) * 0.35f)),
            )
        }

        Surface(
            color = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground,
            shape = RoundedCornerShape(cornerDp),
            border = if (progress > 0.01f) {
                BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = (progress * 1.4f).coerceAtMost(0.85f)))
            } else {
                null
            },
            shadowElevation = if (progress > 0f) (progress * 14f).dp else 0.dp,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = shiftX
                    translationY = shiftY
                },
        ) {
            content()
        }
    }
}
