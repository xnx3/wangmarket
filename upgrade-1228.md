# 网市场 7.4.0 升级到 8.0.0 并验收

请在用户指定的那台 Linux 服务器上完成一次手动升级，随后实际访问管理后台、已发布的网站和旧附件，检查数据、插件、日志及流量，最后按第 7 节汇报。即使脚本退出码为 0，也要做完第 4、5 节。此次仅操作指定服务器，保留全局升级列表 `version.list` 的现有发布进度。

**适用范围**　旧版 Java 在同一台机器上提供后台和网站访问，使用 `/mnt/tomcat8`，主程序为 `wangmarket-7.4.0.jar`，首次安装 `site-request`。这一步会短暂停止 Tomcat。请安排在访问较少时执行，文件复制和端口交接期间尽量避免上传、编辑、发布。第 3 节在后台执行升级，SSH 断开后按日志核对进度。上次执行中断时先看第 2.2 节。

## 1. 升级前先记录能正常工作的样本

先确认目标服务器与用户指定的机器一致。只使用已有授权的登录方式。在报告中隐去密码、密钥、Cookie、带签名的 URL 和用户隐私数据。

| 记录项 | 升级前要做的事 | 升级后怎样对照 |
| --- | --- | --- |
| 管理后台 | 记录原登录网址、协议、端口，打开登录页。有可用会话时记录站点总数和样本站点 ID | 用原入口重新登录，进入站点列表和同一站点详情 |
| 已发布网站 | 选有内容、正常有效的老站，记录站点 ID、域名、首页标题、一个内页地址及可辨认正文。有第二个站点时选内容不同的样本 | 相同网址返回对应站点的内容，内页、样式、脚本和图片正常 |
| 域名 | 记录样本站点已有的自动二级域名、主域名和附加域名 | 同站各域名显示同一站点，不同站点内容各自正确 |
| 旧附件与模板 | 从老页面选一张图片、一个已有下载文件和一份模板 CSS，记录实际 URL、类型和大小。确认附件由本地、OBS/OSS 还是 CDN 提供 | 打开原 URL，对照实际内容。对本地文件再比较迁移前后的文件内容 |
| 插件 | 记录三个可选插件是否安装及版本，见下节 | 对照升级后的 JAR 和对应功能 |

用实际地址访问，记录跳转后的最终地址、HTTP 状态和可辨认内容。遇到升级前已有的异常单独记下。没有已发布站点、没有登录权限或没有某类样本时，明确记录缺项，继续其他能做的检查。保留原 DNS、CDN、存储配置和旧文件，先用现成页面验收，避免重新生成整站覆盖原始现场。

## 2. 核实版本、目录和运行环境

以 root 在 Bash 中执行。以下命令分段运行，逐项阅读输出。若执行工具每次打开新会话，请在下一段重新设置用到的变量。

```bash
hostname
id -u
uname -sm
grep -E '^(NAME|VERSION_ID)=' /etc/os-release
date '+%F %T %Z'
test -d /run/systemd/system && echo 'systemd 已运行'
for tool in bash nohup tar wget unzip curl systemctl runuser install useradd; do
    command -v "$tool" || echo "缺少 $tool"
done
if command -v python3 >/dev/null; then
    python3 --version
else
    echo '7.4.0 首次升级时由第 3 节脚本自动安装 Python 3'
    command -v dnf || command -v yum || command -v apt-get || echo '缺少支持的包管理器，见 2.1'
fi
web=/mnt/tomcat8/webapps/ROOT
lib="$web/WEB-INF/lib"
props="$web/WEB-INF/classes/application.properties"
ls -l /mnt/tomcat8/conf/server.xml "$props" /mnt/tomcat8/bin/{startup,shutdown}.sh
find "$lib" -maxdepth 1 \( -name 'wangmarket-[0-9]*.jar' -o -name 'wangmarket.plugin.templateCenter-*.jar' -o -name 'wangmarket.plugin.htmlSeparate-*.jar' -o -name 'wangmarket.plugin.adminapi-*.jar' \) -print
grep -E '^[[:space:]]*(wangmarket\.deployment\.mode|fileupload\.storage\.local\.path|fileupload\.keep-local-copy)[[:space:]]*=' "$props" || true
if [ -d /mnt/wangmarket ]; then ls -ld /mnt/wangmarket /mnt/wangmarket/*; fi
systemctl is-active site-request || true
df -h /mnt "$web"
df -i /mnt "$web"
```

执行第 3 节前核对以下条件。

