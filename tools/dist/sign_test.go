package main

import (
	"archive/zip"
	"bytes"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestASignedBuildSignsWhatUpdatesInstallAndBuildsItsKeyIn(t *testing.T) {
	dir := t.TempDir()
	file := filepath.Join(dir, "release.key")
	public, err := newReleaseKey(file)
	if err != nil {
		t.Fatal(err)
	}
	// A key is never replaced: programs built with it would stop taking updates.
	if _, err := newReleaseKey(file); err == nil || !strings.Contains(err.Error(), "already") {
		t.Fatalf("a second key over the first: %v", err)
	}
	if info, _ := os.Stat(file); info.Mode().Perm()&0o077 != 0 {
		t.Fatalf("the key file is readable by others: %v", info.Mode())
	}

	// Without the variable: nothing signed, nothing built in.
	t.Setenv(ReleaseKeyEnv, "")
	if key, err := loadReleaseKey(); key != nil || err != nil {
		t.Fatalf("no key: %v %v", key, err)
	}
	releaseKey = nil
	if signature, err := signFile(dir, "1.0.0", "x"); signature != "" || err != nil {
		t.Fatalf("signed without a key: %q %v", signature, err)
	}
	if flag, _ := releaseKeyFlag(dir); flag != "" {
		t.Fatalf("a key built in without one: %q", flag)
	}

	t.Setenv(ReleaseKeyEnv, file)
	key, err := loadReleaseKey()
	if err != nil {
		t.Fatal(err)
	}
	releaseKey = key
	t.Cleanup(func() { releaseKey = nil })
	if releasePublic() != public {
		t.Fatalf("public half %s, made %s", releasePublic(), public)
	}

	// Each program's signature covers the version, its path and its SHA-256, as the updates check them.
	release := filepath.Join(dir, "release")
	path := "linux-amd64/artifact/agent"
	_ = os.MkdirAll(filepath.Join(release, "linux-amd64", "artifact"), 0o755)
	_ = os.WriteFile(filepath.Join(release, filepath.FromSlash(path)), []byte("the agent"), 0o755)
	signature, err := signFile(release, "1.0.0", path)
	if err != nil || signature != path+".sig" {
		t.Fatalf("%q %v", signature, err)
	}
	text, _ := os.ReadFile(filepath.Join(release, filepath.FromSlash(signature)))
	raw, _ := base64.StdEncoding.DecodeString(strings.TrimSpace(string(text)))
	sum := sha256.Sum256([]byte("the agent"))
	decoded, _ := base64.StdEncoding.DecodeString(public)
	want := "ai-control-mesh release 1\n1.0.0\n" + path + "\n" + hex.EncodeToString(sum[:]) + "\n"
	if string(SignedMessage("1.0.0", path, strings.ToUpper(hex.EncodeToString(sum[:])))) != want || !ed25519.Verify(decoded, []byte(want), raw) {
		t.Fatal("the signature doesn't verify over the message the updates check")
	}

	// The programs and the wheel get the public half built in.
	module := filepath.Join(dir, "client")
	_ = os.MkdirAll(module, 0o755)
	_ = os.WriteFile(filepath.Join(module, "go.mod"), []byte("module ai-control-mesh/client\r\n\ngo 1.24\n"), 0o644)
	if flag, err := releaseKeyFlag(module); err != nil || flag != " -X ai-control-mesh/client/internal/update.ReleaseKey="+public {
		t.Fatalf("%q %v", flag, err)
	}
	project := writeTestProject(t)
	parsed, err := ReadPyProject(filepath.Join(project, "pyproject.toml"))
	if err != nil {
		t.Fatal(err)
	}
	_, data, err := Wheel(project, parsed, "1.2.0")
	if err != nil {
		t.Fatal(err)
	}
	reader, _ := zip.NewReader(bytes.NewReader(data), int64(len(data)))
	for _, entry := range reader.File {
		if entry.Name == "agent_py/_version.py" {
			opened, _ := entry.Open()
			content, _ := io.ReadAll(opened)
			if !strings.Contains(string(content), `RELEASE_KEY = "`+public+`"`) {
				t.Fatalf("the wheel has no key: %s", content)
			}
			return
		}
	}
	t.Fatal("no _version.py in the wheel")
}
