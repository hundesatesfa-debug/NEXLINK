package main

import (
	"bytes"
	"fmt"
	"net"
	"net/netip"
	"strings"
	"sync"
	"time"

	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/checksum"
	"gvisor.dev/gvisor/pkg/tcpip/header"
)

var (
	gwMu     sync.Mutex
	gwTun    *GatewayTun
	gwDev    *device.Device
	gwStats  = &TrafficStats{}
	gwActive bool
)

func main() {}

func resolveWireGuardEndpoint(endpoint string) (string, error) {
	trimmed := strings.TrimSpace(endpoint)
	if trimmed == "" {
		return "", nil
	}
	if _, err := netip.ParseAddrPort(trimmed); err == nil {
		return trimmed, nil
	}
	host, port, err := net.SplitHostPort(trimmed)
	if err != nil {
		return "", fmt.Errorf("invalid endpoint %q: %w", trimmed, err)
	}
	ips, err := net.LookupIP(host)
	if err != nil || len(ips) == 0 {
		return "", fmt.Errorf("cannot resolve WireGuard endpoint host %q: %v", host, err)
	}
	var chosen net.IP
	for _, ip := range ips {
		if v4 := ip.To4(); v4 != nil {
			chosen = v4
			break
		}
	}
	if chosen == nil {
		chosen = ips[0]
	}
	return net.JoinHostPort(chosen.String(), port), nil
}

func startGatewayGo(privHex, peerPubHex, endpoint string, listenPort int, allowedIPs, localV4Str, localV6Str string) error {
	if allowedIPs == "" {
		allowedIPs = "10.66.0.2/32"
	}
	if localV4Str == "" {
		localV4Str = "10.66.0.1"
	}
	if localV6Str == "" {
		localV6Str = "fd66::1"
	}

	v4Addr, err := netip.ParseAddr(localV4Str)
	if err != nil {
		return fmt.Errorf("invalid local IPv4: %v", err)
	}
	v6Addr, err := netip.ParseAddr(localV6Str)
	if err != nil {
		v6Addr = netip.Addr{}
	}

	resolvedEndpoint, err := resolveWireGuardEndpoint(endpoint)
	if err != nil {
		return err
	}

	gwMu.Lock()
	defer gwMu.Unlock()

	stopLocked()
	gwStats.RxBytes.Store(0)
	gwStats.TxBytes.Store(0)

	tunDev, err := CreateGatewayTun(v4Addr, v6Addr, 1280, gwStats, nil)
	if err != nil {
		return fmt.Errorf("CreateGatewayTun failed: %v", err)
	}

	wgDev := device.NewDevice(tunDev, conn.NewDefaultBind(), device.NewLogger(device.LogLevelError, "[NEXLINK-WG] "))
	var cfgBuilder strings.Builder
	cfgBuilder.WriteString(fmt.Sprintf("private_key=%s\nlisten_port=%d\n", privHex, listenPort))
	if peerPubHex != "" {
		cfgBuilder.WriteString(fmt.Sprintf("public_key=%s\n", peerPubHex))
		for _, cidr := range strings.Split(allowedIPs, ",") {
			trimmed := strings.TrimSpace(cidr)
			if trimmed != "" {
				cfgBuilder.WriteString(fmt.Sprintf("allowed_ip=%s\n", trimmed))
			}
		}
		cfgBuilder.WriteString("persistent_keepalive_interval=15\n")
		if resolvedEndpoint != "" {
			cfgBuilder.WriteString(fmt.Sprintf("endpoint=%s\n", resolvedEndpoint))
		}
	}

	if err := wgDev.IpcSet(cfgBuilder.String()); err != nil {
		wgDev.Close()
		_ = tunDev.Close()
		return fmt.Errorf("WireGuard IpcSet failed: %v", err)
	}
	if err := wgDev.Up(); err != nil {
		wgDev.Close()
		_ = tunDev.Close()
		return fmt.Errorf("WireGuard Up failed: %v", err)
	}

	gwTun = tunDev
	gwDev = wgDev
	gwActive = true
	return nil
}

