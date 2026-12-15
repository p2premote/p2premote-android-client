package main

import (
	"bytes"
	"os"
	"testing"
)

func TestPacketTunCopiesInputAndPreservesPacketBoundaries(t *testing.T) {
	var delivered []byte
	tun := newPacketTun(func(packet []byte) { delivered = append([]byte(nil), packet...) })
	defer tun.Close()
	source := []byte{0x45, 1, 2, 3}
	if !tun.inject(source) {
		t.Fatal("inject failed")
	}
	source[1] = 9
	bufs := [][]byte{make([]byte, 64)}
	sizes := make([]int, 1)
	if count, err := tun.Read(bufs, sizes, 8); count != 1 || err != nil {
		t.Fatalf("read: %d %v", count, err)
	}
	if !bytes.Equal(bufs[0][8:8+sizes[0]], []byte{0x45, 1, 2, 3}) {
		t.Fatal("input was not copied")
	}
	if count, err := tun.Write([][]byte{{0, 0, 0x45, 4}}, 2); count != 1 || err != nil {
		t.Fatalf("write: %d %v", count, err)
	}
	if !bytes.Equal(delivered, []byte{0x45, 4}) {
		t.Fatal("write offset was not applied")
	}
}
func TestPacketTunCloseUnblocksRead(t *testing.T) {
	tun := newPacketTun(func([]byte) {})
	tun.Close()
	tun.Close()
	if _, err := tun.Read([][]byte{make([]byte, 64)}, []int{0}, 0); err != os.ErrClosed {
		t.Fatalf("read after close: %v", err)
	}
	if tun.inject([]byte{1}) {
		t.Fatal("closed device accepted packet")
	}
}
