package uk.usyless.usysnap.ui.components

import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException

/**
 * Wraps an in-app full-page overlay (e.g. Mind Space Chat or Saved Chats) with Android 17 /
 * Material 3 Expressive predictive back gesture support.
 *
 * As the user drags from either screen edge, the overlay smoothly scales down, rounds its
 * corners, and shifts away from the swipe edge to reveal the live screen underneath.
 * Releasing without completing springs back cleanly; completing invokes [onBack].
 */
@Composable
fun PredictiveBackOverlay(
    enabled: Boolean = true,
    onBack: () -> Unit,
    content: @Composable () -> Unit,
) {
    val backProgress = remember { Animatable(0f) }
    var swipeEdge by remember { mutableIntStateOf(BackEventCompat.EDGE_LEFT) }
    val density = LocalDensity.current

    PredictiveBackHandler(enabled = enabled) { progressFlow ->
        try {
            progressFlow.collect { event ->
                swipeEdge = event.swipeEdge
                backProgress.snapTo(event.progress.coerceIn(0f, 1f))
            }
            onBack()
        } catch (_: CancellationException) {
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
    val maxShiftPx = with(density) { 28.dp.toPx() }
    val direction = if (swipeEdge == BackEventCompat.EDGE_RIGHT) -1f else 1f
    val cornerDp = (progress * 28f).dp
    val scale = 1f - (progress * 0.10f)

    Box(modifier = Modifier.fillMaxSize()) {
        if (progress > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = (1f - progress) * 0.28f)),
            )
        }

        Surface(
            color = MaterialTheme.colorScheme.background,
            contentColor = MaterialTheme.colorScheme.onBackground,
            shape = RoundedCornerShape(cornerDp),
            shadowElevation = if (progress > 0f) (progress * 10f).dp else 0.dp,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = direction * maxShiftPx * progress
                },
        ) {
            content()
        }
    }
}
