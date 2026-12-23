// radxa-bt-hud bridges aa-proxy-rs's local Waze cluster MPEG-TS media tap
// (tcp://127.0.0.1:12346) directly over Classic Bluetooth RFCOMM to
// zeekr-shortcut-car's RadxaHudClient (UUID 9f4c2a10-7b3e-4d5a-9c81-3e2f1a0b5c7f).
//
// Zero CGO, zero external dependencies — compiles statically for arm64 Buildroot:
//   CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -trimpath -ldflags="-s -w" -o radxa-bt-hud-arm64 .
package main

import (
	"bytes"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"strings"
	"syscall"
	"time"
	"unsafe"
)

const (
	afBluetooth   = 31
	btProtoL2cap  = 0
	btProtoRfcomm = 3

	solBluetooth     = 274
	btSecurityOpt    = 4
	btSecurityMedium = 2

	sdpPsm                    = 0x0001
	sdpPduErrorResp           = 0x01
	sdpPduServiceSearchAttrRq = 0x06
	sdpPduServiceSearchAttrRp = 0x07
	sdpMaxAttrBytes           = 0x03F0

	tsPacketSize = 188
	tsSyncByte   = 0x47
	pidPat       = 0x0000
	pidNull      = 0x1FFF

	btChunkBytes   = tsPacketSize * 16 // 3008 bytes per RFCOMM write
	btQueueChunks  = 48                // ~144 KB bounded queue (~1 s at 1.1 Mbps)
	idleCloseAfter = 5 * time.Second
)

var streamPreamble = []byte{'R', 'X', 'T', 'S', 0x01, 0x00}

// Linux <bluetooth/l2cap.h> sockaddr_l2 (14 bytes on little-endian arm64/amd64).
type rawSockaddrL2 struct {
	Family     uint16
	Psm        uint16
	Bdaddr     [6]byte
	Cid        uint16
	BdaddrType uint8
	Pad        uint8
}

// Linux <bluetooth/rfcomm.h> sockaddr_rc (10 bytes on little-endian arm64/amd64).
type rawSockaddrRC struct {
	Family  uint16
	Bdaddr  [6]byte
	Channel uint8
	Pad     uint8
}

func main() {
	macStr := flag.String("mac", "2C:F8:EC:6F:10:65", "Head-unit Classic Bluetooth MAC address")
	uuidStr := flag.String("uuid", "9f4c2a10-7b3e-4d5a-9c81-3e2f1a0b5c7f", "Target RFCOMM SDP service UUID")
	srcAddr := flag.String("src", "127.0.0.1:12346", "Local aa-proxy-rs MPEG-TS cluster tap TCP address")
	fixedCh := flag.Int("channel", 0, "Optional fixed RFCOMM channel (0 = auto-discover via L2CAP SDP)")
	flag.Parse()

	bdaddr, err := parseBdaddr(*macStr)
	if err != nil {
		log.Fatalf("invalid -mac %q: %v", *macStr, err)
	}
	uuidBytes, err := parseUUID128(*uuidStr)
	if err != nil {
		log.Fatalf("invalid -uuid %q: %v", *uuidStr, err)
	}

	log.SetFlags(log.LstdFlags | log.Lmicroseconds)
	log.Printf("radxa-bt-hud starting: src=%s target=%s uuid=%s", *srcAddr, strings.ToUpper(*macStr), *uuidStr)

	for {
		if err := runSourceLoop(*srcAddr, bdaddr, uuidBytes, *fixedCh); err != nil {
			log.Printf("source loop ended: %v", err)
		}
		time.Sleep(2 * time.Second)
	}
}

