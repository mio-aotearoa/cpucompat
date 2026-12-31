#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
src="${PI32V2_ISA_SRC:-}"
if [ -z "$src" ] && command -v nix >/dev/null 2>&1; then
  src="$(nix build --no-link --print-out-paths "$root#pi32v2IsaSrc")"
fi
if [ -z "$src" ]; then
  echo "set PI32V2_ISA_SRC to a checkout of tidelands/pi32v2-isa" >&2
  exit 1
fi
export PYTHONPATH="$src${PYTHONPATH:+:$PYTHONPATH}"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
python3 -m pi32v2isa as "$root/examples/hello-pi32v2.s" -o "$tmp/hello.o"
python3 -m pi32v2isa ld -Ttext=0x50000 -e _start "$tmp/hello.o" -o "$root/examples/hello-pi32v2.elf"
