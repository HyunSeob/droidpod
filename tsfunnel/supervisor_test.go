package main

import (
	"bufio"
	"context"
	"fmt"
	"net"
	"os"
	"os/exec"
	"strings"
	"testing"
	"time"
)

// Model package replacement without a service shutdown or any further log
// writes. A quiet child must give up its listener when the app goes away.
func TestSupervisorPipeClosed(t *testing.T) {
	if os.Getenv("DROIDPOD_TEST_CHILD") == "1" {
		watchSupervisor()
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer ln.Close()
		fmt.Println(ln.Addr())
		time.Sleep(time.Minute)
		t.Fatal("child outlived supervisor")
	}

	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestSupervisorPipeClosed$")
	cmd.Env = append(os.Environ(), "DROIDPOD_TEST_CHILD=1", "DROIDPOD_SUPERVISED=1")
	cmd.Stderr = os.Stderr
	in, err := cmd.StdinPipe()
	if err != nil {
		t.Fatal(err)
	}
	out, err := cmd.StdoutPipe()
	if err != nil {
		t.Fatal(err)
	}
	if err := cmd.Start(); err != nil {
		t.Fatal(err)
	}
	addr, readErr := bufio.NewReader(out).ReadString('\n')
	in.Close()
	if err := cmd.Wait(); err != nil {
		t.Fatalf("child did not exit cleanly on EOF: %v", err)
	}
	if readErr != nil {
		t.Fatal(readErr)
	}
	ln, err := net.Listen("tcp", strings.TrimSpace(addr))
	if err != nil {
		t.Fatal(err)
	}
	ln.Close()
}
