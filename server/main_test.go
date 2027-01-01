package main

import (
	"bufio"
	"github.com/gorilla/websocket"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"
)

func TestLifecycle(t *testing.T) {
	*data = t.TempDir()
	adminKey = secret()
	m := handler()
	s := httptest.NewServer(m)
	defer s.Close()
	call := func(path string, auth bool) int {
		r := httptest.NewRequest("POST", path, nil)
		if auth {
			r.Header.Set("Authorization", "Bearer "+adminKey)
		}
		w := httptest.NewRecorder()
		m.ServeHTTP(w, r)
		return w.Code
	}
	if err := configure("", false); err != nil {
		t.Fatal(err)
	}
	if call("/address?address=127.0.0.1:8443", false) != 401 || call("/start?title=test", true) != 409 || call("/address?address=0.0.0.0:0", true) != 400 {
		t.Fatal("address validation")
	}
	if call("/address?address=203.0.113.3:443", true) != 200 || currentCert.Load().Leaf.VerifyHostname("203.0.113.3") != nil {
		t.Fatal("address certificate")
	}
	if currentCert.Load().Leaf.Issuer.String() == "" {
		t.Fatal("JDK rejects certificates with an empty issuer")
	}
	if call("/start?title=test", false) != 401 || call("/start?title=test", true) != 200 || call("/start?title=other", true) != 409 {
		t.Fatal("start")
	}
	key := token
	if call("/address?address=203.0.113.4:8443", true) != 409 || invite() != "https://runmeet.stream/#runmeet://203.0.113.3:443/"+key+"#"+pin {
		t.Fatal("meeting address changed")
	}
	dial := func(tok string) *websocket.Conn {
		c, _, _ := websocket.DefaultDialer.Dial("ws"+s.URL[4:]+"/join", http.Header{"Authorization": {"Bearer " + tok}})
		return c
	}
	if dial("invalid") != nil {
		t.Fatal("invalid credential accepted")
	}
	c := dial(key)
	if c == nil {
		t.Fatal("join")
	}
	defer c.Close()
	c.SetReadDeadline(time.Now().Add(3 * time.Second))
	c.WriteJSON(map[string]string{"name": "test"})
	var msg struct{ Kind string }
	if c.ReadJSON(&msg) != nil || msg.Kind != "ready" {
		t.Fatal("ready")
	}
	if call("/end?id=old", true) != 409 || call("/end?id="+key, true) != 200 {
		t.Fatal("end")
	}
	if _, _, err := c.ReadMessage(); err == nil || dial(key) != nil {
		t.Fatal("revocation")
	}
}

func TestHostGovernance(t *testing.T) {
	*data = t.TempDir()
	adminKey = secret()
	m := handler()
	s := httptest.NewServer(m)
	defer s.Close()
	call := func(path string) int {
		r := httptest.NewRequest("POST", path, nil)
		r.Header.Set("Authorization", "Bearer "+adminKey)
		w := httptest.NewRecorder()
		m.ServeHTTP(w, r)
		return w.Code
	}
	if err := configure("", false); err != nil {
		t.Fatal(err)
	}
	if call("/address?address=203.0.113.3:443") != 200 || call("/start?title=host-test") != 200 {
		t.Fatal("start meeting")
	}
	key := token
	dial := func() *websocket.Conn {
		c, _, err := websocket.DefaultDialer.Dial("ws"+s.URL[4:]+"/join", http.Header{"Authorization": {"Bearer " + key}})
		if err != nil {
			t.Fatal(err)
		}
		return c
	}
	hostConn := dial()
	defer hostConn.Close()
	hostConn.SetReadDeadline(time.Now().Add(3 * time.Second))
	_ = hostConn.WriteJSON(map[string]string{"name": "Host", "admin": adminKey})
	var ready struct {
		Kind   string `json:"kind"`
		ID     string `json:"id"`
		HostID string `json:"hostId"`
	}
	if hostConn.ReadJSON(&ready) != nil || ready.Kind != "ready" || ready.HostID != ready.ID {
		t.Fatalf("expected host ready, got %+v", ready)
	}
	// Lock meeting and verify non-admin join is rejected
	_ = hostConn.WriteJSON(map[string]any{"action": "lock", "value": true})
	var roomMsg struct {
		Kind   string `json:"kind"`
		Locked bool   `json:"locked"`
	}
	for roomMsg.Kind != "room" || !roomMsg.Locked {
		if hostConn.ReadJSON(&roomMsg) != nil {
			t.Fatal("expected room lock broadcast")
		}
	}
	guest := dial()
	defer guest.Close()
	guest.SetReadDeadline(time.Now().Add(3 * time.Second))
	_ = guest.WriteJSON(map[string]string{"name": "Guest"})
	var errMsg struct{ Error string }
	if guest.ReadJSON(&errMsg) != nil || errMsg.Error == "" {
		t.Fatalf("expected lock error, got %+v", errMsg)
	}
	// Host ends meeting directly
	_ = hostConn.WriteJSON(map[string]any{"action": "end_meeting"})
	time.Sleep(50 * time.Millisecond)
	mu.Lock()
	active := token != ""
	mu.Unlock()
	if active {
		t.Fatal("expected end_meeting to close meeting")
	}
}

func TestVersionAndHTTPRedirect(t *testing.T) {
	m := handler()
	w := httptest.NewRecorder()
	m.ServeHTTP(w, httptest.NewRequest("GET", "/version", nil))
	if w.Code != 200 || !strings.Contains(w.Body.String(), `"version"`) {
		t.Fatalf("unexpected /version response: %d %s", w.Code, w.Body.String())
	}

	raw, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	rl := newRedirectListener(raw)
	defer rl.Close()

	conn, err := net.DialTimeout("tcp", raw.Addr().String(), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	_, _ = conn.Write([]byte("GET /demo?x=1 HTTP/1.1\r\nHost: 127.0.0.1:8443\r\n\r\n"))
	resp, err := http.ReadResponse(bufio.NewReader(conn), nil)
	if err != nil {
		t.Fatal(err)
	}
	if resp.StatusCode != 307 || resp.Header.Get("Location") != "https://127.0.0.1:8443/demo?x=1" {
		t.Fatalf("expected 307 redirect to https, got %d %q", resp.StatusCode, resp.Header.Get("Location"))
	}
}
