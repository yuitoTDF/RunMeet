package main

import (
	"crypto/sha256"
	"crypto/tls"
	"errors"
	"flag"
	"fmt"
	"github.com/gorilla/websocket"
	"net"
	"net/http"
	"net/netip"
	"regexp"
	"runmeet/ui"
	"strconv"
	"strings"
	"time"
)

var invite = regexp.MustCompile(`^runmeet://([0-9.]+):([0-9]{1,5})/([a-zA-Z0-9_-]{32})#([a-f0-9]{64})$`)

func bridge(w http.ResponseWriter, r *http.Request) {
	origin := "http://" + r.Host
	if *web {
		origin = "https://runmeet.stream"
		select {
		case slots <- struct{}{}:
			defer func() { <-slots }()
		default:
			http.Error(w, "busy", 503)
			return
		}
	}
	if r.Header.Get("Origin") != origin {
		http.Error(w, "origin", 403)
		return
	}
	local, err := new(websocket.Upgrader).Upgrade(w, r, nil)
	if err != nil {
		return
	}
	defer local.Close()
	local.SetReadLimit(32768)
	local.SetReadDeadline(time.Now().Add(10 * time.Second))
	var req struct{ Invite, Name string }
	if local.ReadJSON(&req) != nil {
		return
	}
	local.SetReadDeadline(time.Time{})
	m := parseInvite(req.Invite, *web)
	if m == nil {
		local.WriteJSON(map[string]string{"error": "邀请格式错误"})
		return
	}
	// The invitation pins the entire ephemeral certificate instead of using DNS PKI.
	d := websocket.Dialer{HandshakeTimeout: 8 * time.Second, TLSClientConfig: &tls.Config{MinVersion: tls.VersionTLS13, InsecureSkipVerify: true, VerifyConnection: func(s tls.ConnectionState) error {
		if fmt.Sprintf("%x", sha256.Sum256(s.PeerCertificates[0].Raw)) != m[4] {
			return errors.New("fingerprint mismatch")
		}
		return nil
	}}}
	remote, res, err := d.Dial("wss://"+m[1]+":"+m[2]+"/join", http.Header{"Authorization": {"Bearer " + m[3]}})
	if err != nil {
		msg := "连接失败，请检查地址和证书指纹"
		if res != nil {
			msg = "邀请已失效或会议已满"
		}
		local.WriteJSON(map[string]string{"error": msg})
		return
	}
	defer remote.Close()
	remote.SetReadLimit(65536)
	if remote.WriteJSON(map[string]string{"name": req.Name}) != nil {
		return
	}
	pipe := func(a, b *websocket.Conn) {
		defer a.Close()
		defer b.Close()
		for {
			_, buf, e := a.ReadMessage()
			if e != nil {
				return
			}
			b.SetWriteDeadline(time.Now().Add(10 * time.Second))
			if b.WriteMessage(1, buf) != nil {
				return
			}
		}
	}
	go pipe(local, remote)
	pipe(remote, local)
}

var openWindow = func(string) {}

func main() {
	port := flag.String("port", "8091", "loopback port")
	flag.Parse()
	m := http.NewServeMux()
	m.HandleFunc("/bridge", bridge)
	if _, err := net.LookupPort("tcp", *port); err != nil {
		panic(err)
	}
	if *web {
		ui.ServeHost("127.0.0.1:"+*port, "client", m, "runmeet.stream", "wss://")
		return
	}
	addr := "127.0.0.1:" + *port
	if flag.NArg() > 0 {
		if c, e := net.DialTimeout("tcp", addr, time.Second); e == nil {
			c.Close()
			openWindow(addr)
			return
		}
	}
	go openWindow(addr)
	ui.Serve("127.0.0.1:"+*port, "client", m)
}

const prefix = "https://runmeet.stream/#"

var web = flag.Bool("web", false, "official site behind local HTTPS reverse proxy")
var slots = make(chan struct{}, 256)

func parseInvite(raw string, hosted bool) []string {
	m := invite.FindStringSubmatch(strings.TrimPrefix(raw, prefix))
	if m == nil {
		return nil
	}
	ip, e := netip.ParseAddr(m[1])
	port, _ := strconv.Atoi(m[2])
	if e != nil || !ip.Is4() || port < 1 || port > 65535 {
		return nil
	}
	if hosted {
		if !ip.IsGlobalUnicast() || ip.IsPrivate() {
			return nil
		}
		for _, cidr := range []string{"100.64.0.0/10", "192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24", "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24", "240.0.0.0/4"} {
			if netip.MustParsePrefix(cidr).Contains(ip) {
				return nil
			}
		}
	}
	return m
}