- 账号 UID 为 0，系统为 Linux x86_64，systemd 正常，Tomcat 启停脚本可执行，以上工具可用。安装器还会检查 `flock`、`setcap`、`ss`、`setfacl` 等，缺少时会尝试从系统软件源安装。确认服务器可访问 Gitee、下载站及需要用到的软件源。
- 主程序 JAR 恰好一个，名称为 `wangmarket-7.4.0.jar`。早于 7.4.0 时按原升级列表逐级升级。若已是 8.0.0 且已安装访问服务，直接做第 4、5 节的运行检查并注明既有安装。分离部署、多个主包、已有半安装状态或目标目录有来源不明的同名文件时，先核实现场，避免重复交接。
- 在 `/mnt/tomcat8/conf/server.xml` 本地核对启用的普通 HTTP Connector 和端口。脚本需要唯一的普通 HTTP Connector。区分已有 HTTPS、AJP、注释和前置代理，只记录所需的端口。已有 `/mnt/wangmarket/config.properties` 时核对其中的 `server.port`，脚本会优先沿用此值。
- 脚本从 `fileupload.storage.local.path` 取得旧文件根目录，缺省为 `/mnt/tomcat8/webapps/ROOT`。对实际存在的 `site/`、`websiteTemplate/` 用 `du -sh` 估算大小。用 `df -h` 和 `df -i` 检查实际目标分区，已有独立挂载时查对应挂载点。要能同时容纳压缩归档、迁移副本、程序包及运行日志，图片和视频压缩后可能仍接近原大小。
- 检查旧站文件是否按 `site/<数字站点ID>/` 存放。脚本只复制这些编号目录和 `websiteTemplate/` 中缺失的普通文件，跳过符号链接，已有目标文件优先。若旧站依赖其他目录、链接或自定义挂载，先核实其实际内容和迁移安排。遇到无法确认的迁移选择，列出具体差异给用户决定。

### 2.1 老服务器缺少 Python 3 时怎样继续

**若上次使用旧脚本，在最初的工具检查处仅报 `缺少 python3` 就退出**，该次执行尚未迁移文件、修改端口或停止 Tomcat。核对当前仍为 7.4.0 且其他前置条件满足后，直接执行下方第 3 节，重新下载新版脚本。服务器上缓存的旧脚本仍会报同样的错误。

新版脚本确认是 7.4.0 同机首次升级后，优先复用现有 `python3`。缺少时按顺序选择可用的 `dnf`、`yum` 或 `apt-get`，从现有系统软件源安装 `python3`。随后验证解释器和解析 Tomcat 配置、选择端口、迁移站点文件所需的标准库。预检时只缺少 `python3` 且有可用的包管理器，可以继续第 3 节。

若缺少包管理器、CentOS 7 软件源失效、找不到安装包或解释器验证失败，脚本会在创建迁移目录和停止 Tomcat 前退出。检查升级日志中第一条具体错误，记录系统版本并核对原网站仍能访问。保留当前软件源和系统自带的 `/usr/bin/python`，将具体问题和处理选项交给用户确认。修复依赖后重新执行第 3 节。

### 2.2 已经交接端口，SSH 会话中断后怎样继续

先在服务器核实当前状态。下例中的 8080 是旧版网站端口，按本次实际值替换。查本轮日志中记录的备份目录，读取其中的 `ports`，第二列是新版 Tomcat 内部端口，也要核对。若用第 3 节的新命令启动，先查本轮脚本路径对应的退出码。

```bash
tail -n 60 /root/wangmarket-upgrade-8.0.log
pgrep -f '[v]7[.]4[.]0-v8[.]0[.]0[.]sh' || true
pgrep -f '[o]rg.apache.catalina.startup.Bootstrap' || true
ls -l /mnt/tomcat8/webapps/ROOT/WEB-INF/lib/wangmarket-[0-9]*.jar
systemctl show site-request -p LoadState -p ActiveState -p MainPID
if [ -e /mnt/wangmarket/site-request ]; then ls -l /mnt/wangmarket/site-request; fi
ss -ltnp
tail -n 60 /mnt/tomcat8/logs/catalina.out
```

- **升级或恢复进程仍在运行**　继续观察本轮日志和监听情况，等它结束。重复启动可能同时操作同一批文件。
- **已切换至 8.0.0**　核对本次备份目录的 `sites-synced`、服务、端口和原登录入口。满足成功条件时直接做第 4、5 节。若只完成部分切换，先查第 6 节。
- **已回到 7.4.0**　确认上一轮进程已退出，主包、插件、`server.xml` 已恢复，`site-request` 程序和服务已撤回。保留原目录、迁移副本和备份。一次新的升级会使用新的备份目录及同步标记，已复制的同名文件会保留。

