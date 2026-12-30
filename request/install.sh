#!/bin/sh
# 安装向导通过 SSH 传入本脚本。check 仅读取环境，install 使用安装向导上传的临时文件。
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

config=/mnt/wangmarket/config.properties
starter=/mnt/wangmarket/start-site-request.sh
# 与 Rust 配置一致，省略端口时使用 80。检查阶段不创建或修改文件。
port=80
if [ -f "$config" ]; then
    port=$(awk -F= 'BEGIN {p=80} /^[[:space:]]*server[.]port[[:space:]]*=/ {p=$2; gsub(/^[[:space:]]+|[[:space:]]+$/, "", p)} END {print p}' "$config")
fi
case "$port" in ''|*[!0-9]*) fail "$config 的 server.port 必须为 1 到 65535 的整数" ;; esac
[ "$port" -ge 1 ] && [ "$port" -le 65535 ] || fail "$config 的 server.port 超出范围"

# 确认实际监听进程、管理套接字和发布目录均已就绪。
ready() {
    pid=$(systemctl show -p MainPID "$service" | cut -d= -f2)
    [ "$pid" -gt 0 ] && [ "/proc/$pid/exe" -ef "$program" ] &&
        [ -S "$socket" ] && [ -w "$socket" ] && [ -w /mnt/wangmarket/site ] &&
        ss -ltnp "sport = :$port" | grep -q "pid=$pid,"
}

if systemctl is-active --quiet "$service"; then
    ready && systemctl is-enabled --quiet "$service" ||
        fail "已有访问服务，请检查 $port 端口、管理权限及开机自启设置"
    command -v unzip >/dev/null && command -v flock >/dev/null || fail "已有服务缺少发布工具，请检查 unzip 和 flock"
    echo existing
    exit 0
fi

[ "$(id -u)" = 0 ] || fail "首次安装需要使用 root 账号"
[ ! -e "$program" ] && [ ! -e "$unit" ] && ! systemctl cat "$service" >/dev/null 2>&1 ||
    fail "已存在未启动的访问服务，请检查后重新连接"
# 用内核监听表判断端口，适用于尚未安装 ss 的精简系统。0A 是 LISTEN。
[ -r /proc/net/tcp ] || fail "无法检查 $port 端口"
for table in /proc/net/tcp /proc/net/tcp6; do
    if [ -r "$table" ] && grep -Eq "^[[:space:]]*[0-9]+: [[:xdigit:]]+:$(printf '%04X' "$port") [^ ]+ 0A " "$table"; then
        fail "$port 端口已被占用，请先释放该端口"
    fi
done
[ "$1" = install ] || { echo fresh; exit 0; }

# 仅在缺少命令时使用系统软件源。安装过程不得从 SSH 标准输入读取后续脚本。
missing() {
    for tool in unzip flock setcap ss setfacl; do
        command -v "$tool" >/dev/null || return 0
    done
    return 1
}
if missing; then
    if command -v apt-get >/dev/null; then
        export DEBIAN_FRONTEND=noninteractive
        apt-get update </dev/null >/dev/null && apt-get install -y --no-install-recommends unzip util-linux libcap2-bin iproute2 acl </dev/null >/dev/null ||
            fail "安装依赖失败，请检查 apt 软件源"
    elif command -v dnf >/dev/null; then
        dnf install -y unzip util-linux libcap iproute acl </dev/null >/dev/null || fail "安装依赖失败，请检查 dnf 软件源"
    elif command -v yum >/dev/null; then
        yum install -y unzip util-linux libcap iproute acl </dev/null >/dev/null || fail "安装依赖失败，请检查 yum 软件源"
    fi
    if missing; then fail "请安装 unzip、flock、setcap、ss 和 setfacl（acl 软件包）"; fi
fi

# 只创建新的服务及目录，不接管旧文件。并发安装和断线重试均在锁内复查。
exec 9>/run/site-request-install.lock
flock -n 9 || fail "另一项安装正在进行"
[ ! -e "$program" ] && [ ! -e "$unit" ] || fail "服务已存在，请重新测试连接"
for path in /mnt/wangmarket /mnt/wangmarket/site /mnt/wangmarket/data /mnt/wangmarket/logs /mnt/wangmarket/websiteTemplate /mnt/wangmarket/ssl "$config" "$starter" "$program" "$unit"; do
    [ ! -L "$path" ] || fail "安装路径不能是符号链接：$path"
done
if ! id "$account" >/dev/null 2>&1; then
    useradd -r -U -M -s /sbin/nologin "$account"
