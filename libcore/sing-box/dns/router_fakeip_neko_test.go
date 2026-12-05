package dns

// 本仓库新增的测试（1.14.7-neko-4 补丁「legacy 模式只把 A / AAAA 交给 fakeip」，见 libcore/sing-box/NEKO.md）。
// app 的 DNS 规则都带 strategy，路由器处在 legacy 模式；FakeDNS 开着时隧道来的查询先命中 fakeip 规则。
// fakeip 只答 A / AAAA，别的类型交给它会报错，劫持的 DNS 出错时不回应答。补丁让非 A / AAAA 查询跳过
// fakeip 规则、落到后面的规则。去掉 exchangeLegacy 里的 isFakeIPQuery 时，TXT / HTTPS 用例会失败

import (
	"context"
	"errors"
	"net/netip"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/option"

	mDNS "github.com/miekg/dns"
	"github.com/stretchr/testify/require"
)

// 类型报成 fakeip 的假传输：只答 A / AAAA，其余类型照 fakeip.Transport 报错
type nekoFakeIPTransport struct {
	*fakeDNSTransport
}

func (t *nekoFakeIPTransport) Type() string {
	return C.DNSTypeFakeIP
}

func (t *nekoFakeIPTransport) Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error) {
	if !isFakeIPQuery(message) {
		t.queryCount.Add(1)
		return nil, errors.New("only IP queries are supported by fakeip")
	}
	return t.fakeDNSTransport.Exchange(ctx, message)
}

func (t *nekoFakeIPTransport) ExchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(response *mDNS.Msg, err error)) {
	go func() {
		callback(t.Exchange(ctx, message))
	}()
}

// 与 app 生成的形态相同：先 fakeip、再远程，两条都带 strategy（因此是 legacy 模式）
func nekoFakeIPRouter(t *testing.T) (*Router, *nekoFakeIPTransport, *fakeDNSTransport) {
	remote := &fakeDNSTransport{tag: "final", rcode: mDNS.RcodeSuccess, address: netip.MustParseAddr("192.0.2.1")}
	rawRules := []option.DNSRule{
		legacyFallbackRouteRule("fakeip", false),
		legacyFallbackRouteRule("final", false),
	}
	router := legacyFallbackRouter(t, rawRules, remote)
	fakeIP := &nekoFakeIPTransport{&fakeDNSTransport{tag: "fakeip", rcode: mDNS.RcodeSuccess, address: netip.MustParseAddr("198.18.0.1")}}
	router.transport.(*fakeDNSTransportManager).transports["fakeip"] = fakeIP
	return router, fakeIP, remote
}

func nekoQuery(qtype uint16) *mDNS.Msg {
	return &mDNS.Msg{
		MsgHdr: mDNS.MsgHdr{Id: 1, RecursionDesired: true},
		Question: []mDNS.Question{{
			Name:   "fakeip.example.org.",
			Qtype:  qtype,
			Qclass: mDNS.ClassINET,
		}},
	}
}

func TestNekoFakeIPAnswersAddressQueries(t *testing.T) {
	t.Parallel()
	router, fakeIP, remote := nekoFakeIPRouter(t)
	response, err := router.Exchange(context.Background(), nekoQuery(mDNS.TypeA), adapter.DNSQueryOptions{})
	require.NoError(t, err)
	require.Equal(t, netip.MustParseAddr("198.18.0.1"), responseAddress(t, response))
	require.Equal(t, int32(1), fakeIP.queryCount.Load())
	require.Equal(t, int32(0), remote.queryCount.Load())
}

func TestNekoFakeIPSkippedForOtherQueryTypes(t *testing.T) {
	t.Parallel()
	for _, qtype := range []uint16{mDNS.TypeHTTPS, mDNS.TypeTXT, mDNS.TypeSRV, mDNS.TypeMX} {
		router, fakeIP, remote := nekoFakeIPRouter(t)
		response, err := router.Exchange(context.Background(), nekoQuery(qtype), adapter.DNSQueryOptions{})
		require.NoError(t, err, mDNS.TypeToString[qtype])
		require.NotNil(t, response, mDNS.TypeToString[qtype])
		require.Equal(t, mDNS.RcodeSuccess, response.Rcode, mDNS.TypeToString[qtype])
		require.Equal(t, int32(0), fakeIP.queryCount.Load(), mDNS.TypeToString[qtype])
		require.Equal(t, int32(1), remote.queryCount.Load(), mDNS.TypeToString[qtype])
	}
}

// 劫持的 DNS 走 ExchangeAsync（legacy 模式下在 goroutine 里调 exchangeLegacy）
func TestNekoFakeIPSkippedForOtherQueryTypesAsync(t *testing.T) {
	t.Parallel()
	router, fakeIP, remote := nekoFakeIPRouter(t)
	type result struct {
		response *mDNS.Msg
		err      error
	}
	done := make(chan result, 1)
	router.ExchangeAsync(context.Background(), nekoQuery(mDNS.TypeHTTPS), adapter.DNSQueryOptions{}, func(response *mDNS.Msg, err error) {
		done <- result{response, err}
	})
	got := <-done
	require.NoError(t, got.err)
	require.NotNil(t, got.response)
	require.Equal(t, mDNS.RcodeSuccess, got.response.Rcode)
	require.Equal(t, int32(0), fakeIP.queryCount.Load())
	require.Equal(t, int32(1), remote.queryCount.Load())
}
