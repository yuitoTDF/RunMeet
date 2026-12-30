package ui

import (
	"embed"
	"io/fs"
	"log"
	"net/http"
	"time"
)

//go:embed shared admin client
var assets embed.FS
var Version = "dev"

func Serve(addr, app string, m *http.ServeMux) {
	ServeHost(addr, app, m, addr, "ws://")
}
func ServeHost(addr, app string, m *http.ServeMux, host, scheme string) {
	for _, d := range []string{app, "shared"} {
		sub, _ := fs.Sub(assets, d)
		prefix := "/"
		if d == "shared" {
			prefix = "/shared/"
		}
		m.Handle(prefix, http.StripPrefix(prefix, http.FileServer(http.FS(sub))))
	}
	s := http.Server{Addr: addr, ReadHeaderTimeout: 5 * time.Second, Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Host != host {
			http.Error(w, "host", 403)
			return
		}
		w.Header().Set("Referrer-Policy", "no-referrer")
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Content-Security-Policy", "default-src 'self'; style-src 'self' 'unsafe-inline'; media-src 'self' blob:; img-src 'self' data: blob:; connect-src 'self' blob: "+scheme+host+"; frame-ancestors 'none'; base-uri 'none'")
		m.ServeHTTP(w, r)
	})}
	log.Printf("RunMeet %s http://%s", Version, addr)
	log.Fatal(s.ListenAndServe())
}
