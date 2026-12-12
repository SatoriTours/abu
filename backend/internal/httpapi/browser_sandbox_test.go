package httpapi

import (
	"os"
	"testing"
)

func TestMain(m *testing.M) {
	if len(os.Args) > 1 && os.Args[1] == "--browser-sandbox-helper" {
		os.Exit(RunBrowserSandboxHelper(os.Args[2:]))
	}
	os.Exit(m.Run())
}

func testBrowserSandboxConfig(t *testing.T) *browserSandboxConfig {
	t.Helper()
	helper, err := os.Executable()
	if err != nil {
		t.Fatal(err)
	}
	bwrap := os.Getenv("ABU_BROWSER_BWRAP")
	if bwrap == "" {
		bwrap = "/usr/bin/bwrap"
	}
	socat := os.Getenv("ABU_BROWSER_SOCAT")
	if socat == "" {
		socat = "/usr/bin/socat"
	}
	probe := os.Getenv("ABU_BROWSER_SANDBOX_PROBE")
	if probe == "" {
		probe = "1.1.1.1:443"
	}
	return &browserSandboxConfig{bwrap: bwrap, socat: socat, helper: helper, probe: probe}
}
