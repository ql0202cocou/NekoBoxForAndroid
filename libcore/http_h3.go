package libcore

import (
	"context"
	"errors"
	"fmt"
	"libcore/device"
	"libcore/ech"
	"net"
	"net/http"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/quic-go/http3"
)

type requestFunc func(ctx context.Context) (response *http.Response, err error)

// racer pairs a racing request with the name reported in error messages, so
// the label follows the entry itself instead of its position in funcs (the
// plain-http cut below would otherwise mislabel or lose names).
type racer struct {
	name string
	fn   requestFunc
	// statusIsFinal：这一路拿到非 200 状态码、或 https 被重定向到非 https 而被拒（errHTTPSDowngrade）
	// 即为确定答案，立即结束竞速、只报这一路的错误。只有 http(s) 一路如此。h3 一路不看 Alt-Svc，直接对同一主机的 UDP 443 盲试，那个端口上应答的
	// 可能根本不是订阅服务，最常见的是用 HTTP/3 伪装、对普通请求回 404 的 Hysteria 2 服务端；
	// 若把 h3 的状态码也当最终答案，这类主机上 TCP 443 本可返回 200 的订阅会被 h3 的 404 抢先判成失败
	statusIsFinal bool
}

// raceResult is the winning response together with its index in funcs, so
// the losing requests' contexts can be cancelled once a winner is chosen.
type raceResult struct {
	index    int
	response *http.Response
}

// echTransport builds the ECH-capable TLS transport for the http(s) racer.
// Its bounds mirror NewHttpClient's (dial timeout, response header timeout):
// a server that accepts but never answers must not occupy the whole race
// window.
func (r *httpRequest) echTransport() *http.Transport {
	// Plain http URLs never reach DialTLSContext; bound both dials like
	// NewHttpClient does instead of falling back to the transport default.
	dialer := newHTTPDialer()
	return &http.Transport{
		DialContext: dialer.DialContext,
		DialTLSContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			c, err := dialer.DialContext(ctx, network, addr)
			if err != nil {
				return c, err
			}
			domain := addr
			if host, _, _ := net.SplitHostPort(addr); host != "" {
				domain = host
			}
			echTls := ech.NewECHClientConfig(domain, r.tls, echDNSExchanger())
			return echTls.Client(ctx, c)
		},
		ResponseHeaderTimeout: httpResponseHeaderTimeout,
		DisableKeepAlives:     true,
	}
}

