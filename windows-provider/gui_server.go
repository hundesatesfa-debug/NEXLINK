package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"log"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"os/signal"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/gorilla/websocket"
	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
)

type PendingRequestView struct {
	RequestID string `json:"requestId"`
	Name      string `json:"name"`
	Platform  string `json:"platform"`
	Pubkey    string `json:"pubkey"`
}

type ConnectedPeerView struct {
	Name      string `json:"name"`
	Platform  string `json:"platform"`
	Pubkey    string `json:"pubkey"`
	TunnelIP  string `json:"tunnelIp"`
	TunnelIP6 string `json:"tunnelIp6,omitempty"`
	Endpoint  string `json:"endpoint"`
}

type AppStatus struct {
	Phase            string               `json:"phase"`
	Role             string               `json:"role"`
	SessionCode      string               `json:"sessionCode"`
	JoinURI          string               `json:"joinUri"`
	ForwardingMode   string               `json:"forwardingMode"`
	SupportsIPv6     bool                 `json:"supportsIpv6"`
	AssignedTunnelIP string               `json:"assignedTunnelIp"`
	Endpoint         string               `json:"endpoint"`
	ProviderName     string               `json:"providerName"`
	PendingRequests  []PendingRequestView `json:"pendingRequests"`
	ActivePeers      []ConnectedPeerView  `json:"activePeers"`
	RxBytes          uint64               `json:"rxBytes"`
	TxBytes          uint64               `json:"txBytes"`
	ActiveFlows      int64                `json:"activeFlows"`
	LastError        string               `json:"lastError"`
	ExitIP           string               `json:"exitIp"`
	StunEndpoint     string               `json:"stunEndpoint"`
	Uplink           UplinkSummary        `json:"uplink"`
	IsAdmin          bool                 `json:"isAdmin"`
	WintunReady      bool                 `json:"wintunReady"`
	WintunPath       string               `json:"wintunPath"`
	Config           PersistedConfig      `json:"config"`
	Logs             []string             `json:"logs"`
}

type GatewayController struct {
	mu              sync.Mutex
	status          AppStatus
	stats           *TrafficStats
	cancelSession   context.CancelFunc
	wsMu            sync.Mutex
	wsConn          *websocket.Conn
	wgDev           *device.Device
	tunDev          *GatewayTun
	reconnectSecret string
}

func NewGatewayController() *GatewayController {
	wintunOk, wintunPath := wintunDllStatus()
	return &GatewayController{
		stats: &TrafficStats{},
		status: AppStatus{
			Phase:           "idle",
			ForwardingMode:  "wireguard_l3",
			PendingRequests: []PendingRequestView{},
			ActivePeers:     []ConnectedPeerView{},
			Uplink:          detectActiveWindowsUplink(),
			IsAdmin:         isProcessElevated(),
			WintunReady:     wintunOk,
			WintunPath:      wintunPath,
			Config:          loadSavedConfig(),
			Logs:            []string{},
		},
	}
}

func (c *GatewayController) addLog(line string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	ts := time.Now().Format("15:04:05")
	c.status.Logs = append([]string{fmt.Sprintf("[%s] %s", ts, line)}, c.status.Logs...)
	if len(c.status.Logs) > 60 {
		c.status.Logs = c.status.Logs[:60]
	}
}

func (c *GatewayController) snapshot() AppStatus {
	c.mu.Lock()
	defer c.mu.Unlock()
	s := c.status
	s.RxBytes = c.stats.RxBytes.Load()
	s.TxBytes = c.stats.TxBytes.Load()
	s.ActiveFlows = c.stats.ActiveFlows.Load()
	s.Uplink = detectActiveWindowsUplink()
	s.IsAdmin = isProcessElevated()
	s.WintunReady, s.WintunPath = wintunDllStatus()
	return s
}

func (c *GatewayController) sendWS(v any) error {
	c.wsMu.Lock()
	defer c.wsMu.Unlock()
	if c.wsConn == nil {
		return fmt.Errorf("signaling disconnected")
	}
	return c.wsConn.WriteJSON(v)
}

func (c *GatewayController) Disconnect() {
	c.mu.Lock()
	cancel := c.cancelSession
	c.cancelSession = nil
	wg := c.wgDev
	c.wgDev = nil
	td := c.tunDev
	c.tunDev = nil
	c.reconnectSecret = ""
	c.status.Phase = "idle"
	c.status.Role = ""
	c.status.SessionCode = ""
	c.status.JoinURI = ""
	c.status.PendingRequests = []PendingRequestView{}
	c.status.ActivePeers = []ConnectedPeerView{}
	c.status.AssignedTunnelIP = ""
	c.status.Endpoint = ""
	c.status.ProviderName = ""
	c.mu.Unlock()

	_ = c.sendWS(map[string]string{"type": "disconnect_session"})
	c.wsMu.Lock()
	if c.wsConn != nil {
		_ = c.wsConn.Close()
		c.wsConn = nil
	}
	c.wsMu.Unlock()

	if cancel != nil {
		cancel()
	}
	if wg != nil {
		wg.Close()
	}
	if td != nil {
		_ = td.Close()
	}
	c.stats.RxBytes.Store(0)
	c.stats.TxBytes.Store(0)
	c.stats.ActiveFlows.Store(0)
	c.addLog("Disconnected session and released gateway adapters.")
}