fi
[ "$(id -u "$account")" != 0 ] || fail "访问服务需要独立的普通系统账号"
# 程序目录由 root 管理。访问账号只在站点目录、状态目录和日志目录中写入。
install -d -o root -g root -m 0755 /mnt/wangmarket
# 证书与私钥独立于公开站点目录，只有网站访问账号能够读取。
if [ ! -d /mnt/wangmarket/ssl ]; then
    install -d -o "$account" -g "$account" -m 0700 /mnt/wangmarket/ssl
fi
for path in /mnt/wangmarket/site /mnt/wangmarket/data /mnt/wangmarket/logs /mnt/wangmarket/websiteTemplate; do
    [ ! -e "$path" ] || [ -d "$path" ] || fail "$path 必须是目录"
    if [ ! -d "$path" ]; then
        install -d -o "$account" -g "$account" -m 0750 "$path"
    fi
    if [ "$path" = /mnt/wangmarket/site ]; then
        # 首次升级时旧站已经复制完毕。给现有目录补访问权限，并让 Java 或 SSH
        # 此后创建的站点和子目录继承服务账号的权限，以便按需写入云端历史页面。
        # 只处理真实目录，按批调用 setfacl，跳过普通文件和指向站外的符号链接。
        find -P "$path" -type d -exec setfacl -P -m "u:$account:rwx,d:u:$account:rwx" -- {} + ||
            fail "无法为 $path 设置站点目录权限，请检查文件系统是否支持 ACL"
    elif [ "$path" = /mnt/wangmarket/websiteTemplate ]; then
        # 模板由 Java 或 SSH 发布。即使发布进程使用 umask 077，访问服务也要能读取新资源。
        find -P "$path" -type d -exec setfacl -P -m "u:$account:rx,d:u:$account:rx" -- {} + ||
            fail "无法为 $path 设置模板目录读取权限，请检查文件系统是否支持 ACL"
    fi
    for access in -r -w -x; do
        runuser -u "$account" -- test "$access" "$path" || fail "访问服务账号缺少 $path 的 $access 权限"
    done
done

# 仅首次生成默认配置。分离安装在向导明确选择后台转发之前留空。
if [ ! -e "$config" ]; then
    admin=127.0.0.1:8085
    if [ "${3:-}" = separated ]; then admin=; fi
    cat >"$config" <<CONFIG
# 对外 HTTP 端口，修改后执行 ./start-site-request.sh
server.port=80
# 可选的管理后台地址，主机:端口。留空关闭转发。
server.admin.domain=$admin
# 明细保留天数，包含今天。0 表示永久保留。
logs.retention.days=30
CONFIG
fi
runuser -u "$account" -- test -r "$config" || fail "访问服务账号无法读取 $config"
# 生成独立的后台启动脚本，不依赖安装时的临时目录。
cat >"$starter" <<'START'
#!/bin/sh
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
socket=/run/wangmarket-seo/control.sock
service=site-request

config=/mnt/wangmarket/config.properties
# 与 Rust 配置一致，省略端口时使用 80。检查阶段不创建或修改文件。
port=80
if [ -f "$config" ]; then
    port=$(awk -F= 'BEGIN {p=80} /^[[:space:]]*server[.]port[[:space:]]*=/ {p=$2; gsub(/^[[:space:]]+|[[:space:]]+$/, "", p)} END {print p}' "$config")
fi
case "$port" in ''|*[!0-9]*) fail "$config 的 server.port 必须为 1 到 65535 的整数" ;; esac
[ "$port" -ge 1 ] && [ "$port" -le 65535 ] || fail "$config 的 server.port 超出范围"

# 确认实际监听进程、管理套接字和发布目录均已就绪。
ready() {
    pid=$(systemctl show -p MainPID "$service" | cut -d= -f2)
    [ "$pid" -gt 0 ] && [ "/proc/$pid/exe" -ef "$program" ] &&
        [ -S "$socket" ] && [ -w "$socket" ] && [ -w /mnt/wangmarket/site ] &&
        ss -ltnp "sport = :$port" | grep -q "pid=$pid,"
}

# 由 systemd 管理后台进程，关闭 SSH 后继续运行。
systemctl restart "$service" || fail "重启失败，请查看 journalctl -u $service"
for i in 1 2 3 4 5 6 7 8 9 10; do
    if ready; then echo "网站访问服务已启动，公网端口 $port"; exit 0; fi
    sleep 1
done
fail "服务未就绪，请检查 $port 端口及管理套接字"
START
chmod 0755 "$starter"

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
fail "访问服务启动失败，请检查 $port 端口和执行权限"
