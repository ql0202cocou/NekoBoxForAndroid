package ech

import (
	"context"
	"crypto/tls"
	"log"
	"net"
	"os"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/dns"
	"github.com/sagernet/sing/common/exceptions"
)

// DNSExchanger 只需能发一条 DNS 查询：ECH 配置只查目标域名的 HTTPS 记录。
// 查询走哪个网络由调用方决定
type DNSExchanger interface {
	Exchange(ctx context.Context, message *mDNS.Msg) (*mDNS.Msg, error)
}

// ECHClientConfig is a per-connection TLS config whose ECH keys are resolved
// on demand: Client rewrites the embedded tls.Config on every call, so an
// instance must not be shared across connections.
type ECHClientConfig struct {
	*tls.Config
	domain       string
	dnsExchanger DNSExchanger
}

func NewECHClientConfig(domain string, tlsConfig *tls.Config, dnsExchanger DNSExchanger) *ECHClientConfig {
	config := tlsConfig.Clone()
	config.ServerName = domain
	return &ECHClientConfig{
		Config:       config,
		domain:       domain,
		dnsExchanger: dnsExchanger,
	}
}

// Client 把 conn 包成 TLS 客户端。每次调用都按 DNS HTTPS 查询结果刷新
// s.Config.EncryptedClientHelloConfigList，会改写内嵌的 tls.Config，
// 所以调用方必须为每条连接新建一个 ECHClientConfig
// （见 http_h3.go 的 echTransport，它在每次 DialTLSContext 里新建一个）。
func (s *ECHClientConfig) Client(ctx context.Context, conn net.Conn) (*tls.Conn, error) {
	err := s.fetchEchKeys(ctx)
	if err != nil {
		// allow empty ech keys
		// Std log is redirected into neko.log by InitCore (neko_log.SetupLog),
		// so this is visible on Android like the rest of libcore's logging.
		log.Println("fetchEchKeys:", err)
	}
	return tls.Client(conn, s.Config), nil
}

func (s *ECHClientConfig) fetchEchKeys(ctx context.Context) error {
	message := &mDNS.Msg{
		MsgHdr: mDNS.MsgHdr{
			RecursionDesired: true,
		},
		Question: []mDNS.Question{
			{
				Name:   mDNS.Fqdn(s.domain),
				Qtype:  mDNS.TypeHTTPS,
				Qclass: mDNS.ClassINET,
			},
		},
	}
	if s.dnsExchanger == nil {
		return os.ErrInvalid
	}
	response, err := s.dnsExchanger.Exchange(ctx, message)
	if err != nil {
		return exceptions.Cause(err, "fetch ECH config list")
	}
	if response.Rcode != mDNS.RcodeSuccess {
		return exceptions.Cause(dns.RcodeError(response.Rcode), "fetch ECH config list")
	}
	for _, rr := range response.Answer {
		switch resource := rr.(type) {
		case *mDNS.HTTPS:
			// 后者胜出：多条 HTTPS 应答都带 ech 值时，最后一条覆盖前面的。
			for _, value := range resource.Value {
				if ech, ok := value.(*mDNS.SVCBECHConfig); ok {
					s.Config.EncryptedClientHelloConfigList = ech.ECH
				}
			}
		}
	}
	return nil
}
