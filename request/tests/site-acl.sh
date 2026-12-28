#!/bin/bash
# 在已安装 acl、unzip 及 systemd 工具的一次性 Linux 容器中以 root 运行。
# 提取安装器实际使用的目录初始化段，在临时目录执行，不触碰机器上已安装的服务。
set -euo pipefail
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
chmod 0755 "$work"
root=$work/wangmarket
account=daemon

# 模拟旧站已由 root 迁移，保留一个指向站外的链接，确保不会将权限扩展到外部。
mkdir -p "$root/site/219/old" "$work/outside"
ln -s "$work/outside" "$root/site/219/link"
echo old > "$root/site/219/old/index.html"
getfacl -cp "$root/site/219/old/index.html" "$work/outside" > "$work/before"

# 只替换测试路径，服务账号使用容器内的普通用户 daemon。重复运行覆盖安装失败后的重试。
sed -n '/^install -d -o root /,/^done$/p' install.sh |
    sed "s|/mnt/wangmarket|$root|g" > "$work/prepare.sh"
fail() { echo "$1" >&2; exit 1; }
for attempt in 1 2; do
    source "$work/prepare.sh"
done

# 同时覆盖旧目录、迁移后由 Java 新建的子目录和新建站点，直接用普通账号写入页面。
mkdir -p "$root/site/219/old/deep" "$root/site/123/nested"
for dir in 219/old 219/old/deep 123/nested; do
    runuser -u "$account" -- touch "$root/site/$dir/history.html"
done
getfacl -cp "$root/site/219/old/index.html" "$work/outside" > "$work/after"
cmp "$work/before" "$work/after"
# 模板发布时 Java 以严格权限创建子目录和新文件，访问服务只需读取。
(
    umask 077
    mkdir -p "$root/websiteTemplate/demo/css"
    echo "body{}" > "$root/websiteTemplate/demo/css/style.css"
)
runuser -u "$account" -- test -r "$root/websiteTemplate/demo/css/style.css"
runuser -u "$account" -- test ! -w "$root/websiteTemplate/demo/css/style.css"
echo "旧站目录、模板资源读取、目录继承和站外权限隔离测试通过"
