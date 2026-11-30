#!/usr/bin/env python3
"""
Virtual Auroxin v2.1 RP2040 Device Simulator (USB/IP TCP Server)
Simulates:
  1) RP2040 ROM Bootloader (VID 0x2E8A, PID 0x0003) Mass Storage BOT SCSI WRITE(10)
     - Receives 512-byte UF2 blocks from Android NativeUsbBridge.flashBootselUf2()
     - Verifies UF2 magic + RP2040 family ID (0xE48BFF56)
     - Saves flashed firmware image and transitions device to Auroxin CFW (0x4A64)
  2) Auroxin v2.1 Custom Firmware (VID 0x2E8A, PID 0x4A64) TinyUSB Vendor Bulk
     - Enforces /WE (GPIO 18) locked by default (we_armed = 0)
     - Supports CART_STATE_NONE (0) and CART_STATE_IDENTIFIED (2) with 64MB CFI NOR + N64 ROM
     - Handles CMD_GET_INFO (0x01), CMD_VERIFY_ORIGINAL (0x02), CMD_PROBE_FLASH (0x03),
       CMD_READ_RANGE (0x04), CMD_ARM_WRITE (0x10), CMD_DISARM_WRITE (0x11),
       and CMD_REBOOT_BOOTSEL (0x7F)
"""

import argparse
import json
import os
import socket
import struct
import sys
import threading
import time
import zlib
from pathlib import Path

# USB/IP protocol constants (version 1.1.1 = 0x0111)
USBIP_VERSION = 0x0111
OP_REQ_DEVLIST = 0x8005
OP_REP_DEVLIST = 0x0005
OP_REQ_IMPORT = 0x8003
OP_REP_IMPORT = 0x0003
USBIP_CMD_SUBMIT = 0x00000001
USBIP_RET_SUBMIT = 0x00000003
USBIP_CMD_UNLINK = 0x00000002
USBIP_RET_UNLINK = 0x00000004

VID_RPI = 0x2E8A
PID_BOOTSEL = 0x0003
PID_CFW = 0x4A64

N64P_MAGIC = 0x4E363450
N64P_VERSION = 1
N64P_ARM_MAGIC = 0x4E363457

CMD_GET_INFO = 0x01
CMD_VERIFY_ORIGINAL = 0x02
CMD_PROBE_FLASH = 0x03
CMD_READ_RANGE = 0x04
CMD_ARM_WRITE = 0x10
CMD_DISARM_WRITE = 0x11
CMD_REBOOT_BOOTSEL = 0x7F

UF2_MAGIC_START0 = 0x0A324655
UF2_MAGIC_START1 = 0x9E5D5157
UF2_MAGIC_END = 0x0AB16F30
RP2040_FAMILY_ID = 0xE48BFF56


def build_n64_rom_image(size_bytes: int = 65536) -> bytes:
    rom = bytearray(size_bytes)
    # Standard big-endian .z64 magic 80 37 12 40
    rom[0:4] = b"\x80\x37\x12\x40"
    # Clock rate, PC, release
    struct.pack_into(">III", rom, 4, 0x0000000F, 0x80000400, 0x00001449)
    # CRC1 / CRC2
    struct.pack_into(">II", rom, 16, 0xA1B2C3D4, 0x11223344)
    # Title (20 bytes at 0x20)
    title = b"AUROX V2.1 SIM CART "
    rom[0x20:0x34] = title[:20]
    # Game code 'NSME' + version
    rom[0x3B:0x40] = b"NSME\x00"
    # Simulated IPL3 bootcode pattern
    for i in range(0x40, min(size_bytes, 0x1000)):
        rom[i] = (i * 13 + 0x5A) & 0xFF
    return bytes(rom)