func (r *httpRequest) doH3Direct() (HTTPResponse, error) {
	// waitCtx bounds only the wait for a winner below. Each request
	// derives from its own context instead: a request's context also
	// governs reading its response body, so cancelling a context shared
	// with the winner on return would kill the winning body while the
	// caller is still reading it.
	waitCtx, waitCancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer waitCancel()

	// Unbuffered: the winner's send is a rendezvous with the wait below, so
	// a success arriving after the wait returned cannot park a response in
	// the channel buffer with nobody left to close its body.
	successCh := make(chan raceResult)
	var finalErr error
	// statusErr 是 statusIsFinal 一路的状态错误或降级跳转被拒的错误，非空即为竞速的确定答案
	var statusErr error
	var failedCount atomic.Uint32
	var successCount atomic.Uint32
	var mu sync.Mutex

	// NewRequest 只造无 body 的 GET，Clone 的浅拷贝不会让竞速请求共用 body
	funcs := []racer{
		// Http(s) With Ech
		{name: "http(s)", statusIsFinal: true, fn: func(ctx context.Context) (response *http.Response, err error) {
			request := r.request.Clone(ctx)
			return newDownloadClient(r.echTransport(), 0).Do(request)
		}},
		// H3 HTTPS
		{name: "h3", fn: func(ctx context.Context) (response *http.Response, err error) {
			request := r.request.Clone(ctx)
			// 空闲超时用 quic-go 默认值：握手另有 HandshakeIdleTimeout，空闲超时只在握手之后起作用，
			// 设成 1 秒会让出响应头慢于约 1 秒的面板（现生成订阅）在 H3 上必败；整次请求仍受 httpOverallTimeout 约束
			h3Transport := &http3.Transport{
				TLSClientConfig: r.tls.Clone(),
			}
			response, err = newDownloadClient(h3Transport, 0).Do(request)
			if err != nil {
				h3Transport.Close()
				return nil, err
			}
			// A http3.Transport only releases its UDP socket and receive
			// goroutine on Close; the response body is drained and closed by
			// the caller, so tie the transport's lifetime to it.
			response.Body = &bodyCloseHook{ReadCloser: response.Body, after: h3Transport.Close}
			return response, nil
		}},
	}

	if r.request.URL.Scheme == "http" {
		funcs = funcs[:1]
	}

	reqCancels := make([]context.CancelFunc, len(funcs))
	for i, f := range funcs {
		// The timeout bounds the whole request, including reading the
		// winning body after doH3Direct returns; cancellation still happens
		// for losers and on body Close via reqCancels.
		reqCtx, reqCancel := context.WithTimeout(context.Background(), httpOverallTimeout)
		reqCancels[i] = reqCancel
		go func(f racer, reqCtx context.Context) {
			defer device.DeferPanicToError("http", nil)
			defer func() {
				if successCount.Load() == 0 {
					if failedCount.Add(1) >= uint32(len(funcs)) {
						// 全部失败了，唤醒下方等待的 select
						waitCancel()
					}
				}
			}()

			t := f.name

			// 执行HTTP请求
			rsp, err := f.fn(reqCtx)
			if rsp == nil || err != nil {
				// 服务器已经用一次跳转作答，只是目标不被接受：与状态码一样是确定答案，不必再等 h3
				decided := f.statusIsFinal && errors.Is(err, errHTTPSDowngrade)
				err = fmt.Errorf("%s: %w", t, redactURLError(err))
				mu.Lock()
				if decided {
					statusErr = err
				} else {
					finalErr = errors.Join(finalErr, err)
				}
				mu.Unlock()
				if rsp != nil && rsp.Body != nil {
					rsp.Body.Close()
				}
				if decided {
					// 先记下 statusErr 再唤醒下方等待的 select，它被唤醒时一定读得到
					waitCancel()
				}
				return
			}

			// 处理 HTTP 状态码
			if rsp.StatusCode != http.StatusOK {
				err = fmt.Errorf("%s: %w", t, httpStatusError(rsp))
				mu.Lock()
				if f.statusIsFinal {
					statusErr = err
				} else {
					finalErr = errors.Join(finalErr, err)
				}
				mu.Unlock()
				if f.statusIsFinal {
					// 先记下 statusErr 再唤醒下方等待的 select，它被唤醒时一定读得到
					waitCancel()
				}
				return
			}

			// The first success wins; every later one has no receiver left
			// (the winner was already taken, or the wait timed out), so
			// close its body in place instead of racing a send against
			// waitCtx.Done(), where Go picks randomly between the two ready
			// cases. The deferred check above must not observe a window
			// where the winner was already sent but not yet counted.
			if successCount.Add(1) != 1 {
				// 非第一个成功者，无人接收，直接关闭 body
				rsp.Body.Close()
				return
			}
			select {
			case successCh <- raceResult{i, rsp}:
				// Body ownership passes to the receiver.
			case <-waitCtx.Done():
				// 等待已结束（超时、全部失败或 http(s) 已拿到确定答案），之后不会再有人接收；
				// 就地关闭 body，否则与之绑定的 h3 transport 会泄漏
				rsp.Body.Close()
			}
		}(f, reqCtx)
	}

	succeed := func(result raceResult) *httpResponse {
		// Abort any loser still in flight. The winner's own context is
		// cancelled only when the caller closes the body, since cancelling
		// it earlier would abort body reads.
		for j, reqCancel := range reqCancels {
			if j != result.index {
				reqCancel()
			}
		}
		result.response.Body = &bodyCloseHook{ReadCloser: result.response.Body, after: func() error {
			reqCancels[result.index]()
			return nil
		}}
		return &httpResponse{Response: result.response}
	}

	select {
	case result := <-successCh:
		return succeed(result), nil
	case <-waitCtx.Done():
		// The deadline may win the select against a response already sent
		// to the channel; prefer the response over a spurious timeout,
		// otherwise its body would never be closed.
		select {
		case result := <-successCh:
			return succeed(result), nil
		default:
		}
		for _, reqCancel := range reqCancels {
			reqCancel()
		}
		mu.Lock()
		err := finalErr
		decided := statusErr
		mu.Unlock()
		// http(s) 的状态码与降级跳转被拒是确定答案，只报这一条；h3 的原因与超时都不拼进来
		if decided != nil {
			return nil, decided
		}
		// 其余失败（连接、TLS、超时，或只有 h3 回了非 200）：某一路先失败、另一路耗尽总等待时间时，
		// 两种原因都要返回
		if errors.Is(waitCtx.Err(), context.DeadlineExceeded) {
			err = errors.Join(err, context.DeadlineExceeded)
		} else if err == nil {
			err = waitCtx.Err()
		}
		return nil, err
	}
}
