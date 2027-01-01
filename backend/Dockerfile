FROM golang:1.26-alpine AS builder
ENV GOTOOLCHAIN=auto
WORKDIR /app
COPY go.mod ./
COPY . .
RUN go get \
      go.mau.fi/whatsmeow@latest \
      github.com/gorilla/websocket@latest \
      modernc.org/sqlite@latest \
      google.golang.org/protobuf@latest \
    && go mod tidy \
    && CGO_ENABLED=0 go build -trimpath -ldflags="-s -w" -o /nexus-backend .

FROM alpine:3.20
RUN apk add --no-cache ca-certificates ffmpeg
WORKDIR /data
COPY --from=builder /nexus-backend /usr/local/bin/nexus-backend
ENV PORT=8765
ENV NEXUS_BIND_ADDR=0.0.0.0:8765
ENV DB_PATH=/data/nexus_wa.db
ENV TEMP_DIR=/tmp/nexus_media
EXPOSE 8765
CMD ["nexus-backend"]