当前版本脚本在切换前会执行 `shutdown.sh`，Tomcat 已退出时这一步可能报错。对于已经恢复到 7.4.0 的机器，若原 Tomcat 进程存在，先查它的启动日志并等待就绪，避免重复启动。若确认该进程已退出、原端口空闲，按原运行账号、Java 环境和原服务方式启动一次。原本用 Tomcat 自带脚本启动的机器可执行下列命令。

```bash
nohup /mnt/tomcat8/bin/startup.sh </dev/null >>/mnt/tomcat8/logs/catalina.out 2>&1 &
```

等 `ss -ltnp` 显示原端口由 Tomcat 监听，再检查原登录地址，例如 `curl --noproxy '*' -sS --max-time 10 -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8080/login.do`。确认上次升级中止的具体原因已解决后，使用第 3 节的后台命令重新发起升级。后续验收以本次 8.0.0 的结果为准。

### 2.3 上次报“云存储地址缺少主机名”，没有生成 sites-synced

Java 启动会先同步系统入口和站点。两项都成功后才写本轮 `sites-synced`。若日志中出现上述报错，先核对云存储实际提供的地址格式。旧版 `site-request` 会将 `//cdn.example.com/old/` 解析为路径，导致系统入口同步失败。等待更长时间无法补齐这次确认。

若地址以 `//` 开头且包含合法主机名，确认第 3 节的下载地址已经提供包含修正 `0cfc41c6` 的 `site-request`，并已刷新该文件的 CDN 缓存，再重新升级。脚本每次从下载站取程序。若旧包仍被缓存，先联系发布方。保留原数据库和网页中的地址，让 Java 在下次启动时重新同步并创建标记。

修正版只为服务端获取历史页面的地址补 `http:`，例如 `http://cdn.example.com/old/`。已有 `http://`、`https://` 沿用原值。浏览器里的 `//` 仍会跟随页面协议。若实际配置只有路径或缺少域名，先请用户核实正确的云端地址。验收时选择一个允许回源且本地确实缺失的历史页面，确认能正常取回并写入站点目录，保留已存在的本地页面。

## 3. 下载并在后台执行一次升级

使用部署仓库已核对的固定提交 `c24a9e414843826efcaca144bb76213c07cf925d`。整段在 Bash 中运行。脚本自行停止和启动 Tomcat，下载失败或语法检查失败会在执行前退出。日志追加到 `/root/wangmarket-upgrade-8.0.log`，记录本次开始时间以区分历史执行。

```bash
(
    set -e
    cd /root
    url='https://gitee.com/leimingyun/wangmarket_deploy/raw/c24a9e414843826efcaca144bb76213c07cf925d/upgrade/v7.4.0-v8.0.0.sh'
    script=$(mktemp /root/v7.4.0-v8.0.0.sh.XXXXXXXX)
    log=/root/wangmarket-upgrade-8.0.log
    wget -nv -O "$script" "$url"
    test -s "$script"
    bash -n "$script"
    # 关闭终端时由 nohup 忽略 SIGHUP。标准流直接连接文件，避免终端上的 tee 退出后中断升级。
    echo "开始 $(date '+%F %T %Z')，脚本 $script" >> "$log"
    nohup bash -c '
        bash "$1"
        rc=$?
        echo "脚本 $1 升级退出码 $rc"
        exit "$rc"
    ' _ "$script" </dev/null >>"$log" 2>&1 &
    echo "后台进程 $!，本次脚本 $script，日志 $log"
)
```

保存上面输出的进程号和脚本完整路径。启动命令返回后继续跟进。使用下方命令查进度，每次只读最后几行，SSH 断开后重新连接也可查看。根据**本次脚本完整路径**查找“升级退出码”，避免误读上一次结果。

```bash
tail -n 40 /root/wangmarket-upgrade-8.0.log
```

后台进程仍在时继续等待。若进程退出且缺少本轮结果，按第 2.2 节检查。退出码为 0 后继续第 4、5 节，非零转第 6 节。升级过程如下。

