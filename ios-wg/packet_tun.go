package main

import (
	"io"
	"os"
	"sync"

	"github.com/tailscale/wireguard-go/tun"
)

// packetTun connects wireguard-go to NEPacketTunnelFlow's packet API.
type packetTun struct {
	incoming chan []byte
	done     chan struct{}
	events   chan tun.Event
	once     sync.Once
	deliver  func([]byte)
}

func newPacketTun(deliver func([]byte)) *packetTun {
	return &packetTun{incoming: make(chan []byte, 256), done: make(chan struct{}), events: make(chan tun.Event), deliver: deliver}
}
func (t *packetTun) inject(packet []byte) bool {
	select {
	case <-t.done:
		return false
	default:
	}
	select {
	case t.incoming <- append([]byte(nil), packet...):
		return true
	case <-t.done:
		return false
	default:
		return false
	}
}
func (t *packetTun) Read(bufs [][]byte, sizes []int, offset int) (int, error) {
	select {
	case <-t.done:
		return 0, os.ErrClosed
	case packet := <-t.incoming:
		if len(bufs[0])-offset < len(packet) {
			return 0, io.ErrShortBuffer
		}
		sizes[0] = copy(bufs[0][offset:], packet)
		return 1, nil
	}
}
func (t *packetTun) Write(bufs [][]byte, offset int) (int, error) {
	for i, packet := range bufs {
		select {
		case <-t.done:
			return i, os.ErrClosed
		default:
		}
		t.deliver(packet[offset:])
	}
	return len(bufs), nil
}
func (t *packetTun) Close() error             { t.once.Do(func() { close(t.done); close(t.events) }); return nil }
func (t *packetTun) File() *os.File           { return nil }
func (t *packetTun) MTU() (int, error)        { return 1280, nil }
func (t *packetTun) Name() (string, error)    { return "p2premote-ios", nil }
func (t *packetTun) Events() <-chan tun.Event { return t.events }
func (t *packetTun) BatchSize() int           { return 1 }
