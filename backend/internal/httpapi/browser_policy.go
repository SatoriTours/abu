package httpapi

import (
	"context"
	"errors"
	"net"
	"net/url"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"time"
)

const (
	browserAgentVersion = "0.45.0"
	browserUserAgent    = "AbuBrowser/1.0 (mobile; controlled)"
	browserViewportW    = 720
	browserViewportH    = 1280
	browserMaxOutput    = 120000
	browserMaxSteps     = 12
	browserMaxText      = 2000
	browserMaxURLLen    = 2048
)

// BrowserConfig is the opt-in browser feature configuration. It is loaded once from the
// operator's environment. Every unsafe condition disables the feature as a whole; chat and
// tasks keep working.
type BrowserConfig struct {
	Enabled        bool
	Binary         string
	Chromium       string
	AllowedDomains []string
	MaxOutput      int
	MaxSteps       int
	Timeout        time.Duration
	// Reason carries a stable, non-secret code for operators when the feature is disabled.
	Reason string
	rules  []domainRule
	// resolver is an internal test seam for the egress proxy. Production leaves it nil.
	resolver func(context.Context, string) ([]net.IP, error)
	sandbox  *browserSandboxConfig
	// Internal test seams. Production configuration never sets these.
	allowPrivate    bool
	proxyTestPort   string
	extraArgs       []string
	googleSearchURL string
	AllowFakeIP     bool
}

type domainRule struct {
	exact  string
	suffix string
}

// LoadBrowserConfig reads ABU_BROWSER_* and refuses an incomplete or unsafe setup. It never
// installs dependencies and never changes permissions.
func LoadBrowserConfig() *BrowserConfig {
	cfg := &BrowserConfig{Enabled: false, MaxOutput: browserMaxOutput, MaxSteps: browserMaxSteps, Timeout: 90 * time.Second}
	if !browserEnvFlag("ABU_BROWSER_ENABLED") {
		cfg.Reason = "browser_not_configured"
		return cfg
	}
	if os.Geteuid() == 0 {
		cfg.Reason = "browser_unsafe_user"
		return cfg
	}
	cfg.Binary = strings.TrimSpace(os.Getenv("ABU_BROWSER_BIN"))
	cfg.Chromium = strings.TrimSpace(os.Getenv("ABU_BROWSER_CHROMIUM"))
	if !absoluteExecutable(cfg.Binary) {
		cfg.Reason = "browser_binary_missing"
		return cfg
	}
	if !absoluteExecutable(cfg.Chromium) {
		cfg.Reason = "browser_chromium_missing"
		return cfg
	}
	if !browserVersionMatches(browserBinaryVersion(cfg.Binary)) {
		cfg.Reason = "browser_version_mismatch"
		return cfg
	}
	domains := strings.Split(os.Getenv("ABU_BROWSER_ALLOWED_DOMAINS"), ",")
	rules, err := parseDomainRules(domains)
	if err != nil {
		cfg.Reason = "browser_domains_invalid"
		return cfg
	}
	cfg.AllowedDomains = make([]string, 0, len(domains))
	for _, domain := range domains {
		if trimmed := strings.ToLower(strings.TrimSpace(domain)); trimmed != "" {
			cfg.AllowedDomains = append(cfg.AllowedDomains, trimmed)
		}
	}
	bwrap := strings.TrimSpace(os.Getenv("ABU_BROWSER_BWRAP"))
	if bwrap == "" {
		bwrap = "/usr/bin/bwrap"
	}
	socat := strings.TrimSpace(os.Getenv("ABU_BROWSER_SOCAT"))
	if socat == "" {
		socat = "/usr/bin/socat"
	}
	helper, err := os.Executable()
	if err != nil || !absoluteExecutable(bwrap) || !absoluteExecutable(socat) || !absoluteExecutable(helper) {
		cfg.Reason = "browser_sandbox_unavailable"
		return cfg
	}
	probe := strings.TrimSpace(os.Getenv("ABU_BROWSER_SANDBOX_PROBE"))
	if probe == "" {
		probe = "1.1.1.1:443"
	}
	if _, _, err := net.SplitHostPort(probe); err != nil {
		cfg.Reason = "browser_sandbox_unavailable"
		return cfg
	}
	cfg.sandbox = &browserSandboxConfig{bwrap: bwrap, socat: socat, helper: helper, probe: probe}
	cfg.AllowFakeIP = browserEnvFlag("ABU_BROWSER_ALLOW_FAKE_IP")
	cfg.rules = rules
	cfg.Enabled = true
	return cfg
}

