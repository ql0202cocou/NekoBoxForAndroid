// 本仓库新增的测试（boxapi 是 neko 补丁新增的包，见 libcore/sing-box/NEKO.md）
package boxapi

import (
	"testing"

	"github.com/sagernet/sing-box/option"
)

// 统计关闭时 NewSbStatsService 返回 nil：StatsService 给 nil 接口，QueryStats 得 0，都不能解引用
func TestQueryStatsWithStatsDisabled(t *testing.T) {
	server := NewSbV2rayServer(option.V2RayStatsServiceOptions{})
	if server.StatsService() != nil {
		t.Fatal("stats service should be nil when disabled")
	}
	if got := server.QueryStats("outbound>>>proxy>>>traffic>>>uplink"); got != 0 {
		t.Fatalf("QueryStats = %d, want 0", got)
	}
}
