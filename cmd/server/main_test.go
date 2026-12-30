package main

import (
	"github.com/gorilla/websocket"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

func TestLifecycle(t *testing.T) {
	m := http.NewServeMux()
	m.HandleFunc("/join", join)
	s := httptest.NewServer(m)
	defer s.Close()
	call := func(path string, auth bool) int {
		r := httptest.NewRequest("POST", path, nil)
		if auth {
			r.Header.Set("X-RunMeet", "1")
		}
		w := httptest.NewRecorder()
		console(w, r)
		return w.Code
	}
	if call("/start?title=test", false) != 403 || call("/start?title=test", true) != 200 || call("/start?title=other", true) != 409 {
		t.Fatal("start")
	}
	key := token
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
