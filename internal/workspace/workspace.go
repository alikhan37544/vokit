// Package workspace runs the shell-privileged Android workspace helper and
// exposes its virtual-display streams to VOkit's desktop frontend.
package workspace

import (
	"bufio"
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	"vivolinux/internal/service"
)

const (
	helperJarName = "vokit-workspace.jar"
	helperClass   = "com.vokit.workspace.WorkspaceServer"
	helperSocket  = "vokit_workspace"
	helperRemote  = "/data/local/tmp/vokit-workspace.jar"
)

type Server struct {
	ctx            context.Context
	explicitSerial string
	serial         string
	adbPath        string
	jarPath        string
	port           int
	helper         *exec.Cmd
	connectMu      sync.Mutex
	controlMu      sync.Mutex
	control        net.Conn
	reader         *bufio.Reader
	writer         *bufio.Writer
	wake           chan struct{}
}

func findJar(explicit string) (string, error) {
	if explicit != "" {
		if info, err := os.Stat(explicit); err == nil && info.Mode().IsRegular() {
			return explicit, nil
		}
		return "", errors.New("workspace helper jar not found")
	}
	if value := os.Getenv("VOKIT_WORKSPACE_JAR"); value != "" {
		if info, err := os.Stat(value); err == nil && info.Mode().IsRegular() {
			return value, nil
		}
	}
	var candidates []string
	if executable, err := os.Executable(); err == nil {
		executable, _ = filepath.EvalSymlinks(executable)
		dir := filepath.Dir(executable)
		candidates = append(candidates,
			filepath.Join(dir, helperJarName),
			filepath.Join(dir, "..", "lib", "vivo-office-kit", helperJarName),
			filepath.Join(dir, "..", "share", "vivo-office-kit", helperJarName),
			filepath.Join(dir, "..", "share", "doc", "vivo-office-kit", helperJarName),
			filepath.Join(dir, "..", "..", "build", helperJarName),
		)
	}
	if cwd, err := os.Getwd(); err == nil {
		candidates = append(candidates,
			filepath.Join(cwd, "build", helperJarName),
			filepath.Join(cwd, helperJarName),
		)
	}
	for _, candidate := range candidates {
		if info, err := os.Stat(candidate); err == nil && info.Mode().IsRegular() {
			absolute, _ := filepath.Abs(candidate)
			return absolute, nil
		}
	}
	return "", errors.New("workspace helper jar not installed (build with workspace/helper/build.sh)")
}

func adbBinary() string {
	if value := os.Getenv("VOKIT_ADB"); value != "" {
		return value
	}
	if value, err := exec.LookPath("adb"); err == nil {
		return value
	}
	if home, err := os.UserHomeDir(); err == nil {
		candidate := filepath.Join(home, ".local", "android-sdk", "platform-tools", "adb")
		if info, err := os.Stat(candidate); err == nil && info.Mode().IsRegular() {
			return candidate
		}
	}
	return "adb"
}

func adbDevices(ctx context.Context, adbPath string) ([]string, error) {
	deviceCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	command := exec.CommandContext(deviceCtx, adbPath, "devices")
	output, err := command.Output()
	if err != nil {
		return nil, errors.New("adb device discovery failed; install adb or connect a phone")
	}
	var devices []string
	for _, line := range strings.Split(string(output), "\n") {
		fields := strings.Fields(line)
		if len(fields) >= 2 && fields[1] == "device" && !strings.HasPrefix(fields[0], "List") {
			devices = append(devices, fields[0])
		}
	}
	return devices, nil
}

func validEndpoint(endpoint string) bool {
	if endpoint == "" || len(endpoint) > 256 || strings.ContainsAny(endpoint, " \t\r\n/") {
		return false
	}
	host, port, err := net.SplitHostPort(endpoint)
	if err != nil || host == "" || port == "" {
		return false
	}
	number, err := strconv.Atoi(port)
	return err == nil && number > 0 && number < 65536
}

