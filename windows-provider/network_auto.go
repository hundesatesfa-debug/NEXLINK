package main

import (
	"archive/zip"
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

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

func extractURLHost(rawURL string) string {
	trimmed := strings.TrimSpace(rawURL)
	if trimmed == "" {
		return ""
	}
	u, err := url.Parse(trimmed)
	if err != nil || u.Hostname() == "" {
		return ""
	}
	return u.Hostname()
}

func resolveHostIPv4(host string) string {
	trimmed := strings.TrimSpace(host)
	if trimmed == "" {
		return ""
	}
	if ip := net.ParseIP(trimmed); ip != nil {
		if v4 := ip.To4(); v4 != nil {
			return v4.String()
		}
		return ""
	}
	ips, err := net.LookupIP(trimmed)
	if err != nil {
		return ""
	}
	for _, ip := range ips {
		if v4 := ip.To4(); v4 != nil {
			return v4.String()
		}
	}
	return ""
}

func parseWindowsDefaultGateway(routePrintOutput string) string {
	for _, line := range strings.Split(routePrintOutput, "\n") {
		fields := strings.Fields(strings.TrimSpace(line))
		// route print -4 Active Routes row: 0.0.0.0   0.0.0.0   <Gateway>   <Interface>   <Metric>
		if len(fields) >= 5 && fields[0] == "0.0.0.0" && fields[1] == "0.0.0.0" {
			gw := fields[2]
			if gw != "On-link" && gw != "10.66.0.1" && net.ParseIP(gw) != nil {
				return gw
			}
		}
	}
	return ""
}

func detectWindowsDefaultGateway() string {
	if runtime.GOOS != "windows" {
		return ""
	}
	out, err := exec.Command("route", "print", "-4", "0.0.0.0").Output()
	if err != nil {
		return ""
	}
	return parseWindowsDefaultGateway(string(out))
}

type UplinkSummary struct {
	IsConnected    bool   `json:"isConnected"`
	ConnectionType string `json:"connectionType"`
	InterfaceName  string `json:"interfaceName"`
	SupportsIPv6   bool   `json:"supportsIpv6"`
}

type PersistedConfig struct {
	ServerURL     string `json:"serverUrl"`
	DeviceName    string `json:"deviceName"`
	LocationLabel string `json:"locationLabel"`
}

type RelayProbeSummary struct {
	Reachable        bool   `json:"reachable"`
	Host             string `json:"host,omitempty"`
	Port             int    `json:"port,omitempty"`
	ObservedEndpoint string `json:"observedEndpoint,omitempty"`
	LatencyMs        int64  `json:"latencyMs,omitempty"`
	ErrorMessage     string `json:"errorMessage,omitempty"`
}

func normalizeSignalWSUrl(raw string) string {
	trimmed := strings.TrimRight(strings.TrimSpace(raw), "/")
	if trimmed == "" {
		return ""
	}
	switch {
	case strings.HasPrefix(trimmed, "ws://"), strings.HasPrefix(trimmed, "wss://"):
		return trimmed
	case strings.HasPrefix(trimmed, "http://"):
		return "ws://" + strings.TrimPrefix(trimmed, "http://")
	case strings.HasPrefix(trimmed, "https://"):
		return "wss://" + strings.TrimPrefix(trimmed, "https://")
	default:
		return "wss://" + trimmed
	}
}

func normalizeSignalHTTPUrl(raw string) string {
	trimmed := strings.TrimRight(strings.TrimSpace(raw), "/")
	if trimmed == "" {
		return ""
	}
	switch {
	case strings.HasPrefix(trimmed, "http://"), strings.HasPrefix(trimmed, "https://"):
		return trimmed
	case strings.HasPrefix(trimmed, "ws://"):
		return "http://" + strings.TrimPrefix(trimmed, "ws://")
	case strings.HasPrefix(trimmed, "wss://"):
		return "https://" + strings.TrimPrefix(trimmed, "wss://")
	default:
		return "https://" + trimmed
	}
}

func parseJoinPayload(input string) (string, string, bool) {
	trimmed := strings.TrimSpace(input)
	if trimmed == "" {
		return "", "", false
	}
	if strings.HasPrefix(strings.ToLower(trimmed), "nexlink://") {
		u, err := url.Parse(trimmed)
		if err != nil {
			return "", "", false
		}
		code := strings.ToUpper(strings.TrimSpace(u.Query().Get("code")))
		server := strings.TrimSpace(u.Query().Get("server"))
		if len(code) < 4 {
			return "", "", false
		}
		return code, server, true
	}
	if strings.HasPrefix(trimmed, "{") {
		var obj map[string]string
		if err := json.Unmarshal([]byte(trimmed), &obj); err == nil {
			code := strings.ToUpper(strings.TrimSpace(obj["code"]))
			server := strings.TrimSpace(obj["server"])
			if len(code) >= 4 {
				return code, server, true
			}
		}
	}
	clean := strings.ToUpper(trimmed)
	if len(clean) >= 4 && len(clean) <= 12 && !strings.ContainsAny(clean, " :/?&=") {
		return clean, "", true
	}
	return "", "", false
}

// detectActiveWindowsUplink inspects live network interfaces and outbound routes without sending traffic.
func detectActiveWindowsUplink() UplinkSummary {
	summary := UplinkSummary{
		ConnectionType: "Offline",
		InterfaceName:  "—",
	}

	var ipv4RouteIface *net.Interface
	if conn, err := net.DialTimeout("udp4", "1.1.1.1:80", 500*time.Millisecond); err == nil {
		localIP := conn.LocalAddr().(*net.UDPAddr).IP
		_ = conn.Close()
		summary.IsConnected = true
		ipv4RouteIface = findInterfaceByIP(localIP)
	}

	if conn6, err := net.DialTimeout("udp6", "[2606:4700:4700::1111]:80", 500*time.Millisecond); err == nil {
		localIP := conn6.LocalAddr().(*net.UDPAddr).IP
		_ = conn6.Close()
		if !localIP.IsLinkLocalUnicast() && !localIP.IsPrivate() {
			summary.SupportsIPv6 = true
		}
		summary.IsConnected = true
		if ipv4RouteIface == nil {
			ipv4RouteIface = findInterfaceByIP(localIP)
		}
	}

	if ipv4RouteIface != nil {
		summary.InterfaceName = ipv4RouteIface.Name
		summary.ConnectionType = classifyInterfaceName(ipv4RouteIface.Name)
		return summary
	}

	ifaces, err := net.Interfaces()
	if err != nil {
		return summary
	}
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		lower := strings.ToLower(iface.Name)
		if strings.Contains(lower, "wintun") || strings.Contains(lower, "nexlink") || strings.Contains(lower, "vethernet") {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil || len(addrs) == 0 {
			continue
		}
		for _, a := range addrs {
			if ipNet, ok := a.(*net.IPNet); ok && !ipNet.IP.IsLoopback() && !ipNet.IP.IsLinkLocalUnicast() {
				summary.IsConnected = true
				summary.InterfaceName = iface.Name
				summary.ConnectionType = classifyInterfaceName(iface.Name)
				if ipNet.IP.To4() == nil {
					summary.SupportsIPv6 = true
				}
				return summary
			}
		}
	}
	return summary
}

func findInterfaceByIP(target net.IP) *net.Interface {
	if target == nil {
		return nil
	}
	ifaces, err := net.Interfaces()
	if err != nil {
		return nil
	}
	for i := range ifaces {
		addrs, err := ifaces[i].Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			if ipNet, ok := a.(*net.IPNet); ok && ipNet.IP.Equal(target) {
				return &ifaces[i]
			}
		}
	}
	return nil
}

