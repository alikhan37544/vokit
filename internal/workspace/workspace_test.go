package workspace

import (
	"os"
	"path/filepath"
	"testing"
)

func TestFindJarUsesExplicitAndEnvironmentPaths(t *testing.T) {
	dir := t.TempDir()
	jar := filepath.Join(dir, "helper.jar")
	if err := os.WriteFile(jar, []byte("dex"), 0o600); err != nil {
		t.Fatal(err)
	}
	found, err := findJar(jar)
	if err != nil || found != jar {
		t.Fatalf("explicit jar not found: %q, %v", found, err)
	}
	t.Setenv("VOKIT_WORKSPACE_JAR", jar)
	found, err = findJar("")
	if err != nil || found != jar {
		t.Fatalf("environment jar not found: %q, %v", found, err)
	}
	if _, err := findJar(filepath.Join(dir, "missing.jar")); err == nil {
		t.Fatal("missing explicit jar accepted")
	}
}

func TestWirelessEndpointParsing(t *testing.T) {
	if endpoint := parseMDNSLine("adb-10BG1N0MEL0018S-abc _adb-tls-connect._tcp 192.168.1.8:37021"); endpoint != "192.168.1.8:37021" {
		t.Fatalf("wrong mDNS endpoint: %q", endpoint)
	}
	if endpoint := parseMDNSLine("unrelated service 192.168.1.8:5555"); endpoint != "" {
		t.Fatalf("unrelated service accepted: %q", endpoint)
	}
	for _, good := range []string{"192.168.1.8:37021", "[fe80::1]:5555", "phone.local:5555"} {
		if !validEndpoint(good) {
			t.Fatalf("valid endpoint rejected: %q", good)
		}
	}
	for _, bad := range []string{"", "192.168.1.8", "192.168.1.8:0", "192.168.1.8:99999", "a b:123", "/tmp/socket:1"} {
		if validEndpoint(bad) {
			t.Fatalf("invalid endpoint accepted: %q", bad)
		}
	}
}

func TestListenPrivateCreatesSecureSocketAndReplacesOwnStaleSocket(t *testing.T) {
	dir := t.TempDir()
	socket := filepath.Join(dir, "workspace.sock")
	listener, cleanup, err := listenPrivate(socket)
	if err != nil {
		t.Fatal(err)
	}
	info, err := os.Lstat(socket)
	if err != nil || info.Mode()&os.ModeSocket == 0 || info.Mode().Perm() != 0o600 {
		t.Fatalf("invalid workspace socket: %v %v", info, err)
	}
	listener.Close()
	if err := os.WriteFile(socket, []byte("not a socket"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, _, err := listenPrivate(socket); err == nil {
		t.Fatal("unsafe regular file accepted as socket")
	}
	if err := os.Remove(socket); err != nil {
		t.Fatal(err)
	}
	cleanup()
}