func savedEndpointPath() string {
	dir, err := os.UserConfigDir()
	if err != nil || dir == "" {
		if home, homeErr := os.UserHomeDir(); homeErr == nil {
			dir = filepath.Join(home, ".config")
		}
	}
	return filepath.Join(dir, "vivo-office-kit", "adb_endpoint")
}

func configPath(name string) string {
	return filepath.Join(filepath.Dir(savedEndpointPath()), name)
}

func readPrivateConfig(name string) string {
	path := configPath(name)
	info, err := os.Lstat(path)
	if err != nil || !info.Mode().IsRegular() || info.Size() > 256 {
		return ""
	}
	stat, ok := info.Sys().(*syscall.Stat_t)
	if !ok || stat.Uid != uint32(os.Getuid()) {
		return ""
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(data))
}

func writePrivateConfig(name, value string) error {
	path := configPath(name)
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(filepath.Dir(path), ".vokit-")
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	defer os.Remove(tmpName)
	if err := tmp.Chmod(0o600); err != nil {
		tmp.Close()
		return err
	}
	if _, err := tmp.WriteString(value + "\n"); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(tmpName, path)
}

func readSavedEndpoint() string {
	return readPrivateConfig("adb_endpoint")
}

func saveEndpoint(endpoint string) {
	if !validEndpoint(endpoint) {
		return
	}
	_ = writePrivateConfig("adb_endpoint", endpoint)
}

func phoneAddressPath() string {
	return configPath("phone_address")
}

// SavePhoneAddress records the phone address discovered by the native session
// so the ADB workspace daemon can retry the legacy tcpip:5555 endpoint even if
// DHCP assigned the phone a new address.
func SavePhoneAddress(address string) error {
	addr, err := netip.ParseAddr(strings.TrimSpace(address))
	if err != nil || !addr.IsPrivate() || addr.Zone() != "" {
		return errors.New("invalid private phone address")
	}
	return writePrivateConfig("phone_address", addr.Unmap().String())
}

func readPhoneAddress() string {
	value := readPrivateConfig("phone_address")
	addr, err := netip.ParseAddr(value)
	if err != nil || !addr.IsPrivate() || addr.Zone() != "" {
		return ""
	}
	return addr.Unmap().String()
}

func defaultGatewayFromRoute(table string) string {
	var best string
	bestMetric := -1
	for _, line := range strings.Split(table, "\n") {
		fields := strings.Fields(line)
		if len(fields) < 8 || fields[1] != "00000000" || fields[7] != "00000000" {
			continue
		}
		flags, flagsErr := strconv.ParseUint(fields[3], 16, 32)
		gateway, gatewayErr := strconv.ParseUint(fields[2], 16, 32)
		metric, metricErr := strconv.Atoi(fields[6])
		if flagsErr != nil || gatewayErr != nil || metricErr != nil || flags&0x2 == 0 || gateway == 0 {
			continue
		}
		if bestMetric >= 0 && metric >= bestMetric {
			continue
		}
		address, ok := netip.AddrFromSlice([]byte{byte(gateway), byte(gateway >> 8), byte(gateway >> 16), byte(gateway >> 24)})
		if !ok || !address.Is4() || !address.IsPrivate() {
			continue
		}
		best = address.String()
		bestMetric = metric
	}
	return best
}

// DefaultGateway returns the private IPv4 gateway of the active route. When
// the PC is connected to the phone's hotspot, this is the phone's address.
func DefaultGateway() string {
	data, err := os.ReadFile("/proc/net/route")
	if err != nil {
		return ""
	}
	return defaultGatewayFromRoute(string(data))
}

func connectEndpoint(ctx context.Context, adbPath, endpoint string) bool {
	if !validEndpoint(endpoint) {
		return false
	}
	connectCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	command := exec.CommandContext(connectCtx, adbPath, "connect", endpoint)
	output, err := command.CombinedOutput()
	text := strings.ToLower(string(output))
	if err != nil && !strings.Contains(text, "already connected") {
		return false
	}
	if strings.Contains(text, "failed") || strings.Contains(text, "cannot") || strings.Contains(text, "unable") {
		return false
	}
	return strings.Contains(text, "connected") || strings.Contains(text, "already")
}

