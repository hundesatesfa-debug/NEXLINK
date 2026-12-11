package main

import (
	"fmt"
	"io"
	"log"
	"net"
	"net/netip"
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

// TrafficStats tracks real forwarded bytes and active NAT flows for telemetry.
type TrafficStats struct {
	RxBytes     atomic.Uint64
	TxBytes     atomic.Uint64
	ActiveFlows atomic.Int64
}

type TargetRewriteFunc func(dstIP net.IP, dstPort uint16) (net.IP, uint16, bool)

// isBlockedLocalDestination prevents remote receivers from probing the provider's LAN,
// loopback, link-local, or multicast ranges, including IPv4-mapped IPv6 encodings.
func isBlockedLocalDestination(ip net.IP) bool {
	if ip == nil {
		return true
	}
	if ip4 := ip.To4(); ip4 != nil {
		ip = ip4
	}
	if ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() || ip.IsMulticast() || ip.IsUnspecified() {
		return true
	}
	return false
}

func resolveUpstreamNetwork(ip net.IP, baseProto string) string {
	if ip != nil && ip.To4() == nil {
		return baseProto + "6"
	}
	return baseProto + "4"
}

// InstallGatewayForwarders hooks TCP, UDP (including QUIC/HTTP3 & DNS), and tunnel-IP DNS forwarding
// onto the gVisor netstack so receiver traffic exits via Windows's real uplink.
func InstallGatewayForwarders(
	s *stack.Stack,
	localIPv4 netip.Addr,
	localIPv6 netip.Addr,
	stats *TrafficStats,
	testRewrite TargetRewriteFunc,
) {
	const maxInFlight = 2048
	const rcvBufferSize = 512 * 1024

	localV4Bytes := net.IP(localIPv4.AsSlice())
	localV6Bytes := net.IP(localIPv6.AsSlice())

	tcpFwd := tcp.NewForwarder(s, rcvBufferSize, maxInFlight, func(r *tcp.ForwarderRequest) {
		id := r.ID()
		dstIP := net.IP(id.LocalAddress.AsSlice())
		dstPort := id.LocalPort

		isLocalTunnelDns := dstPort == 53 && (dstIP.Equal(localV4Bytes) || dstIP.Equal(localV6Bytes))
		if isLocalTunnelDns {
			dstIP = net.ParseIP("1.1.1.1")
		} else if isBlockedLocalDestination(dstIP) {
			log.Printf("[SECURITY] Blocked receiver TCP attempt to local/private IP %s:%d", dstIP, dstPort)
			r.Complete(true)
			return
		}
		if testRewrite != nil {
			if newIP, newPort, ok := testRewrite(dstIP, dstPort); ok {
				dstIP = newIP
				dstPort = newPort
			}
		}

		dialProto := resolveUpstreamNetwork(dstIP, "tcp")
		target := net.JoinHostPort(dstIP.String(), fmt.Sprintf("%d", dstPort))
		upstream, err := net.DialTimeout(dialProto, target, 10*time.Second)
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

	udpFwd := udp.NewForwarder(s, func(r *udp.ForwarderRequest) {
		id := r.ID()
		dstIP := net.IP(id.LocalAddress.AsSlice())
		dstPort := id.LocalPort

		isLocalTunnelDns := dstPort == 53 && (dstIP.Equal(localV4Bytes) || dstIP.Equal(localV6Bytes))
		if isLocalTunnelDns {
			dstIP = net.ParseIP("1.1.1.1")
		} else if isBlockedLocalDestination(dstIP) {
			return
		}
		if testRewrite != nil {
			if newIP, newPort, ok := testRewrite(dstIP, dstPort); ok {
				dstIP = newIP
				dstPort = newPort
			}
		}

		var wq waiter.Queue
		ep, udperr := r.CreateEndpoint(&wq)
		if udperr != nil {
			return
		}
		tunnelConn := gonet.NewUDPConn(&wq, ep)
		dialProto := resolveUpstreamNetwork(dstIP, "udp")
		target := net.JoinHostPort(dstIP.String(), fmt.Sprintf("%d", dstPort))
		upstream, err := net.DialTimeout(dialProto, target, 5*time.Second)
		if err != nil {
			_ = tunnelConn.Close()
			return
		}

		go relayDatagrams(tunnelConn, upstream, stats)
	})
	s.SetTransportProtocolHandler(udp.ProtocolNumber, udpFwd.HandlePacket)
}

func relayBidirectional(tunnelConn net.Conn, upstream net.Conn, stats *TrafficStats) {
	stats.ActiveFlows.Add(1)
	defer stats.ActiveFlows.Add(-1)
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
	stats.ActiveFlows.Add(1)
	defer stats.ActiveFlows.Add(-1)
	defer tunnelConn.Close()
	defer upstream.Close()

	done := make(chan struct{})
	var once sync.Once
	closeDone := func() { once.Do(func() { close(done) }) }

	// Tunnel -> Internet (DNS, QUIC/HTTP3, VoIP, Gaming UDP)
	go func() {
		defer closeDone()
		buf := make([]byte, 65535)
		for {
			_ = tunnelConn.SetReadDeadline(time.Now().Add(60 * time.Second))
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
		buf := make([]byte, 65535)
		for {
			_ = upstream.SetReadDeadline(time.Now().Add(60 * time.Second))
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

var _ = (*tcpip.ErrTimeout)(nil)
var _ = header.IPv4ProtocolNumber
