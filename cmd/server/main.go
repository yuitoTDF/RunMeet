package main

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"flag"
	"fmt"
	"github.com/gorilla/websocket"
	"github.com/pion/turn/v4"
	qr "github.com/skip2/go-qrcode"
	"log"
	"math/big"
	"net"
	"net/http"
	"runmeet/ui"
	"strconv"
	"strings"
	"sync"
	"time"
)

var public = flag.String("public", "", "IPv4:port")
var admin = flag.String("admin-port", "8090", "local console port")
var turnPort = flag.Int("turn", 3478, "UDP TURN port; 0 disables")
var mu sync.Mutex
var pin, token, title, host string
var until time.Time

type peer struct {
	id, name, password string
	c                  *websocket.Conn
	out                chan []byte
	done               chan struct{}
}

var peers = map[string]*peer{}

func secret() string {
	b := make([]byte, 24)
	if _, e := rand.Read(b); e != nil {
		panic(e)
	}
	return base64.RawURLEncoding.EncodeToString(b)
}
func cert() tls.Certificate {
	k, e := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	must(e)
	t := &x509.Certificate{SerialNumber: big.NewInt(time.Now().UnixNano()), NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().AddDate(2, 0, 0), IPAddresses: []net.IP{net.ParseIP(host)}, KeyUsage: x509.KeyUsageDigitalSignature}
	der, e := x509.CreateCertificate(rand.Reader, t, t, &k.PublicKey, k)
	must(e)
	pin = fmt.Sprintf("%x", sha256.Sum256(der))
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: k}
}
func must(e error) {
	if e != nil {
		log.Fatal(e)
	}
}
func invite() string {
	if token == "" {
		return ""
	}
	return "https://runmeet.stream/#runmeet://" + *public + "/" + token + "#" + pin
}
func end() {
	for _, p := range peers {
		p.c.Close()
	}
	peers = map[string]*peer{}
	token = ""
	title = ""
}
func console(w http.ResponseWriter, r *http.Request) {
	if r.Header.Get("X-RunMeet") != "1" {
		http.Error(w, "local", 403)
		return
	}
	mu.Lock()
	defer mu.Unlock()
	if r.Method == "POST" {
		switch r.URL.Path {
		case "/start":
			if token != "" {
				http.Error(w, "已有会议", 409)
				return
			}
			title = strings.TrimSpace(r.URL.Query().Get("title"))
			if title == "" || len(title) > 180 {
				http.Error(w, "请填写会议名称", 400)
				return
			}
			token = secret()
			until = time.Now().Add(12 * time.Hour)
		case "/end":
			if r.URL.Query().Get("id") != token {
				http.Error(w, "会议已更新", 409)
				return
			}
			end()
		}
	}
	names := []string{}
	for _, p := range peers {
		names = append(names, p.name)
	}
	img := ""
	if token != "" {
		b, e := qr.Encode(invite(), qr.Medium, 384)
		if e != nil {
			http.Error(w, e.Error(), 500)
			return
		}
		img = base64.StdEncoding.EncodeToString(b)
	}
	json.NewEncoder(w).Encode(map[string]any{"url": invite(), "qr": img, "names": names, "title": title, "address": *public, "id": token, "until": until})
}
func (p *peer) send(v any) {
	b, _ := json.Marshal(v)
	select {
	case p.out <- b:
	default:
		p.c.Close()
	}
}
func (p *peer) write() {
	tick := time.NewTicker(15 * time.Second)
	defer tick.Stop()
	defer p.c.Close()
	for {
		select {
		case <-p.done:
			return
		case <-tick.C:
			if p.c.WriteControl(9, nil, time.Now().Add(5*time.Second)) != nil {
				return
			}
		case b := <-p.out:
			p.c.SetWriteDeadline(time.Now().Add(8 * time.Second))
			if p.c.WriteMessage(1, b) != nil {
				return
			}
		}
	}
}
func join(w http.ResponseWriter, r *http.Request) {
	mu.Lock()
	if token == "" || time.Now().After(until) || r.Header.Get("Authorization") != "Bearer "+token {
		mu.Unlock()
		http.Error(w, "invalid", 401)
		return
	}
	if len(peers) >= 6 {
		mu.Unlock()
		http.Error(w, "full", 409)
		return
	}
	room := token
	mu.Unlock()
	c, e := new(websocket.Upgrader).Upgrade(w, r, nil)
	if e != nil {
		return
	}
	defer c.Close()
	c.SetReadLimit(32768)
	c.SetReadDeadline(time.Now().Add(8 * time.Second))
	var hello struct{ Name string }
	if c.ReadJSON(&hello) != nil || len(hello.Name) > 96 || strings.TrimSpace(hello.Name) == "" {
		return
	}
	p := &peer{secret(), hello.Name, secret(), c, make(chan []byte, 128), make(chan struct{})}
	defer close(p.done)
	mu.Lock()
	if room != token || len(peers) >= 6 {
		mu.Unlock()
		return
	}
	peers[p.id] = p
	ice := []any{}
	if *turnPort > 0 {
		addr := net.JoinHostPort(host, strconv.Itoa(*turnPort))
		ice = append(ice, map[string]any{"urls": []string{"stun:" + addr, "turn:" + addr + "?transport=udp", "turn:" + addr + "?transport=tcp"}, "username": p.id, "credential": p.password})
	}
	p.send(map[string]any{"kind": "ready", "id": p.id, "title": title, "ice": ice})
	for _, q := range peers {
		if p != q {
			q.send(map[string]string{"kind": "new", "id": p.id, "name": p.name})
			p.send(map[string]string{"kind": "existing", "id": q.id, "name": q.name})
		}
	}
	mu.Unlock()
	go p.write()
	defer func() {
		mu.Lock()
		defer mu.Unlock()
		if peers[p.id] != nil {
			delete(peers, p.id)
			for _, q := range peers {
				q.send(map[string]string{"kind": "left", "id": p.id})
			}
		}
	}()
	refresh := func() error { return c.SetReadDeadline(time.Now().Add(45 * time.Second)) }
	refresh()
	c.SetPongHandler(func(string) error { return refresh() })
	start := time.Now()
	count := 0
	for {
		var msg struct {
			To   string          `json:"to"`
			From string          `json:"from"`
			Data json.RawMessage `json:"data"`
		}
		if c.ReadJSON(&msg) != nil {
			return
		}
		if time.Since(start) > time.Second {
			start = time.Now()
			count = 0
		}
		count++
		if count > 180 {
			return
		}
		msg.From = p.id
		mu.Lock()
		if q := peers[msg.To]; q != nil && peers[p.id] == p {
			q.send(msg)
		}
		mu.Unlock()
	}
}
func relay() {
	a := fmt.Sprintf("0.0.0.0:%d", *turnPort)
	udp, e := net.ListenPacket("udp4", a)
	must(e)
	tcp, e := net.Listen("tcp4", a)
	must(e)
	gen := &turn.RelayAddressGeneratorPortRange{RelayAddress: net.ParseIP(host), Address: "0.0.0.0", MinPort: 50000, MaxPort: 50100}
	allow := func(_ net.Addr, ip net.IP) bool { return ip.IsGlobalUnicast() && !ip.IsPrivate() }
	_, e = turn.NewServer(turn.ServerConfig{Realm: "runmeet", AuthHandler: func(user, realm string, _ net.Addr) ([]byte, bool) {
		mu.Lock()
		defer mu.Unlock()
		p := peers[user]
		if p == nil {
			return nil, false
		}
		return turn.GenerateAuthKey(user, realm, p.password), true
	}, PacketConnConfigs: []turn.PacketConnConfig{{PacketConn: udp, RelayAddressGenerator: gen, PermissionHandler: allow}}, ListenerConfigs: []turn.ListenerConfig{{Listener: tcp, RelayAddressGenerator: gen, PermissionHandler: allow}}})
	must(e)
}
func main() {
	flag.Parse()
	var port string
	var e error
	host, port, e = net.SplitHostPort(*public)
	n, _ := strconv.Atoi(port)
	if e != nil || net.ParseIP(host).To4() == nil || n < 1 || n > 65535 {
		log.Fatal("-public IPv4:port required")
	}
	if *turnPort > 0 {
		relay()
	}
	m := http.NewServeMux()
	m.HandleFunc("/join", join)
	s := &http.Server{Addr: ":" + port, Handler: m, ReadHeaderTimeout: 5 * time.Second, TLSConfig: &tls.Config{MinVersion: tls.VersionTLS13, Certificates: []tls.Certificate{cert()}}}
	go func() { log.Fatal(s.ListenAndServeTLS("", "")) }()
	go func() {
		for range time.Tick(time.Second) {
			mu.Lock()
			if token != "" && time.Now().After(until) {
				end()
			}
			mu.Unlock()
		}
	}()
	local := http.NewServeMux()
	for _, path := range []string{"/start", "/end", "/status"} {
		local.HandleFunc(path, console)
	}
	ui.Serve("127.0.0.1:"+*admin, "admin", local)
}
