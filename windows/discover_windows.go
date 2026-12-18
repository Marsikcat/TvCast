package main

import (
	"bufio"
	"crypto/rand"
	"encoding/hex"
	"fmt"
	"net"
	"strconv"
	"strings"
	"syscall"
	"time"
)

type foundTV struct {
	host string
	name string
}

func selectTV(console *bufio.Reader) string {
	fmt.Println("Ищу телевизор в локальной сети…")
	devices := discoverTVs()
	if len(devices) == 1 {
		fmt.Printf("Найден %s (%s).\n", devices[0].name, devices[0].host)
		return devices[0].host
	}
	for i, tv := range devices {
		fmt.Printf("%d. %s (%s)\n", i+1, tv.name, tv.host)
	}
	if len(devices) > 1 {
		fmt.Print("Номер телевизора или IP-адрес: ")
	} else {
		fmt.Print("Телевизор не найден. Введи IP-адрес: ")
	}
	value := readLine(console)
	if index, err := strconv.Atoi(value); err == nil && index > 0 && index <= len(devices) {
		return devices[index-1].host
	}
	return value
}

func discoverTVs() []foundTV {
	portNumber, _ := strconv.Atoi(port)
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4zero})
	if err != nil {
		return nil
	}
	defer conn.Close()
	raw, err := conn.SyscallConn()
	if err != nil {
		return nil
	}
	if err = raw.Control(func(fd uintptr) {
		_ = syscall.SetsockoptInt(syscall.Handle(fd), syscall.SOL_SOCKET, syscall.SO_BROADCAST, 1)
	}); err != nil {
		return nil
	}
	var random [8]byte
	if _, err := rand.Read(random[:]); err != nil {
		return nil
	}
	nonce := hex.EncodeToString(random[:])
	query := []byte("TVCAST-DISCOVER/1 " + nonce)
	prefix := "TVCAST/1 " + nonce + " "
	_ = conn.SetDeadline(time.Now().Add(1500 * time.Millisecond))
	for _, target := range broadcasts() {
		_, _ = conn.WriteToUDP(query, &net.UDPAddr{IP: target, Port: portNumber})
	}
	var devices []foundTV
	seen := make(map[string]bool)
	buffer := make([]byte, 192)
	for {
		count, source, err := conn.ReadFromUDP(buffer)
		if err != nil {
			return devices
		}
		if source.Port != portNumber || !source.IP.IsPrivate() {
			continue
		}
		host := source.IP.String()
		reply := string(buffer[:count])
		if seen[host] || !strings.HasPrefix(reply, prefix) {
			continue
		}
		name := strings.TrimSpace(strings.TrimPrefix(reply, prefix))
		if name == "" || strings.ContainsAny(name, "\x1b\r\n") {
			continue
		}
		seen[host] = true
		devices = append(devices, foundTV{host, name})
	}
}

func broadcasts() []net.IP {
	targets := []net.IP{net.IPv4bcast}
	adapters, _ := net.Interfaces()
	for _, adapter := range adapters {
		if adapter.Flags&(net.FlagUp|net.FlagBroadcast) != net.FlagUp|net.FlagBroadcast {
			continue
		}
		addresses, _ := adapter.Addrs()
		for _, address := range addresses {
			subnet, ok := address.(*net.IPNet)
			if !ok || !subnet.IP.IsPrivate() {
				continue
			}
			ip := subnet.IP.To4()
			if ip == nil || len(subnet.Mask) != 4 {
				continue
			}
			broadcast := make(net.IP, 4)
			for i := range broadcast {
				broadcast[i] = ip[i] | ^subnet.Mask[i]
			}
			targets = append(targets, broadcast)
		}
	}
	return targets
}
