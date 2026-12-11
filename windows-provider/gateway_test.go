package main

import (
	"bytes"
	"encoding/binary"
	"net"
	"net/netip"
	"testing"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/checksum"
	"gvisor.dev/gvisor/pkg/tcpip/header"
)

func TestStunParserXorMappedAddress(t *testing.T) {
	magic := uint32(0x2112A442)
	targetIP := uint32(196<<24 | 188<<16 | 10<<8 | 42)
	targetPort := uint16(51820)

	pkt := make([]byte, 32)
	binary.BigEndian.PutUint16(pkt[0:2], 0x0101)
	binary.BigEndian.PutUint16(pkt[2:4], 12)
	binary.BigEndian.PutUint32(pkt[4:8], magic)
	binary.BigEndian.PutUint16(pkt[20:22], 0x0020)
	binary.BigEndian.PutUint16(pkt[22:24], 8)
	pkt[25] = 0x01
	binary.BigEndian.PutUint16(pkt[26:28], targetPort^uint16(magic>>16))
	binary.BigEndian.PutUint32(pkt[28:32], targetIP^magic)

	got, err := parseStunResponse(pkt, len(pkt))
	if err != nil {
		t.Fatalf("parseStunResponse failed: %v", err)
	}
	if got != "196.188.10.42:51820" {
		t.Fatalf("unexpected STUN endpoint: got %s", got)
	}
}

func TestWindowsLanIsolationIncludesIPv4MappedIPv6(t *testing.T) {
	blocked := []string{
		"127.0.0.1",
		"10.0.0.1",
		"192.168.1.50",
		"169.254.169.254",
		"fd00::1",
		"::ffff:192.168.1.1",
		"::ffff:127.0.0.1",
	}
	for _, raw := range blocked {
		if !isBlockedLocalDestination(net.ParseIP(raw)) {
			t.Fatalf("expected %s to be blocked", raw)
		}
	}
	allowed := []string{"1.1.1.1", "8.8.8.8", "2606:4700:4700::1111"}
	for _, raw := range allowed {
		if isBlockedLocalDestination(net.ParseIP(raw)) {
			t.Fatalf("expected %s to be allowed", raw)
		}
	}
}

func TestWindowsUrlAndJoinUriParsing(t *testing.T) {
	if got := normalizeSignalWSUrl("https://relay.nexlink.app/"); got != "wss://relay.nexlink.app" {
		t.Fatalf("normalizeSignalWSUrl mismatch: %s", got)
	}
	if got := normalizeSignalHTTPUrl("wss://relay.nexlink.app/"); got != "https://relay.nexlink.app" {
		t.Fatalf("normalizeSignalHTTPUrl mismatch: %s", got)
	}

	code, srv, ok := parseJoinPayload("nexlink://join?code=sh42km&server=https%3A%2F%2Frelay.example.com")
	if !ok || code != "SH42KM" || srv != "https://relay.example.com" {
		t.Fatalf("parseJoinPayload failed: ok=%v code=%s srv=%s", ok, code, srv)
	}
}

func TestWindowsDualStackGatewayTunnelDnsAndUdpForwarding(t *testing.T) {
	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		t.Fatalf("listen udp4: %v", err)
	}
	defer pc.Close()
	echoAddr := pc.LocalAddr().(*net.UDPAddr)

	go func() {
		buf := make([]byte, 512)
		n, addr, rerr := pc.ReadFrom(buf)
		if rerr == nil && n > 0 {
			_, _ = pc.WriteTo([]byte("WIN_GATEWAY_PONG"), addr)
		}
	}()

	stats := &TrafficStats{}
	rewrite := func(dstIP net.IP, dstPort uint16) (net.IP, uint16, bool) {
		if dstIP.Equal(net.ParseIP("1.1.1.1")) && dstPort == 53 {
			return net.ParseIP("127.0.0.1"), uint16(echoAddr.Port), true
		}
		return dstIP, dstPort, false
	}

	tunDev, err := CreateGatewayTun(netip.MustParseAddr("10.66.0.1"), netip.MustParseAddr("fd66::1"), 1280, stats, rewrite)
	if err != nil {
		t.Fatalf("CreateGatewayTun failed: %v", err)
	}
	defer tunDev.Close()

	pkt := buildTestIPv4UDP(
		netip.MustParseAddr("10.66.0.2"),
		41000,
		netip.MustParseAddr("10.66.0.1"),
		53,
		[]byte("WIN_DNS_QUERY"),
	)
	if _, err := tunDev.Write([][]byte{pkt}, 0); err != nil {
		t.Fatalf("tun write failed: %v", err)
	}

	bufs := [][]byte{make([]byte, 2048)}
	sizes := make([]int, 1)
	readDone := make(chan error, 1)
	go func() {
		n, rerr := tunDev.Read(bufs, sizes, 0)
		if rerr != nil {
			readDone <- rerr
			return
		}
		if n != 1 || !bytes.Contains(bufs[0][:sizes[0]], []byte("WIN_GATEWAY_PONG")) {
			readDone <- net.ErrClosed
			return
		}
		readDone <- nil
	}()

	select {
	case rerr := <-readDone:
		if rerr != nil {
			t.Fatalf("failed reading forwarded UDP reply: %v", rerr)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for Windows gateway forwarded UDP packet")
	}

	if stats.RxBytes.Load() == 0 || stats.TxBytes.Load() == 0 {
		t.Fatalf("expected stats to increment, got rx=%d tx=%d", stats.RxBytes.Load(), stats.TxBytes.Load())
	}
}

