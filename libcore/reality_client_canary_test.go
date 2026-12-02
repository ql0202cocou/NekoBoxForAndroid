package libcore

import (
	"os"
	"strings"
	"testing"
)

// 金丝雀：sing-box 的 REALITY 客户端固定自报版本 1.8.2（1.14.5 起；此前为 1.8.1），
// ClientHello 按指纹模板原样发送 X25519MLKEM768（1.14.5 起不再去掉）。Xray 服务端设了高于
// 1.8.2 的 minClientVer，或指纹模板不带 X25519MLKEM768 而服务端是 v26.9.8 起的版本时，
// 会表现为 "reality verification failed"。应用里的提示与 NEKO.md 的
// "Accepted upstream behavior" 都建立在这些事实上。升级 sing-box 后若这些
// 内容变了，本测试先红，提醒回头核对。
const realityClientFile = "sing-box/common/tls/reality_client.go"

// 1.14.7 起报错文本定义在这里（errRealityVerificationFailed），reality_client.go 只返回这个变量
const tlsClientFile = "sing-box/common/tls/client.go"

func readSource(t *testing.T, path string) string {
	t.Helper()
	data, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("读不到 %s: %v", path, err)
	}
	return string(data)
}

func readRealityClient(t *testing.T) string {
	t.Helper()
	return readSource(t, realityClientFile)
}

// 压缩空白，使断言不受缩进与换行影响。
func squashSpaces(s string) string {
	return strings.Join(strings.Fields(s), " ")
}

func realityCanaryHint() string {
	return "sing-box 的 REALITY 客户端实现变了：请核对 " + realityClientFile + " 与 " + tlsClientFile +
		" 的自报版本、X25519MLKEM768 处理与报错文本，对照新版 Xray 服务端对 ClientHello 的要求（key share、默认 minClientVer），" +
		"并更新 libcore/sing-box/NEKO.md 的「Accepted upstream behavior」条目与应用里的 REALITY 失败提示"
}

func TestRealityClientErrorText(t *testing.T) {
	if !strings.Contains(squashSpaces(readSource(t, tlsClientFile)), `errRealityVerificationFailed = E.New("reality verification failed")`) {
		t.Fatalf("握手失败的报错文本变了（应用按这句话附加提示）。%s", realityCanaryHint())
	}
	if !strings.Contains(squashSpaces(readRealityClient(t)), "return nil, errRealityVerificationFailed") {
		t.Fatalf("验证失败不再返回 errRealityVerificationFailed。%s", realityCanaryHint())
	}
}

func TestRealityClientFixedVersionBytes(t *testing.T) {
	src := squashSpaces(readRealityClient(t))
	for _, want := range []string{
		"hello.SessionId[0] = 1",
		"hello.SessionId[1] = 8",
		"hello.SessionId[2] = 2",
	} {
		if !strings.Contains(src, want) {
			t.Fatalf("固定自报版本 1.8.2 的写法变了，缺少 %q。%s", want, realityCanaryHint())
		}
	}
}

// 1.14.4 及以前这里按 utls.X25519MLKEM768 过滤支持组与 key share；再出现对它的特殊处理就要复核
func TestRealityClientKeepsFingerprintKeyShares(t *testing.T) {
	src := readRealityClient(t)
	for _, unwanted := range []string{"X25519MLKEM768", "SupportedCurvesExtension", "KeyShareExtension"} {
		if strings.Contains(src, unwanted) {
			t.Fatalf("REALITY 客户端又开始改写指纹模板的支持组或 key share（出现 %q）。%s", unwanted, realityCanaryHint())
		}
	}
}
