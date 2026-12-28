// SPDX-FileCopyrightText: 2026 The Teleset authors
// SPDX-License-Identifier: Apache-2.0

package tailnet

import (
	"context"
	"fmt"
	"io"
	"log"
	"math/rand/v2"
	"net"
	"net/netip"
	"sync"
	"time"
)

// A loopback mapping with no reply for this long is dropped. A live session pings every 25 ms,
// so only dead peers reach it; a peer that comes back simply gets a new mapping.
const idleTimeout = 2 * time.Minute

// Datagrams are at most 1200 bytes (core/src/wire.rs), which fits the tailnet's 1280-byte MTU.
const bufSize = 2048

var loopback = net.IPv4(127, 0, 0, 1)

// Expose makes this phone answer on the tailnet: UDP that arrives at this phone's tailnet
// address and tailnetPort goes to 127.0.0.1:localPort (the Rust listener), and the listener's
// replies go back to the sender. Each tailnet sender gets its own loopback port, so the
// listener sees separate peers.
func Expose(tailnetPort, localPort int) error {
	n, err := running()
	if err != nil {
		return err
	}
	ip, err := selfIPv4(n)
	if err != nil {
		return err
	}
	pc, err := n.srv.ListenPacket("udp4", netip.AddrPortFrom(ip, uint16(tailnetPort)).String())
	if err != nil {
		return fmt.Errorf("listening on the tailnet port %d: %w", tailnetPort, err)
	}
	target := &net.UDPAddr{IP: loopback, Port: localPort}
	go serveInbound(n.ctx, pc, target)
	log.Printf("teleset-tailnet: %s:%d -> 127.0.0.1:%d", ip, tailnetPort, localPort)
	return nil
}

func serveInbound(ctx context.Context, pc net.PacketConn, target *net.UDPAddr) {
	var lock sync.Mutex
	locals := map[string]*net.UDPConn{}
	go func() {
		<-ctx.Done()
		pc.Close()
	}()
	defer func() {
		lock.Lock()
		for _, l := range locals {
			l.Close()
		}
		lock.Unlock()
	}()

	buf := make([]byte, bufSize)
	for {
		n, from, err := pc.ReadFrom(buf)
		if err != nil {
			return
		}
		key := from.String()
		lock.Lock()
		l := locals[key]
		if l == nil {
			l, err = net.ListenUDP("udp4", &net.UDPAddr{IP: loopback})
			if err != nil {
				lock.Unlock()
				continue
			}
			locals[key] = l
			go func(l *net.UDPConn, peer net.Addr, key string) {
				defer func() {
					lock.Lock()
					if locals[key] == l {
						delete(locals, key)
					}
					lock.Unlock()
					l.Close()
				}()
				b := make([]byte, bufSize)
				for {
					l.SetReadDeadline(time.Now().Add(idleTimeout))
					m, _, err := l.ReadFromUDP(b)
					if err != nil {
						return
					}
					pc.WriteTo(b[:m], peer)
				}
			}(l, from, key)
		}
		lock.Unlock()
		l.WriteToUDP(buf[:n], target)
	}
}

var (
	connMu sync.Mutex
	conns  = map[int]func(){} // loopback port -> close
)

// Connect opens a loopback UDP port that carries datagrams to remote ("100.x.y.z:port") over
// the tailnet, and the replies back to whoever last sent to that port. It returns the port,
// which the Rust core uses as one of the controlled phone's addresses.
func Connect(remote string) (int, error) {
	n, err := running()
	if err != nil {
		return 0, err
	}
	dst, err := netip.ParseAddrPort(remote)
	if err != nil {
		return 0, fmt.Errorf("tailnet address %q: %w", remote, err)
	}
	pc, err := listenTailnet(n)
	if err != nil {
		return 0, err
	}
	local, err := net.ListenUDP("udp4", &net.UDPAddr{IP: loopback})
	if err != nil {
		pc.Close()
		return 0, err
	}
	port := local.LocalAddr().(*net.UDPAddr).Port
	ctx, cancel := context.WithCancel(n.ctx)
	closeAll := func() {
		cancel()
		pc.Close()
		local.Close()
	}

	var lastLock sync.Mutex
	var last *net.UDPAddr
	dstAddr := net.UDPAddrFromAddrPort(dst)
	go func() { // loopback -> tailnet
		defer closeAll()
		b := make([]byte, bufSize)
		for {
			m, from, err := local.ReadFromUDP(b)
			if err != nil {
				return
			}
			lastLock.Lock()
			last = from
			lastLock.Unlock()
			pc.WriteTo(b[:m], dstAddr)
		}
	}()
	go func() { // tailnet -> loopback
		defer closeAll()
		b := make([]byte, bufSize)
		for {
			m, _, err := pc.ReadFrom(b)
			if err != nil {
				return
			}
			lastLock.Lock()
			to := last
			lastLock.Unlock()
			if to != nil {
				local.WriteToUDP(b[:m], to)
			}
		}
	}()
	go func() {
		<-ctx.Done()
		closeAll()
	}()

	connMu.Lock()
	conns[port] = closeAll
	connMu.Unlock()
	log.Printf("teleset-tailnet: 127.0.0.1:%d -> %s", port, dst)
	return port, nil
}

// Disconnect closes a port that Connect opened.
func Disconnect(port int) {
	connMu.Lock()
	closeFn := conns[port]
	delete(conns, port)
	connMu.Unlock()
	if closeFn != nil {
		closeFn()
	}
}