func parseMDNSLine(line string) string {
	if !strings.Contains(line, "_adb-tls-connect._tcp") {
		return ""
	}
	fields := strings.Fields(line)
	for index := len(fields) - 1; index >= 0; index-- {
		field := fields[index]
		if !strings.Contains(field, ":") || strings.Contains(field, "_adb") {
			continue
		}
		if host, port, err := net.SplitHostPort(field); err == nil && host != "" && port != "" {
			if number, convErr := strconv.Atoi(port); convErr == nil && number > 0 && number < 65536 {
				return net.JoinHostPort(host, port)
			}
		}
	}
	return ""
}

func mdnsEndpoints(ctx context.Context, adbPath string) []string {
	discoverCtx, cancel := context.WithTimeout(ctx, 4*time.Second)
	defer cancel()
	command := exec.CommandContext(discoverCtx, adbPath, "mdns", "services")
	output, err := command.Output()
	if err != nil {
		return nil
	}
	seen := map[string]bool{}
	var endpoints []string
	for _, line := range strings.Split(string(output), "\n") {
		endpoint := parseMDNSLine(line)
		if endpoint != "" && !seen[endpoint] {
			seen[endpoint] = true
			endpoints = append(endpoints, endpoint)
		}
	}
	return endpoints
}

// FindDevice finds an authorized USB device or, when none is present,
// reconnects to a paired wireless-debugging device advertised over mDNS.
func FindDevice(ctx context.Context, adbPath, serial string) (string, error) {
	if serial != "" {
		return serial, nil
	}
	if value := os.Getenv("VOKIT_ADB_SERIAL"); value != "" {
		return value, nil
	}
	if devices, err := adbDevices(ctx, adbPath); err == nil && len(devices) > 0 {
		for _, device := range devices {
			if validEndpoint(device) {
				saveEndpoint(device)
			}
		}
		return devices[0], nil
	}
	var candidates []string
	if saved := readSavedEndpoint(); saved != "" {
		candidates = append(candidates, saved)
	}
	if address := readPhoneAddress(); address != "" {
		candidates = append(candidates, net.JoinHostPort(address, "5555"))
	}
	if gateway := DefaultGateway(); gateway != "" {
		candidates = append(candidates, net.JoinHostPort(gateway, "5555"))
	}
	seen := map[string]bool{}
	tryEndpoints := func(endpoints []string) (string, bool) {
		for _, endpoint := range endpoints {
			if seen[endpoint] || !validEndpoint(endpoint) {
				continue
			}
			seen[endpoint] = true
			if !connectEndpoint(ctx, adbPath, endpoint) {
				continue
			}
			devices, err := adbDevices(ctx, adbPath)
			if err == nil && len(devices) > 0 {
				saveEndpoint(endpoint)
				return devices[0], true
			}
		}
		return "", false
	}
	if device, ok := tryEndpoints(candidates); ok {
		return device, nil
	}
	if device, ok := tryEndpoints(mdnsEndpoints(ctx, adbPath)); ok {
		return device, nil
	}
	return "", errors.New("no authorized ADB device found; connect USB or enable paired Wireless debugging")
}

func validPairingCode(code string) bool {
	if len(code) != 6 {
		return false
	}
	for _, r := range code {
		if r < '0' || r > '9' {
			return false
		}
	}
	return true
}

