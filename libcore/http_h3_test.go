package libcore

import (
	"context"
	"errors"
	"math/rand/v2"
	"net"
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/quic-go"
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

// listenSamePort 在同一端口上开 TCP 监听与 UDP 套接字，模拟同一主机的 TCP 443 与 UDP 443
func listenSamePort(t *testing.T) (net.Listener, net.PacketConn) {
	t.Helper()
	for range 20 {
		packetConn, err := net.ListenPacket("udp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		port := packetConn.LocalAddr().(*net.UDPAddr).Port
		listener, err := net.Listen("tcp", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)))
		if err == nil {
			return listener, packetConn
		}
		packetConn.Close()
	}
	t.Fatal("no port free on both TCP and UDP")
	return nil, nil
}

// startSamePortServers 在同一端口起 HTTPS（TCP）与 HTTP/3（UDP）服务，返回 https 地址；h3 的证书由这里填。
// h3 为 nil 时 UDP 端口只占住、从不读取，QUIC 握手既不成功也不被拒绝
func startSamePortServers(t *testing.T, https http.Handler, h3 *http3.Server) string {
	t.Helper()
	listener, packetConn := listenSamePort(t)
	t.Cleanup(func() { packetConn.Close() })
	server := httptest.NewUnstartedServer(https)
	server.Listener.Close()
	server.Listener = listener
	server.StartTLS()
	t.Cleanup(server.Close)
	if h3 != nil {
		h3.TLSConfig = http3.ConfigureTLSConfig(server.TLS.Clone())
		go h3.Serve(packetConn)
		t.Cleanup(func() { h3.Close() })
	}
	return server.URL
}

func executeH3Err(t *testing.T, url string) error {
	t.Helper()
	client := NewHttpClient()
	defer client.Close()
	client.TryH3Direct()
	return executeErr(t, client, url, true)
}

// http(s) 一路拿到非 200 即为确定答案：不再等 h3，错误里只有这一路的状态码，
// 没有 h3 的原因，也没有总等待超时
func TestDoH3DirectHTTPSStatusIsFinal(t *testing.T) {
	notFound := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusNotFound)
	})
	for name, newURL := range map[string]func(t *testing.T) string{
		// 同端口没有 UDP 服务
		"udp refused": func(t *testing.T) string {
			server := httptest.NewTLSServer(notFound)
			t.Cleanup(server.Close)
			return server.URL
		},
		// UDP 端口吞掉一切，h3 一路在整个等待窗口内都没有结果
		"udp blackhole": func(t *testing.T) string {
			return startSamePortServers(t, notFound, nil)
		},
	} {
		t.Run(name, func(t *testing.T) {
			url := newURL(t)
			start := time.Now()
			err := executeH3Err(t, url+"/sub")
			if elapsed := time.Since(start); elapsed > 3*time.Second {
				t.Fatalf("took %v, the race should end on the https status", elapsed)
			}
			if err.Error() != "http(s): HTTP 404 Not Found" {
				t.Fatalf("expected only the https status error, got: %v", err)
			}
			if errors.Is(err, context.DeadlineExceeded) {
				t.Fatalf("status error must not carry the wait deadline: %v", err)
			}
		})
	}
}

// https 被重定向到 http 而被拒同样是确定答案：不再等 h3，错误里只有这一路的原因
func TestDoH3DirectHTTPSDowngradeIsFinal(t *testing.T) {
	redirect := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		http.Redirect(w, r, "http://127.0.0.1:9/sub", http.StatusFound)
	})
	for name, newURL := range map[string]func(t *testing.T) string{
		"udp refused": func(t *testing.T) string {
			server := httptest.NewTLSServer(redirect)
			t.Cleanup(server.Close)
			return server.URL
		},
		"udp blackhole": func(t *testing.T) string {
			return startSamePortServers(t, redirect, nil)
		},
	} {
		t.Run(name, func(t *testing.T) {
			url := newURL(t)
			start := time.Now()
			err := executeH3Err(t, url+"/sub")
			if elapsed := time.Since(start); elapsed > 3*time.Second {
				t.Fatalf("took %v, the race should end on the refused redirect", elapsed)
			}
			if !errors.Is(err, errHTTPSDowngrade) {
				t.Fatalf("expected the downgrade refusal, got: %v", err)
			}
			if !strings.HasPrefix(err.Error(), "http(s): ") || strings.Contains(err.Error(), "h3:") {
				t.Fatalf("expected only the https error, got: %v", err)
			}
			if errors.Is(err, context.DeadlineExceeded) {
				t.Fatalf("the refusal must not carry the wait deadline: %v", err)
			}
			if strings.Contains(err.Error(), "/sub") {
				t.Fatalf("error leaks the request path: %v", err)
			}
		})
	}
}

