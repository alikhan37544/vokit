package workspace

import (
	"context"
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

func writeFakeADB(t *testing.T, script string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "adb")
	if err := os.WriteFile(path, []byte("#!/bin/sh\n"+script+"\n"), 0o700); err != nil {
		t.Fatal(err)
	}
	return path
}

func TestSavePhoneAddressUsesPrivateConfig(t *testing.T) {
	t.Setenv("XDG_CONFIG_HOME", t.TempDir())
	if err := SavePhoneAddress("192.168.1.8"); err != nil {
		t.Fatal(err)
	}
	if got := readPhoneAddress(); got != "192.168.1.8" {
		t.Fatalf("wrong saved phone address: %q", got)
	}
	if err := SavePhoneAddress("8.8.8.8"); err == nil {
		t.Fatal("public phone address accepted")
	}
	if got := readPhoneAddress(); got != "192.168.1.8" {
		t.Fatalf("invalid address replaced saved value: %q", got)
	}
	info, err := os.Stat(phoneAddressPath())
	if err != nil || info.Mode().Perm() != 0o600 {
		t.Fatalf("phone address permissions: %v %v", info, err)
	}
}

func TestFindDeviceRetriesPhoneAddressLegacyPort(t *testing.T) {
	config := t.TempDir()
	t.Setenv("XDG_CONFIG_HOME", config)
	if err := SavePhoneAddress("192.168.1.8"); err != nil {
		t.Fatal(err)
	}
	marker := filepath.Join(t.TempDir(), "connected")
	t.Setenv("FAKE_ADB_MARKER", marker)
	adb := writeFakeADB(t, `
if [ "$1" = devices ]; then
  echo "List of devices attached"
  if [ -f "$FAKE_ADB_MARKER" ]; then printf '192.168.1.8:5555\tdevice\n'; fi
elif [ "$1" = connect ]; then
  touch "$FAKE_ADB_MARKER"
  echo "connected to $2"
elif [ "$1" = mdns ]; then
  echo "List of discovered mdns services"
fi`)
	t.Setenv("VOKIT_ADB", adb)
	serial, err := FindDevice(context.Background(), adb, "")
	if err != nil {
		t.Fatal(err)
	}
	if serial != "192.168.1.8:5555" {
		t.Fatalf("wrong reconnected serial: %q", serial)
	}
	if got := readSavedEndpoint(); got != "192.168.1.8:5555" {
		t.Fatalf("reconnected endpoint was not saved: %q", got)
	}
}

func TestPairWirelessValidatesInputAndConnectsFromMDNS(t *testing.T) {
	t.Setenv("XDG_CONFIG_HOME", t.TempDir())
	t.Setenv("VOKIT_ADB", filepath.Join(t.TempDir(), "missing-adb"))
	for _, test := range []struct{ endpoint, code string }{
		{"", "123456"}, {"192.168.1.8", "123456"}, {"8.8.8.8:37021", "123456"},
		{"192.168.1.8:37021", "12345"}, {"192.168.1.8:37021", "abcdef"},
		{"-s:123", "123456"},
	} {
		if _, err := PairWireless(context.Background(), test.endpoint, test.code); err == nil {
			t.Fatalf("invalid pairing accepted: %#v", test)
		}
	}
	adb := writeFakeADB(t, `
case "$1" in
  pair) echo "Successfully paired to $2";;
  mdns) echo "adb-phone _adb-tls-connect._tcp 192.168.1.8:37123";;
  connect) echo "connected to $2";;
  devices) echo "List of devices attached"; printf '192.168.1.8:37123\tdevice\n';;
esac`)
	t.Setenv("VOKIT_ADB", adb)
	endpoint, err := PairWireless(context.Background(), "192.168.1.8:37021", "123456")
	if err != nil {
		t.Fatal(err)
	}
	if endpoint != "192.168.1.8:37123" || readSavedEndpoint() != endpoint {
		t.Fatalf("wrong paired endpoint: %q saved=%q", endpoint, readSavedEndpoint())
	}
}

func TestDefaultGatewayFromRoute(t *testing.T) {
	table := "Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\tMTU\tWindow\tIRTT\nwlan0\t00000000\t012BA8C0\t0003\t0\t0\t600\t00000000\t0\t0\t0\nwlan0\t00002BA8\t00000000\t0001\t0\t0\t600\t00FFFFFF\t0\t0\t0\ndocker0\t00000000\t0100120A\t0003\t0\t0\t100\t00000000\t0\t0\t0\n"
	// Lowest metric wins: 10.18.0.1 (hex 0100120A) is private and preferred.
	if got := defaultGatewayFromRoute(table); got != "10.18.0.1" {
		t.Fatalf("wrong default gateway: %q", got)
	}
	if got := defaultGatewayFromRoute("Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\neth0\t00000000\t0101A8C0\t0003\t0\t0\t100\t00000000\n"); got != "192.168.1.1" {
		t.Fatalf("wrong gateway byte order: %q", got)
	}
	if got := defaultGatewayFromRoute("eth0\t00000000\t01010108\t0003\t0\t0\t100\t00000000\n"); got != "" {
		t.Fatalf("public gateway accepted: %q", got)
	}
}