// PairWireless pairs with Android's Wireless debugging dialog and then
// connects to the TLS endpoint advertised over mDNS.
func PairWireless(ctx context.Context, endpoint, code string) (string, error) {
	if !validEndpoint(endpoint) || strings.HasPrefix(endpoint, "-") {
		return "", errors.New("enter the IP address and port shown on the phone")
	}
	host, _, err := net.SplitHostPort(endpoint)
	if err != nil {
		return "", errors.New("invalid wireless debugging address")
	}
	addr, err := netip.ParseAddr(host)
	if err != nil || !addr.IsPrivate() || addr.Zone() != "" {
		return "", errors.New("wireless debugging address must be a private LAN IP")
	}
	if !validPairingCode(code) {
		return "", errors.New("pairing code must be six digits")
	}
	adb := adbBinary()
	pairCtx, cancel := context.WithTimeout(ctx, 30*time.Second)
	defer cancel()
	output, err := exec.CommandContext(pairCtx, adb, "pair", endpoint, code).CombinedOutput()
	text := strings.ToLower(string(output))
	if err != nil || !strings.Contains(text, "success") {
		return "", errors.New("wireless debugging pairing failed; check the address and code")
	}
	deadline := time.Now().Add(12 * time.Second)
	for {
		if devices, deviceErr := adbDevices(ctx, adb); deviceErr == nil {
			for _, device := range devices {
				if validEndpoint(device) {
					saveEndpoint(device)
					return device, nil
				}
			}
		}
		for _, candidate := range mdnsEndpoints(ctx, adb) {
			if !connectEndpoint(ctx, adb, candidate) {
				continue
			}
			devices, deviceErr := adbDevices(ctx, adb)
			if deviceErr != nil {
				continue
			}
			for _, device := range devices {
				if device == candidate {
					saveEndpoint(device)
					return device, nil
				}
			}
		}
		if time.Now().After(deadline) {
			break
		}
		if !sleepContext(ctx, 500*time.Millisecond) {
			return "", ctx.Err()
		}
	}
	return "", errors.New("paired, but Wireless debugging did not advertise a connection; keep Wireless debugging open and retry")
}

func adbRun(ctx context.Context, adbPath, serial string, args ...string) ([]byte, error) {
	command := exec.CommandContext(ctx, adbPath, append([]string{"-s", serial}, args...)...)
	return command.CombinedOutput()
}

func (s *Server) startHelper(ctx context.Context) error {
	runCtx, cancel := context.WithTimeout(ctx, 25*time.Second)
	defer cancel()
	if _, err := adbRun(runCtx, s.adbPath, s.serial, "push", s.jarPath, helperRemote); err != nil {
		return fmt.Errorf("cannot push workspace helper: %w", err)
	}
	// Remove a stale helper from a previous crash; this only matches our class.
	_, _ = adbRun(runCtx, s.adbPath, s.serial, "shell", "pkill", "-f", "com.vokit.workspace.WorkspaceServer")
	forwardOutput, err := adbRun(runCtx, s.adbPath, s.serial, "forward", "tcp:0", "localabstract:"+helperSocket)
	if err != nil {
		return fmt.Errorf("cannot forward workspace helper socket: %w", err)
	}
	port, err := strconv.Atoi(strings.TrimSpace(string(forwardOutput)))
	if err != nil || port <= 0 || port > 65535 {
		return errors.New("adb did not return a workspace forwarding port")
	}
	s.port = port

	helper := exec.Command(s.adbPath, "-s", s.serial, "shell",
		"CLASSPATH="+helperRemote, "app_process", "/", helperClass)
	helper.Stdout = io.Discard
	helper.Stderr = os.Stderr
	if err := helper.Start(); err != nil {
		return errors.New("cannot start workspace helper on phone")
	}
	s.helper = helper
	go func() { _ = helper.Wait() }()

	deadline := time.Now().Add(15 * time.Second)
	var lastErr error
	for time.Now().Before(deadline) {
		conn, dialErr := net.DialTimeout("tcp4", "127.0.0.1:"+strconv.Itoa(port), 300*time.Millisecond)
		if dialErr == nil {
			s.controlMu.Lock()
			s.control = conn
			s.reader = bufio.NewReaderSize(conn, 64*1024)
			s.writer = bufio.NewWriter(conn)
			_, helloErr := s.writer.WriteString("{\"type\":\"control\"}\n")
			if helloErr == nil {
				helloErr = s.writer.Flush()
			}
			s.controlMu.Unlock()
			if helloErr == nil {
				pingCtx, pingCancel := context.WithTimeout(ctx, 2*time.Second)
				_, pingErr := s.controlCallTimeout(pingCtx, map[string]any{"op": "ping"})
				pingCancel()
				if pingErr == nil {
					return nil
				}
			}
			s.invalidateControl()
		}
		lastErr = dialErr
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(150 * time.Millisecond):
		}
	}
	if lastErr == nil {
		lastErr = errors.New("helper did not answer")
	}
	return fmt.Errorf("workspace helper did not become ready: %w", lastErr)
}

