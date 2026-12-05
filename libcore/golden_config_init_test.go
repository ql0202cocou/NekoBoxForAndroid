package libcore

import (
	"os"
	"path/filepath"
	"sort"
	"strings"
	"testing"
)

// 黄金基线里应用实际启动的配置（运行、测速两种模式的 sing-box.json）都要能让内置 sing-box 建出来。
// JVM 黄金测试与模拟器采集只比对产物、逐个试建出站，不会初始化整份配置：DNS 路由、路由规则这一层的拒绝
// （例如 sing-box 1.14 的 DNS 规则一条带 query_type、其余带 strategy 时 resolveLegacyDNSMode 直接报错）
// 它们都发现不了。这里用与应用相同的入口 NewSingBoxInstance 建一遍再关掉，不启动、不监听、不拨号。
//
// geo rule-set（geoip: / geosite:）要真实的数据库：设了 NEKO_TEST_GEOIP_DB 与 NEKO_TEST_GEOSITE_DB 时
// 全部检查（CI 的 Go Test 步骤会设），没设时跳过用到它们的配置。
const goldenScenariosDir = "../app/src/test/resources/golden/scenarios"

func useGoldenGeoAssets(t *testing.T) bool {
	t.Helper()
	geoip, geosite := os.Getenv("NEKO_TEST_GEOIP_DB"), os.Getenv("NEKO_TEST_GEOSITE_DB")
	if geoip == "" || geosite == "" {
		return false
	}
	dir := t.TempDir()
	for name, source := range map[string]string{geoipDat: geoip, geositeDat: geosite} {
		absolute, err := filepath.Abs(source)
		if err != nil {
			t.Fatal(err)
		}
		if err := os.Symlink(absolute, filepath.Join(dir, name)); err != nil {
			t.Fatal(err)
		}
	}
	oldAssetsPath := externalAssetsDir()
	externalAssetsPath.Store(dir)
	t.Cleanup(func() {
		externalAssetsPath.Store(oldAssetsPath)
		resetGeoCache(&geoipCache)
		resetGeoCache(&geositeCache)
	})
	return true
}

// 关掉缓存里打开的数据库并清空，后面的测试按自己的资产目录重新打开
func resetGeoCache[T any](cache *geoCache[T]) {
	cache.Lock()
	defer cache.Unlock()
	if cache.state.closer != nil {
		cache.state.closer.Close()
	}
	cache.state = geoState[T]{}
}

func TestGoldenConfigsInitialize(t *testing.T) {
	files, err := filepath.Glob(filepath.Join(goldenScenariosDir, "*", "*", "sing-box.json"))
	if err != nil {
		t.Fatal(err)
	}
	sort.Strings(files)
	// 基线有 368 个场景，运行与测速里出配置的各约三百份：数目骤减说明路径或基线布局变了，测试在空转
	if len(files) < 500 {
		t.Fatalf("only %d golden sing-box.json files under %s", len(files), goldenScenariosDir)
	}
	withGeo := useGoldenGeoAssets(t)
	for _, file := range files {
		mode := filepath.Base(filepath.Dir(file))
		scenario := filepath.Base(filepath.Dir(filepath.Dir(file)))
		t.Run(scenario+"/"+mode, func(t *testing.T) {
			config, err := os.ReadFile(file)
			if err != nil {
				t.Fatal(err)
			}
			if !withGeo && (strings.Contains(string(config), `"geoip:`) || strings.Contains(string(config), `"geosite:`)) {
				t.Skip("geo rule-set needs NEKO_TEST_GEOIP_DB and NEKO_TEST_GEOSITE_DB")
			}
			instance, err := NewSingBoxInstance(string(config), nil)
			if err != nil {
				t.Fatalf("sing-box rejects the %s config: %v", mode, err)
			}
			if err := instance.Close(); err != nil {
				t.Fatalf("close: %v", err)
			}
		})
	}
}
