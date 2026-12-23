#!/bin/sh
# 安装向导通过 SSH 传入本脚本。check 仅读取环境，install 使用后台校验过的临时文件。
set -eu
PATH=/usr/sbin:/usr/bin:/sbin:/bin
export PATH
fail() {
    echo "$1" >&2
    exit 1
}

[ "$(uname -s)" = Linux ] && [ "$(uname -m)" = x86_64 ] || fail "当前仅支持 Linux x86_64 服务器"
[ -d /run/systemd/system ] && command -v systemctl >/dev/null || fail "需要使用 systemd 的 Linux 服务器"
program=/mnt/wangmarket/site-request
unit=/etc/systemd/system/site-request.service
socket=/run/wangmarket-seo/control.sock
service=site-request
account=wangmarket-seo

# 确认监听 80 的进程确实是本服务，并且发布账号能连接管理套接字。
ready() {
    pid=$(systemctl show -p MainPID "$service" | cut -d= -f2)
    [ "$pid" -gt 0 ] && [ "/proc/$pid/exe" -ef "$program" ] &&
        [ -S "$socket" ] && [ -w "$socket" ] && [ -w /mnt/web ] &&
        ss -ltnp 'sport = :80' | grep -q "pid=$pid,"
}

if systemctl is-active --quiet "$service"; then
    ready && systemctl is-enabled --quiet "$service" ||
        fail "已有访问服务，请检查 80 端口、管理权限及开机自启设置"
    command -v unzip >/dev/null && command -v flock >/dev/null || fail "已有服务缺少发布工具，请检查 unzip 和 flock"
    echo existing
    exit 0
fi

[ "$(id -u)" = 0 ] || fail "首次安装需要使用 root 账号"
[ ! -e "$program" ] && [ ! -e "$unit" ] && ! systemctl cat "$service" >/dev/null 2>&1 ||
    fail "已存在未启动的访问服务，请检查后重新连接"
# 用内核监听表判断端口，适用于尚未安装 ss 的精简系统。0050 是 80，0A 是 LISTEN。
[ -r /proc/net/tcp ] || fail "无法检查 80 端口"
for table in /proc/net/tcp /proc/net/tcp6; do
    if [ -r "$table" ] && grep -Eq '^[[:space:]]*[0-9]+: [[:xdigit:]]+:0050 [^ ]+ 0A ' "$table"; then
        fail "80 端口已被占用，请先释放该端口"
    fi
done
[ "$1" = install ] || { echo fresh; exit 0; }

# 仅在缺少命令时使用系统软件源。安装过程不得从 SSH 标准输入读取后续脚本。
missing() {
    for tool in unzip flock setcap ss; do
        command -v "$tool" >/dev/null || return 0
    done
    return 1
}
if missing; then
    if command -v apt-get >/dev/null; then
        export DEBIAN_FRONTEND=noninteractive
        apt-get update </dev/null >/dev/null && apt-get install -y --no-install-recommends unzip util-linux libcap2-bin iproute2 </dev/null >/dev/null ||
            fail "安装依赖失败，请检查 apt 软件源"
    elif command -v dnf >/dev/null; then
        dnf install -y unzip util-linux libcap iproute </dev/null >/dev/null || fail "安装依赖失败，请检查 dnf 软件源"
    elif command -v yum >/dev/null; then
        yum install -y unzip util-linux libcap iproute </dev/null >/dev/null || fail "安装依赖失败，请检查 yum 软件源"
    fi
    if missing; then fail "请安装 unzip、flock、setcap 和 ss"; fi
fi

# 只创建新的服务及目录，不接管旧文件。并发安装和断线重试均在锁内复查。
exec 9>/run/site-request-install.lock
flock -n 9 || fail "另一项安装正在进行"
[ ! -e "$program" ] && [ ! -e "$unit" ] || fail "服务已存在，请重新测试连接"
echo "$3  $2" | sha256sum -c - >/dev/null || fail "上传的访问程序校验失败"
for path in /mnt/wangmarket /mnt/web /mnt/wangmarket/data /mnt/wangmarket/logs "$program" "$unit"; do
    [ ! -L "$path" ] || fail "安装路径不能是符号链接"
done
if ! id "$account" >/dev/null 2>&1; then
    useradd -r -U -M -s /sbin/nologin "$account"
fi
[ "$(id -u "$account")" != 0 ] || fail "访问服务需要独立的普通系统账号"
# 程序目录由 root 管理。访问账号只在站点目录、状态目录和日志目录中写入。
install -d -o root -g root -m 0755 /mnt/wangmarket
for path in /mnt/web /mnt/wangmarket/data /mnt/wangmarket/logs; do
    if [ ! -d "$path" ]; then
        install -d -o "$account" -g "$account" -m 0750 "$path"
    fi
    runuser -u "$account" -- test -w "$path" || fail "请先为访问服务账号授予 $path 写权限"
done

# 首次安装未通过启动检查时，只撤回本次创建的服务和程序，保留站点目录及状态数据。
rollback() {
    # CentOS 7 的 systemd 需要分别停止服务和取消开机自启。
    systemctl stop "$service" >/dev/null 2>&1 || true
    systemctl disable "$service" >/dev/null 2>&1 || true
    rm -f -- "$unit" "$program"
    systemctl daemon-reload
}
trap rollback EXIT
install -m 0755 "$2" "$program"
setcap cap_net_bind_service=+ep "$program"
install -m 0644 "$2.service" "$unit"
systemctl daemon-reload
systemctl enable "$service" >&2
systemctl start "$service"
for i in 1 2 3 4 5 6 7 8 9 10; do
    if ready && systemctl is-enabled --quiet "$service"; then
        trap - EXIT
        echo installed
        exit 0
    fi
    sleep 1
done
fail "访问服务启动失败，请检查 80 端口和执行权限"
