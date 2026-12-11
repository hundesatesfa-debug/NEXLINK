package main

import (
	"context"
	"encoding/binary"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"os/exec"
	"os/signal"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/gorilla/websocket"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun"
)

// RunReceiverMode connects CLI to a remote Provider (Windows or Android WireGuard L3, or Userspace Proxy fallback)
// with STUN discovery, dual-stack Wintun routing, Ctrl+C teardown, and transient reconnect resume_session support.
func RunReceiverMode(serverRawURL, sessionInput, deviceName string, wgPort int) {
	code, overrideServer, ok := parseJoinPayload(sessionInput)
	if !ok {
		log.Fatalf("Invalid session code or join URI: %q", sessionInput)
	}
	if overrideServer != "" {
		serverRawURL = overrideServer
	}
	serverWSBase := normalizeSignalWSUrl(serverRawURL)
	if serverWSBase == "" {
		log.Fatalf("Valid -server URL is required")
	}

	keys, err := generateWireGuardKeys()
	if err != nil {
		log.Fatalf("Failed to generate WireGuard keys: %v", err)
	}

	uplink := detectActiveWindowsUplink()
	log.Printf("Detected local uplink: %s (%s, ipv6=%v)", uplink.ConnectionType, uplink.InterfaceName, uplink.SupportsIPv6)

	stunEndpoint, stunErr := DiscoverStunEndpoint("stun.l.google.com:19302", wgPort)
	if stunErr != nil {
		log.Printf("STUN discovery warning (relay fallback remains available): %v", stunErr)
	}

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	var wsMu sync.Mutex
	var wsConn *websocket.Conn
	sendJSON := func(v any) error {
		wsMu.Lock()
		defer wsMu.Unlock()
		if wsConn == nil {
			return fmt.Errorf("signaling socket not connected")
		}
		return wsConn.WriteJSON(v)
	}

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
	go func() {
		<-sigCh
		log.Println("Disconnecting receiver cleanly...")
		_ = sendJSON(map[string]string{"type": "disconnect_session"})
		cancel()
		wsMu.Lock()
		if wsConn != nil {
			_ = wsConn.Close()
		}
		wsMu.Unlock()
	}()

	var reconnectSecret string
	var tunnelCancel context.CancelFunc
	var tunnelRunning atomic.Bool
	clientID := fmt.Sprintf("win-recv-%d", time.Now().UnixNano())

	for {
		if ctx.Err() != nil {
			return
		}
		wsEndpoint := strings.TrimRight(serverWSBase, "/") + "/ws/signal/" + clientID
		c, _, dialErr := websocket.DefaultDialer.DialContext(ctx, wsEndpoint, nil)
		if dialErr != nil {
			if ctx.Err() != nil {
				return
			}
			if reconnectSecret == "" {
				log.Fatalf("Signaling WebSocket connection failed: %v", dialErr)
			}
			log.Printf("Signaling reconnect failed (%v); retrying in 2s...", dialErr)
			time.Sleep(2 * time.Second)
			continue
		}

		wsMu.Lock()
		wsConn = c
		wsMu.Unlock()

		hbDone := make(chan struct{})
		go func(activeConn *websocket.Conn) {
			ticker := time.NewTicker(15 * time.Second)
			defer ticker.Stop()
			for {
				select {
				case <-hbDone:
					return
				case <-ctx.Done():
					return
				case <-ticker.C:
					wsMu.Lock()
					if wsConn == activeConn {
						_ = activeConn.WriteJSON(map[string]string{"type": "heartbeat"})
					}
					wsMu.Unlock()
				}
			}
		}(c)

		if reconnectSecret != "" {
			_ = sendJSON(map[string]any{
				"type":             "resume_session",
				"session_code":     code,
				"role":             "receiver",
				"reconnect_secret": reconnectSecret,
			})
		} else {
			req := map[string]any{
				"type":              "request_access",
				"session_code":      code,
				"receiver_name":     deviceName,
				"receiver_platform": "windows",
				"wg_pubkey":         keys.PublicB64,
				"stun_endpoint":     stunEndpoint,
			}
			if err := sendJSON(req); err != nil {
				log.Fatalf("Failed sending request_access: %v", err)
			}
			log.Printf("Requested access to session %s. Waiting for provider approval...", code)
		}

		droppedUnexpectedly := false
		for ctx.Err() == nil {
			var msg map[string]any
			if err := c.ReadJSON(&msg); err != nil {
				droppedUnexpectedly = ctx.Err() == nil
				break
			}

			switch msg["type"] {
			case "request_pending":
				if sec, ok := msg["reconnect_secret"].(string); ok && sec != "" {
					reconnectSecret = sec
				}
				log.Printf("Request queued on provider %v...", msg["provider_name"])

			case "session_resumed":
				log.Printf("Resumed receiver session %s cleanly", code)

			case "access_rejected":
				log.Fatalf("Access rejected: %v", msg["reason"])

			case "error":
				log.Fatalf("Signaling error: %v", msg["message"])

			case "peer_disconnected":
				log.Printf("Session ended: %v", msg["reason"])
				if tunnelCancel != nil {
					tunnelCancel()
				}
				cancel()
				close(hbDone)
				_ = c.Close()
				return

			case "access_approved":
				if sec, ok := msg["reconnect_secret"].(string); ok && sec != "" {
					reconnectSecret = sec
				}
				if tunnelRunning.Load() {
					continue
				}
				mode, _ := msg["forwarding_mode"].(string)
				token, _ := msg["session_token"].(string)
				sessCode, _ := msg["session_code"].(string)
				supportsIPv6, _ := msg["supports_ipv6"].(bool)
				assignedV4, _ := msg["assigned_tunnel_ip"].(string)
				if assignedV4 == "" {
					assignedV4 = "10.66.0.2/32"
				}
				assignedV6, _ := msg["assigned_tunnel_ipv6"].(string)

				var tCtx context.Context
				tCtx, tunnelCancel = context.WithCancel(ctx)
				tunnelRunning.Store(true)

				if mode == "userspace_proxy" {
					log.Printf("Provider %v approved in Userspace Proxy mode.", msg["provider_name"])
					go func() {
						defer tunnelRunning.Store(false)
						runWindowsSocks5TunnelCtx(tCtx, serverWSBase, sessCode, token)
					}()
					continue
				}

				peerPubB64, _ := msg["provider_wg_pubkey"].(string)
				peerPubHex, err := base64KeyToHex(peerPubB64)
				if err != nil {
					log.Fatalf("Invalid provider public key: %v", err)
				}
				relayEp, _ := msg["relay_endpoint"].(string)
				directEp, _ := msg["provider_direct_endpoint"].(string)
				endpoint := relayEp
				if endpoint == "" {
					endpoint = directEp
				}

				go func() {
					defer tunnelRunning.Store(false)
					if err := startWindowsWintunReceiverCtx(tCtx, keys.PrivateHex, peerPubHex, endpoint, wgPort, assignedV4, assignedV6, supportsIPv6, nil, serverWSBase); err != nil {
						log.Printf("WireGuard Wintun receiver error: %v", err)
						cancel()
					}
				}()
			}
		}

		close(hbDone)
		_ = c.Close()
		if !droppedUnexpectedly || reconnectSecret == "" {
			return
		}
		log.Println("Signaling connection interrupted; attempting automatic session resume...")
		time.Sleep(2 * time.Second)
	}
}