class AuroxVirtualDevice:
    def __init__(self, state_dir: Path, initial_mode: str = "bootsel", cart_inserted: bool = False):
        self.state_dir = state_dir
        self.state_dir.mkdir(parents=True, exist_ok=True)
        self.mode = initial_mode  # "bootsel" or "cfw"
        self.cart_inserted = cart_inserted
        self.we_armed = 0
        self.arm_deadline = 0.0
        self.flashed_blocks = {}
        self.expected_total_blocks = 0
        self.flashed_uf2_path = self.state_dir / "flashed_from_android.uf2"
        self.rom_data = build_n64_rom_image(65536)
        self.header_crc = zlib.crc32(self.rom_data[:64]) & 0xFFFFFFFF
        self.pending_csw = None
        self.pending_vendor_rsp = None
        self.lock = threading.Lock()
        self._write_status_file()

    def _write_status_file(self):
        status = {
            "mode": self.mode,
            "vid": f"0x{VID_RPI:04X}",
            "pid": f"0x{self.current_pid:04X}",
            "cart_inserted": self.cart_inserted,
            "we_armed": self.we_armed,
            "flashed_blocks": len(self.flashed_blocks),
            "expected_total_blocks": self.expected_total_blocks,
            "header_crc": f"0x{self.header_crc:08X}",
        }
        (self.state_dir / "sim_state.json").write_text(json.dumps(status, indent=2))

    @property
    def current_pid(self) -> int:
        return PID_BOOTSEL if self.mode == "bootsel" else PID_CFW

    def check_arm_timeout(self):
        if self.we_armed and time.monotonic() > self.arm_deadline:
            self.we_armed = 0
            self._write_status_file()

    def build_descriptors(self):
        # Device Descriptor (18 bytes)
        if self.mode == "bootsel":
            dev_desc = struct.pack(
                "<BBHBBBBHHHBBBB",
                18, 1, 0x0110, 0x00, 0x00, 0x00, 64,
                VID_RPI, PID_BOOTSEL, 0x0100, 1, 2, 3, 1
            )
            # Config (9) + Interface MSC (9) + EP OUT 0x03 (7) + EP IN 0x84 (7) = 32 bytes
            cfg = struct.pack("<BBHBBBBB", 9, 2, 32, 1, 1, 0, 0x80, 50)
            intf = struct.pack("<BBBBBBBBB", 9, 4, 0, 0, 2, 0x08, 0x06, 0x50, 0)
            ep_out = struct.pack("<BBBBHB", 7, 5, 0x03, 0x02, 64, 0)
            ep_in = struct.pack("<BBBBHB", 7, 5, 0x84, 0x02, 64, 0)
            full_cfg = cfg + intf + ep_out + ep_in
            strings = {
                0: b"\x04\x03\x09\x04",
                1: "Raspberry Pi".encode("utf-16le"),
                2: "RP2 Boot".encode("utf-16le"),
                3: "E0C9125B0D9B".encode("utf-16le"),
            }
        else:
            dev_desc = struct.pack(
                "<BBHBBBBHHHBBBB",
                18, 1, 0x0110, 0x00, 0x00, 0x00, 64,
                VID_RPI, PID_CFW, 0x0210, 1, 2, 3, 1
            )
            # Config (9) + Interface Vendor (9) + EP OUT 0x01 (7) + EP IN 0x81 (7) = 32 bytes
            cfg = struct.pack("<BBHBBBBB", 9, 2, 32, 1, 1, 0, 0x80, 50)
            intf = struct.pack("<BBBBBBBBB", 9, 4, 0, 0, 2, 0xFF, 0x00, 0x00, 0)
            ep_out = struct.pack("<BBBBHB", 7, 5, 0x01, 0x02, 64, 0)
            ep_in = struct.pack("<BBBBHB", 7, 5, 0x81, 0x02, 64, 0)
            full_cfg = cfg + intf + ep_out + ep_in
            strings = {
                0: b"\x04\x03\x09\x04",
                1: "Aurox Addon CFW".encode("utf-16le"),
                2: "Auroxin v2.1 N64 Dumper".encode("utf-16le"),
                3: "AUROX21SIM01".encode("utf-16le"),
            }
        return dev_desc, full_cfg, strings

    def handle_control(self, setup: bytes, out_data: bytes):
        bmRequestType, bRequest, wValue, wIndex, wLength = struct.unpack("<BBHHH", setup)
        dev_desc, full_cfg, strings = self.build_descriptors()
        # Standard GET_DESCRIPTOR
        if (bmRequestType & 0x7F) == 0x00 and bRequest == 0x06:
            desc_type = (wValue >> 8) & 0xFF
            desc_idx = wValue & 0xFF
            if desc_type == 1:
                return 0, dev_desc[:wLength]
            if desc_type == 2:
                return 0, full_cfg[:wLength]
            if desc_type == 3:
                if desc_idx == 0:
                    return 0, strings[0][:wLength]
                if desc_idx not in strings:
                    return -32, b""
                raw = strings[desc_idx]
                pkt = bytes([len(raw) + 2, 3]) + raw
                return 0, pkt[:wLength]
            # Stall unsupported descriptors (e.g. Device Qualifier 0x06, BOS 0x0F) with -EPIPE (-32)
            return -32, b""
        # SET_ADDRESS (0x05), SET_CONFIGURATION (0x09), SET_INTERFACE (0x0B), CLEAR_FEATURE (0x01)
        return 0, b""

    def handle_bootsel_bulk_out(self, data: bytes):
        # 31-byte USB MSC CBW ("USBC" = 0x43425355)
        if len(data) >= 31 and data[:4] == b"USBC":
            sig, tag, xfer_len, flags, lun, cb_len = struct.unpack("<IIIBBB", data[:15])
            scsi_op = data[15]
            csw_status = 0
            if scsi_op == 0x2A and len(data) >= 31 + 512:
                uf2 = data[31:31 + 512]
                m0, m1, flags_u, target_addr, payload_size, blk_no, num_blks, fam_id = struct.unpack(
                    "<IIIIIIII", uf2[:32]
                )
                m_end, = struct.unpack("<I", uf2[508:512])
                if m0 == UF2_MAGIC_START0 and m1 == UF2_MAGIC_START1 and m_end == UF2_MAGIC_END and fam_id == RP2040_FAMILY_ID:
                    self.flashed_blocks[blk_no] = uf2
                    self.expected_total_blocks = num_blks
                else:
                    csw_status = 1
            self.pending_csw = struct.pack("<IIIB", 0x53425355, tag, 0, csw_status)
            self._write_status_file()
        elif len(data) == 512:
            # Direct 512-byte UF2 block (if CBW and data arrive in separate URBs)
            m0, m1, flags_u, target_addr, payload_size, blk_no, num_blks, fam_id = struct.unpack(
                "<IIIIIIII", data[:32]
            )
            m_end, = struct.unpack("<I", data[508:512])
            if m0 == UF2_MAGIC_START0 and m1 == UF2_MAGIC_START1 and m_end == UF2_MAGIC_END and fam_id == RP2040_FAMILY_ID:
                self.flashed_blocks[blk_no] = data
                self.expected_total_blocks = num_blks
                self._write_status_file()

    def handle_bootsel_bulk_in(self) -> bytes:
        csw = self.pending_csw or struct.pack("<IIIB", 0x53425355, 1, 0, 0)
        self.pending_csw = None
        if self.expected_total_blocks > 0 and len(self.flashed_blocks) >= self.expected_total_blocks:
            # Persist reconstructed UF2 and simulate automatic RP2040 reboot into CFW
            ordered = b"".join(self.flashed_blocks[i] for i in sorted(self.flashed_blocks))
            self.flashed_uf2_path.write_bytes(ordered)
            self.mode = "cfw"
            self.we_armed = 0
            self._write_status_file()
        return csw

    def _pack_n64p_response(self, cmd: int, seq: int, payload: bytes) -> bytes:
        crc = zlib.crc32(payload) & 0xFFFFFFFF
        hdr = struct.pack("<IBBHII", N64P_MAGIC, N64P_VERSION, cmd, len(payload), seq, crc)
        return hdr + payload

    def handle_vendor_bulk_out(self, data: bytes):
        self.check_arm_timeout()
        if len(data) < 16:
            return
        magic, ver, cmd, plen, seq, pcrc = struct.unpack("<IBBHII", data[:16])
        payload = data[16:16 + plen]
        if magic != N64P_MAGIC or ver != N64P_VERSION or (zlib.crc32(payload) & 0xFFFFFFFF) != pcrc:
            self.pending_vendor_rsp = self._pack_n64p_response(cmd, seq, b"\x01")
            return

        if cmd == CMD_GET_INFO:
            cart_state = 2 if self.cart_inserted else 0
            hdr_crc = self.header_crc if self.cart_inserted else 0
            # status(1) + fw_maj(1), fw_min(1), fw_pat(1), hw_rev(1), cart_state(1), we_armed(1), reserved(6), hdr_crc(4) = 17 bytes
            body = struct.pack(
                "<BBBBBBB6sI",
                0, 0, 1, 0, 21, cart_state, self.we_armed, b"\x00" * 6, hdr_crc
            )
            self.pending_vendor_rsp = self._pack_n64p_response(cmd, seq, body)

        elif cmd == CMD_VERIFY_ORIGINAL:
            if not self.cart_inserted:
                body = struct.pack("<BBBB5sI", 2, 0, 0, 0, b"\x00" * 5, 0)
            else:
                # status=0, cart_state=2, is_orig=1, cfi_present=1, reserved(5), hdr_crc
                body = struct.pack("<BBBB5sI", 0, 2, 1, 1, b"\x00" * 5, self.header_crc)
            self.pending_vendor_rsp = self._pack_n64p_response(cmd, seq, body)

        elif cmd == CMD_PROBE_FLASH:
            if not self.cart_inserted:
                body = struct.pack("<BB3sII8s", 2, 0, b"\x00" * 3, 0, 0, b"\x00" * 8)
            else:
                # status=0, cfi_present=1, pad(3), cap=64MB, blk=128KB, jedec/extra(8)
                body = struct.pack(
                    "<BB3sII8s",
                    0, 1, b"\x00" * 3, 64 * 1024 * 1024, 128 * 1024, b"\x01\x7E\x22\x01\x00\x00\x00\x00"
                )
            self.pending_vendor_rsp = self._pack_n64p_response(cmd, seq, body)

        elif cmd == CMD_READ_RANGE:
            if not self.cart_inserted or len(payload) < 12:
                self.pending_vendor_rsp = self._pack_n64p_response(cmd, seq, b"\x02")
            else:
                region, _, _, _, offset, length = struct.unpack("<BBBBII", payload[:12])
                chunk = self.rom_data[offset:offset + length]
                self.pending_vendor_rsp = self._pack_n64p_response(cmd, seq, b"\x00" + chunk)

        elif cmd == CMD_ARM_WRITE:
            if not self.cart_inserted or len(payload) < 12:
                self.we_armed = 0
                self.pending_vendor_rsp = self._pack_n64p_response(cmd, seq, b"\x03")
            else:
                arm_magic, req_crc, timeout_ms = struct.unpack("<III", payload[:12])
                if arm_magic == N64P_ARM_MAGIC and req_crc == self.header_crc:
                    self.we_armed = 1
                    self.arm_deadline = time.monotonic() + (max(1000, min(timeout_ms, 30000)) / 1000.0)
                    self.pending_vendor_rsp = self._pack_n64p_response(cmd, seq, b"\x00")
                else:
                    self.we_armed = 0
                    self.pending_vendor_rsp = self._pack_n64p_response(cmd, seq, b"\x04")

        elif cmd == CMD_DISARM_WRITE:
            self.we_armed = 0
            self.pending_vendor_rsp = self._pack_n64p_response(cmd, seq, b"\x00")

        elif cmd == CMD_REBOOT_BOOTSEL:
            self.we_armed = 0
            self.mode = "bootsel"
            self.flashed_blocks.clear()
            self.expected_total_blocks = 0
            self.pending_vendor_rsp = self._pack_n64p_response(cmd, seq, b"\x00")

        else:
            self.pending_vendor_rsp = self._pack_n64p_response(cmd, seq, b"\xFF")

        self._write_status_file()

    def handle_vendor_bulk_in(self) -> bytes:
        rsp = self.pending_vendor_rsp or self._pack_n64p_response(CMD_GET_INFO, 0, b"\x00")
        self.pending_vendor_rsp = None
        return rsp


