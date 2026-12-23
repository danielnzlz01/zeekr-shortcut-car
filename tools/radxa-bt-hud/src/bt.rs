//! Pure-Linux BlueZ L2CAP SDP discovery + encrypted Classic Bluetooth RFCOMM client.
//!
//! Uses direct `libc` `AF_BLUETOOTH` syscalls (zero D-Bus / libbluetooth dependencies)
//! matching the proven kernel ABI structs on ARM64 Buildroot (`radxa03w`).

use std::io;
use std::mem::{size_of, zeroed};
use std::os::unix::io::RawFd;
use std::time::{Duration, Instant};

use crate::protocol::{ControlCmd, TokenBucket, RFCOMM_PACED_CHUNK_BYTES};

const AF_BLUETOOTH: libc::c_int = 31;
const BTPROTO_L2CAP: libc::c_int = 0;
const BTPROTO_RFCOMM: libc::c_int = 3;

const SOL_BLUETOOTH: libc::c_int = 274;
const BT_SECURITY: libc::c_int = 4;
const BT_SECURITY_MEDIUM: u8 = 2;

const SDP_PSM: u16 = 0x0001;
const SDP_PDU_ERROR_RESP: u8 = 0x01;
const SDP_PDU_SERVICE_SEARCH_ATTR_RQ: u8 = 0x06;
const SDP_PDU_SERVICE_SEARCH_ATTR_RP: u8 = 0x07;
const SDP_MAX_ATTR_BYTES: u16 = 0x03F0;

/// RFCOMM send timeout (3 s) so BT stalls during phone calls never hang the pacer thread.
const RFCOMM_SND_TIMEOUT_SECS: i64 = 3;

/// Linux `<bluetooth/l2cap.h>` `sockaddr_l2` (14 bytes on little-endian arm64/x86_64).
#[repr(C)]
struct SockAddrL2 {
    l2_family: u16,
    l2_psm: u16,
    l2_bdaddr: [u8; 6],
    l2_cid: u16,
    l2_bdaddr_type: u8,
    _pad: u8,
}

/// Linux `<bluetooth/rfcomm.h>` `sockaddr_rc` (10 bytes on little-endian arm64/x86_64).
#[repr(C)]
struct SockAddrRc {
    rc_family: u16,
    rc_bdaddr: [u8; 6],
    rc_channel: u8,
    _pad: u8,
}

#[repr(C)]
struct BtSecurity {
    level: u8,
    key_size: u8,
}

// Compile-time ABI size assertions matching Linux kernel BlueZ headers.
const _: () = assert!(size_of::<SockAddrL2>() == 14);
const _: () = assert!(size_of::<SockAddrRc>() == 10);

/// Parses `"AA:BB:CC:DD:EE:FF"` into BlueZ LSB-first reversed byte order.
pub fn parse_bdaddr(mac: &str) -> Result<[u8; 6], String> {
    let parts: Vec<&str> = mac.trim().split(':').collect();
    if parts.len() != 6 {
        return Err("expected 6 colon-separated hex bytes".to_string());
    }
    let mut out = [0u8; 6];
    for (i, part) in parts.iter().enumerate() {
        if part.len() != 2 {
            return Err(format!("bad octet {:?}", part));
        }
        let b = u8::from_str_radix(part, 16).map_err(|_| format!("bad hex octet {:?}", part))?;
        out[5 - i] = b; // BlueZ stores BDADDR LSB-first!
    }
    Ok(out)
}

/// Parses a 128-bit UUID string (with or without dashes) into big-endian bytes.
pub fn parse_uuid128(s: &str) -> Result<[u8; 16], String> {
    let clean: String = s.trim().chars().filter(|&c| c != '-').collect();
    if clean.len() != 32 {
        return Err("expected 128-bit UUID".to_string());
    }
    let mut out = [0u8; 16];
    for i in 0..16 {
        out[i] = u8::from_str_radix(&clean[i * 2..i * 2 + 2], 16)
            .map_err(|_| "invalid hex in UUID".to_string())?;
    }
    Ok(out)
}