1. 创建 `/mnt/wangmarket/` 下的 `site/`、`websiteTemplate/`、`data/`、`logs/` 和本次独立的 `backup-XXXXXXXX/`，备份原配置和主程序。选用原公网端口，Tomcat 改为监听 `127.0.0.1`，内部端口从 8085 起找可用值并跳过公网端口。
2. 下载下表中的适用文件，从新版主 JAR 提取安装器和 systemd 服务文件。可选插件只更新已安装的旧版，保留已达到目标或更高版本的插件。其余插件沿用原有安装。
3. 存在待迁移目录时创建并核对 `files.tar.gz`，复制时核对文件内容，保留原目录。该归档覆盖脚本选中的本地目录，数据库和云端对象另行管理。
4. 停止 Tomcat，交接端口、替换程序包，安装并启动 `site-request`，设置站点目录及后续新建目录的访问权限，再启动新版 Tomcat。
5. 等待 Java 完成系统入口和全站同步，在本次备份目录创建空文件 `sites-synced`，并通过公网端口请求 `/health` 和 `/login.do`。成功时输出实际网站端口、管理后台地址和备份目录。保存这一行。

| 文件 | 脚本使用的下载地址 |
| --- | --- |
| 主程序 8.0.0 | <http://down.zvo.cn/wangmarket/version/v8.0/wangmarket-8.0.0.jar> |
| 网站访问程序 | <http://down.zvo.cn/wangmarket/version/v8.0/site-request> |
| 私有模板库 1.6 | <https://down.zvo.cn/wangmarket/plugin/templateCenter/wangmarket.plugin.templateCenter-1.6.jar> |
| 网站分离 1.16 | <https://down.zvo.cn/wangmarket/plugin/htmlSeparate/wangmarket.plugin.htmlSeparate-1.16.jar> |
| 管理 API 1.4 | <https://down.zvo.cn/wangmarket/plugin/adminapi/wangmarket.plugin.adminapi-1.4.jar> |

## 4. 核对服务、程序包和本次同步

将下面的 `backup` 替换成第 3 节本次成功输出中的完整目录。`ports` 依次记录网站端口和 Tomcat 端口。`sites-synced` 是空文件，只有本次目录内的标记能证明本轮 Java 启动完成同步。复查已有 8.0.0 安装时跳过这两项历史标记检查。

```bash
root=/mnt/wangmarket
lib=/mnt/tomcat8/webapps/ROOT/WEB-INF/lib
backup=/mnt/wangmarket/backup-XXXXXXXX
cat "$backup/ports"
test -f "$backup/sites-synced" && echo '本次同步已完成' || echo '缺少本次同步标记'
systemctl is-active site-request
systemctl is-enabled site-request
systemctl show site-request -p MainPID -p User -p Group -p ActiveState -p SubState
ls -ld "$root"/{site,websiteTemplate,data,logs} /run/wangmarket-seo/control.sock
ls -l "$root"/{site-request,start-site-request.sh,data/sites.json}
find "$lib" -maxdepth 1 \( -name 'wangmarket-[0-9]*.jar' -o -name 'wangmarket.plugin.templateCenter-*.jar' -o -name 'wangmarket.plugin.htmlSeparate-*.jar' -o -name 'wangmarket.plugin.adminapi-*.jar' \) -print
grep -E '^server\.(port|admin\.domain)=' "$root/config.properties"
port=$(awk -F= '$1=="server.port" {print $2}' "$root/config.properties")
backend=$(awk -F= '$1=="server.admin.domain" {print $2}' "$root/config.properties")
ss -ltnp "sport = :$port"
ss -ltnp "sport = :${backend##*:}"
curl --noproxy '*' -sS --max-time 10 -w ' HTTP %{http_code}\n' "http://127.0.0.1:$port/health"
curl --noproxy '*' -sS --max-time 15 -o /dev/null -w '登录入口 HTTP %{http_code}\n' "http://127.0.0.1:$port/login.do"
python3 - <<'PY'
import json
with open('/mnt/wangmarket/data/sites.json', encoding='utf-8') as f:
    sites = json.load(f)['sites']
print('同步站点数', len(sites), '登记域名数', sum(len(site['domains']) for site in sites))
PY
```

- 服务应为 `active`、`enabled`，运行用户为 `wangmarket-seo`。公网 HTTP 端口由 `site-request` 监听，内部地址与 Java 监听一致。以实际值为准，例如公网 8085 时 Java 可能为 8086。
- 主 JAR 应只有 `wangmarket-8.0.0.jar`。逐个对照原有插件，确认旧包和新包没有同时加载。检查 Tomcat 日志中是否出现启动、类加载或同步异常。
- `/health` 预期 HTTP 200 且正文为 `OK`。它反映日志写入状态。登录页应返回正常页面或预期跳转，跳转需在浏览器跟到最终页面。出现安装向导时停止操作，保留原数据库和配置，转第 6 节。
- 对照原有站点数量与样本站点 ID。无域名站点也会同步。历史重复域名由较小的站点 ID 接管，原数据库记录保留。若数量或归属异常，先查同步日志。

