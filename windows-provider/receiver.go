package main

import (
	"encoding/binary"
	"fmt"
	"io"
	"log"
	"net"
	"os/exec"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/gorilla/websocket"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun"
)

// RunReceiverMode connects to a remote Provider (either Windows WireGuard L3 or Android Userspace Proxy)
// allowing any Windows machine to switch roles and act as an Internet Receiver.
func RunReceiverMode(serverWSBase, sessionCode, deviceName string, wgPort int) {
	keys, err := generateWireGuardKeys()
	if err != nil {
		log.Fatalf("Failed to generate WireGuard keys: %v", err)
	}

	stunEndpoint, stunErr := DiscoverStunEndpoint("stun.l.google.com:19302", wgPort)
	if stunErr != nil {
		log.Printf("STUN discovery warning (relay fallback remains available): %v", stunErr)
	}

	clientID := fmt.Sprintf("win-recv-%d", time.Now().UnixNano())
	wsEndpoint := strings.TrimRight(serverWSBase, "/") + "/ws/signal/" + clientID
	wsConn, _, err := websocket.DefaultDialer.Dial(wsEndpoint, nil)
	if err != nil {
		log.Fatalf("Signaling WebSocket connection failed: %v", err)
	}
	defer wsConn.Close()

	go func() {
		ticker := time.NewTicker(15 * time.Second)
		defer ticker.Stop()
		for range ticker.C {
			_ = wsConn.WriteJSON(map[string]string{"type": "heartbeat"})
		}
	}()

	req := map[string]any{
		"type":              "request_access",
		"session_code":      strings.ToUpper(strings.TrimSpace(sessionCode)),
		"receiver_name":     deviceName,
		"receiver_platform": "windows",
		"wg_pubkey":         keys.PublicB64,
		"stun_endpoint":     stunEndpoint,
	}
	if err := wsConn.WriteJSON(req); err != nil {
		log.Fatalf("Failed sending request_access: %v", err)
	}
	log.Printf("Requested access to session %s. Waiting for provider approval...", sessionCode)

	for {
		var msg map[string]any
		if err := wsConn.ReadJSON(&msg); err != nil {
			log.Fatalf("Signaling closed: %v", err)
		}

		switch msg["type"] {
		case "request_pending":
			log.Printf("Request queued on provider %v...", msg["provider_name"])

		case "access_rejected":
			log.Fatalf("Access rejected: %v", msg["reason"])

		case "access_approved":
			mode, _ := msg["forwarding_mode"].(string)
			token, _ := msg["session_token"].(string)
			code, _ := msg["session_code"].(string)
			if mode == "userspace_proxy" {
				log.Printf("Provider %v approved in Userspace Proxy mode (Android Provider).", msg["provider_name"])
				runWindowsSocks5Tunnel(serverWSBase, code, token)
				return
			}

			// Full L3 WireGuard tunnel via Wintun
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
			startWindowsWintunReceiver(keys.PrivateHex, peerPubHex, endpoint, wgPort)
			return
		}
	}
}

func startWindowsWintunReceiver(privHex, peerPubHex, endpoint string, wgPort int) {
	ifName := "NexlinkRecv"
	tunDev, err := tun.CreateTUN(ifName, 1280)
	if err != nil {
		log.Fatalf("Failed creating Windows Wintun adapter (ensure wintun.dll is beside nexlink-gateway.exe and run as Administrator): %v", err)
	}
	defer tunDev.Close()

	wgDev := device.NewDevice(tunDev, conn.NewDefaultBind(), device.NewLogger(device.LogLevelError, "[WG-RECV] "))
	defer wgDev.Close()

	cfg := fmt.Sprintf(
		"private_key=%s\nlisten_port=%d\npublic_key=%s\nendpoint=%s\nallowed_ip=0.0.0.0/0\npersistent_keepalive_interval=15\n",
		privHex, wgPort, peerPubHex, endpoint,
	)
	if err := wgDev.IpcSet(cfg); err != nil {
		log.Fatalf("Failed configuring WireGuard receiver: %v", err)
	}
	if err := wgDev.Up(); err != nil {
		log.Fatalf("Failed bringing WireGuard receiver up: %v", err)
	}

	if runtime.GOOS == "windows" {
		_ = exec.Command("netsh", "interface", "ip", "set", "address", ifName, "static", "10.66.0.2", "255.255.255.0").Run()
		_ = exec.Command("netsh", "interface", "ip", "set", "dns", ifName, "static", "1.1.1.1").Run()
		_ = exec.Command("route", "add", "0.0.0.0", "mask", "0.0.0.0", "10.66.0.1", "metric", "5").Run()
	}

	log.Printf("NEXLINK Windows WireGuard Receiver CONNECTED via %s (Tunnel IP 10.66.0.2)", endpoint)
	select {}
}

// runWindowsSocks5Tunnel bridges local Windows SOCKS5 127.0.0.1:10808 to the Android Provider
// via the authenticated backend binary relay /ws/tunnel/{code}/receiver.
func runWindowsSocks5Tunnel(serverWSBase, sessionCode, token string) {
	tunnelURL := fmt.Sprintf("%s/ws/tunnel/%s/receiver?token=%s", strings.TrimRight(serverWSBase, "/"), sessionCode, token)
	ws, _, err := websocket.DefaultDialer.Dial(tunnelURL, nil)
	if err != nil {
		log.Fatalf("Failed opening userspace tunnel stream: %v", err)
	}
	defer ws.Close()

	ln, err := net.Listen("tcp", "127.0.0.1:10808")
	if err != nil {
		log.Fatalf("Failed binding local SOCKS5 proxy 127.0.0.1:10808: %v", err)
	}
	defer ln.Close()

	log.Println("====================================================")
	log.Println("  NEXLINK USERSPACE PROXY RECEIVER ACTIVE")
	log.Println("  Local SOCKS5 Proxy: 127.0.0.1:10808")
	log.Println("  Configure browser/curl: --socks5-hostname 127.0.0.1:10808")
	log.Println("  Note: Full-device L3 routing requires WireGuard provider.")
	log.Println("====================================================")

	var wsWriteMu sync.Mutex
	sendFrame := func(frame []byte) error {
		wsWriteMu.Lock()
		defer wsWriteMu.Unlock()
		return ws.WriteMessage(websocket.BinaryMessage, frame)
	}

	var nextID atomic.Uint32
	var streams sync.Map // uint32 -> net.Conn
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
	_, _ = c.Write([]byte{0x05, 0x00}) // NO AUTH

	hdr := make([]byte, 4)
	if _, err := io.ReadFull(c, hdr); err != nil || hdr[0] != 0x05 || hdr[1] != 0x01 { // CONNECT only
		return
	}

	var host string
	switch hdr[3] {
	case 0x01: // IPv4
		ipBytes := make([]byte, 4)
		if _, err := io.ReadFull(c, ipBytes); err != nil {
			return
		}
		host = net.IP(ipBytes).String()
	case 0x03: // Domain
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
		nr, err := c.Read(readBuf)
		if nr > 0 {
			dataFrame := make([]byte, 5+nr)
			dataFrame[0] = 0x04
			binary.BigEndian.PutUint32(dataFrame[1:5], id)
			copy(dataFrame[5:], readBuf[:nr])
			if sendFrame(dataFrame) != nil {
				break
			}
		}
		if err != nil {
			break
		}
	}

	closeFrame := make([]byte, 5)
	closeFrame[0] = 0x05
	binary.BigEndian.PutUint32(closeFrame[1:5], id)
	_ = sendFrame(closeFrame)
	if err != io.EOF {
		_ = c.Close()
	}
}