func (c *GatewayController) StartProvider(serverURL, deviceName, location string, wgPort int) error {
	c.Disconnect()
	wsBase := normalizeSignalWSUrl(serverURL)
	if wsBase == "" {
		return fmt.Errorf("configure a backend signaling server URL first")
	}
	cfg := PersistedConfig{
		ServerURL:     strings.TrimSpace(serverURL),
		DeviceName:    strings.TrimSpace(deviceName),
		LocationLabel: strings.TrimSpace(location),
	}
	_ = saveConfig(cfg)

	uplink := detectActiveWindowsUplink()
	if !uplink.IsConnected {
		return fmt.Errorf("no active internet connection detected")
	}

	keys, err := generateWireGuardKeys()
	if err != nil {
		return err
	}
	stunEp, _ := DiscoverStunEndpoint("stun.l.google.com:19302", wgPort)
	tunDev, err := CreateGatewayTun(netip.MustParseAddr("10.66.0.1"), netip.MustParseAddr("fd66::1"), 1280, c.stats, nil)
	if err != nil {
		return err
	}
	wgDev := device.NewDevice(tunDev, conn.NewDefaultBind(), device.NewLogger(device.LogLevelError, "[WG-PROV] "))
	baseCfg := fmt.Sprintf("private_key=%s\nlisten_port=%d\n", keys.PrivateHex, wgPort)
	if err := wgDev.IpcSet(baseCfg); err != nil {
		wgDev.Close()
		_ = tunDev.Close()
		return err
	}
	if err := wgDev.Up(); err != nil {
		wgDev.Close()
		_ = tunDev.Close()
		return err
	}

	ctx, cancel := context.WithCancel(context.Background())
	c.mu.Lock()
	c.cancelSession = cancel
	c.wgDev = wgDev
	c.tunDev = tunDev
	c.status.Config = cfg
	c.status.Phase = "connecting"
	c.status.Role = "provider"
	c.status.SupportsIPv6 = uplink.SupportsIPv6
	c.status.StunEndpoint = stunEp
	c.status.LastError = ""
	c.mu.Unlock()

	c.addLog(fmt.Sprintf("Starting Provider (%s / %s, ipv6=%v)...", uplink.ConnectionType, uplink.InterfaceName, uplink.SupportsIPv6))
	go c.runProviderSignalingLoop(ctx, wsBase, strings.TrimSpace(serverURL), cfg, uplink, keys.PublicB64, stunEp)
	return nil
}

