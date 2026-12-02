/* SPDX-License-Identifier: Apache-2.0 */
package main

// Account flow follows the VK web client, as documented by
// anton48/vk-turn-proxy-ios/pkg/proxy/creds_vkcookie.go (0fddeef).
// Passwords and OTP codes remain exclusively on VK's login pages.
import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/url"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

var errVKAccountRejected = errors.New("VK session expired or rejected; sign in again")

type vkAccountSession struct {
	Cookie     string `json:"cookie"`
	UserAgent  string `json:"user_agent"`
	ExpiresAt  int64  `json:"expires_at"`
	Generation int64  `json:"generation"`
}

func parseVKAccountSession(raw string) (vkAccountSession, error) {
	var session vkAccountSession
	if len(raw) > 32768 || json.Unmarshal([]byte(raw), &session) != nil || session.ExpiresAt <= time.Now().UnixMilli() {
		return session, errVKAccountRejected
	}
	parts := strings.Split(session.Cookie, "; ")
	if len(parts) != 2 || !strings.HasPrefix(parts[0], "remixsid=") || !strings.HasPrefix(parts[1], "p=") {
		return session, errVKAccountRejected
	}
	for _, part := range parts {
		_, value, _ := strings.Cut(part, "=")
		if value == "" || len(value) > 8192 {
			return session, errVKAccountRejected
		}
		for _, c := range value {
			if !(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || strings.ContainsRune("._~%+-/=", c)) {
				return session, errVKAccountRejected
			}
		}
	}
	if session.UserAgent == "" || len(session.UserAgent) > 1024 || strings.ContainsAny(session.UserAgent, "\r\n") {
		return session, errVKAccountRejected
	}
	return session, nil
}

type vkAccountRequest func(context.Context, string, url.Values, map[string]string) (map[string]interface{}, error)
type vkAccountCredentials struct {
	username, password string
	addresses          []string
	expires            time.Time
}

// Only known HTTPS VK Calls endpoints can receive a session or call token.
func vkAccountEndpoint(raw string) (string, error) {
	u, err := url.Parse(raw)
	if err != nil || u.Scheme != "https" || u.User != nil || u.RawQuery != "" || u.Fragment != "" || u.Port() != "" {
		return "", errors.New("VK returned an invalid calls endpoint")
	}
	h := strings.ToLower(u.Hostname())
	if !(h == "calls.okcdn.ru" || strings.HasSuffix(h, ".okcdn.ru") || h == "calls.vk.ru" || h == "calls.vk.com" || h == "calls.ok.ru") {
		return "", errors.New("VK returned an untrusted calls endpoint")
	}
	if u.Path == "" || u.Path == "/" {
		u.Path = "/fb.do"
	}
	if u.Path != "/fb.do" {
		return "", errors.New("VK returned an invalid calls endpoint path")
	}
	return u.String(), nil
}

func vkAccountString(doc map[string]interface{}, path ...string) string {
	var current interface{} = doc
	for _, key := range path {
		m, ok := current.(map[string]interface{})
		if !ok {
			return ""
		}
		current = m[key]
	}
	s, _ := current.(string)
	return s
}

func vkAccountError(doc map[string]interface{}) error {
	code := doc["error_code"]
	if e, ok := doc["error"].(map[string]interface{}); ok {
		code = e["error_code"]
	}
	if code == nil || fmt.Sprint(code) == "0" {
		return nil
	}
	if fmt.Sprint(code) == "5" || fmt.Sprint(code) == "27" || fmt.Sprint(code) == "28" {
		return errVKAccountRejected
	}
	// Error messages and request_params can contain session credentials. Keep only the code.
	return fmt.Errorf("VK account API rejected the request (code %v)", code)
}