func (s *Server) ensureHelper(ctx context.Context) error {
	s.connectMu.Lock()
	defer s.connectMu.Unlock()
	if s.isConnected() {
		return nil
	}
	s.closeHelperLocked()
	device, err := FindDevice(ctx, s.adbPath, s.explicitSerial)
	if err != nil {
		return err
	}
	s.serial = device
	if err := s.startHelper(ctx); err != nil {
		s.closeHelperLocked()
		return err
	}
	return nil
}

func (s *Server) invalidateControl() {
	s.controlMu.Lock()
	defer s.controlMu.Unlock()
	if s.control != nil {
		_ = s.control.Close()
		s.control = nil
	}
	s.reader = nil
	s.writer = nil
}

func (s *Server) isConnected() bool {
	s.controlMu.Lock()
	defer s.controlMu.Unlock()
	return s.control != nil
}

func (s *Server) closeHelperLocked() {
	s.controlMu.Lock()
	if s.control != nil {
		_ = s.control.Close()
		s.control = nil
	}
	s.reader = nil
	s.writer = nil
	s.controlMu.Unlock()
	if s.port != 0 {
		ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		_, _ = adbRun(ctx, s.adbPath, s.serial, "forward", "--remove", "tcp:"+strconv.Itoa(s.port))
		_, _ = adbRun(ctx, s.adbPath, s.serial, "shell", "pkill", "-f", "com.vokit.workspace.WorkspaceServer")
		cancel()
		s.port = 0
	}
	if s.helper != nil && s.helper.Process != nil {
		_ = s.helper.Process.Kill()
		s.helper = nil
	}
}

func (s *Server) closeHelper() {
	s.connectMu.Lock()
	defer s.connectMu.Unlock()
	s.closeHelperLocked()
}

func (s *Server) controlCall(request map[string]any) (map[string]any, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	return s.controlCallTimeout(ctx, request)
}

func (s *Server) controlCallTimeout(ctx context.Context, request map[string]any) (map[string]any, error) {
	s.controlMu.Lock()
	defer s.controlMu.Unlock()
	if s.control == nil {
		return nil, errors.New("workspace helper is not connected")
	}
	encoded, err := json.Marshal(request)
	if err != nil {
		return nil, errors.New("invalid workspace request")
	}
	deadline, ok := ctx.Deadline()
	if !ok {
		deadline = time.Now().Add(15 * time.Second)
	}
	_ = s.control.SetWriteDeadline(deadline)
	if _, err := s.writer.Write(append(encoded, '\n')); err != nil {
		s.dropControlLocked()
		return nil, errors.New("workspace helper write failed")
	}
	if err := s.writer.Flush(); err != nil {
		s.dropControlLocked()
		return nil, errors.New("workspace helper write failed")
	}
	_ = s.control.SetReadDeadline(deadline)
	line, err := s.reader.ReadBytes('\n')
	if err != nil || len(line) > 4*1024*1024 {
		s.dropControlLocked()
		return nil, errors.New("workspace helper response failed")
	}
	var response map[string]any
	if err := json.Unmarshal(line, &response); err != nil {
		return nil, errors.New("workspace helper returned an invalid response")
	}
	if ok, _ := response["ok"].(bool); !ok {
		message, _ := response["error"].(string)
		if message == "" {
			message = "workspace action failed"
		}
		return response, errors.New(message)
	}
	return response, nil
}

func (s *Server) dropControlLocked() {
	if s.control != nil {
		_ = s.control.Close()
		s.control = nil
	}
	s.reader = nil
	s.writer = nil
}