func (c *GatewayController) runProviderSignalingLoop(
	ctx context.Context,
	wsBase string,
	rawServer string,
	cfg PersistedConfig,
	uplink UplinkSummary,
	pubKey string,
	stunEp string,
) {
	clientID := fmt.Sprintf("win-prov-%d", time.Now().UnixNano())
	for ctx.Err() == nil {
		wsEndpoint := strings.TrimRight(wsBase, "/") + "/ws/signal/" + clientID
		ws, _, err := websocket.DefaultDialer.DialContext(ctx, wsEndpoint, nil)
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			c.mu.Lock()
			hadSecret := c.reconnectSecret != ""
			if !hadSecret {
				c.status.Phase = "error"
				c.status.LastError = err.Error()
			}
			c.mu.Unlock()
			c.addLog("Signaling connect error: " + err.Error())
			if !hadSecret {
				return
			}
			time.Sleep(2 * time.Second)
			continue
		}

		c.wsMu.Lock()
		c.wsConn = ws
		c.wsMu.Unlock()

		hbDone := make(chan struct{})
		go func(active *websocket.Conn) {
			t := time.NewTicker(15 * time.Second)
			defer t.Stop()
			for {
				select {
				case <-hbDone:
					return
				case <-ctx.Done():
					return
				case <-t.C:
					_ = c.sendWS(map[string]string{"type": "heartbeat"})
				}
			}
		}(ws)

		c.mu.Lock()
		sec := c.reconnectSecret
		code := c.status.SessionCode
		c.mu.Unlock()

		if sec != "" && code != "" {
			_ = c.sendWS(map[string]any{
				"type":             "resume_session",
				"session_code":     code,
				"role":             "provider",
				"reconnect_secret": sec,
			})
		} else {
			_ = c.sendWS(map[string]any{
				"type":                 "register_provider",
				"device_name":          cfg.DeviceName,
				"platform":             "windows",
				"connection_type":      uplink.ConnectionType,
				"location_label":       cfg.LocationLabel,
				"wg_pubkey":            pubKey,
				"stun_endpoint":        stunEp,
				"can_forward_packets":  true,
				"forwarding_mode":      "wireguard_l3",
				"supports_ipv6":        uplink.SupportsIPv6,
				"bandwidth_limit_mbps": 50,
			})
		}

		for ctx.Err() == nil {
			var msg map[string]any
			if err := ws.ReadJSON(&msg); err != nil {
				break
			}
			switch msg["type"] {
			case "provider_registered":
				sCode, _ := msg["session_code"].(string)
				secret, _ := msg["reconnect_secret"].(string)
				joinUri := fmt.Sprintf("nexlink://join?code=%s&server=%s", url.QueryEscape(sCode), url.QueryEscape(rawServer))
				c.mu.Lock()
				c.reconnectSecret = secret
				c.status.SessionCode = sCode
				c.status.JoinURI = joinUri
				c.status.Phase = "provider_advertising"
				c.mu.Unlock()
				c.addLog("Provider registered! Share session code: " + sCode)

			case "session_resumed":
				c.addLog("Resumed provider session " + code)

			case "incoming_request":
				req := PendingRequestView{
					RequestID: strField(msg, "request_id"),
					Name:      strField(msg, "receiver_name"),
					Platform:  strField(msg, "receiver_platform"),
					Pubkey:    strField(msg, "receiver_wg_pubkey"),
				}
				c.mu.Lock()
				c.status.PendingRequests = append(c.status.PendingRequests, req)
				c.mu.Unlock()
				c.addLog(fmt.Sprintf("Incoming request from %s (%s)", req.Name, req.Platform))

			case "tunnel_authorized":
				peerPubB64 := strField(msg, "receiver_wg_pubkey")
				peerHex, herr := base64KeyToHex(peerPubB64)
				if herr != nil {
					c.addLog("Invalid receiver public key: " + herr.Error())
					continue
				}
				endpoint := strField(msg, "relay_endpoint")
				if endpoint == "" {
					endpoint = strField(msg, "receiver_direct_endpoint")
				}
				resolvedEp, rerr := resolveWireGuardEndpoint(endpoint)
				if rerr != nil {
					c.addLog("Failed resolving WireGuard endpoint: " + rerr.Error())
					continue
				}
				rIP4 := strField(msg, "receiver_tunnel_ip")
				if rIP4 == "" {
					rIP4 = "10.66.0.2/32"
				}
				rIP6 := strField(msg, "receiver_tunnel_ipv6")
				var peerCfg strings.Builder
				peerCfg.WriteString(fmt.Sprintf("public_key=%s\nallowed_ip=%s\n", peerHex, rIP4))
				if rIP6 != "" {
					peerCfg.WriteString(fmt.Sprintf("allowed_ip=%s\n", rIP6))
				}
				peerCfg.WriteString("persistent_keepalive_interval=15\n")
				if resolvedEp != "" {
					peerCfg.WriteString(fmt.Sprintf("endpoint=%s\n", resolvedEp))
				}

				c.mu.Lock()
				wg := c.wgDev
				c.mu.Unlock()
				if wg != nil {
					if err := wg.IpcSet(peerCfg.String()); err != nil {
						c.addLog("Failed adding WireGuard peer: " + err.Error())
						continue
					}
				}
				peerView := ConnectedPeerView{
					Name:      strField(msg, "receiver_name"),
					Platform:  strField(msg, "receiver_platform"),
					Pubkey:    peerPubB64,
					TunnelIP:  rIP4,
					TunnelIP6: rIP6,
					Endpoint:  resolvedEp,
				}
				c.mu.Lock()
				c.status.Phase = "provider_serving"
				c.status.Endpoint = resolvedEp
				c.status.ActivePeers = append(c.status.ActivePeers, peerView)
				c.mu.Unlock()
				c.addLog(fmt.Sprintf("Authorized %s at %s via %s", peerView.Name, rIP4, resolvedEp))

			case "error":
				errMsg := strField(msg, "message")
				c.mu.Lock()
				c.status.LastError = errMsg
				c.mu.Unlock()
				c.addLog("Signaling error: " + errMsg)

			case "peer_disconnected":
				gonePub := strField(msg, "receiver_wg_pubkey")
				reason := strField(msg, "reason")
				if gonePub != "" {
					if hexKey, err := base64KeyToHex(gonePub); err == nil {
						c.mu.Lock()
						wg := c.wgDev
						c.mu.Unlock()
						if wg != nil {
							_ = wg.IpcSet(fmt.Sprintf("public_key=%s\nremove=true\n", hexKey))
						}
					}
					c.mu.Lock()
					filtered := c.status.ActivePeers[:0]
					for _, p := range c.status.ActivePeers {
						if p.Pubkey != gonePub {
							filtered = append(filtered, p)
						}
					}
					c.status.ActivePeers = filtered
					if len(c.status.ActivePeers) == 0 && c.status.SessionCode != "" {
						c.status.Phase = "provider_advertising"
					}
					c.mu.Unlock()
					c.addLog("Peer disconnected: " + reason)
				} else {
					c.mu.Lock()
					c.reconnectSecret = ""
					c.status.Phase = "error"
					c.status.LastError = reason
					c.status.ActivePeers = []ConnectedPeerView{}
					c.mu.Unlock()
					c.addLog("Session ended: " + reason)
					close(hbDone)
					_ = ws.Close()
					return
				}
			}
		}

		close(hbDone)
		_ = ws.Close()
		if ctx.Err() != nil {
			return
		}
		time.Sleep(2 * time.Second)
	}
}

func (c *GatewayController) RespondRequest(requestID string, approve bool) error {
	c.mu.Lock()
	code := c.status.SessionCode
	remaining := make([]PendingRequestView, 0, len(c.status.PendingRequests))
	for _, r := range c.status.PendingRequests {
		if r.RequestID != requestID {
			remaining = append(remaining, r)
		}
	}
	c.status.PendingRequests = remaining
	c.mu.Unlock()

	msgType := "reject_request"
	if approve {
		msgType = "approve_request"
	}
	return c.sendWS(map[string]any{
		"type":         msgType,
		"session_code": code,
		"request_id":   requestID,
	})
}

