#!/usr/bin/env sh
set -e
MODE="${1:-debug}"

# Optional: cross-compile embedded Go backend if Go + Android NDK are installed
if [ -n "$ANDROID_NDK_HOME" ] && command -v go >/dev/null 2>&1; then
  CC_BIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android24-clang"
  if [ -x "$CC_BIN" ]; then
    echo "Cross-compiling embedded Go backend (arm64-v8a)..."
    mkdir -p app/src/main/jniLibs/arm64-v8a
    (
      cd backend
      GOTOOLCHAIN=auto go get \
        go.mau.fi/whatsmeow@latest \
        github.com/gorilla/websocket@latest \
        modernc.org/sqlite@latest \
        google.golang.org/protobuf@latest
      GOTOOLCHAIN=auto go mod tidy
      GOTOOLCHAIN=auto GOOS=android GOARCH=arm64 CGO_ENABLED=1 CC="$CC_BIN" \
        go build -trimpath -ldflags="-s -w" -o ../app/src/main/jniLibs/arm64-v8a/libnexusbackend.so .
    )
  fi
fi

if [ "$MODE" = "release" ]; then
  if [ -f ./gradlew ]; then ./gradlew :app:assembleRelease; else gradle :app:assembleRelease; fi
else
  if [ -f ./gradlew ]; then ./gradlew :app:assembleDebug; else gradle :app:assembleDebug; fi
fi
echo "Build complete. Check app/build/outputs/apk/$MODE/"