## 5. 用真实业务验收

### 5.1 先验证用户原有的入口

1. 在浏览器用原后台网址登录，确认验证码、登录跳转、会话保持、菜单、站点列表和详情可用。原先通过 IP 登录的也用原 IP 和原端口复测。需要用户本人登录时请用户在浏览器完成，继续其他可独立执行的检查。
2. 打开第 1 节选取的真实首页、内页及已有别名，核对标题、正文和站点归属。检查浏览器中图片、CSS、JavaScript 和下载文件的响应，防止把返回 200 的错误页或登录页当作资源。已有 HTTPS 或 CDN 时同时验证原公网网址。
3. 通过管理后台打开已安装插件的实际页面。模板库检查模板列表、预览图和样式，网站分离插件检查现有配置页面，管理 API 用已有授权的只读业务请求核对结果。对无权限测试的功能记录原因。
4. 有获准写入的测试站点时，再通过原管理入口上传一张新命名的小图片，在测试内容中引用并正常发布，检查图片、预览和发布后页面。记录产生的测试数据。真实客户内容只做读取比对，避免覆盖已有文章、删除附件、变更域名或触发生产站整站生成。

### 5.2 直连本机验证网站服务

在网站服务器上执行，先把示例域名和路径改成第 1 节的真实值。域名只填主机名，路径使用浏览器中的 URL 编码。以下命令以真实域名请求本机的 HTTP 端口，保留 Host，便于区分本机与 CDN 缓存返回的结果。附件段只适用于实际由本机承载的独立附件域名。

```bash
port=$(awk -F= '$1=="server.port" {print $2}' /mnt/wangmarket/config.properties)
site_host='www.example.com'
page='/news/123.html'
day=$(date +%F)
probe="wangmarket-upgrade-$(date +%s)"
echo "验收日期 $day，日志标识 $probe"
curl --noproxy '*' --resolve "$site_host:$port:127.0.0.1" -sS --max-time 20 \
    -A "$probe" -e "http://$site_host:$port/" -o /dev/null \
    -w '内页 HTTP %{http_code} 类型 %{content_type} 下载 %{size_download} 字节\n' \
    "http://$site_host:$port$page"
```

预期已发布的内页为 200，类型和字节数符合实际页面。对首页和已有附加域名重复检查。原来通过独立附件域名访问的本机文件，可选一个大于 16 字节的已有图片或视频检查分段下载。

```bash
file_host='files.example.com'
file_path='/site/123/news/a.jpg'
curl --noproxy '*' --resolve "$file_host:$port:127.0.0.1" -sS --max-time 20 \
    -A "$probe" -e "http://$site_host:$port$page" -r 0-15 -D - -o /dev/null \
    -w '附件 HTTP %{http_code} 下载 %{size_download} 字节\n' \
    "http://$file_host:$port$file_path"
```

预期分段请求为 206，`Content-Range` 从 0 到 15，收到 16 字节。站点域名下的 `/fileupload/...` 用原站点域名和原路径测试。附件入口为 IP 或后台域名时按原后台入口验收。

### 5.3 核对文件和存储方式

- **本地存储**　从旧根目录和 `/mnt/wangmarket/` 各取同一站点的页面、图片、下载文件和模板资源，在服务器上用 `cmp` 逐个比较。例如旧目录为默认值时，替换实际相对路径后执行 `cmp /mnt/tomcat8/webapps/ROOT/site/123/news/a.jpg /mnt/wangmarket/site/123/news/a.jpg`。返回 0 表示一致。有差异先保留两份，核对是否为迁移期间的新上传或已有目标文件。
- **OBS、OSS 等第三方存储**　保持原存储和域名解析。Java 的 `application.properties` 中 `fileupload.keep-local-copy` 缺省或为 `false` 时，按原云端地址验证附件。已设为 `true` 时，核对新上传的文件在云端和 `/mnt/wangmarket/site/<站点ID>/` 下各有一份，比较内容。历史附件需按原路径另行迁移，缺失的附件在本机返回 404。记录缺失范围，保留原解析。
- **历史页面和私有模板**　开启云存储副本后，历史页面的可选独立回源地址在 `/mnt/wangmarket/config.properties` 的 `fileupload.origin-url`，缺省只查本机。模板公开资源位于 `websiteTemplate/<模板编码>/`。模板导入包通过 Java 的存储组件或独立 CDN 读取，验收时用模板库功能验证导入，公网模板目录下的 `.wscso` 返回 404 属于预期。

