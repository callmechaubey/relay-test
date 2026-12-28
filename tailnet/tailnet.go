// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

// Package tailnet puts the phone on the user's private Tailscale network from inside the app, in
// userspace: no separate Tailscale app and no VPN slot. The user signs in once in a browser tab
// (Google, or any login Tailscale offers); every phone signed in with the same account sees the
// others.
//
// The Rust core keeps using ordinary UDP sockets. It talks to 127.0.0.1 ports that this package
// opens (see forward.go), and this package carries the datagrams across the tailnet.
//
// Built with gomobile into app/libs/tailnet.aar by tools/tailnet/build-aar.sh. Every exported
// function is callable from Kotlin as org.teleset.tailnet.Tailnet.<name>.
package tailnet

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"runtime/debug"
	"strconv"
	"strings"
	"sync"
	"time"

	"tailscale.com/envknob"
	"tailscale.com/ipn"
	"tailscale.com/logtail"
	"tailscale.com/net/netmon"
	"tailscale.com/tsnet"
)

type node struct {
	srv    *tsnet.Server
	ctx    context.Context // cancelled by Stop; ends every forwarder
	cancel context.CancelFunc
}

var (
	mu  sync.Mutex // guards cur
	cur *node

	// Separate from mu: Start holds mu while the engine starts, and the engine asks for the
	// interfaces during start-up. Sharing one lock deadlocked there.
	ifaceMu    sync.Mutex
	interfaces []netmon.Interface
)

func init() {
	// Android forbids the netlink queries Go uses to list network interfaces, so the app
	// supplies them (SetInterfaces) and Tailscale's network monitor reads them from here.
	netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
		ifaceMu.Lock()
		defer ifaceMu.Unlock()
		return interfaces, nil
	})
}

// SetInterfaces gives this phone's network interfaces as Android reports them, one per line:
//
//	name|index|mtu|flags|addr/prefix,addr/prefix
//
// flags holds any of: u (up), l (loopback), p (point-to-point), m (multicast), b (broadcast).
// Call it before Start and again whenever the phone's networks change.
func SetInterfaces(desc string) error {
	ifs, err := parseInterfaces(desc)
	if err != nil {
		return err
	}
	ifaceMu.Lock()
	interfaces = ifs
	ifaceMu.Unlock()
	return nil
}

func parseInterfaces(desc string) ([]netmon.Interface, error) {
	var out []netmon.Interface
	for _, line := range strings.Split(strings.TrimSpace(desc), "\n") {
		if strings.TrimSpace(line) == "" {
			continue
		}
		f := strings.Split(line, "|")
		if len(f) != 5 {
			return nil, fmt.Errorf("interface line %q: want 5 fields", line)
		}
		index, err := strconv.Atoi(f[1])
		if err != nil {
			return nil, fmt.Errorf("interface %s: index: %w", f[0], err)
		}
		mtu, err := strconv.Atoi(f[2])
		if err != nil {
			return nil, fmt.Errorf("interface %s: mtu: %w", f[0], err)
		}
		var flags net.Flags
		for _, c := range f[3] {
			switch c {
			case 'u':
				flags |= net.FlagUp | net.FlagRunning
			case 'l':
				flags |= net.FlagLoopback
			case 'p':
				flags |= net.FlagPointToPoint
			case 'm':
				flags |= net.FlagMulticast
			case 'b':
				flags |= net.FlagBroadcast
			}
		}
		// Never nil: a nil list makes netmon ask the kernel, which Android refuses.
		addrs := []net.Addr{}
		if f[4] != "" {
			for _, a := range strings.Split(f[4], ",") {
				p, err := netip.ParsePrefix(strings.TrimSpace(a))
				if err != nil {
					return nil, fmt.Errorf("interface %s: address %q: %w", f[0], a, err)
				}
				ip := p.Addr().WithZone("")
				addrs = append(addrs, &net.IPNet{IP: ip.AsSlice(), Mask: net.CIDRMask(p.Bits(), ip.BitLen())})
			}
		}
		out = append(out, netmon.Interface{
			Interface: &net.Interface{Index: index, MTU: mtu, Name: f[0], Flags: flags},
			AltAddrs:  addrs,
		})
	}
	return out, nil
}

