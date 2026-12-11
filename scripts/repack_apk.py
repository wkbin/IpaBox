import sys
import zipfile
from pathlib import Path


def repack(
    upstream_apk: str,
    base_apk: str,
    classes_dex: str,
    ipabox_native_dir: str,
    gpu_native_dir: str,
    license_path: str,
    daemon_bin: str,
    out_apk: str,
) -> None:
    native_ipabox = Path(ipabox_native_dir)
    native_gpu = Path(gpu_native_dir)
    lib_overrides = {
        "lib/arm64-v8a/libipaboxpanel.so": native_ipabox / "libipaboxpanel.so",
        "lib/arm64-v8a/libipaboxrelay.so": native_ipabox / "libipaboxrelay.so",
        "lib/arm64-v8a/libipaboxfiles.so": native_ipabox / "libipaboxfiles.so",
        "lib/arm64-v8a/libgpuhost.so": native_gpu / "libgpuhost.so",
        "lib/arm64-v8a/libreims_vgpu.so": native_gpu / "libreims_vgpu.so",
        "lib/arm64-v8a/libreims_vgpu_compile.so": native_gpu / "libreims_vgpu_compile.so",
    }

    written = set()

    with (
        zipfile.ZipFile(base_apk, "r") as zbase,
        zipfile.ZipFile(upstream_apk, "r") as zup,
        zipfile.ZipFile(out_apk, "w") as zout,
    ):
        for info in zbase.infolist():
            ni = zipfile.ZipInfo(info.filename, date_time=info.date_time)
            ni.compress_type = info.compress_type
            ni.external_attr = info.external_attr
            ni.create_system = info.create_system
            zout.writestr(ni, zbase.read(info.filename), compress_type=info.compress_type)
            written.add(info.filename)

        dex_info = zipfile.ZipInfo("classes.dex")
        dex_info.compress_type = zipfile.ZIP_DEFLATED
        zout.writestr(dex_info, Path(classes_dex).read_bytes(), compress_type=zipfile.ZIP_DEFLATED)
        written.add("classes.dex")

        # Determine default native compression from upstream libikernel.so
        lib_compress = zipfile.ZIP_DEFLATED
        for info in zup.infolist():
            if info.filename == "lib/arm64-v8a/libikernel.so":
                lib_compress = info.compress_type
                break

        # Write IpaBox JNI and GPU host libs
        for entry_name, src_path in lib_overrides.items():
            ni = zipfile.ZipInfo(entry_name)
            ni.compress_type = lib_compress
            zout.writestr(ni, src_path.read_bytes(), compress_type=lib_compress)
            written.add(entry_name)

        # Optional prebuilt ipabox-daemon asset (when built on macOS / CI)
        if daemon_bin and Path(daemon_bin).is_file():
            di = zipfile.ZipInfo("assets/daemon/ipabox-daemon")
            di.compress_type = zipfile.ZIP_DEFLATED
            zout.writestr(di, Path(daemon_bin).read_bytes(), compress_type=zipfile.ZIP_DEFLATED)
            written.add("assets/daemon/ipabox-daemon")

        # Copy runtime binaries (libikernel.so, libfwprep.so) and assets/* from upstream base APK
        for info in zup.infolist():
            name = info.filename
            if name.startswith("META-INF/") and (
                name == "META-INF/MANIFEST.MF" or name.endswith((".SF", ".RSA", ".DSA", ".EC"))
            ):
                continue
            if name in ("AndroidManifest.xml", "resources.arsc", "classes.dex") or name.startswith("res/"):
                continue
            # Do not ship legacy iDroid panel/relay libs (replaced by libipaboxpanel.so/libipaboxrelay.so)
            if name in ("lib/arm64-v8a/libidroidpanel.so", "lib/arm64-v8a/libidroidrelay.so"):
                continue
            if name in written:
                continue
            data = Path(license_path).read_bytes() if name == "assets/LICENSE" and license_path else zup.read(name)
            ni = zipfile.ZipInfo(name, date_time=info.date_time)
            ni.compress_type = info.compress_type
            ni.external_attr = info.external_attr
            ni.create_system = info.create_system
            zout.writestr(ni, data, compress_type=info.compress_type)
            written.add(name)

    required = {
        "AndroidManifest.xml",
        "resources.arsc",
        "classes.dex",
        "lib/arm64-v8a/libikernel.so",
        "lib/arm64-v8a/libfwprep.so",
        "lib/arm64-v8a/libipaboxpanel.so",
        "lib/arm64-v8a/libipaboxrelay.so",
        "lib/arm64-v8a/libipaboxfiles.so",
        "lib/arm64-v8a/libgpuhost.so",
        "lib/arm64-v8a/libreims_vgpu.so",
        "lib/arm64-v8a/libreims_vgpu_compile.so",
        "assets/gpu/reims-graphics.bundle/reims-graphics",
        "assets/audio/iDroidAudio.driver/iDroidAudio",
        "assets/installer/idroid-installd",
    }
    missing = required - written
    if missing:
        raise RuntimeError(f"Missing expected APK entries: {sorted(missing)}")
    print(f"Repacked {out_apk} successfully ({len(written)} entries).")


if __name__ == "__main__":
    repack(
        sys.argv[1],
        sys.argv[2],
        sys.argv[3],
        sys.argv[4],
        sys.argv[5],
        sys.argv[6],
        sys.argv[7],
        sys.argv[8],
    )
