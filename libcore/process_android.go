package libcore

import (
	"libcore/device"
	"log"
	"syscall"

	"golang.org/x/sys/unix"
)

// KillProcessByProcFD 由 Android 12 以上调用。fd 是调用方核实进程身份时持有的 /proc/PID 目录。
// 进程退出后此句柄失效，即使内核已复用原 PID 也不会把信号送给其它进程。
// panic 时返回 ENOSYS：调用方据此停用这条路径、改为核实后按 PID 发信号，残留进程仍能回收；
// 返回 0 会被当成已经杀掉。
func KillProcessByProcFD(fd int32) (errno int32) {
	defer device.DeferPanicToError("KillProcessByProcFD", func(err error) {
		log.Println(err)
		errno = int32(unix.ENOSYS)
	})
	if err := unix.PidfdSendSignal(int(fd), unix.SIGKILL, nil, 0); err != nil {
		return int32(err.(syscall.Errno))
	}
	return 0
}