func classifyInterfaceName(name string) string {
	lower := strings.ToLower(name)
	switch {
	case strings.Contains(lower, "wi-fi") || strings.Contains(lower, "wifi") || strings.Contains(lower, "wlan"):
		return "Wi-Fi"
	case strings.Contains(lower, "cellular") || strings.Contains(lower, "mobile") || strings.Contains(lower, "lte") || strings.Contains(lower, "wwan"):
		return "Mobile Data"
	case strings.Contains(lower, "eth") || strings.Contains(lower, "local area") || strings.Contains(lower, "en"):
		return "Ethernet"
	default:
		return "Network Uplink"
	}
}

func configFilePath() string {
	dir, err := os.UserConfigDir()
	if err != nil || dir == "" {
		dir = "."
	}
	return filepath.Join(dir, "NEXLINK", "config.json")
}

func loadSavedConfig() PersistedConfig {
	host, _ := os.Hostname()
	if host == "" {
		host = "Windows-Gateway"
	}
	cfg := PersistedConfig{
		DeviceName:    host,
		LocationLabel: "Shashamane, ET",
	}
	raw, err := os.ReadFile(configFilePath())
	if err == nil {
		_ = json.Unmarshal(raw, &cfg)
	}
	if cfg.DeviceName == "" {
		cfg.DeviceName = host
	}
	if cfg.LocationLabel == "" {
		cfg.LocationLabel = "Shashamane, ET"
	}
	return cfg
}

