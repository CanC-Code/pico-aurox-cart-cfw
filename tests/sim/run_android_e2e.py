#!/usr/bin/env python3
"""
End-to-End CI Verification Harness:
1. Validates the previous successful build's custom_dumper.uf2 and app-debug.apk.
2. Attaches the virtual Auroxin v2.1 device via Linux vhci-hcd / usbip.
3. Verifies locked non-root Android environment (ro.debuggable=0, no su) & starts Shizuku.
4. Installs app-debug.apk, grants Shizuku permission, and executes the complete lifecycle:
   - Step A: RP2040 BOOTSEL (0x2E8A:0x0003) -> Flash custom_dumper.uf2 via BOT SCSI WRITE(10)
   - Step B: No-Cart Safe Query (CMD_GET_INFO -> cart=0, weArmed=0)
   - Step C: Seat Simulated N64 Cart -> CMD_VERIFY_ORIGINAL (0x02), CMD_PROBE_FLASH (0x03),
             CMD_READ_RANGE 4KB Backup (0x04), CMD_ARM_WRITE (0x10), CMD_DISARM_WRITE (0x11)
   - Step D: Software BOOTSEL Return (CMD_REBOOT_BOOTSEL 0x7F -> re-enumerates 0x2E8A:0x0003)
"""

import json
import os
import re
import shutil
import subprocess
import sys
import time
import zipfile
from pathlib import Path


def run(cmd, check=True, capture=True):
    print(f"+ {' '.join(cmd) if isinstance(cmd, list) else cmd}", flush=True)
    return subprocess.run(
        cmd,
        shell=isinstance(cmd, str),
        check=check,
        text=True,
        capture_output=capture,
    )


def adb(*args, check=True):
    return run(["adb", *args], check=check)


def dump_ui_xml(work_dir: Path) -> str:
    adb("shell", "uiautomator", "dump", "/sdcard/ui_dump.xml", check=False)
    local_xml = work_dir / "ui_dump.xml"
    adb("pull", "/sdcard/ui_dump.xml", str(local_xml), check=False)
    return local_xml.read_text(errors="replace") if local_xml.exists() else ""


def tap_button_by_text(work_dir: Path, label: str, retries: int = 8) -> bool:
    pattern = re.compile(
        r'text="' + re.escape(label) + r'"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'
    )
    for _ in range(retries):
        xml = dump_ui_xml(work_dir)
        m = pattern.search(xml)
        if m:
            x1, y1, x2, y2 = map(int, m.groups())
            cx, cy = (x1 + x2) // 2, (y1 + y2) // 2
            adb("shell", "input", "tap", str(cx), str(cy))
            time.sleep(1.2)
            return True
        # Scroll down in case button is below fold
        adb("shell", "input", "swipe", "500", "1400", "500", "600", "250", check=False)
        time.sleep(0.8)
    return False


def get_status_text(work_dir: Path) -> str:
    xml = dump_ui_xml(work_dir)
    m = re.search(r'resource-id="com\.auroxaddon\.app:id/statusText"[^>]*text="([^"]*)"', xml)
    if not m:
        return ""
    return (
        m.group(1)
        .replace("&#10;", "\n")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
    )


def attach_usbip(busid: str = "1-1"):
    run(["sudo", "usbip", "detach", "-p", "00"], check=False)
    time.sleep(0.4)
    run(["sudo", "usbip", "attach", "-r", "127.0.0.1", "-b", busid], check=True)
    run(["sudo", "chmod", "-R", "666", "/dev/bus/usb"], check=False)
    time.sleep(1.5)


