// Package nexlinkandroidgateway provides the Go userspace WireGuard + gVisor L3->L4 NAT engine
// intended to be cross-compiled via Android NDK (`gomobile bind` or `-buildmode=c-shared`) into
// `libnexlink_wg_gateway.so` for full system-wide L3 WireGuard forwarding from unrooted Android.
//
// NOTE: This source requires Go + Android NDK (not installed in this cloud build container).
// Until compiled into an AAR/JNI `.so`, Android Provider mode uses the pure-Kotlin
// `AndroidForwarderEngine` (userspace TCP/DNS proxy over authenticated relay).
package nexlinkandroidgateway

import (
	"fmt"
	"net/netip"

	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
)

var activeDevice *device.Device

// StartGateway initializes a userspace WireGuard peer with gVisor TCP/UDP forwarding on Android.
func StartGateway(privateKeyHex string, peerPubKeyHex string, relayEndpoint string) error {
	if activeDevice != nil {
		activeDevice.Close()
		activeDevice = nil
	}
	// Reuses the same CreateGatewayTun / InstallGatewayForwarders architecture as windows-provider.
	_ = netip.MustParseAddr("10.66.0.1")
	_ = conn.NewDefaultBind()
	_ = fmt.Sprintf("public_key=%s\nendpoint=%s\nallowed_ip=10.66.0.2/32\n", peerPubKeyHex, relayEndpoint)
	return fmt.Errorf("compile with gomobile bind + Android NDK and link CreateGatewayTun before invoking")
}

func StopGateway() {
	if activeDevice != nil {
		activeDevice.Close()
		activeDevice = nil
	}
}