// h3 盲试的 UDP 端口上可能是用 HTTP/3 伪装的 Hysteria 2 服务端，对普通请求回 404；
// 这个 404 不算答案，订阅仍以 TCP 那一路稍后的 200 为准
func TestDoH3DirectH3StatusIsNotFinal(t *testing.T) {
	var h3Hits atomic.Int32
	url := startSamePortServers(t,
		http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			time.Sleep(300 * time.Millisecond)
			w.Write([]byte("hello tls"))
		}),
		&http3.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			h3Hits.Add(1)
			w.WriteHeader(http.StatusNotFound)
		})},
	)
	response := executeH3(t, url+"/sub", true)
	defer response.Close()
	content, err := response.GetContentString()
	if err != nil {
		t.Fatal(err)
	}
	if content.Value != "hello tls" {
		t.Fatalf("content = %q", content.Value)
	}
	if h3Hits.Load() != 1 {
		t.Fatalf("h3 server hit %d times, want the 404 to have answered first", h3Hits.Load())
	}
}

// h3 回 404、TCP 那一路连不上：两种原因都报，h3 的状态码照常记入
func TestDoH3DirectH3StatusWithHTTPSFailure(t *testing.T) {
	tlsServer := httptest.NewUnstartedServer(nil)
	tlsServer.StartTLS()
	tlsConfig := tlsServer.TLS.Clone()
	tlsServer.Close()

	packetConn, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer packetConn.Close()
	h3Server := &http3.Server{
		TLSConfig: http3.ConfigureTLSConfig(tlsConfig),
		Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			w.WriteHeader(http.StatusNotFound)
		}),
	}
	go h3Server.Serve(packetConn)
	defer h3Server.Close()

	err = executeH3Err(t, "https://"+packetConn.LocalAddr().String()+"/sub")
	if !strings.Contains(err.Error(), "h3: HTTP 404 Not Found") || !strings.Contains(err.Error(), "http(s): ") {
		t.Fatalf("expected both racer failures, got: %v", err)
	}
}

// http(s) 回 404 与 h3 回 200 先后不定：结果要么是 h3 的成功、要么只有 404，
// 但无论哪种，h3 的响应 body 和 transport 都要关掉。h3 transport 关闭时会关掉它的 QUIC 连接，
// 服务端随即看到连接结束；漏关 body 或 transport 则连接要等 QUIC 空闲超时（30 秒）才断。
// http3.Server 用 ListenEarly，握手未完成的连接也会计入 opened；客户端在握手中途取消拨号时不发
// CONNECTION_CLOSE，服务端要等握手空闲超时，这里把它从默认 5 秒缩到 1 秒，与泄漏的 30 秒区分开
func TestDoH3DirectStatusAndSuccessInterleave(t *testing.T) {
	var httpsDelay, h3Delay atomic.Int64
	var opened, closed atomic.Int32
	url := startSamePortServers(t,
		http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			time.Sleep(time.Duration(httpsDelay.Load()))
			w.WriteHeader(http.StatusNotFound)
		}),
		&http3.Server{
			QUICConfig: &quic.Config{HandshakeIdleTimeout: time.Second},
			ConnContext: func(ctx context.Context, c *quic.Conn) context.Context {
				opened.Add(1)
				context.AfterFunc(c.Context(), func() { closed.Add(1) })
				return ctx
			},
			Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				time.Sleep(time.Duration(h3Delay.Load()))
				w.Header().Set("X-Racer", "h3")
				w.WriteHeader(http.StatusOK)
				w.Write([]byte("partial"))
				w.(http.Flusher).Flush()
				<-r.Context().Done()
			}),
		},
	)

	client := NewHttpClient()
	defer client.Close()
	client.TryH3Direct()
	var wins, statuses int
	for range 30 {
		httpsDelay.Store(int64(rand.N(15 * time.Millisecond)))
		h3Delay.Store(int64(rand.N(15 * time.Millisecond)))
		request := client.NewRequest()
		request.AllowInsecure()
		if err := request.SetURL(url + "/sub"); err != nil {
			t.Fatal(err)
		}
		response, err := request.Execute()
		if err != nil {
			if err.Error() != "http(s): HTTP 404 Not Found" {
				t.Fatalf("expected only the https status error, got: %v", err)
			}
			statuses++
			continue
		}
		if got := response.GetHeader("X-Racer"); got == nil || got.Value != "h3" {
			t.Fatalf("winner header = %v", got)
		}
		response.Close()
		wins++
	}
	t.Logf("h3 wins %d, https status %d", wins, statuses)

	deadline := time.Now().Add(5 * time.Second)
	for opened.Load() != closed.Load() {
		if time.Now().After(deadline) {
			t.Fatalf("%d of %d h3 connections still open: a body or transport leaked",
				opened.Load()-closed.Load(), opened.Load())
		}
		time.Sleep(10 * time.Millisecond)
	}
}