func buildTestIPv4UDP(srcIP netip.Addr, srcPort uint16, dstIP netip.Addr, dstPort uint16, payload []byte) []byte {
	udpLen := header.UDPMinimumSize + len(payload)
	totalLen := header.IPv4MinimumSize + udpLen
	buf := make([]byte, totalLen)

	ipHdr := header.IPv4(buf[:header.IPv4MinimumSize])
	src4 := srcIP.As4()
	dst4 := dstIP.As4()
	ipHdr.Encode(&header.IPv4Fields{
		TotalLength: uint16(totalLen),
		TTL:         64,
		Protocol:    uint8(header.UDPProtocolNumber),
		SrcAddr:     tcpip.AddrFrom4(src4),
		DstAddr:     tcpip.AddrFrom4(dst4),
	})
	ipHdr.SetChecksum(^ipHdr.CalculateChecksum())

	udpHdr := header.UDP(buf[header.IPv4MinimumSize : header.IPv4MinimumSize+header.UDPMinimumSize])
	copy(buf[header.IPv4MinimumSize+header.UDPMinimumSize:], payload)
	udpHdr.Encode(&header.UDPFields{
		SrcPort: srcPort,
		DstPort: dstPort,
		Length:  uint16(udpLen),
	})
	xsum := header.PseudoHeaderChecksum(
		header.UDPProtocolNumber,
		tcpip.AddrFrom4(src4),
		tcpip.AddrFrom4(dst4),
		uint16(udpLen),
	)
	xsum = checksum.Combine(xsum, checksum.Checksum(buf[header.IPv4MinimumSize:], 0))
	udpHdr.SetChecksum(^xsum)
	return buf
}

func TestResolveWireGuardEndpointAndUrlHost(t *testing.T) {
	got, err := resolveWireGuardEndpoint("203.0.113.40:41002")
	if err != nil || got != "203.0.113.40:41002" {
		t.Fatalf("expected IP literal unchanged, got %q err=%v", got, err)
	}
	gotLocal, err := resolveWireGuardEndpoint("localhost:51820")
	if err != nil {
		t.Fatalf("expected localhost to resolve cleanly: %v", err)
	}
	if _, err := netip.ParseAddrPort(gotLocal); err != nil {
		t.Fatalf("resolved endpoint %q failed ParseAddrPort: %v", gotLocal, err)
	}
	if h := extractURLHost("https://relay.nexlink.example:8443/ws/signal/x"); h != "relay.nexlink.example" {
		t.Fatalf("extractURLHost mismatch: %q", h)
	}
}

func TestParseWindowsDefaultGateway(t *testing.T) {
	sample := `
===========================================================================
Active Routes:
Network Destination        Netmask          Gateway       Interface  Metric
          0.0.0.0          0.0.0.0         On-link       10.66.0.2     5
          0.0.0.0          0.0.0.0      192.168.1.1    192.168.1.50   25
        127.0.0.0        255.0.0.0         On-link       127.0.0.1    331
===========================================================================`
	if gw := parseWindowsDefaultGateway(sample); gw != "192.168.1.1" {
		t.Fatalf("expected 192.168.1.1, got %q", gw)
	}
}
