#!/usr/bin/env bash
# Build the kernel and initramfs that LinuxBootTest boots, in target/linux-boot:
#   Image         a small rv64imac kernel (tinyconfig + src/test/native/linux-boot/kernel.config)
#   initramfs.gz  a cpio archive with src/test/native/linux-boot/init.c as /init
# They are not checked in; the test is skipped until this script has run.
# Requires a Linux host with clang, ld.lld and the LLVM binutils with RISC-V support,
# a host C compiler, make, flex, bison, bc, perl, curl, tar and xz. If LLVM or the
# parser tools are missing and Nix is available, they come from the flake's linuxBoot shell.
# Set LINUX_TARBALL to use a local copy of the kernel source.
set -euo pipefail

VERSION=6.12.7
SHA256=f785fb648a0e0b66a943bb3228a4b6ed62c90b985cd1ebf69da5d38e589da0cf
ROOT=$(cd "$(dirname "$0")/.." && pwd)
SRC="$ROOT/src/test/native/linux-boot"
OUT="$ROOT/target/linux-boot"
BUILD=${LINUX_BUILD_DIR:-"$ROOT/target/linux-boot-build"}
TARBALL=${LINUX_TARBALL:-"$BUILD/linux-$VERSION.tar.xz"}
LINUX="$BUILD/linux-$VERSION"

for tool in clang ld.lld llvm-objcopy flex bison bc; do
    if ! command -v "$tool" >/dev/null 2>&1; then
        if [ -z "${LINUX_BOOT_SHELL:-}" ] && command -v nix >/dev/null 2>&1; then
            export LINUX_BOOT_SHELL=1
            exec nix --extra-experimental-features "nix-command flakes" \
                develop "$ROOT#linuxBoot" --command bash "$0" "$@"
        fi
        echo "$tool not found" >&2
        exit 1
    fi
done

mkdir -p "$BUILD" "$OUT"
if [ ! -f "$TARBALL" ]; then
    curl -fL -o "$TARBALL" "https://cdn.kernel.org/pub/linux/kernel/v6.x/linux-$VERSION.tar.xz"
fi
echo "$SHA256  $TARBALL" | sha256sum -c -
[ -f "$LINUX/Makefile" ] || tar -xJf "$TARBALL" -C "$BUILD"

# Fixed build metadata, so that the same toolchain gives the same kernel.
export KBUILD_BUILD_TIMESTAMP='2025-01-01 00:00:00 UTC'
export KBUILD_BUILD_USER=cpucompat KBUILD_BUILD_HOST=cpucompat KBUILD_BUILD_VERSION=1
kmake() { make -C "$LINUX" ARCH=riscv LLVM=1 HOSTCC="${HOSTCC:-cc}" "$@"; }

kmake KCONFIG_ALLCONFIG="$SRC/kernel.config" tinyconfig
kmake -j"$(nproc)" Image

clang --target=riscv64-linux-gnu -march=rv64imac -mabi=lp64 -Os -Wall -Werror \
    -ffreestanding -fno-pic -fno-stack-protector -nostdlib -static -fuse-ld=lld \
    -Wl,--strip-all -Wl,--build-id=none -o "$BUILD/init" "$SRC/init.c"
cat > "$BUILD/initramfs.list" <<EOF
dir /dev 0755 0 0
nod /dev/console 0600 0 0 c 5 1
file /init $BUILD/init 0755 0 0
EOF
"$LINUX/usr/gen_init_cpio" -t 1735689600 "$BUILD/initramfs.list" > "$BUILD/initramfs.cpio"

gzip -9nc "$BUILD/initramfs.cpio" > "$OUT/initramfs.gz"
cp "$LINUX/arch/riscv/boot/Image" "$OUT/Image"
ls -l "$OUT"