func (c *GatewayController) StartReceiver(serverURL, joinInput, deviceName string, wgPort int) error {
	c.Disconnect()
	code, overrideServer, ok := parseJoinPayload(joinInput)
	if !ok {
		return fmt.Errorf("enter a valid 6-character code or nexlink:// join URI")
	}
	if overrideServer != "" {
		serverURL = overrideServer
	}
	wsBase := normalizeSignalWSUrl(serverURL)
	if wsBase == "" {
		return fmt.Errorf("configure a backend server URL first")
	}
	cfg := loadSavedConfig()
	cfg.ServerURL = strings.TrimSpace(serverURL)
	if strings.TrimSpace(deviceName) != "" {
		cfg.DeviceName = strings.TrimSpace(deviceName)
	}
	_ = saveConfig(cfg)

	keys, err := generateWireGuardKeys()
	if err != nil {
		return err
	}
	stunEp, _ := DiscoverStunEndpoint("stun.l.google.com:19302", wgPort)

	ctx, cancel := context.WithCancel(context.Background())
	c.mu.Lock()
	c.cancelSession = cancel
	c.status.Config = cfg
	c.status.Phase = "connecting"
	c.status.Role = "receiver"
	c.status.SessionCode = code
	c.status.StunEndpoint = stunEp
	c.status.LastError = ""
	c.mu.Unlock()

	c.addLog("Requesting access to provider session " + code + "...")
	go c.runReceiverSignalingLoop(ctx, wsBase, code, cfg.DeviceName, keys, stunEp, wgPort)
	return nil
}

func (c *GatewayController) runReceiverSignalingLoop(
	ctx context.Context,
	wsBase string,
	code string,
	deviceName string,
	keys wgKeyPair,
	stunEp string,
	wgPort int,
) {
	clientID := fmt.Sprintf("win-recv-%d", time.Now().UnixNano())
	var tunnelRunning atomic.Bool

	for ctx.Err() == nil {
		wsEndpoint := strings.TrimRight(wsBase, "/") + "/ws/signal/" + clientID
		ws, _, err := websocket.DefaultDialer.DialContext(ctx, wsEndpoint, nil)
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			c.mu.Lock()
			hadSecret := c.reconnectSecret != ""
			if !hadSecret {
				c.status.Phase = "error"
				c.status.LastError = err.Error()
			}
			c.mu.Unlock()
			c.addLog("Receiver signaling failed: " + err.Error())
			if !hadSecret {
				return
			}
			time.Sleep(2 * time.Second)
			continue
		}

		c.wsMu.Lock()
		c.wsConn = ws
		c.wsMu.Unlock()

		hbDone := make(chan struct{})
		go func() {
			t := time.NewTicker(15 * time.Second)
			defer t.Stop()
			for {
				select {
				case <-hbDone:
					return
				case <-ctx.Done():
					return
				case <-t.C:
					_ = c.sendWS(map[string]string{"type": "heartbeat"})
				}
			}
		}()

		c.mu.Lock()
		sec := c.reconnectSecret
		c.mu.Unlock()

		if sec != "" {
			_ = c.sendWS(map[string]any{
				"type":             "resume_session",
				"session_code":     code,
				"role":             "receiver",
				"reconnect_secret": sec,
			})
		} else {
			_ = c.sendWS(map[string]any{
				"type":              "request_access",
				"session_code":      code,
				"receiver_name":     deviceName,
				"receiver_platform": "windows",
				"wg_pubkey":         keys.PublicB64,
				"stun_endpoint":     stunEp,
			})
		}

		for ctx.Err() == nil {
			var msg map[string]any
			if err := ws.ReadJSON(&msg); err != nil {
				break
			}
			switch msg["type"] {
			case "request_pending":
				sec := strField(msg, "reconnect_secret")
				prov := strField(msg, "provider_name")
				c.mu.Lock()
				if sec != "" {
					c.reconnectSecret = sec
				}
				c.status.Phase = "receiver_waiting"
				c.status.ProviderName = prov
				c.mu.Unlock()
				c.addLog("Waiting for approval from " + prov + "...")

			case "access_rejected":
				reason := strField(msg, "reason")
				c.mu.Lock()
				c.reconnectSecret = ""
				c.status.Phase = "error"
				c.status.LastError = reason
				c.mu.Unlock()
				c.addLog("Access declined: " + reason)
				close(hbDone)
				_ = ws.Close()
				return

			case "error":
				errMsg := strField(msg, "message")
				c.mu.Lock()
				c.status.Phase = "error"
				c.status.LastError = errMsg
				c.mu.Unlock()
				c.addLog("Signaling error: " + errMsg)
				close(hbDone)
				_ = ws.Close()
				return

			case "peer_disconnected":
				reason := strField(msg, "reason")
				c.addLog("Session ended: " + reason)
				c.Disconnect()
				c.mu.Lock()
				c.status.Phase = "error"
				c.status.LastError = reason
				c.mu.Unlock()
				close(hbDone)
				return

			case "access_approved":
				if sec := strField(msg, "reconnect_secret"); sec != "" {
					c.mu.Lock()
					c.reconnectSecret = sec
					c.mu.Unlock()
				}
				if tunnelRunning.Load() {
					continue
				}
				tunnelRunning.Store(true)

				mode := strField(msg, "forwarding_mode")
				token := strField(msg, "session_token")
				supportsV6, _ := msg["supports_ipv6"].(bool)
				assignedV4 := strField(msg, "assigned_tunnel_ip")
				if assignedV4 == "" {
					assignedV4 = "10.66.0.2/32"
				}
				assignedV6 := strField(msg, "assigned_tunnel_ipv6")
				provName := strField(msg, "provider_name")

				if mode == "userspace_proxy" {
					c.mu.Lock()
					c.status.Phase = "receiver_connected"
					c.status.ForwardingMode = "userspace_proxy"
					c.status.ProviderName = provName
					c.status.AssignedTunnelIP = "127.0.0.1:10808 (SOCKS5)"
					c.status.Endpoint = "Userspace Relay"
					c.mu.Unlock()
					go func() {
						defer tunnelRunning.Store(false)
						runWindowsSocks5TunnelCtx(ctx, wsBase, code, token)
					}()
					continue
				}

				peerHex, herr := base64KeyToHex(strField(msg, "provider_wg_pubkey"))
				if herr != nil {
					tunnelRunning.Store(false)
					c.mu.Lock()
					c.status.Phase = "error"
					c.status.LastError = herr.Error()
					c.mu.Unlock()
					close(hbDone)
					return
				}
				ep := strField(msg, "relay_endpoint")
				if ep == "" {
					ep = strField(msg, "provider_direct_endpoint")
				}

				c.mu.Lock()
				c.status.Phase = "receiver_connected"
				c.status.ForwardingMode = "wireguard_l3"
				c.status.ProviderName = provName
				c.status.SupportsIPv6 = supportsV6
				c.status.AssignedTunnelIP = assignedV4
				c.status.Endpoint = ep
				c.mu.Unlock()
				c.addLog(fmt.Sprintf("Approved! Establishing Wintun WireGuard L3 tunnel via %s...", ep))

				go func() {
					defer tunnelRunning.Store(false)
					if err := startWindowsWintunReceiverCtx(ctx, keys.PrivateHex, peerHex, ep, wgPort, assignedV4, assignedV6, supportsV6, c.stats, wsBase); err != nil && ctx.Err() == nil {
						c.mu.Lock()
						c.status.Phase = "error"
						c.status.LastError = err.Error()
						c.mu.Unlock()
						c.addLog("Wintun error: " + err.Error())
					}
				}()
			}
		}

		close(hbDone)
		_ = ws.Close()
		if ctx.Err() != nil {
			return
		}
		time.Sleep(2 * time.Second)
	}
}

