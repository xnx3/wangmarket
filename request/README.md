# site-request 公网访问服务

此目录是独立的 Rust 工程。程序根据 HTTP 请求的域名，在内存中找到站点并检查冻结和到期状态。主域名及附加域名共同访问 `/mnt/web/<主域名>/`，继续使用后台现有的 SSH/SFTP 发布方式。访问程序提供首页、静态文件、HEAD 和单段断点续传。

## 构建与测试

在 Linux 上运行 `cargo test --locked`。构建与旧版 CentOS 发布机兼容的 x86_64 静态二进制时，安装 Rust 的 `x86_64-unknown-linux-musl` 目标，再运行 `cargo build --locked --release --target x86_64-unknown-linux-musl`。

## 安装与迁移

1. 创建由 root 管理、权限为 `0755` 的 `/mnt/wangmarket`，把构建产物安装为 `/mnt/wangmarket/site-request`。创建 `wangmarket-seo` 系统用户和同名组。用 `install -d -o wangmarket-seo -g wangmarket-seo -m 0750 /mnt/wangmarket/data /mnt/wangmarket/logs` 分别创建站点状态和访问日志目录。
2. 让服务用户能读取 `/mnt/web` 下的已发布文件，并能在 `/mnt/web` 创建和改名站点目录。如果发布机存在旧版的 `/mnt/wangmarket-drafts`，授予服务用户目录搜索权限，迁移旧草稿时还需授予该目录写权限。现有以 root 连接的测试配置可继续使用。使用普通账号发布时，SSH 发布账号和访问服务使用相同的系统用户，并为该用户配置已有站点目录的读写权限。访问服务以普通用户运行，安装时执行 `setcap cap_net_bind_service=+ep /mnt/wangmarket/site-request` 以允许监听 HTTP 80。替换二进制后重新设置该权限。
3. 安装同目录下的 `site-request.service`，运行 `systemctl daemon-reload`。若已有服务占用 80，可在 systemd 覆盖配置中临时设置 `Environment=WANGMARKET_SEO_LISTEN=127.0.0.1:18080`，先在本机启动并验收。
4. 已有 SEO 站点在总管理员登录后，通过 `/admin/site/exportSeoSites.json` 保存站点记录。发布机上运行 `/mnt/wangmarket/site-request site import < sites.json`。导入使用现有站点目录，域名冲突或目录缺失时整批返回失败。在测试监听端口检查主域名、附加域名、首页和附件。
5. 验收后让原 HTTP 服务释放 80，清除临时监听配置，再执行 `systemctl daemon-reload`、`systemctl restart site-request` 和 `systemctl enable site-request`。服务开机后从 `/mnt/wangmarket/data/sites.json` 恢复站点状态。原站点目录继续用于发布。

管理命令通过 `/run/wangmarket-seo/control.sock` 与服务通信。后台的 SSH 账号须能访问此套接字。总后台站点详情的「同步公网状态」可补同步已保存的冻结、续期或多域名变更。

## 本机管理命令

管理命令从标准输入接收 UTF-8 JSON。`expires_at` 使用 Unix 秒，`0` 表示无有效期限制。

| 命令 | 输入 | 用途 |
| --- | --- | --- |
| `site bind` | `{"site": {…}, "previous": null}` | 首次绑定。换绑时 `previous` 填原主域名 |
| `site unbind` | `{"id":42,"domain":"example.com"}` | 核对当前主域名，撤下主域名及附加域名，整站目录暂存至 `/mnt/web/42/`，重新绑定时恢复 |
| `site sync` | `{"id":42,"domain":"example.com","aliases":["www.example.com"],"frozen":false,"expires_at":0}` | 更新已建目录的站点访问记录 |
| `site import` | 由站点记录组成的 JSON 数组 | 批量迁移，按站点 ID 更新 |

环境变量 `WANGMARKET_SEO_WEB_ROOT`、`WANGMARKET_SEO_STATE`、`WANGMARKET_SEO_SOCKET` 和 `WANGMARKET_SEO_LISTEN` 可用于本机联测。状态文件和管理套接字放在站点目录之外。
