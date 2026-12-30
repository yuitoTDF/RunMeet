package main

import (
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"time"
)

func init() {
	openWindow = func(addr string) {
		for i := 0; i < 100; i++ {
			c, e := net.DialTimeout("tcp", addr, time.Millisecond*100)
			if e == nil {
				c.Close()
				break
			}
			time.Sleep(time.Millisecond * 50)
		}
		for _, base := range []string{"ProgramFiles(x86)", "ProgramFiles", "LOCALAPPDATA"} {
			path := filepath.Join(os.Getenv(base), "Microsoft", "Edge", "Application", "msedge.exe")
			if exec.Command(path, "--app=http://"+addr).Start() == nil {
				return
			}
		}
		exec.Command("rundll32.exe", "url.dll,FileProtocolHandler", "http://"+addr).Start()
	}
}