func strField(m map[string]any, key string) string {
	v, _ := m[key].(string)
	return v
}

func runDesktopGuiApp(defaultServer string, wgPort int) {
	ctrl := NewGatewayController()
	if defaultServer != "" {
		ctrl.mu.Lock()
		ctrl.status.Config.ServerURL = defaultServer
		ctrl.mu.Unlock()
	}

	tokBytes := make([]byte, 16)
	_, _ = rand.Read(tokBytes)
	uiToken := hex.EncodeToString(tokBytes)

	authWrap := func(next http.HandlerFunc) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			if r.Header.Get("X-Nexlink-Token") != uiToken {
				http.Error(w, "Unauthorized", http.StatusForbidden)
				return
			}
			next(w, r)
		}
	}

	mux := http.NewServeMux()
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/" {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = fmt.Fprint(w, strings.ReplaceAll(desktopHtmlTemplate, "__UI_TOKEN__", uiToken))
	})
	mux.HandleFunc("/api/status", authWrap(func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, ctrl.snapshot())
	}))
	mux.HandleFunc("/api/config", authWrap(func(w http.ResponseWriter, r *http.Request) {
		var body PersistedConfig
		if err := json.NewDecoder(r.Body).Decode(&body); err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		_ = saveConfig(body)
		ctrl.mu.Lock()
		ctrl.status.Config = body
		ctrl.mu.Unlock()
		writeJSON(w, map[string]bool{"ok": true})
	}))
	mux.HandleFunc("/api/share", authWrap(func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			ServerURL  string `json:"serverUrl"`
			DeviceName string `json:"deviceName"`
			Location   string `json:"locationLabel"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		if err := ctrl.StartProvider(body.ServerURL, body.DeviceName, body.Location, wgPort); err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		writeJSON(w, map[string]bool{"ok": true})
	}))
	mux.HandleFunc("/api/respond", authWrap(func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			RequestID string `json:"requestId"`
			Approve   bool   `json:"approve"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		if err := ctrl.RespondRequest(body.RequestID, body.Approve); err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		writeJSON(w, map[string]bool{"ok": true})
	}))
	mux.HandleFunc("/api/receive", authWrap(func(w http.ResponseWriter, r *http.Request) {
		var body struct {
			ServerURL  string `json:"serverUrl"`
			JoinInput  string `json:"joinInput"`
			DeviceName string `json:"deviceName"`
		}
		_ = json.NewDecoder(r.Body).Decode(&body)
		if err := ctrl.StartReceiver(body.ServerURL, body.JoinInput, body.DeviceName, wgPort); err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		writeJSON(w, map[string]bool{"ok": true})
	}))
	mux.HandleFunc("/api/disconnect", authWrap(func(w http.ResponseWriter, r *http.Request) {
		ctrl.Disconnect()
		writeJSON(w, map[string]bool{"ok": true})
	}))
	mux.HandleFunc("/api/providers", authWrap(func(w http.ResponseWriter, r *http.Request) {
		server := r.URL.Query().Get("server")
		httpBase := normalizeSignalHTTPUrl(server)
		if httpBase == "" {
			writeJSON(w, map[string]any{"providers": []any{}})
			return
		}
		resp, err := (&http.Client{Timeout: 5 * time.Second}).Get(httpBase + "/api/providers")
		if err != nil {
			http.Error(w, err.Error(), http.StatusBadGateway)
			return
		}
		defer resp.Body.Close()
		var out any
		_ = json.NewDecoder(resp.Body).Decode(&out)
		writeJSON(w, out)
	}))
	mux.HandleFunc("/api/setup-wintun", authWrap(func(w http.ResponseWriter, r *http.Request) {
		path, err := ensureWintunDll()
		if err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		ctrl.addLog("Wintun driver ready at " + path)
		writeJSON(w, map[string]string{"path": path})
	}))
	mux.HandleFunc("/api/elevate", authWrap(func(w http.ResponseWriter, r *http.Request) {
		if err := relaunchElevated([]string{"-gui"}); err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		writeJSON(w, map[string]bool{"ok": true})
		go func() {
			time.Sleep(500 * time.Millisecond)
			os.Exit(0)
		}()
	}))
	mux.HandleFunc("/api/diag/relay-probe", authWrap(func(w http.ResponseWriter, r *http.Request) {
		res := probeUdpRelay(ctrl.snapshot().Config.ServerURL)
		writeJSON(w, res)
	}))
	mux.HandleFunc("/api/diag/exit-ip", authWrap(func(w http.ResponseWriter, r *http.Request) {
		ip, err := verifyPublicExitIP(ctrl.snapshot().Config.ServerURL)
		if err != nil {
			http.Error(w, err.Error(), http.StatusBadGateway)
			return
		}
		ctrl.mu.Lock()
		ctrl.status.ExitIP = ip
		ctrl.mu.Unlock()
		writeJSON(w, map[string]string{"ip": ip})
	}))

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		log.Fatalf("Failed starting desktop UI controller: %v", err)
	}
	appURL := "http://" + ln.Addr().String() + "/"
	log.Printf("NEXLINK Desktop Controller running at %s", appURL)
	openDesktopAppWindow(appURL)

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
	go func() {
		<-sigCh
		ctrl.Disconnect()
		os.Exit(0)
	}()

	srv := &http.Server{Handler: mux}
	log.Fatal(srv.Serve(ln))
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(v)
}