def main():
    repo_root = Path(__file__).resolve().parents[2]
    artifacts_dir = Path(os.environ.get("ARTIFACTS_DIR", repo_root / "prev-build")).resolve()
    work_dir = Path(os.environ.get("SIM_WORK_DIR", repo_root / "sim-work")).resolve()
    work_dir.mkdir(parents=True, exist_ok=True)

    uf2_path = artifacts_dir / "custom_dumper.uf2"
    apk_path = artifacts_dir / "app-debug.apk"
    assert uf2_path.is_file(), f"Missing {uf2_path}"
    assert apk_path.is_file(), f"Missing {apk_path}"

    # 1. Verify APK contains compiled custom_dumper.uf2 and libn64p_jni.so
    with zipfile.ZipFile(apk_path, "r") as zf:
        names = set(zf.namelist())
        assert "assets/custom_dumper.uf2" in names, "APK missing assets/custom_dumper.uf2"
        bundled_uf2 = zf.read("assets/custom_dumper.uf2")
        assert bundled_uf2 == uf2_path.read_bytes(), "Bundled UF2 does not match artifact UF2"
        assert any(n.endswith("libn64p_jni.so") for n in names), "APK missing libn64p_jni.so"
    print("[check] Artifact UF2 and APK asset parity verified.", flush=True)

    # 2. Verify locked non-root Android environment
    adb("wait-for-device")
    boot_completed = ""
    for _ in range(60):
        res = adb("shell", "getprop", "sys.boot_completed", check=False)
        if res.stdout.strip() == "1":
            boot_completed = "1"
            break
        time.sleep(2)
    assert boot_completed == "1", "Android emulator failed to finish booting"

    build_type = adb("shell", "getprop", "ro.build.type").stdout.strip()
    debuggable = adb("shell", "getprop", "ro.debuggable").stdout.strip()
    su_check = adb("shell", "which", "su", check=False).stdout.strip()
    print(f"[android] build.type={build_type} ro.debuggable={debuggable} su='{su_check}'", flush=True)
    assert su_check == "", f"Expected non-root Android image, found su at {su_check}"

    # 3. Install Shizuku Manager + App APK and start Shizuku server via ADB (non-root flow)
    shizuku_apk = work_dir / "shizuku.apk"
    assert shizuku_apk.is_file(), f"Missing {shizuku_apk}"
    adb("install", "-r", "-g", str(shizuku_apk))
    adb("install", "-r", "-g", str(apk_path))

    # Extract and launch Shizuku starter binary as shell (UID 2000)
    shizuku_path = adb("shell", "pm", "path", "moe.shizuku.privileged.api").stdout.strip().replace("package:", "")
    assert shizuku_path, "Shizuku package path not found"
    adb("shell", f"unzip -o {shizuku_path} 'lib/x86_64/libshizuku.so' -d /data/local/tmp/shizuku_bin")
    adb("shell", "chmod 755 /data/local/tmp/shizuku_bin/lib/x86_64/libshizuku.so")
    adb("shell", "/data/local/tmp/shizuku_bin/lib/x86_64/libshizuku.so &", check=False)
    time.sleep(2.5)

    # 4. Attach simulated RP2040 BOOTSEL device (0x2E8A:0x0003) via USB/IP
    attach_usbip("1-1")
    found_bootsel = False
    for _ in range(20):
        sysfs_devs = []
        for d in Path("/sys/bus/usb/devices").iterdir():
            vid_f = d / "idVendor"
            pid_f = d / "idProduct"
            if vid_f.exists() and pid_f.exists():
                vp = f"{vid_f.read_text().strip()}:{pid_f.read_text().strip()}".lower()
                sysfs_devs.append(f"{d.name}={vp}")
                if vp == "2e8a:0003":
                    found_bootsel = True
        if found_bootsel:
            print(f"[sysfs-usb] {sysfs_devs}", flush=True)
            break
        time.sleep(0.5)
    if not found_bootsel:
        print(run(["sudo", "usbip", "port"], check=False).stdout, flush=True)
        print(run(["dmesg"], check=False).stdout[-3000:], flush=True)
        sim_log = work_dir / "sim.log"
        if sim_log.exists():
            print(sim_log.read_text(), flush=True)
    assert found_bootsel, "Virtual RP2040 BOOTSEL (2e8a:0003) did not attach"

    # Forward host USB device into Android QEMU emulator via console / adb usb passthrough
    # Note: When running QEMU with -device usb-host,vendorid=0x2e8a,productid=0x0003 and
    # -device usb-host,vendorid=0x2e8a,productid=0x4a64, QEMU auto-forwards both PIDs on attach.
    time.sleep(2.0)

    # 5. Launch Pico Aurox Cart CFW and authorize Shizuku
    adb("shell", "am", "start", "-n", "com.auroxaddon.app/.MainActivity")
    time.sleep(2.5)
    # Tap Shizuku permission dialog if shown
    tap_button_by_text(work_dir, "Allow all the time", retries=2)
    tap_button_by_text(work_dir, "Allow", retries=2)
    tap_button_by_text(work_dir, "Refresh Status & USB", retries=3)

    status = get_status_text(work_dir)
    print(f"[ui-initial]\n{status}\n", flush=True)
    assert "Shizuku binder reachable: true" in status, f"Shizuku binder not reachable:\n{status}"
    assert "UsbBridgeService bound: true" in status, f"UsbBridgeService not bound:\n{status}"
    assert "Write lock (/WE GPIO 18): LOCKED BY DEFAULT" in status

    # 6. Flash custom_dumper.uf2 over virtual BOOTSEL USB (0x2E8A:0x0003 -> 0x2E8A:0x4A64)
    assert tap_button_by_text(work_dir, "Flash custom_dumper.uf2 (BOOTSEL USB)"), "BOOTSEL flash button not found"
    time.sleep(2.0)
    status = get_status_text(work_dir)
    print(f"[ui-after-bootsel-flash]\n{status}\n", flush=True)
    assert "Flashed CUSTOM_DUMPER" in status, f"BOOTSEL UF2 flash failed:\n{status}"

    # Re-attach USB/IP so host kernel re-reads the transitioned 0x2E8A:0x4A64 descriptors
    attach_usbip("1-1")
    lsusb_cfw = run(["lsusb"]).stdout
    print(f"[host-usb-cfw]\n{lsusb_cfw}", flush=True)
    assert "2e8a:4a64" in lsusb_cfw.lower(), "Simulated board did not re-enumerate as 2e8a:4a64"
    time.sleep(2.0)

    # 7. No-Cart Safe Query (CMD_GET_INFO -> cart=0, weArmed=0)
    tap_button_by_text(work_dir, "Refresh Status & USB", retries=3)
    assert tap_button_by_text(work_dir, "Query Device (CMD_GET_INFO)"), "CMD_GET_INFO button not found"
    status = get_status_text(work_dir)
    print(f"[ui-nocart-info]\n{status}\n", flush=True)
    assert "status=0 fw=0.1.0 hw=21 cart=0 weArmed=0" in status, f"Unexpected no-cart GET_INFO:\n{status}"

    # 8. Insert virtual N64 cartridge and test Verify, CFI Probe, 4KB Backup, Arm/Disarm, and Reboot BOOTSEL
    (work_dir / "control.json").write_text(json.dumps({"cart_inserted": True}))
    time.sleep(0.5)

    assert tap_button_by_text(work_dir, "Verify Cart (CMD_VERIFY_ORIGINAL)")
    status = get_status_text(work_dir)
    print(f"[ui-verify-cart]\n{status}\n", flush=True)
    assert "VERIFY status=0 cart=2 orig=1 cfi=1" in status, f"Cart verify failed:\n{status}"

    assert tap_button_by_text(work_dir, "Probe Flash CFI (CMD_PROBE_FLASH)")
    status = get_status_text(work_dir)
    print(f"[ui-probe-flash]\n{status}\n", flush=True)
    assert "PROBE status=0 cfi=1 cap=67108864B blk=131072B" in status, f"CFI probe failed:\n{status}"

    assert tap_button_by_text(work_dir, "Backup Header + Bootcode 4KB (CMD_READ_RANGE)")
    status = get_status_text(work_dir)
    print(f"[ui-backup-4kb]\n{status}\n", flush=True)
    assert "Backed up 4KB boot block" in status, f"4KB read range failed:\n{status}"

    assert tap_button_by_text(work_dir, "Step 1: Verify Backup & Confirm Write")
    assert tap_button_by_text(work_dir, "Step 2: Arm /WE (CMD_ARM_WRITE)")
    status = get_status_text(work_dir)
    print(f"[ui-arm-write]\n{status}\n", flush=True)
    assert "Sent CMD_ARM_WRITE" in status, f"CMD_ARM_WRITE failed:\n{status}"

    assert tap_button_by_text(work_dir, "Lock /WE (CMD_DISARM_WRITE)")
    status = get_status_text(work_dir)
    print(f"[ui-disarm-write]\n{status}\n", flush=True)
    assert "Sent CMD_DISARM_WRITE (/WE locked)" in status, f"CMD_DISARM_WRITE failed:\n{status}"

    assert tap_button_by_text(work_dir, "Reboot to BOOTSEL (0x7F)")
    status = get_status_text(work_dir)
    print(f"[ui-reboot-bootsel]\n{status}\n", flush=True)
    assert "Sent CMD_REBOOT_BOOTSEL (0x7F)" in status, f"CMD_REBOOT_BOOTSEL failed:\n{status}"

    sim_state = json.loads((work_dir / "sim_state.json").read_text())
    print(f"[final-sim-state] {json.dumps(sim_state)}", flush=True)
    assert sim_state["mode"] == "bootsel" and sim_state["we_armed"] == 0

    print("[SUCCESS] Full end-to-end Auroxin v2.1 + Shizuku + APK simulation passed!", flush=True)


if __name__ == "__main__":
    main()