func (s *Server) callControl(ctx context.Context, request map[string]any) (map[string]any, error) {
	if err := s.ensureHelper(ctx); err != nil {
		return nil, err
	}
	if request["op"] == "create" {
		if kind, _ := request["kind"].(string); kind == "app" || kind == "desktop" {
			request["defer_launch"] = true
		}
	}
	response, err := s.controlCallTimeout(ctx, request)
	if err != nil && response == nil && !s.isConnected() {
		if retryErr := s.ensureHelper(ctx); retryErr == nil {
			response, err = s.controlCallTimeout(ctx, request)
		}
	}
	if err == nil && request["op"] == "create" {
		kind, _ := request["kind"].(string)
		if kind == "app" || kind == "desktop" {
			if id, ok := response["display_id"].(float64); ok {
				displayID := strconv.Itoa(int(id))
				modeCtx, cancel := context.WithTimeout(ctx, 5*time.Second)
				serial := s.serial
				_, _ = adbRun(modeCtx, s.adbPath, serial, "shell", "wm", "set-ignore-orientation-request", "-d", displayID, "true")
				if kind == "desktop" {
					_, _ = adbRun(modeCtx, s.adbPath, serial, "shell", "wm", "set-display-windowing-mode", "-d", displayID, "5")
				}
				cancel()
				if kind == "desktop" {
					homeCtx, homeCancel := context.WithTimeout(ctx, 5*time.Second)
					_, _ = s.controlCallTimeout(homeCtx, map[string]any{"op": "home", "displayId": int(id)})
					homeCancel()
				}
				if pkg, _ := request["package"].(string); pkg != "" {
					activity, _ := request["activity"].(string)
					launchCtx, launchCancel := context.WithTimeout(ctx, 10*time.Second)
					launchResponse, launchErr := s.controlCallTimeout(launchCtx, map[string]any{
						"op": "launch", "displayId": int(id), "package": pkg, "activity": activity,
					})
					launchCancel()
					if launchErr != nil {
						response["launched"] = false
						response["launch_error"] = launchErr.Error()
					} else if ok, _ := launchResponse["ok"].(bool); ok {
						response["launched"] = true
					} else {
						response["launched"] = false
					}
				}
			}
		}
	}
	return response, err
}

func listenPrivate(socket string) (net.Listener, func(), error) {
	if !filepath.IsAbs(socket) || strings.ContainsRune(socket, 0) {
		return nil, nil, errors.New("workspace socket must be an absolute path")
	}
	dir := filepath.Dir(socket)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, nil, errors.New("cannot create workspace socket directory")
	}
	if info, err := os.Lstat(socket); err == nil {
		stat, ok := info.Sys().(*syscall.Stat_t)
		if info.Mode()&os.ModeSocket == 0 || !ok || stat.Uid != uint32(os.Getuid()) {
			return nil, nil, errors.New("unsafe existing workspace socket")
		}
		if err := os.Remove(socket); err != nil {
			return nil, nil, errors.New("cannot replace workspace socket")
		}
	} else if !os.IsNotExist(err) {
		return nil, nil, errors.New("cannot inspect workspace socket")
	}
	listener, err := net.Listen("unix", socket)
	if err != nil {
		return nil, nil, errors.New("cannot bind workspace socket")
	}
	if err := os.Chmod(socket, 0o600); err != nil {
		listener.Close()
		return nil, nil, errors.New("cannot secure workspace socket")
	}
	cleanup := func() {
		listener.Close()
		_ = os.Remove(socket)
	}
	return listener, cleanup, nil
}

