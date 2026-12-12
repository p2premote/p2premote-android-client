package main

/*
#include <stdint.h>
#include <stdlib.h>
typedef void (*packet_callback)(uintptr_t, const void*, int);
static inline void deliver_packet(packet_callback callback, uintptr_t context, const void *packet, int length) {
    callback(context, packet, length);
}
*/
import "C"

import (
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"strings"
	"sync"
	"unsafe"

	"github.com/tailscale/wireguard-go/conn"
	"github.com/tailscale/wireguard-go/device"
	"golang.org/x/crypto/curve25519"
)

var lock sync.Mutex
var engine *device.Device
var packets *packetTun

func jsonString(value any) *C.char { bytes, _ := json.Marshal(value); return C.CString(string(bytes)) }

//export p2p_wg_keypair
func p2p_wg_keypair() *C.char {
	var private [32]byte
	if _, err := rand.Read(private[:]); err != nil {
		return jsonString(map[string]any{"error": err.Error()})
	}
	private[0] &= 248
	private[31] &= 127
	private[31] |= 64
	public, err := curve25519.X25519(private[:], curve25519.Basepoint)
	if err != nil {
		return jsonString(map[string]any{"error": err.Error()})
	}
	return jsonString(map[string]string{"private_key": hex.EncodeToString(private[:]), "public_key": base64.StdEncoding.EncodeToString(public)})
}

//export p2p_wg_start
func p2p_wg_start(config *C.char, callback C.packet_callback, context C.uintptr_t) *C.char {
	lock.Lock()
	defer lock.Unlock()
	if engine != nil {
		return C.CString("WireGuard 已在运行")
	}
	t := newPacketTun(func(packet []byte) {
		if len(packet) > 0 {
			C.deliver_packet(callback, context, unsafe.Pointer(&packet[0]), C.int(len(packet)))
		}
	})
	d := device.NewDevice(t, conn.NewDefaultBind(), device.NewLogger(device.LogLevelError, "p2premote-ios"))
	if err := d.IpcSet(C.GoString(config)); err != nil {
		d.Close()
		return C.CString(err.Error())
	}
	if err := d.Up(); err != nil {
		d.Close()
		return C.CString(err.Error())
	}
	engine = d
	packets = t
	return nil
}

//export p2p_wg_inject
func p2p_wg_inject(packet unsafe.Pointer, size C.int) C.int {
	lock.Lock()
	t := packets
	lock.Unlock()
	if t == nil || size <= 0 || size > 65535 {
		return 0
	}
	if t.inject(C.GoBytes(packet, size)) {
		return 1
	}
	return 0
}

//export p2p_wg_status
func p2p_wg_status() *C.char {
	lock.Lock()
	defer lock.Unlock()
	if engine == nil {
		return C.CString("")
	}
	value, err := engine.IpcGet()
	if err != nil {
		return C.CString("")
	}
	// Only expose counters and handshake times; IPC also contains the private key.
	var lines []string
	for _, line := range strings.Split(value, "\n") {
		if strings.HasPrefix(line, "rx_bytes=") || strings.HasPrefix(line, "tx_bytes=") || strings.HasPrefix(line, "last_handshake_time_sec=") {
			lines = append(lines, line)
		}
	}
	return C.CString(strings.Join(lines, "\n"))
}

//export p2p_wg_stop
func p2p_wg_stop() {
	lock.Lock()
	defer lock.Unlock()
	if engine != nil {
		engine.Close()
		engine = nil
		packets = nil
	}
}

//export p2p_wg_free
func p2p_wg_free(value *C.char) { C.free(unsafe.Pointer(value)) }

func main() {}
