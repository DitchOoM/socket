// The shim BoGo's runner starts for every test (-shim-path). It holds no TLS: it hands the flags to the Kotlin shim that serves
// them in a process of its own (BOGO_DAEMON=host:port), and exits with the code the Kotlin shim answers, its stderr copied.
// A JVM per test would cost the run an hour; this process costs a millisecond.
package main

import (
	"bufio"
	"encoding/hex"
	"fmt"
	"io"
	"net"
	"os"
	"strconv"
	"strings"
)

func main() {
	args := os.Args[1:]
	if len(args) > 0 && args[0] == "-is-handshaker-supported" {
		fmt.Println("No")
		return
	}
	conn, err := net.Dial("tcp", os.Getenv("BOGO_DAEMON"))
	if err != nil {
		fmt.Fprintln(os.Stderr, "no shim daemon:", err)
		os.Exit(2)
	}
	parts := make([]string, len(args))
	for i, a := range args {
		parts[i] = hex.EncodeToString([]byte(a))
	}
	fmt.Fprintf(conn, "%s\n", strings.Join(parts, " "))
	reader := bufio.NewReader(conn)
	line, err := reader.ReadString('\n')
	if err != nil {
		fmt.Fprintln(os.Stderr, "shim daemon closed without an answer:", err)
		os.Exit(2)
	}
	code, err := strconv.Atoi(strings.TrimSpace(line))
	if err != nil {
		fmt.Fprintln(os.Stderr, "shim daemon answered", line)
		os.Exit(2)
	}
	io.Copy(os.Stderr, reader)
	os.Exit(code)
}
