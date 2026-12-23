package main

import (
	"time"

	"golang.org/x/sys/unix"
)

// Same clock as Android SystemClock.elapsedRealtime(), including deep sleep.
func takeElapsed() time.Duration {
	var ts unix.Timespec
	if unix.ClockGettime(unix.CLOCK_BOOTTIME, &ts) != nil {
		return -1
	}
	return time.Duration(ts.Nano())
}
