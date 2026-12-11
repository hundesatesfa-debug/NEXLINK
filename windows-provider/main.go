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
	"net/url"
	"os"
	"os/signal"
	"strings"
	"sync"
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
	mode := flag.String("mode", "", "Operating mode: 'provider' (share internet) or 'receiver' (connect to remote provider)")
	sessionCode := flag.String("code", "", "6-character provider session code or nexlink:// URI (required for CLI -mode receiver)")
	serverURL := flag.String("server", "", "NEXLINK FastAPI signaling server URL (https://, http://, wss://, or ws://)")
	deviceName := flag.String("name", "", "Display name for this Windows node")
	location := flag.String("location", "Shashamane, ET", "Provider city/region label")
	connType := flag.String("uplink", "auto", "Active Windows internet connection type (or 'auto')")
	listenPort := flag.Int("wg-port", 51820, "Local WireGuard UDP port")
	autoApprove := flag.Bool("auto-approve", false, "Automatically approve incoming receiver requests")
	guiMode := flag.Bool("gui", false, "Launch Windows Desktop UI window (default when launched without CLI flags)")
	flag.Parse()

	if *deviceName == "" {
		host, _ := os.Hostname()
		if host == "" {
			host = "Windows-Gateway"
		}
		*deviceName = host
	}

	// Launch interactive Desktop GUI when invoked cleanly (double-click or -gui)
	if *guiMode || (*mode == "" && *sessionCode == "" && !*autoApprove) {
		runDesktopGuiApp(*serverURL, *listenPort)
		return
	}

	if *serverURL == "" {
		saved := loadSavedConfig()
		*serverURL = saved.ServerURL
	}
	if strings.TrimSpace(*serverURL) == "" {
		log.Fatalf("Signaling server URL is required. Pass -server https://your-nexlink-backend (or configure via Desktop GUI).")
	}

	if strings.EqualFold(*mode, "receiver") {
		if strings.TrimSpace(*sessionCode) == "" {
			log.Fatalf("-code <SESSION_CODE> is required when running in -mode receiver")
		}
		RunReceiverMode(*serverURL, *sessionCode, *deviceName, *listenPort)
		return
	}

	runCliProviderMode(*serverURL, *deviceName, *location, *connType, *listenPort, *autoApprove)
}

