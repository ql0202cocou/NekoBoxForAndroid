// Package procfs 通过 /proc/net/{tcp,tcp6,udp,udp6} 查找 socket 所属 UID。
//
// 取自 sing-box 的 experimental/libbox/internal/procfs，查找逻辑与 v1.14.7 同步（IPv4 查不到时
// 退到 IPv6 表、按匹配程度排序、跳过已脱离进程的行）。以下是本地分叉，不要整体照搬上游：
//  1. 上游的两个 init()（字节序检测与表头解析）合并为一个，表头解析抽成 parseHeader 供测试。
//  2. init() 失败时记日志：上游静默返回，索引保持 -1，调用方无法区分「没找到」。
//  3. 某行 uid 解析失败时跳过该行继续找（与上游当前做法相同，保留以防回退）。
//  4. 源 / 目的地址在包内先 Unmap() 归一化（上游由调用方做）：IPv4 socket 的连接记录在
//     /proc/net/tcp，双栈 socket 的 IPv4 连接以 ::ffff: 形式记录在 tcp6，先查前者再退到后者。
//  5. 表所在目录可替换，只供测试使用。
package procfs

import (
	"bufio"
	"encoding/binary"
	"encoding/hex"
	"log"
	"net"
	"net/netip"
	"os"
	"slices"
	"strconv"
	"strings"
	"unsafe"

	N "github.com/sagernet/sing/common/network"
)

var (
	netIndexOfLocal  = -1
	netIndexOfRemote = -1
	netIndexOfUid    = -1
	netIndexOfInode  = -1
	nativeEndian     binary.ByteOrder
)

func init() {
	var x uint32 = 0x01020304
	if *(*byte)(unsafe.Pointer(&x)) == 0x01 {
		nativeEndian = binary.BigEndian
	} else {
		nativeEndian = binary.LittleEndian
	}

	// Column indexes are learned once from the tcp header and then applied to
	// tcp6/udp/udp6 in ResolveSocketByProcSearch, assuming all four files share
	// the same column layout (holds on Linux: they are emitted by the same
	// kernel seq_file code).
	file, err := os.Open("/proc/net/tcp")
	if err != nil {
		// Without the header parse below, ResolveSocketByProcSearch always
		// returns -1, indistinguishable from a real "not found" at the caller.
		log.Println("procfs: open /proc/net/tcp failed:", err)
		return
	}

	defer file.Close()

	reader := bufio.NewReader(file)

	header, _, err := reader.ReadLine()
	if err != nil {
		log.Println("procfs: read /proc/net/tcp header failed:", err)
		return
	}

	parseHeader(string(header))
}

// parseHeader 从 /proc/net/tcp 表头学列号：表头的 tx_queue / rx_queue、tr / tm->when 在数据行里各合成一列。
func parseHeader(header string) {
	columns := strings.Fields(header)

	var txQueue, rxQueue, tr, tmWhen bool

	for idx, col := range columns {
		offset := 0

		if txQueue && rxQueue {
			offset--
		}

		if tr && tmWhen {
			offset--
		}

		switch col {
		case "tx_queue":
			txQueue = true
		case "rx_queue":
			rxQueue = true
		case "tr":
			tr = true
		case "tm->when":
			tmWhen = true
		case "local_address":
			netIndexOfLocal = idx + offset
		case "rem_address":
			netIndexOfRemote = idx + offset
		case "uid":
			netIndexOfUid = idx + offset
		case "inode":
			netIndexOfInode = idx + offset
		}
	}
}

func ResolveSocketByProcSearch(network string, source netip.AddrPort, destination netip.AddrPort) int32 {
	if netIndexOfLocal < 0 || netIndexOfRemote < 0 || netIndexOfUid < 0 || netIndexOfInode < 0 {
		return -1
	}
	return resolveSocket("/proc/net/", network, source, destination)
}

