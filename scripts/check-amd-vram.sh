#!/bin/sh
# Check the kernel-enforced device-wide capacity, not a Vulkan advisory budget.
set -eu
fail() { printf '%s\n' "$*" >&2; exit 1; }
node="${NEMOTRON_AMD_RENDER_NODE:-/dev/dri/renderD128}"
case "$node" in
    /dev/dri/renderD*) ;;
    *) fail 'NEMOTRON_AMD_RENDER_NODE must be /dev/dri/renderD<number>.' ;;
esac
index="${node#/dev/dri/renderD}"
case "$index" in ''|*[!0-9]*) fail 'Invalid AMD render-node number.' ;; esac
[ -c "$node" ] || fail "No render device: $node"
device="/sys/class/drm/renderD$index/device"
[ "$(cat "$device/vendor" 2>/dev/null)" = 0x1002 ] &&
    [ "$(basename "$(readlink "$device/driver" 2>/dev/null)")" = amdgpu ] ||
    fail "Not an AMDGPU render device: $node"
total="$(cat "$device/mem_info_vram_total" 2>/dev/null)" ||
    fail "Cannot read AMDGPU VRAM capacity for $node."
case "$total" in ''|*[!0-9]*) fail "Invalid VRAM capacity: $total" ;; esac
[ "$total" -gt 0 ] || fail 'AMDGPU reports no usable VRAM.'
if [ "${NEMOTRON_AMD_ALLOW_UNCAPPED:-0}" != 1 ] && [ "$total" -gt 4294967296 ]; then
    fail 'GPU start refused: configure amdgpu.vramlimit=4096 on a dedicated Linux host and reboot, or run the default CPU profile.'
fi
printf 'AMDGPU VRAM capacity: %s bytes (%s)\n' "$total" "$node"
