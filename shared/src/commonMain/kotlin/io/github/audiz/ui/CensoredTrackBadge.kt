package io.github.audiz.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Маленькая звёздочка рядом с названием трека — как в F_ckCensor.
 * Трек играет или показывает метаданные из базы замен.
 */
@Composable
internal fun CensoredTrackBadge(
    modifier: Modifier = Modifier,
    badgeSize: Dp = 12.dp,
) {
    val color = MaterialTheme.colorScheme.primary.copy(alpha = 0.8f)
    val description = "Трек подменён F_ckCensor"
    Canvas(
        modifier
            .size(badgeSize)
            .semantics { contentDescription = description }
    ) {
        val side = size.minDimension
        val stroke = (side * 0.11f).coerceAtLeast(1f)
        fun point(x: Float, y: Float) = Offset(side * x, side * y)
        // Та же «звёздочка» из трёх штрихов, что у F_ckCensor.
        drawLine(color, point(0.5f, 0.16f), point(0.5f, 0.84f), stroke, StrokeCap.Round)
        drawLine(color, point(0.2f, 0.33f), point(0.8f, 0.67f), stroke, StrokeCap.Round)
        drawLine(color, point(0.2f, 0.67f), point(0.8f, 0.33f), stroke, StrokeCap.Round)
    }
}
