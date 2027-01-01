#!/data/data/com.termux/files/usr/bin/sh
set -e
echo "Installing NEXUS WhatsApp Backend dependencies in Termux..."
pkg update -y && pkg install -y golang ffmpeg sqlite clang
cd "$(dirname "$0")/.."
go mod tidy
CGO_ENABLED=1 go build -o nexus-backend main.go
echo "Built nexus-backend successfully!"
echo "Run with: NEXUS_BIND_ADDR=127.0.0.1:8765 ./nexus-backend"
