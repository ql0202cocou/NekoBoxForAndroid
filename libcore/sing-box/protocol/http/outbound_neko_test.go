// 本仓库新增的测试（neko 补丁「SOCKS / HTTP 出站恢复握手超时」，见 libcore/sing-box/NEKO.md）。
// 服务端接了 TCP 却不回 CONNECT 的响应时，DialContext 要在期限到时返回 context.DeadlineExceeded；
// 去掉 outbound.go 入口的期限时会一直等下去，按 5 秒判失败。另测握手成功后过了期限，连接仍然开着
package http

import (
	"bufio"
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"testing"
	"time"

	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

func setHandshakeTimeout(t *testing.T, timeout time.Duration) {
	t.Helper()
	old := handshakeTimeout
	handshakeTimeout = timeout
	t.Cleanup(func() { handshakeTimeout = old })
}

func newTestOutbound(t *testing.T, port uint16) *Outbound {
	t.Helper()
	outbound, err := NewOutbound(context.Background(), nil, log.NewNOPFactory().NewLogger("http"), "test", option.HTTPOutboundOptions{
		ServerOptions: option.ServerOptions{Server: "127.0.0.1", ServerPort: port},
	})
	if err != nil {
		t.Fatal(err)
	}
	return outbound.(*Outbound)
}

func TestHandshakeTimeoutOnSilentServer(t *testing.T) {
	setHandshakeTimeout(t, 200*time.Millisecond)

	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			go func() {
				defer conn.Close()
				io.Copy(io.Discard, conn)
			}()
		}
	}()

	outbound := newTestOutbound(t, uint16(listener.Addr().(*net.TCPAddr).Port))
	done := make(chan error, 1)
	go func() {
		_, err := outbound.DialContext(context.Background(), N.NetworkTCP, M.ParseSocksaddr("10.0.0.5:9999"))
		done <- err
	}()
	select {
	case err := <-done:
		if !errors.Is(err, context.DeadlineExceeded) {
			t.Fatalf("error %v, want %v", err, context.DeadlineExceeded)
		}
	case <-time.After(5 * time.Second):
		t.Fatal("handshake not bounded")
	}
}

// 服务端回 200 后不再说话、只读：过了期限，连接仍然开着（服务端没读到 EOF），还能写
func TestHandshakeTimeoutSparesEstablishedConnection(t *testing.T) {
	setHandshakeTimeout(t, 200*time.Millisecond)
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { listener.Close() })
	closed := make(chan struct{}, 1)
	go func() {
		conn, err := listener.Accept()
		if err != nil {
			return
		}
		defer conn.Close()
		request, err := http.ReadRequest(bufio.NewReader(conn))
		if err != nil || request.Method != http.MethodConnect {
			return
		}
		conn.Write([]byte("HTTP/1.1 200 Connection established\r\n\r\n"))
		io.Copy(io.Discard, conn)
		closed <- struct{}{}
	}()
	conn, err := newTestOutbound(t, uint16(listener.Addr().(*net.TCPAddr).Port)).DialContext(context.Background(), N.NetworkTCP, M.ParseSocksaddr("10.0.0.5:9999"))
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	select {
	case <-closed:
		t.Fatal("connection closed after the handshake deadline")
	case <-time.After(500 * time.Millisecond):
	}
	if _, err := conn.Write([]byte("x")); err != nil {
		t.Fatal(err)
	}
}