func fetchVKAccount(ctx context.Context, session vkAccountSession, link, deviceID string, request vkAccountRequest) (vkAccountCredentials, error) {
	var result vkAccountCredentials
	post := func(endpoint string, form url.Values, bearer string) (map[string]interface{}, error) {
		headers := map[string]string{"User-Agent": session.UserAgent, "Origin": "https://vk.ru", "Referer": "https://vk.ru/"}
		u, _ := url.Parse(endpoint)
		if u.Host == "login.vk.ru" || u.Host == "api.vk.ru" {
			headers["Cookie"] = session.Cookie
		}
		if bearer != "" {
			headers["Authorization"] = "Bearer " + bearer
		}
		doc, err := request(ctx, endpoint, form, headers)
		if err != nil {
			return nil, err
		}
		if err = vkAccountError(doc); err != nil {
			return nil, err
		}
		return doc, nil
	}
	web, err := post("https://login.vk.ru/?act=web_token", url.Values{"version": {"1"}, "app_id": {"6287487"}}, "")
	if err != nil {
		return result, fmt.Errorf("web_token: %w", err)
	}
	token := vkAccountString(web, "data", "access_token")
	if token == "" {
		return result, errVKAccountRejected
	}
	settings, err := post("https://api.vk.ru/method/calls.getSettings", url.Values{"v": {"5.280"}}, token)
	if err != nil {
		return result, fmt.Errorf("calls.getSettings: %w", err)
	}
	key := vkAccountString(settings, "response", "settings", "public_key")
	if key == "" {
		key = vkAccountString(settings, "response", "public_key")
	}
	if key == "" {
		key = "CGMMEJLGDIHBABABA"
	}
	call, err := post("https://api.vk.ru/method/messages.getCallToken", url.Values{"v": {"5.280"}, "env": {"production"}}, token)
	if err != nil {
		return result, fmt.Errorf("messages.getCallToken: %w", err)
	}
	callToken := vkAccountString(call, "response", "token")
	endpoint, err := vkAccountEndpoint(vkAccountString(call, "response", "api_base_url"))
	if err != nil {
		return result, err
	}
	if callToken == "" {
		return result, errors.New("VK account response has no call token")
	}
	data, _ := json.Marshal(map[string]interface{}{"version": 3, "device_id": deviceID, "client_version": "1.1", "client_type": "SDK_JS", "auth_token": callToken})
	login, err := post(endpoint, url.Values{"method": {"auth.anonymLogin"}, "application_key": {key}, "format": {"JSON"}, "session_data": {string(data)}}, "")
	if err != nil {
		return result, fmt.Errorf("call session: %w", err)
	}
	sessionKey := vkAccountString(login, "session_key")
	if sessionKey == "" {
		return result, errors.New("VK account response has no call session")
	}
	join, err := post(endpoint, url.Values{"method": {"vchat.joinConversationByLink"}, "session_key": {sessionKey}, "application_key": {key}, "format": {"JSON"}, "joinLink": {link}, "isVideo": {"false"}, "isAudio": {"false"}, "protocolVersion": {"5"}, "capabilities": {"2F7F"}}, "")
	if err != nil {
		return result, fmt.Errorf("join call: %w", err)
	}
	result.username = vkAccountString(join, "turn_server", "username")
	result.password = vkAccountString(join, "turn_server", "credential")
	ts, _ := join["turn_server"].(map[string]interface{})
	urls, _ := ts["urls"].([]interface{})
	seen := make(map[string]bool)
	for _, raw := range urls {
		s, ok := raw.(string)
		if !ok {
			continue
		}
		s = strings.Split(s, "?")[0]
		if !strings.HasPrefix(s, "turn:") && !strings.HasPrefix(s, "turns:") {
			continue
		}
		s = strings.TrimPrefix(strings.TrimPrefix(s, "turns:"), "turn:")
		if _, _, err := net.SplitHostPort(s); err == nil && !seen[s] {
			seen[s] = true
			result.addresses = append(result.addresses, s)
		}
	}
	if result.username == "" || result.password == "" || len(result.addresses) == 0 {
		return result, errors.New("VK account response has no usable TURN credentials")
	}
	result.expires = credentialUsableUntil(result.username, time.Now())
	return result, nil
}

type vkAccountMinter struct {
	generation atomic.Int64
	mu         sync.Mutex
	session    vkAccountSession
	request    vkAccountRequest
	deviceID   string
	cached     vkAccountCredentials
	served     map[int]bool
	assigned   map[int]string
	rejected   bool
	onRejected func()
}

func (m *vkAccountMinter) fetchSlot(ctx context.Context, link string, slot int) (string, string, string, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.rejected {
		return "", "", "", errVKAccountRejected
	}
	if !time.Now().Before(m.cached.expires) || m.served[slot] {
		creds, err := fetchVKAccount(ctx, m.session, link, m.deviceID, m.request)
		if err != nil {
			if errors.Is(err, errVKAccountRejected) {
				m.rejected = true
				if m.onRejected != nil {
					m.onRejected()
				}
			}
			return "", "", "", err
		}
		m.cached = creds
		m.served = make(map[int]bool)
	}
	if slot < 0 || slot >= len(m.cached.addresses) {
		return "", "", "", errors.New("VK account has no distinct relay for this slot")
	}
	if m.assigned == nil { m.assigned = make(map[int]string) }
	free := func(address string) bool {
		for other, held := range m.assigned { if other != slot && held == address { return false } }
		return true
	}
	address := ""
	for _, candidate := range m.cached.addresses {
		if candidate == m.assigned[slot] && free(candidate) { address = candidate; break }
	}
	if address == "" {
		for _, candidate := range m.cached.addresses { if free(candidate) { address = candidate; break } }
	}
	if address == "" { return "", "", "", errors.New("VK account relay quotas are already held by other slots") }
	m.assigned[slot] = address
	m.served[slot] = true
	return m.cached.username, m.cached.password, address, nil
}

func vkAccountPool(session vkAccountSession, link string, minter *vkAccountMinter) *credentialPool {
	identity := sha256.Sum256([]byte(session.Cookie))
	key := "vk-account-v1|" + hex.EncodeToString(identity[:]) + "|" + link
	credentialPools.mu.Lock()
	defer credentialPools.mu.Unlock()
	if pool := credentialPools.pools[key]; pool != nil {
		pool.authGeneration.Store(session.Generation)
		return pool
	}
	// A logged-in account gets one quota per relay, NOT a new quota per mint.
	// Two slots pin the two distinct relays. No anonymous reserve/mint loop.
	pool := newCredentialPool(link, 20, maxStreamsPerCred, nil)
	pool.entries = pool.entries[:2]
	pool.baseSlots = 2
	pool.fetchSlot = minter.fetchSlot
	minter.generation.Store(session.Generation)
	pool.authGeneration = &minter.generation
	// Account credentials are kept in memory only, separate from anonymous disk caches.
	credentialPools.pools[key] = pool
	return pool
}