// Serve runs the workspace daemon until ctx is cancelled.
func Serve(ctx context.Context, socket, serial, jarPath string) error {
	jar, err := findJar(jarPath)
	if err != nil {
		return err
	}
	listener, cleanup, err := listenPrivate(socket)
	if err != nil {
		return err
	}
	defer cleanup()
	stop := context.AfterFunc(ctx, func() { listener.Close() })
	defer stop()

	server := &Server{ctx: ctx, explicitSerial: serial, adbPath: adbBinary(), jarPath: jar, wake: make(chan struct{}, 1)}
	loopDone := make(chan struct{})
	go func() {
		defer close(loopDone)
		for ctx.Err() == nil {
			if err := server.ensureHelper(ctx); err != nil {
				if !server.wait(2 * time.Second) {
					return
				}
				continue
			}
			if _, err := server.controlCall(map[string]any{"op": "ping"}); err != nil {
				server.invalidateControl()
				if !server.wait(300 * time.Millisecond) {
					return
				}
				continue
			}
			if !server.wait(3 * time.Second) {
				return
			}
		}
	}()
	defer func() {
		server.closeHelper()
		<-loopDone
	}()

	var workers sync.WaitGroup
	defer workers.Wait()
	for {
		raw, err := listener.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return nil
			}
			return errors.New("workspace socket accept failed")
		}
		conn, ok := raw.(*net.UnixConn)
		if !ok {
			raw.Close()
			continue
		}
		workers.Add(1)
		go func() {
			defer workers.Done()
			defer conn.Close()
			server.serveConnection(ctx, conn)
		}()
	}
}

func sleepContext(ctx context.Context, delay time.Duration) bool {
	timer := time.NewTimer(delay)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}

func (s *Server) wait(delay time.Duration) bool {
	timer := time.NewTimer(delay)
	defer timer.Stop()
	select {
	case <-s.ctx.Done():
		return false
	case <-s.wake:
		return true
	case <-timer.C:
		return true
	}
}

func (s *Server) signalReconnect() {
	select {
	case s.wake <- struct{}{}:
	default:
	}
}

func (s *Server) serveConnection(ctx context.Context, conn net.Conn) {
	reader := bufio.NewReaderSize(conn, 16*1024)
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	line, err := reader.ReadBytes('\n')
	if err != nil || len(line) > 64*1024 {
		return
	}
	_ = conn.SetReadDeadline(time.Time{})
	var request map[string]any
	decoder := json.NewDecoder(bytes.NewReader(line))
	decoder.UseNumber()
	if decoder.Decode(&request) != nil {
		writeResponse(conn, map[string]any{"ok": false, "error": "invalid request"})
		return
	}
	op, _ := request["op"].(string)
	if op == "stream" {
		s.serveStream(ctx, conn, reader, request)
		return
	}
	if op == "audio" {
		s.serveAudio(ctx, conn)
		return
	}
	if op == "" {
		writeResponse(conn, map[string]any{"ok": false, "error": "missing operation"})
		return
	}
	if op == "ping" {
		writeResponse(conn, map[string]any{"ok": true, "workspace": true, "helper": s.isConnected(), "serial": s.serial})
		return
	}
	if op == "reconnect" {
		s.signalReconnect()
		writeResponse(conn, map[string]any{"ok": true, "reconnecting": true, "helper": s.isConnected()})
		return
	}
	response, err := s.callControl(ctx, request)
	if err != nil && response == nil {
		response = map[string]any{"ok": false, "error": err.Error()}
	}
	writeResponse(conn, response)
}

func writeResponse(conn net.Conn, response map[string]any) {
	data, err := json.Marshal(response)
	if err != nil {
		data = []byte(`{"ok":false,"error":"cannot encode response"}`)
	}
	_ = conn.SetWriteDeadline(time.Now().Add(5 * time.Second))
	_, _ = conn.Write(append(data, '\n'))
}

func helperStream(port int, displayID int) (net.Conn, *bufio.Reader, error) {
	conn, err := net.DialTimeout("tcp4", "127.0.0.1:"+strconv.Itoa(port), 3*time.Second)
	if err != nil {
		return nil, nil, errors.New("workspace helper stream connection failed")
	}
	hello, _ := json.Marshal(map[string]any{"type": "stream", "displayId": displayID})
	if _, err := conn.Write(append(hello, '\n')); err != nil {
		conn.Close()
		return nil, nil, errors.New("workspace helper stream request failed")
	}
	return conn, bufio.NewReaderSize(conn, 64*1024), nil
}

