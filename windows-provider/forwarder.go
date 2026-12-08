package main

import (
	"fmt"
	"io"
	"log"
	"net"
	"sync"
	"sync/atomic"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
	"gvisor.dev/gvisor/pkg/waiter"
)

// TrafficStats tracks real forwarded bytes for telemetry.
type TrafficStats struct {
	RxBytes atomic.Uint64
	TxBytes atomic.Uint64
}

// isBlockedLocalDestination enforces Section 5 security: never expose the provider's
// local LAN, loopback, or link-local addresses to the remote receiver.
func isBlockedLocalDestination(ip net.IP) bool {
	if ip == nil {
		return true
	}
	if ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsMulticast() || ip.IsUnspecified() {
		return true
	}
	return false
}

// InstallGatewayForwarders hooks TCP and UDP forwarding onto the gVisor netstack
// backing the WireGuard tunnel so traffic from 10.66.0.2 exits via Windows's real uplink.
func InstallGatewayForwarders(s *stack.Stack, stats *TrafficStats) {
	const maxInFlight = 1024
	const rcvBufferSize = 256 * 1024

	tcpFwd := tcp.NewForwarder(s, rcvBufferSize, maxInFlight, func(r *tcp.ForwarderRequest) {
		id := r.ID()
		dstIP := net.IP(id.LocalAddress.AsSlice())
		if isBlockedLocalDestination(dstIP) {
			log.Printf("[SECURITY] Blocked receiver TCP attempt to local/private IP %s:%d", dstIP, id.LocalPort)
			r.Complete(true)
			return
		}

		target := net.JoinHostPort(dstIP.String(), fmt.Sprintf("%d", id.LocalPort))
		upstream, err := net.DialTimeout("tcp4", target, 10*time.Second)
		if err != nil {
			r.Complete(true)
			return
		}

		var wq waiter.Queue
		ep, tcperr := r.CreateEndpoint(&wq)
		if tcperr != nil {
			_ = upstream.Close()
			r.Complete(true)
			return
		}
		r.Complete(false)

		tunnelConn := gonet.NewTCPConn(&wq, ep)
		go relayBidirectional(tunnelConn, upstream, stats)
	})
	s.SetTransportProtocolHandler(tcp.ProtocolNumber, tcpFwd.HandlePacket)

	udpFwd := udp.NewForwarder(s, func(r *udp.ForwarderRequest) bool {
		id := r.ID()
		dstIP := net.IP(id.LocalAddress.AsSlice())
		if isBlockedLocalDestination(dstIP) {
			return false
		}

		var wq waiter.Queue
		ep, udperr := r.CreateEndpoint(&wq)
		if udperr != nil {
			return false
		}
		tunnelConn := gonet.NewUDPConn(&wq, ep)
		target := net.JoinHostPort(dstIP.String(), fmt.Sprintf("%d", id.LocalPort))
		upstream, err := net.DialTimeout("udp4", target, 5*time.Second)
		if err != nil {
			_ = tunnelConn.Close()
			return true
		}

		go relayDatagrams(tunnelConn, upstream, stats)
		return true
	})
	s.SetTransportProtocolHandler(udp.ProtocolNumber, udpFwd.HandlePacket)
}

func relayBidirectional(tunnelConn net.Conn, upstream net.Conn, stats *TrafficStats) {
	defer tunnelConn.Close()
	defer upstream.Close()

	var wg sync.WaitGroup
	wg.Add(2)

	go func() {
		defer wg.Done()
		n, _ := io.Copy(upstream, tunnelConn)
		if n > 0 {
			stats.RxBytes.Add(uint64(n))
		}
		if tc, ok := upstream.(*net.TCPConn); ok {
			_ = tc.CloseWrite()
		}
	}()

	go func() {
		defer wg.Done()
		n, _ := io.Copy(tunnelConn, upstream)
		if n > 0 {
			stats.TxBytes.Add(uint64(n))
		}
		if tc, ok := tunnelConn.(*gonet.TCPConn); ok {
			_ = tc.CloseWrite()
		}
	}()

	wg.Wait()
}

func relayDatagrams(tunnelConn *gonet.UDPConn, upstream net.Conn, stats *TrafficStats) {
	defer tunnelConn.Close()
	defer upstream.Close()

	done := make(chan struct{})
	var once sync.Once
	closeDone := func() { once.Do(func() { close(done) }) }

	// Tunnel -> Internet
	go func() {
		defer closeDone()
		buf := make([]byte, 4096)
		for {
			_ = tunnelConn.SetReadDeadline(time.Now().Add(45 * time.Second))
			n, err := tunnelConn.Read(buf)
			if err != nil || n == 0 {
				return
			}
			stats.RxBytes.Add(uint64(n))
			if _, err := upstream.Write(buf[:n]); err != nil {
				return
			}
		}
	}()

	// Internet -> Tunnel
	go func() {
		defer closeDone()
		buf := make([]byte, 4096)
		for {
			_ = upstream.SetReadDeadline(time.Now().Add(45 * time.Second))
			n, err := upstream.Read(buf)
			if err != nil || n == 0 {
				return
			}
			stats.TxBytes.Add(uint64(n))
			if _, err := tunnelConn.Write(buf[:n]); err != nil {
				return
			}
		}
	}()

	<-done
}

// Keep unused imports referenced if gvisor versions differ
var _ = tcpip.ErrTimeout
var _ = header.IPv4ProtocolNumber
