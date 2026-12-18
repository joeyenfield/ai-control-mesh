package update

import (
	"crypto/ed25519"
	"encoding/base64"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"time"

	"ai-control-mesh/machine/internal/settings"
)

// ReleaseKey is the public half of the release signing key (base64 Ed25519), built in by tools/dist
// (-ldflags -X ...update.ReleaseKey=) when it signs a release with AI_PROXY_RELEASE_KEY_FILE. A program
// with one takes an update only when each file comes with a signature by that key, so a server that
// isn't trustworthy can't hand out builds of its own. Without one (a build from a checkout), the
// server's SHA-256 is the only check, as before. agent (the client) has its own copy of this file.
var ReleaseKey = ""

// signatureContext keeps a release signature from meaning anything else.
const signatureContext = "ai-control-mesh release 1\n"

// maxSignature bounds a signature file's download: it's one base64 line.
const maxSignature = 4096

// SignedMessage is what a release signature covers: the build's version, the file's path in it and its
// SHA-256, so a signature can't vouch for another file or version. tools/dist and the Python update make
// the same bytes.
func SignedMessage(version, path, sha string) []byte {
	return []byte(signatureContext + version + "\n" + path + "\n" + strings.ToLower(sha) + "\n")
}

// releaseKey is ReleaseKey decoded, or nil without one.
func releaseKey() (ed25519.PublicKey, error) {
	if ReleaseKey == "" {
		return nil, nil
	}
	key, err := base64.StdEncoding.DecodeString(ReleaseKey)
	if err != nil || len(key) != ed25519.PublicKeySize {
		return nil, errors.New("this program's built-in release key is malformed; reinstall it")
	}
	return ed25519.PublicKey(key), nil
}

// VerifySignature checks signature (base64, as tools/dist writes it) over a file's message.
func VerifySignature(key ed25519.PublicKey, version, path, sha string, signature []byte) error {
	raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(string(signature)))
	if err != nil || len(raw) != ed25519.SignatureSize || !ed25519.Verify(key, SignedMessage(version, path, sha), raw) {
		return fmt.Errorf("%s isn't signed with this program's release key; nothing was replaced", path)
	}
	return nil
}

// checkSigned is download's last check, when this program has a release key: the file's signature,
// fetched from the server too, must be the release key's over this version, path and SHA-256.
func checkSigned(server string, step Step, sha string) error {
	key, err := releaseKey()
	if err != nil || key == nil {
		return err
	}
	if step.Signature == nil {
		return fmt.Errorf("the agent-server's build %s isn't signed, and this program only takes builds signed with its release key; nothing was replaced", step.Version)
	}
	address := step.Signature.URL
	if !strings.Contains(address, "://") {
		address = strings.TrimRight(server, "/") + "/" + strings.TrimLeft(address, "/")
	}
	response, err := settings.ServerClient(time.Minute).Get(address)
	if err != nil {
		return fmt.Errorf("downloading %s: %v", step.Signature.Path, err)
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return fmt.Errorf("downloading %s: the agent-server answered %d", step.Signature.Path, response.StatusCode)
	}
	signature, err := io.ReadAll(io.LimitReader(response.Body, maxSignature))
	if err != nil {
		return fmt.Errorf("downloading %s: %v", step.Signature.Path, err)
	}
	return VerifySignature(key, step.Version, step.File.Path, sha, signature)
}
