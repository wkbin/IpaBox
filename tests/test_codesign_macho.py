#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Unit and structural tests for scripts/codesign-macho.py and build/guest/ipabox-daemon."""

from __future__ import annotations

import hashlib
import importlib.util
import plistlib
import struct
import subprocess
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
CODESIGN_PY = ROOT / "scripts" / "codesign-macho.py"

spec = importlib.util.spec_from_file_location("codesign_macho", CODESIGN_PY)
assert spec and spec.loader
codesign_macho = importlib.util.module_from_spec(spec)
spec.loader.exec_module(codesign_macho)


def test_der_matches_known_good_prefix() -> None:
    ents = {
        "platform-application": True,
        "com.apple.private.security.no-sandbox": True,
        "com.apple.private.security.container-manager": True,
        "com.apple.private.MobileContainerManager.allowed": True,
        "com.apple.lsapplicationworkspace.rebuildappdatabases": True,
        "com.apple.private.coreservices.canmaplsdatabase": True,
    }
    der = codesign_macho.encode_der_entitlements(ents)
    expected_hex = (
        "fade71720000013570820129020101b082012230390c34636f6d2e6170706c652e6c736170706c"
        "69636174696f6e776f726b73706163652e72656275696c646170706461746162617365730101ff"
        "30350c30636f6d2e6170706c652e707269766174652e4d6f62696c65436f6e7461696e65724d"
        "616e616765722e616c6c6f7765640101ff30340c2f636f6d2e6170706c652e70726976617465"
        "2e636f726573657276696365732e63616e6d61706c7364617461626173650101ff30310c2c63"
        "6f6d2e6170706c652e707269766174652e73656375726974792e636f6e7461696e65722d6d61"
        "6e616765720101ff302a0c25636f6d2e6170706c652e707269766174652e7365637572697479"
        "2e6e6f2d73616e64626f780101ff30190c14706c6174666f726d2d6170706c69636174696f6e0101ff"
    )
    assert der.hex() == expected_hex, f"DER mismatch:\n got={der.hex()}\n exp={expected_hex}"


def test_der_matches_upstream_apk_if_present() -> None:
    apk = Path("/mnt/c/work2/iDroid/build/apk/upstream/iDroid-1266b87.apk")
    if not apk.is_file():
        apk = Path("c:/work2/iDroid/build/apk/upstream/iDroid-1266b87.apk")
    if not apk.is_file():
        return
    with zipfile.ZipFile(apk) as z:
        data = z.read("assets/installer/idroid-installd")
    _, _, _, _, ncmds, _, _, _ = struct.unpack_from("<IIIIIIII", data, 0)
    off = 32
    cs = None
    for _ in range(ncmds):
        cmd, cmdsize = struct.unpack_from("<II", data, off)
        if cmd == 0x1D:
            doff, dsize = struct.unpack_from("<II", data, off + 8)
            cs = data[doff : doff + dsize]
            break
        off += cmdsize
    assert cs is not None
    _, _, count = struct.unpack_from(">III", cs, 0)
    xml_blob = der_blob = None
    for i in range(count):
        _, boff = struct.unpack_from(">II", cs, 12 + i * 8)
        bmagic, blen = struct.unpack_from(">II", cs, boff)
        if bmagic == 0xFADE7171:
            xml_blob = cs[boff + 8 : boff + blen]
        elif bmagic == 0xFADE7172:
            der_blob = cs[boff : boff + blen]
    assert xml_blob and der_blob
    reencoded = codesign_macho.encode_der_entitlements(plistlib.loads(xml_blob))
    assert reencoded == der_blob


