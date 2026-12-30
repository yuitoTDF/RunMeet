package main

import (
	"strings"
	"testing"
)

func TestInvites(t *testing.T) {
	makeURI := func(ip string) string {
		return "runmeet://" + ip + ":8443/" + strings.Repeat("a", 32) + "#" + strings.Repeat("b", 64)
	}
	uri := makeURI("8.8.8.8")
	for _, v := range []string{uri, prefix + uri} {
		if m := parseInvite(v, true); m == nil || m[1] != "8.8.8.8" {
			t.Fatal(v)
		}
	}
	for _, ip := range []string{"10.1.2.3", "127.0.0.1", "169.254.169.254", "100.64.1.1", "192.168.1.1"} {
		if parseInvite(prefix+makeURI(ip), true) != nil || parseInvite(makeURI(ip), false) == nil {
			t.Fatal(ip)
		}
	}
	for _, bad := range []string{"https://other.invalid/#" + uri, prefix + uri + "x", strings.Replace(uri, "8443", "65536", 1)} {
		if parseInvite(bad, false) == nil {
			continue
		}
		t.Fatal(bad)
	}
}