func browserVersionMatches(version string) bool {
	for _, field := range strings.Fields(version) {
		if field == browserAgentVersion || field == "v"+browserAgentVersion {
			return true
		}
	}
	return false
}

func browserEnvFlag(name string) bool {
	value := strings.ToLower(strings.TrimSpace(os.Getenv(name)))
	return value == "1" || value == "true" || value == "yes"
}

func absoluteExecutable(path string) bool {
	if path == "" || !filepath.IsAbs(path) {
		return false
	}
	info, err := os.Stat(path)
	return err == nil && info.Mode().IsRegular() && info.Mode()&0111 != 0
}

func browserBinaryVersion(binary string) string {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	out, err := exec.CommandContext(ctx, binary, "--version").Output()
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(out))
}

func parseDomainRules(values []string) ([]domainRule, error) {
	rules := make([]domainRule, 0, len(values))
	seen := map[string]bool{}
	for _, value := range values {
		domain := strings.ToLower(strings.TrimSpace(value))
		if domain == "" {
			continue
		}
		if len(domain) > 253 || !validBrowserHost(domain) {
			return nil, errors.New("invalid browser domain")
		}
		rule := domainRule{exact: domain}
		if strings.HasPrefix(domain, "*.") {
			rule = domainRule{suffix: strings.TrimPrefix(domain, "*.")}
			if rule.suffix == "" || !strings.Contains(rule.suffix, ".") || !validBrowserHost(rule.suffix) {
				return nil, errors.New("invalid browser domain wildcard")
			}
		}
		key := rule.exact + "|" + rule.suffix
		if seen[key] {
			continue
		}
		seen[key] = true
		rules = append(rules, rule)
	}
	if len(rules) == 0 {
		return nil, errors.New("browser domain allowlist is empty")
	}
	return rules, nil
}

func (r domainRule) matches(host string) bool {
	if r.exact != "" {
		return host == r.exact
	}
	return host == r.suffix || strings.HasSuffix(host, "."+r.suffix)
}

// validBrowserHost keeps the allowlist on public DNS names. IP literals, loopback names and
// special-use suffixes are refused even when an operator lists them by mistake.
func validBrowserHost(host string) bool {
	host = strings.ToLower(strings.TrimSuffix(host, "."))
	if host == "" || len(host) > 253 || strings.HasPrefix(host, ".") || strings.ContainsAny(host, "/\\@:?#[]") {
		return false
	}
	if net.ParseIP(host) != nil {
		return false
	}
	for _, r := range host {
		if r >= 'a' && r <= 'z' || r >= '0' && r <= '9' || r == '-' || r == '.' || r == '_' {
			continue
		}
		return false
	}
	if !strings.Contains(host, ".") || host == "localhost" {
		return false
	}
	for _, suffix := range []string{".localhost", ".local", ".internal", ".lan", ".home", ".corp", ".home.arpa", ".invalid", ".test", ".example", ".onion"} {
		if host == strings.TrimPrefix(suffix, ".") || strings.HasSuffix(host, suffix) {
			return false
		}
	}
	return true
}

func (c *BrowserConfig) allowsHost(host string) bool {
	host = strings.ToLower(strings.TrimSuffix(host, "."))
	if !validBrowserHost(host) {
		return false
	}
	for _, rule := range c.rules {
		if rule.matches(host) {
			return true
		}
	}
	return false
}

