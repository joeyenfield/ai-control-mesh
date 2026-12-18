package update

import (
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func digest(data string) string {
	hash := sha256.Sum256([]byte(data))
	return hex.EncodeToString(hash[:])
}

// releaseServer plays the server's /downloads for version: an index of files, and the files.
func releaseServer(t *testing.T, version string, files map[string]string) *httptest.Server {
	t.Helper()
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/downloads/index.json" {
			index := Index{ServerVersion: version, Version: version, Exact: true}
			for path, data := range files {
				index.Files = append(index.Files, File{Path: path, Name: filepath.Base(path), Size: int64(len(data)), SHA256: digest(data), URL: "/downloads/" + version + "/" + path})
			}
			_ = json.NewEncoder(w).Encode(index)
			return
		}
		data, ok := files[strings.TrimPrefix(r.URL.Path, "/downloads/"+version+"/")]
		if !ok {
			http.NotFound(w, r)
			return
		}
		_, _ = w.Write([]byte(data))
	}))
	t.Cleanup(server.Close)
	return server
}

// TestAProgramWithAReleaseKeyTakesOnlyBuildsSignedWithIt mirrors client/internal/update/signature_test.go.
func TestAProgramWithAReleaseKeyTakesOnlyBuildsSignedWithIt(t *testing.T) {
	public, private, _ := ed25519.GenerateKey(rand.Reader)
	_, other, _ := ed25519.GenerateKey(rand.Reader)
	old := ReleaseKey
	ReleaseKey = base64.StdEncoding.EncodeToString(public)
	t.Cleanup(func() { ReleaseKey = old })
	path := "linux-amd64/artifact/agent-machine"
	sign := func(key ed25519.PrivateKey, version, data string) map[string]string {
		return map[string]string{path: data, path + ".sig": base64.StdEncoding.EncodeToString(ed25519.Sign(key, SignedMessage(version, path, digest(data))))}
	}
	update := func(files map[string]string) (string, error) {
		server := releaseServer(t, "0.6.0", files)
		dir := t.TempDir()
		_ = os.WriteFile(filepath.Join(dir, "agent-machine"), []byte("old"), 0o755)
		index, err := Fetch(server.URL)
		if err != nil {
			t.Fatal(err)
		}
		steps, err := Plan(index, "linux-amd64", dir, programs)
		if err != nil {
			t.Fatal(err)
		}
		err = Apply(server.URL, steps)
		data, _ := os.ReadFile(filepath.Join(dir, "agent-machine"))
		return string(data), err
	}
	if got, err := update(sign(private, "0.6.0", "new")); err != nil || got != "new" {
		t.Fatalf("a signed build: %q %v", got, err)
	}
	for what, files := range map[string]map[string]string{
		"unsigned":      {path: "new"},
		"another key":   sign(other, "0.6.0", "new"),
		"older version": sign(private, "0.5.0", "new"),
	} {
		if got, err := update(files); err == nil || !strings.Contains(err.Error(), "sign") || got != "old" {
			t.Fatalf("%s: %q %v", what, got, err)
		}
	}
}
