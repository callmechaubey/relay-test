// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

//go:build android

package tailnet

/*
#cgo LDFLAGS: -llog
#include <android/log.h>
#include <stdlib.h>

static void teleset_log(const char *msg) {
	__android_log_write(ANDROID_LOG_INFO, "teleset-go", msg);
}
*/
import "C"

import (
	"log"
	"strings"
	"unsafe"
)

// logcatWriter sends Go's log output to Android's log (tag teleset-go). Without it, the
// engine's messages go to stderr, which Android discards.
type logcatWriter struct{}

func (logcatWriter) Write(p []byte) (int, error) {
	msg := C.CString(strings.TrimRight(string(p), "\n"))
	C.teleset_log(msg)
	C.free(unsafe.Pointer(msg))
	return len(p), nil
}

func init() {
	log.SetFlags(0) // logcat adds its own timestamps
	log.SetOutput(logcatWriter{})
}