pub fn close_fd(fd: RawFd) {
    if fd >= 0 {
        unsafe {
            libc::close(fd);
        }
    }
}

pub fn shutdown_fd(fd: RawFd) {
    if fd >= 0 {
        unsafe {
            libc::shutdown(fd, libc::SHUT_RDWR);
        }
    }
}

fn set_socket_timeout(fd: RawFd, opt: libc::c_int, secs: i64) {
    let tv = libc::timeval {
        tv_sec: secs as _,
        tv_usec: 0,
    };
    unsafe {
        libc::setsockopt(
            fd,
            libc::SOL_SOCKET,
            opt,
            (&tv as *const libc::timeval).cast::<libc::c_void>(),
            size_of::<libc::timeval>() as libc::socklen_t,
        );
    }
}

/// Writes an entire buffer to a raw file descriptor, retrying on `EINTR`.
pub fn write_all_fd(fd: RawFd, mut data: &[u8]) -> io::Result<()> {
    while !data.is_empty() {
        let n = unsafe { libc::write(fd, data.as_ptr().cast::<libc::c_void>(), data.len()) };
        if n < 0 {
            let err = io::Error::last_os_error();
            if err.kind() == io::ErrorKind::Interrupted {
                continue;
            }
            return Err(err);
        }
        if n == 0 {
            return Err(io::Error::new(io::ErrorKind::WriteZero, "short BT write"));
        }
        data = &data[n as usize..];
    }
    Ok(())
}

/// Writes `data` in small `RFCOMM_PACED_CHUNK_BYTES` (512 B) slices paced by `bucket`.
/// Returns total time spent blocked inside kernel `libc::write` (excluding intentional
/// token-bucket pacing sleep) so normal IDR pacing never looks like a Bluetooth stall.
pub fn write_paced_fd<F>(
    fd: RawFd,
    data: &[u8],
    bucket: &mut TokenBucket,
    should_abort: F,
) -> io::Result<Duration>
where
    F: Fn() -> bool,
{
    let mut kernel_write_time = Duration::ZERO;
    let mut off = 0;
    while off < data.len() {
        if should_abort() {
            return Err(io::Error::new(io::ErrorKind::BrokenPipe, "session closed"));
        }
        let end = (off + RFCOMM_PACED_CHUNK_BYTES).min(data.len());
        let chunk = &data[off..end];
        let wait = bucket.take_and_wait(chunk.len(), Instant::now());
        if !wait.is_zero() {
            std::thread::sleep(wait);
        }
        let w0 = Instant::now();
        write_all_fd(fd, chunk)?;
        kernel_write_time += w0.elapsed();
        off = end;
    }
    Ok(kernel_write_time)
}

/// Dials an encrypted Classic BT RFCOMM socket (`BT_SECURITY_MEDIUM`) with 3 s `SO_SNDTIMEO`.
pub fn dial_rfcomm(bdaddr: [u8; 6], channel: u8) -> io::Result<RawFd> {
    let fd = unsafe { libc::socket(AF_BLUETOOTH, libc::SOCK_STREAM, BTPROTO_RFCOMM) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }

    let sec = BtSecurity {
        level: BT_SECURITY_MEDIUM,
        key_size: 0,
    };
    let rc_sec = unsafe {
        libc::setsockopt(
            fd,
            SOL_BLUETOOTH,
            BT_SECURITY,
            (&sec as *const BtSecurity).cast::<libc::c_void>(),
            size_of::<BtSecurity>() as libc::socklen_t,
        )
    };
    if rc_sec < 0 {
        eprintln!(
            "warning: BT_SECURITY setsockopt failed: {} (continuing)",
            io::Error::last_os_error()
        );
    }

    // 8 s connect timeout, then tightened to 3 s SO_SNDTIMEO once connected.
    set_socket_timeout(fd, libc::SO_SNDTIMEO, 8);

    let sa = SockAddrRc {
        rc_family: AF_BLUETOOTH as u16,
        rc_bdaddr: bdaddr,
        rc_channel: channel,
        _pad: 0,
    };
    let rc = unsafe {
        libc::connect(
            fd,
            (&sa as *const SockAddrRc).cast::<libc::sockaddr>(),
            size_of::<SockAddrRc>() as libc::socklen_t,
        )
    };
    if rc < 0 {
        let err = io::Error::last_os_error();
        close_fd(fd);
        return Err(err);
    }

    // Tighten write timeout to 3 s so BT stalls never block the encoder/pacer for 15-30 s.
    set_socket_timeout(fd, libc::SO_SNDTIMEO, RFCOMM_SND_TIMEOUT_SECS);
    Ok(fd)
}