func saveConfig(cfg PersistedConfig) error {
	p := configFilePath()
	if err := os.MkdirAll(filepath.Dir(p), 0700); err != nil {
		return err
	}
	raw, err := json.MarshalIndent(cfg, "", "  ")
	if err != nil {
		return err
	}
	return os.WriteFile(p, raw, 0600)
}

func wintunDllStatus() (found bool, path string) {
	exePath, err := os.Executable()
	if err == nil {
		candidate := filepath.Join(filepath.Dir(exePath), "wintun.dll")
		if info, serr := os.Stat(candidate); serr == nil && info.Size() > 1024 {
			return true, candidate
		}
	}
	if info, serr := os.Stat("wintun.dll"); serr == nil && info.Size() > 1024 {
		return true, "wintun.dll"
	}
	if runtime.GOOS == "windows" {
		sysRoot := os.Getenv("SystemRoot")
		if sysRoot != "" {
			sysDll := filepath.Join(sysRoot, "System32", "wintun.dll")
			if info, serr := os.Stat(sysDll); serr == nil && info.Size() > 1024 {
				return true, sysDll
			}
		}
	}
	return false, ""
}

// ensureWintunDll automatically downloads the official Wintun 0.14.1 driver archive over HTTPS
// and extracts the matching architecture DLL beside nexlink-gateway.exe if missing.
func ensureWintunDll() (string, error) {
	if ok, path := wintunDllStatus(); ok {
		return path, nil
	}

	archDir := "amd64"
	switch runtime.GOARCH {
	case "arm64":
		archDir = "arm64"
	case "386":
		archDir = "x86"
	}
	targetRel := fmt.Sprintf("wintun/bin/%s/wintun.dll", archDir)

	client := &http.Client{Timeout: 30 * time.Second}
	resp, err := client.Get("https://www.wintun.net/builds/wintun-0.14.1.zip")
	if err != nil {
		return "", fmt.Errorf("download wintun: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return "", fmt.Errorf("wintun download HTTP %d", resp.StatusCode)
	}
	zipBytes, err := io.ReadAll(io.LimitReader(resp.Body, 16*1024*1024))
	if err != nil {
		return "", err
	}

	zr, err := zip.NewReader(bytes.NewReader(zipBytes), int64(len(zipBytes)))
	if err != nil {
		return "", fmt.Errorf("corrupt wintun zip: %w", err)
	}

	for _, f := range zr.File {
		if strings.EqualFold(f.Name, targetRel) {
			rc, err := f.Open()
			if err != nil {
				return "", err
			}
			dllBytes, err := io.ReadAll(io.LimitReader(rc, 4*1024*1024))
			_ = rc.Close()
			if err != nil {
				return "", err
			}
			if len(dllBytes) < 1024 || dllBytes[0] != 'M' || dllBytes[1] != 'Z' {
				return "", errors.New("downloaded wintun.dll failed PE header check")
			}

			destDir := "."
			if exePath, eerr := os.Executable(); eerr == nil {
				destDir = filepath.Dir(exePath)
			}
			destPath := filepath.Join(destDir, "wintun.dll")
			if err := os.WriteFile(destPath, dllBytes, 0755); err != nil {
				return "", fmt.Errorf("write wintun.dll: %w", err)
			}
			return destPath, nil
		}
	}
	return "", fmt.Errorf("archive missing %s", targetRel)
}

func probeUdpRelay(serverRaw string) RelayProbeSummary {
	httpBase := normalizeSignalHTTPUrl(serverRaw)
	if httpBase == "" {
		return RelayProbeSummary{ErrorMessage: "Backend URL not configured"}
	}
	client := &http.Client{Timeout: 6 * time.Second}
	start := time.Now()
	resp, err := client.Get(httpBase + "/api/relay-probe")
	if err != nil {
		return RelayProbeSummary{ErrorMessage: err.Error()}
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return RelayProbeSummary{ErrorMessage: fmt.Sprintf("HTTP %d", resp.StatusCode)}
	}
	var ticket struct {
		Host  string `json:"host"`
		Port  int    `json:"port"`
		Nonce string `json:"nonce"`
	}
	if err := json.NewDecoder(resp.Body).Decode(&ticket); err != nil {
		return RelayProbeSummary{ErrorMessage: err.Error()}
	}

	udpAddr, err := net.ResolveUDPAddr("udp4", fmt.Sprintf("%s:%d", ticket.Host, ticket.Port))
	if err != nil {
		return RelayProbeSummary{Host: ticket.Host, Port: ticket.Port, ErrorMessage: err.Error()}
	}
	conn, err := net.DialUDP("udp4", nil, udpAddr)
	if err != nil {
		return RelayProbeSummary{Host: ticket.Host, Port: ticket.Port, ErrorMessage: err.Error()}
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(3 * time.Second))

	msg := []byte("NEXLINK_PROBE:" + ticket.Nonce)
	if _, err := conn.Write(msg); err != nil {
		return RelayProbeSummary{Host: ticket.Host, Port: ticket.Port, ErrorMessage: err.Error()}
	}
	buf := make([]byte, 512)
	n, err := conn.Read(buf)
	if err != nil || !strings.HasPrefix(string(buf[:n]), "NEXLINK_PROBE_OK:"+ticket.Nonce) {
		return RelayProbeSummary{
			Host:         ticket.Host,
			Port:         ticket.Port,
			ErrorMessage: fmt.Sprintf("No UDP echo from %s:%d (check firewall 41000-41200/udp)", ticket.Host, ticket.Port),
		}
	}

	latency := time.Since(start).Milliseconds()
	vresp, verr := client.Get(httpBase + "/api/relay-probe/" + ticket.Nonce)
	observed := ""
	if verr == nil {
		defer vresp.Body.Close()
		var vr struct {
			Verified         bool   `json:"verified"`
			ObservedEndpoint string `json:"observed_endpoint"`
		}
		_ = json.NewDecoder(vresp.Body).Decode(&vr)
		observed = vr.ObservedEndpoint
	}
	return RelayProbeSummary{
		Reachable:        true,
		Host:             ticket.Host,
		Port:             ticket.Port,
		ObservedEndpoint: observed,
		LatencyMs:        latency,
	}
}

func verifyPublicExitIP(serverRaw string) (string, error) {
	client := &http.Client{Timeout: 6 * time.Second}
	if httpBase := normalizeSignalHTTPUrl(serverRaw); httpBase != "" {
		if resp, err := client.Get(httpBase + "/api/ip"); err == nil {
			defer resp.Body.Close()
			if resp.StatusCode == http.StatusOK {
				var out struct {
					IP string `json:"ip"`
				}
				if json.NewDecoder(resp.Body).Decode(&out) == nil && out.IP != "" {
					return out.IP, nil
				}
			}
		}
	}
	resp, err := client.Get("https://api.ipify.org")
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	body, err := io.ReadAll(io.LimitReader(resp.Body, 128))
	if err != nil {
		return "", err
	}
	ip := strings.TrimSpace(string(body))
	if ip == "" {
		return "", errors.New("empty IP response")
	}
	return ip, nil
}
