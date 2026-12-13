//go:build windows

package main

// The Windows desktop backend, pure Go over Win32 syscalls (no cgo, so the
// exe cross-compiles from anywhere). Coordinates are primary-display pixels;
// the process is made DPI-aware at startup so they match the screenshot.

import (
	"bytes"
	"encoding/base64"
	"fmt"
	"image"
	"image/jpeg"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"
	"unicode/utf16"
	"unsafe"
)

const platformOSName = "windows"

var (
	user32   = syscall.NewLazyDLL("user32.dll")
	gdi32    = syscall.NewLazyDLL("gdi32.dll")
	kernel32 = syscall.NewLazyDLL("kernel32.dll")
	shell32  = syscall.NewLazyDLL("shell32.dll")
	ntdll    = syscall.NewLazyDLL("ntdll.dll")

	procGetForegroundWindow    = user32.NewProc("GetForegroundWindow")
	procGetWindowTextW         = user32.NewProc("GetWindowTextW")
	procGetWindowThreadPID     = user32.NewProc("GetWindowThreadProcessId")
	procGetWindowRect          = user32.NewProc("GetWindowRect")
	procEnumWindows            = user32.NewProc("EnumWindows")
	procIsWindowVisible        = user32.NewProc("IsWindowVisible")
	procGetSystemMetrics       = user32.NewProc("GetSystemMetrics")
	procGetCursorPos           = user32.NewProc("GetCursorPos")
	procSetCursorPos           = user32.NewProc("SetCursorPos")
	procSendInput              = user32.NewProc("SendInput")
	procGetDC                  = user32.NewProc("GetDC")
	procReleaseDC              = user32.NewProc("ReleaseDC")
	procOpenInputDesktop       = user32.NewProc("OpenInputDesktop")
	procCloseDesktop           = user32.NewProc("CloseDesktop")
	procGetUserObjectInfoW     = user32.NewProc("GetUserObjectInformationW")
	procSetProcessDpiAwareCtx  = user32.NewProc("SetProcessDpiAwarenessContext")
	procSetProcessDPIAware     = user32.NewProc("SetProcessDPIAware")
	procCreateCompatibleDC     = gdi32.NewProc("CreateCompatibleDC")
	procCreateCompatibleBitmap = gdi32.NewProc("CreateCompatibleBitmap")
	procSelectObject           = gdi32.NewProc("SelectObject")
	procBitBlt                 = gdi32.NewProc("BitBlt")
	procGetDIBits              = gdi32.NewProc("GetDIBits")
	procDeleteObject           = gdi32.NewProc("DeleteObject")
	procDeleteDC               = gdi32.NewProc("DeleteDC")
	procOpenProcess            = kernel32.NewProc("OpenProcess")
	procCloseHandle            = kernel32.NewProc("CloseHandle")
	procQueryFullProcessImage  = kernel32.NewProc("QueryFullProcessImageNameW")
	procSetConsoleTitleW       = kernel32.NewProc("SetConsoleTitleW")
	procShellExecuteW          = shell32.NewProc("ShellExecuteW")
	procRtlGetVersion          = ntdll.NewProc("RtlGetVersion")
)

func init() {
	// Per-monitor-v2 DPI awareness: without it Windows virtualizes
	// coordinates and the screenshot would not match click pixels on a
	// scaled display. -4 is DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2.
	if r, _, _ := procSetProcessDpiAwareCtx.Call(^uintptr(3)); r == 0 {
		_, _, _ = procSetProcessDPIAware.Call()
	}
}

func platformSetConsoleTitle(title string) {
	p, err := syscall.UTF16PtrFromString(title)
	if err == nil {
		_, _, _ = procSetConsoleTitleW.Call(uintptr(unsafe.Pointer(p)))
	}
}

type point struct{ X, Y int32 }
type rect struct{ Left, Top, Right, Bottom int32 }

func screenSize() (int, int) {
	w, _, _ := procGetSystemMetrics.Call(0) // SM_CXSCREEN
	h, _, _ := procGetSystemMetrics.Call(1) // SM_CYSCREEN
	return int(w), int(h)
}