/// Queries remote SDP over L2CAP PSM `0x0001` to resolve the RFCOMM channel for `uuid_bytes`.
pub fn sdp_find_rfcomm_channel(bdaddr: [u8; 6], uuid_bytes: [u8; 16]) -> io::Result<u8> {
    let fd = unsafe { libc::socket(AF_BLUETOOTH, libc::SOCK_SEQPACKET, BTPROTO_L2CAP) };
    if fd < 0 {
        return Err(io::Error::last_os_error());
    }
    set_socket_timeout(fd, libc::SO_RCVTIMEO, 6);
    set_socket_timeout(fd, libc::SO_SNDTIMEO, 6);

    let sa = SockAddrL2 {
        l2_family: AF_BLUETOOTH as u16,
        l2_psm: SDP_PSM.to_le(),
        l2_bdaddr: bdaddr,
        l2_cid: 0,
        l2_bdaddr_type: 0,
        _pad: 0,
    };
    let rc = unsafe {
        libc::connect(
            fd,
            (&sa as *const SockAddrL2).cast::<libc::sockaddr>(),
            size_of::<SockAddrL2>() as libc::socklen_t,
        )
    };
    if rc < 0 {
        let err = io::Error::last_os_error();
        close_fd(fd);
        return Err(io::Error::new(
            err.kind(),
            format!("l2cap connect: {}", err),
        ));
    }

    let mut all_attrs = Vec::new();
    let mut cont_state: Vec<u8> = Vec::new();
    let mut txn_id: u16 = 1;
    let mut resp_buf = [0u8; 2048];

    let result = (|| -> io::Result<u8> {
        for _round in 0..8 {
            let req = build_sdp_service_search_attr_req(txn_id, uuid_bytes, &cont_state);
            txn_id = txn_id.wrapping_add(1);
            write_all_fd(fd, &req)?;

            let n = loop {
                let r = unsafe {
                    libc::read(
                        fd,
                        resp_buf.as_mut_ptr().cast::<libc::c_void>(),
                        resp_buf.len(),
                    )
                };
                if r < 0 {
                    let e = io::Error::last_os_error();
                    if e.kind() == io::ErrorKind::Interrupted {
                        continue;
                    }
                    return Err(e);
                }
                break r as usize;
            };

            let (chunk, next_cont) = parse_sdp_service_search_attr_resp(&resp_buf[..n])
                .map_err(|msg| io::Error::new(io::ErrorKind::InvalidData, msg))?;
            all_attrs.extend_from_slice(chunk);
            if next_cont.is_empty() {
                break;
            }
            cont_state = next_cont;
        }

        extract_rfcomm_channel_from_sdp_attrs(&all_attrs).ok_or_else(|| {
            io::Error::new(
                io::ErrorKind::NotFound,
                format!(
                    "RadxaHudStream RFCOMM channel not found in SDP response ({} bytes)",
                    all_attrs.len()
                ),
            )
        })
    })();

    close_fd(fd);
    result
}

