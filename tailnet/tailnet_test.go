// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package tailnet

import (
	"os"
	"testing"
	"time"
)

func TestParseInterfaces(t *testing.T) {
	ifs, err := parseInterfaces("lo|1|65536|ul|127.0.0.1/8,::1/128\nwlan0|30|1500|umb|192.168.1.5/24,fe80::1/64\nrmnet0|12|1400|p|\n")
	if err != nil {
		t.Fatal(err)
	}
	if len(ifs) != 3 {
		t.Fatalf("got %d interfaces, want 3", len(ifs))
	}
	if ifs[1].Name != "wlan0" || ifs[1].Index != 30 || ifs[1].MTU != 1500 || len(ifs[1].AltAddrs) != 2 {
		t.Fatalf("wlan0 parsed wrong: %+v %v", ifs[1].Interface, ifs[1].AltAddrs)
	}
	if ifs[2].AltAddrs == nil {
		t.Fatal("an interface without addresses must get an empty list, not nil (nil makes netmon ask the kernel)")
	}
	if _, err := parseInterfaces("broken line"); err == nil {
		t.Fatal("a malformed line must be rejected")
	}
}

// Start must return promptly: the engine asks for the interfaces while Start runs, which once
// deadlocked on a shared lock and left the phones on "Connecting" forever.
func TestStartReturnsPromptly(t *testing.T) {
	if err := SetInterfaces("lo|1|65536|ul|127.0.0.1/8"); err != nil {
		t.Fatal(err)
	}
	done := make(chan error, 1)
	go func() { done <- Start(t.TempDir(), "http://127.0.0.1:9", "teleset-test") }()
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("Start: %v", err)
		}
	case <-time.After(20 * time.Second):
		t.Fatal("Start did not return within 20 s (deadlock?)")
	}
	Stop()
}

// TestLiveLoginURL asks Tailscale's real coordination server for a sign-in page, the way the app
// does after Start. It needs the internet, so it runs only with TELESET_LIVE=1.
func TestLiveLoginURL(t *testing.T) {
	if os.Getenv("TELESET_LIVE") != "1" {
		t.Skip("set TELESET_LIVE=1 to run against Tailscale's servers")
	}
	if err := SetInterfaces(os.Getenv("TELESET_IFACES")); err != nil {
		t.Fatal(err)
	}
	dir := os.Getenv("TELESET_STATE") // the app's own folder when run as the app on a phone
	if dir == "" {
		dir = t.TempDir()
	}
	if err := Start(dir, "", "teleset-livetest"); err != nil {
		t.Fatalf("Start: %v", err)
	}
	defer Stop()
	url, err := LoginURL(30000)
	if err != nil {
		t.Fatalf("LoginURL: %v", err)
	}
	if url == "" {
		t.Fatal("got no sign-in page for a fresh phone")
	}
	t.Logf("sign-in page received (%d chars)", len(url))
}
