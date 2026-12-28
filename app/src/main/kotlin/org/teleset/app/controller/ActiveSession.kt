// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package org.teleset.app.controller

/** The session currently on screen, so the activity can route hardware keys to it. */
object ActiveSession {
    @Volatile var current: ControllerSession? = null
}