/// Reads incoming 5-byte `CMD` packets from `fd` (using `poll` so shutdown wakes promptly),
/// resyncing on `"CMD"` magic if needed, and invokes `on_cmd` for every valid command.
pub fn run_cmd_reader<F, S>(fd: RawFd, is_stopped: S, mut on_cmd: F)
where
    S: Fn() -> bool,
    F: FnMut(ControlCmd),
{
    let mut ring: Vec<u8> = Vec::with_capacity(64);
    let mut tmp = [0u8; 64];

    while !is_stopped() {
        let mut pfd: libc::pollfd = unsafe { zeroed() };
        pfd.fd = fd;
        pfd.events = libc::POLLIN;
        let pr = unsafe { libc::poll(&mut pfd, 1, 250) };
        if pr < 0 {
            let err = io::Error::last_os_error();
            if err.kind() == io::ErrorKind::Interrupted {
                continue;
            }
            break;
        }
        if pr == 0 {
            continue;
        }
        if (pfd.revents & (libc::POLLERR | libc::POLLHUP | libc::POLLNVAL)) != 0
            && (pfd.revents & libc::POLLIN) == 0
        {
            break;
        }

        let n = unsafe { libc::read(fd, tmp.as_mut_ptr().cast::<libc::c_void>(), tmp.len()) };
        if n <= 0 {
            if n < 0 && io::Error::last_os_error().kind() == io::ErrorKind::Interrupted {
                continue;
            }
            break;
        }

        ring.extend_from_slice(&tmp[..n as usize]);
        let mut off = 0;
        while ring.len() - off >= 5 {
            if let Some(cmd) = ControlCmd::decode(&ring[off..off + 5]) {
                on_cmd(cmd);
                off += 5;
            } else {
                off += 1;
            }
        }
        if off > 0 {
            ring.drain(..off);
        }
    }
}

pub fn build_sdp_service_search_attr_req(
    txn_id: u16,
    uuid_bytes: [u8; 16],
    cont_state: &[u8],
) -> Vec<u8> {
    let mut params = Vec::with_capacity(32 + cont_state.len());
    // ServiceSearchPattern: DE Sequence (0x35, len 17) -> UUID128 (0x1C + 16 bytes)
    params.push(0x35);
    params.push(17);
    params.push(0x1C);
    params.extend_from_slice(&uuid_bytes);
    // MaximumAttributeByteCount = 0x03F0
    params.extend_from_slice(&SDP_MAX_ATTR_BYTES.to_be_bytes());
    // AttributeIDList: DE Sequence (0x35, len 5) -> uint32 range 0x0000..0xFFFF
    params.push(0x35);
    params.push(5);
    params.push(0x0A);
    params.extend_from_slice(&[0x00, 0x00, 0xFF, 0xFF]);
    // ContinuationState
    params.push(cont_state.len() as u8);
    params.extend_from_slice(cont_state);

    let mut out = Vec::with_capacity(5 + params.len());
    out.push(SDP_PDU_SERVICE_SEARCH_ATTR_RQ);
    out.extend_from_slice(&txn_id.to_be_bytes());
    out.extend_from_slice(&(params.len() as u16).to_be_bytes());
    out.extend_from_slice(&params);
    out
}

