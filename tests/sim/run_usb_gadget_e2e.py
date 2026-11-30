#!/usr/bin/env python3
import array
import fcntl
import os
import struct
import subprocess
import sys
import time
from pathlib import Path

USBDEVFS_CLAIMINTERFACE = 0x8004550F
USBDEVFS_RELEASEINTERFACE = 0x80045510
USBDEVFS_BULK = 0xC0185502


def find_rp2040_bootsel_node() -> tuple[str, int, int]:
    sys_usb = Path("/sys/bus/usb/devices")
    for dev in sorted(sys_usb.iterdir()):
        vid_f = dev / "idVendor"
        pid_f = dev / "idProduct"
        bus_f = dev / "busnum"
        dev_f = dev / "devnum"
        if not (vid_f.exists() and pid_f.exists() and bus_f.exists() and dev_f.exists()):
            continue
        vid = int(vid_f.read_text().strip(), 16)
        pid = int(pid_f.read_text().strip(), 16)
        if vid == 0x2E8A and pid == 0x0003:
            bus = int(bus_f.read_text().strip())
            addr = int(dev_f.read_text().strip())
            node = f"/dev/bus/usb/{bus:03d}/{addr:03d}"
            ep_out, ep_in = 0x01, 0x81
            for ep_dir in dev.glob("*:1.0/ep_*"):
                addr_f = ep_dir / "bEndpointAddress"
                type_f = ep_dir / "bmAttributes"
                if addr_f.exists() and type_f.exists():
                    ep_addr = int(addr_f.read_text().strip(), 16)
                    ep_attr = int(type_f.read_text().strip(), 16) & 0x03
                    if ep_attr == 2:
                        if ep_addr & 0x80:
                            ep_in = ep_addr
                        else:
                            ep_out = ep_addr
            return node, ep_out, ep_in
    raise RuntimeError("Virtual RP2040 BOOTSEL (0x2e8a:0x0003) not found in /sys/bus/usb/devices")


def usb_bulk(fd: int, ep: int, data: bytearray, timeout_ms: int = 5000) -> int:
    buf = array.array("B", data)
    addr, length = buf.buffer_info()
    # struct usbdevfs_bulktransfer { unsigned int ep; unsigned int len; unsigned int timeout; void *data; }
    ioctl_arg = struct.pack("III P".replace(" ", ""), ep, length, timeout_ms, addr)
    res = fcntl.ioctl(fd, USBDEVFS_BULK, ioctl_arg)
    data[:res] = buf[:res]
    return res


def scsi_rw10(fd: int, ep_out: int, ep_in: int, tag: int, write: bool, lba: int, blocks: int, payload: bytearray):
    opcode = 0x2A if write else 0x28
    flags = 0x00 if write else 0x80
    xfer_len = blocks * 512
    cb = struct.pack(">BBIBBH", opcode, 0, lba, 0, blocks, 0) + b"\x00" * 6
    cbw = struct.pack("<IIIBBB", 0x43425355, tag, xfer_len, flags, 0, 10) + cb
    assert usb_bulk(fd, ep_out, bytearray(cbw)) == 31
    if write:
        assert usb_bulk(fd, ep_out, payload) == xfer_len
    else:
        assert usb_bulk(fd, ep_in, payload) == xfer_len
    csw = bytearray(13)
    assert usb_bulk(fd, ep_in, csw) == 13
    sig, rtag, residue, status = struct.unpack("<IIIB", csw)
    assert sig == 0x53425355 and rtag == tag and status == 0, f"Bad CSW: {sig:#x} tag={rtag} status={status}"


