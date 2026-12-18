package update

import (
	"crypto/ed25519"
	"crypto/rand"
	"encoding/base64"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// signed is files with a release signature beside each program, by key, as tools/dist writes them.
func signed(key ed25519.PrivateKey, version, platform string, programs map[string]string) map[string]string {
	files := map[string]string{}
	for name, data := range programs {
		path := platform + "/artifact/" + name
		files[path] = data
		files[path+".sig"] = base64.StdEncoding.EncodeToString(ed25519.Sign(key, SignedMessage(version, path, sum(data)))) + "\n"
	}
	return files
}

func TestAProgramWithAReleaseKeyTakesOnlyBuildsSignedWithIt(t *testing.T) {
	public, private, _ := ed25519.GenerateKey(rand.Reader)
	_, other, _ := ed25519.GenerateKey(rand.Reader)
	old := ReleaseKey
	ReleaseKey = base64.StdEncoding.EncodeToString(public)
	t.Cleanup(func() { ReleaseKey = old })
	platform := "linux-amd64"
	programs := map[string]string{}
	for _, name := range Programs {
		programs[name] = "new " + name
	}
	update := func(files map[string]string, version string) (string, error) {
		server, _ := downloads(t, version, files, nil)
		dir := t.TempDir()
		for _, name := range Programs {
			_ = os.WriteFile(filepath.Join(dir, name), []byte("old "+name), 0o755)
		}
		index, err := Fetch(server.URL)
		if err != nil {
			t.Fatal(err)
		}
		steps, err := Plan(index, platform, dir, Programs)
		if err != nil {
			t.Fatal(err)
		}
		err = Apply(server.URL, steps)
		data, _ := os.ReadFile(filepath.Join(dir, Programs[0]))
		return string(data), err
	}

	if got, err := update(signed(private, "0.6.0", platform, programs), "0.6.0"); err != nil || got != "new "+Programs[0] {
		t.Fatalf("a signed build: %q %v", got, err)
	}
	// The server's own build, unsigned or signed by another key, or a signature for another version
	// or file: nothing is replaced.
	moved := signed(private, "0.6.0", platform, programs)
	first, second := platform+"/artifact/"+Programs[0], platform+"/artifact/"+Programs[len(Programs)-1]
	moved[first+".sig"], moved[second+".sig"] = moved[second+".sig"], moved[first+".sig"]
	for what, files := range map[string]map[string]string{
		"unsigned":      programs,
		"another key":   signed(other, "0.6.0", platform, programs),
		"older version": signed(private, "0.5.0", platform, programs),
	} {
		if what == "unsigned" {
			files = map[string]string{}
			for name, data := range programs {
				files[platform+"/artifact/"+name] = data
			}
		}
		got, err := update(files, "0.6.0")
		if err == nil || !strings.Contains(err.Error(), "sign") || got != "old "+Programs[0] {
			t.Fatalf("%s: %q %v", what, got, err)
		}
	}
	if len(Programs) > 1 {
		if got, err := update(moved, "0.6.0"); err == nil || got != "old "+Programs[0] {
			t.Fatalf("another file's signature: %q %v", got, err)
		}
	}
	ReleaseKey = "not a key"
	if _, err := update(signed(private, "0.6.0", platform, programs), "0.6.0"); err == nil || !strings.Contains(err.Error(), "malformed") {
		t.Fatalf("a malformed built-in key: %v", err)
	}
}