// Start brings this phone's tailnet engine up without waiting for sign-in. Call LoginURL next.
//
// stateDir is a private directory that keeps the phone's tailnet identity, so sign-in happens
// once. controlURL is the coordination server; empty means Tailscale's own. hostname is how the
// phone appears in the account (the app uses a "teleset-" prefix to tell its phones apart from
// the user's other Tailscale devices).
func Start(stateDir, controlURL, hostname string) error {
	mu.Lock()
	defer mu.Unlock()
	if cur != nil {
		return nil
	}
	// An Android app has no home folder, works from "/", and may not write Go's default temp
	// folder (/data/local/tmp). Tailscale then finds nowhere to keep its log state and panics,
	// so point its folders into the app's private state directory.
	logsDir := filepath.Join(stateDir, "logs")
	tmpDir := filepath.Join(stateDir, "tmp")
	for _, d := range []string{logsDir, tmpDir} {
		if err := os.MkdirAll(d, 0o700); err != nil {
			return fmt.Errorf("creating %s: %w", d, err)
		}
	}
	os.Setenv("TS_LOGS_DIR", logsDir)
	if os.Getenv("TMPDIR") == "" {
		os.Setenv("TMPDIR", tmpDir)
	}
	// A Go crash prints to stderr, which Android discards; keep a copy where we can read it.
	if f, err := os.OpenFile(filepath.Join(stateDir, "go-crash.txt"), os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o600); err == nil {
		debug.SetCrashOutput(f, debug.CrashOptions{})
		f.Close() // SetCrashOutput keeps its own copy of the file descriptor
	}

	// Nothing about the phone or its traffic is uploaded: no Tailscale log or metrics upload.
	os.Setenv("TS_NO_LOGS_NO_SUPPORT", "true")
	envknob.SetNoLogsNoSupport()
	logtail.Disable()

	srv := &tsnet.Server{
		Dir:        stateDir,
		Hostname:   hostname,
		ControlURL: controlURL,
		Logf:       quietLogf,
		UserLogf:   log.Printf,
	}
	if err := srv.Start(); err != nil {
		return fmt.Errorf("starting the tailnet engine: %w", err)
	}
	ctx, cancel := context.WithCancel(context.Background())
	cur = &node{srv: srv, ctx: ctx, cancel: cancel}
	return nil
}

// quietLogf passes the engine's log on, minus its verbose ([v1], [v2]) and repeated lines, which
// otherwise push everything else out of a phone's small log buffer within minutes.
func quietLogf(format string, args ...any) {
	if strings.HasPrefix(format, "[v") || strings.Contains(format, "wg: [v") || strings.Contains(format, "failed to force-set UDP") {
		return
	}
	log.Printf(format, args...)
}

// LoginURL returns the sign-in page to open in a browser tab, or "" if the phone is already
// signed in. Waits up to timeoutMs for Tailscale to produce the page.
func LoginURL(timeoutMs int) (string, error) {
	n, err := running()
	if err != nil {
		return "", err
	}
	lc, err := n.srv.LocalClient()
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithTimeout(n.ctx, time.Duration(timeoutMs)*time.Millisecond)
	defer cancel()
	w, err := lc.WatchIPNBus(ctx, ipn.NotifyInitialState)
	if err != nil {
		return "", err
	}
	defer w.Close()
	asked := false
	for {
		note, err := w.Next()
		if err != nil {
			return "", fmt.Errorf("waiting for the sign-in page: %w", err)
		}
		if note.State != nil && *note.State == ipn.Running {
			return "", nil
		}
		if note.BrowseToURL != nil && *note.BrowseToURL != "" {
			return *note.BrowseToURL, nil
		}
		if !asked && note.State != nil && *note.State == ipn.NeedsLogin {
			asked = true
			if err := lc.StartLoginInteractive(ctx); err != nil {
				return "", fmt.Errorf("asking for a sign-in page: %w", err)
			}
		}
	}
}

// WaitRunning waits until the phone is signed in and on the tailnet, and returns its address.
func WaitRunning(timeoutMs int) (string, error) {
	n, err := running()
	if err != nil {
		return "", err
	}
	lc, err := n.srv.LocalClient()
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithTimeout(n.ctx, time.Duration(timeoutMs)*time.Millisecond)
	defer cancel()
	w, err := lc.WatchIPNBus(ctx, ipn.NotifyInitialState)
	if err != nil {
		return "", err
	}
	defer w.Close()
	for {
		note, err := w.Next()
		if err != nil {
			return "", fmt.Errorf("waiting to join the tailnet: %w", err)
		}
		if note.State != nil && *note.State == ipn.Running {
			ip, err := selfIPv4(n)
			if err != nil {
				return "", err
			}
			log.Printf("teleset-tailnet: up as %s", ip)
			return ip.String(), nil
		}
	}
}

