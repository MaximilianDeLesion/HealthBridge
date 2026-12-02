"""Local network helpers: the receiver serves only the local network (TZ S-1)."""

from __future__ import annotations

import ipaddress
import socket

import ifaddr


def local_networks() -> list[ipaddress.IPv4Network | ipaddress.IPv6Network]:
    """Private/link-local networks of this PC's interfaces, plus loopback."""
    nets = [ipaddress.ip_network("127.0.0.0/8"), ipaddress.ip_network("::1/128")]
    for adapter in ifaddr.get_adapters():
        for ip in adapter.ips:
            try:
                addr = ip.ip[0] if isinstance(ip.ip, tuple) else ip.ip
                net = ipaddress.ip_network(f"{addr}/{ip.network_prefix}", strict=False)
            except ValueError:
                continue
            a = net.network_address
            if (a.is_private or a.is_link_local) and not a.is_loopback:
                nets.append(net)
    return nets


def client_allowed(client_ip: str, networks=None) -> bool:
    """True if the client is loopback or in a private subnet of one of our interfaces."""
    try:
        ip = ipaddress.ip_address(client_ip.split("%")[0])
    except ValueError:
        return False
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped:
        ip = ip.ipv4_mapped
    if not (ip.is_private or ip.is_loopback or ip.is_link_local):
        return False
    networks = local_networks() if networks is None else networks
    return any(ip.version == n.version and ip in n for n in networks)


def lan_ipv4s() -> list[str]:
    """Private IPv4 addresses of this PC (no loopback, no link-local)."""
    out: list[str] = []
    for adapter in ifaddr.get_adapters():
        for ip in adapter.ips:
            if isinstance(ip.ip, str):
                a = ipaddress.ip_address(ip.ip)
                if a.is_private and not a.is_loopback and not a.is_link_local and str(a) not in out:
                    out.append(str(a))
    return out


def primary_lan_ip() -> str | None:
    """IPv4 of the interface with the default route (connect() on UDP sends no packet)."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.255.255.255", 1))
        ip = s.getsockname()[0]
    except OSError:
        ip = None
    finally:
        s.close()
    if ip:
        a = ipaddress.ip_address(ip)
        if a.is_private and not a.is_loopback and not a.is_link_local:
            return ip
    ips = lan_ipv4s()
    return ips[0] if ips else None
