/* SPDX-License-Identifier: Apache-2.0 */
package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"strings"
	"testing"
	"time"
)

func testVKAccountSession() vkAccountSession {
	return vkAccountSession{Cookie: "remixsid=SID; p=LOGIN", UserAgent: "Test browser", ExpiresAt: time.Now().Add(time.Hour).UnixMilli()}
}

func testAccountAPI(t *testing.T, session vkAccountSession, calls *int) vkAccountRequest {
	t.Helper()
	return func(ctx context.Context, endpoint string, form url.Values, headers map[string]string) (map[string]interface{}, error) {
		*calls++
		u, _ := url.Parse(endpoint)
		if headers["User-Agent"] != session.UserAgent {
			t.Error("Login browser identity was not preserved")
		}
		if strings.HasSuffix(u.Host, ".vk.ru") {
			if headers["Cookie"] != session.Cookie {
				t.Error("VK session missing")
			}
		} else if headers["Cookie"] != "" || headers["Authorization"] != "" {
			t.Error("VK credentials leaked to the calls CDN")
		}
		switch {
		case u.Host == "login.vk.ru":
			return map[string]interface{}{"data": map[string]interface{}{"access_token": "WEB_TOKEN"}}, nil
		case strings.HasSuffix(u.Path, "calls.getSettings"):
			if headers["Authorization"] != "Bearer WEB_TOKEN" {
				t.Error("Missing web access token")
			}
			return map[string]interface{}{"response": map[string]interface{}{"settings": map[string]interface{}{"public_key": "APP_KEY"}}}, nil
		case strings.HasSuffix(u.Path, "messages.getCallToken"):
			return map[string]interface{}{"response": map[string]interface{}{"token": "CALL_TOKEN", "api_base_url": "https://calls.okcdn.ru"}}, nil
		case form.Get("method") == "auth.anonymLogin":
			var data map[string]interface{}
			if json.Unmarshal([]byte(form.Get("session_data")), &data) != nil || data["auth_token"] != "CALL_TOKEN" || data["version"] != float64(3) {
				t.Error("Missing authenticated call identity")
			}
			return map[string]interface{}{"session_key": "CALL_SESSION"}, nil
		case form.Get("method") == "vchat.joinConversationByLink":
			if form.Get("session_key") != "CALL_SESSION" || form.Get("anonymToken") != "" || form.Get("joinLink") != "call-id" {
				t.Error("Wrong authenticated join flow")
			}
			return map[string]interface{}{"turn_server": map[string]interface{}{"username": fmt.Sprintf("%d:user", time.Now().Add(8*time.Hour).Unix()), "credential": "TURN_PASSWORD", "urls": []interface{}{"turn:192.0.2.1:19302?transport=udp", "turn:192.0.2.1:19302?transport=tcp", "turn:192.0.2.2:19302"}}}, nil
		default:
			t.Fatal("Unexpected request stage")
			return nil, nil
		}
	}
}

func TestVKAccountFlowScopesCredentialsAndUsesAuthenticatedJoin(t *testing.T) {
	calls := 0
	session := testVKAccountSession()
	creds, err := fetchVKAccount(context.Background(), session, "call-id", "device", testAccountAPI(t, session, &calls))
	if err != nil {
		t.Fatal(err)
	}
	if calls != 5 || len(creds.addresses) != 2 || creds.addresses[0] == creds.addresses[1] {
		t.Fatal("Expected five stages and two distinct relay quotas")
	}
}

func TestVKAccountMinterSharesOneMintAcrossDistinctRelays(t *testing.T) {
	calls := 0
	session := testVKAccountSession()
	m := &vkAccountMinter{session: session, request: testAccountAPI(t, session, &calls)}
	u0, p0, a0, err := m.fetchSlot(context.Background(), "call-id", 0)
	if err != nil {
		t.Fatal(err)
	}
	u1, p1, a1, err := m.fetchSlot(context.Background(), "call-id", 1)
	if err != nil || calls != 5 || u0 != u1 || p0 != p1 || a0 == a1 {
		t.Fatal("A second relay must reuse the account mint, not create a duplicate identity")
	}
	_, _, _, err = m.fetchSlot(context.Background(), "call-id", 2)
	if err == nil || calls != 5 {
		t.Fatal("An extra slot must not mint another identity for the same quota")
	}
	_, _, _, err = m.fetchSlot(context.Background(), "call-id", 0)
	if err != nil || calls != 10 {
		t.Fatal("A pool-requested refresh after rejection must not replay the same cached credential")
	}
}