def test_built_daemon_if_present() -> None:
    daemon = ROOT / "build" / "guest" / "ipabox-daemon"
    if not daemon.is_file():
        print("skip built daemon checks (not yet built)")
        return
    data = daemon.read_bytes()
    magic, cputype, _, filetype, ncmds, sizeofcmds, _, _ = struct.unpack_from("<IIIIIIII", data, 0)
    assert magic == 0xFEEDFACF
    assert cputype == 0x0100000C
    assert filetype == 2  # MH_EXECUTE

    off = 32
    linkedit_fs = linkedit_off = None
    codesig_off = codesig_sz = None
    for _ in range(ncmds):
        cmd, cmdsize = struct.unpack_from("<II", data, off)
        if cmd == 0x19:
            seg = data[off + 8 : off + 24].split(b"\x00", 1)[0].decode()
            if seg == "__LINKEDIT":
                _, _, linkedit_off, linkedit_fs = struct.unpack_from("<QQQQ", data, off + 24)
        elif cmd == 0x1D:
            codesig_off, codesig_sz = struct.unpack_from("<II", data, off + 8)
        off += cmdsize
    assert off == 32 + sizeofcmds
    assert codesig_off is not None and codesig_sz is not None
    assert linkedit_off is not None and linkedit_fs is not None
    assert (codesig_off - linkedit_off) + codesig_sz == linkedit_fs
    assert codesig_off + codesig_sz == len(data)

    cs = data[codesig_off : codesig_off + codesig_sz]
    s_magic, _, count = struct.unpack_from(">III", cs, 0)
    assert s_magic == 0xFADE0CC0
    found = {}
    for i in range(count):
        btype, boff = struct.unpack_from(">II", cs, 12 + i * 8)
        bmagic, blen = struct.unpack_from(">II", cs, boff)
        found[btype] = (bmagic, cs[boff : boff + blen])

    cd_magic, cd_bytes = found[0]
    assert cd_magic == 0xFADE0C02
    hash_off, ident_off, n_special, n_code, code_limit = struct.unpack_from(">IIIII", cd_bytes, 16)
    assert code_limit == codesig_off
    assert n_special == 7
    ident = cd_bytes[ident_off:].split(b"\x00", 1)[0].decode()
    assert ident == "ipabox-daemon"

    for idx in range(n_code):
        start = idx * 16384
        end = min(start + 16384, code_limit)
        expected = hashlib.sha256(data[start:end]).digest()
        actual = cd_bytes[hash_off + idx * 32 : hash_off + (idx + 1) * 32]
        assert actual == expected, f"Code slot {idx} hash mismatch"

    xml_magic, xml_bytes = found[5]
    der_magic, der_bytes = found[7]
    assert xml_magic == 0xFADE7171 and der_magic == 0xFADE7172
    ents = plistlib.loads(xml_bytes[8:])
    for required in (
        "platform-application",
        "com.apple.private.security.no-sandbox",
        "com.apple.private.security.container-manager",
        "com.apple.private.MobileContainerManager.allowed",
        "com.apple.lsapplicationworkspace.rebuildappdatabases",
        "com.apple.private.coreservices.canmaplsdatabase",
        "com.apple.frontboard.launchapplications",
        "com.apple.springboard.launchapplications",
        "com.apple.backboardd.launchapplications",
    ):
        assert ents.get(required) is True, f"Missing entitlement {required}"
    assert codesign_macho.encode_der_entitlements(ents) == der_bytes

    llvm_nm = Path("/home/wkbin/idroid-gpu-build/ndk/android-ndk-r29/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm")
    if llvm_nm.is_file():
        res = subprocess.run([str(llvm_nm), "-u", str(daemon)], capture_output=True, text=True, check=True)
        undef = res.stdout.strip().splitlines()
        assert undef, "Expected dynamically linked iOS symbols"
        forbidden = [line for line in undef if "NSConcreteStackBlock" in line or "Block_copy" in line]
        assert not forbidden, f"Unexpected stack block runtime deps: {forbidden}"


def main() -> int:
    test_der_matches_known_good_prefix()
    test_der_matches_upstream_apk_if_present()
    test_built_daemon_if_present()
    print("OK: codesign_macho checks passed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
