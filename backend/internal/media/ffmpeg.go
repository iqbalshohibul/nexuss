package media

import (
	"fmt"
	"os"
	"os/exec"
	"strconv"
)

const DefaultMaxStickerBytes int64 = 1048576

// ResolveFFmpegPath locates ffmpeg via explicit path, FFMPEG_PATH env var, or system PATH.
// Never assumes Termux paths.
func ResolveFFmpegPath(explicit string) (string, error) {
	if explicit != "" {
		if info, err := os.Stat(explicit); err == nil && !info.IsDir() {
			return explicit, nil
		}
	}
	if envPath := os.Getenv("FFMPEG_PATH"); envPath != "" {
		if info, err := os.Stat(envPath); err == nil && !info.IsDir() {
			return envPath, nil
		}
	}
	return exec.LookPath("ffmpeg")
}

// EncodeAnimatedWebPAdaptive encodes video sequentially via FFmpeg (no nearest-keyframe jumping)
// stepping down FPS -> resolution -> quality until <= maxBytes.
// Returns a clear error if ffmpeg is unavailable so the Android app uses its native Kotlin pipeline.
func EncodeAnimatedWebPAdaptive(inputPath, outputPath, ffmpegOverride string, maxDurationSec int, maxBytes int64, maxFps, initialQuality int) error {
	ffmpegBin, err := ResolveFFmpegPath(ffmpegOverride)
	if err != nil {
		return fmt.Errorf("ffmpeg binary not available on this host; use Android native media pipeline")
	}
	if maxDurationSec < 2 {
		maxDurationSec = 8
	}
	if maxBytes <= 0 {
		maxBytes = DefaultMaxStickerBytes
	}
	if maxFps < 4 {
		maxFps = 15
	}
	if initialQuality < 20 || initialQuality > 100 {
		initialQuality = 72
	}

	plans := []struct {
		fps     int
		size    int
		quality int
	}{
		{maxFps, 512, initialQuality},
		{max(4, maxFps-3), 512, max(28, initialQuality-7)},
		{max(4, maxFps-5), 448, max(28, initialQuality-12)},
		{max(4, maxFps-7), 384, max(28, initialQuality-20)},
		{6, 320, 42},
	}

	for _, p := range plans {
		filter := fmt.Sprintf(
			"fps=%d,scale=%d:%d:force_original_aspect_ratio=decrease,pad=%d:%d:(ow-iw)/2:(oh-ih)/2:color=0x00000000",
			p.fps, p.size, p.size, p.size, p.size,
		)
		cmd := exec.Command(
			ffmpegBin, "-y",
			"-i", inputPath,
			"-t", strconv.Itoa(maxDurationSec),
			"-vf", filter,
			"-vsync", "cfr",
			"-vcodec", "libwebp",
			"-lossless", "0",
			"-compression_level", "6",
			"-q:v", strconv.Itoa(p.quality),
			"-loop", "0",
			"-an",
			outputPath,
		)
		if err := cmd.Run(); err != nil {
			continue
		}
		info, err := os.Stat(outputPath)
		if err == nil && info.Size() <= maxBytes {
			return nil
		}
	}
	return fmt.Errorf("could not encode animated WebP under %d bytes with acceptable smoothness", maxBytes)
}
