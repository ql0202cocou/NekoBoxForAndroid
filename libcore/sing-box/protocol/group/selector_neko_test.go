// 本仓库新增的测试（1.14.7-neko-3 补丁「Selector.SelectOutbound 串行化」，见 libcore/sing-box/NEKO.md）。
// 应用按 nekoutils.Selector_OnProxySelected 回调的先后结算标题与流量，最后一次回调的 tag 必须是实际选中的出站。
// 去掉 SelectOutbound 里的 selectAccess 时，TestNekoSelectorCallbackOrderFollowsSwapOrder 会失败（回调先 c 后 b，
// 实际选中 c）；TestNekoSelectorConcurrentSelect 在 -race 下并发切换与拨号读取。
package group

import (
	"context"
	"net"
	"sync"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/interrupt"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/nekoutils"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

type nekoFakeOutbound struct {
	outbound.Adapter
}

func (o *nekoFakeOutbound) DialContext(context.Context, string, M.Socksaddr) (net.Conn, error) {
	return nil, E.New("fake outbound: ", o.Tag())
}

func (o *nekoFakeOutbound) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	return nil, E.New("fake outbound: ", o.Tag())
}

// 不经 box 直接建一个已启动的选择器：成员 tags，默认选中第一个
func newNekoTestSelector(tags ...string) *Selector {
	s := &Selector{
		Adapter:        outbound.NewAdapter(C.TypeSelector, "proxy", nil, tags),
		ctx:            context.Background(),
		tags:           tags,
		outbounds:      make(map[string]adapter.Outbound, len(tags)),
		interruptGroup: interrupt.NewGroup(),
	}
	for _, tag := range tags {
		s.outbounds[tag] = &nekoFakeOutbound{outbound.NewAdapter("fake", tag, []string{N.NetworkTCP, N.NetworkUDP}, nil)}
	}
	s.selected.Store(s.outbounds[tags[0]])
	return s
}

// 换上回调钩子，测试结束时还原；回调在返回前记下 tag（应用在回调末尾才把这次切换排进串行调度）
func setNekoSelectorCallback(t *testing.T, hook func(tag string)) *nekoCallbackLog {
	t.Helper()
	log := &nekoCallbackLog{}
	previous := nekoutils.Selector_OnProxySelected
	nekoutils.Selector_OnProxySelected = func(selectorTag string, tag string) {
		if hook != nil {
			hook(tag)
		}
		log.add(tag)
	}
	t.Cleanup(func() { nekoutils.Selector_OnProxySelected = previous })
	return log
}

type nekoCallbackLog struct {
	access sync.Mutex
	tags   []string
}

func (l *nekoCallbackLog) add(tag string) {
	l.access.Lock()
	defer l.access.Unlock()
	l.tags = append(l.tags, tag)
}

func (l *nekoCallbackLog) snapshot() []string {
	l.access.Lock()
	defer l.access.Unlock()
	return append([]string(nil), l.tags...)
}

func TestNekoSelectorCallbackOrderFollowsSwapOrder(t *testing.T) {
	s := newNekoTestSelector("a", "b", "c")
	inCallbackB := make(chan struct{})
	callbackC := make(chan struct{})
	log := setNekoSelectorCallback(t, func(tag string) {
		switch tag {
		case "b":
			close(inCallbackB)
			// 第一次切换停在回调里，等第二次切换的回调；有锁时第二次切换进不来，等到超时
			select {
			case <-callbackC:
			case <-time.After(500 * time.Millisecond):
			}
		case "c":
			close(callbackC)
		}
	})

	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		s.SelectOutbound("b")
	}()
	<-inCallbackB
	go func() {
		defer wg.Done()
		s.SelectOutbound("c")
	}()
	wg.Wait()

	tags := log.snapshot()
	selected := s.selected.Load().Tag()
	if len(tags) != 2 || tags[len(tags)-1] != selected {
		t.Fatalf("callbacks %v, selected %q: the last callback must name the selected outbound", tags, selected)
	}
	if selected != "c" {
		t.Fatalf("selected %q, want c (the later switch)", selected)
	}
}

func TestNekoSelectorConcurrentSelect(t *testing.T) {
	tags := []string{"a", "b", "c", "d"}
	s := newNekoTestSelector(tags...)
	log := setNekoSelectorCallback(t, nil)

	var wg sync.WaitGroup
	for i := 0; i < 8; i++ {
		wg.Add(2)
		go func(i int) {
			defer wg.Done()
			for j := 0; j < 200; j++ {
				s.SelectOutbound(tags[(i+j)%len(tags)])
			}
		}(i)
		go func() {
			defer wg.Done()
			for j := 0; j < 200; j++ {
				_, _ = s.DialContext(context.Background(), N.NetworkTCP, M.ParseSocksaddr("127.0.0.1:1"))
				_ = s.Selected(N.NetworkTCP)
			}
		}()
	}
	wg.Wait()

	callbacks := log.snapshot()
	if len(callbacks) == 0 {
		t.Fatal("no selector callback")
	}
	if last, selected := callbacks[len(callbacks)-1], s.selected.Load().Tag(); last != selected {
		t.Fatalf("last callback %q, selected %q", last, selected)
	}
	// 未知 tag 不换、不回调
	before := len(log.snapshot())
	if s.SelectOutbound("missing") {
		t.Fatal("unknown tag accepted")
	}
	if len(log.snapshot()) != before {
		t.Fatal("unknown tag triggered a callback")
	}
}
