/* SPDX-License-Identifier: Apache-2.0 */
package main

/*
extern void notifyVKAccountExpired(long long generation);
*/
import "C"

import (
	"context"
	"encoding/json"
	"errors"
	"io"
	"net/url"
	"strings"

	fhttp "github.com/bogdanfinn/fhttp"
	"github.com/google/uuid"
	tlsclient "github.com/kiper292/tls-client"
	"github.com/kiper292/tls-client/profiles"
)

func newVKAccountMinter(session vkAccountSession) *vkAccountMinter {
	minter := &vkAccountMinter{session: session, deviceID: uuid.NewString()}
	minter.generation.Store(session.Generation)
	minter.onRejected = func() {
		turnLog("[VK Account] Session rejected; requesting interactive sign-in")
		C.notifyVKAccountExpired(C.longlong(minter.generation.Load()))
	}
	minter.request = func(ctx context.Context, endpoint string, form url.Values, headers map[string]string) (map[string]interface{}, error) {
		client, err := tlsclient.NewHttpClient(tlsclient.NewNoopLogger(),
			tlsclient.WithTimeoutSeconds(20), tlsclient.WithClientProfile(profiles.Chrome_146),
			tlsclient.WithNotFollowRedirects(), tlsclient.WithDialer(getCustomNetDialer()), tlsclient.WithDialContext(getCustomDialContext))
		if err != nil {
			return nil, errors.New("VK account HTTP client unavailable")
		}
		defer client.CloseIdleConnections()
		req, err := fhttp.NewRequestWithContext(ctx, "POST", endpoint, strings.NewReader(form.Encode()))
		if err != nil {
			return nil, errors.New("VK account request could not be created")
		}
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		req.Header.Set("Accept", "*/*")
		for key, value := range headers {
			req.Header.Set(key, value)
		}
		resp, err := client.Do(req)
		if err != nil {
			return nil, errors.New("VK account request failed (network or TLS)")
		}
		defer resp.Body.Close()
		if resp.StatusCode == 401 {
			return nil, errVKAccountRejected
		}
		if resp.StatusCode != 200 {
			return nil, errors.New("VK account endpoint returned an unexpected HTTP status")
		}
		body, err := io.ReadAll(io.LimitReader(resp.Body, 1024*1024+1))
		if err != nil || len(body) > 1024*1024 {
			return nil, errors.New("VK account response could not be read")
		}
		var doc map[string]interface{}
		if json.Unmarshal(body, &doc) != nil {
			return nil, errors.New("VK account endpoint returned an invalid response")
		}
		return doc, nil
	}
	return minter
}

//export wgClearVKAccountPools
func wgClearVKAccountPools() {
	credentialPools.mu.Lock()
	defer credentialPools.mu.Unlock()
	for key := range credentialPools.pools {
		if strings.HasPrefix(key, "vk-account-v1|") {
			delete(credentialPools.pools, key)
		}
	}
}
