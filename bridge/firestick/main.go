// garlic-bridge is a small, dependency-free TCP/UDP forwarder for rooted Fire OS.
// It deliberately accepts only fixed ports and a phone endpoint; it has no shell API.
package main

import (
	"errors"
	"flag"
	"fmt"
	"io"
	"net"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

const pidFile = "/data/local/tmp/garlic-bridge.pid"
const readyFile = "/data/local/tmp/garlic-bridge.ready"

func main() {
	if len(os.Args) < 2 {
		usage()
	}
	switch os.Args[1] {
	case "run":
		fs := flag.NewFlagSet("run", flag.ExitOnError)
		phone := fs.String("phone", "", "phone LAN IPv4 address")
		ports := fs.String("phone-ports", "11004,11005,11006", "fixed phone-side ports")
		lease := fs.Int("lease", 0, "stop unless phone heartbeat arrives within this many seconds (0 disables lease)")
		_ = fs.Parse(os.Args[2:])
		if net.ParseIP(*phone) == nil {
			fatal("--phone must be an IPv4 or IPv6 literal")
		}
		parsed := strings.Split(*ports, ",")
		if len(parsed) != 3 {
			fatal("--phone-ports must contain exactly three ports")
		}
		p := [3]int{}
		for i, s := range parsed {
			n, e := strconv.Atoi(s)
			if e != nil || n < 1 || n > 65535 {
				fatal("invalid phone port")
			}
			p[i] = n
		}
		if *lease < 0 || (*lease > 0 && *lease < 30) {
			fatal("--lease must be 0 or at least 30 seconds")
		}
		if e := run(*phone, p, time.Duration(*lease)*time.Second); e != nil {
			fatal(e.Error())
		}
	case "status":
		if status() != nil {
			os.Exit(1)
		}
		fmt.Println("running: tcp/1004 tcp/1005 udp/1006")
	case "stop":
		if e := stop(); e != nil {
			fatal(e.Error())
		}
		fmt.Println("stopped")
	default:
		usage()
	}
}
func usage() {
	fmt.Fprintln(os.Stderr, "usage: garlic-bridge run --phone IPv4 [--phone-ports 11004,11005,11006] | status | stop")
	os.Exit(2)
}
func fatal(s string) { fmt.Fprintln(os.Stderr, "garlic-bridge:", s); os.Exit(1) }

func run(phone string, high [3]int, lease time.Duration) error {
	ip := net.ParseIP(phone)
	if ip == nil {
		return errors.New("invalid phone IP")
	}
	cmd, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4zero, Port: 1004})
	if err != nil {
		return fmt.Errorf("bind tcp/1004: %w", err)
	}
	data, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4zero, Port: 1005})
	if err != nil {
		cmd.Close()
		return fmt.Errorf("bind tcp/1005: %w", err)
	}
	udpAddr := &net.UDPAddr{IP: net.IPv4zero, Port: 1006}
	udp, err := net.ListenUDP("udp4", udpAddr)
	if err != nil {
		cmd.Close()
		data.Close()
		return fmt.Errorf("bind udp/1006: %w", err)
	}
	_ = os.WriteFile(readyFile, []byte(strconv.Itoa(os.Getpid())), 0600)
	_ = os.WriteFile(pidFile, []byte(strconv.Itoa(os.Getpid())), 0600)
	defer os.Remove(readyFile)
	defer os.Remove(pidFile)
	stopCh := make(chan os.Signal, 1)
	done := make(chan struct{})
	signal.Notify(stopCh, syscall.SIGTERM, syscall.SIGINT)
	var once sync.Once
	var doneOnce sync.Once
	shutdown := func() {
		once.Do(func() { cmd.Close(); data.Close(); udp.Close() })
		doneOnce.Do(func() { close(done) })
	}
	lastBridgeHeartbeat.Store(time.Now().UnixNano())
	go func() { <-stopCh; shutdown() }()
	if lease > 0 {
		go func() {
			ticker := time.NewTicker(5 * time.Second)
			defer ticker.Stop()
			for {
				select {
				case <-done:
					return
				case <-ticker.C:
					if time.Since(time.Unix(0, lastBridgeHeartbeat.Load())) > lease {
						shutdown()
						return
					}
				}
			}
		}()
	}
	var wg sync.WaitGroup
	serveTCP := func(listener *net.TCPListener, port int) {
		defer wg.Done()
		for {
			client, e := listener.AcceptTCP()
			if e != nil {
				return
			}
			wg.Add(1)
			go func(c *net.TCPConn) { defer wg.Done(); proxyTCP(c, net.JoinHostPort(phone, strconv.Itoa(port)), done) }(client)
		}
	}
	wg.Add(2)
	go serveTCP(cmd, high[0])
	go serveTCP(data, high[1])
	wg.Add(1)
	go func() { defer wg.Done(); proxyUDP(udp, phone, high[2]) }()
	<-done
	shutdown()
	wg.Wait()
	return nil
}
func proxyTCP(client *net.TCPConn, target string, stop <-chan struct{}) {
	defer client.Close()
	server, err := net.DialTimeout("tcp", target, 5*time.Second)
	if err != nil {
		return
	}
	defer server.Close()
	serverTCP := server.(*net.TCPConn)
	_ = client.SetKeepAlive(true)
	_ = serverTCP.SetKeepAlive(true)
	var lastActivity atomic.Int64
	lastActivity.Store(time.Now().UnixNano())
	idleDone := make(chan struct{})
	proxyDone := make(chan struct{})
	go func() {
		select {
		case <-stop:
			_ = client.Close()
			_ = serverTCP.Close()
		case <-proxyDone:
		}
	}()
	go func() {
		ticker := time.NewTicker(30 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-idleDone:
				return
			case <-ticker.C:
				if time.Since(time.Unix(0, lastActivity.Load())) > 6*time.Minute {
					_ = client.Close()
					_ = serverTCP.Close()
					return
				}
			}
		}
	}()
	finished := make(chan error, 2)
	go func() {
		_, e := io.Copy(activityWriter{w: serverTCP, touch: func() { lastActivity.Store(time.Now().UnixNano()) }}, activityReader{r: client, touch: func() { lastActivity.Store(time.Now().UnixNano()) }})
		_ = serverTCP.CloseWrite()
		finished <- e
	}()
	go func() {
		_, e := io.Copy(activityWriter{w: client, touch: func() { lastActivity.Store(time.Now().UnixNano()) }}, activityReader{r: serverTCP, touch: func() { lastActivity.Store(time.Now().UnixNano()) }})
		_ = client.CloseWrite()
		finished <- e
	}()
	first := <-finished
	if first != nil {
		_ = client.Close()
		_ = serverTCP.Close()
	}
	second := <-finished
	if second != nil {
		_ = client.Close()
		_ = serverTCP.Close()
	}
	close(idleDone)
	close(proxyDone)
}