// runSourceLoop connects to aa-proxy-rs's local TCP media tap (127.0.0.1:12346),
// ignores idle null TS packets (PID 0x1FFF) without opening Bluetooth, and lazily
// opens an RFCOMM session to zeekr-shortcut-car as soon as real video packets flow.
func runSourceLoop(srcAddr string, bdaddr [6]byte, uuidBytes [16]byte, fixedCh int) error {
	conn, err := net.DialTimeout("tcp", srcAddr, 3*time.Second)
	if err != nil {
		return fmt.Errorf("dial %s: %w", srcAddr, err)
	}
	defer conn.Close()

	var (
		bt          *btSession
		cachedPat   []byte
		cachedPmt   []byte
		pmtPid      = -1
		lastActive  time.Time
		readBuf     = make([]byte, tsPacketSize*32)
		staging     = make([]byte, 0, tsPacketSize*64)
		batch       = make([]byte, 0, btChunkBytes)
		lastBtRetry time.Time
	)

	closeBt := func(reason string) {
		if bt != nil {
			log.Printf("closing BT RFCOMM session (%s)", reason)
			bt.Close()
			bt = nil
		}
		batch = batch[:0]
	}
	defer closeBt("source closed")

	for {
		_ = conn.SetReadDeadline(time.Now().Add(2 * time.Second))
		n, rerr := conn.Read(readBuf)
		if n > 0 {
			staging = append(staging, readBuf[:n]...)
			off := 0
			for len(staging)-off >= tsPacketSize {
				if staging[off] != tsSyncByte {
					idx := bytes.IndexByte(staging[off+1:], tsSyncByte)
					if idx < 0 {
						off = len(staging)
						break
					}
					off += 1 + idx
					if len(staging)-off < tsPacketSize {
						break
					}
				}
				pkt := staging[off : off+tsPacketSize]
				off += tsPacketSize

				pid := (int(pkt[1]&0x1F) << 8) | int(pkt[2])
				if pid == pidNull {
					continue
				}
				if pid == pidPat {
					cachedPat = append(cachedPat[:0], pkt...)
					if p := extractPmtPid(pkt); p > 0 {
						pmtPid = p
					}
					if bt != nil {
						batch = append(batch, pkt...)
					}
					continue
				}
				if pmtPid >= 0 && pid == pmtPid {
					cachedPmt = append(cachedPmt[:0], pkt...)
					if bt != nil {
						batch = append(batch, pkt...)
					}
					continue
				}

				// Active elementary stream (H.264 video) packet!
				lastActive = time.Now()
				if bt == nil {
					if time.Since(lastBtRetry) < 3*time.Second {
						continue
					}
					lastBtRetry = time.Now()
					sess, berr := openBtSession(bdaddr, uuidBytes, fixedCh, cachedPat, cachedPmt)
					if berr != nil {
						log.Printf("BT RFCOMM connect failed: %v", berr)
						continue
					}
					bt = sess
				}
				batch = append(batch, pkt...)
				if len(batch) >= btChunkBytes {
					if !bt.Enqueue(batch) {
						// Queue full or writer dead; if writer errored, drop session to reconnect cleanly.
						if bt.IsClosed() {
							closeBt("BT write error")
						}
					}
					batch = batch[:0]
				}
			}
			if off > 0 {
				copy(staging, staging[off:])
				staging = staging[:len(staging)-off]
			}
			// Flush remaining active batch promptly so low-fps frames never wait in batch.
			if bt != nil && len(batch) > 0 {
				bt.Enqueue(batch)
				batch = batch[:0]
				if bt.IsClosed() {
					closeBt("BT write error")
				}
			}
		}

		if bt != nil && !lastActive.IsZero() && time.Since(lastActive) >= idleCloseAfter {
			closeBt("stream idle 5s")
		}

		if rerr != nil {
			if ne, ok := rerr.(net.Error); ok && ne.Timeout() {
				continue
			}
			if errors.Is(rerr, io.EOF) {
				return nil
			}
			return rerr
		}
	}
}

type btSession struct {
	fd      int
	ch      chan []byte
	done    chan struct{}
	closed  chan struct{}
	dropped uint64
}

func openBtSession(bdaddr [6]byte, uuidBytes [16]byte, fixedCh int, pat, pmt []byte) (*btSession, error) {
	rfCh := uint8(fixedCh)
	if rfCh == 0 {
		ch, err := sdpFindRfcommChannel(bdaddr, uuidBytes)
		if err != nil {
			return nil, fmt.Errorf("SDP lookup: %w", err)
		}
		rfCh = ch
		log.Printf("SDP resolved RadxaHudStream -> RFCOMM channel %d", rfCh)
	}

	fd, err := dialRfcomm(bdaddr, rfCh)
	if err != nil {
		return nil, fmt.Errorf("RFCOMM ch %d connect: %w", rfCh, err)
	}

	// Send 6-byte RXTS preamble + cached PAT/PMT synchronously before starting stream pump.
	initBuf := make([]byte, 0, len(streamPreamble)+len(pat)+len(pmt))
	initBuf = append(initBuf, streamPreamble...)
	initBuf = append(initBuf, pat...)
	initBuf = append(initBuf, pmt...)
	if err := writeAllFd(fd, initBuf); err != nil {
		_ = syscall.Close(fd)
		return nil, fmt.Errorf("write preamble: %w", err)
	}

	log.Printf("BT RFCOMM connected (ch=%d, init=%dB)", rfCh, len(initBuf))
	s := &btSession{
		fd:     fd,
		ch:     make(chan []byte, btQueueChunks),
		done:   make(chan struct{}),
		closed: make(chan struct{}),
	}
	go s.writerLoop()
	return s, nil
}

