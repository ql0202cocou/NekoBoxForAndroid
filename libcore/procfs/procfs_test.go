package procfs

import (
	"net/netip"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"

	N "github.com/sagernet/sing/common/network"
)

// 内核 /proc/net/tcp 的表头（init 只读这一张）；数据行把 tx/rx 队列、tr/tm->when 各合成一列。
const tableHeader = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode"

func useKernelLayout(t *testing.T) {
	t.Helper()
	saved := [4]int{netIndexOfLocal, netIndexOfRemote, netIndexOfUid, netIndexOfInode}
	netIndexOfLocal, netIndexOfRemote, netIndexOfUid, netIndexOfInode = -1, -1, -1, -1
	parseHeader(tableHeader)
	t.Cleanup(func() {
		netIndexOfLocal, netIndexOfRemote, netIndexOfUid, netIndexOfInode = saved[0], saved[1], saved[2], saved[3]
	})
	if netIndexOfLocal != 1 || netIndexOfRemote != 2 || netIndexOfUid != 7 || netIndexOfInode != 9 {
		t.Fatalf("表头解析结果 local=%d remote=%d uid=%d inode=%d", netIndexOfLocal, netIndexOfRemote, netIndexOfUid, netIndexOfInode)
	}
}

type row struct {
	local, remote netip.AddrPort
	uid, inode    string
}

func writeTables(t *testing.T, tables map[string][]row) string {
	t.Helper()
	dir := t.TempDir() + string(filepath.Separator)
	for name, rows := range tables {
		var b strings.Builder
		b.WriteString(tableHeader + "\n")
		for i, r := range rows {
			b.WriteString("   ")
			b.WriteString(strings.Join([]string{
				strconv.Itoa(i) + ":",
				strings.ToUpper(formatSocketAddress(r.local)),
				strings.ToUpper(formatSocketAddress(r.remote)),
				"01", "00000000:00000000", "00:00000000", "00000000",
				r.uid, "0", r.inode, "1 0000000000000000 20 4 30 10 -1",
			}, " "))
			b.WriteString("\n")
		}
		if err := os.WriteFile(dir+name, []byte(b.String()), 0o600); err != nil {
			t.Fatal(err)
		}
	}
	return dir
}

func ap(s string) netip.AddrPort { return netip.MustParseAddrPort(s) }

func mapped(s string) netip.AddrPort {
	a := ap(s)
	return netip.AddrPortFrom(netip.AddrFrom16(a.Addr().As16()), a.Port())
}

func TestIPv4ConnectionOfDualStackSocketFoundInIPv6Table(t *testing.T) {
	useKernelLayout(t)
	dir := writeTables(t, map[string][]row{
		"tcp":  {},
		"tcp6": {{mapped("10.0.0.2:40000"), mapped("1.1.1.1:443"), "10123", "555"}},
	})
	if uid := resolveSocket(dir, N.NetworkTCP, ap("10.0.0.2:40000"), ap("1.1.1.1:443")); uid != 10123 {
		t.Fatalf("uid = %d", uid)
	}
	// 调用方给的是 ::ffff: 形式也一样
	if uid := resolveSocket(dir, N.NetworkTCP, mapped("10.0.0.2:40000"), mapped("1.1.1.1:443")); uid != 10123 {
		t.Fatalf("mapped uid = %d", uid)
	}
}

func TestIPv4TablePreferredOverIPv6Table(t *testing.T) {
	useKernelLayout(t)
	dir := writeTables(t, map[string][]row{
		"tcp":  {{ap("10.0.0.2:40000"), ap("1.1.1.1:443"), "10001", "1"}},
		"tcp6": {{mapped("10.0.0.2:40000"), mapped("1.1.1.1:443"), "10002", "2"}},
	})
	if uid := resolveSocket(dir, N.NetworkTCP, mapped("10.0.0.2:40000"), ap("1.1.1.1:443")); uid != 10001 {
		t.Fatalf("uid = %d", uid)
	}
}

func TestDetachedRowsAreSkipped(t *testing.T) {
	useKernelLayout(t)
	dir := writeTables(t, map[string][]row{
		"tcp": {
			{ap("10.0.0.2:40000"), ap("1.1.1.1:443"), "0", "0"},
			{ap("10.0.0.2:40000"), ap("1.1.1.1:443"), "10123", "77"},
		},
	})
	if uid := resolveSocket(dir, N.NetworkTCP, ap("10.0.0.2:40000"), ap("1.1.1.1:443")); uid != 10123 {
		t.Fatalf("uid = %d", uid)
	}
	only := writeTables(t, map[string][]row{
		"tcp":  {{ap("10.0.0.2:40000"), ap("1.1.1.1:443"), "0", "0"}},
		"tcp6": {},
	})
	if uid := resolveSocket(only, N.NetworkTCP, ap("10.0.0.2:40000"), ap("1.1.1.1:443")); uid != -1 {
		t.Fatalf("只有 TIME_WAIT 行时 uid = %d", uid)
	}
}

func TestTCPRemoteAddressSelectsTheRow(t *testing.T) {
	useKernelLayout(t)
	dir := writeTables(t, map[string][]row{
		"tcp": {
			{ap("10.0.0.2:8080"), ap("10.0.0.9:50000"), "10001", "1"},
			{ap("10.0.0.2:8080"), ap("10.0.0.8:50001"), "10002", "2"},
		},
		"tcp6": {},
	})
	if uid := resolveSocket(dir, N.NetworkTCP, ap("10.0.0.2:8080"), ap("10.0.0.8:50001")); uid != 10002 {
		t.Fatalf("uid = %d", uid)
	}
	// 目的地址无效时只按源地址匹配，取第一行
	if uid := resolveSocket(dir, N.NetworkTCP, ap("10.0.0.2:8080"), netip.AddrPort{}); uid != 10001 {
		t.Fatalf("无目的地址 uid = %d", uid)
	}
	// TCP 远端对不上不退而求其次
	if uid := resolveSocket(dir, N.NetworkTCP, ap("10.0.0.2:8080"), ap("10.0.0.7:1")); uid != -1 {
		t.Fatalf("远端不符 uid = %d", uid)
	}
}

func TestUDPWildcardBoundSocket(t *testing.T) {
	useKernelLayout(t)
	dir := writeTables(t, map[string][]row{
		"udp":  {{ap("0.0.0.0:5353"), ap("0.0.0.0:0"), "10001", "1"}},
		"udp6": {},
	})
	if uid := resolveSocket(dir, N.NetworkUDP, ap("10.0.0.2:5353"), ap("8.8.8.8:53")); uid != 10001 {
		t.Fatalf("IPv4 通配 uid = %d", uid)
	}
	dual := writeTables(t, map[string][]row{
		"udp": {},
		"udp6": {
			{ap("[::]:6000"), ap("[::]:0"), "10002", "2"},
			{mapped("10.0.0.2:6000"), ap("[::]:0"), "10003", "3"},
		},
	})
	// 只对上本地地址（2）优先于通配（1）
	if uid := resolveSocket(dual, N.NetworkUDP, ap("10.0.0.2:6000"), ap("8.8.8.8:53")); uid != 10003 {
		t.Fatalf("双栈 uid = %d", uid)
	}
}

func TestMissingHeaderColumnsReturnNotFound(t *testing.T) {
	saved := netIndexOfInode
	netIndexOfInode = -1
	t.Cleanup(func() { netIndexOfInode = saved })
	if uid := ResolveSocketByProcSearch(N.NetworkTCP, ap("10.0.0.2:1"), netip.AddrPort{}); uid != -1 {
		t.Fatalf("uid = %d", uid)
	}
}