type activityReader struct {
	r     io.Reader
	touch func()
}

func (r activityReader) Read(p []byte) (int, error) {
	n, e := r.r.Read(p)
	if n > 0 {
		r.touch()
	}
	return n, e
}

type activityWriter struct {
	w     io.Writer
	touch func()
}

func (w activityWriter) Write(p []byte) (int, error) {
	n, e := w.w.Write(p)
	if n > 0 {
		w.touch()
	}
	return n, e
}

type udpPeer struct {
	conn *net.UDPConn
	last time.Time
}

var lastBridgeHeartbeat atomic.Int64

func proxyUDP(front *net.UDPConn, phone string, port int) {
	peers := map[string]*udpPeer{}
	var mu sync.Mutex
	stop := make(chan struct{})
	defer close(stop)
	defer func() {
		mu.Lock()
		defer mu.Unlock()
		for _, p := range peers {
			_ = p.conn.Close()
		}
		clear(peers)
	}()
	buf := make([]byte, 65535)
	go func() {
		ticker := time.NewTicker(5 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-stop:
				return
			case <-ticker.C:
				now := time.Now()
				mu.Lock()
				for key, p := range peers {
					if now.Sub(p.last) > 30*time.Second {
						_ = p.conn.Close()
						delete(peers, key)
					}
				}
				mu.Unlock()
			}
		}
	}()
	for {
		n, addr, err := front.ReadFromUDP(buf)
		if err != nil {
			return
		}
		key := addr.String()
		if n >= 15 && string(buf[:15]) == "GTBRIDGE/1 PING" {
			_, _ = front.WriteToUDP([]byte("GTBRIDGE/1 READY"), addr)
			continue
		}
		if n >= 20 && string(buf[:20]) == "GTBRIDGE/1 HEARTBEAT" && addr.IP.Equal(net.ParseIP(phone)) {
			lastBridgeHeartbeat.Store(time.Now().UnixNano())
			_, _ = front.WriteToUDP([]byte("GTBRIDGE/1 HEARTBEAT_ACK"), addr)
			continue
		}
		mu.Lock()
		peer := peers[key]
		if peer == nil {
			up, e := net.DialUDP("udp4", nil, &net.UDPAddr{IP: net.ParseIP(phone), Port: port})
			if e != nil {
				mu.Unlock()
				continue
			}
			peer = &udpPeer{conn: up, last: time.Now()}
			peers[key] = peer
			go func(client *net.UDPAddr, p *udpPeer) {
				reply := make([]byte, 65535)
				for {
					p.conn.SetReadDeadline(time.Now().Add(35 * time.Second))
					n, e := p.conn.Read(reply)
					if e != nil {
						break
					}
					_, _ = front.WriteToUDP(reply[:n], client)
				}
				mu.Lock()
				if peers[client.String()] == p {
					delete(peers, client.String())
				}
				mu.Unlock()
				p.conn.Close()
			}(addr, peer)
		}
		peer.last = time.Now()
		up := peer.conn
		mu.Unlock()
		_, _ = up.Write(buf[:n])
	}
}
func status() error {
	b, e := os.ReadFile(readyFile)
	if e != nil {
		return errors.New("not running")
	}
	pid, e := strconv.Atoi(strings.TrimSpace(string(b)))
	if e != nil {
		return errors.New("invalid ready marker")
	}
	p, e := os.FindProcess(pid)
	if e != nil || p.Signal(syscall.Signal(0)) != nil {
		return errors.New("process is not alive")
	}
	return nil
}
func stop() error {
	b, e := os.ReadFile(pidFile)
	if os.IsNotExist(e) {
		return nil
	}
	if e != nil {
		return e
	}
	pid, e := strconv.Atoi(strings.TrimSpace(string(b)))
	if e != nil {
		return errors.New("invalid pid file")
	}
	p, e := os.FindProcess(pid)
	if e != nil {
		return e
	}
	_ = p.Signal(syscall.SIGTERM)
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		if status() != nil {
			return nil
		}
		time.Sleep(100 * time.Millisecond)
	}
	return errors.New("timed out stopping bridge")
}