pub fn parse_sdp_service_search_attr_resp(pkt: &[u8]) -> Result<(&[u8], Vec<u8>), String> {
    if pkt.len() < 5 {
        return Err(format!("short SDP header ({} bytes)", pkt.len()));
    }
    let pdu_id = pkt[0];
    let param_len = usize::from(u16::from_be_bytes([pkt[3], pkt[4]]));
    if 5 + param_len > pkt.len() {
        return Err(format!(
            "truncated SDP params (want {}, got {})",
            param_len,
            pkt.len() - 5
        ));
    }
    let params = &pkt[5..5 + param_len];
    if pdu_id == SDP_PDU_ERROR_RESP {
        return Err(format!("SDP ErrorResponse: {:02x?}", params));
    }
    if pdu_id != SDP_PDU_SERVICE_SEARCH_ATTR_RP {
        return Err(format!("unexpected SDP PDU 0x{:02x}", pdu_id));
    }
    if params.len() < 3 {
        return Err(format!("short SDP response params ({} bytes)", params.len()));
    }
    let list_byte_count = usize::from(u16::from_be_bytes([params[0], params[1]]));
    if 2 + list_byte_count + 1 > params.len() {
        return Err(format!("invalid SDP AttributeListsByteCount {}", list_byte_count));
    }
    let attr_chunk = &params[2..2 + list_byte_count];
    let cont_len = usize::from(params[2 + list_byte_count]);
    let cont = if cont_len > 0 {
        if 2 + list_byte_count + 1 + cont_len > params.len() {
            return Err("truncated SDP ContinuationState".to_string());
        }
        params[3 + list_byte_count..3 + list_byte_count + cont_len].to_vec()
    } else {
        Vec::new()
    };
    Ok((attr_chunk, cont))
}

/// Scans SDP AttributeLists bytes for RFCOMM protocol descriptor:
/// UUID16(0x0003) `[0x19, 0x00, 0x03]` followed by uint8(channel) `[0x08, 1..=30]`.
pub fn extract_rfcomm_channel_from_sdp_attrs(data: &[u8]) -> Option<u8> {
    for w in data.windows(5) {
        if w[0] == 0x19 && w[1] == 0x00 && w[2] == 0x03 && w[3] == 0x08 {
            let ch = w[4];
            if (1..=30).contains(&ch) {
                return Some(ch);
            }
        }
    }
    None
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parse_bdaddr_reverses_bytes_for_bluez() {
        let got = parse_bdaddr("2C:F8:EC:6F:10:65").unwrap();
        assert_eq!(got, [0x65, 0x10, 0x6F, 0xEC, 0xF8, 0x2C]);
        assert!(parse_bdaddr("2C:F8:EC").is_err());
    }

    #[test]
    fn parse_uuid128_parses_radxa_uuid() {
        let got = parse_uuid128("9f4c2a10-7b3e-4d5a-9c81-3e2f1a0b5c7f").unwrap();
        assert_eq!(
            got,
            [
                0x9f, 0x4c, 0x2a, 0x10, 0x7b, 0x3e, 0x4d, 0x5a, 0x9c, 0x81, 0x3e, 0x2f, 0x1a, 0x0b,
                0x5c, 0x7f
            ]
        );
    }

    #[test]
    fn sdp_req_resp_and_channel_extract() {
        let uuid = parse_uuid128("9f4c2a10-7b3e-4d5a-9c81-3e2f1a0b5c7f").unwrap();
        let req = build_sdp_service_search_attr_req(1, uuid, &[]);
        assert_eq!(req[0], SDP_PDU_SERVICE_SEARCH_ATTR_RQ);
        assert_eq!(u16::from_be_bytes([req[1], req[2]]), 1);
        assert_eq!(u16::from_be_bytes([req[3], req[4]]) as usize, req.len() - 5);

        let attrs = [
            0x35, 0x0C, 0x35, 0x03, 0x19, 0x01, 0x00, 0x35, 0x05, 0x19, 0x00, 0x03, 0x08, 0x0B,
        ];
        let mut resp = vec![SDP_PDU_SERVICE_SEARCH_ATTR_RP, 0x00, 0x01];
        let param_len = (2 + attrs.len() + 1) as u16;
        resp.extend_from_slice(&param_len.to_be_bytes());
        resp.extend_from_slice(&(attrs.len() as u16).to_be_bytes());
        resp.extend_from_slice(&attrs);
        resp.push(0x00);

        let (chunk, cont) = parse_sdp_service_search_attr_resp(&resp).unwrap();
        assert!(cont.is_empty());
        assert_eq!(extract_rfcomm_channel_from_sdp_attrs(chunk), Some(11));
    }
}
