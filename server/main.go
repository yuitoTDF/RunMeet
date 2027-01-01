package main

import (
	"bufio"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/json"
	"flag"
	"fmt"
	"github.com/gorilla/websocket"
	"github.com/pion/turn/v4"
	qr "github.com/skip2/go-qrcode"
	"io"
	"log"
	"math/big"
	"net"
	"net/http"
	"net/netip"
	"os"
	"path/filepath"
	"runmeet/server/ui"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

var listen = flag.Int("port", 8443, "HTTPS management and WSS port")
var data = flag.String("data", "runmeet-data", "server configuration directory")
var showVersion = flag.Bool("version", false, "print server version and exit")
var address, adminKey string
var currentCert atomic.Pointer[tls.Certificate]
var customCert *x509.Certificate
var turnPort = flag.Int("turn", 3478, "UDP TURN port; 0 disables")
var mu sync.Mutex
var pin, token, title, host string
var hostID, spotlightID string
var roomLocked, muteLocked, hostOnlyShare bool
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
func cert(ip string) (*tls.Certificate, error) {
	k, e := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if e != nil {
		return nil, e
	}
	if ip == "" {
		ip = "127.0.0.1"
	}
	t := &x509.Certificate{
		SerialNumber: big.NewInt(time.Now().UnixNano()),
		Subject:      pkix.Name{CommonName: "RunMeet"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().AddDate(2, 0, 0),
		IPAddresses:  []net.IP{net.ParseIP(ip)},
		KeyUsage:     x509.KeyUsageDigitalSignature,
	}
	der, e := x509.CreateCertificate(rand.Reader, t, t, &k.PublicKey, k)
	if e != nil {
		return nil, e
	}
	leaf, err := x509.ParseCertificate(der)
	return &tls.Certificate{Certificate: [][]byte{der}, PrivateKey: k, Leaf: leaf}, err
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
	return "https://runmeet.stream/#runmeet://" + address + "/" + token + "#" + pin
}
func end() {
	for _, p := range peers {
		p.c.Close()
	}
	peers = map[string]*peer{}
	token = ""
	title = ""
	hostID = ""
	spotlightID = ""
	roomLocked = false
	muteLocked = false
	hostOnlyShare = false
}

func roomState() map[string]any {
	return map[string]any{
		"kind":          "room",
		"hostId":        hostID,
		"locked":        roomLocked,
		"muteLocked":    muteLocked,
		"hostOnlyShare": hostOnlyShare,
		"spotlightId":   spotlightID,
	}
}

func broadcastRoom() {
	st := roomState()
	for _, q := range peers {
		q.send(st)
	}
}
func console(w http.ResponseWriter, r *http.Request) {
	if adminKey == "" || subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), []byte("Bearer "+adminKey)) != 1 {
		http.Error(w, "管理密钥无效", 401)
		return
	}
	mu.Lock()
	defer mu.Unlock()
	if r.Method == "POST" {
		switch r.URL.Path {
		case "/address":
			if token != "" {
				http.Error(w, "请先结束当前会议", 409)
				return
			}
			if err := configure(r.URL.Query().Get("address"), true); err != nil {
				http.Error(w, err.Error(), 400)
				return
			}
		case "/start":
			if address == "" {
				http.Error(w, "请先保存公网地址", 409)
				return
			}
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
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(map[string]any{"url": invite(), "qr": img, "names": names, "title": title, "address": address, "id": token, "until": until, "version": ui.Version})
}

func versionHandler(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(map[string]string{"version": ui.Version})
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

const site = "https://runmeet.stream"

func join(w http.ResponseWriter, r *http.Request) {
	mu.Lock()
	browser := r.Header.Get("Origin") == site
	if token == "" || time.Now().After(until) || (!browser && r.Header.Get("Authorization") != "Bearer "+token) {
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
	c, e := (&websocket.Upgrader{CheckOrigin: func(r *http.Request) bool { return browser || r.Header.Get("Origin") == "" }}).Upgrade(w, r, nil)
	if e != nil {
		return
	}
	defer c.Close()
	c.SetReadLimit(32768)
	c.SetReadDeadline(time.Now().Add(8 * time.Second))
	var hello struct{ Name, Token, Admin string }
	if c.ReadJSON(&hello) != nil || (browser && hello.Token != room) || len(hello.Name) > 96 || strings.TrimSpace(hello.Name) == "" {
		return
	}
	isAdmin := adminKey != "" && subtle.ConstantTimeCompare([]byte(hello.Admin), []byte(adminKey)) == 1
	p := &peer{secret(), hello.Name, secret(), c, make(chan []byte, 128), make(chan struct{})}
	defer close(p.done)
	mu.Lock()
	if room != token || len(peers) >= 6 {
		mu.Unlock()
		return
	}
	if roomLocked && !isAdmin {
		mu.Unlock()
		_ = c.WriteJSON(map[string]string{"error": "会议已锁定，暂时无法加入"})
		return
	}
	peers[p.id] = p
	hostChanged := false
	if isAdmin {
		hostID = p.id
		hostChanged = true
	}
	ice := []any{}
	if *turnPort > 0 {
		addr := net.JoinHostPort(host, strconv.Itoa(*turnPort))
		ice = append(ice, map[string]any{"urls": []string{"stun:" + addr, "turn:" + addr + "?transport=udp", "turn:" + addr + "?transport=tcp"}, "username": p.id, "credential": p.password})
	}
	p.send(map[string]any{
		"kind":          "ready",
		"id":            p.id,
		"title":         title,
		"ice":           ice,
		"hostId":        hostID,
		"locked":        roomLocked,
		"muteLocked":    muteLocked,
		"hostOnlyShare": hostOnlyShare,
		"spotlightId":   spotlightID,
	})
	for _, q := range peers {
		if p != q {
			q.send(map[string]string{"kind": "new", "id": p.id, "name": p.name})
			p.send(map[string]string{"kind": "existing", "id": q.id, "name": q.name})
		}
	}
	if hostChanged {
		st := roomState()
		for _, q := range peers {
			if q != p {
				q.send(st)
			}
		}
	}
	mu.Unlock()
	go p.write()
	defer func() {
		mu.Lock()
		defer mu.Unlock()
		if peers[p.id] != nil {
			delete(peers, p.id)
			changed := false
			if spotlightID == p.id {
				spotlightID = ""
				changed = true
			}
			if hostID == p.id {
				hostID = ""
				changed = true
			}
			for _, q := range peers {
				q.send(map[string]string{"kind": "left", "id": p.id})
			}
			if changed {
				broadcastRoom()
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
			To     string          `json:"to"`
			From   string          `json:"from"`
			Data   json.RawMessage `json:"data"`
			Action string          `json:"action"`
			Target string          `json:"target"`
			Value  bool            `json:"value"`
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
		if msg.Action != "" {
			mu.Lock()
			if peers[p.id] == p && p.id == hostID {
				switch msg.Action {
				case "lock":
					roomLocked = msg.Value
					broadcastRoom()
				case "mute_lock":
					muteLocked = msg.Value
					broadcastRoom()
				case "share_policy":
					hostOnlyShare = msg.Value
					broadcastRoom()
				case "spotlight":
					if msg.Target == "" || peers[msg.Target] != nil {
						spotlightID = msg.Target
						broadcastRoom()
					}
				case "mute_all":
					muteLocked = msg.Value
					for _, q := range peers {
						if q != p {
							q.send(map[string]string{"kind": "command", "action": "mute"})
						}
					}
					broadcastRoom()
				case "mute":
					if q := peers[msg.Target]; q != nil {
						q.send(map[string]string{"kind": "command", "action": "mute"})
					}
				case "stop_share":
					if q := peers[msg.Target]; q != nil {
						q.send(map[string]string{"kind": "command", "action": "stop_share"})
					}
				case "kick":
					if q := peers[msg.Target]; q != nil && q != p {
						q.send(map[string]string{"kind": "command", "action": "kick"})
						go func(target *peer) {
							time.Sleep(150 * time.Millisecond)
							target.c.Close()
						}(q)
					}
				case "transfer_host":
					if peers[msg.Target] != nil {
						hostID = msg.Target
						broadcastRoom()
					}
				case "end_meeting":
					end()
				}
			}
			mu.Unlock()
			continue
		}
		msg.From = p.id
		mu.Lock()
		if q := peers[msg.To]; q != nil && peers[p.id] == p {
			q.send(msg)
		}
		mu.Unlock()
	}
}

type relayGenerator struct {
	*turn.RelayAddressGeneratorPortRange
}

func (g relayGenerator) AllocatePacketConn(network string, port int) (net.PacketConn, net.Addr, error) {
	mu.Lock()
	gen := *g.RelayAddressGeneratorPortRange
	gen.RelayAddress = net.ParseIP(host)
	mu.Unlock()
	return gen.AllocatePacketConn(network, port)
}

func relay() {
	a := fmt.Sprintf("0.0.0.0:%d", *turnPort)
	udp, e := net.ListenPacket("udp4", a)
	must(e)
	tcp, e := net.Listen("tcp4", a)
	must(e)
	gen := relayGenerator{&turn.RelayAddressGeneratorPortRange{RelayAddress: net.IPv4zero, Address: "0.0.0.0", MinPort: 50000, MaxPort: 50100}}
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

// Called at startup or under mu between meetings. Publish only after persistence succeeds.
func configure(value string, save bool) error {
	ip := ""
	if value != "" || save {
		addr, err := netip.ParseAddrPort(value)
		if err != nil || !addr.Addr().Is4() || addr.Port() == 0 || (!addr.Addr().IsGlobalUnicast() && !addr.Addr().IsLoopback()) {
			return fmt.Errorf("请填写有效的 IPv4:端口")
		}
		ip = addr.Addr().String()
		value = addr.String()
	}
	c := currentCert.Load()
	if customCert != nil {
		if ip != "" && customCert.VerifyHostname(ip) != nil {
			return fmt.Errorf("TLS 证书未包含此 IP 地址")
		}
	} else if c == nil || ip != host {
		var err error
		c, err = cert(ip)
		if err != nil {
			return err
		}
	}
	if save {
		path := filepath.Join(*data, "address")
		if os.WriteFile(path+".tmp", []byte(value), 0600) != nil || os.Rename(path+".tmp", path) != nil {
			return fmt.Errorf("无法保存配置，请检查数据目录权限")
		}
	}
	currentCert.Store(c)
	pin = fmt.Sprintf("%x", sha256.Sum256(c.Certificate[0]))
	host, address = ip, value
	return nil
}

func handler() http.Handler {
	m := http.NewServeMux()
	m.HandleFunc("GET /join", join)
	m.HandleFunc("GET /version", versionHandler)
	for _, path := range []string{"POST /address", "POST /start", "POST /end", "GET /status"} {
		m.HandleFunc(path, console)
	}
	return ui.Admin(m)
}

type prefixConn struct {
	net.Conn
	first byte
	used  bool
}

func (p *prefixConn) Read(b []byte) (int, error) {
	if !p.used && len(b) > 0 {
		b[0] = p.first
		p.used = true
		return 1, nil
	}
	return p.Conn.Read(b)
}

type redirectListener struct {
	net.Listener
	ch     chan net.Conn
	closed chan struct{}
	once   sync.Once
}

func newRedirectListener(base net.Listener) *redirectListener {
	rl := &redirectListener{
		Listener: base,
		ch:       make(chan net.Conn, 64),
		closed:   make(chan struct{}),
	}
	go rl.serve()
	return rl
}

func (rl *redirectListener) serve() {
	for {
		c, err := rl.Listener.Accept()
		if err != nil {
			rl.once.Do(func() { close(rl.closed) })
			return
		}
		go rl.inspect(c)
	}
}

func (rl *redirectListener) inspect(c net.Conn) {
	_ = c.SetReadDeadline(time.Now().Add(3 * time.Second))
	var first [1]byte
	if _, err := io.ReadFull(c, first[:]); err != nil {
		c.Close()
		return
	}
	pc := &prefixConn{Conn: c, first: first[0]}
	// TLS ClientHello records always begin with byte 0x16 (Handshake).
	if first[0] == 0x16 {
		_ = c.SetReadDeadline(time.Time{})
		select {
		case rl.ch <- pc:
		case <-rl.closed:
			c.Close()
		}
		return
	}
	// Plain HTTP on the HTTPS port: redirect cleanly to https://
	defer c.Close()
	req, err := http.ReadRequest(bufio.NewReader(pc))
	if err != nil {
		return
	}
	targetHost := req.Host
	if targetHost == "" {
		mu.Lock()
		targetHost = address
		mu.Unlock()
	}
	if targetHost == "" {
		targetHost = fmt.Sprintf("127.0.0.1:%d", *listen)
	}
	target := "https://" + targetHost + req.URL.RequestURI()
	resp := "HTTP/1.1 307 Temporary Redirect\r\nLocation: " + target + "\r\nConnection: close\r\nContent-Length: 0\r\n\r\n"
	_, _ = io.WriteString(c, resp)
}

func (rl *redirectListener) Accept() (net.Conn, error) {
	select {
	case c := <-rl.ch:
		return c, nil
	case <-rl.closed:
		return nil, net.ErrClosed
	}
}

func (rl *redirectListener) Close() error {
	rl.once.Do(func() { close(rl.closed) })
	return rl.Listener.Close()
}

func main() {
	chain := flag.String("cert", "", "public IP certificate chain PEM")
	key := flag.String("key", "", "TLS private key PEM")
	flag.Parse()
	if *showVersion {
		fmt.Printf("RunMeet %s\n", ui.Version)
		return
	}
	if *listen < 1 || *listen > 65535 {
		log.Fatal("invalid -port")
	}
	must(os.MkdirAll(*data, 0700))
	adminKey = os.Getenv("RUNMEET_ADMIN_KEY")
	if adminKey == "" {
		path := filepath.Join(*data, "admin.key")
		b, err := os.ReadFile(path)
		if os.IsNotExist(err) {
			b = []byte(secret())
			must(os.WriteFile(path, b, 0600))
		} else {
			must(err)
		}
		adminKey = strings.TrimSpace(string(b))
		log.Printf("管理密钥文件: %s", path)
	}
	if len(adminKey) < 20 || strings.TrimSpace(adminKey) != adminKey {
		log.Fatal("管理密钥至少 20 个字符，首尾不能有空格")
	}
	if *chain != "" || *key != "" {
		certificate, e := tls.LoadX509KeyPair(*chain, *key)
		must(e)
		customCert, e = x509.ParseCertificate(certificate.Certificate[0])
		must(e)
		currentCert.Store(&certificate)
	}
	b, err := os.ReadFile(filepath.Join(*data, "address"))
	if !os.IsNotExist(err) {
		must(err)
	}
	must(configure(strings.TrimSpace(string(b)), false))
	if *turnPort > 0 {
		relay()
	}
	s := &http.Server{Addr: fmt.Sprintf(":%d", *listen), Handler: handler(), ReadHeaderTimeout: 5 * time.Second, TLSConfig: &tls.Config{MinVersion: tls.VersionTLS13, GetCertificate: func(*tls.ClientHelloInfo) (*tls.Certificate, error) { return currentCert.Load(), nil }}}
	go func() {
		for range time.Tick(time.Second) {
			mu.Lock()
			if token != "" && time.Now().After(until) {
				end()
			}
			mu.Unlock()
		}
	}()
	log.Printf("RunMeet %s 管理与信令 https://<服务端IP>:%d/ (自动跳转 HTTP->HTTPS) TLS SHA256: %s", ui.Version, *listen, pin)
	rawLn, err := net.Listen("tcp", s.Addr)
	must(err)
	tlsLn := tls.NewListener(newRedirectListener(rawLn), s.TLSConfig)
	log.Fatal(s.Serve(tlsLn))
}