func (s *btSession) Enqueue(chunk []byte) bool {
	if s.IsClosed() {
		return false
	}
	cp := make([]byte, len(chunk))
	copy(cp, chunk)
	select {
	case s.ch <- cp:
		return true
	default:
		// Bounded queue full: drop one oldest chunk to keep HUD low-latency.
		select {
		case <-s.ch:
			s.dropped++
		default:
		}
		select {
		case s.ch <- cp:
			return true
		default:
			s.dropped++
			return false
		}
	}
}

func (s *btSession) IsClosed() bool {
	select {
	case <-s.closed:
		return true
	default:
		return false
	}
}

func (s *btSession) Close() {
	select {
	case <-s.done:
	default:
		close(s.done)
	}
	_ = syscall.Close(s.fd)
	<-s.closed
}

func (s *btSession) writerLoop() {
	defer close(s.closed)
	var (
		bytesWin   uint64
		winStart   = time.Now()
		lastDrops  uint64
	)
	for {
		select {
		case <-s.done:
			return
		case data := <-s.ch:
			if err := writeAllFd(s.fd, data); err != nil {
				log.Printf("BT RFCOMM write ended: %v", err)
				_ = syscall.Close(s.fd)
				return
			}
			bytesWin += uint64(len(data))
			if elapsed := time.Since(winStart); elapsed >= 15*time.Second {
				kbps := (float64(bytesWin) * 8.0) / (elapsed.Seconds() * 1000.0)
				d := s.dropped - lastDrops
				lastDrops = s.dropped
				log.Printf("BT HUD stream: %.0f kbps (%.1f KB/s), dropped_chunks=%d", kbps, kbps/8.0, d)
				bytesWin = 0
				winStart = time.Now()
			}
		}
	}
}

func writeAllFd(fd int, data []byte) error {
	for len(data) > 0 {
		n, err := syscall.Write(fd, data)
		if err != nil {
			if errors.Is(err, syscall.EINTR) {
				continue
			}
			return err
		}
		if n <= 0 {
			return io.ErrShortWrite
		}
		data = data[n:]
	}
	return nil
}

// ------------------------------------------------------------------ Linux BlueZ L2CAP SDP + RFCOMM

func dialRfcomm(bdaddr [6]byte, channel uint8) (int, error) {
	fd, err := syscall.Socket(afBluetooth, syscall.SOCK_STREAM, btProtoRfcomm)
	if err != nil {
		return -1, err
	}
	// Request BT_SECURITY_MEDIUM (encrypted link) to match Android's listenUsingRfcommWithServiceRecord.
	sec := [2]byte{btSecurityMedium, 0}
	_, _, errno := syscall.Syscall6(
		syscall.SYS_SETSOCKOPT,
		uintptr(fd),
		uintptr(solBluetooth),
		uintptr(btSecurityOpt),
		uintptr(unsafe.Pointer(&sec[0])),
		uintptr(len(sec)),
		0,
	)
	if errno != 0 {
		log.Printf("warning: BT_SECURITY setsockopt errno=%v (continuing)", errno)
	}

	tv := syscall.Timeval{Sec: 8, Usec: 0}
	_ = syscall.SetsockoptTimeval(fd, syscall.SOL_SOCKET, syscall.SO_SNDTIMEO, &tv)

	sa := rawSockaddrRC{
		Family:  afBluetooth,
		Bdaddr:  bdaddr,
		Channel: channel,
	}
	_, _, errno = syscall.Syscall(
		syscall.SYS_CONNECT,
		uintptr(fd),
		uintptr(unsafe.Pointer(&sa)),
		uintptr(unsafe.Sizeof(sa)),
	)
	if errno != 0 {
		_ = syscall.Close(fd)
		return -1, errno
	}
	return fd, nil
}

