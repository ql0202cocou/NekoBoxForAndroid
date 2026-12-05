package libcore

import (
	"crypto/x509"
	"errors"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
)

const testSecret = "tok3n-SECRET"

// 被重定向到的 http 服务：记录是否真有请求到达
func startPlainTarget(t *testing.T) (*httptest.Server, *atomic.Int32) {
	t.Helper()
	var hits atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		hits.Add(1)
		w.Write([]byte("plain"))
	}))
	t.Cleanup(server.Close)
	return server, &hits
}

func startRedirectingTLS(t *testing.T, location string) *httptest.Server {
	t.Helper()
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, location, http.StatusFound)
	}))
	t.Cleanup(server.Close)
	return server
}

func executeErr(t *testing.T, client HTTPClient, link string, insecure bool) error {
	t.Helper()
	request := client.NewRequest()
	if insecure {
		request.AllowInsecure()
	}
	if err := request.SetURL(link); err != nil {
		t.Fatal(err)
	}
	response, err := request.Execute()
	if err == nil {
		response.Close()
		t.Fatal("expected an error")
	}
	return err
}

func assertNoSecret(t *testing.T, err error) {
	t.Helper()
	if strings.Contains(err.Error(), testSecret) {
		t.Fatalf("error leaks the request path or query: %v", err)
	}
}

// https 被重定向到 http：共享客户端、AllowInsecure 的单请求客户端、TryH3Direct 的竞速客户端都要拒绝，
// 且 http 服务收不到请求
func TestHTTPRefusesHTTPSDowngrade(t *testing.T) {
	target, hits := startPlainTarget(t)
	tlsServer := startRedirectingTLS(t, target.URL+"/next/"+testSecret)
	link := tlsServer.URL + "/sub/" + testSecret + "?token=" + testSecret

	cases := map[string]func() HTTPClient{
		"shared": func() HTTPClient {
			client := NewHttpClient()
			pool := x509.NewCertPool()
			pool.AddCert(tlsServer.Certificate())
			client.(*httpClient).tls.RootCAs = pool
			return client
		},
		"insecure": func() HTTPClient { return NewHttpClient() },
		"h3 direct": func() HTTPClient {
			client := NewHttpClient()
			client.TryH3Direct()
			return client
		},
	}
	for name, newClient := range cases {
		t.Run(name, func(t *testing.T) {
			client := newClient()
			defer client.Close()
			err := executeErr(t, client, link, name != "shared")
			if !errors.Is(err, errHTTPSDowngrade) {
				t.Fatalf("expected the downgrade to be refused, got: %v", err)
			}
			assertNoSecret(t, err)
		})
	}
	if n := hits.Load(); n != 0 {
		t.Fatalf("the plain http target was reached %d times", n)
	}
}

// 用户自己填的 http 地址照常跟随重定向，http 升 https 也照常
func TestHTTPFollowsNonDowngradeRedirects(t *testing.T) {
	target, hits := startPlainTarget(t)
	redirector := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, target.URL+"/next", http.StatusFound)
	}))
	defer redirector.Close()
	client := NewHttpClient()
	defer client.Close()
	response := executeOK(t, client, redirector.URL+"/sub")
	content, err := response.GetContentString()
	if err != nil || content.Value != "plain" || hits.Load() != 1 {
		t.Fatalf("http redirect not followed: %v %v", content, err)
	}

	tlsTarget := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Write([]byte("tls"))
	}))
	defer tlsTarget.Close()
	upgrade := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, tlsTarget.URL+"/next", http.StatusFound)
	}))
	defer upgrade.Close()
	upgradeClient := NewHttpClient()
	defer upgradeClient.Close()
	request := upgradeClient.NewRequest()
	request.AllowInsecure()
	if err := request.SetURL(upgrade.URL + "/sub"); err != nil {
		t.Fatal(err)
	}
	upgraded, err := request.Execute()
	if err != nil {
		t.Fatalf("http to https redirect refused: %v", err)
	}
	upgraded.Close()
}

// 连接失败与解析失败的错误只带 scheme 与主机
func TestHTTPErrorsHideRequestPath(t *testing.T) {
	address := refusedAddr(t).String()
	client := NewHttpClient()
	defer client.Close()
	err := executeErr(t, client, "http://"+address+"/sub/"+testSecret+"?token="+testSecret, false)
	assertNoSecret(t, err)
	if !strings.Contains(err.Error(), "http://"+address) {
		t.Fatalf("error should still name the host: %v", err)
	}

	err = client.NewRequest().SetURL("https://example.com/%zz/" + testSecret)
	if err == nil {
		t.Fatal("expected a parse error")
	}
	assertNoSecret(t, err)
}

// 非 200 只报状态码与标准原因短语，不带响应正文
func TestHTTPStatusErrorOmitsBody(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusForbidden)
		w.Write([]byte("invalid token " + testSecret))
	}))
	defer server.Close()
	client := NewHttpClient()
	defer client.Close()
	err := executeErr(t, client, server.URL+"/sub", false)
	if err.Error() != "HTTP 403 Forbidden" {
		t.Fatalf("unexpected status error: %v", err)
	}

	h3Client := NewHttpClient()
	defer h3Client.Close()
	h3Client.TryH3Direct()
	err = executeErr(t, h3Client, server.URL+"/sub", false)
	assertNoSecret(t, err)
	if !strings.Contains(err.Error(), "HTTP 403 Forbidden") {
		t.Fatalf("unexpected racer status error: %v", err)
	}
}

// url.Parse 的内层错误会引用输入片段（端口、主机字符），SetURL 一律给固定报错
func TestSetURLErrorHidesInput(t *testing.T) {
	client := NewHttpClient()
	defer client.Close()
	for _, link := range []string{
		"https://example.com:" + testSecret + "/sub",
		"https://exa mple" + testSecret + ".com/sub",
		"https://example.com/%zz" + testSecret,
	} {
		err := client.NewRequest().SetURL(link)
		if !errors.Is(err, errInvalidURL) {
			t.Fatalf("%q: unexpected error %v", link, err)
		}
		assertNoSecret(t, err)
	}
}

// 未登记的状态码没有标准原因短语，只报状态码，不留尾随空格
func TestHTTPStatusErrorUnregisteredCode(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(520)
	}))
	defer server.Close()
	client := NewHttpClient()
	defer client.Close()
	if err := executeErr(t, client, server.URL+"/sub", false); err.Error() != "HTTP 520" {
		t.Fatalf("unexpected status error: %q", err.Error())
	}
}