func startWindowsWintunReceiverCtx(
	ctx context.Context,
	privHex string,
	peerPubHex string,
	endpoint string,
	wgPort int,
	assignedIPv4CIDR string,
	assignedIPv6CIDR string,
	supportsIPv6 bool,
	stats *TrafficStats,
	signalingServerURL string,
) error {
	if runtime.GOOS == "windows" {
		if _, err := ensureWintunDll(); err != nil {
			log.Printf("Wintun check warning: %v", err)
		}
	}

	resolvedEndpoint, err := resolveWireGuardEndpoint(endpoint)
	if err != nil {
		return fmt.Errorf("failed resolving WireGuard endpoint %q: %w", endpoint, err)
	}

	ifName := "NexlinkRecv"
	tunDev, err := tun.CreateTUN(ifName, 1280)
	if err != nil {
		return fmt.Errorf("failed creating Wintun adapter (run as Administrator with wintun.dll beside exe): %w", err)
	}
	defer tunDev.Close()

	wgDev := device.NewDevice(tunDev, conn.NewDefaultBind(), device.NewLogger(device.LogLevelError, "[WG-RECV] "))
	defer wgDev.Close()

	allowedIPs := "allowed_ip=0.0.0.0/0\n"
	if supportsIPv6 && assignedIPv6CIDR != "" {
		allowedIPs += "allowed_ip=::/0\n"
	}

	cfg := fmt.Sprintf(
		"private_key=%s\nlisten_port=%d\npublic_key=%s\nendpoint=%s\n%spersistent_keepalive_interval=15\n",
		privHex, wgPort, peerPubHex, resolvedEndpoint, allowedIPs,
	)
	if err := wgDev.IpcSet(cfg); err != nil {
		return fmt.Errorf("WireGuard receiver config failed: %w", err)
	}
	if err := wgDev.Up(); err != nil {
		return fmt.Errorf("WireGuard receiver up failed: %w", err)
	}

	ip4Only := strings.Split(assignedIPv4CIDR, "/")[0]
	if ip4Only == "" {
		ip4Only = "10.66.0.2"
	}
	ip6Only := strings.Split(assignedIPv6CIDR, "/")[0]

	if runtime.GOOS == "windows" {
		physGateway := detectWindowsDefaultGateway()
		var bypassIPs []string
		addBypass := func(ipStr string) {
			if ipStr == "" || ipStr == "127.0.0.1" {
				return
			}
			for _, existing := range bypassIPs {
				if existing == ipStr {
					return
				}
			}
			bypassIPs = append(bypassIPs, ipStr)
		}
		if host, _, serr := net.SplitHostPort(resolvedEndpoint); serr == nil {
			addBypass(resolveHostIPv4(host))
		}
		if sigHost := extractURLHost(signalingServerURL); sigHost != "" {
			addBypass(resolveHostIPv4(sigHost))
		}
		if physGateway != "" {
			for _, ipStr := range bypassIPs {
				_ = exec.Command("route", "add", ipStr, "mask", "255.255.255.255", physGateway, "metric", "1").Run()
			}
		}

		_ = exec.Command("netsh", "interface", "ip", "set", "address", ifName, "static", ip4Only, "255.255.255.0").Run()
		_ = exec.Command("netsh", "interface", "ip", "set", "dns", ifName, "static", "1.1.1.1").Run()
		// Split-default 0.0.0.0/1 + 128.0.0.0/1 overrides default 0.0.0.0/0 cleanly alongside /32 host bypass routes.
		_ = exec.Command("route", "add", "0.0.0.0", "mask", "128.0.0.0", "10.66.0.1", "metric", "5").Run()
		_ = exec.Command("route", "add", "128.0.0.0", "mask", "128.0.0.0", "10.66.0.1", "metric", "5").Run()
		if supportsIPv6 && ip6Only != "" {
			_ = exec.Command("netsh", "interface", "ipv6", "set", "address", ifName, ip6Only+"/64").Run()
			_ = exec.Command("netsh", "interface", "ipv6", "set", "dnsservers", ifName, "static", "2606:4700:4700::1111", "primary").Run()
			_ = exec.Command("netsh", "interface", "ipv6", "add", "route", "::/1", ifName, "fd66::1", "metric=5").Run()
			_ = exec.Command("netsh", "interface", "ipv6", "add", "route", "8000::/1", ifName, "fd66::1", "metric=5").Run()
		}
		defer func() {
			_ = exec.Command("route", "delete", "0.0.0.0", "mask", "128.0.0.0", "10.66.0.1").Run()
			_ = exec.Command("route", "delete", "128.0.0.0", "mask", "128.0.0.0", "10.66.0.1").Run()
			if supportsIPv6 && ip6Only != "" {
				_ = exec.Command("netsh", "interface", "ipv6", "delete", "route", "::/1", ifName, "fd66::1").Run()
				_ = exec.Command("netsh", "interface", "ipv6", "delete", "route", "8000::/1", ifName, "fd66::1").Run()
			}
			for _, ipStr := range bypassIPs {
				_ = exec.Command("route", "delete", ipStr).Run()
			}
		}()
	}

	log.Printf("NEXLINK Windows WireGuard Receiver CONNECTED via %s (Tunnel IP %s, IPv6=%v)", resolvedEndpoint, ip4Only, supportsIPv6)
	if stats != nil {
		go pollWgDeviceStats(ctx, wgDev, stats)
	}

	<-ctx.Done()
	return nil
}

