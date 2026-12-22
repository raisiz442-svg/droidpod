// Package anet provides the two standard interface lookups used by Pion.
// Upstream anet links to private net.zoneCache symbols on Android. Keep
// the normal linker checks enabled. On Android the peer is explicitly
// configured with takeNet and never needs these netlink-based defaults.
package anet

import "net"

func Interfaces() ([]net.Interface, error) { return net.Interfaces() }

func InterfaceAddrsByInterface(i *net.Interface) ([]net.Addr, error) { return i.Addrs() }