const desktopHtmlTemplate = `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8"/>
<title>NEXLINK — Remote Internet Sharing</title>
<style>
  :root { --bg:#0b1116; --card:#131c24; --border:#253543; --text:#edf4f8; --muted:#8aa0b2; --emerald:#12c48b; --blue:#38bdf8; --danger:#f43f5e; --warn:#f59e0b; }
  * { box-sizing:border-box; font-family:"Segoe UI",system-ui,sans-serif; }
  body { margin:0; background:var(--bg); color:var(--text); padding:20px; }
  .wrap { max-width:940px; margin:0 auto; display:grid; gap:16px; }
  .header { display:flex; justify-content:space-between; align-items:center; padding:16px 20px; background:var(--card); border:1px solid var(--border); border-radius:16px; }
  .brand { font-size:20px; font-weight:800; letter-spacing:1.5px; color:var(--emerald); }
  .pill { padding:6px 12px; border-radius:999px; font-size:12px; font-weight:600; background:#192732; border:1px solid var(--border); }
  .grid { display:grid; grid-template-columns:1fr 1fr; gap:16px; }
  .card { background:var(--card); border:1px solid var(--border); border-radius:16px; padding:18px; display:flex; flex-direction:column; gap:12px; }
  label { font-size:12px; color:var(--muted); display:block; margin-bottom:4px; }
  input { width:100%; padding:10px 12px; border-radius:10px; border:1px solid var(--border); background:#0e161d; color:var(--text); font-size:14px; }
  button { cursor:pointer; border:0; border-radius:10px; padding:11px 16px; font-weight:700; font-size:14px; }
  .btn-primary { background:var(--emerald); color:#04150e; }
  .btn-blue { background:var(--blue); color:#031521; }
  .btn-danger { background:var(--danger); color:#fff; }
  .btn-ghost { background:#1c2935; color:var(--text); border:1px solid var(--border); }
  .codebox { font-family:Consolas,monospace; font-size:32px; letter-spacing:8px; font-weight:800; color:var(--emerald); text-align:center; padding:14px; background:#091319; border:1px dashed var(--emerald); border-radius:12px; }
  .mono { font-family:Consolas,monospace; font-size:12px; color:var(--muted); word-break:break-all; }
  .req-card { padding:12px; border-radius:12px; background:#18242e; border:1px solid var(--warn); display:flex; justify-content:space-between; align-items:center; gap:8px; }
  .peer-row { padding:10px 12px; border-radius:10px; background:#0f1922; border:1px solid var(--border); display:flex; justify-content:space-between; }
  .logs { max-height:140px; overflow:auto; font-family:Consolas,monospace; font-size:12px; background:#090e13; padding:10px; border-radius:10px; border:1px solid var(--border); }
</style>
</head>
<body>
<div class="wrap">
  <div class="header">
    <div>
      <div class="brand">NEXLINK DESKTOP</div>
      <div id="uplinkLine" class="mono">Detecting network uplink...</div>
    </div>
    <div style="display:flex; gap:8px; align-items:center;">
      <span id="phaseBadge" class="pill">IDLE</span>
      <span id="adminBadge" class="pill">User</span>
      <span id="wintunBadge" class="pill">Wintun</span>
    </div>
  </div>

  <div class="card">
    <div style="display:grid; grid-template-columns:2fr 1fr 1fr; gap:10px;">
      <div><label>Backend Signaling Server URL (no localhost needed remotely)</label><input id="serverUrl" placeholder="https://relay.yourdomain.com"/></div>
      <div><label>Device Name</label><input id="deviceName"/></div>
      <div><label>City / Location</label><input id="locationLabel"/></div>
    </div>
  </div>

  <div class="grid">
    <div class="card">
      <h3 style="margin:0;">Share Internet (Provider)</h3>
      <div id="providerIdle">
        <button class="btn-primary" style="width:100%;" onclick="startSharing()">Share My Internet Connection</button>
      </div>
      <div id="providerActive" style="display:none; gap:10px; flex-direction:column;">
        <div class="codebox" id="sessionCodeBox">------</div>
        <div class="mono" id="joinUriBox"></div>
        <div id="pendingList"></div>
        <div id="peersList"></div>
        <button class="btn-danger" onclick="disconnectAll()">Stop Sharing</button>
      </div>
    </div>

    <div class="card">
      <h3 style="margin:0;">Receive Internet (Receiver)</h3>
      <div id="winSetupBar" style="display:flex; gap:8px; flex-wrap:wrap;">
        <button class="btn-ghost" id="btnInstallWintun" onclick="installWintun()">Auto-Install Wintun Driver</button>
        <button class="btn-ghost" id="btnElevate" onclick="elevateAdmin()">Enable Admin (UAC)</button>
      </div>
      <div id="receiverForm" style="display:flex; flex-direction:column; gap:10px;">
        <div><label>Session Code or nexlink:// Link</label><input id="joinInput" placeholder="e.g. SH42KM or nexlink://join?..."/></div>
        <div style="display:flex; gap:8px;">
          <button class="btn-blue" style="flex:1;" onclick="startReceiving()">Connect to Provider</button>
          <button class="btn-ghost" onclick="loadProviders()">Find</button>
        </div>
        <div id="providerDir" style="display:grid; gap:6px;"></div>
      </div>
      <div id="receiverActive" style="display:none; flex-direction:column; gap:8px;">
        <div class="peer-row"><strong id="recvProvName"></strong><span id="recvEndpoint" class="mono"></span></div>
        <div class="mono" id="recvTunnelIp"></div>
        <button class="btn-danger" onclick="disconnectAll()">Disconnect</button>
      </div>
    </div>
  </div>

  <div class="card">
    <div style="display:flex; justify-content:space-between; align-items:center; flex-wrap:wrap; gap:8px;">
      <div class="mono" id="statsLine">Rx: 0 B • Tx: 0 B • Active NAT Flows: 0</div>
      <div style="display:flex; gap:8px;">
        <button class="btn-ghost" onclick="probeRelay()">Test UDP Relay Ports</button>
        <button class="btn-ghost" onclick="verifyExitIp()">Verify Exit Public IP</button>
      </div>
    </div>
    <div class="mono" id="diagBanner"></div>
    <div class="logs" id="logBox"></div>
  </div>
</div>
<script>
const TOKEN = "__UI_TOKEN__";
let initLoaded = false;

async function api(path, method="GET", body=null) {
  const opts = { method, headers: { "X-Nexlink-Token": TOKEN } };
  if (body !== null) {
    opts.headers["Content-Type"] = "application/json";
    opts.body = JSON.stringify(body);
  }
  const res = await fetch(path, opts);
  const text = await res.text();
  if (!res.ok) throw new Error(text || ("HTTP " + res.status));
  return text ? JSON.parse(text) : {};
}

async function refresh() {
  try {
    const s = await api("/api/status");
    if (!initLoaded) {
      document.getElementById("serverUrl").value = s.config.serverUrl || "";
      document.getElementById("deviceName").value = s.config.deviceName || "";
      document.getElementById("locationLabel").value = s.config.locationLabel || "";
      initLoaded = true;
    }
    document.getElementById("uplinkLine").textContent =
      (s.uplink.isConnected ? ("Uplink: " + s.uplink.connectionType + " (" + s.uplink.interfaceName + ") • IPv6=" + s.uplink.supportsIpv6) : "Offline — connect Wi-Fi or Ethernet");
    document.getElementById("phaseBadge").textContent = s.phase.toUpperCase();
    document.getElementById("adminBadge").textContent = s.isAdmin ? "Admin OK" : "Standard User";
    document.getElementById("wintunBadge").textContent = s.wintunReady ? "Wintun Ready" : "Wintun Missing";
    document.getElementById("btnInstallWintun").style.display = s.wintunReady ? "none" : "inline-block";
    document.getElementById("btnElevate").style.display = s.isAdmin ? "none" : "inline-block";

    const isProv = s.role === "provider" && (s.phase === "provider_advertising" || s.phase === "provider_serving" || s.phase === "connecting");
    document.getElementById("providerIdle").style.display = isProv ? "none" : "block";
    document.getElementById("providerActive").style.display = isProv ? "flex" : "none";
    document.getElementById("sessionCodeBox").textContent = s.sessionCode || "......";
    document.getElementById("joinUriBox").textContent = s.joinUri || "";

    document.getElementById("pendingList").innerHTML = (s.pendingRequests || []).map(r =>
      '<div class="req-card"><div><strong>' + r.name + '</strong><div class="mono">' + r.platform + '</div></div>' +
      '<div style="display:flex;gap:6px;"><button class="btn-primary" onclick="respond(\'' + r.requestId + '\',true)">Approve</button>' +
      '<button class="btn-ghost" onclick="respond(\'' + r.requestId + '\',false)">Decline</button></div></div>'
    ).join("");

    document.getElementById("peersList").innerHTML = (s.activePeers || []).map(p =>
      '<div class="peer-row"><span>' + p.name + ' (' + p.platform + ')</span><span class="mono">' + p.tunnelIp + '</span></div>'
    ).join("");

    const isRecv = s.role === "receiver" && (s.phase === "receiver_waiting" || s.phase === "receiver_connected" || s.phase === "connecting");
    document.getElementById("receiverForm").style.display = isRecv ? "none" : "flex";
    document.getElementById("receiverActive").style.display = isRecv ? "flex" : "none";
    document.getElementById("recvProvName").textContent = s.providerName || ("Session " + s.sessionCode);
    document.getElementById("recvEndpoint").textContent = s.phase === "receiver_waiting" ? "Waiting approval..." : (s.endpoint || "");
    document.getElementById("recvTunnelIp").textContent = s.assignedTunnelIp ? ("Tunnel IP: " + s.assignedTunnelIp + " (" + s.forwardingMode + ")") : "";

    document.getElementById("statsLine").textContent =
      "Rx: " + s.rxBytes + " B • Tx: " + s.txBytes + " B • Active NAT Flows: " + s.activeFlows + (s.exitIp ? (" • Exit IP: " + s.exitIp) : "");
    const bannerEl = document.getElementById("diagBanner");
    if (s.lastError) {
      bannerEl.textContent = "Error: " + s.lastError;
    } else if (bannerEl.textContent.startsWith("Error: ")) {
      bannerEl.textContent = "";
    }
    document.getElementById("logBox").innerHTML = (s.logs || []).map(l => "<div>" + l + "</div>").join("");
  } catch (e) {}
}

async function startSharing() {
  try {
    await api("/api/share", "POST", {
      serverUrl: document.getElementById("serverUrl").value,
      deviceName: document.getElementById("deviceName").value,
      locationLabel: document.getElementById("locationLabel").value,
    });
  } catch (e) { document.getElementById("diagBanner").textContent = e.message; }
}
async function respond(id, approve) { await api("/api/respond", "POST", { requestId: id, approve }); }
async function startReceiving() {
  try {
    await api("/api/receive", "POST", {
      serverUrl: document.getElementById("serverUrl").value,
      joinInput: document.getElementById("joinInput").value,
      deviceName: document.getElementById("deviceName").value,
    });
  } catch (e) { document.getElementById("diagBanner").textContent = e.message; }
}
async function disconnectAll() { await api("/api/disconnect", "POST", {}); }
async function loadProviders() {
  try {
    const res = await api("/api/providers?server=" + encodeURIComponent(document.getElementById("serverUrl").value));
    document.getElementById("providerDir").innerHTML = (res.providers || []).map(p =>
      '<div class="peer-row"><div><strong>' + p.device_name + '</strong> <span class="mono">(' + p.session_code + ' • ' + p.location_label + ')</span></div>' +
      '<button class="btn-blue" onclick="document.getElementById(\'joinInput\').value=\'' + p.session_code + '\';startReceiving()">Join</button></div>'
    ).join("") || '<div class="mono">No active providers on server.</div>';
  } catch (e) { document.getElementById("diagBanner").textContent = e.message; }
}
async function installWintun() {
  try {
    const r = await api("/api/setup-wintun", "POST", {});
    document.getElementById("diagBanner").textContent = "Installed Wintun driver: " + r.path;
  } catch (e) { document.getElementById("diagBanner").textContent = "Wintun install failed: " + e.message; }
}
async function elevateAdmin() {
  try { await api("/api/elevate", "POST", {}); } catch (e) { document.getElementById("diagBanner").textContent = e.message; }
}
async function probeRelay() {
  const srv = document.getElementById("serverUrl").value;
  await api("/api/config", "POST", { serverUrl: srv, deviceName: document.getElementById("deviceName").value, locationLabel: document.getElementById("locationLabel").value });
  const r = await api("/api/diag/relay-probe");
  document.getElementById("diagBanner").textContent = r.reachable
    ? ("UDP Relay OK (" + r.host + ":" + r.port + " • " + r.latencyMs + "ms • seen as " + r.observedEndpoint + ")")
    : ("UDP Relay Probe Failed: " + r.errorMessage);
}
async function verifyExitIp() {
  try {
    const r = await api("/api/diag/exit-ip");
    document.getElementById("diagBanner").textContent = "Current Public Exit IP: " + r.ip;
  } catch (e) { document.getElementById("diagBanner").textContent = e.message; }
}
setInterval(refresh, 1000);
refresh();
</script>
</body>
</html>`