### 5.4 核对访问明细和当日流量

沿用 5.2 的 `day` 和 `probe`。明细满 50 条或最早一条等待 60 秒后批量追加。可先完成其他检查，超过 60 秒再查一次。跨午夜时按请求开始时服务器的本地日期查询。

```bash
grep -F "$probe" "/mnt/wangmarket/logs/$day.log" | tail -n 10
/mnt/wangmarket/site-request traffic list "$day"
```

日志应包含该次请求的 `siteId`、域名、路径、时间、状态码、字节数、`userAgent` 和 `referer`。核对站点 ID 和下载字节数，分段请求按实际返回量计入。日累计包含其他访客，多个域名合计到同一站点。`/health`、后台转发、公共模板资源和 CDN 直接命中的请求不计入站点流量。内存统计只保留今天、昨天和前天，服务重启后重新累计。

## 6. 失败时保留现场并核对恢复结果

先记录出错时间、第一条具体错误、退出码、实际端口和备份目录。SSH 中断后按第 2.2 节核对升级进程和日志进度。按本次时间段在服务器本地查看以下信息，汇报时仅摘录脱敏的相关行。

```bash
tail -n 100 /root/wangmarket-upgrade-8.0.log
systemctl status site-request --no-pager
journalctl -u site-request -n 100 --no-pager
tail -n 120 /mnt/tomcat8/logs/catalina.out
df -h /mnt/wangmarket
df -i /mnt/wangmarket
```

| 出现情况 | 接手人应做的检查 |
| --- | --- |
| 下载、解包、归档或迁移阶段失败 | 此时通常尚未停 Tomcat。验证旧版本主包、原端口、后台及样本站点仍能访问。保留日志和已经复制的文件 |
| 已开始切换或输出“交接失败，恢复原服务” | 脚本在旧 Tomcat 停止命令成功后设置自动回退。等待本轮结束，核对原 server.xml、7.4.0 主包、原插件、Tomcat 监听，以及原登录、网站和附件实际恢复情况。异常中断或恢复命令失败时需逐项确认 |
| 等待站点同步超时 | 核对本次 `sites-synced`、Tomcat 中“启动时同步网站访问配置失败”等日志、控制套接字和服务日志，保留具体失败原因 |
| 健康检查 500 | `Disk full` 查磁盘和 inode，`Log write failed` 查日志目录权限和写入错误。服务暂停统计，每 60 秒尝试补写。原因消除后复查健康接口并用新请求验证日志恢复 |
| 后台异常、网站错站、旧附件缺失或升级成功后验收失败 | 对比原入口、端口、站点 ID、实际存储和新旧文件。保留两边数据，报告哪些用户路径受影响。脚本成功退出后的业务验收失败需单独处理 |

保留旧站目录、云端数据、备份和日志。发现数据差异、恢复不完整或需要手工改动现有用户数据时，先把现象、可选处理办法和影响交给用户确认。避免重复执行升级、覆盖同名文件或清空站点状态。若升级已经完成，再次执行此脚本会重启访问服务，无法重新完成首次迁移验收。

## 7. 给用户的交付结果

按实际结果填表，逐项使用“通过、失败、未验证、不适用”，说明未验证的原因。报告最后明确当前运行版本、用户能否正常使用、还剩哪些问题。只有升级成功、后台实际登录、原站和旧附件访问、数据核对以及适用的功能检查均通过时，才报告“升级并验收通过”。缺少真实登录或站点样本时，注明“已升级，部分验收待完成”及缺项。若发生回退，报告实际恢复结果。

| 项目 | 实测结果与证据 |
| --- | --- |
| 目标服务器、起止时间、原版本和当前版本 | |
| 脚本退出码、日志路径、本次备份目录 | |
| 公网 HTTP 端口、Tomcat 内部地址、服务状态、健康响应 | |
| 同步标记、站点数、样本站点 ID 和域名归属 | |
| 后台原入口、真实登录、站点列表和详情 | |
| 首页、内页、附加域名、旧附件、模板资源及新旧文件对照 | |
| 三个插件的原版本、现版本和功能检查 | |
| 原存储模式、测试上传与发布结果、测试数据位置 | |
| 访问明细、当日流量、异常日志及处理情况 | |
