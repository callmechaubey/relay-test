// Adapted from scrcpy (https://github.com/Genymobile/scrcpy) and modified by The Teleset authors.
// SPDX-FileCopyrightText: 2018 Genymobile
// SPDX-FileCopyrightText: 2018-2026 Romain Vimont
// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

// Adapted from scrcpy (https://github.com/Genymobile/scrcpy), server/.../FakeContext.java
// Copyright (C) 2018 Genymobile, (C) 2018-2026 Romain Vimont. Apache License 2.0.

package org.teleset.helper.system

import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.annotation.TargetApi

/**
 * A context that presents itself as the shell package, which is the identity the
 * helper really runs under. System services check the calling package against the
 * caller's UID, so it must be "com.android.shell".
 */
class FakeContext private constructor() : ContextWrapper(Workarounds.systemContext) {
    override fun getPackageName(): String = PACKAGE_NAME
    override fun getOpPackageName(): String = PACKAGE_NAME

    @TargetApi(Build.VERSION_CODES.S)
    override fun getAttributionSource(): AttributionSource =
        AttributionSource.Builder(SHELL_UID).setPackageName(PACKAGE_NAME).build()

    override fun getApplicationContext(): Context = this
    override fun createPackageContext(packageName: String, flags: Int): Context = this

    companion object {
        const val PACKAGE_NAME = "com.android.shell"
        const val SHELL_UID = 2000

        private val instance by lazy { FakeContext() }
        fun get(): FakeContext = instance
    }
}
