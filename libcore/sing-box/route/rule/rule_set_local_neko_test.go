// 本仓库新增的测试（「nekoutils: add geoip geosite」补丁，见 libcore/sing-box/NEKO.md）。
// geoip: / geosite: 路径的本地 rule-set 由 nekoutils 从 libcore 的 geo 数据库生成规则，没有文件可监视。
// 1.14.8 起上游把本地 rule-set 的文件监视器移进 RuleSetUpdater（route/rule/rule_set_updater.go），
// 只挑 path 非空的 LocalRuleSet；补丁必须在设置 path 之前返回，geo rule-set 才不会被交给监视器。
// 去掉补丁里的 geoip: / geosite: 分支时 NewLocalRuleSet 按文件读取而失败；在分支之前设置 path 时
// updater 不再为 nil，本测试都会失败。
package rule

import (
	"context"
	"os"
	"path/filepath"
	"testing"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	"github.com/sagernet/sing-box/nekoutils"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing/common/json/badoption"
	"github.com/sagernet/sing/common/logger"

	"github.com/stretchr/testify/require"
)

// 改写 nekoutils 的全局函数，不能并行
func TestNekoGeoRuleSetsAreNotWatched(t *testing.T) {
	oldGeoIP, oldGeoSite := nekoutils.GetGeoIPHeadlessRules, nekoutils.GetGeoSiteHeadlessRules
	t.Cleanup(func() {
		nekoutils.GetGeoIPHeadlessRules, nekoutils.GetGeoSiteHeadlessRules = oldGeoIP, oldGeoSite
	})
	stub := func(name string) ([]option.HeadlessRule, error) {
		return []option.HeadlessRule{{
			Type:           C.RuleTypeDefault,
			DefaultOptions: option.DefaultHeadlessRule{DomainSuffix: badoption.Listable[string]{name + ".example"}},
		}}, nil
	}
	nekoutils.GetGeoIPHeadlessRules = stub
	nekoutils.GetGeoSiteHeadlessRules = stub

	ctx := context.Background()
	for _, path := range []string{"geoip:cn", "geosite:cn"} {
		ruleSet, err := NewLocalRuleSet(ctx, logger.NOP(), path, option.RuleSet{
			Type:         C.RuleSetTypeLocal,
			Format:       C.RuleSetFormatBinary,
			LocalOptions: option.LocalRuleSet{Path: path},
		})
		require.NoError(t, err, path)
		require.Empty(t, ruleSet.path, path)
		ruleSet.IncRef()
		require.Nil(t, NewRuleSetUpdater(ctx, logger.NOP(), []adapter.RuleSet{ruleSet}), path)
	}

	// 对照：普通文件路径的本地 rule-set 仍交给 updater 监视
	file := filepath.Join(t.TempDir(), "rules.json")
	require.NoError(t, os.WriteFile(file, []byte(`{"version":3,"rules":[{"domain_suffix":["example.org"]}]}`), 0o644))
	ruleSet, err := NewLocalRuleSet(ctx, logger.NOP(), "file", option.RuleSet{
		Type:         C.RuleSetTypeLocal,
		Format:       C.RuleSetFormatSource,
		LocalOptions: option.LocalRuleSet{Path: file},
	})
	require.NoError(t, err)
	require.Equal(t, file, ruleSet.path)
	ruleSet.IncRef()
	updater := NewRuleSetUpdater(ctx, logger.NOP(), []adapter.RuleSet{ruleSet})
	require.NotNil(t, updater)
	require.Len(t, updater.localRuleSets, 1)
	require.NoError(t, updater.Close())
}
