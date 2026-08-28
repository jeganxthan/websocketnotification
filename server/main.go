// notifymirror — lightweight phone-to-laptop notification mirroring server.
// Runs on the laptop, accepts a single WebSocket client (the Android app),
// and calls notify-send for each incoming JSON notification payload.
package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/exec"
	"sync"
	"syscall"
	"time"

	"nhooyr.io/websocket"
)

// ---------------------------------------------------------------------------
// Configuration & globals
// ---------------------------------------------------------------------------

var (
	// Secret token the phone must send as its very first WebSocket text frame.
	secret string
	// fifoPath is the named pipe where JSON notifications are written for
	// local consumers (e.g. the Dynamic Glacier island).
	fifoPath = "/tmp/notifymirror.fifo"
)

// activeConn tracks the single live client so we can reject duplicates.
var activeConn struct {
	sync.Mutex
	c   *websocket.Conn
	ctx context.CancelFunc
}

// fifoWriter is a handle to the named pipe that streams JSON notification
// lines to local consumers (Dynamic Glacier island).
var fifoWriter *os.File

// ---------------------------------------------------------------------------
// Notification payload — keep in sync with the Android JSON encoder.
// ---------------------------------------------------------------------------

// Notification mirrors the JSON object sent by the Android app.
// Fields are intentionally kept minimal to reduce radio/battery usage.
type Notification struct {
	Title string `json:"title"`
	Text  string `json:"text"`
	App   string `json:"app"` // Android package name
}

// readWithTimeout wraps c.Read into a child context that times out after d.
// This is the idiomatic approach for nhooyr.io/websocket.
func readWithTimeout(ctx context.Context, c *websocket.Conn, d time.Duration) (websocket.MessageType, []byte, error) {
	readCtx, cancel := context.WithTimeout(ctx, d)
	defer cancel()
	return c.Read(readCtx)
}

// ---------------------------------------------------------------------------
// WebSocket handler
// ---------------------------------------------------------------------------

func handleWS(w http.ResponseWriter, r *http.Request) {
	// --- upgrade HTTP → WebSocket ---
	ctx, cancel := context.WithCancel(r.Context())
	c, err := websocket.Accept(w, r, &websocket.AcceptOptions{
		// No same-origin check needed — this is a LAN tool.
		InsecureSkipVerify: true,
	})
	if err != nil {
		log.Printf("ws accept error: %v", err)
		cancel()
		return
	}

	log.Printf("client connected from %s; awaiting authentication", r.RemoteAddr)

	// --- enforce single-connection policy ---
	activeConn.Lock()
	if activeConn.c != nil {
		activeConn.Unlock()
		log.Printf("rejecting second client from %s", r.RemoteAddr)
		c.Close(websocket.StatusPolicyViolation, "only one client allowed")
		cancel()
		return
	}
	activeConn.c = c
	activeConn.ctx = cancel
	activeConn.Unlock()

	// Cleanup on any exit path.
	defer func() {
		c.Close(websocket.StatusNormalClosure, "server shutting down")
		activeConn.Lock()
		activeConn.c = nil
		activeConn.ctx = nil
		activeConn.Unlock()
		cancel()
		log.Printf("client disconnected from %s", r.RemoteAddr)
		// Write disconnect event to FIFO
		if fifoWriter != nil {
			discEvent, _ := json.Marshal(map[string]string{"event": "disconnected"})
			discEvent = append(discEvent, '\n')
			fifoWriter.Write(discEvent)
		}
	}()

	// --- ping/pong keepalive (20 s ping interval) ---
	// nhooyr/websocket auto-responds to pings with pongs, and auto-responds
	// to pongs internally.  We just need to send pings periodically.
	pingTicker := time.NewTicker(20 * time.Second)
	defer pingTicker.Stop()

	go func() {
		for {
			select {
			case <-pingTicker.C:
				if err := c.Ping(ctx); err != nil {
					log.Printf("ping failed: %v", err)
					cancel()
					return
				}
			case <-ctx.Done():
				return
			}
		}
	}()

	// --- authentication: first message MUST be the shared secret ---
	// Give the client 10 seconds to send its auth token.
	msgType, msg, err := readWithTimeout(ctx, c, 10*time.Second)
	if err != nil {
		log.Printf("auth read error: %v", err)
		return
	}
	if msgType != websocket.MessageText {
		log.Printf("auth: expected text frame, got type %d", msgType)
		c.Close(websocket.StatusPolicyViolation, "expected text")
		return
	}
	if string(msg) != secret {
		log.Printf("auth: bad token from %s", r.RemoteAddr)
		c.Close(websocket.StatusPolicyViolation, "invalid token")
		return
	}
	log.Printf("client authenticated")
	// Do not consider a client connected until it has successfully
	// authenticated.  The Android client uses this acknowledgement to avoid
	// presenting a merely-running service as a live connection.
	if err := c.Write(ctx, websocket.MessageText, []byte(`{"event":"authenticated"}`)); err != nil {
		log.Printf("auth acknowledgement error: %v", err)
		return
	}
	if fifoWriter != nil {
		connEvent, _ := json.Marshal(map[string]string{"event": "connected"})
		connEvent = append(connEvent, '\n')
		if _, err := fifoWriter.Write(connEvent); err != nil {
			log.Printf("fifo connection-event write error: %v", err)
		}
	}

	// --- main read loop: stream notifications ---
	for {
		select {
		case <-ctx.Done():
			return
		default:
		}

		// Use a 60-second read timeout to detect dead connections between pings.
		msgType, msg, err := readWithTimeout(ctx, c, 60*time.Second)
		if err != nil {
			if ctx.Err() != nil {
				return // graceful shutdown
			}
			log.Printf("read error: %v", err)
			return
		}
		if msgType != websocket.MessageText {
			continue // ignore binary frames
		}

		// Parse JSON notification.
		var n Notification
		if err := json.Unmarshal(msg, &n); err != nil {
			log.Printf("bad JSON: %v", err)
			continue
		}

		// --- dispatch via notify-send ---
		args := []string{n.Title, n.Text}
		if n.App != "" {
			// Prefix the app package name so the user knows where the
			// notification originated.  For call/SMS-specific formatting
			// later, you can match on n.App and build richer strings.
			args[1] = fmt.Sprintf("[%s] %s", n.App, n.Text)
		}
		cmd := exec.CommandContext(ctx, "notify-send", args...)
		if out, err := cmd.CombinedOutput(); err != nil {
			log.Printf("notify-send error: %v  output: %s", err, out)
		}

		// --- write JSON line to FIFO for local consumers ---
		if fifoWriter != nil {
			line, _ := json.Marshal(n)
			line = append(line, '\n')
			if _, err := fifoWriter.Write(line); err != nil {
				log.Printf("fifo write error: %v", err)
			}
		}
	}
}