def main():
    work_dir = Path(os.environ["SIM_WORK_DIR"])
    artifacts_dir = Path(os.environ["ARTIFACTS_DIR"])
    uf2_path = artifacts_dir / "custom_dumper.uf2"
    img_path = work_dir / "rpi_rp2_bootsel.img"

    uf2_bytes = uf2_path.read_bytes()
    assert len(uf2_bytes) % 512 == 0 and len(uf2_bytes) > 0
    num_sectors = len(uf2_bytes) // 512

    node, ep_out, ep_in = find_rp2040_bootsel_node()
    print(f"[usb-gadget] Found virtual RP2040 BOOTSEL at {node} (OUT={ep_out:#x}, IN={ep_in:#x})", flush=True)

    fd = os.open(node, os.O_RDWR)
    try:
        fcntl.ioctl(fd, USBDEVFS_CLAIMINTERFACE, struct.pack("I", 0))
        try:
            # Read MBR / VBR sector 0 to locate FAT16 root directory & data cluster start
            sec0 = bytearray(512)
            scsi_rw10(fd, ep_out, ep_in, 1, False, 0, 1, sec0)
            bytes_per_sec, sec_per_clus, rsvd_secs, num_fats, root_entries = struct.unpack_from("<HBHBH", sec0, 11)
            fat_secs = struct.unpack_from("<H", sec0, 22)[0]
            assert bytes_per_sec == 512
            fat_lba = rsvd_secs
            root_lba = fat_lba + (num_fats * fat_secs)
            root_secs = (root_entries * 32 + 511) // 512
            data_lba = root_lba + root_secs

            # Write UF2 payload starting at cluster 2 (data_lba)
            scsi_rw10(fd, ep_out, ep_in, 2, True, data_lba, num_sectors, bytearray(uf2_bytes))

            # Update FAT16 chain for clusters 2 .. 2 + clusters_needed - 1
            clusters_needed = (num_sectors + sec_per_clus - 1) // sec_per_clus
            fat_buf = bytearray(fat_secs * 512)
            scsi_rw10(fd, ep_out, ep_in, 3, False, fat_lba, fat_secs, fat_buf)
            for c in range(2, 2 + clusters_needed):
                nxt = 0xFFFF if c == (2 + clusters_needed - 1) else (c + 1)
                struct.pack_into("<H", fat_buf, c * 2, nxt)
            scsi_rw10(fd, ep_out, ep_in, 4, True, fat_lba, fat_secs, fat_buf)
            scsi_rw10(fd, ep_out, ep_in, 5, True, fat_lba + fat_secs, fat_secs, fat_buf)

            # Write 8.3 directory entry for FW.UF2 in root directory
            root_buf = bytearray(root_secs * 512)
            scsi_rw10(fd, ep_out, ep_in, 6, False, root_lba, root_secs, root_buf)
            slot = None
            for off in range(0, len(root_buf), 32):
                if root_buf[off] in (0x00, 0xE5):
                    slot = off
                    break
            assert slot is not None, "No free FAT16 root directory slot"
            entry = struct.pack(
                "<8s3sBBBHHHHHHHI",
                b"FW      ",
                b"UF2",
                0x20,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                2,
                len(uf2_bytes),
            )
            root_buf[slot : slot + 32] = entry
            scsi_rw10(fd, ep_out, ep_in, 7, True, root_lba, root_secs, root_buf)
            print(f"[usb-gadget] Flashed {len(uf2_bytes)} bytes ({num_sectors} sectors) via USBDEVFS_BULK SCSI WRITE(10)", flush=True)
        finally:
            fcntl.ioctl(fd, USBDEVFS_RELEASEINTERFACE, struct.pack("I", 0))
    finally:
        os.close(fd)

    # Verify via mtools (mdir / mcopy) that FW.UF2 inside rpi_rp2_bootsel.img matches custom_dumper.uf2 byte-for-byte
    out_check = work_dir / "readback_fw.uf2"
    subprocess.run(["mdir", "-i", str(img_path), "::"], check=True)
    subprocess.run(["mcopy", "-o", "-i", str(img_path), "::FW.UF2", str(out_check)], check=True)
    assert out_check.read_bytes() == uf2_bytes, "Readback UF2 mismatch!"
    print("[usb-gadget] Verified byte-for-byte UF2 match on RPI-RP2 FAT16 image!", flush=True)


if __name__ == "__main__":
    main()