// listenTailnet opens a UDP socket on this phone's tailnet address. Port 0 asks for any free
// port; if the userspace stack refuses that, a random high port is tried instead.
func listenTailnet(n *node) (net.PacketConn, error) {
	ip, err := selfIPv4(n)
	if err != nil {
		return nil, err
	}
	pc, err := n.srv.ListenPacket("udp4", netip.AddrPortFrom(ip, 0).String())
	if err == nil {
		return pc, nil
	}
	for range 20 {
		port := uint16(40000 + rand.IntN(20000))
		if pc, err = n.srv.ListenPacket("udp4", netip.AddrPortFrom(ip, port).String()); err == nil {
			return pc, nil
		}
	}
	return nil, fmt.Errorf("opening a tailnet UDP port: %w", err)
}

var (
	listenMu  sync.Mutex
	listeners = map[int]func(){} // tailnet TCP port -> close
)

// ExposeTCP accepts TCP connections on this phone's tailnet address and tailnetPort and joins
// each one to 127.0.0.1:localPort. Only phones signed in with this phone's own account get
// through, and when allowFrom is a tailnet IP, only that phone. Unexpose closes it.
func ExposeTCP(tailnetPort, localPort int, allowFrom string) error {
	n, err := running()
	if err != nil {
		return err
	}
	Unexpose(tailnetPort)
	ln, err := n.srv.Listen("tcp", fmt.Sprintf(":%d", tailnetPort))
	if err != nil {
		return fmt.Errorf("listening on tailnet TCP port %d: %w", tailnetPort, err)
	}
	ctx, cancel := context.WithCancel(n.ctx)
	closeFn := func() {
		cancel()
		ln.Close()
	}
	listenMu.Lock()
	listeners[tailnetPort] = closeFn
	listenMu.Unlock()
	go func() {
		<-ctx.Done()
		ln.Close()
	}()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go serveInboundTCP(ctx, n, c, localPort, allowFrom)
		}
	}()
	log.Printf("teleset-tailnet: tcp :%d -> 127.0.0.1:%d (from %q, same account only)", tailnetPort, localPort, allowFrom)
	return nil
}

// Unexpose closes what ExposeTCP opened on tailnetPort.
func Unexpose(tailnetPort int) {
	listenMu.Lock()
	closeFn := listeners[tailnetPort]
	delete(listeners, tailnetPort)
	listenMu.Unlock()
	if closeFn != nil {
		closeFn()
	}
}

func serveInboundTCP(ctx context.Context, n *node, c net.Conn, localPort int, allowFrom string) {
	defer c.Close()
	remote, err := netip.ParseAddrPort(c.RemoteAddr().String())
	if err != nil {
		return
	}
	if allowFrom != "" && remote.Addr().String() != allowFrom {
		log.Printf("teleset-tailnet: refused %s: not the phone chosen for pairing", remote.Addr())
		return
	}
	if !sameAccount(ctx, n, remote.String()) {
		log.Printf("teleset-tailnet: refused %s: signed in with another account", remote.Addr())
		return
	}
	local, err := net.DialTimeout("tcp4", fmt.Sprintf("127.0.0.1:%d", localPort), 5*time.Second)
	if err != nil {
		return
	}
	defer local.Close()
	pipe(c, local)
}

// sameAccount reports whether the tailnet address belongs to a phone signed in with the same
// account as this one.
func sameAccount(ctx context.Context, n *node, addr string) bool {
	lc, err := n.srv.LocalClient()
	if err != nil {
		return false
	}
	cctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	who, err := lc.WhoIs(cctx, addr)
	if err != nil || who.UserProfile == nil {
		return false
	}
	st, err := lc.StatusWithoutPeers(cctx)
	if err != nil || st.Self == nil {
		return false
	}
	return who.UserProfile.ID == st.Self.UserID
}

// ConnectTCP opens a loopback TCP port; each connection to it is joined to remote
// ("100.x.y.z:port") over the tailnet. Returns the port; close it with Disconnect.
func ConnectTCP(remote string) (int, error) {
	n, err := running()
	if err != nil {
		return 0, err
	}
	dst, err := netip.ParseAddrPort(remote)
	if err != nil {
		return 0, fmt.Errorf("tailnet address %q: %w", remote, err)
	}
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return 0, err
	}
	port := ln.Addr().(*net.TCPAddr).Port
	ctx, cancel := context.WithCancel(n.ctx)
	closeFn := func() {
		cancel()
		ln.Close()
	}
	go func() {
		<-ctx.Done()
		ln.Close()
	}()
	go func() {
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer c.Close()
				dctx, dcancel := context.WithTimeout(ctx, 10*time.Second)
				t, err := n.srv.Dial(dctx, "tcp", dst.String())
				dcancel()
				if err != nil {
					log.Printf("teleset-tailnet: tcp to %s: %v", dst, err)
					return
				}
				defer t.Close()
				pipe(c, t)
			}(c)
		}
	}()
	connMu.Lock()
	conns[port] = closeFn
	connMu.Unlock()
	log.Printf("teleset-tailnet: tcp 127.0.0.1:%d -> %s", port, dst)
	return port, nil
}

// pipe copies both ways until either side closes.
func pipe(a, b net.Conn) {
	done := make(chan struct{}, 2)
	go func() {
		io.Copy(a, b)
		done <- struct{}{}
	}()
	go func() {
		io.Copy(b, a)
		done <- struct{}{}
	}()
	<-done
}