// openFifoWriter opens the FIFO for writing (blocks until a reader connects).
func openFifoWriter() {
	f, err := os.OpenFile(fifoPath, os.O_WRONLY, 0644)
	if err != nil {
		log.Printf("fifo open error: %v", err)
		return
	}
	fifoWriter = f
	log.Printf("fifo connected — streaming notifications")
}

// ---------------------------------------------------------------------------
// HTTP server bootstrap
// ---------------------------------------------------------------------------

func main() {
	// Allow overriding the secret via -secret flag or NOTIFY_SECRET env var.
	flag.StringVar(&secret, "secret", "", "shared-secret authentication token")
	flag.Parse()

	if secret == "" {
		secret = os.Getenv("NOTIFY_SECRET")
	}
	if secret == "" {
		// Generate a throwaway secret for quick testing — but warn loudly.
		secret = fmt.Sprintf("changeme-%d", time.Now().UnixNano()%100000)
		log.Printf("WARNING: no -secret flag or NOTIFY_SECRET env; using random token: %s", secret)
	}

	// --- FIFO for local consumers ---
	os.Remove(fifoPath) // clean up stale pipe
	if err := syscall.Mkfifo(fifoPath, 0644); err != nil {
		log.Printf("fifo mkfifo error (non-fatal): %v", err)
	} else {
		log.Printf("notifications available at %s (waiting for reader)", fifoPath)
		go openFifoWriter()
	}

	// Log LAN addresses so the user knows what to type into the Android app.
	addrs, err := net.InterfaceAddrs()
	if err == nil {
		for _, a := range addrs {
			if ipNet, ok := a.(*net.IPNet); ok && !ipNet.IP.IsLoopback() {
				log.Printf("listening on %s:8765", ipNet.IP)
			}
		}
	}

	mux := http.NewServeMux()
	mux.HandleFunc("/ws", handleWS)

	srv := &http.Server{
		Addr:    "0.0.0.0:8765",
		Handler: mux,
		// Idle timeout keeps resources low when no client is connected.
		IdleTimeout:  30 * time.Second,
		ReadTimeout:  65 * time.Second,
		WriteTimeout: 65 * time.Second,
	}

	log.Printf("notifymirror server starting on :8765")
	if err := srv.ListenAndServe(); err != nil {
		log.Fatalf("server died: %v", err)
	}
}
