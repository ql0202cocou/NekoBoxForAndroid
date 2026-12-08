package libcore

import (
	"crypto/x509"
	"testing"

	"libcore/internal/anytlstest"
)

// updateRootCACerts swaps crypto/x509.systemRoots through a linkname; this
// verifies the injected CA is actually visible through x509's own reader
// (SystemCertPool returns a clone of the real systemRoots), so a broken
// linkname (e.g. after a Go upgrade) fails here instead of silently disabling
// the custom CA at runtime.
func TestUpdateRootCACertsInjectsCA(t *testing.T) {
	ca := anytlstest.NewCertificate(t, "nb4a test ca", nil, true, false)
	leaf := anytlstest.NewCertificate(t, "leaf.test", &ca, false, false).Parsed

	// Verifying against SystemCertPool() exercises the real systemRoots
	// variable on every platform. (On darwin Verify with nil Roots diverts to
	// the platform verifier and would not observe the injection at all.)
	verifyAgainstSystemRoots := func() error {
		roots, err := x509.SystemCertPool()
		if err != nil {
			return err
		}
		_, err = leaf.Verify(x509.VerifyOptions{Roots: roots, DNSName: "leaf.test"})
		return err
	}

	if err := verifyAgainstSystemRoots(); err == nil {
		t.Fatal("leaf trusted before CA injection")
	}

	systemRootsMu.Lock()
	oldRoots := systemRoots
	systemRootsMu.Unlock()
	t.Cleanup(func() {
		systemRootsMu.Lock()
		systemRoots = oldRoots
		systemRootsMu.Unlock()
	})

	updateRootCACerts([]byte(ca.CertPEM))
	if err := verifyAgainstSystemRoots(); err != nil {
		t.Fatal("leaf not trusted after CA injection:", err)
	}
}
