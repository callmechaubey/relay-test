# SPDX-FileCopyrightText: 2026 The Teleset authors
# SPDX-License-Identifier: Apache-2.0

# The privileged helper is started by name through app_process, so R8 cannot see
# any reference to it. Keep its entry point and everything it reaches by reflection.
-keep class org.teleset.helper.HelperMain { public static void main(java.lang.String[]); }
-keep class org.teleset.helper.** { *; }

# JNI entry points are resolved by name from the Rust library.
-keepclasseswithmembernames class * { native <methods>; }
