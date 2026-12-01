//go:build android

package tsbridge

import (
	"net"
	"net/netip"
	"time"

	_ "tailscale.com/feature/androidbin"
	"tailscale.com/net/netmon"
)

func init() {
	netmon.RegisterInterfaceGetter(androidSafeInterfaces)
}

// androidSafeInterfaces works around Android 11+ (API 30+) NETLINK_ROUTE restrictions
// that cause Go's net.Interfaces() to fail with EACCES inside app sandboxes.
func androidSafeInterfaces() ([]netmon.Interface, error) {
	if ifs, err := net.Interfaces(); err == nil && len(ifs) > 0 {
		ret := make([]netmon.Interface, len(ifs))
		for i := range ifs {
			ret[i].Interface = &ifs[i]
		}
		return ret, nil
	}

	var addrs []net.Addr
	if ip, ok := androidOutboundIP("udp4", "8.8.8.8:53"); ok {
		addrs = append(addrs, &net.IPNet{IP: ip.AsSlice(), Mask: net.CIDRMask(32, 32)})
	}
	if ip, ok := androidOutboundIP("udp6", "[2001:4860:4860::8888]:53"); ok {
		addrs = append(addrs, &net.IPNet{IP: ip.AsSlice(), Mask: net.CIDRMask(128, 128)})
	}
	if len(addrs) > 0 {
		return []netmon.Interface{{
			Interface: &net.Interface{
				MTU:   1500,
				Name:  "android",
				Flags: net.FlagUp | net.FlagRunning,
			},
			AltAddrs: addrs,
		}}, nil
	}

	// Return a minimal loopback interface when offline so netmon.New does not abort tsnet startup;
	// polling will detect real interfaces as soon as network connectivity is available.
	return []netmon.Interface{{
		Interface: &net.Interface{
			Index: 1,
			MTU:   65536,
			Name:  "lo",
			Flags: net.FlagUp | net.FlagLoopback | net.FlagRunning,
		},
		AltAddrs: []net.Addr{
			&net.IPNet{IP: net.IPv4(127, 0, 0, 1), Mask: net.CIDRMask(8, 32)},
		},
	}}, nil
}

func androidOutboundIP(network, addr string) (netip.Addr, bool) {
	d := net.Dialer{Timeout: 2 * time.Second}
	c, err := d.Dial(network, addr)
	if err != nil {
		return netip.Addr{}, false
	}
	defer c.Close()
	ua, ok := c.LocalAddr().(*net.UDPAddr)
	if !ok {
		return netip.Addr{}, false
	}
	ip, ok := netip.AddrFromSlice(ua.IP)
	if !ok {
		return netip.Addr{}, false
	}
	ip = ip.Unmap()
	if ip.IsLoopback() || ip.IsUnspecified() {
		return netip.Addr{}, false
	}
	return ip, true
}
