package main

import (
	"crypto/rand"
	"encoding/binary"
	"errors"
	"fmt"
	"net"
	"time"
)

// DiscoverStunEndpoint performs a real RFC 5389 STUN Binding Request to discover
// the provider's public reflexive IP:Port mapped by NAT.
func DiscoverStunEndpoint(stunServer string, localPort int) (string, error) {
	serverAddr, err := net.ResolveUDPAddr("udp4", stunServer)
	if err != nil {
		return "", err
	}
	localAddr := &net.UDPAddr{IP: net.IPv4zero, Port: localPort}
	conn, err := net.ListenUDP("udp4", localAddr)
	if err != nil {
		conn, err = net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4zero, Port: 0})
		if err != nil {
			return "", err
		}
	}
	defer conn.Close()
	_ = conn.SetDeadline(time.Now().Add(3 * time.Second))

	txID := make([]byte, 12)
	if _, err := rand.Read(txID); err != nil {
		return "", err
	}

	req := make([]byte, 20)
	binary.BigEndian.PutUint16(req[0:2], 0x0001)     // Binding Request
	binary.BigEndian.PutUint16(req[2:4], 0)          // Length
	binary.BigEndian.PutUint32(req[4:8], 0x2112A442) // Magic Cookie
	copy(req[8:20], txID)

	if _, err := conn.WriteToUDP(req, serverAddr); err != nil {
		return "", err
	}

	buf := make([]byte, 1024)
	n, _, err := conn.ReadFromUDP(buf)
	if err != nil {
		return "", err
	}
	return parseStunResponse(buf, n)
}

func parseStunResponse(buf []byte, n int) (string, error) {
	if n < 20 {
		return "", errors.New("short STUN response")
	}

	magic := binary.BigEndian.Uint32(buf[4:8])
	pos := 20
	for pos+4 <= n {
		attrType := binary.BigEndian.Uint16(buf[pos : pos+2])
		attrLen := int(binary.BigEndian.Uint16(buf[pos+2 : pos+4]))
		pos += 4
		if pos+attrLen > n {
			break
		}
		if attrType == 0x0020 && attrLen >= 8 { // XOR-MAPPED-ADDRESS
			family := buf[pos+1]
			if family == 0x01 {
				xPort := binary.BigEndian.Uint16(buf[pos+2:pos+4]) ^ uint16(magic>>16)
				xIP := binary.BigEndian.Uint32(buf[pos+4:pos+8]) ^ magic
				ip := net.IPv4(byte(xIP>>24), byte(xIP>>16), byte(xIP>>8), byte(xIP))
				return fmt.Sprintf("%s:%d", ip.String(), xPort), nil
			}
		} else if attrType == 0x0001 && attrLen >= 8 { // MAPPED-ADDRESS
			if buf[pos+1] == 0x01 {
				port := binary.BigEndian.Uint16(buf[pos+2 : pos+4])
				ip := net.IPv4(buf[pos+4], buf[pos+5], buf[pos+6], buf[pos+7])
				return fmt.Sprintf("%s:%d", ip.String(), port), nil
			}
		}
		pos += (attrLen + 3) &^ 3
	}
	return "", errors.New("no mapped address attribute in STUN response")
}
