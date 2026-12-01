use std::net::IpAddr;
use thiserror::Error;
use url::Url;

#[derive(Error, Debug, PartialEq, Eq)]
pub enum NetworkSecurityError {
    #[error("Invalid URL format: {0}")]
    InvalidUrl(String),
    #[error("Blocked URL scheme: '{0}'. Only 'http' and 'https' are permitted.")]
    BlockedScheme(String),
    #[error("Local, loopback, or private network access is blocked (SSRF Protection): {0}")]
    PrivateNetworkBlocked(String),
    #[error("Cloud metadata endpoints are blocked: {0}")]
    CloudMetadataBlocked(String),
}

/// Validates whether a requested URL is safe for an untrusted extension to access.
/// Prevents Server-Side Request Forgery (SSRF) against LAN routers, local services,
/// and metadata endpoints.
pub fn validate_url_safety(raw_url: &str) -> Result<Url, NetworkSecurityError> {
    let parsed =
        Url::parse(raw_url).map_err(|e| NetworkSecurityError::InvalidUrl(e.to_string()))?;

    // Rule 1: Strict Scheme Whitelist
    match parsed.scheme() {
        "http" | "https" => {}
        scheme => return Err(NetworkSecurityError::BlockedScheme(scheme.to_string())),
    }

    // Rule 2: Host must exist
    let host_str = parsed
        .host_str()
        .ok_or_else(|| NetworkSecurityError::InvalidUrl("Missing host in URL".to_string()))?;

    // Rule 3: Check for localhost / trailing-dot local hostnames
    let lower_host = host_str.trim_end_matches('.').to_lowercase();
    if lower_host.is_empty()
        || lower_host == "localhost"
        || lower_host.ends_with(".localhost")
        || lower_host.ends_with(".local")
    {
        return Err(NetworkSecurityError::PrivateNetworkBlocked(lower_host));
    }

    // Rule 4: If host is an IP address, enforce strict IP safety
    match parsed.host() {
        Some(url::Host::Ipv4(ip)) => validate_ip_safety(&IpAddr::V4(ip))?,
        Some(url::Host::Ipv6(ip)) => validate_ip_safety(&IpAddr::V6(ip))?,
        Some(url::Host::Domain(_)) | None => {}
    }

    Ok(parsed)
}