func (s *Server) serveAudio(ctx context.Context, conn net.Conn) {
	if err := s.ensureHelper(ctx); err != nil {
		writeResponse(conn, map[string]any{"ok": false, "error": err.Error()})
		return
	}
	s.connectMu.Lock()
	port := s.port
	s.connectMu.Unlock()
	helperConn, err := net.DialTimeout("tcp4", "127.0.0.1:"+strconv.Itoa(port), 3*time.Second)
	if err != nil {
		writeResponse(conn, map[string]any{"ok": false, "error": "workspace audio connection failed"})
		return
	}
	defer helperConn.Close()
	stop := context.AfterFunc(ctx, func() {
		_ = helperConn.Close()
		_ = conn.Close()
	})
	defer stop()
	if _, err := helperConn.Write([]byte("{\"type\":\"audio\"}\n")); err != nil {
		return
	}
	helperReader := bufio.NewReaderSize(helperConn, 64*1024)
	header := make([]byte, 5)
	for {
		if _, err := io.ReadFull(helperReader, header); err != nil {
			return
		}
		kind := header[0]
		length := binary.BigEndian.Uint32(header[1:])
		if length > 65536 {
			return
		}
		payload := make([]byte, length)
		if _, err := io.ReadFull(helperReader, payload); err != nil {
			return
		}
		if kind != 3 {
			continue
		}
		var packet [5]byte
		packet[0] = 5
		binary.BigEndian.PutUint32(packet[1:], length)
		_ = conn.SetWriteDeadline(time.Now().Add(3 * time.Second))
		if _, err := conn.Write(packet[:]); err != nil {
			return
		}
		if _, err := conn.Write(payload); err != nil {
			return
		}
	}
}

func (s *Server) serveStream(ctx context.Context, conn net.Conn, localReader *bufio.Reader, request map[string]any) {
	displayValue, ok := request["displayId"]
	if !ok {
		writeResponse(conn, map[string]any{"ok": false, "error": "missing displayId"})
		return
	}
	var displayID int
	switch value := displayValue.(type) {
	case json.Number:
		parsed, err := value.Int64()
		if err != nil {
			writeResponse(conn, map[string]any{"ok": false, "error": "invalid displayId"})
			return
		}
		displayID = int(parsed)
	case float64:
		displayID = int(value)
	default:
		writeResponse(conn, map[string]any{"ok": false, "error": "invalid displayId"})
		return
	}
	if err := s.ensureHelper(ctx); err != nil {
		writeResponse(conn, map[string]any{"ok": false, "error": err.Error()})
		return
	}
	s.connectMu.Lock()
	port := s.port
	s.connectMu.Unlock()
	helperConn, helperReader, err := helperStream(port, displayID)
	if err != nil {
		writeResponse(conn, map[string]any{"ok": false, "error": err.Error()})
		return
	}
	defer helperConn.Close()
	stop := context.AfterFunc(ctx, func() {
		_ = helperConn.Close()
		_ = conn.Close()
	})
	defer stop()

	inputDone := make(chan struct{})
	go func() {
		defer close(inputDone)
		defer helperConn.Close()
		for {
			line, err := localReader.ReadBytes('\n')
			if err != nil || len(line) > 16*1024 || !json.Valid(line) {
				return
			}
			if _, err := helperConn.Write(line); err != nil {
				return
			}
		}
	}()
	defer func() {
		_ = helperConn.Close()
		<-inputDone
	}()

	header := make([]byte, 5)
	for {
		if _, err := io.ReadFull(helperReader, header); err != nil {
			return
		}
		kind := header[0]
		length := binary.BigEndian.Uint32(header[1:])
		if length > service.MaxMediaPacket {
			return
		}
		payload := make([]byte, length)
		if _, err := io.ReadFull(helperReader, payload); err != nil {
			return
		}
		var outKind byte
		switch kind {
		case 1:
			outKind = service.MediaInfo
		case 2:
			outKind = service.MediaVideo
		default:
			continue
		}
		var packet [5]byte
		packet[0] = outKind
		binary.BigEndian.PutUint32(packet[1:], length)
		_ = conn.SetWriteDeadline(time.Now().Add(3 * time.Second))
		if _, err := conn.Write(packet[:]); err != nil {
			return
		}
		if _, err := conn.Write(payload); err != nil {
			return
		}
	}
}