func TestVKAccountRejectionIsLatchedAndDoesNotExposeResponses(t *testing.T) {
	requests, rejected := 0, 0
	m := &vkAccountMinter{session: testVKAccountSession(), onRejected: func() { rejected++ }, request: func(context.Context, string, url.Values, map[string]string) (map[string]interface{}, error) {
		requests++
		return map[string]interface{}{"error": map[string]interface{}{"error_code": 5, "error_msg": "PRIVATE_COOKIE", "request_params": "PRIVATE_TOKEN"}}, nil
	}}
	for i := 0; i < 3; i++ {
		_, _, _, err := m.fetchSlot(context.Background(), "call-id", 0)
		if !errors.Is(err, errVKAccountRejected) || strings.Contains(err.Error(), "PRIVATE") {
			t.Fatal("Rejected session was not reported safely")
		}
	}
	if requests != 1 || rejected != 1 {
		t.Fatal("Expired sessions must request exactly one login, not flood VK")
	}
}

func TestVKAccountPoolEnforcesOneQuotaPerRelay(t *testing.T) {
	calls := 0
	session := testVKAccountSession()
	session.Cookie = "remixsid=QUOTA_TEST; p=LOGIN"
	m := &vkAccountMinter{session: session, request: testAccountAPI(t, session, &calls)}
	pool := vkAccountPool(session, "call-id", m)
	var leases []*credentialLease
	for i := 0; i < 20; i++ {
		lease, err := pool.acquire(context.Background(), i)
		if err != nil {
			t.Fatal(err)
		}
		leases = append(leases, lease)
	}
	defer func() {
		for _, lease := range leases {
			lease.release()
		}
	}()
	if _, err := pool.acquire(context.Background(), 20); err == nil {
		t.Fatal("Account pool exceeded two ten-allocation quotas")
	}
	if calls != 5 || len(pool.entries) != 2 || pool.cache != nil {
		t.Fatal("Account pool must not mint reserve identities or read anonymous caches")
	}
	if pool.markActiveForNetworkChange() != 0 {
		t.Fatal("Account handover must use lease counts and real 486 replies, not quarantine every relay preemptively")
	}
	if vkAccountPool(session, "call-id", m) != pool {
		t.Fatal("Switching VPN servers must retain the same account quota accounting")
	}
}

func TestVKAccountRejectsExpiredSessionAndHeaderInjection(t *testing.T) {
	for _, cookie := range []string{"remixsid=SID; p=LOGIN; other=x", "remixsid=SID\r\nInjected: yes; p=LOGIN", "remixsid=; p=LOGIN"} {
		s := testVKAccountSession()
		s.Cookie = cookie
		raw, _ := json.Marshal(s)
		if _, err := parseVKAccountSession(string(raw)); err == nil {
			t.Error("Invalid session accepted")
		}
	}
	s := testVKAccountSession()
	s.ExpiresAt = 1
	raw, _ := json.Marshal(s)
	if _, err := parseVKAccountSession(string(raw)); err == nil {
		t.Error("Expired session accepted")
	}
}

func TestVKAccountRejectsUntrustedOrRedirectedCallsEndpoints(t *testing.T) {
	for _, raw := range []string{"http://calls.okcdn.ru", "https://calls.okcdn.ru.evil.example", "https://user@calls.okcdn.ru", "https://calls.okcdn.ru/fb.do?token=x", "https://calls.okcdn.ru:443"} {
		if _, err := vkAccountEndpoint(raw); err == nil {
			t.Errorf("Untrusted endpoint accepted: %s", raw)
		}
	}
}
