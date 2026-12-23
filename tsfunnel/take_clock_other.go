//go:build !android

package main

import "time"

// Local development and bridge tests do not run on an Android device.
func takeElapsed() time.Duration { return time.Duration(time.Now().UnixNano()) }
