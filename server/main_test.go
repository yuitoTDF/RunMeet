package main

import (
	"github.com/gorilla/websocket"
	"net/http"
	"net/http/httptest"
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
