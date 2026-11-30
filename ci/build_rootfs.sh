#!/bin/sh
# 在 aarch64 Alpine 3.24.4 chroot 里预装组件，产出可直接内置的 rootfs。
#
# 为什么要这个脚本：
#   官方 alpine-minirootfs 只有 busybox（515 个条目、3.8MB），
#   而终端要开箱能用 node/npm/pnpm/python3/uv，必须 apk add。
#   这些包在 aarch64 原生环境装完约 55MB（node 单文件就 48.9MB）。
#
# 运行环境：GitHub Actions 的 ubuntu runner（x86_64）
#   -> 用 qemu-user-static + binfmt 跑 aarch64 chroot
#   -> 全程 root，不需要 proot
set -eu

ALPINE_VERSION="${ALPINE_VERSION:-3.24.4}"
ARCH="aarch64"
BASE="https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/${ARCH}"
ROOTFS_DIR="${ROOTFS_DIR:-/tmp/alpine-rootfs}"
OUT="${OUT:-/tmp/rootfs.tar.gz.bin}"

echo "== 下载 alpine-minirootfs-${ALPINE_VERSION}-${ARCH} =="
mkdir -p "$ROOTFS_DIR"
curl -fsSL -o /tmp/minirootfs.tar.gz \
  "${BASE}/alpine-minirootfs-${ALPINE_VERSION}-${ARCH}.tar.gz"
curl -fsSL -o /tmp/minirootfs.tar.gz.sha256 \
  "${BASE}/alpine-minirootfs-${ALPINE_VERSION}-${ARCH}.tar.gz.sha256"

echo "== 校验官方 sha256 =="
cd /tmp
# sha256 文件里的文件名是 alpine-minirootfs-...，这里改名对齐
EXPECT=$(awk '{print $1}' /tmp/minirootfs.tar.gz.sha256)
ACTUAL=$(sha256sum /tmp/minirootfs.tar.gz | awk '{print $1}')
if [ "$EXPECT" != "$ACTUAL" ]; then
  echo "sha256 不匹配: expect=$EXPECT actual=$ACTUAL" >&2
  exit 1
fi
echo "sha256 OK: $ACTUAL"

echo "== 解包到 $ROOTFS_DIR =="
tar -xzf /tmp/minirootfs.tar.gz -C "$ROOTFS_DIR"

echo "== 准备 chroot =="
# Alpine 需要 /etc/resolv.conf 才能联网装包
cp /etc/resolv.conf "$ROOTFS_DIR/etc/resolv.conf" || true
mount -t proc /proc "$ROOTFS_DIR/proc" 2>/dev/null || true
mount --bind /dev "$ROOTFS_DIR/dev" 2>/dev/null || true
mount --bind /sys "$ROOTFS_DIR/sys" 2>/dev/null || true

echo "== 预装组件（与原 3.23.8 rootfs 的 apk/world 对齐）=="
# 原 world 清单：
#   alpine-baselayout alpine-keys alpine-release apk-tools bash busybox
#   ca-certificates musl-utils nodejs~24 npm pnpm python3 uv
chroot "$ROOTFS_DIR" /bin/sh -c '
set -eu
apk update
apk add --no-cache \
  bash \
  ca-certificates \
  nodejs~24 \
  npm \
  pnpm \
  python3 \
  uv
'

echo "== 清理 =="
chroot "$ROOTFS_DIR" /bin/sh -c 'rm -rf /var/cache/apk/* /tmp/* /root/.cache 2>/dev/null || true'

umount "$ROOTFS_DIR/proc" 2>/dev/null || true
umount "$ROOTFS_DIR/dev" 2>/dev/null || true
umount "$ROOTFS_DIR/sys" 2>/dev/null || true

# 避免把宿主 resolv.conf 带进产物
rm -f "$ROOTFS_DIR/etc/resolv.conf"

echo "== 打包 =="
# 与上游一致：保留 ./ 前缀，gzip -9
cd "$ROOTFS_DIR"
tar --numeric-owner -czf "$OUT" ./
cd -

echo "== 产出 =="
ls -lh "$OUT"
sha256sum "$OUT" | tee "${OUT}.sha256"
echo "条目数: $(tar -tzf "$OUT" | wc -l)"
