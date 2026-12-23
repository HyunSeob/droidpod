package main

import (
	"net/netip"
	"net/url"
	"strconv"
	"strings"

	"golang.org/x/net/idna"
)

// Chromium accepts one to four IPv4 numbers. The last number occupies
// all remaining bytes. A numeric final label commits the parse to IPv4.
func browserIP(host string) (netip.Addr, bool) {
	if ip, err := netip.ParseAddr(host); err == nil {
		return ip.Unmap(), ip.Zone() == ""
	}
	if strings.Contains(host, ":") {
		return netip.Addr{}, false
	}
	parts := strings.Split(host, ".")
	last := parts[len(parts)-1]
	if strings.Trim(last, "0123456789") != "" && !(strings.HasPrefix(last, "0x") && strings.Trim(last[2:], "0123456789abcdef") == "") {
		return netip.Addr{}, true
	}
	if len(parts) > 4 {
		return netip.Addr{}, false
	}
	var n uint64
	for i, p := range parts {
		if p == "" {
			return netip.Addr{}, false
		}
		base, bits := 10, 8
		if i == len(parts)-1 {
			bits = 32 - i*8
		}
		if strings.HasPrefix(p, "0x") {
			base, p = 16, p[2:]
			if p == "" {
				p = "0"
			}
		} else if strings.HasPrefix(p, "0") {
			base = 8
		}
		v, err := strconv.ParseUint(p, base, bits)
		if err != nil {
			return netip.Addr{}, false
		}
		if i < len(parts)-1 {
			v <<= 24 - 8*i
		}
		n |= v
	}
	return netip.AddrFrom4([4]byte{byte(n >> 24), byte(n >> 16), byte(n >> 8), byte(n)}), true
}

func normalizedHost(host string) (string, bool) {
	if strings.Contains(host, ":") {
		ip, e := netip.ParseAddr(host)
		return ip.Unmap().String(), e == nil && ip.Zone() == ""
	}
	host, err := idna.Lookup.ToASCII(host)
	host = strings.TrimRight(strings.ToLower(host), ".")
	return host, err == nil && host != "" && !strings.Contains(host, "..") && !strings.HasPrefix(host, ".")
}

// Decode the authority once, before UTS-46 mapping, including ASCII
// escapes net/url refuses in a hostname. Never decode a path into a host.
func destinationHost(raw string) (string, bool) {
	raw = strings.NewReplacer("\t", "", "\r", "", "\n", "", "\\", "/").Replace(strings.TrimSpace(raw))
	switch {
	case strings.HasPrefix(strings.ToLower(raw), "https:"):
		raw = raw[6:]
	case strings.HasPrefix(strings.ToLower(raw), "http:"):
		raw = raw[5:]
	default:
		if scheme, rest, ok := strings.Cut(raw, "://"); ok && !strings.ContainsAny(scheme, "/?#") {
			raw = rest
		}
	}
	raw = strings.TrimLeft(raw, "/")
	if i := strings.IndexAny(raw, "/?#"); i >= 0 {
		raw = raw[:i]
	}
	if i := strings.LastIndexByte(raw, '@'); i >= 0 {
		raw = raw[i+1:]
	}
	decoded, err := url.PathUnescape(raw)
	if err != nil || strings.ContainsAny(decoded, "\\/?#@%") || strings.Count(raw, ":") != strings.Count(decoded, ":") {
		return "", false
	}
	u, err := url.Parse("https://" + decoded)
	if err != nil || u.Host == "" {
		return "", false
	}
	if port := u.Port(); port != "" {
		if _, err := strconv.ParseUint(port, 10, 16); err != nil {
			return "", false
		}
	}
	if strings.HasPrefix(u.Host, "[") != strings.Contains(u.Hostname(), ":") {
		return "", false
	}
	return normalizedHost(u.Hostname())
}

func (a *App) isSelfHostURL(raw string) bool {
	host, ok := destinationHost(raw)
	self, valid := normalizedHost(hostOnly(a.publicBase))
	return ok && valid && host == self
}

func (a *App) checkDestination(raw string, managed bool) *phoneError {
	if a.isSelfHostURL(raw) {
		return &phoneError{outcomeNotSent, "protected_ui", "DroidPod's own pages are protected."}
	}
	lower := strings.ToLower(strings.TrimSpace(raw))
	web := strings.HasPrefix(lower, "https://") || strings.HasPrefix(lower, "http://")
	if !web {
		if managed {
			return &phoneError{outcomeNotSent, "blocked_scheme", "Use an HTTP or HTTPS URL."}
		}
		// Android handles explicitly enabled app links.
		if u, e := url.Parse(raw); e == nil && u.Scheme != "" && u.Scheme != "http" && u.Scheme != "https" && !strings.Contains(u.Scheme, ".") && u.Host == "" && u.Scheme != "localhost" {
			return nil
		}
	}
	host, ok := destinationHost(raw)
	ip, valid := browserIP(host)
	invalid := &phoneError{outcomeNotSent, "invalid_url", "Check the URL and host."}
	if !ok || !valid || strings.ContainsAny(raw, "\\\t\n\r") {
		return invalid
	}
	if managed {
		authority := raw[strings.Index(raw, "://")+3:]
		if i := strings.IndexAny(authority, "/?#"); i >= 0 {
			authority = authority[:i]
		}
		if authority == "" || strings.Contains(authority, "@") || strings.TrimSpace(raw) != raw || strings.IndexFunc(raw, func(r rune) bool { return r < 0x20 || r == 0x7f }) >= 0 {
			return invalid
		}
	}
	if host == "localhost" || strings.HasSuffix(host, ".localhost") || ip.IsLoopback() || ip.IsUnspecified() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() {
		return &phoneError{outcomeNotSent, "blocked_address", "Local destinations are unavailable."}
	}
	return nil
}
