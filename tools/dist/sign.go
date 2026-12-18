package main

import (
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
)

// Release signing. With AI_PROXY_RELEASE_KEY_FILE naming the release key (an Ed25519 seed, base64, made
// by -new-release-key), a build signs what `agent update`, `agent-machine update` and the Python update
// install (each <os>-<arch>/artifact/ program, and the wheel) in <file>.sig beside it, and builds the
// key's public half into the programs and the wheel. Those then take an update only when it's signed
// by that key, so a server can hand out only the releases signed with it, never builds of its own. Keep
// the key file off the servers: whoever holds it can make builds every signed program accepts.
const ReleaseKeyEnv = "AI_PROXY_RELEASE_KEY_FILE"

// signatureContext keeps a release signature from meaning anything else (client/internal/update/signature.go).
const signatureContext = "ai-control-mesh release 1\n"

// releaseKey signs this build, or is nil: no signatures, nothing built in, as before.
var releaseKey ed25519.PrivateKey

// SignedMessage is what a release signature covers: the version, the file's path in the build and its
// SHA-256. The update commands check the same bytes.
func SignedMessage(version, path, sha string) []byte {
	return []byte(signatureContext + version + "\n" + path + "\n" + strings.ToLower(sha) + "\n")
}

// loadReleaseKey reads the key AI_PROXY_RELEASE_KEY_FILE names, if it names one.
func loadReleaseKey() (ed25519.PrivateKey, error) {
	file := os.Getenv(ReleaseKeyEnv)
	if file == "" {
		return nil, nil
	}
	data, err := os.ReadFile(file)
	if err != nil {
		return nil, fmt.Errorf("the release key (%s): %w", ReleaseKeyEnv, err)
	}
	seed, err := base64.StdEncoding.DecodeString(strings.TrimSpace(string(data)))
	if err != nil || len(seed) != ed25519.SeedSize {
		return nil, fmt.Errorf("the release key in %s isn't a base64 Ed25519 seed (make one with -new-release-key)", file)
	}
	return ed25519.NewKeyFromSeed(seed), nil
}

// releasePublic is the public half programs and the wheel get built in, or "" without a key.
func releasePublic() string {
	if releaseKey == nil {
		return ""
	}
	return base64.StdEncoding.EncodeToString(releaseKey.Public().(ed25519.PublicKey))
}

// signFile writes release/path.sig, the release key's signature over the file at path, when there's a key.
// It returns the signature's path, or "" without a key.
func signFile(release, version, path string) (string, error) {
	if releaseKey == nil {
		return "", nil
	}
	data, err := os.ReadFile(filepath.Join(release, filepath.FromSlash(path)))
	if err != nil {
		return "", err
	}
	sum := sha256.Sum256(data)
	signature := ed25519.Sign(releaseKey, SignedMessage(version, path, hex.EncodeToString(sum[:])))
	return path + ".sig", os.WriteFile(filepath.Join(release, filepath.FromSlash(path+".sig")), []byte(base64.StdEncoding.EncodeToString(signature)+"\n"), 0o644)
}

// newReleaseKey makes a release key in file (never over one already there) and returns its public half.
func newReleaseKey(file string) (string, error) {
	public, private, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		return "", err
	}
	handle, err := os.OpenFile(file, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o600)
	if err != nil {
		if errors.Is(err, os.ErrExist) {
			return "", fmt.Errorf("%s is already there: a new key would stop updates for every program built with the old one", file)
		}
		return "", err
	}
	_, err = handle.WriteString(base64.StdEncoding.EncodeToString(private.Seed()) + "\n")
	if closed := handle.Close(); err == nil {
		err = closed
	}
	return base64.StdEncoding.EncodeToString(public), err
}

// releaseKeyFlag is the -ldflags part that builds the public half into a component's update package.
func releaseKeyFlag(dir string) (string, error) {
	public := releasePublic()
	if public == "" {
		return "", nil
	}
	data, err := os.ReadFile(filepath.Join(dir, "go.mod"))
	if err != nil {
		return "", err
	}
	module, _, _ := strings.Cut(strings.TrimPrefix(strings.SplitN(string(data), "\n", 2)[0], "module "), "\r")
	return " -X " + strings.TrimSpace(module) + "/internal/update.ReleaseKey=" + public, nil
}
