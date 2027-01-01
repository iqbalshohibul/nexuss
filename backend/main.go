package main

import (
	"context"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"runtime/debug"
	"strings"
	"syscall"
	"time"

	"nexus-wa-backend/internal/api"
	"nexus-wa-backend/internal/wa"
)

func main() {
	configureAndroidSafeDNS()
	configureRuntimeTuning()

	port := getenv("PORT", "8765")
	addr := getenv("NEXUS_BIND_ADDR", "127.0.0.1:"+port)
	rawDBPath := getenv("DB_PATH", getenv("NEXUS_SESSION_DB", "nexus_wa.db"))
	tempDir := getenv("TEMP_DIR", os.TempDir())
	authToken := getenv("AUTH_TOKEN", os.Getenv("NEXUS_API_TOKEN"))
	ffmpegPath := os.Getenv("FFMPEG_PATH")

	if err := os.MkdirAll(tempDir, 0o755); err != nil {
		log.Printf("WARN: could not create TEMP_DIR %s: %v", tempDir, err)
	}
	if !strings.HasPrefix(rawDBPath, "file:") {
		if dir := filepath.Dir(rawDBPath); dir != "" && dir != "." {
			_ = os.MkdirAll(dir, 0o755)
		}
	}
	dbDSN := normalizeSQLiteDSN(rawDBPath)

	log.Printf("Booting NEXUS WA Backend (addr=%s, db=%s, temp=%s, ffmpeg_env=%v, auth_configured=%v, gogc=%s, gomemlimit=%s)",
		addr, rawDBPath, tempDir, ffmpegPath != "", authToken != "", os.Getenv("GOGC"), os.Getenv("GOMEMLIMIT"))

	ctx := context.Background()
	manager, err := wa.NewManager(ctx, dbDSN, tempDir)
	if err != nil {
		log.Fatalf("Failed to initialize whatsmeow manager: %v", err)
	}
	defer manager.Close()

	// Restore existing WhatsApp session automatically if already paired
	if manager.HasExistingSession() {
		log.Println("Existing WhatsApp session found; reconnecting...")
		if err := manager.ConnectOnly(); err != nil {
			log.Printf("Auto-reconnect warning: %v", err)
		}
	}

	server := api.NewServer(manager, authToken, tempDir, ffmpegPath)
	httpServer := &http.Server{
		Addr:              addr,
		Handler:           server.Routes(),
		ReadHeaderTimeout: 10 * time.Second,
		MaxHeaderBytes:    1 << 20,
	}

	go func() {
		log.Printf("NEXUS WhatsApp Backend listening on http://%s", addr)
		if authToken == "" {
			log.Println("WARN: AUTH_TOKEN is empty; bind strictly to 127.0.0.1 for local loopback use.")
		}
		if err := httpServer.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			log.Fatalf("HTTP server error: %v", err)
		}
	}()

	sig := make(chan os.Signal, 1)
	signal.Notify(sig, os.Interrupt, syscall.SIGTERM)
	<-sig

	log.Println("Graceful shutdown initiated...")
	shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	_ = httpServer.Shutdown(shutdownCtx)
	manager.Disconnect()
}

// configureRuntimeTuning keeps Go backend responsive yet memory-friendly on Android phones.
func configureRuntimeTuning() {
	if os.Getenv("GOGC") == "" {
		debug.SetGCPercent(60)
	}
	if os.Getenv("GOMEMLIMIT") == "" {
		// Default 256 MiB soft memory ceiling unless Android passes a dynamic limit
		debug.SetMemoryLimit(256 * 1024 * 1024)
	}
}

// configureAndroidSafeDNS ensures DNS resolution works inside an Android APK sandbox
// where /etc/resolv.conf may be absent by falling back to public DNS resolvers.
func configureAndroidSafeDNS() {
	if _, err := os.Stat("/etc/resolv.conf"); err == nil {
		return
	}
	log.Println("INFO: /etc/resolv.conf not found (Android sandbox); enabling public DNS fallback (8.8.8.8 / 1.1.1.1).")
	servers := []string{"8.8.8.8:53", "1.1.1.1:53", "8.8.4.4:53"}
	dialer := &net.Dialer{Timeout: 4 * time.Second}
	net.DefaultResolver = &net.Resolver{
		PreferGo: true,
		Dial: func(ctx context.Context, network, address string) (net.Conn, error) {
			var lastErr error
			for _, srv := range servers {
				conn, err := dialer.DialContext(ctx, "udp", srv)
				if err == nil {
					return conn, nil
				}
				lastErr = err
			}
			return nil, lastErr
		},
	}
}

func normalizeSQLiteDSN(raw string) string {
	dsn := strings.TrimSpace(raw)
	if !strings.HasPrefix(dsn, "file:") {
		dsn = "file:" + dsn
	}
	if !strings.Contains(dsn, "_pragma=") && !strings.Contains(dsn, "_foreign_keys=") {
		sep := "?"
		if strings.Contains(dsn, "?") {
			sep = "&"
		}
		dsn += sep + "_pragma=foreign_keys(1)&_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)"
	}
	return dsn
}

func getenv(key, fallback string) string {
	if v := strings.TrimSpace(os.Getenv(key)); v != "" {
		return v
	}
	return fallback
}