func processName(pid int, cache map[int]string) string {
	if pid <= 0 {
		return ""
	}
	if cache != nil {
		if name, ok := cache[pid]; ok {
			return name
		}
	}
	name := ""
	// PROCESS_QUERY_LIMITED_INFORMATION
	h, _, _ := procOpenProcess.Call(0x1000, 0, uintptr(pid))
	if h != 0 {
		buf := make([]uint16, 1024)
		size := uint32(len(buf))
		r, _, _ := procQueryFullProcessImage.Call(h, 0,
			uintptr(unsafe.Pointer(&buf[0])), uintptr(unsafe.Pointer(&size)))
		if r != 0 && size > 0 {
			name = filepath.Base(syscall.UTF16ToString(buf[:size]))
		}
		_, _, _ = procCloseHandle.Call(h)
	}
	if cache != nil {
		cache[pid] = name
	}
	return name
}

func windowInfoFor(hwnd uintptr, cache map[int]string) windowInfo {
	buf := make([]uint16, 512)
	n, _, _ := procGetWindowTextW.Call(hwnd, uintptr(unsafe.Pointer(&buf[0])), uintptr(len(buf)))
	title := ""
	if n > 0 {
		title = syscall.UTF16ToString(buf[:n])
	}
	var pid uint32
	_, _, _ = procGetWindowThreadPID.Call(hwnd, uintptr(unsafe.Pointer(&pid)))
	var rc rect
	_, _, _ = procGetWindowRect.Call(hwnd, uintptr(unsafe.Pointer(&rc)))
	return windowInfo{
		Title:   title,
		Process: processName(int(pid), cache),
		PID:     int(pid),
		Bounds:  [4]int{int(rc.Left), int(rc.Top), int(rc.Right), int(rc.Bottom)},
	}
}

func foregroundWindow(cache map[int]string) *windowInfo {
	hwnd, _, _ := procGetForegroundWindow.Call()
	if hwnd == 0 {
		return nil
	}
	w := windowInfoFor(hwnd, cache)
	w.Foreground = true
	return &w
}

// isLocked reports whether the input desktop is not the user's Default
// desktop (lock screen, sign-in, UAC secure desktop). WinPod cannot drive
// any of those, and must not try.
func isLocked() bool {
	// DESKTOP_SWITCHDESKTOP
	h, _, _ := procOpenInputDesktop.Call(0, 0, 0x0100)
	if h == 0 {
		return true
	}
	defer procCloseDesktop.Call(h)
	buf := make([]uint16, 256)
	var needed uint32
	// UOI_NAME = 2
	r, _, _ := procGetUserObjectInfoW.Call(h, 2,
		uintptr(unsafe.Pointer(&buf[0])), uintptr(len(buf)*2),
		uintptr(unsafe.Pointer(&needed)))
	if r == 0 {
		return true
	}
	return !strings.EqualFold(syscall.UTF16ToString(buf), "Default")
}

func windowsVersion() string {
	// OSVERSIONINFOEXW: size, major, minor, build, platform, csd[128], ...
	var info [284]byte
	*(*uint32)(unsafe.Pointer(&info[0])) = 284
	r, _, _ := procRtlGetVersion.Call(uintptr(unsafe.Pointer(&info[0])))
	if r != 0 {
		return "Windows"
	}
	major := *(*uint32)(unsafe.Pointer(&info[4]))
	minor := *(*uint32)(unsafe.Pointer(&info[8]))
	build := *(*uint32)(unsafe.Pointer(&info[12]))
	name := "Windows"
	if major == 10 && build >= 22000 {
		name = "Windows 11"
	} else if major == 10 {
		name = "Windows 10"
	}
	return fmt.Sprintf("%s %d.%d.%d", name, major, minor, build)
}

func platformStatus() pcInfo {
	host, _ := os.Hostname()
	w, h := screenSize()
	var cur point
	_, _, _ = procGetCursorPos.Call(uintptr(unsafe.Pointer(&cur)))
	return pcInfo{
		Hostname:   host,
		OSVersion:  windowsVersion(),
		ScreenW:    w,
		ScreenH:    h,
		Locked:     isLocked(),
		CursorX:    int(cur.X),
		CursorY:    int(cur.Y),
		Foreground: foregroundWindow(nil),
	}
}