// resolveBrowserURL validates a user-supplied navigation target against the allowlist. Only
// ordinary web URLs are accepted: no credentials, no file/data/javascript schemes, no explicit
// non-default ports.
func (c *BrowserConfig) resolveBrowserURL(raw string) (string, error) {
	raw = strings.TrimSpace(raw)
	if raw == "" || len(raw) > browserMaxURLLen || strings.ContainsAny(raw, "\x00\r\n") {
		return "", errors.New("invalid browser url")
	}
	parsed, err := url.Parse(raw)
	if err != nil || parsed.Opaque != "" || parsed.User != nil {
		return "", errors.New("invalid browser url")
	}
	scheme := strings.ToLower(parsed.Scheme)
	if scheme != "http" && scheme != "https" {
		return "", errors.New("invalid browser scheme")
	}
	host := strings.ToLower(parsed.Hostname())
	if host == "" || !c.allowsHost(host) {
		return "", errors.New("browser host not allowed")
	}
	if port := parsed.Port(); port != "" && port != "80" && port != "443" {
		return "", errors.New("browser port not allowed")
	}
	if scheme == "http" && parsed.Port() == "443" || scheme == "https" && parsed.Port() == "80" {
		return "", errors.New("browser port not allowed")
	}
	return parsed.String(), nil
}

// normalizeBrowserOrigin returns the exact HTTPS origin of a credential target. Passwords are
// bound to scheme, host and effective port; paths never widen that constraint.
func normalizeBrowserOrigin(raw string) (string, error) {
	parsed, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || parsed.Scheme != "https" || parsed.User != nil || parsed.Host == "" || parsed.Opaque != "" {
		return "", errors.New("browser credentials require https")
	}
	if parsed.Port() == "" {
		return "https://" + strings.ToLower(parsed.Hostname()), nil
	}
	if parsed.Port() != "443" {
		return "", errors.New("browser credentials require the default https port")
	}
	return "https://" + strings.ToLower(parsed.Hostname()), nil
}

// normalizeBrowserLoginURL keeps the login path for the upstream vault while the origin stays
// the authoritative constraint.
func normalizeBrowserLoginURL(raw string) (string, string, error) {
	raw = strings.TrimSpace(raw)
	parsed, err := url.Parse(raw)
	if err != nil || parsed.Scheme != "https" || parsed.User != nil || parsed.Host == "" || parsed.Opaque != "" ||
		parsed.RawQuery != "" || parsed.Fragment != "" {
		return "", "", errors.New("invalid browser credential url")
	}
	origin, err := normalizeBrowserOrigin(raw)
	if err != nil {
		return "", "", err
	}
	if parsed.Port() != "" && parsed.Port() != "443" {
		return "", "", errors.New("browser credentials require the default https port")
	}
	return origin, raw, nil
}

func browserOriginOf(raw string) string {
	parsed, err := url.Parse(raw)
	if err != nil || parsed.Scheme == "" || parsed.Host == "" {
		return ""
	}
	port := parsed.Port()
	if port == "" || port == "80" && parsed.Scheme == "http" || port == "443" && parsed.Scheme == "https" {
		return strings.ToLower(parsed.Scheme + "://" + parsed.Hostname())
	}
	return strings.ToLower(parsed.Scheme + "://" + parsed.Hostname() + ":" + port)
}

func browserPrivateIP(ip net.IP) bool {
	if ip == nil {
		return true
	}
	if ip.IsLoopback() || ip.IsPrivate() || ip.IsUnspecified() || ip.IsMulticast() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() {
		return true
	}
	// CGNAT is not a reachable public destination. 198.18.0.0/15 is a deployment Fake-IP
	// range handled separately and only when explicitly enabled.
	if v4 := ip.To4(); v4 != nil && v4[0] == 100 && v4[1] >= 64 && v4[1] <= 127 {
		return true
	}
	return false
}

func browserFakeIP(ip net.IP) bool {
	v4 := ip.To4()
	return v4 != nil && v4[0] == 198 && (v4[1] == 18 || v4[1] == 19)
}

func validBrowserKeyName(key string) bool {
	if len(key) < 1 || len(key) > 32 || strings.HasPrefix(key, "-") {
		return false
	}
	for _, r := range key {
		if r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || r == '+' || r == '.' {
			continue
		}
		return false
	}
	return true
}

func browserPortAllowed(scheme, port string) bool {
	if port == "" {
		return true
	}
	number, err := strconv.Atoi(port)
	if err != nil {
		return false
	}
	if scheme == "https" {
		return number == 443
	}
	return number == 80
}
