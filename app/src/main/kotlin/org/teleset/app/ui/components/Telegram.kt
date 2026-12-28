// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import org.teleset.app.ui.theme.LocalTelegraph

/** A telegram form: shaded paper, a double rule, and a stamped header line. */
@Composable
fun Telegram(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val t = LocalTelegraph.current
    Box(
        modifier
            .fillMaxWidth()
            .background(t.paperShade)
            .border(1.dp, t.ink.copy(alpha = 0.6f))
            .padding(4.dp)
            .border(0.5.dp, t.ink.copy(alpha = 0.35f))
            .padding(horizontal = 18.dp, vertical = 16.dp),
    ) {
        Column {
            Text(title.uppercase(), style = MaterialTheme.typography.titleMedium, color = t.oxblood)
            Spacer(Modifier.height(6.dp))
            DoubleRule()
            Spacer(Modifier.height(12.dp))
            content()
        }
    }
}

/** Two thin ink lines, as printed on telegraph forms. */
@Composable
fun DoubleRule(modifier: Modifier = Modifier) {
    val t = LocalTelegraph.current
    Spacer(
        modifier
            .fillMaxWidth()
            .height(5.dp)
            .drawBehind {
                drawLine(t.ink, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 2f)
                drawLine(t.ink, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 1f)
            },
    )
}
