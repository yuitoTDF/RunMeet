package ui

import (
	"embed"
	"io/fs"
	"net/http"
)

//go:embed shared admin
var assets embed.FS
var Version = "dev"

func Admin(m *http.ServeMux) http.Handler {
	for _, d := range []string{"admin", "shared"} {
		sub, _ := fs.Sub(assets, d)
		prefix := "/"
		if d == "shared" {
			prefix = "/shared/"
		}
		m.Handle(prefix, http.StripPrefix(prefix, http.FileServer(http.FS(sub))))
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Referrer-Policy", "no-referrer")
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("Content-Security-Policy", "default-src 'self'; img-src 'self' data:; frame-ancestors 'none'; base-uri 'none'; form-action 'none'")
		m.ServeHTTP(w, r)
	})
}