func pollWgDeviceStats(ctx context.Context, wgDev *device.Device, stats *TrafficStats) {
	ticker := time.NewTicker(1 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			uapi, err := wgDev.IpcGet()
			if err != nil {
				continue
			}
			var rxSum, txSum uint64
			for _, line := range strings.Split(uapi, "\n") {
				if strings.HasPrefix(line, "rx_bytes=") {
					var v uint64
					_, _ = fmt.Sscanf(line, "rx_bytes=%d", &v)
					rxSum += v
				} else if strings.HasPrefix(line, "tx_bytes=") {
					var v uint64
					_, _ = fmt.Sscanf(line, "tx_bytes=%d", &v)
					txSum += v
				}
			}
			stats.RxBytes.Store(rxSum)
			stats.TxBytes.Store(txSum)
		}
	}
}

// runWindowsSocks5TunnelCtx bridges local Windows SOCKS5 127.0.0.1:10808 to the remote Provider
// via the authenticated backend binary relay /ws/tunnel/{code}/receiver.
func runWindowsSocks5TunnelCtx(ctx context.Context, serverWSBase, sessionCode, token string) {
	tunnelURL := fmt.Sprintf("%s/ws/tunnel/%s/receiver?token=%s", strings.TrimRight(serverWSBase, "/"), sessionCode, token)
	ws, _, err := websocket.DefaultDialer.DialContext(ctx, tunnelURL, nil)
	if err != nil {
		log.Printf("Failed opening userspace tunnel stream: %v", err)
		return
	}
	defer ws.Close()

	ln, err := net.Listen("tcp", "127.0.0.1:10808")
	if err != nil {
		log.Printf("Failed binding local SOCKS5 proxy 127.0.0.1:10808: %v", err)
		return
	}
	defer ln.Close()

	go func() {
		<-ctx.Done()
		_ = ln.Close()
		_ = ws.Close()
	}()

	log.Println("====================================================")
	log.Println("  NEXLINK USERSPACE PROXY RECEIVER ACTIVE")
	log.Println("  Local SOCKS5 Proxy: 127.0.0.1:10808")
	log.Println("  Configure browser/curl: --socks5-hostname 127.0.0.1:10808")
	log.Println("====================================================")

	var wsWriteMu sync.Mutex
	sendFrame := func(frame []byte) error {
		wsWriteMu.Lock()
		defer wsWriteMu.Unlock()
		return ws.WriteMessage(websocket.BinaryMessage, frame)
	}

	var nextID atomic.Uint32
	var streams sync.Map     // uint32 -> net.Conn
	var openWaiters sync.Map // uint32 -> chan string

	go func() {
		for {
			_, frame, err := ws.ReadMessage()
			if err != nil || len(frame) < 5 {
				return
			}
			msgType := frame[0]
			id := binary.BigEndian.Uint32(frame[1:5])
			payload := frame[5:]

			switch msgType {
			case 0x02: // OPEN_TCP_OK
				if ch, ok := openWaiters.Load(id); ok {
					select {
					case ch.(chan string) <- "":
					default:
					}
				}
			case 0x03: // OPEN_TCP_ERR
				if ch, ok := openWaiters.Load(id); ok {
					select {
					case ch.(chan string) <- string(payload):
					default:
					}
				}
			case 0x04: // DATA_TCP
				if c, ok := streams.Load(id); ok {
					_, _ = c.(net.Conn).Write(payload)
				}
			case 0x05: // CLOSE_TCP
				if c, ok := streams.LoadAndDelete(id); ok {
					_ = c.(net.Conn).Close()
				}
			}
		}
	}()

	for {
		client, err := ln.Accept()
		if err != nil {
			return
		}
		go handleLocalSocks5(client, &nextID, &streams, &openWaiters, sendFrame)
	}
}