func sdpFindRfcommChannel(bdaddr [6]byte, uuidBytes [16]byte) (uint8, error) {
	fd, err := syscall.Socket(afBluetooth, syscall.SOCK_SEQPACKET, btProtoL2cap)
	if err != nil {
		return 0, fmt.Errorf("l2cap socket: %w", err)
	}
	defer syscall.Close(fd)

	tv := syscall.Timeval{Sec: 6, Usec: 0}
	_ = syscall.SetsockoptTimeval(fd, syscall.SOL_SOCKET, syscall.SO_RCVTIMEO, &tv)
	_ = syscall.SetsockoptTimeval(fd, syscall.SOL_SOCKET, syscall.SO_SNDTIMEO, &tv)

	sa := rawSockaddrL2{
		Family: afBluetooth,
		Psm:    sdpPsm,
		Bdaddr: bdaddr,
	}
	_, _, errno := syscall.Syscall(
		syscall.SYS_CONNECT,
		uintptr(fd),
		uintptr(unsafe.Pointer(&sa)),
		uintptr(unsafe.Sizeof(sa)),
	)
	if errno != 0 {
		return 0, fmt.Errorf("l2cap connect: %w", errno)
	}

	var (
		allAttrBytes []byte
		contState    []byte
		txnID        uint16 = 1
		respBuf             = make([]byte, 2048)
	)
	for round := 0; round < 8; round++ {
		req := buildSdpServiceSearchAttrReq(txnID, uuidBytes, contState)
		txnID++
		if err := writeAllFd(fd, req); err != nil {
			return 0, fmt.Errorf("sdp write: %w", err)
		}
		n, err := syscall.Read(fd, respBuf)
		if err != nil {
			return 0, fmt.Errorf("sdp read: %w", err)
		}
		chunk, nextCont, err := parseSdpServiceSearchAttrResp(respBuf[:n])
		if err != nil {
			return 0, err
		}
		allAttrBytes = append(allAttrBytes, chunk...)
		if len(nextCont) == 0 {
			break
		}
		contState = nextCont
	}

	ch, ok := extractRfcommChannelFromSdpAttrs(allAttrBytes)
	if !ok {
		return 0, fmt.Errorf("RadxaHudStream RFCOMM channel not found in SDP response (%d bytes)", len(allAttrBytes))
	}
	return ch, nil
}

// buildSdpServiceSearchAttrReq constructs an Android/MBUX-compatible SDP
// ServiceSearchAttributeRequest (PDU 0x06) querying all attributes (0x0000..0xFFFF)
// for a 128-bit service UUID.
func buildSdpServiceSearchAttrReq(txnID uint16, uuidBytes [16]byte, contState []byte) []byte {
	var params bytes.Buffer
	// ServiceSearchPattern: DE Sequence (0x35, len 17) -> UUID128 (0x1C + 16 bytes)
	params.WriteByte(0x35)
	params.WriteByte(17)
	params.WriteByte(0x1C)
	params.Write(uuidBytes[:])

	// MaximumAttributeByteCount = 0x03F0
	params.WriteByte(byte(sdpMaxAttrBytes >> 8))
	params.WriteByte(byte(sdpMaxAttrBytes & 0xFF))

	// AttributeIDList: DE Sequence (0x35, len 5) -> uint32 range 0x0000..0xFFFF (0x0A + 4 bytes)
	params.WriteByte(0x35)
	params.WriteByte(5)
	params.WriteByte(0x0A)
	params.Write([]byte{0x00, 0x00, 0xFF, 0xFF})

	// ContinuationState: 1-byte length + bytes
	params.WriteByte(byte(len(contState)))
	params.Write(contState)

	p := params.Bytes()
	out := make([]byte, 5+len(p))
	out[0] = sdpPduServiceSearchAttrRq
	binary.BigEndian.PutUint16(out[1:3], txnID)
	binary.BigEndian.PutUint16(out[3:5], uint16(len(p)))
	copy(out[5:], p)
	return out
}

