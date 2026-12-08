package main

import (
	"bufio"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"log"
	"net/netip"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/gorilla/websocket"
	"golang.org/x/crypto/curve25519"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
)

type wgKeyPair struct {
	PrivateHex string
	PublicB64  string
}

func generateWireGuardKeys() (wgKeyPair, error) {
	var priv [32]byte
	if _, err := rand.Read(priv[:]); err != nil {
		return wgKeyPair{}, err
	}
	priv[0] &= 248
	priv[31] &= 127
	priv[31] |= 64

	var pub [32]byte
	curve25519.ScalarBaseMult(&pub, &priv)

	return wgKeyPair{
		PrivateHex: hex.EncodeToString(priv[:]),
		PublicB64:  base64.StdEncoding.EncodeToString(pub[:]),
	}, nil
}

func base64KeyToHex(b64 string) (string, error) {
	raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(b64))
	if err != nil {
		return "", err
	}
	return hex.EncodeToString(raw), nil
}

func main() {
	mode := flag.String("mode", "provider", "Operating mode: 'provider' (share internet) or 'receiver' (connect to remote provider)")
	sessionCode := flag.String("code", "", "6-character provider session code (required when -mode receiver)")
	serverURL := flag.String("server", "ws://127.0.0.1:8000", "NEXLINK FastAPI signaling server base WS URL (ws:// or wss://)")
	deviceName := flag.String("name", "", "Display name for this Windows node")
	location := flag.String("location", "Shashamane, ET", "Provider city/region label")
	connType := flag.String("uplink", "Wi-Fi / Ethernet", "Active Windows internet connection type")
	listenPort := flag.Int("wg-port", 51820, "Local WireGuard UDP port")
	autoApprove := flag.Bool("auto-approve", false, "Automatically approve incoming receiver requests (default prompts operator)")
	flag.Parse()

	if *deviceName == "" {
		host, _ := os.Hostname()
		if host == "" {
			host = "Windows-Gateway"
		}
		*deviceName = host
	}

	if strings.EqualFold(*mode, "receiver") {
		if strings.TrimSpace(*sessionCode) == "" {
			log.Fatalf("-code <SESSION_CODE> is required when running in -mode receiver")
		}
		RunReceiverMode(*serverURL, *sessionCode, *deviceName, *listenPort)
		return
	}

	keys, err := generateWireGuardKeys()
	if err != nil {
		log.Fatalf("Failed to generate WireGuard keys: %v", err)
	}

	stunEndpoint, stunErr := DiscoverStunEndpoint("stun.l.google.com:19302", *listenPort)
	if stunErr != nil {
		log.Printf("STUN discovery warning (relay fallback remains available): %v", stunErr)
	} else {
		log.Printf("Discovered public STUN endpoint: %s", stunEndpoint)
	}

	stats := &TrafficStats{}
	// Create WireGuard userspace TUN + gVisor TCP/IP forwarder stack (no admin driver required)
	tunDev, err := CreateGatewayTun(netip.MustParseAddr("10.66.0.1"), 1280, stats)
	if err != nil {
		log.Fatalf("Failed to create WireGuard gateway TUN: %v", err)
	}

	wgDev := device.NewDevice(tunDev, conn.NewDefaultBind(), device.NewLogger(device.LogLevelError, "[WG] "))
	defer wgDev.Close()

	clientID := fmt.Sprintf("win-prov-%d", time.Now().UnixNano())
	wsEndpoint := strings.TrimRight(*serverURL, "/") + "/ws/signal/" + clientID
	log.Printf("Connecting to NEXLINK signaling server: %s", wsEndpoint)

	wsConn, _, err := websocket.DefaultDialer.Dial(wsEndpoint, nil)
	if err != nil {
		log.Fatalf("Signaling WebSocket connection failed: %v", err)
	}
	defer wsConn.Close()

	// Configure base WireGuard private key & listen port
	baseCfg := fmt.Sprintf("private_key=%s\nlisten_port=%d\n", keys.PrivateHex, *listenPort)
	if err := wgDev.IpcSet(baseCfg); err != nil {
		log.Fatalf("Failed to configure WireGuard device: %v", err)
	}
	if err := wgDev.Up(); err != nil {
		log.Fatalf("Failed to bring WireGuard interface up: %v", err)
	}

	// Register this Windows machine as an internet provider
	regPayload := map[string]any{
		"type":                "register_provider",
		"device_name":         *deviceName,
		"platform":            "windows",
		"connection_type":     *connType,
		"location_label":      *location,
		"wg_pubkey":           keys.PublicB64,
		"stun_endpoint":       stunEndpoint,
		"can_forward_packets": true,
		"bandwidth_limit_mbps": 50,
	}
	if err := wsConn.WriteJSON(regPayload); err != nil {
		log.Fatalf("Failed to register provider: %v", err)
	}

	// Periodic telemetry & WebSocket heartbeat
	go func() {
		ticker := time.NewTicker(15 * time.Second)
		defer ticker.Stop()
		for range ticker.C {
			_ = wsConn.WriteJSON(map[string]string{"type": "heartbeat"})
			rx := stats.RxBytes.Load()
			tx := stats.TxBytes.Load()
			if rx > 0 || tx > 0 {
				log.Printf("[TRAFFIC] Forwarded Receiver->Internet=%d bytes, Internet->Receiver=%d bytes", rx, tx)
			}
		}
	}()

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
	go func() {
		<-sigCh
		log.Println("Shutting down provider gateway...")
		_ = wsConn.WriteJSON(map[string]string{"type": "disconnect_session"})
		_ = wsConn.Close()
		wgDev.Close()
		os.Exit(0)
	}()

	reader := bufio.NewReader(os.Stdin)
	var activeCode string

	for {
		_, rawMsg, err := wsConn.ReadMessage()
		if err != nil {
			log.Fatalf("Signaling connection closed: %v", err)
		}
		var msg map[string]any
		if err := json.Unmarshal(rawMsg, &msg); err != nil {
			continue
		}

		switch msg["type"] {
		case "welcome":
			log.Printf("Signaling ready (observed public IP: %v)", msg["observed_ip"])

		case "provider_registered":
			activeCode, _ = msg["session_code"].(string)
			fmt.Println("====================================================")
			fmt.Printf("  NEXLINK WINDOWS PROVIDER GATEWAY ACTIVE\n")
			fmt.Printf("  Session Code : %s\n", activeCode)
			fmt.Printf("  Location     : %s\n", *location)
			fmt.Printf("  Uplink       : %s\n", *connType)
			fmt.Println("  Share this code with the remote receiver device.")
			fmt.Println("====================================================")

		case "incoming_request":
			reqID, _ := msg["request_id"].(string)
			recvName, _ := msg["receiver_name"].(string)
			recvPlat, _ := msg["receiver_platform"].(string)
			fmt.Printf("\n[REQUEST] %s (%s) wants to connect. Approve? [y/N]: ", recvName, recvPlat)
			approved := *autoApprove
			if approved {
				fmt.Println("y (auto-approved)")
			} else {
				line, _ := reader.ReadString('\n')
				ans := strings.TrimSpace(strings.ToLower(line))
				approved = ans == "y" || ans == "yes"
			}

			if approved {
				_ = wsConn.WriteJSON(map[string]any{
					"type":         "approve_request",
					"session_code": activeCode,
					"request_id":   reqID,
				})
			} else {
				_ = wsConn.WriteJSON(map[string]any{
					"type":         "reject_request",
					"session_code": activeCode,
					"request_id":   reqID,
				})
			}

		case "tunnel_authorized":
			peerPubB64, _ := msg["receiver_wg_pubkey"].(string)
			peerPubHex, err := base64KeyToHex(peerPubB64)
			if err != nil {
				log.Printf("Invalid receiver public key: %v", err)
				continue
			}
			relayEp, _ := msg["relay_endpoint"].(string)
			directEp, _ := msg["receiver_direct_endpoint"].(string)
			endpoint := relayEp
			if endpoint == "" {
				endpoint = directEp
			}

			peerCfg := fmt.Sprintf(
				"public_key=%s\nallowed_ip=10.66.0.2/32\npersistent_keepalive_interval=15\nendpoint=%s\n",
				peerPubHex,
				endpoint,
			)
			if err := wgDev.IpcSet(peerCfg); err != nil {
				log.Printf("Failed adding WireGuard peer: %v", err)
				continue
			}
			log.Printf("Authorized receiver %v via endpoint %s (Rx=%d, Tx=%d)",
				msg["receiver_name"], endpoint, stats.RxBytes.Load(), stats.TxBytes.Load())

		case "peer_disconnected":
			log.Printf("Peer disconnected: %v. Removing peer routing.", msg["reason"])
			_ = wgDev.IpcSet("replace_peers=true\n")
		}
	}
}