def recv_exact(conn: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk:
            raise EOFError("Socket closed")
        buf.extend(chunk)
    return bytes(buf)


def pack_usbip_device_entry(dev: AuroxVirtualDevice) -> bytes:
    path = b"/sys/devices/pci0000:00/0000:00:01.2/usb1/1-1".ljust(256, b"\x00")
    busid = b"1-1".ljust(32, b"\x00")
    # busnum=1, devnum=2, speed=2 (USB_SPEED_FULL 12Mbps), idVendor, idProduct, bcdDevice,
    # bDeviceClass, bDeviceSubClass, bDeviceProtocol, bConfigurationValue, bNumConfigurations, bNumInterfaces
    return path + busid + struct.pack(
        ">IIIHHHBBBBBB",
        1, 2, 2,
        VID_RPI, dev.current_pid, 0x0210,
        0x00, 0x00, 0x00, 1, 1, 1
    )


def handle_client(conn: socket.socket, dev: AuroxVirtualDevice):
    try:
        hdr = recv_exact(conn, 8)
        ver, code, status = struct.unpack(">HHI", hdr)
        if code == OP_REQ_DEVLIST:
            with dev.lock:
                entry = pack_usbip_device_entry(dev)
                intf = struct.pack("BBBB", 0x08 if dev.mode == "bootsel" else 0xFF, 0x06 if dev.mode == "bootsel" else 0x00, 0x50 if dev.mode == "bootsel" else 0x00, 0)
            rep = struct.pack(">HHII", USBIP_VERSION, OP_REP_DEVLIST, 0, 1) + entry + intf
            conn.sendall(rep)
            return

        if code == OP_REQ_IMPORT:
            busid = recv_exact(conn, 32)
            with dev.lock:
                entry = pack_usbip_device_entry(dev)
            rep = struct.pack(">HHI", USBIP_VERSION, OP_REP_IMPORT, 0) + entry
            conn.sendall(rep)

            # Enter URB command loop
            while True:
                cmd_hdr = recv_exact(conn, 48)
                command, seqnum, devid, direction, ep = struct.unpack(">IIIII", cmd_hdr[:20])
                tx_flags, tx_len, start_frame, num_iso, interval = struct.unpack(">IIIII", cmd_hdr[20:40])
                setup = cmd_hdr[40:48]

                if command == USBIP_CMD_UNLINK:
                    unlink_seq, = struct.unpack(">I", cmd_hdr[20:24])
                    ret = struct.pack(">IIIIIi16x", USBIP_RET_UNLINK, seqnum, 0, 0, 0, -104)
                    conn.sendall(ret)
                    continue

                if command != USBIP_CMD_SUBMIT:
                    break

                out_payload = b""
                if direction == 0 and tx_len > 0:
                    out_payload = recv_exact(conn, tx_len)

                in_payload = b""
                urb_status = 0
                with dev.lock:
                    if ep == 0:
                        urb_status, in_payload = dev.handle_control(setup, out_payload)
                    elif dev.mode == "bootsel":
                        if direction == 0:
                            dev.handle_bootsel_bulk_out(out_payload)
                        else:
                            in_payload = dev.handle_bootsel_bulk_in()
                    else:
                        if direction == 0:
                            dev.handle_vendor_bulk_out(out_payload)
                        else:
                            in_payload = dev.handle_vendor_bulk_in()

                actual_len = len(in_payload) if direction == 1 else tx_len
                ret_hdr = struct.pack(
                    ">IIIIIiIII8x",
                    USBIP_RET_SUBMIT, seqnum, 0, 0, 0,
                    urb_status, actual_len, 0, 0
                )
                conn.sendall(ret_hdr + (in_payload if direction == 1 else b""))
    except (EOFError, ConnectionResetError, BrokenPipeError):
        pass
    finally:
        conn.close()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=3240)
    parser.add_argument("--state-dir", required=True)
    parser.add_argument("--mode", choices=["bootsel", "cfw"], default="bootsel")
    parser.add_argument("--cart", action="store_true", help="Simulate seated N64 cartridge")
    args = parser.parse_args()

    state_dir = Path(args.state_dir)
    dev = AuroxVirtualDevice(state_dir=state_dir, initial_mode=args.mode, cart_inserted=args.cart)

    # Watch control file for dynamic cartridge insert/remove during CI test
    def control_watcher():
        ctrl_file = state_dir / "control.json"
        while True:
            if ctrl_file.exists():
                try:
                    cfg = json.loads(ctrl_file.read_text())
                    with dev.lock:
                        if "cart_inserted" in cfg:
                            dev.cart_inserted = bool(cfg["cart_inserted"])
                        if "mode" in cfg:
                            dev.mode = str(cfg["mode"])
                        dev._write_status_file()
                    ctrl_file.unlink(missing_ok=True)
                except Exception:
                    pass
            time.sleep(0.1)

    threading.Thread(target=control_watcher, daemon=True).start()

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", args.port))
    srv.listen(8)
    print(f"[aurox-sim] Listening on 127.0.0.1:{args.port} mode={dev.mode} cart={dev.cart_inserted}", flush=True)

    while True:
        conn, _ = srv.accept()
        threading.Thread(target=handle_client, args=(conn, dev), daemon=True).start()


if __name__ == "__main__":
    main()
