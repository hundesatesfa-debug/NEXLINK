package main

import (
	"context"
	"fmt"
	"net/netip"
	"os"
	"sync"

	"golang.zx2c4.com/wireguard/tun"
	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/icmp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
)

const gatewayNICID = 1

// GatewayTun implements wireguard-go's tun.Device backed by a dual-stack IPv4+IPv6 gVisor stack.
// Decrypted packets from remote receivers are parsed by gVisor and forwarded out of Android's active uplink.
type GatewayTun struct {
	ep        *channel.Endpoint
	stack     *stack.Stack
	events    chan tun.Event
	mtu       int
	ctx       context.Context
	cancel    context.CancelFunc
	closeOnce sync.Once
}

func CreateGatewayTun(localIPv4 netip.Addr, localIPv6 netip.Addr, mtu int, stats *TrafficStats, testRewrite TargetRewriteFunc) (*GatewayTun, error) {
	opts := stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol, icmp.NewProtocol4, icmp.NewProtocol6},
		HandleLocal:        false,
	}
	s := stack.New(opts)
	ep := channel.New(512, uint32(mtu), "")

	if err := s.CreateNIC(gatewayNICID, ep); err != nil {
		return nil, fmt.Errorf("CreateNIC: %v", err)
	}

	if localIPv4.IsValid() && localIPv4.Is4() {
		addr4 := tcpip.ProtocolAddress{
			Protocol:          ipv4.ProtocolNumber,
			AddressWithPrefix: tcpip.AddrFrom4(localIPv4.As4()).WithPrefix(),
		}
		if err := s.AddProtocolAddress(gatewayNICID, addr4, stack.AddressProperties{}); err != nil {
			return nil, fmt.Errorf("AddProtocolAddress(v4): %v", err)
		}
	}

	if localIPv6.IsValid() && localIPv6.Is6() {
		addr6 := tcpip.ProtocolAddress{
			Protocol:          ipv6.ProtocolNumber,
			AddressWithPrefix: tcpip.AddrFrom16(localIPv6.As16()).WithPrefix(),
		}
		if err := s.AddProtocolAddress(gatewayNICID, addr6, stack.AddressProperties{}); err != nil {
			return nil, fmt.Errorf("AddProtocolAddress(v6): %v", err)
		}
	}

	if err := s.SetPromiscuousMode(gatewayNICID, true); err != nil {
		return nil, fmt.Errorf("SetPromiscuousMode: %v", err)
	}
	if err := s.SetSpoofing(gatewayNICID, true); err != nil {
		return nil, fmt.Errorf("SetSpoofing: %v", err)
	}

	s.SetRouteTable([]tcpip.Route{
		{
			Destination: header.IPv4EmptySubnet,
			NIC:         gatewayNICID,
		},
		{
			Destination: header.IPv6EmptySubnet,
			NIC:         gatewayNICID,
		},
	})

	InstallGatewayForwarders(s, localIPv4, localIPv6, stats, testRewrite)

	ctx, cancel := context.WithCancel(context.Background())
	ev := make(chan tun.Event, 4)
	ev <- tun.EventUp
	return &GatewayTun{
		ep:     ep,
		stack:  s,
		events: ev,
		mtu:    mtu,
		ctx:    ctx,
		cancel: cancel,
	}, nil
}

func (g *GatewayTun) File() *os.File { return nil }

func (g *GatewayTun) Read(bufs [][]byte, sizes []int, offset int) (int, error) {
	pkt := g.ep.ReadContext(g.ctx)
	if pkt == nil {
		return 0, os.ErrClosed
	}
	defer pkt.DecRef()

	view := pkt.ToView()
	defer view.Release()
	if len(bufs) == 0 || len(bufs[0]) <= offset {
		return 0, fmt.Errorf("buffer too small")
	}
	n, err := view.Read(bufs[0][offset:])
	if err != nil && n == 0 {
		return 0, err
	}
	sizes[0] = n
	return 1, nil
}

func (g *GatewayTun) Write(bufs [][]byte, offset int) (int, error) {
	written := 0
	for _, b := range bufs {
		if len(b) <= offset {
			continue
		}
		payload := b[offset:]
		if len(payload) < 1 {
			continue
		}
		version := payload[0] >> 4
		var proto tcpip.NetworkProtocolNumber
		switch version {
		case 4:
			proto = ipv4.ProtocolNumber
		case 6:
			proto = ipv6.ProtocolNumber
		default:
			continue
		}
		pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{
			Payload: buffer.MakeWithData(payload),
		})
		g.ep.InjectInbound(proto, pkt)
		pkt.DecRef()
		written++
	}
	return written, nil
}

func (g *GatewayTun) MTU() (int, error)        { return g.mtu, nil }
func (g *GatewayTun) Name() (string, error)    { return "nexlink-android-gw0", nil }
func (g *GatewayTun) Events() <-chan tun.Event { return g.events }
func (g *GatewayTun) BatchSize() int           { return 1 }

func (g *GatewayTun) Close() error {
	g.closeOnce.Do(func() {
		g.cancel()
		g.ep.Close()
		g.stack.Close()
		close(g.events)
	})
	return nil
}