// Logout signs this phone out of the account; the next Start needs a new sign-in.
func Logout() error {
	n, err := running()
	if err != nil {
		return err
	}
	lc, err := n.srv.LocalClient()
	if err != nil {
		return err
	}
	ctx, cancel := context.WithTimeout(n.ctx, 10*time.Second)
	defer cancel()
	return lc.Logout(ctx)
}

// Stop leaves the tailnet and closes every forwarder. The sign-in is kept for the next Start.
func Stop() {
	mu.Lock()
	defer mu.Unlock()
	if cur == nil {
		return
	}
	cur.cancel()
	cur.srv.Close()
	cur = nil
}

func running() (*node, error) {
	mu.Lock()
	defer mu.Unlock()
	if cur == nil {
		return nil, errors.New("tailnet engine not started: call Start first")
	}
	return cur, nil
}

func selfIPv4(n *node) (netip.Addr, error) {
	ip4, _ := n.srv.TailscaleIPs()
	if !ip4.IsValid() {
		return netip.Addr{}, errors.New("not on the tailnet yet: no address")
	}
	return ip4, nil
}

type peerInfo struct {
	Name   string   `json:"name"`
	Login  string   `json:"login"` // the account the phone is signed in with
	IPs    []string `json:"ips"`
	Online bool     `json:"online"`
	// Direct is the peer's address when packets go straight to it; empty when relayed.
	Direct string `json:"direct"`
	// Relay is the relay region in use (or the peer's home region) when not direct.
	Relay string `json:"relay"`
}

type status struct {
	Self      string     `json:"self"`
	SelfLogin string     `json:"selfLogin"`
	Peers     []peerInfo `json:"peers"`
}

// Status returns, as JSON, this phone's address and account and every other device the account
// can see. The app keeps the ones named "teleset-…" that are signed in with the same account.
func Status() (string, error) {
	n, err := running()
	if err != nil {
		return "", err
	}
	lc, err := n.srv.LocalClient()
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithTimeout(n.ctx, 5*time.Second)
	defer cancel()
	st, err := lc.Status(ctx)
	if err != nil {
		return "", err
	}
	out := status{}
	if ip, err := selfIPv4(n); err == nil {
		out.Self = ip.String()
	}
	if st.Self != nil {
		if u, ok := st.User[st.Self.UserID]; ok {
			out.SelfLogin = u.LoginName
		}
	}
	for _, p := range st.Peer {
		info := peerInfo{Name: p.HostName, Online: p.Online, Direct: p.CurAddr, Relay: p.Relay}
		if u, ok := st.User[p.UserID]; ok {
			info.Login = u.LoginName
		}
		for _, ip := range p.TailscaleIPs {
			info.IPs = append(info.IPs, ip.String())
		}
		out.Peers = append(out.Peers, info)
	}
	b, err := json.Marshal(out)
	return string(b), err
}

// WhoIs returns the account a tailnet address belongs to (its login name). The controlled phone
// uses it to offer "Trust" only to phones signed in with the same account as itself.
func WhoIs(addr string) (string, error) {
	n, err := running()
	if err != nil {
		return "", err
	}
	lc, err := n.srv.LocalClient()
	if err != nil {
		return "", err
	}
	ctx, cancel := context.WithTimeout(n.ctx, 5*time.Second)
	defer cancel()
	who, err := lc.WhoIs(ctx, addr)
	if err != nil {
		return "", err
	}
	if who.UserProfile == nil {
		return "", errors.New("no account for that address")
	}
	return who.UserProfile.LoginName, nil
}

// NetworkChanged tells the engine at once that the phone's networks changed (Wi-Fi ↔ mobile
// data, a new Wi-Fi). On Android the engine otherwise re-checks only every 10 minutes, so a phone
// that switched networks kept sending on the old one and the session froze.
func NetworkChanged() {
	n, err := running()
	if err != nil {
		return
	}
	if nm, ok := n.srv.Sys().NetMon.GetOK(); ok {
		nm.InjectEvent()
	}
}
