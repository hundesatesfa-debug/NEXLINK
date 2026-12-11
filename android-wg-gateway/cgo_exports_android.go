//go:build android && cgo

package main

/*
#cgo LDFLAGS: -landroid -llog
#include <stdlib.h>
#include "netbind.h"
*/
import "C"

import (
	"fmt"
	"strings"
	"unsafe"
)

func init() {
	bindRawSocketFn = func(fd int) int {
		return int(C.nexlink_bind_fd(C.int(fd)))
	}
}

//export NexlinkSetNetworkHandle
func NexlinkSetNetworkHandle(handle C.int64_t) {
	C.nexlink_set_net_handle(handle)
}

//export NexlinkFreeString
func NexlinkFreeString(s *C.char) {
	if s != nil {
		C.free(unsafe.Pointer(s))
	}
}

//export NexlinkStartGateway
func NexlinkStartGateway(
	cPrivHex *C.char,
	cPeerPubHex *C.char,
	cEndpoint *C.char,
	listenPort C.int,
	cAllowedIPs *C.char,
	cLocalIPv4 *C.char,
	cLocalIPv6 *C.char,
) *C.char {
	err := startGatewayGo(
		strings.TrimSpace(C.GoString(cPrivHex)),
		strings.TrimSpace(C.GoString(cPeerPubHex)),
		strings.TrimSpace(C.GoString(cEndpoint)),
		int(listenPort),
		strings.TrimSpace(C.GoString(cAllowedIPs)),
		strings.TrimSpace(C.GoString(cLocalIPv4)),
		strings.TrimSpace(C.GoString(cLocalIPv6)),
	)
	if err != nil {
		return C.CString(err.Error())
	}
	return nil
}

//export NexlinkUpdatePeer
func NexlinkUpdatePeer(cPeerPubHex *C.char, cEndpoint *C.char, cAllowedIPs *C.char) *C.char {
	err := updatePeerGo(
		strings.TrimSpace(C.GoString(cPeerPubHex)),
		strings.TrimSpace(C.GoString(cEndpoint)),
		strings.TrimSpace(C.GoString(cAllowedIPs)),
	)
	if err != nil {
		return C.CString(err.Error())
	}
	return nil
}

//export NexlinkRemovePeer
func NexlinkRemovePeer(cPeerPubHex *C.char) *C.char {
	err := removePeerGo(strings.TrimSpace(C.GoString(cPeerPubHex)))
	if err != nil {
		return C.CString(err.Error())
	}
	return nil
}

//export NexlinkStopGateway
func NexlinkStopGateway() {
	gwMu.Lock()
	defer gwMu.Unlock()
	stopLocked()
}

//export NexlinkGetStats
func NexlinkGetStats(outRx *C.uint64_t, outTx *C.uint64_t, outFlows *C.int64_t, outRunning *C.int) {
	gwMu.Lock()
	running := 0
	if gwActive {
		running = 1
	}
	gwMu.Unlock()

	if outRx != nil {
		*outRx = C.uint64_t(gwStats.RxBytes.Load())
	}
	if outTx != nil {
		*outTx = C.uint64_t(gwStats.TxBytes.Load())
	}
	if outFlows != nil {
		*outFlows = C.int64_t(gwStats.ActiveFlows.Load())
	}
	if outRunning != nil {
		*outRunning = C.int(running)
	}
}

//export NexlinkRunSelfTest
func NexlinkRunSelfTest() *C.char {
	if err := runNativePacketPipelineTest(); err != nil {
		return C.CString(fmt.Sprintf("ERR: %v", err))
	}
	return C.CString("OK: dual-stack gVisor TUN + UDP datagram + LAN isolation verified")
}
