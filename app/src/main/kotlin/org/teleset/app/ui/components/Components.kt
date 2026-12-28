// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.teleset.app.ui.theme.LocalTelegraph
import org.teleset.app.ui.theme.SpecialElite

/** An inked, typewritten button that sinks slightly when pressed. */
@Composable
fun TelegraphButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    enabled: Boolean = true,
) {
    val t = LocalTelegraph.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val ink = if (!enabled) t.inkFaded else if (primary) t.paper else t.ink
    Box(
        modifier
            .graphicsLayer { translationY = if (pressed) 2f else 0f }
            .background(if (primary && enabled) t.oxblood else Color.Transparent)
            .border(BorderStroke(1.5.dp, if (enabled) (if (primary) t.oxblood else t.ink) else t.inkFaded))
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text.uppercase(), style = MaterialTheme.typography.labelLarge, color = ink, textAlign = TextAlign.Center)
    }
}

/** A rubber stamp that lands with a thump: slightly rotated, double-ruled, inked. */
@Composable
fun RubberStamp(text: String, color: Color, modifier: Modifier = Modifier, angle: Float = -8f) {
    val landing = remember(text) { Animatable(1.8f) }
    LaunchedEffect(text) {
        landing.animateTo(1f, spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium))
    }
    Box(
        modifier
            .scale(landing.value)
            .graphicsLayer { alpha = (2f - landing.value).coerceIn(0f, 1f) }
            .rotate(angle)
            .border(3.dp, color)
            .padding(3.dp)
            .border(1.dp, color)
            .padding(horizontal = 18.dp, vertical = 8.dp),
    ) {
        Text(text.uppercase(), style = TextStyle(fontFamily = SpecialElite, fontSize = 22.sp, letterSpacing = 3.sp), color = color)
    }
}

/**
 * The pairing code printed like telegraph ticker tape, with an ink rule underneath
 * that drains as the code's 30 seconds run out.
 */
@Composable
fun TickerCode(code: String, remainingFraction: Float?, modifier: Modifier = Modifier) {
    val t = LocalTelegraph.current
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            Modifier
                .background(t.paper)
                .border(1.dp, t.ink.copy(alpha = 0.5f))
                .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            code.forEachIndexed { i, c ->
                if (i == 3) Spacer(Modifier.width(10.dp))
                Text(
                    c.toString(),
                    style = TextStyle(fontFamily = SpecialElite, fontSize = 44.sp, fontWeight = FontWeight.Normal),
                    color = t.ink,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        if (remainingFraction != null) {
            Box(
                Modifier
                    .fillMaxWidth(0.8f)
                    .height(4.dp)
                    .drawBehind {
                        drawLine(t.inkFaded.copy(alpha = 0.3f), Offset(0f, size.height / 2), Offset(size.width, size.height / 2), size.height)
                        drawLine(
                            t.oxblood,
                            Offset(0f, size.height / 2),
                            Offset(size.width * remainingFraction.coerceIn(0f, 1f), size.height / 2),
                            size.height,
                        )
                    },
            )
        }
    }
}

/** Six typewriter boxes for entering the pairing code, with the number keypad. */
@Composable
fun CodeEntry(value: String, onValueChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val t = LocalTelegraph.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    BasicTextField(
        value = value,
        onValueChange = { new -> onValueChange(new.filter(Char::isDigit).take(6)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        modifier = modifier.focusRequester(focus),
        decorationBox = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                for (i in 0 until 6) {
                    if (i == 3) Spacer(Modifier.width(6.dp))
                    val filled = i < value.length
                    Box(
                        Modifier
                            .size(width = 40.dp, height = 54.dp)
                            .background(t.paperShade)
                            .drawBehind {
                                val y = size.height - 3f
                                drawLine(if (i == value.length) t.oxblood else t.ink, Offset(4f, y), Offset(size.width - 4f, y), 3f)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            if (filled) value[i].toString() else "",
                            style = TextStyle(fontFamily = SpecialElite, fontSize = 32.sp),
                            color = t.ink,
                        )
                    }
                }
            }
        },
    )
}

/** A paired phone, as a line in the station register. */
@Composable
fun StationRow(
    name: String,
    detail: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    trailing: @Composable (() -> Unit)? = null,
) {
    val t = LocalTelegraph.current
    Row(
        modifier
            .fillMaxWidth()
            .let { if (onClick != null) it.clickable(role = Role.Button, onClick = onClick) else it }
            .drawBehind {
                drawLine(t.ink.copy(alpha = 0.35f), Offset(0f, size.height), Offset(size.width, size.height), 1f)
            }
            .padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("•", style = MaterialTheme.typography.titleMedium, color = t.oxblood)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(name.uppercase(), style = MaterialTheme.typography.titleMedium, color = t.ink)
            Text(detail, style = MaterialTheme.typography.labelSmall, color = t.inkFaded)
        }
        if (trailing != null) {
            trailing()
        } else if (onClick != null) {
            Text("›", style = MaterialTheme.typography.headlineSmall, color = t.oxblood)
        }
    }
}