var (
	enumMu      sync.Mutex
	enumWindows []windowInfo
	enumCache   map[int]string
	enumFG      uintptr
)

var enumCallback = syscall.NewCallback(func(hwnd, _ uintptr) uintptr {
	vis, _, _ := procIsWindowVisible.Call(hwnd)
	if vis == 0 {
		return 1
	}
	w := windowInfoFor(hwnd, enumCache)
	if strings.TrimSpace(w.Title) == "" {
		return 1
	}
	w.Foreground = hwnd == enumFG
	enumWindows = append(enumWindows, w)
	return 1
})

func platformListWindows() []windowInfo {
	enumMu.Lock()
	defer enumMu.Unlock()
	enumWindows = nil
	enumCache = make(map[int]string)
	enumFG, _, _ = procGetForegroundWindow.Call()
	_, _, _ = procEnumWindows.Call(enumCallback, 0)
	out := enumWindows
	enumWindows = nil
	enumCache = nil
	return out
}

// ---- input -----------------------------------------------------------------

// input is one Win32 INPUT record (40 bytes on amd64). Fields are written at
// their documented offsets rather than mirroring the union in Go.
type input [40]byte

func mouseInput(flags uint32, data int32) input {
	var in input
	*(*uint32)(unsafe.Pointer(&in[0])) = 0 // INPUT_MOUSE
	*(*int32)(unsafe.Pointer(&in[16])) = data
	*(*uint32)(unsafe.Pointer(&in[20])) = flags
	return in
}

func keyInput(vk, scan uint16, flags uint32) input {
	var in input
	*(*uint32)(unsafe.Pointer(&in[0])) = 1 // INPUT_KEYBOARD
	*(*uint16)(unsafe.Pointer(&in[8])) = vk
	*(*uint16)(unsafe.Pointer(&in[10])) = scan
	*(*uint32)(unsafe.Pointer(&in[12])) = flags
	return in
}

func sendInputs(inputs []input) error {
	if len(inputs) == 0 {
		return nil
	}
	r, _, errno := procSendInput.Call(uintptr(len(inputs)),
		uintptr(unsafe.Pointer(&inputs[0])), uintptr(unsafe.Sizeof(inputs[0])))
	if int(r) != len(inputs) {
		return &backendError{outcomeUnknown, "input_failed",
			fmt.Sprintf("SendInput delivered %d of %d inputs: %v", r, len(inputs), errno)}
	}
	return nil
}

const (
	mouseLeftDown   = 0x0002
	mouseLeftUp     = 0x0004
	mouseRightDown  = 0x0008
	mouseRightUp    = 0x0010
	mouseMiddleDown = 0x0020
	mouseMiddleUp   = 0x0040
	mouseWheel      = 0x0800
	mouseHWheel     = 0x1000

	keyUpFlag     = 0x0002
	keyUnicode    = 0x0004
	keyExtended   = 0x0001
	vkReturn      = 0x0D
	vkTab         = 0x09
	wheelDeltaOne = 120
)

func platformClick(x, y int, button string, double bool) error {
	var down, up uint32
	switch button {
	case "left":
		down, up = mouseLeftDown, mouseLeftUp
	case "right":
		down, up = mouseRightDown, mouseRightUp
	case "middle":
		down, up = mouseMiddleDown, mouseMiddleUp
	default:
		return notSent("invalid_argument", "button must be left, right or middle")
	}
	if r, _, errno := procSetCursorPos.Call(uintptr(int32(x)), uintptr(int32(y))); r == 0 {
		return notSent("input_failed", "SetCursorPos(%d,%d) failed: %v", x, y, errno)
	}
	time.Sleep(30 * time.Millisecond)
	clicks := 1
	if double {
		clicks = 2
	}
	for i := 0; i < clicks; i++ {
		if err := sendInputs([]input{mouseInput(down, 0), mouseInput(up, 0)}); err != nil {
			return err
		}
		if i+1 < clicks {
			time.Sleep(80 * time.Millisecond)
		}
	}
	return nil
}

