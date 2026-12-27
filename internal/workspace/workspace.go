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
	serial    string
	adbPath   string
	jarPath   string
	port      int
	helper    *exec.Cmd
	controlMu sync.Mutex
	control   net.Conn
	reader    *bufio.Reader
	writer    *bufio.Writer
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

func FindDevice(ctx context.Context, adbPath, serial string) (string, error) {
	if serial != "" {
		return serial, nil
	}
	if value := os.Getenv("VOKIT_ADB_SERIAL"); value != "" {
		return value, nil
	}
	cmd := exec.CommandContext(ctx, adbPath, "devices")
	output, err := cmd.Output()
	if err != nil {
		return "", errors.New("adb device discovery failed; install adb or connect a phone")
	}
	for _, line := range strings.Split(string(output), "\n") {
		fields := strings.Fields(line)
		if len(fields) >= 2 && fields[1] == "device" && !strings.HasPrefix(fields[0], "List") {
			return fields[0], nil
		}
	}
	return "", errors.New("no authorized ADB device found; connect USB or configure wireless ADB")
}

func adbRun(ctx context.Context, adbPath, serial string, args ...string) ([]byte, error) {
	command := exec.CommandContext(ctx, adbPath, append([]string{"-s", serial}, args...)...)
	return command.CombinedOutput()
}

func (s *Server) startHelper(ctx context.Context) error {
	if _, err := adbRun(ctx, s.adbPath, s.serial, "push", s.jarPath, helperRemote); err != nil {
		return fmt.Errorf("cannot push workspace helper: %w", err)
	}
	// Remove a stale helper from a previous crash; this only matches our class.
	_, _ = adbRun(ctx, s.adbPath, s.serial, "shell", "pkill", "-f", "com.vokit.workspace.WorkspaceServer")
	forwardOutput, err := adbRun(ctx, s.adbPath, s.serial, "forward", "tcp:0", "localabstract:"+helperSocket)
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
		conn, err := net.DialTimeout("tcp4", "127.0.0.1:"+strconv.Itoa(port), 300*time.Millisecond)
		if err == nil {
			s.control = conn
			s.reader = bufio.NewReaderSize(conn, 64*1024)
			s.writer = bufio.NewWriter(conn)
			if _, err := s.writer.WriteString("{\"type\":\"control\"}\n"); err == nil {
				err = s.writer.Flush()
			}
			if err == nil {
				if _, err := s.controlCall(map[string]any{"op": "ping"}); err == nil {
					return nil
				}
			}
			conn.Close()
		}
		lastErr = err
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

func (s *Server) closeHelper() {
	if s.control != nil {
		_ = s.control.Close()
		s.control = nil
	}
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

func (s *Server) controlCall(request map[string]any) (map[string]any, error) {
	s.controlMu.Lock()
	defer s.controlMu.Unlock()
	if s.control == nil {
		return nil, errors.New("workspace helper is not connected")
	}
	encoded, err := json.Marshal(request)
	if err != nil {
		return nil, errors.New("invalid workspace request")
	}
	_ = s.control.SetWriteDeadline(time.Now().Add(5 * time.Second))
	if _, err := s.writer.Write(append(encoded, '\n')); err != nil {
		return nil, errors.New("workspace helper write failed")
	}
	if err := s.writer.Flush(); err != nil {
		return nil, errors.New("workspace helper write failed")
	}
	_ = s.control.SetReadDeadline(time.Now().Add(15 * time.Second))
	line, err := s.reader.ReadBytes('\n')
	if err != nil || len(line) > 4*1024*1024 {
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
	adb := adbBinary()
	device, err := FindDevice(ctx, adb, serial)
	if err != nil {
		return err
	}
	server := &Server{serial: device, adbPath: adb, jarPath: jar}
	if err := server.startHelper(ctx); err != nil {
		server.closeHelper()
		return err
	}
	defer server.closeHelper()

	listener, cleanup, err := listenPrivate(socket)
	if err != nil {
		return err
	}
	defer cleanup()
	stop := context.AfterFunc(ctx, func() { listener.Close() })
	defer stop()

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
	if op == "" {
		writeResponse(conn, map[string]any{"ok": false, "error": "missing operation"})
		return
	}
	response, err := s.controlCall(request)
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
	helperConn, helperReader, err := helperStream(s.port, displayID)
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
