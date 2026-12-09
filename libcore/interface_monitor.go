package libcore

import (
	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/control"
	"github.com/sagernet/sing/common/x/list"
)

// interfaceMonitorStub is a no-op tun.DefaultInterfaceMonitor: the default
// network is tracked on the Kotlin side by DefaultNetworkListener (a
// ConnectivityManager callback, see utils/DefaultNetworkListener.kt), which
// reacts to changes by resetting connections. sing-box gets no interface
// information here and must not start its own monitor, so DefaultInterface
// stays nil and callbacks are dropped.
type interfaceMonitorStub struct{}

func (s *interfaceMonitorStub) Start() error {
	return nil
}

func (s *interfaceMonitorStub) Close() error {
	return nil
}

func (s *interfaceMonitorStub) DefaultInterface() *control.Interface {
	return nil
}

// NoDefaultInterface 告诉 sing-box 的 NetworkManager 这个监视器从不报告默认接口（见 sing-box/NEKO.md）：
// 它据此不在每次启动时暂停网络、记一条 missing default interface 的错误
func (s *interfaceMonitorStub) NoDefaultInterface() bool {
	return true
}

func (s *interfaceMonitorStub) OverrideAndroidVPN() bool {
	return false
}

func (s *interfaceMonitorStub) AndroidVPNEnabled() bool {
	return false
}

func (s *interfaceMonitorStub) RegisterCallback(callback tun.DefaultInterfaceUpdateCallback) *list.Element[tun.DefaultInterfaceUpdateCallback] {
	return nil
}

func (s *interfaceMonitorStub) UnregisterCallback(element *list.Element[tun.DefaultInterfaceUpdateCallback]) {
}

func (s *interfaceMonitorStub) RegisterMyInterface(interfaceName string) {
}

func (s *interfaceMonitorStub) MyInterfaces() []string {
	return nil
}
