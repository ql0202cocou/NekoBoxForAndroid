package libcore

import (
	"context"
	"libcore/device"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing-box/log"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/json/badoption"
	"github.com/sagernet/sing/common/logger"
	"github.com/sagernet/sing/service"

	mDNS "github.com/miekg/dns"
)

// dnsTypeSequential 是仅 libcore 有的 DNS 传输类型：按顺序查询成员服务器，
// 失败则落到下一个。它取代已弃用、sing-box 下次变基可能删除的
// 「拨号器解析遍历 DNS 规则」路径；分组 nameserver 链把各自的域名出站
// 绑定到该类型，使分组回落顺序无需 sing-box 补丁即可保留。
const dnsTypeSequential = "neko-sequential"

type sequentialDNSServerOptions struct {
	Servers badoption.Listable[string] `json:"servers"`
}

func registerSequentialTransport(registry *dns.TransportRegistry) {
	dns.RegisterTransport(registry, dnsTypeSequential, newSequentialTransport)
}

var _ adapter.DNSTransport = (*sequentialTransport)(nil)

type sequentialTransport struct {
	dns.TransportAdapter
	logger  logger.ContextLogger
	manager adapter.DNSTransportManager
	members []string
}

func newSequentialTransport(ctx context.Context, logger log.ContextLogger, tag string, options sequentialDNSServerOptions) (ret adapter.DNSTransport, err error) {
	defer device.DeferPanicToError("newSequentialTransport", func(err_ error) { err = err_ })

	if len(options.Servers) == 0 {
		return nil, E.New("empty member servers")
	}
	for _, member := range options.Servers {
		if member == tag {
			return nil, E.New("member server cannot be the transport itself: ", tag)
		}
	}
	manager := service.FromContext[adapter.DNSTransportManager](ctx)
	if manager == nil {
		return nil, E.New("missing DNS transport manager in context")
	}
	return &sequentialTransport{
		TransportAdapter: dns.NewTransportAdapter(dnsTypeSequential, tag, options.Servers),
		logger:           logger,
		manager:          manager,
		members:          options.Servers,
	}, nil
}

func (t *sequentialTransport) Start(stage adapter.StartStage, scope *adapter.Scope) (err error) {
	defer device.DeferPanicToError("SequentialTransport.Start", func(err_ error) { err = err_ })

	if stage != adapter.StartStateStart {
		return nil
	}
	// Dependencies() already orders member starts and fails on missing ones;
	// this only rejects nesting, which dependency checks cannot see.
	for _, member := range t.members {
		transport, loaded := t.manager.Transport(member)
		if !loaded {
			return E.New("member server not found: ", member)
		}
		if transport.Type() == dnsTypeSequential {
			return E.New("member server cannot be ", dnsTypeSequential, ": ", member)
		}
	}
	return nil
}

func (t *sequentialTransport) Reset() {
}

func (t *sequentialTransport) Exchange(ctx context.Context, message *mDNS.Msg) (ret *mDNS.Msg, err error) {
	defer device.DeferPanicToError("SequentialTransport.Exchange", func(err_ error) { err = err_ })

	var lastResponse *mDNS.Msg
	var lastErr error
	for _, member := range t.members {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		transport, loaded := t.manager.Transport(member)
		if !loaded {
			lastResponse, lastErr = nil, E.New("member server not found: ", member)
			continue
		}
		response, err := transport.Exchange(ctx, message)
		// Same failure definition as the neko DNS rule fallback: transport
		// errors and non-success rcodes try the next member, while a NOERROR
		// answer — even an empty one — is final.
		if err == nil && response != nil && response.Rcode == mDNS.RcodeSuccess {
			return response, nil
		}
		if err != nil {
			t.logger.DebugContext(ctx, "member ", member, " failed: ", err)
			lastResponse, lastErr = nil, err
		} else if response != nil {
			t.logger.DebugContext(ctx, "member ", member, " answered ", mDNS.RcodeToString[response.Rcode])
			lastResponse, lastErr = response, nil
		} else {
			t.logger.DebugContext(ctx, "member ", member, " returned no response")
			lastResponse, lastErr = nil, E.New("member ", member, " returned no response")
		}
	}
	return lastResponse, lastErr
}

func (t *sequentialTransport) ExchangeAsync(ctx context.Context, message *mDNS.Msg, callback func(response *mDNS.Msg, err error)) {
	exchangeAsync(ctx, message, t.Exchange, callback)
}
