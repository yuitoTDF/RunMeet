package main

import (
	"flag"
	"golang.org/x/sys/windows/registry"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"
)

func init() {
	openWindow = func(addr string) {
		if exe, err := os.Executable(); err == nil {
			key, _, err := registry.CreateKey(registry.CURRENT_USER, `Software\Classes\runmeet`, registry.WRITE)
			if err == nil {
				defer key.Close()
				key.SetStringValue("", "URL:RunMeet")
				key.SetStringValue("URL Protocol", "")
				cmd, _, err := registry.CreateKey(key, `shell\open\command`, registry.WRITE)
				if err == nil {
					defer cmd.Close()
					cmd.SetStringValue("", `"`+exe+`" -- "%1"`)
				}
			}
		}
		target := "http://" + addr
		if raw := flag.Arg(0); parseInvite(raw, false) != nil {
			target += "/#" + strings.TrimPrefix(raw, prefix)
		}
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
			if exec.Command(path, "--app="+target).Start() == nil {
				return
			}
		}
		exec.Command("rundll32.exe", "url.dll,FileProtocolHandler", target).Start()
	}
}
