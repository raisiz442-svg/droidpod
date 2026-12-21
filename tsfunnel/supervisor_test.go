package main

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"slices"
	"strings"
	"testing"
	"time"
)

// The child announces its port, then stays alive until either the supervisor
// pipe closes or the test client disconnects.
func TestSupervisorPipeClosed(t *testing.T) {
	if os.Getenv("DROIDPOD_TEST_CHILD") == "1" {
		watchSupervisor()
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			t.Fatal(err)
		}
		defer ln.Close()
		fmt.Println(ln.Addr())
		conn, err := ln.Accept()
		if err != nil {
			t.Fatal(err)
		}
		defer conn.Close()
		if _, err := io.Copy(conn, conn); err != nil {
			t.Fatal(err)
		}
		return
	}

	t.Run("supervised", func(t *testing.T) { checkSupervisorPipe(t, "1") })
	t.Run("standalone", func(t *testing.T) { checkSupervisorPipe(t, "") })
	t.Run("disabled", func(t *testing.T) { checkSupervisorPipe(t, "0") })
}

func checkSupervisorPipe(t *testing.T, mode string) {
	ctx, cancel := context.WithTimeout(t.Context(), 10*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, os.Args[0], "-test.run=^TestSupervisorPipeClosed$")
	cmd.Env = slices.DeleteFunc(os.Environ(), func(s string) bool {
		return strings.HasPrefix(s, "DROIDPOD_SUPERVISED=")
	})
	cmd.Env = append(cmd.Env, "DROIDPOD_TEST_CHILD=1")
	if mode != "" {
		cmd.Env = append(cmd.Env, "DROIDPOD_SUPERVISED="+mode)
	}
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
	defer func() {
		if cmd.ProcessState == nil {
			cancel()
			_ = cmd.Wait()
		}
	}()
	addr, err := bufio.NewReader(out).ReadString('\n')
	if err != nil {
		t.Fatal(err)
	}
	addr = strings.TrimSpace(addr)
	if mode != "1" {
		in.Close()
	}
	// Prove the child actually serves after announcing the address. Only a
	// supervised child should need stdin to remain open for this exchange.
	conn, err := (&net.Dialer{}).DialContext(ctx, "tcp", addr)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	deadline, _ := ctx.Deadline()
	conn.SetDeadline(deadline)
	if _, err := conn.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	var buf [4]byte
	if _, err := io.ReadFull(conn, buf[:]); err != nil || string(buf[:]) != "ping" {
		t.Fatalf("child did not echo ping: %q, %v", buf, err)
	}
	if mode == "1" {
		in.Close() // Leave the TCP client connected until the child exits.
	} else {
		conn.Close()
	}
	if err := cmd.Wait(); err != nil {
		t.Fatalf("child did not exit cleanly: %v", err)
	}
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		t.Fatal(err)
	}
	ln.Close()
}
