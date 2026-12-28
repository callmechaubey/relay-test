// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import org.teleset.app.ui.theme.LocalTelegraph

private const val LEVER_ANGLE = 38f

/**
 * A brass knife-switch lever that throws left or right. Tap it or drag it
 * sideways; it lands with a spring and a haptic click.
 */
@Composable
fun BrassLever(
    rightSelected: Boolean,
    leftLabel: String,
    rightLabel: String,
    onChange: (rightSelected: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val t = LocalTelegraph.current
    val haptics = LocalHapticFeedback.current
    val angle = remember { Animatable(if (rightSelected) LEVER_ANGLE else -LEVER_ANGLE) }
    val currentOnChange = rememberUpdatedState(onChange)
    val currentSelection = rememberUpdatedState(rightSelected)

    LaunchedEffect(rightSelected) {
        angle.animateTo(
            if (rightSelected) LEVER_ANGLE else -LEVER_ANGLE,
            spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow),
        )
    }

    fun throwTo(right: Boolean) {
        if (right == currentSelection.value) return
        haptics.performHapticFeedback(if (right) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
        currentOnChange.value(right)
    }

    Column(
        modifier = modifier.semantics {
            role = Role.Switch
            stateDescription = if (rightSelected) rightLabel else leftLabel
        },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Canvas(
            Modifier
                .width(220.dp)
                .height(130.dp)
                .pointerInput(Unit) {
                    detectTapGestures { throwTo(!currentSelection.value) }
                }
                .pointerInput(Unit) {
                    var total = 0f
                    detectHorizontalDragGestures(
                        onDragStart = { total = 0f },
                        onHorizontalDrag = { _, dx ->
                            total += dx
                            if (total > 24f) throwTo(true) else if (total < -24f) throwTo(false)
                        },
                    )
                },
        ) {
            val pivot = Offset(size.width / 2f, size.height * 0.86f)

            // Slate base plate with a slot for the lever.
            val plate = Size(size.width * 0.86f, size.height * 0.2f)
            drawRoundRect(
                color = t.bakelite,
                topLeft = Offset((size.width - plate.width) / 2f, pivot.y - plate.height / 2f),
                size = plate,
                cornerRadius = CornerRadius(10f),
            )
            // Contact studs on either side.
            listOf(0.2f, 0.8f).forEach { fx ->
                drawCircle(t.brassShadow, radius = 11f, center = Offset(size.width * fx, pivot.y))
                drawCircle(t.brass, radius = 7f, center = Offset(size.width * fx, pivot.y))
            }

            rotate(angle.value, pivot) {
                val armLength = size.height * 0.72f
                val armWidth = 16f
                drawRoundRect(
                    brush = Brush.horizontalGradient(
                        listOf(t.brassShadow, t.brassHighlight, t.brass, t.brassShadow),
                        startX = pivot.x - armWidth / 2f,
                        endX = pivot.x + armWidth / 2f,
                    ),
                    topLeft = Offset(pivot.x - armWidth / 2f, pivot.y - armLength),
                    size = Size(armWidth, armLength),
                    cornerRadius = CornerRadius(4f),
                )
                // Bakelite handle.
                drawRoundRect(
                    color = t.bakelite,
                    topLeft = Offset(pivot.x - 17f, pivot.y - armLength - 30f),
                    size = Size(34f, 44f),
                    cornerRadius = CornerRadius(14f),
                )
                drawRoundRect(
                    color = t.ink.copy(alpha = 0.25f),
                    topLeft = Offset(pivot.x - 9f, pivot.y - armLength - 24f),
                    size = Size(6f, 28f),
                    cornerRadius = CornerRadius(3f),
                )
            }

            // Pivot hub on top of the arm.
            drawCircle(t.brassShadow, radius = 15f, center = pivot)
            drawCircle(t.brass, radius = 10f, center = pivot)
            drawCircle(t.brassHighlight, radius = 3.5f, center = pivot - Offset(3f, 3f))
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            val style = MaterialTheme.typography.labelLarge
            Text(leftLabel, style = style, color = if (!rightSelected) t.oxblood else t.inkFaded)
            Text(rightLabel, style = style, color = if (rightSelected) t.oxblood else t.inkFaded)
        }
    }
}