func updatePeerGo(peerPubHex, endpoint, allowedIPs string) error {
	if allowedIPs == "" {
		allowedIPs = "10.66.0.2/32"
	}
	resolvedEndpoint, err := resolveWireGuardEndpoint(endpoint)
	if err != nil {
		return err
	}
	gwMu.Lock()
	defer gwMu.Unlock()
	if !gwActive || gwDev == nil {
		return fmt.Errorf("gateway is not active")
	}

	var cfg strings.Builder
	if peerPubHex != "" {
		cfg.WriteString(fmt.Sprintf("public_key=%s\n", peerPubHex))
		for _, cidr := range strings.Split(allowedIPs, ",") {
			trimmed := strings.TrimSpace(cidr)
			if trimmed != "" {
				cfg.WriteString(fmt.Sprintf("allowed_ip=%s\n", trimmed))
			}
		}
		cfg.WriteString("persistent_keepalive_interval=15\n")
		if resolvedEndpoint != "" {
			cfg.WriteString(fmt.Sprintf("endpoint=%s\n", resolvedEndpoint))
		}
	}
	if err := wgDev.IpcSet(cfg.String()); err != nil {
		return fmt.Errorf("WireGuard peer update failed: %v", err)
	}
	return nil
}

func removePeerGo(peerPubHex string) error {
	gwMu.Lock()
	defer gwMu.Unlock()
	if !gwActive || gwDev == nil {
		return nil
	}
	if strings.TrimSpace(peerPubHex) == "" {
		return nil
	}
	cfg := fmt.Sprintf("public_key=%s\nremove=true\n", strings.TrimSpace(peerPubHex))
	if err := gwDev.IpcSet(cfg); err != nil {
		return fmt.Errorf("WireGuard peer remove failed: %v", err)
	}
	return nil
}

func stopLocked() {
	if gwDev != nil {
		gwDev.Close()
		gwDev = nil
	}
	if gwTun != nil {
		_ = gwTun.Close()
		gwTun = nil
	}
	gwActive = false
}

// runNativePacketPipelineTest exercises CreateGatewayTun + gVisor UDP forwarding + LAN block
// inside Android's native library without requiring external internet access.
func runNativePacketPipelineTest() error {
	if !isBlockedLocalDestination(net.ParseIP("192.168.1.1")) {
		return fmt.Errorf("RFC1918 IPv4 address was not blocked")
	}
	if !isBlockedLocalDestination(net.ParseIP("fd00::1")) {
		return fmt.Errorf("IPv6 ULA address was not blocked")
	}
	if isBlockedLocalDestination(net.ParseIP("1.1.1.1")) {
		return fmt.Errorf("public IPv4 address was wrongly blocked")
	}

	pc, err := net.ListenPacket("udp4", "127.0.0.1:0")
	if err != nil {
		return fmt.Errorf("listen udp4: %w", err)
	}
	defer pc.Close()

	echoAddr := pc.LocalAddr().(*net.UDPAddr)
	go func() {
		buf := make([]byte, 512)
		n, addr, rerr := pc.ReadFrom(buf)
		if rerr == nil && n > 0 {
			_, _ = pc.WriteTo([]byte("NEXLINK_PONG"), addr)
		}
	}()

	stats := &TrafficStats{}
	publicTestIP := netip.MustParseAddr("203.0.113.53")
	rewrite := func(dstIP net.IP, dstPort uint16) (net.IP, uint16, bool) {
		if dstIP.Equal(net.ParseIP("203.0.113.53")) {
			return net.ParseIP("127.0.0.1"), uint16(echoAddr.Port), true
		}
		return dstIP, dstPort, false
	}

	tunDev, err := CreateGatewayTun(netip.MustParseAddr("10.66.0.1"), netip.MustParseAddr("fd66::1"), 1280, stats, rewrite)
	if err != nil {
		return err
	}
	defer tunDev.Close()

	payload := []byte("NEXLINK_PING")
	pkt := buildRawIPv4UDPPacket(
		netip.MustParseAddr("10.66.0.2"),
		40000,
		publicTestIP,
		uint16(echoAddr.Port),
		payload,
	)

	if _, err := tunDev.Write([][]byte{pkt}, 0); err != nil {
		return fmt.Errorf("tun write: %w", err)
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
		if n != 1 || !bytes.Contains(bufs[0][:sizes[0]], []byte("NEXLINK_PONG")) {
			readDone <- fmt.Errorf("unexpected response packet len=%d", sizes[0])
			return
		}
		readDone <- nil
	}()

	select {
	case rerr := <-readDone:
		if rerr != nil {
			return rerr
		}
	case <-time.After(3 * time.Second):
		return fmt.Errorf("timed out waiting for gVisor UDP reply packet")
	}

	if stats.RxBytes.Load() == 0 || stats.TxBytes.Load() == 0 {
		return fmt.Errorf("traffic counters did not increment (rx=%d, tx=%d)", stats.RxBytes.Load(), stats.TxBytes.Load())
	}
	return nil
}

func buildRawIPv4UDPPacket(srcIP netip.Addr, srcPort uint16, dstIP netip.Addr, dstPort uint16, payload []byte) []byte {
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