// resolveSocket 在 dir 下的 network / network6 两张表里查找，dir 只为测试可替换。
func resolveSocket(dir string, network string, source netip.AddrPort, destination netip.AddrPort) int32 {
	// IPv4-mapped 地址先归一化成 IPv4，见文件头分叉记录 4
	source = netip.AddrPortFrom(source.Addr().Unmap(), source.Port())
	if destination.IsValid() {
		destination = netip.AddrPortFrom(destination.Addr().Unmap(), destination.Port())
	}
	path := dir + network
	if source.Addr().Is4() {
		uid := searchSocketTable(path, network, source, destination)
		if uid != -1 {
			return uid
		}
		// Android 的 java.net socket 都是双栈 AF_INET6，它们的 IPv4 连接只以 ::ffff: 形式出现在 IPv6 表里
		source = netip.AddrPortFrom(netip.AddrFrom16(source.Addr().As16()), source.Port())
		if destination.Addr().Is4() {
			destination = netip.AddrPortFrom(netip.AddrFrom16(destination.Addr().As16()), destination.Port())
		}
	}
	return searchSocketTable(path+"6", network, source, destination)
}

// searchSocketTable 按匹配程度取最佳行：本地与远端地址都对上（3）立即返回；UDP 另认只对上本地地址（2）
// 和绑定在通配地址的同端口 socket（1）。uid 与 inode 都为 0 的行（TIME_WAIT 等已脱离进程的连接）跳过。
func searchSocketTable(path string, network string, source netip.AddrPort, destination netip.AddrPort) int32 {
	file, err := os.Open(path)
	if err != nil {
		return -1
	}
	defer file.Close()
	local := formatSocketAddress(source)
	var remote string
	if destination.IsValid() {
		remote = formatSocketAddress(destination)
	}
	var unspecifiedAddresses []string
	if network == N.NetworkUDP {
		if source.Addr().Is4() {
			unspecifiedAddresses = append(unspecifiedAddresses, formatSocketAddress(netip.AddrPortFrom(netip.IPv4Unspecified(), source.Port())))
		} else {
			unspecifiedAddresses = append(unspecifiedAddresses, formatSocketAddress(netip.AddrPortFrom(netip.IPv6Unspecified(), source.Port())))
			if source.Addr().Is4In6() {
				unspecifiedAddresses = append(unspecifiedAddresses, formatSocketAddress(netip.AddrPortFrom(netip.AddrFrom16(netip.IPv4Unspecified().As16()), source.Port())))
			}
		}
	}
	minFields := max(netIndexOfLocal, netIndexOfRemote, netIndexOfUid, netIndexOfInode) + 1
	var (
		bestRank int
		bestUID  int32 = -1
	)
	reader := bufio.NewReader(file)
	for {
		row, _, err := reader.ReadLine()
		if err != nil {
			return bestUID
		}
		fields := strings.Fields(string(row))
		if len(fields) < minFields || fields[netIndexOfInode] == "0" && fields[netIndexOfUid] == "0" {
			continue
		}
		localAddress := fields[netIndexOfLocal]
		var rank int
		switch {
		case strings.EqualFold(localAddress, local) && (remote == "" || strings.EqualFold(fields[netIndexOfRemote], remote)):
			rank = 3
		case network != N.NetworkUDP:
			continue
		case strings.EqualFold(localAddress, local):
			rank = 2
		case slices.ContainsFunc(unspecifiedAddresses, func(address string) bool { return strings.EqualFold(localAddress, address) }):
			rank = 1
		default:
			continue
		}
		if rank <= bestRank {
			continue
		}
		// 见文件头分叉记录 3
		uid, err := strconv.Atoi(fields[netIndexOfUid])
		if err != nil {
			continue
		}
		if rank == 3 {
			return int32(uid)
		}
		bestRank = rank
		bestUID = int32(uid)
	}
}

func formatSocketAddress(address netip.AddrPort) string {
	var portBytes [2]byte
	binary.BigEndian.PutUint16(portBytes[:], address.Port())
	return hex.EncodeToString(nativeEndianIP(address.Addr().AsSlice())) + ":" + hex.EncodeToString(portBytes[:])
}

func nativeEndianIP(ip net.IP) []byte {
	result := make([]byte, len(ip))

	for i := 0; i < len(ip); i += 4 {
		value := binary.BigEndian.Uint32(ip[i:])

		nativeEndian.PutUint32(result[i:], value)
	}

	return result
}