func runCliProviderMode(rawServerURL, deviceName, location, connType string, listenPort int, autoApprove bool) {
	wsBase := normalizeSignalWSUrl(rawServerURL)
	if wsBase == "" {
		log.Fatalf("Invalid -server URL: %q", rawServerURL)
	}

	uplink := detectActiveWindowsUplink()
	resolvedUplink := connType
	if strings.EqualFold(connType, "auto") || connType == "Wi-Fi / Ethernet" || connType == "" {
		if uplink.IsConnected {
			resolvedUplink = uplink.ConnectionType
		} else {
			resolvedUplink = "Ethernet"
		}
	}
	log.Printf("Detected Windows uplink: %s (%s, IPv6=%v)", resolvedUplink, uplink.InterfaceName, uplink.SupportsIPv6)

	keys, err := generateWireGuardKeys()
	if err != nil {
		log.Fatalf("Failed to generate WireGuard keys: %v", err)
	}

	stunEndpoint, stunErr := DiscoverStunEndpoint("stun.l.google.com:19302", listenPort)
	if stunErr != nil {
		log.Printf("STUN discovery warning (relay fallback remains available): %v", stunErr)
	} else {
		log.Printf("Discovered public STUN endpoint: %s", stunEndpoint)
	}

	stats := &TrafficStats{}
	tunDev, err := CreateGatewayTun(netip.MustParseAddr("10.66.0.1"), netip.MustParseAddr("fd66::1"), 1280, stats, nil)
	if err != nil {
		log.Fatalf("Failed to create WireGuard gateway TUN: %v", err)
	}

	wgDev := device.NewDevice(tunDev, conn.NewDefaultBind(), device.NewLogger(device.LogLevelError, "[WG] "))
	defer wgDev.Close()

	baseCfg := fmt.Sprintf("private_key=%s\nlisten_port=%d\n", keys.PrivateHex, listenPort)
	if err := wgDev.IpcSet(baseCfg); err != nil {
		log.Fatalf("Failed to configure WireGuard device: %v", err)
	}
	if err := wgDev.Up(); err != nil {
		log.Fatalf("Failed to bring WireGuard interface up: %v", err)
	}

	var wsMu sync.Mutex
	var wsConn *websocket.Conn
	sendJSON := func(v any) error {
		wsMu.Lock()
		defer wsMu.Unlock()
		if wsConn == nil {
			return fmt.Errorf("not connected")
		}
		return wsConn.WriteJSON(v)
	}

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
	go func() {
		<-sigCh
		log.Println("Shutting down provider gateway...")
		_ = sendJSON(map[string]string{"type": "disconnect_session"})
		wsMu.Lock()
		if wsConn != nil {
			_ = wsConn.Close()
		}
		wsMu.Unlock()
		wgDev.Close()
		os.Exit(0)
	}()

	reader := bufio.NewReader(os.Stdin)
	var promptMu sync.Mutex
	var activeCode string
	var reconnectSecret string
	clientID := fmt.Sprintf("win-prov-%d", time.Now().UnixNano())

	for {
		wsEndpoint := strings.TrimRight(wsBase, "/") + "/ws/signal/" + clientID
		log.Printf("Connecting to NEXLINK signaling server: %s", wsEndpoint)

		c, _, err := websocket.DefaultDialer.Dial(wsEndpoint, nil)
		if err != nil {
			if reconnectSecret == "" {
				log.Fatalf("Signaling WebSocket connection failed: %v", err)
			}
			log.Printf("Reconnect failed (%v); retrying in 2s...", err)
			time.Sleep(2 * time.Second)
			continue
		}
		wsMu.Lock()
		wsConn = c
		wsMu.Unlock()

		hbStop := make(chan struct{})
		go func(active *websocket.Conn) {
			ticker := time.NewTicker(15 * time.Second)
			defer ticker.Stop()
			for {
				select {
				case <-hbStop:
					return
				case <-ticker.C:
					_ = sendJSON(map[string]string{"type": "heartbeat"})
					rx := stats.RxBytes.Load()
					tx := stats.TxBytes.Load()
					if rx > 0 || tx > 0 {
						log.Printf("[TRAFFIC] Rx=%d bytes, Tx=%d bytes, ActiveFlows=%d", rx, tx, stats.ActiveFlows.Load())
					}
				}
			}
		}(c)

		if reconnectSecret != "" && activeCode != "" {
			_ = sendJSON(map[string]any{
				"type":             "resume_session",
				"session_code":     activeCode,
				"role":             "provider",
				"reconnect_secret": reconnectSecret,
			})
		} else {
			regPayload := map[string]any{
				"type":                 "register_provider",
				"device_name":          deviceName,
				"platform":             "windows",
				"connection_type":      resolvedUplink,
				"location_label":       location,
				"wg_pubkey":            keys.PublicB64,
				"stun_endpoint":        stunEndpoint,
				"can_forward_packets":  true,
				"forwarding_mode":      "wireguard_l3",
				"supports_ipv6":        uplink.SupportsIPv6,
				"bandwidth_limit_mbps": 50,
			}
			if err := sendJSON(regPayload); err != nil {
				log.Fatalf("Failed to register provider: %v", err)
			}
		}

		for {
			_, rawMsg, err := c.ReadMessage()
			if err != nil {
				log.Printf("Signaling connection interrupted (%v); attempting resume...", err)
				break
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
				if sec, ok := msg["reconnect_secret"].(string); ok {
					reconnectSecret = sec
				}
				joinURI := fmt.Sprintf("nexlink://join?code=%s&server=%s", url.QueryEscape(activeCode), url.QueryEscape(rawServerURL))
				fmt.Println("====================================================")
				fmt.Println("  NEXLINK WINDOWS PROVIDER GATEWAY ACTIVE (L3 DUAL-STACK)")
				fmt.Printf("  Session Code : %s\n", activeCode)
				fmt.Printf("  Join URI     : %s\n", joinURI)
				fmt.Printf("  Location     : %s\n", location)
				fmt.Printf("  Uplink       : %s (IPv6=%v)\n", resolvedUplink, uplink.SupportsIPv6)
				fmt.Println("  Share this code or scan/paste the Join URI on receiver.")
				fmt.Println("====================================================")

			case "session_resumed":
				log.Printf("Resumed provider session %s cleanly", activeCode)

			case "error":
				log.Printf("Signaling error: %v", msg["message"])

			case "incoming_request":
				reqID, _ := msg["request_id"].(string)
				recvName, _ := msg["receiver_name"].(string)
				recvPlat, _ := msg["receiver_platform"].(string)
				codeForReq := activeCode
				if autoApprove {
					fmt.Printf("\n[REQUEST] %s (%s) -> auto-approved\n", recvName, recvPlat)
					_ = sendJSON(map[string]any{
						"type":         "approve_request",
						"session_code": codeForReq,
						"request_id":   reqID,
					})
				} else {
					go func(rid, rname, rplat, scode string) {
						promptMu.Lock()
						defer promptMu.Unlock()
						fmt.Printf("\n[REQUEST] %s (%s) wants to connect. Approve? [y/N]: ", rname, rplat)
						line, _ := reader.ReadString('\n')
						ans := strings.TrimSpace(strings.ToLower(line))
						if ans == "y" || ans == "yes" {
							_ = sendJSON(map[string]any{
								"type":         "approve_request",
								"session_code": scode,
								"request_id":   rid,
							})
						} else {
							_ = sendJSON(map[string]any{
								"type":         "reject_request",
								"session_code": scode,
								"request_id":   rid,
							})
						}
					}(reqID, recvName, recvPlat, codeForReq)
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
				resolvedEp, rerr := resolveWireGuardEndpoint(endpoint)
				if rerr != nil {
					log.Printf("Failed resolving WireGuard endpoint %q: %v", endpoint, rerr)
					continue
				}
				rIP4, _ := msg["receiver_tunnel_ip"].(string)
				if rIP4 == "" {
					rIP4 = "10.66.0.2/32"
				}
				rIP6, _ := msg["receiver_tunnel_ipv6"].(string)

				var peerCfg strings.Builder
				peerCfg.WriteString(fmt.Sprintf("public_key=%s\nallowed_ip=%s\n", peerPubHex, rIP4))
				if rIP6 != "" {
					peerCfg.WriteString(fmt.Sprintf("allowed_ip=%s\n", rIP6))
				}
				peerCfg.WriteString("persistent_keepalive_interval=15\n")
				if resolvedEp != "" {
					peerCfg.WriteString(fmt.Sprintf("endpoint=%s\n", resolvedEp))
				}
				if err := wgDev.IpcSet(peerCfg.String()); err != nil {
					log.Printf("Failed adding WireGuard peer: %v", err)
					continue
				}
				log.Printf("Authorized receiver %v (%s) via %s (Active peers=%v)",
					msg["receiver_name"], rIP4, resolvedEp, msg["active_receiver_count"])

			case "peer_disconnected":
				gonePub, _ := msg["receiver_wg_pubkey"].(string)
				log.Printf("Peer disconnected: %v", msg["reason"])
				if gonePub != "" {
					if hexKey, herr := base64KeyToHex(gonePub); herr == nil {
						_ = wgDev.IpcSet(fmt.Sprintf("public_key=%s\nremove=true\n", hexKey))
					}
				} else {
					_ = wgDev.IpcSet("replace_peers=true\n")
					reconnectSecret = ""
					activeCode = ""
					log.Fatalf("Provider session ended by server: %v", msg["reason"])
				}
			}
		}

		close(hbStop)
		_ = c.Close()
		time.Sleep(2 * time.Second)
	}
}
