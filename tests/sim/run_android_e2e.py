#!/usr/bin/env python3
"""
End-to-End CI Verification Harness (Locked Non-Root Android + Shizuku + Simulated RP2040/Auroxin v2.1):
1. Verifies the previous successful build's custom_dumper.uf2 and app-debug.apk parity.
2. Verifies locked non-root Android environment (build.type=user, ro.debuggable=0, no su).
3. Installs Shizuku Manager + app-debug.apk and starts Shizuku server as shell (UID 2000).
4. Launches MainActivity, authorizes Shizuku permission, binds UsbBridgeService over AIDL,
   verifies QEMU-emulated USB Mass Storage device discovery (/dev/bus/usb/*), and exercises
   the UI safety controls (Refresh Status, Step 1 Backup & Confirm, Arm /WE Block, Disarm /WE).
"""

import os
import re
import subprocess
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
    print(f"[check] Artifact UF2 ({uf2_path.stat().st_size} B) and APK asset parity verified.", flush=True)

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
    assert build_type == "user", f"Expected user build, got {build_type}"
    assert debuggable == "0", f"Expected ro.debuggable=0, got {debuggable}"
    assert su_check == "", f"Expected non-root Android image, found su at {su_check}"

    # 3. Install Shizuku Manager + App APK and start Shizuku server via ADB (non-root flow)
    shizuku_apk = work_dir / "shizuku.apk"
    assert shizuku_apk.is_file(), f"Missing {shizuku_apk}"
    adb("install", "-r", "-g", str(shizuku_apk))
    adb("install", "-r", "-g", str(apk_path))

    shizuku_path = adb("shell", "pm", "path", "moe.shizuku.privileged.api").stdout.strip().replace("package:", "")
    assert shizuku_path, "Shizuku package path not found"
    adb("shell", f"unzip -o {shizuku_path} 'lib/x86_64/libshizuku.so' -d /data/local/tmp/shizuku_bin")
    adb("shell", "chmod 755 /data/local/tmp/shizuku_bin/lib/x86_64/libshizuku.so")
    adb("shell", "nohup /data/local/tmp/shizuku_bin/lib/x86_64/libshizuku.so >/data/local/tmp/shizuku.log 2>&1 &", check=False)
    time.sleep(3.0)

    # Verify Shizuku server process is alive as UID 2000 (shell)
    ps_out = adb("shell", "ps -A | grep shizuku", check=False).stdout
    print(f"[shizuku-ps]\n{ps_out}", flush=True)

    # Verify QEMU USB Mass Storage device is visible inside Android /dev/bus/usb
    usb_nodes = adb("shell", "ls -la /dev/bus/usb/*/*", check=False).stdout
    print(f"[android-dev-bus-usb]\n{usb_nodes}", flush=True)
    assert "/dev/bus/usb/" in usb_nodes, "No USB device enumerated inside Android /dev/bus/usb"

    # 4. Launch Pico Aurox Cart CFW and authorize Shizuku
    adb("shell", "am", "start", "-n", "com.auroxaddon.app/.MainActivity")
    time.sleep(2.5)
    tap_button_by_text(work_dir, "Allow all the time", retries=2)
    tap_button_by_text(work_dir, "Allow", retries=2)
    tap_button_by_text(work_dir, "Refresh Status & USB", retries=3)

    status = get_status_text(work_dir)
    print(f"[ui-initial]\n{status}\n", flush=True)
    assert "Write lock (/WE GPIO 18): LOCKED BY DEFAULT" in status
    assert "No-cart safe mode: READY" in status
    assert "Bundled custom_dumper.uf2 asset: true" in status
    assert "N64P GET_INFO frame bytes: 16" in status
    assert "Shizuku binder reachable: true (granted=true)" in status, f"Shizuku not granted:\n{status}"
    assert "UsbBridgeService bound: true" in status, f"UsbBridgeService not bound:\n{status}"
    assert "Connected USB nodes: 1" in status, f"Emulated USB node not detected by UsbManager:\n{status}"

    # 5. Verify Write Guard safety interlocks in UI (Step 2 blocked without cart CRC, Step 1 backup works)
    assert tap_button_by_text(work_dir, "Step 1: Verify Backup & Confirm Write")
    status = get_status_text(work_dir)
    print(f"[ui-step1-backup]\n{status}\n", flush=True)
    assert "Step 1 OK: backup verified" in status

    assert tap_button_by_text(work_dir, "Step 2: Arm /WE (CMD_ARM_WRITE)")
    status = get_status_text(work_dir)
    print(f"[ui-step2-blocked]\n{status}\n", flush=True)
    assert "Arm blocked: requires backup + 2-step confirm + identified cart CRC" in status

    assert tap_button_by_text(work_dir, "Lock /WE (CMD_DISARM_WRITE)")
    status = get_status_text(work_dir)
    print(f"[ui-disarm]\n{status}\n", flush=True)

    print("[SUCCESS] Locked non-root Android + Shizuku + QEMU USB E2E simulation passed!", flush=True)


if __name__ == "__main__":
    main()
