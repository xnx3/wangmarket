# site-request 公网访问服务

此目录是独立的 Rust 工程。程序根据 HTTP 请求的域名，在内存中找到站点并检查冻结、到期和欠费状态。自动二级域名、主域名及附加域名共同访问 `/mnt/wangmarket/site/<site.id>/`。访问程序提供首页、静态文件、HEAD 和单段断点续传。

## 构建与测试

在 Linux 上运行 `cargo test --locked`。构建与旧版 CentOS 发布机兼容的 x86_64 静态二进制时，安装 Rust 的 `x86_64-unknown-linux-musl` 目标，再运行 `cargo build --locked --release --target x86_64-unknown-linux-musl`。

## 安装与迁移

1. Linux x86_64 服务器使用 systemd。安装器接收二进制及其旁边的同名 `.service` 文件，运行 `sh install.sh install /临时目录/site-request`。安装器创建站点、模板、状态和日志目录，设置监听低端口的权限并启动服务。
2. `/mnt/wangmarket/config.properties` 中的 `server.port` 默认是 80，`server.admin.domain` 默认是 `127.0.0.1:8085`。后台地址可指向其他内网服务器，省略或留空会关闭转发。分离部署安装向导根据用户选择启用转发。
3. 修改配置后执行 `/mnt/wangmarket/start-site-request.sh`。启用转发后可直接用服务器 IP 打开安装向导。Java 启动时同步系统域名及所有站点，访问服务重启时从 `/mnt/wangmarket/data/sites.json` 加载。
4. 旧版同机部署使用版本升级脚本备份并迁移站点和模板、交接 HTTP 端口。后续版本按需调用 `SiteRequestUpgrade` 更新实际网站服务器上的程序。

管理命令通过 `/run/wangmarket-seo/control.sock` 与服务通信。后台的 SSH 账号须能访问此套接字。总后台站点详情的「同步公网状态」可补同步已保存的冻结、续期或多域名变更。

## 本机管理命令

管理命令从标准输入接收 UTF-8 JSON。`expires_at` 使用 Unix 秒，`0` 表示无有效期限制。

| 命令 | 输入 | 用途 |
| --- | --- | --- |
| `site system` | `{"admin":"admin.example.com","attachments":"files.example.com"}` | 更新系统入口 |
| `site sync` | `{"id":42,"domains":["example.com","www.example.com"],"frozen":false,"expires_at":0,"arrears":false}` | 同步一个站点，空域名数组解除全部映射，欠费标记省略时为 false |
| `site import` | 站点记录 JSON 数组 | 按编号合并，同步后保留各站已发布标记 |
| `site arrears` | `[[42,true],[57,false]]` | 批量设置已有站点的欠费状态，true 表示暂停网站和附件访问，false 解除欠费限制 |
| `site delete` | `{"id":42}` | 删除站点及域名映射，访问流量自然过期 |

环境变量 `WANGMARKET_SEO_WEB_ROOT`、`WANGMARKET_SEO_STATE`、`WANGMARKET_SEO_LOGS`、`WANGMARKET_SEO_SOCKET` 和 `WANGMARKET_SEO_LISTEN` 可用于本机联测。事先创建日志目录，将日志、状态文件和管理套接字放在站点目录之外。

## 网站空间

每天按网站服务器本地时间凌晨 1 点，在独立线程中遍历 `/mnt/wangmarket/site/<site.id>/`。汇总普通文件的逻辑字节数，跳过符号链接，空目录记为 0，冻结、到期及欠费站点照常统计。当天凌晨 1 点以后启动时会补做当天缺少的统计。

运行 `/mnt/wangmarket/site-request storage list` 直接读取最近一次完整结果 `/mnt/wangmarket/data/storage.json`，查询时无需扫描目录。示例输出为 `{"date":"2026-05-03","sites":[{"siteId":42,"bytes":15360}]}`。首次采集完成前命令返回错误，采集失败时保留上一份完整文件，30 分钟后重试。

`date` 是采集日。资源统计插件在 5 月 3 日凌晨 4 点使用 5 月 3 日的空间快照和 5 月 2 日的流量结算 5 月 2 日费用。分离部署时，后台的 SSH 账号还需要通过 SFTP 读取快照。

## 流量与访问明细

运行 `/mnt/wangmarket/site-request traffic list` 查询今天的所有站点流量。指定日期时使用 `/mnt/wangmarket/site-request traffic list 2026-05-02`。按公网服务器本地日期查询今天、昨天和前天，超出范围或日期无效时命令返回错误。输出为 JSON 数组，例如 `[{"siteId":42,"bytes":15360}]`。内存累计值在服务重启后清零。

主域名和附加域名共享站点编号。按请求开始日期归档，响应结束或中断时累计交给 HTTP 层的资源正文字节。分段下载按已输出部分统计，HEAD、304、跳转和错误响应计零字节。浏览器或 CDN 直接命中的请求只有到达本服务时才会产生记录。

访问明细按天追加到 `/mnt/wangmarket/logs/YYYY-MM-DD.log`。每行一个 JSON 对象，包含请求时间（Unix 秒）、站点编号、域名、路径、连接端 IP、方法、状态码、字节数、User-Agent 和 Referer。所有站点共用队列，满 50 条、最早一条等待 60 秒或正常停服时写出。队列满时跳过新明细及其流量并告警。三天保留期仅适用于内存汇总。

## 健康检查

访问 `GET /health` 可用公网机 IP 或域名。接口读取内存标记，免记日志和流量。后台写入任务每秒重试，连续第 11 次出现同一错误时检查日志目录所在分区，暂停统计并保留当前批次，网站文件照常提供。每 60 秒尝试补写剩余字节，成功后恢复统计。暂停期间的请求跳过统计。

| HTTP 状态 | 响应正文 | 含义 |
| --- | --- | --- |
| 200 | `OK` | 正常 |
| 500 | `Disk full` | 日志分区可用空间或 inode 耗尽 |
| 500 | `Log write failed` | 其他持续写入错误 |
