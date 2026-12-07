import subprocess
from pathlib import Path

work = Path("prev-build")
for label, bin_name in [("custom_cfw", "custom_dumper.bin"), ("factory_auroxin", "factory_aurox.bin")]:
    resc = work / f"test_{label}.resc"
    bin_abs = (work / bin_name).resolve()
    lines = [
        f'mach create "{label}"',
        "machine LoadPlatformDescription @platforms/cpus/rp2040.repl",
        f"sysbus LoadBinary @{bin_abs} 0x10000000",
        "cpu0 VectorTableOffset 0x10000000",
        'emulation RunFor "0:0:0.250"',
        "cpu0 PC",
        "sysbus ReadDoubleWord 0x40014094",
        "sysbus ReadDoubleWord 0x50110040",
        "quit",
    ]
    resc.write_text("\n".join(lines) + "\n", encoding="utf-8")
    out = subprocess.check_output(
        ["renode", "--disable-xwt", "--console", "-e", f"include @{resc.resolve()}"],
        text=True,
    )
    print(f"=== Renode RP2040 Emulation: {label} ===")
    for line in out.splitlines():
        if any(k in line for k in ["0x100", "0x200", "0x000", "cpu0", "Loading", "Error"]):
            print(" ", line)