/// Ensures an IP address does not point to loopback, private RFC-1918, link-local,
/// broadcast, or cloud metadata ranges.
pub fn validate_ip_safety(ip: &IpAddr) -> Result<(), NetworkSecurityError> {
    match ip {
        IpAddr::V4(ipv4) => {
            // Loopback (127.0.0.0/8) & "This host" / unspecified range (0.0.0.0/8)
            let octets = ipv4.octets();
            if ipv4.is_loopback() || ipv4.is_unspecified() || octets[0] == 0 {
                return Err(NetworkSecurityError::PrivateNetworkBlocked(ip.to_string()));
            }
            // Private RFC-1918: 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16
            if ipv4.is_private() {
                return Err(NetworkSecurityError::PrivateNetworkBlocked(ip.to_string()));
            }
            // Carrier-Grade NAT (RFC 6598): 100.64.0.0/10
            if octets[0] == 100 && (octets[1] & 0xC0) == 64 {
                return Err(NetworkSecurityError::PrivateNetworkBlocked(ip.to_string()));
            }
            // Link-local: 169.254.0.0/16 (includes AWS/GCP/Azure metadata 169.254.169.254)
            if ipv4.is_link_local() {
                return Err(NetworkSecurityError::CloudMetadataBlocked(ip.to_string()));
            }
            // IETF protocol assignments / TEST-NET-1 / 6to4 relay / Benchmarking / TEST-NET-2 / TEST-NET-3
            if (octets[0] == 192 && octets[1] == 0 && (octets[2] == 0 || octets[2] == 2))
                || (octets[0] == 192 && octets[1] == 88 && octets[2] == 99)
                || (octets[0] == 198 && (octets[1] == 18 || octets[1] == 19))
                || (octets[0] == 198 && octets[1] == 51 && octets[2] == 100)
                || (octets[0] == 203 && octets[1] == 0 && octets[2] == 113)
            {
                return Err(NetworkSecurityError::PrivateNetworkBlocked(ip.to_string()));
            }
            // Multicast (224.0.0.0/4), Reserved/Class E (240.0.0.0/4), and Broadcast (255.255.255.255)
            if ipv4.is_broadcast() || ipv4.is_multicast() || octets[0] >= 240 {
                return Err(NetworkSecurityError::PrivateNetworkBlocked(ip.to_string()));
            }
        }
        IpAddr::V6(ipv6) => {
            if ipv6.is_loopback() || ipv6.is_unspecified() || ipv6.is_multicast() {
                return Err(NetworkSecurityError::PrivateNetworkBlocked(ip.to_string()));
            }
            let segments = ipv6.segments();
            // Check IPv4-mapped (::ffff:w.x.y.z), IPv4-compatible (::w.x.y.z), and IPv4-translated (::ffff:0:w.x.y.z)
            if segments[0] == 0
                && segments[1] == 0
                && segments[2] == 0
                && segments[3] == 0
                && ((segments[4] == 0 && (segments[5] == 0xffff || segments[5] == 0))
                    || (segments[4] == 0xffff && segments[5] == 0))
            {
                let octets = ipv6.octets();
                let v4 = std::net::Ipv4Addr::new(octets[12], octets[13], octets[14], octets[15]);
                return validate_ip_safety(&IpAddr::V4(v4));
            }
            // Check NAT64 well-known prefix (64:ff9b::/96)
            if segments[0] == 0x0064
                && segments[1] == 0xff9b
                && segments[2] == 0
                && segments[3] == 0
                && segments[4] == 0
                && segments[5] == 0
            {
                let octets = ipv6.octets();
                let v4 = std::net::Ipv4Addr::new(octets[12], octets[13], octets[14], octets[15]);
                return validate_ip_safety(&IpAddr::V4(v4));
            }
            // NAT64 local-use prefix (64:ff9b:1::/48)
            if segments[0] == 0x0064 && segments[1] == 0xff9b && segments[2] == 0x0001 {
                return Err(NetworkSecurityError::PrivateNetworkBlocked(ip.to_string()));
            }
            // 6to4 (2002::/16): embedded IPv4 in bytes 2..=5
            if segments[0] == 0x2002 {
                let octets = ipv6.octets();
                let v4 = std::net::Ipv4Addr::new(octets[2], octets[3], octets[4], octets[5]);
                return validate_ip_safety(&IpAddr::V4(v4));
            }
            // Teredo (2001:0000::/32), Documentation (2001:db8::/32), Discard-only (100::/64)
            if (segments[0] == 0x2001 && (segments[1] == 0 || segments[1] == 0x0db8))
                || (segments[0] == 0x0100
                    && segments[1] == 0
                    && segments[2] == 0
                    && segments[3] == 0)
            {
                return Err(NetworkSecurityError::PrivateNetworkBlocked(ip.to_string()));
            }
            // IPv6 Unique Local (fc00::/7), Link-local (fe80::/10), or deprecated Site-local (fec0::/10)
            if (segments[0] & 0xfe00) == 0xfc00
                || (segments[0] & 0xffc0) == 0xfe80
                || (segments[0] & 0xffc0) == 0xfec0
            {
                return Err(NetworkSecurityError::PrivateNetworkBlocked(ip.to_string()));
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_valid_public_urls() {
        assert!(validate_url_safety("https://api.example.com/stream").is_ok());
        assert!(validate_url_safety("http://cdn.mysite.org:8080/playlist.m3u8").is_ok());
    }

    #[test]
    fn test_blocked_schemes() {
        assert_eq!(
            validate_url_safety("file:///etc/passwd"),
            Err(NetworkSecurityError::BlockedScheme("file".to_string()))
        );
        assert_eq!(
            validate_url_safety("content://com.android.providers.media/"),
            Err(NetworkSecurityError::BlockedScheme("content".to_string()))
        );
        assert_eq!(
            validate_url_safety("javascript:alert(1)"),
            Err(NetworkSecurityError::BlockedScheme(
                "javascript".to_string()
            ))
        );
    }

    #[test]
    fn test_blocked_private_ips() {
        assert!(validate_url_safety("http://127.0.0.1/admin").is_err());
        assert!(validate_url_safety("http://192.168.1.1/setup").is_err());
        assert!(validate_url_safety("http://10.0.0.5/api").is_err());
        assert!(validate_url_safety("http://172.16.0.1/secret").is_err());
        assert!(validate_url_safety("http://localhost:8080/test").is_err());
    }

    #[test]
    fn test_blocked_cloud_metadata() {
        assert_eq!(
            validate_url_safety("http://169.254.169.254/latest/meta-data/"),
            Err(NetworkSecurityError::CloudMetadataBlocked(
                "169.254.169.254".to_string()
            ))
        );
    }

    #[test]
    fn test_blocked_ipv6_loopback_and_link_local() {
        assert!(validate_url_safety("http://[::1]:8080/api").is_err());
        assert!(validate_url_safety("http://[fe80::1]/service").is_err());
    }

    #[test]
    fn test_blocked_ipv4_mapped_and_nat64() {
        assert!(validate_url_safety("http://[::ffff:127.0.0.1]/status").is_err());
        assert!(validate_url_safety("http://[::ffff:192.168.1.1]/admin").is_err());
        assert!(validate_url_safety("http://[::ffff:169.254.169.254]/meta").is_err());
        assert!(validate_url_safety("http://[64:ff9b::127.0.0.1]/test").is_err());
        assert!(validate_url_safety("http://[64:ff9b::192.168.1.1]/test").is_err());
        assert!(validate_url_safety("http://[::ffff:8.8.8.8]/dns").is_ok());
    }

    #[test]
    fn test_userinfo_loopback_blocked() {
        assert!(validate_url_safety("http://admin:secret@127.0.0.1:8080/data").is_err());
        assert!(validate_url_safety("https://user:pass@192.168.1.1/router").is_err());
    }

    #[test]
    fn test_extended_ssrf_bypasses_blocked() {
        assert!(validate_url_safety("http://localhost./api").is_err());
        assert!(validate_url_safety("http://0x7f000001/admin").is_err());
        assert!(validate_url_safety("http://2130706433/admin").is_err());
        assert!(validate_url_safety("http://198.18.0.1/bench").is_err());
        assert!(validate_url_safety("http://[64:ff9b:1::1]/nat64").is_err());
        assert!(validate_url_safety("http://[2002:7f00:1::1]/6to4").is_err());
        assert!(validate_url_safety("http://[2001:db8::1]/doc").is_err());
        assert!(validate_url_safety("http://[100::1]/discard").is_err());
    }
}