func handleLocalSocks5(
	c net.Conn,
	nextID *atomic.Uint32,
	streams *sync.Map,
	openWaiters *sync.Map,
	sendFrame func([]byte) error,
) {
	defer c.Close()
	greet := make([]byte, 2)
	if _, err := io.ReadFull(c, greet); err != nil || greet[0] != 0x05 || greet[1] == 0 {
		return
	}
	methods := make([]byte, int(greet[1]))
	if _, err := io.ReadFull(c, methods); err != nil {
		return
	}
	_, _ = c.Write([]byte{0x05, 0x00})

	hdr := make([]byte, 4)
	if _, err := io.ReadFull(c, hdr); err != nil || hdr[0] != 0x05 || hdr[1] != 0x01 {
		return
	}

	var host string
	switch hdr[3] {
	case 0x01:
		ipBytes := make([]byte, 4)
		if _, err := io.ReadFull(c, ipBytes); err != nil {
			return
		}
		host = net.IP(ipBytes).String()
	case 0x03:
		lenBuf := make([]byte, 1)
		if _, err := io.ReadFull(c, lenBuf); err != nil || lenBuf[0] == 0 {
			return
		}
		domainBytes := make([]byte, int(lenBuf[0]))
		if _, err := io.ReadFull(c, domainBytes); err != nil {
			return
		}
		host = string(domainBytes)
	default:
		_, _ = c.Write([]byte{0x05, 0x08, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}
	portBuf := make([]byte, 2)
	if _, err := io.ReadFull(c, portBuf); err != nil {
		return
	}
	port := binary.BigEndian.Uint16(portBuf)

	id := nextID.Add(1)
	waitCh := make(chan string, 1)
	openWaiters.Store(id, waitCh)
	defer openWaiters.Delete(id)

	hostBytes := []byte(host)
	openFrame := make([]byte, 9+len(hostBytes))
	openFrame[0] = 0x01
	binary.BigEndian.PutUint32(openFrame[1:5], id)
	binary.BigEndian.PutUint16(openFrame[5:7], port)
	binary.BigEndian.PutUint16(openFrame[7:9], uint16(len(hostBytes)))
	copy(openFrame[9:], hostBytes)

	if err := sendFrame(openFrame); err != nil {
		return
	}

	select {
	case errMsg := <-waitCh:
		if errMsg != "" {
			_, _ = c.Write([]byte{0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
			return
		}
	case <-time.After(10 * time.Second):
		_, _ = c.Write([]byte{0x05, 0x04, 0x00, 0x01, 0, 0, 0, 0, 0, 0})
		return
	}

	streams.Store(id, c)
	defer streams.Delete(id)
	_, _ = c.Write([]byte{0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0})

	readBuf := make([]byte, 16384)
	for {
		nr, rerr := c.Read(readBuf)
		if nr > 0 {
			dataFrame := make([]byte, 5+nr)
			dataFrame[0] = 0x04
			binary.BigEndian.PutUint32(dataFrame[1:5], id)
			copy(dataFrame[5:], readBuf[:nr])
			if sendFrame(dataFrame) != nil {
				break
			}
		}
		if rerr != nil {
			break
		}
	}

	closeFrame := make([]byte, 5)
	closeFrame[0] = 0x05
	binary.BigEndian.PutUint32(closeFrame[1:5], id)
	_ = sendFrame(closeFrame)
	_ = c.Close()
}