func parseSdpServiceSearchAttrResp(pkt []byte) (attrChunk []byte, contState []byte, err error) {
	if len(pkt) < 5 {
		return nil, nil, fmt.Errorf("short SDP header (%d bytes)", len(pkt))
	}
	pduID := pkt[0]
	paramLen := int(binary.BigEndian.Uint16(pkt[3:5]))
	if 5+paramLen > len(pkt) {
		return nil, nil, fmt.Errorf("truncated SDP params (want %d, got %d)", paramLen, len(pkt)-5)
	}
	params := pkt[5 : 5+paramLen]
	if pduID == sdpPduErrorResp {
		return nil, nil, fmt.Errorf("SDP ErrorResponse: %x", params)
	}
	if pduID != sdpPduServiceSearchAttrRp {
		return nil, nil, fmt.Errorf("unexpected SDP PDU 0x%02x", pduID)
	}
	if len(params) < 3 {
		return nil, nil, fmt.Errorf("short SDP response params (%d bytes)", len(params))
	}
	listByteCount := int(binary.BigEndian.Uint16(params[0:2]))
	if 2+listByteCount+1 > len(params) {
		return nil, nil, fmt.Errorf("invalid SDP AttributeListsByteCount %d", listByteCount)
	}
	attrChunk = params[2 : 2+listByteCount]
	contLen := int(params[2+listByteCount])
	if contLen > 0 {
		if 2+listByteCount+1+contLen > len(params) {
			return nil, nil, fmt.Errorf("truncated SDP ContinuationState")
		}
		contState = append([]byte(nil), params[3+listByteCount:3+listByteCount+contLen]...)
	}
	return attrChunk, contState, nil
}

// extractRfcommChannelFromSdpAttrs scans SDP AttributeLists bytes for the standard
// RFCOMM protocol descriptor element: UUID16(0x0003) [0x19 0x00 0x03] followed by
// uint8(channel) [0x08 <1..30>].
func extractRfcommChannelFromSdpAttrs(data []byte) (uint8, bool) {
	for i := 0; i+4 < len(data); i++ {
		if data[i] == 0x19 && data[i+1] == 0x00 && data[i+2] == 0x03 && data[i+3] == 0x08 {
			ch := data[i+4]
			if ch >= 1 && ch <= 30 {
				return ch, true
			}
		}
	}
	return 0, false
}

// extractPmtPid extracts the first non-zero program PMT PID from a 188-byte PAT packet.
func extractPmtPid(pkt []byte) int {
	if len(pkt) < tsPacketSize || (pkt[1]&0x40) == 0 {
		return -1
	}
	afc := (pkt[3] >> 4) & 0x03
	if afc == 0 || afc == 2 {
		return -1
	}
	pos := 4
	if afc == 3 {
		pos = 5 + int(pkt[4])
	}
	if pos >= tsPacketSize {
		return -1
	}
	ptr := int(pkt[pos])
	sec := pos + 1 + ptr
	if sec+12 > tsPacketSize || pkt[sec] != 0x00 {
		return -1
	}
	secLen := (int(pkt[sec+1]&0x0F) << 8) | int(pkt[sec+2])
	secEnd := sec + 3 + secLen - 4
	if secEnd > tsPacketSize {
		secEnd = tsPacketSize
	}
	for p := sec + 8; p+4 <= secEnd; p += 4 {
		prog := (int(pkt[p]) << 8) | int(pkt[p+1])
		pid := (int(pkt[p+2]&0x1F) << 8) | int(pkt[p+3])
		if prog != 0 && pid != 0 && pid != pidNull {
			return pid
		}
	}
	return -1
}

// parseBdaddr parses "AA:BB:CC:DD:EE:FF" into Linux BlueZ reversed byte order.
func parseBdaddr(mac string) ([6]byte, error) {
	var out [6]byte
	parts := strings.Split(strings.TrimSpace(mac), ":")
	if len(parts) != 6 {
		return out, fmt.Errorf("expected 6 colon-separated hex bytes")
	}
	for i := 0; i < 6; i++ {
		b, err := hex.DecodeString(parts[i])
		if err != nil || len(b) != 1 {
			return out, fmt.Errorf("bad octet %q", parts[i])
		}
		out[5-i] = b[0] // BlueZ stores BDADDR LSB-first!
	}
	return out, nil
}

func parseUUID128(s string) ([16]byte, error) {
	var out [16]byte
	clean := strings.ReplaceAll(strings.TrimSpace(s), "-", "")
	b, err := hex.DecodeString(clean)
	if err != nil || len(b) != 16 {
		return out, fmt.Errorf("expected 128-bit UUID")
	}
	copy(out[:], b)
	return out, nil
}

// Sanity check struct sizes at init time on target arch.
func init() {
	if unsafe.Sizeof(rawSockaddrL2{}) != 14 {
		fmt.Fprintf(os.Stderr, "unexpected sockaddr_l2 size: %d\n", unsafe.Sizeof(rawSockaddrL2{}))
		os.Exit(2)
	}
	if unsafe.Sizeof(rawSockaddrRC{}) != 10 {
		fmt.Fprintf(os.Stderr, "unexpected sockaddr_rc size: %d\n", unsafe.Sizeof(rawSockaddrRC{}))
		os.Exit(2)
	}
}
