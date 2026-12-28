// Adapted from scrcpy (https://github.com/Genymobile/scrcpy) and modified by The Teleset authors.
// SPDX-FileCopyrightText: 2018 Genymobile
// SPDX-FileCopyrightText: 2018-2026 Romain Vimont
// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

// Adapted from scrcpy (https://github.com/Genymobile/scrcpy), server/.../Workarounds.java
// Copyright (C) 2018 Genymobile, (C) 2018-2026 Romain Vimont. Apache License 2.0.

package org.teleset.helper.system

import android.annotation.SuppressLint
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import android.util.Log

/**
 * The helper runs under `app_process`, outside any app, so framework code that
 * expects an ActivityThread and an application context would crash. This builds a
 * minimal fake of both, as scrcpy does.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
object Workarounds {
    private const val TAG = "teleset-helper"

    private val activityThreadClass: Class<*> = Class.forName("android.app.ActivityThread")
    private val activityThread: Any

    init {
        val ctor = activityThreadClass.getDeclaredConstructor().apply { isAccessible = true }
        activityThread = ctor.newInstance()
        activityThreadClass.getDeclaredField("sCurrentActivityThread").apply { isAccessible = true }.set(null, activityThread)
        activityThreadClass.getDeclaredField("mSystemThread").apply { isAccessible = true }.setBoolean(activityThread, true)
    }

    fun apply() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Some Samsung builds need a ConfigurationController (Android 12+) before
            // DisplayManagerGlobal works; it must exist before the system context is made.
            fillConfigurationController()
        }
        fillAppInfo()
        fillAppContext()
    }

    val systemContext: Context
        get() = activityThreadClass.getDeclaredMethod("getSystemContext").invoke(activityThread) as Context

    private fun fillAppInfo() {
        try {
            val appBindDataClass = Class.forName("android.app.ActivityThread\$AppBindData")
            val appBindData = appBindDataClass.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            val info = ApplicationInfo().apply { packageName = FakeContext.PACKAGE_NAME }
            appBindDataClass.getDeclaredField("appInfo").apply { isAccessible = true }.set(appBindData, info)
            activityThreadClass.getDeclaredField("mBoundApplication").apply { isAccessible = true }.set(activityThread, appBindData)
        } catch (t: Throwable) {
            Log.d(TAG, "could not fill app info: ${t.message}")
        }
    }

    private fun fillAppContext() {
        try {
            val app = Instrumentation.newApplication(Application::class.java, FakeContext.get())
            activityThreadClass.getDeclaredField("mInitialApplication").apply { isAccessible = true }.set(activityThread, app)
        } catch (t: Throwable) {
            Log.d(TAG, "could not fill app context: ${t.message}")
        }
    }

    private fun fillConfigurationController() {
        try {
            val controllerClass = Class.forName("android.app.ConfigurationController")
            val internalClass = Class.forName("android.app.ActivityThreadInternal")
            val controller = controllerClass.getDeclaredConstructor(internalClass).apply { isAccessible = true }.newInstance(activityThread)
            activityThreadClass.getDeclaredField("mConfigurationController").apply { isAccessible = true }.set(activityThread, controller)
        } catch (t: Throwable) {
            Log.d(TAG, "could not fill configuration controller: ${t.message}")
        }
    }
}