func platformScroll(x, y, delta int, horizontal bool) error {
	if x >= 0 && y >= 0 {
		_, _, _ = procSetCursorPos.Call(uintptr(int32(x)), uintptr(int32(y)))
		time.Sleep(30 * time.Millisecond)
	}
	flags := uint32(mouseWheel)
	if horizontal {
		flags = mouseHWheel
	}
	return sendInputs([]input{mouseInput(flags, int32(delta*wheelDeltaOne))})
}

// platformType sends text as Unicode key events, which works for any layout
// and any script. Newlines become Enter and tabs become Tab, since a literal
// control character is not what a text field expects.
func platformType(text string) error {
	var inputs []input
	for _, r := range text {
		switch r {
		case '\r':
			continue
		case '\n':
			inputs = append(inputs, keyInput(vkReturn, 0, 0), keyInput(vkReturn, 0, keyUpFlag))
		case '\t':
			inputs = append(inputs, keyInput(vkTab, 0, 0), keyInput(vkTab, 0, keyUpFlag))
		default:
			for _, unit := range utf16.Encode([]rune{r}) {
				inputs = append(inputs,
					keyInput(0, unit, keyUnicode),
					keyInput(0, unit, keyUnicode|keyUpFlag))
			}
		}
	}
	// SendInput in chunks so a long paste does not build one huge array.
	for len(inputs) > 0 {
		n := min(len(inputs), 512)
		if err := sendInputs(inputs[:n]); err != nil {
			return err
		}
		inputs = inputs[n:]
	}
	return nil
}

var vkNames = map[string]uint16{
	"esc": 0x1B, "escape": 0x1B, "enter": 0x0D, "return": 0x0D,
	"tab": 0x09, "space": 0x20, "backspace": 0x08, "delete": 0x2E,
	"del": 0x2E, "insert": 0x2D, "ins": 0x2D, "home": 0x24, "end": 0x23,
	"pageup": 0x21, "pgup": 0x21, "pagedown": 0x22, "pgdn": 0x22,
	"up": 0x26, "down": 0x28, "left": 0x25, "right": 0x27,
	"win": 0x5B, "lwin": 0x5B, "rwin": 0x5C, "ctrl": 0x11, "control": 0x11,
	"shift": 0x10, "alt": 0x12, "capslock": 0x14, "numlock": 0x90,
	"printscreen": 0x2C, "pause": 0x13, "menu": 0x5D, "apps": 0x5D,
	"minus": 0xBD, "plus": 0xBB, "equals": 0xBB,
	"f1": 0x70, "f2": 0x71, "f3": 0x72, "f4": 0x73, "f5": 0x74, "f6": 0x75,
	"f7": 0x76, "f8": 0x77, "f9": 0x78, "f10": 0x79, "f11": 0x7A, "f12": 0x7B,
}

var vkExtended = map[uint16]bool{
	0x2E: true, 0x2D: true, 0x24: true, 0x23: true, 0x21: true, 0x22: true,
	0x26: true, 0x28: true, 0x25: true, 0x27: true, 0x5C: true, 0x5D: true,
}

func vkFor(name string) (uint16, bool) {
	if vk, ok := vkNames[name]; ok {
		return vk, true
	}
	if len(name) == 1 {
		c := name[0]
		switch {
		case c >= 'a' && c <= 'z':
			return uint16(c - 'a' + 'A'), true
		case c >= '0' && c <= '9':
			return uint16(c), true
		}
		switch c {
		case '-':
			return 0xBD, true
		case '=':
			return 0xBB, true
		case '[':
			return 0xDB, true
		case ']':
			return 0xDD, true
		case '\\':
			return 0xDC, true
		case ';':
			return 0xBA, true
		case '\'':
			return 0xDE, true
		case ',':
			return 0xBC, true
		case '.':
			return 0xBE, true
		case '/':
			return 0xBF, true
		case '`':
			return 0xC0, true
		}
	}
	return 0, false
}

