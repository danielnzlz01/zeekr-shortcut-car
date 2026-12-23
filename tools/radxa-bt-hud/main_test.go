package main

import (
	"bytes"
	"encoding/binary"
	"testing"
)

func TestParseBdaddrReversedForBlueZ(t *testing.T) {
	got, err := parseBdaddr("2C:F8:EC:6F:10:65")
	if err != nil {
		t.Fatalf("unexpected err: %v", err)
	}
	want := [6]byte{0x65, 0x10, 0x6F, 0xEC, 0xF8, 0x2C}
	if got != want {
		t.Fatalf("got %x, want %x", got, want)
	}
}

func TestSdpRequestAndResponseRfcommExtraction(t *testing.T) {
	uuidBytes, err := parseUUID128("9f4c2a10-7b3e-4d5a-9c81-3e2f1a0b5c7f")
	if err != nil {
		t.Fatalf("uuid parse: %v", err)
	}
	req := buildSdpServiceSearchAttrReq(1, uuidBytes, nil)
	if req[0] != sdpPduServiceSearchAttrRq {
		t.Fatalf("bad pdu id 0x%02x", req[0])
	}
	if !bytes.Contains(req, uuidBytes[:]) {
		t.Fatalf("request missing 128-bit UUID")
	}

	// Build synthetic SDP ServiceSearchAttributeResponse with ProtocolDescriptorList -> RFCOMM ch 25
	attrs := []byte{
		0x35, 0x11, // Outer list
		0x35, 0x0F, // Service record
		0x09, 0x00, 0x04, // Attr 0x0004 (ProtocolDescriptorList)
		0x35, 0x0A,
		0x35, 0x03, 0x19, 0x01, 0x00, // L2CAP
		0x35, 0x05, 0x19, 0x00, 0x03, 0x08, 25, // RFCOMM ch 25
	}
	params := make([]byte, 2+len(attrs)+1)
	binary.BigEndian.PutUint16(params[0:2], uint16(len(attrs)))
	copy(params[2:], attrs)
	params[2+len(attrs)] = 0 // no continuation

	resp := make([]byte, 5+len(params))
	resp[0] = sdpPduServiceSearchAttrRp
	binary.BigEndian.PutUint16(resp[1:3], 1)
	binary.BigEndian.PutUint16(resp[3:5], uint16(len(params)))
	copy(resp[5:], params)

	chunk, cont, err := parseSdpServiceSearchAttrResp(resp)
	if err != nil {
		t.Fatalf("parse resp: %v", err)
	}
	if len(cont) != 0 {
		t.Fatalf("expected empty continuation, got %x", cont)
	}
	ch, ok := extractRfcommChannelFromSdpAttrs(chunk)
	if !ok || ch != 25 {
		t.Fatalf("got ch=%d ok=%v, want ch=25", ch, ok)
	}
}

func TestExtractPmtPidFromPat(t *testing.T) {
	pkt := make([]byte, tsPacketSize)
	for i := range pkt {
		pkt[i] = 0xFF
	}
	pkt[0] = tsSyncByte
	pkt[1] = 0x40 // PUSI=1, PID=0
	pkt[2] = 0x00
	pkt[3] = 0x10 // payload only
	pkt[4] = 0x00 // pointer_field
	sec := []byte{
		0x00, 0xB0, 0x0D, 0x00, 0x01, 0xC1, 0x00, 0x00,
		0x00, 0x01, 0xF0, 0x00, // program 1 -> PMT PID 0x1000
		0x00, 0x00, 0x00, 0x00,
	}
	copy(pkt[5:], sec)
	if pid := extractPmtPid(pkt); pid != 0x1000 {
		t.Fatalf("got pmt pid 0x%x, want 0x1000", pid)
	}
}
