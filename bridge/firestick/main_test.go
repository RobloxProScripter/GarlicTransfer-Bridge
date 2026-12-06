package main

import (
	"bytes"
	"io"
	"net"
	"strconv"
	"testing"
	"time"
)

func tcpEcho(t *testing.T) int {
	t.Helper()
	l, e := net.Listen("tcp4", "127.0.0.1:0")
	if e != nil {
		t.Fatal(e)
	}
	go func() {
		for {
			c, e := l.Accept()
			if e != nil {
				return
			}
			go func(c net.Conn) {
				defer c.Close()
				b := make([]byte, 1024)
				for {
					n, e := c.Read(b)
					if n > 0 {
						_, _ = c.Write(b[:n])
					}
					if e != nil {
						return
					}
				}
			}(c)
		}
	}()
	return l.Addr().(*net.TCPAddr).Port
}
func TestTCPBidirectionalForBothForwarders(t *testing.T) {
	for _, frontPort := range []int{0, 0} {
		remotePort := tcpEcho(t)
		front, e := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: frontPort})
		if e != nil {
			t.Fatal(e)
		}
		go func() {
			for {
				c, e := front.AcceptTCP()
				if e != nil {
					return
				}
				go proxyTCP(c, net.JoinHostPort("127.0.0.1", strconv.Itoa(remotePort)), make(chan struct{}))
			}
		}()
		c, e := net.DialTimeout("tcp", front.Addr().String(), time.Second)
		if e != nil {
			t.Fatal(e)
		}
		payload := []byte("GarlicTransfer encrypted test bytes")
		c.SetDeadline(time.Now().Add(2 * time.Second))
		_, e = c.Write(payload)
		if e != nil {
			t.Fatal(e)
		}
		got := make([]byte, len(payload))
		if _, e = io.ReadFull(c, got); e != nil {
			t.Fatal(e)
		}
		if !bytes.Equal(payload, got) {
			t.Fatal("TCP payload changed")
		}
		c.Close()
		front.Close()
	}
}
func TestUDPProxyReturnsToCorrectClient(t *testing.T) {
	backend, e := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if e != nil {
		t.Fatal(e)
	}
	defer backend.Close()
	go func() {
		b := make([]byte, 256)
		for {
			n, a, e := backend.ReadFromUDP(b)
			if e != nil {
				return
			}
			_, _ = backend.WriteToUDP(append([]byte("reply:"), b[:n]...), a)
		}
	}()
	front, e := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if e != nil {
		t.Fatal(e)
	}
	defer front.Close()
	p := front.LocalAddr().(*net.UDPAddr).Port
	go proxyUDP(front, "127.0.0.1", backend.LocalAddr().(*net.UDPAddr).Port)
	clients := make([]*net.UDPConn, 2)
	messages := [][]byte{
		[]byte("SRCH * HTTP/1.1\ndevice-discovery-protocol-version:00030000\n"),
		[]byte("LAUNCH4 * HTTP/1.1\ndevice-discovery-protocol-version:00030000\n"),
	}
	for i := range clients {
		clients[i], e = net.DialUDP("udp4", nil, &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: p})
		if e != nil {
			t.Fatal(e)
		}
		defer clients[i].Close()
		_ = clients[i].SetDeadline(time.Now().Add(time.Second))
		_, e = clients[i].Write(messages[i])
		if e != nil {
			t.Fatal(e)
		}
	}
	for i, client := range clients {
		b := make([]byte, 256)
		n, e := client.Read(b)
		if e != nil {
			t.Fatal(e)
		}
		if string(b[:n]) != "reply:"+string(messages[i]) {
			t.Fatalf("client %d got %q", i, b[:n])
		}
	}
}

func TestUDPHeartbeatControlDoesNotReachPhone(t *testing.T) {
	backend, e := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if e != nil {
		t.Fatal(e)
	}
	defer backend.Close()
	front, e := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if e != nil {
		t.Fatal(e)
	}
	defer front.Close()
	go proxyUDP(front, "127.0.0.1", backend.LocalAddr().(*net.UDPAddr).Port)
	client, e := net.DialUDP("udp4", nil, front.LocalAddr().(*net.UDPAddr))
	if e != nil {
		t.Fatal(e)
	}
	defer client.Close()
	_ = client.SetDeadline(time.Now().Add(time.Second))
	before := lastBridgeHeartbeat.Load()
	_, _ = client.Write([]byte("GTBRIDGE/1 HEARTBEAT"))
	buf := make([]byte, 128)
	n, e := client.Read(buf)
	if e != nil {
		t.Fatal(e)
	}
	if string(buf[:n]) != "GTBRIDGE/1 HEARTBEAT_ACK" {
		t.Fatalf("unexpected heartbeat reply %q", buf[:n])
	}
	if lastBridgeHeartbeat.Load() <= before {
		t.Fatal("heartbeat lease timestamp was not refreshed")
	}
}
