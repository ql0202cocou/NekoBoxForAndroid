package libcore

import (
	"context"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/sagernet/quic-go/http3"
)

func executeH3(t *testing.T, url string, insecure bool) HTTPResponse {
	t.Helper()
	client := NewHttpClient()
	defer client.Close()
	client.TryH3Direct()
	request := client.NewRequest()
	if insecure {
		request.AllowInsecure()
	}
	if err := request.SetURL(url); err != nil {
		t.Fatal(err)
	}
	response, err := request.Execute()
	if err != nil {
		t.Fatal(err)
	}
	return response
}

// Plain http races only the ECH transport (funcs is cut to one entry), which
// dials directly for http URLs.
func TestDoH3DirectPlainHTTP(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("X-Test", "h3direct")
		w.Write([]byte("hello h3"))
	}))
	defer server.Close()

	response := executeH3(t, server.URL, false)
	if got := response.GetHeader("X-Test"); got == nil || got.Value != "h3direct" {
		t.Fatalf("header = %v", got)
	}
	content, err := response.GetContentString()
	if err != nil {
		t.Fatal(err)
	}
	if content.Value != "hello h3" {
		t.Fatalf("content = %q", content.Value)
	}
}

// https races ECH-over-TLS against real H3. The local server speaks TCP/TLS
// only, so the ECH racer wins and the H3 racer is cancelled mid-handshake.
func TestDoH3DirectHTTPS(t *testing.T) {
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Write([]byte("hello tls"))
	}))
	defer server.Close()

	response := executeH3(t, server.URL, true)
	content, err := response.GetContentString()
	if err != nil {
		t.Fatal(err)
	}
	if content.Value != "hello tls" {
		t.Fatalf("content = %q", content.Value)
	}
}

// Every racer failing must surface a joined error, not a hang or (nil, nil).
func TestDoH3DirectAllFail(t *testing.T) {
	address := refusedAddr(t).String()

	client := NewHttpClient()
	defer client.Close()
	client.TryH3Direct()
	request := client.NewRequest()
	if err := request.SetURL("http://" + address + "/"); err != nil {
		t.Fatal(err)
	}
	_, err := request.Execute()
	if err == nil || !strings.Contains(err.Error(), "http(s)") {
		t.Fatalf("expected joined racer failure, got: %v", err)
	}
}

// The ECH racer's transport must bound the wait for response headers like the
// shared transport does, otherwise a server that accepts but never answers
// occupies the whole race window.
func TestECHTransportResponseHeaderTimeout(t *testing.T) {
	client := NewHttpClient()
	defer client.Close()
	transport := client.NewRequest().(*httpRequest).echTransport()
	if transport.ResponseHeaderTimeout != httpResponseHeaderTimeout {
		t.Fatalf("ResponseHeaderTimeout = %v, want %v", transport.ResponseHeaderTimeout, httpResponseHeaderTimeout)
	}
}

// Racer names travel with the racer entry, not its position: an https race
// where both transports fail must report each by its own name.
func TestDoH3DirectRacerNames(t *testing.T) {
	// the ECH dial is refused at once and the h3 handshake dies against the
	// same, dead UDP port
	address := refusedAddr(t).String()

	client := NewHttpClient()
	defer client.Close()
	client.TryH3Direct()
	request := client.NewRequest()
	if err := request.SetURL("https://" + address + "/"); err != nil {
		t.Fatal(err)
	}
	_, err := request.Execute()
	if err == nil {
		t.Fatal("expected joined racer failure")
	}
	if !strings.Contains(err.Error(), "http(s)") || !strings.Contains(err.Error(), "h3") {
		t.Fatalf("expected both racer names in error, got: %v", err)
	}
}

// HTTPS 等待期间，同端口的 UDP 无服务使 H3 先失败；总超时仍应可识别。
func TestDoH3DirectDeadlineAfterPartialFailure(t *testing.T) {
	server := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		<-r.Context().Done()
	}))
	defer server.Close()
	client := NewHttpClient()
	defer client.Close()
	client.TryH3Direct()
	request := client.NewRequest()
	request.AllowInsecure()
	if err := request.SetURL(server.URL); err != nil {
		t.Fatal(err)
	}
	_, err := request.Execute()
	if !errors.Is(err, context.DeadlineExceeded) || !strings.Contains(err.Error(), "h3:") {
		t.Fatalf("expected deadline and h3 failure, got %v", err)
	}
}

// 面板现生成订阅时，响应头可能在请求之后过一阵才到；H3 这一路不能因 QUIC 空闲超时先断。
// TCP 那一路连不上（同端口没有 TCP 服务），只有 H3 能赢
func TestDoH3DirectSlowResponseHeaders(t *testing.T) {
	tlsServer := httptest.NewUnstartedServer(nil)
	tlsServer.StartTLS()
	tlsConfig := tlsServer.TLS.Clone()
	tlsServer.Close()

	packetConn, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	h3Server := &http3.Server{
		TLSConfig: http3.ConfigureTLSConfig(tlsConfig),
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			time.Sleep(1500 * time.Millisecond)
			w.Write([]byte("slow h3"))
		}),
	}
	go h3Server.Serve(packetConn)
	defer h3Server.Close()

	response := executeH3(t, "https://"+packetConn.LocalAddr().String()+"/sub", true)
	content, err := response.GetContentString()
	if err != nil {
		t.Fatal(err)
	}
	if content.Value != "slow h3" {
		t.Fatalf("content = %q", content.Value)
	}
}