// platformKey presses a combo like "ctrl+shift+esc": modifiers down in
// order, the key, then everything up in reverse.
func platformKey(combo string) error {
	parts := strings.Split(strings.ToLower(combo), "+")
	var vks []uint16
	for _, p := range parts {
		p = strings.TrimSpace(p)
		if p == "" {
			continue
		}
		vk, ok := vkFor(p)
		if !ok {
			return notSent("invalid_argument", "unknown key %q in combo %q", p, combo)
		}
		vks = append(vks, vk)
	}
	if len(vks) == 0 {
		return notSent("invalid_argument", "empty key combo")
	}
	var inputs []input
	for _, vk := range vks {
		flags := uint32(0)
		if vkExtended[vk] {
			flags |= keyExtended
		}
		inputs = append(inputs, keyInput(vk, 0, flags))
	}
	for i := len(vks) - 1; i >= 0; i-- {
		flags := uint32(keyUpFlag)
		if vkExtended[vks[i]] {
			flags |= keyExtended
		}
		inputs = append(inputs, keyInput(vks[i], 0, flags))
	}
	return sendInputs(inputs)
}

// ---- launch ----------------------------------------------------------------

func shellOpen(target, params string) error {
	verb, _ := syscall.UTF16PtrFromString("open")
	file, err := syscall.UTF16PtrFromString(target)
	if err != nil {
		return notSent("invalid_argument", "invalid target: %v", err)
	}
	var paramsPtr *uint16
	if params != "" {
		paramsPtr, _ = syscall.UTF16PtrFromString(params)
	}
	// SW_SHOWNORMAL = 1. ShellExecuteW returns >32 on success.
	r, _, _ := procShellExecuteW.Call(0, uintptr(unsafe.Pointer(verb)),
		uintptr(unsafe.Pointer(file)), uintptr(unsafe.Pointer(paramsPtr)), 0, 1)
	if r <= 32 {
		return notSent("app_not_found",
			"Windows could not open %q (ShellExecute code %d); check the name or pass a full path", target, r)
	}
	return nil
}

func platformOpenApp(app string) error {
	// "notepad", "chrome" and full paths all resolve through the shell.
	// A name with arguments ("code C:\\project") is split when the whole
	// string is not an existing file.
	if _, err := os.Stat(app); err != nil {
		if exe, params, found := strings.Cut(app, " "); found && !strings.Contains(exe, " ") {
			if err := shellOpen(exe, strings.TrimSpace(params)); err == nil {
				return nil
			}
		}
	}
	return shellOpen(app, "")
}

func platformOpenURL(url string) error {
	return shellOpen(url, "")
}

// ---- screenshot --------------------------------------------------------------

