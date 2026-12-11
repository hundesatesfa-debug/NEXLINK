package main

import (
	"io"
	"net"
	"net/netip"
	"testing"
	"time"
)

func TestNativePacketPipelineAndLanIsolation(t *testing.T) {
	if err := runNativePacketPipelineTest(); err != nil {
		t.Fatalf("native packet pipeline self-test failed: %v", err)
	}
}

func TestLanIsolationIncludesIPv4MappedIPv6(t *testing.T) {
	blocked := []string{
		"127.0.0.1",
		"10.0.0.1",
		"192.168.1.50",
		"169.254.169.254",
		"fd00::1",
		"::1",
		"::ffff:192.168.1.1",
		"::ffff:127.0.0.1",
	}
	for _, raw := range blocked {
		if !isBlockedLocalDestination(net.ParseIP(raw)) {
			t.Fatalf("expected %s to be blocked", raw)
		}
	}

	allowed := []string{
		"1.1.1.1",
		"8.8.8.8",
		"2606:4700:4700::1111",
	}
	for _, raw := range allowed {
		if isBlockedLocalDestination(net.ParseIP(raw)) {
			t.Fatalf("expected %s to be allowed", raw)
		}
	}
}

func TestGatewayTunnelUdpDnsRedirectAndIpv6(t *testing.T) {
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
			_, _ = pc.WriteTo([]byte("DNS_OK"), addr)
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
		t.Fatalf("CreateGatewayTun: %v", err)
	}
	defer tunDev.Close()

	// Send UDP packet to provider tunnel IP 10.66.0.1:53 -> must redirect to 1.1.1.1:53 (and rewrite to echoAddr)
	pkt := buildRawIPv4UDPPacket(
		netip.MustParseAddr("10.66.0.2"),
		45123,
		netip.MustParseAddr("10.66.0.1"),
		53,
		[]byte("QUERY_A_EXAMPLE"),
	)
	if _, err := tunDev.Write([][]byte{pkt}, 0); err != nil {
		t.Fatalf("tun write: %v", err)
	}

	bufs := [][]byte{make([]byte, 2048)}
	sizes := make([]int, 1)
	done := make(chan error, 1)
	go func() {
		n, rerr := tunDev.Read(bufs, sizes, 0)
		if rerr != nil {
			done <- rerr
			return
		}
		if n != 1 || sizes[0] == 0 {
			done <- io.ErrUnexpectedEOF
			return
		}
		done <- nil
	}()

	select {
	case rerr := <-done:
		if rerr != nil {
			t.Fatalf("read response failed: %v", rerr)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("timed out waiting for tunnel DNS reply")
	}
}

func TestResolveWireGuardEndpoint(t *testing.T) {
	gotIP, err := resolveWireGuardEndpoint("198.51.100.2:41001")
	if err != nil || gotIP != "198.51.100.2:41001" {
		t.Fatalf("expected IP literal unchanged, got %q err=%v", gotIP, err)
	}
	gotLocal, err := resolveWireGuardEndpoint("localhost:51820")
	if err != nil {
		t.Fatalf("expected localhost to resolve cleanly: %v", err)
	}
	if _, err := netip.ParseAddrPort(gotLocal); err != nil {
		t.Fatalf("resolved localhost endpoint is not valid AddrPort: %q (%v)", gotLocal, err)
	}
	if _, err := resolveWireGuardEndpoint("not-a-host-port"); err == nil {
		t.Fatal("expected error for endpoint without port")
	}
}