// platformScreenshot captures the primary display with GDI and returns the
// same shape phone_screenshot does, so mcp.go can hand it over as an image.
func platformScreenshot(maxWidth, quality int) (map[string]any, error) {
	w, h := screenSize()
	if w <= 0 || h <= 0 {
		return nil, notSent("screen_off", "no primary display was found")
	}
	if maxWidth < 320 {
		maxWidth = 320
	}
	if maxWidth > 1920 {
		maxWidth = 1920
	}
	if quality < 30 {
		quality = 30
	}
	if quality > 95 {
		quality = 95
	}

	screenDC, _, _ := procGetDC.Call(0)
	if screenDC == 0 {
		return nil, &backendError{outcomeUnknown, "screenshot_failed", "GetDC failed"}
	}
	defer procReleaseDC.Call(0, screenDC)
	memDC, _, _ := procCreateCompatibleDC.Call(screenDC)
	if memDC == 0 {
		return nil, &backendError{outcomeUnknown, "screenshot_failed", "CreateCompatibleDC failed"}
	}
	defer procDeleteDC.Call(memDC)
	bmp, _, _ := procCreateCompatibleBitmap.Call(screenDC, uintptr(w), uintptr(h))
	if bmp == 0 {
		return nil, &backendError{outcomeUnknown, "screenshot_failed", "CreateCompatibleBitmap failed"}
	}
	defer procDeleteObject.Call(bmp)
	old, _, _ := procSelectObject.Call(memDC, bmp)
	// SRCCOPY | CAPTUREBLT: include layered windows.
	r, _, _ := procBitBlt.Call(memDC, 0, 0, uintptr(w), uintptr(h), screenDC, 0, 0, 0x00CC0020|0x40000000)
	if r == 0 {
		return nil, &backendError{outcomeUnknown, "screenshot_failed", "BitBlt failed"}
	}

	// BITMAPINFOHEADER, top-down 32bpp.
	var bmi [40]byte
	*(*uint32)(unsafe.Pointer(&bmi[0])) = 40
	*(*int32)(unsafe.Pointer(&bmi[4])) = int32(w)
	*(*int32)(unsafe.Pointer(&bmi[8])) = int32(-h)
	*(*uint16)(unsafe.Pointer(&bmi[12])) = 1
	*(*uint16)(unsafe.Pointer(&bmi[14])) = 32
	pixels := make([]byte, w*h*4)
	lines, _, _ := procGetDIBits.Call(memDC, bmp, 0, uintptr(h),
		uintptr(unsafe.Pointer(&pixels[0])), uintptr(unsafe.Pointer(&bmi[0])), 0)
	if old != 0 {
		_, _, _ = procSelectObject.Call(memDC, old)
	}
	if int(lines) != h {
		return nil, &backendError{outcomeUnknown, "screenshot_failed",
			fmt.Sprintf("GetDIBits returned %d of %d lines", lines, h)}
	}

	img := image.NewRGBA(image.Rect(0, 0, w, h))
	for i := 0; i < len(pixels); i += 4 {
		img.Pix[i+0] = pixels[i+2] // BGR(A) -> RGB
		img.Pix[i+1] = pixels[i+1]
		img.Pix[i+2] = pixels[i+0]
		img.Pix[i+3] = 0xFF
	}
	out := img
	if w > maxWidth {
		out = resizeBilinear(img, maxWidth, h*maxWidth/w)
	}
	var buf bytes.Buffer
	if err := jpeg.Encode(&buf, out, &jpeg.Options{Quality: quality}); err != nil {
		return nil, &backendError{outcomeUnknown, "screenshot_failed", "JPEG encode failed: " + err.Error()}
	}
	b := out.Bounds()
	return map[string]any{
		"mime_type":     "image/jpeg",
		"base64":        base64.StdEncoding.EncodeToString(buf.Bytes()),
		"screen_width":  w,
		"screen_height": h,
		"image_width":   b.Dx(),
		"image_height":  b.Dy(),
	}, nil
}

// resizeBilinear scales down for the screenshot; nearest-neighbour makes
// small text unreadable, which is the whole point of the image.
func resizeBilinear(src *image.RGBA, dw, dh int) *image.RGBA {
	if dw < 1 {
		dw = 1
	}
	if dh < 1 {
		dh = 1
	}
	sb := src.Bounds()
	sw, sh := sb.Dx(), sb.Dy()
	dst := image.NewRGBA(image.Rect(0, 0, dw, dh))
	xRatio := float64(sw) / float64(dw)
	yRatio := float64(sh) / float64(dh)
	for y := 0; y < dh; y++ {
		sy := (float64(y)+0.5)*yRatio - 0.5
		y0 := int(sy)
		fy := sy - float64(y0)
		if y0 < 0 {
			y0, fy = 0, 0
		}
		if y0 > sh-2 {
			y0, fy = sh-2, 1
		}
		if sh == 1 {
			y0, fy = 0, 0
		}
		for x := 0; x < dw; x++ {
			sx := (float64(x)+0.5)*xRatio - 0.5
			x0 := int(sx)
			fx := sx - float64(x0)
			if x0 < 0 {
				x0, fx = 0, 0
			}
			if x0 > sw-2 {
				x0, fx = sw-2, 1
			}
			if sw == 1 {
				x0, fx = 0, 0
			}
			di := dst.PixOffset(x, y)
			for c := 0; c < 3; c++ {
				p00 := float64(src.Pix[src.PixOffset(x0, y0)+c])
				p10 := float64(src.Pix[src.PixOffset(min(x0+1, sw-1), y0)+c])
				p01 := float64(src.Pix[src.PixOffset(x0, min(y0+1, sh-1))+c])
				p11 := float64(src.Pix[src.PixOffset(min(x0+1, sw-1), min(y0+1, sh-1))+c])
				v := p00*(1-fx)*(1-fy) + p10*fx*(1-fy) + p01*(1-fx)*fy + p11*fx*fy
				dst.Pix[di+c] = uint8(v + 0.5)
			}
			dst.Pix[di+3] = 0xFF
		}
	}
	return dst
}
