mod access;
mod config;
mod origin;
mod sites;
mod ssl;
mod storage;
mod traffic;
mod web;

use std::env;
use std::fs::{self, File, OpenOptions};
use std::io;
use std::os::unix::fs::{FileTypeExt, OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::time::Duration;

use hyper::server::conn::http1;
use hyper::service::service_fn;
use hyper_util::rt::{TokioIo, TokioTimer};
use rustix::fs::{flock, FlockOperation};
use serde::{Deserialize, Serialize};
use sites::{Site, Sites};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, UnixListener, UnixStream};
use tokio::signal::unix::{signal, SignalKind};
use tokio::sync::Semaphore;
use tokio::time::timeout;
use tokio_rustls::TlsAcceptor;

const MAX_CONTROL_BYTES: u64 = 8 * 1024 * 1024;
const CONTROL_TIMEOUT: Duration = Duration::from_secs(90);

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct SiteId {
    id: u32,
}

#[derive(Deserialize, Serialize)]
#[serde(tag = "operation", rename_all = "snake_case", deny_unknown_fields)]
enum Command {
    System { system: sites::System },
    Ssl { action: ssl::Action },
    Delete { site: SiteId },
    Sync { site: Site },
    Import { sites: Vec<Site> },
    // 每行仅有站点编号和最新欠费标记，批量扣费不会覆盖并发修改的域名、冻结及有效期。
    Arrears { changes: Vec<(u32, bool)> },
    Traffic { date: Option<String> },
}

#[derive(Deserialize, Serialize)]
#[serde(untagged)]
enum Reply {
    Https {
        ready: bool,
        admin: Option<String>,
        attachments: Option<String>,
    },
    Status {
        error: Option<String>,
    },
    Traffic(Vec<traffic::Usage>),
}

fn main() {
    let result = match env::args().skip(1).collect::<Vec<_>>().as_slice() {
        [command] if command == "serve" => tokio::runtime::Builder::new_multi_thread()
            .enable_all()
            .build()
            .and_then(|runtime| runtime.block_on(serve())),
        [group] if group == "ssl" => manage("ssl"),
        [group, operation] if group == "site" => manage(operation),
        [group, operation] if group == "storage" && operation == "list" => {
            let path = storage::path(&setting("WANGMARKET_SEO_STATE", "/mnt/wangmarket/data/sites.json"));
            File::open(path).and_then(|mut file| io::copy(&mut file, &mut io::stdout()).map(|_| ()))
        }
        [group, operation, args @ ..] if group == "traffic" && operation == "list" && args.len() <= 1 => {
            send_command(Command::Traffic { date: args.first().cloned() })
        }
        _ => Err(io::Error::other(
            "用法：site-request serve | ssl | site system | site delete | site sync | site import | site arrears | traffic list [YYYY-MM-DD] | storage list",
        )),
    };
    if let Err(error) = result {
        eprintln!("{error}");
        std::process::exit(1);
    }
}

fn setting(key: &str, default: &str) -> PathBuf {
    env::var_os(key).map_or_else(|| PathBuf::from(default), PathBuf::from)
}

fn socket_path() -> PathBuf {
    setting("WANGMARKET_SEO_SOCKET", "/run/wangmarket-seo/control.sock")
}

fn manage(operation: &str) -> io::Result<()> {
    let input = read_control(std::io::stdin().lock())?;
    let command = match operation {
        "ssl" => Command::Ssl { action: serde_json::from_slice(&input)? },
        "system" => Command::System {
            system: serde_json::from_slice(&input)?,
        },
        "delete" => Command::Delete {
            site: serde_json::from_slice(&input)?,
        },
        "sync" => Command::Sync {
            site: serde_json::from_slice(&input)?,
        },
        "import" => Command::Import {
            sites: serde_json::from_slice(&input)?,
        },
        "arrears" => Command::Arrears {
            changes: serde_json::from_slice(&input)?,
        },
        _ => return Err(io::Error::other("未知的站点管理命令")),
    };
    send_command(command)
}

// 查询和写入共用本机套接字。只有站点写入命令从标准输入读取 JSON。
fn send_command(command: Command) -> io::Result<()> {
    use std::io::{BufReader, Write};
    use std::os::unix::net::UnixStream as LocalStream;

    let mut socket = LocalStream::connect(socket_path())?;
    socket.set_read_timeout(Some(CONTROL_TIMEOUT))?;
    socket.set_write_timeout(Some(CONTROL_TIMEOUT))?;
    serde_json::to_writer(&mut socket, &command)?;
    socket.flush()?;
    socket.shutdown(std::net::Shutdown::Write)?;
    // 上千个站点的查询结果可能超过原状态回复的 64 KiB，按完整 JSON 读取。
    match serde_json::from_reader(BufReader::new(socket))? {
        status @ Reply::Https { .. } => {
            serde_json::to_writer(std::io::stdout().lock(), &status)?;
            Ok(())
        }
        Reply::Status { error: Some(error) } => Err(io::Error::other(error)),
        Reply::Status { error: None } => Ok(()),
        Reply::Traffic(rows) => {
            let mut output = std::io::stdout().lock();
            serde_json::to_writer(&mut output, &rows)?;
            writeln!(output)
        }
    }
}

fn read_control(input: impl io::Read) -> io::Result<Vec<u8>> {
    use std::io::Read;
    let mut bytes = Vec::new();
    input.take(MAX_CONTROL_BYTES + 1).read_to_end(&mut bytes)?;
    limit_control(&bytes)?;
    Ok(bytes)
}

fn limit_control(bytes: &[u8]) -> io::Result<()> {
    if bytes.len() as u64 > MAX_CONTROL_BYTES {
        return Err(io::Error::other("站点管理请求过大"));
    }
    Ok(())
}

async fn serve() -> io::Result<()> {
    let root_path = fs::canonicalize(setting("WANGMARKET_SEO_WEB_ROOT", "/mnt/wangmarket/site"))?;
    let state_path = setting("WANGMARKET_SEO_STATE", "/mnt/wangmarket/data/sites.json");
    let logs = fs::canonicalize(setting("WANGMARKET_SEO_LOGS", "/mnt/wangmarket/logs"))?;
    if logs.starts_with(&root_path) {
        return Err(io::Error::other("访问日志必须位于网站目录之外"));
    }
    let socket_path = socket_path();
    let config = config::Config::load(&setting(
        "WANGMARKET_CONFIG",
        "/mnt/wangmarket/config.properties",
    ))?;
    let address =
        env::var("WANGMARKET_SEO_LISTEN").unwrap_or_else(|_| format!("0.0.0.0:{}", config.port));
    for path in [&state_path, &socket_path] {
        let parent = fs::canonicalize(
            path.parent()
                .filter(|dir| !dir.as_os_str().is_empty())
                .unwrap_or(Path::new(".")),
        )?;
        if parent.starts_with(&root_path) {
            return Err(io::Error::other("状态文件和管理套接字必须位于网站目录之外"));
        }
    }
    let (control, _instance_lock) = bind_control(&socket_path)?;
    let storage_path = storage::path(&state_path);
    // 旧安装的服务账号已经能写入状态目录。只在启用 HTTPS 时创建私有子目录。
    let ssl_path = state_path.with_file_name("ssl");
    let sites = Arc::new(Sites::load(state_path, config.origin)?);
    let web = Arc::new(web::Web {
        origin: origin::Origin::new()?,
        templates: root_path.with_file_name("websiteTemplate"),
        root: File::open(&root_path)?,
        admin: config.admin,
        backend: hyper_util::client::legacy::Client::builder(hyper_util::rt::TokioExecutor::new())
            .build_http(),
        certificates: Arc::new(ssl::Certificates::new(
            ssl_path,
            sites.clone(),
        )),
        sites: Arc::clone(&sites),
        access: access::Access::start(logs, config.retention),
    });
    // systemd 停服和前台 Ctrl+C 都结束接收循环，让日志任务写完队列。
    let mut terminate = signal(SignalKind::terminate())?;
    let mut interrupt = signal(SignalKind::interrupt())?;
    let listener = TcpListener::bind(&address).await?;
    storage::start(web.root.try_clone()?, storage_path)?;
    eprintln!("网站访问服务已启动：{address}");
    let connections = Arc::new(Semaphore::new(4096));
    tokio::spawn(control_loop(control, web.clone(), connections.clone()));
    tokio::select! {
        _ = terminate.recv() => Ok(()),
        _ = interrupt.recv() => Ok(()),
        _ = accept_loop(listener, web, connections, None) => Ok(()),
    }
}

/// 两个入口共用连接额度和 HTTP 处理器，握手单独限时。
async fn accept_loop(
    listener: TcpListener,
    web: Arc<web::Web>,
    connections: Arc<Semaphore>,
    tls: Option<TlsAcceptor>,
) {
    loop {
        let (socket, peer) = match listener.accept().await {
            Ok(connection) => connection,
            Err(error) => {
                eprintln!("接收网站连接失败：{error}");
                tokio::time::sleep(Duration::from_millis(250)).await;
                continue;
            }
        };
        let Ok(permit) = Arc::clone(&connections).try_acquire_owned() else {
            continue;
        };
        let web = web.clone();
        let tls = tls.clone();
        tokio::spawn(async move {
            let _permit = permit;
            if let Some(tls) = tls {
                if let Ok(Ok(stream)) = timeout(Duration::from_secs(10), tls.accept(socket)).await {
                    let name = stream
                        .get_ref()
                        .1
                        .server_name()
                        .and_then(sites::normalize_domain);
                    if let Some(name) = name {
                        serve_http(stream, web, peer.ip(), Some(name)).await;
                    }
                }
            } else {
                serve_http(socket, web, peer.ip(), None).await;
            }
        });
    }
}

async fn serve_http<S: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin>(
    stream: S,
    web: Arc<web::Web>,
    ip: std::net::IpAddr,
    sni: Option<String>,
) {
    let handler = service_fn(move |request| {
        let web = web.clone();
        let sni = sni.clone();
        async move { web.respond(request, ip, sni.as_deref()).await }
    });
    let connection = http1::Builder::new()
        .timer(TokioTimer::new())
        .header_read_timeout(Duration::from_secs(10))
        .max_buf_size(32 * 1024)
        .serve_connection(TokioIo::new(stream), handler);
    let _ = timeout(Duration::from_secs(900), connection).await;
}

/// 只有系统同步和 Java 的定时状态查询能触发重试。443 失败不影响 HTTP 和站点同步。
async fn configure_tls(
    web: &Arc<web::Web>,
    connections: &Arc<Semaphore>,
    task: &mut Option<tokio::task::JoinHandle<()>>,
) {
    use std::sync::atomic::Ordering;
    if !web.sites.system_settings().https {
        web.certificates.listening.store(false, Ordering::Release);
        if let Some(old) = task.take() {
            old.abort();
        }
        return;
    }
    if task.is_some() {
        return;
    }
    let start = async {
        let address =
            env::var("WANGMARKET_SEO_TLS_LISTEN").unwrap_or_else(|_| "0.0.0.0:443".into());
        let listener = TcpListener::bind(address).await?;
        // 大量站点重启时，证书读盘和解析走阻塞线程池，HTTP 请求可以继续处理。
        let certificates = web.certificates.clone();
        tokio::task::spawn_blocking(move || certificates.restore()).await??;
        let provider = rustls::crypto::ring::default_provider();
        let config = rustls::ServerConfig::builder_with_provider(Arc::new(provider))
            .with_safe_default_protocol_versions()
            .map_err(io::Error::other)?
            .with_no_client_auth()
            .with_cert_resolver(web.certificates.clone());
        let tls = TlsAcceptor::from(Arc::new(config));
        Ok::<_, io::Error>(tokio::spawn(accept_loop(
            listener,
            web.clone(),
            connections.clone(),
            Some(tls),
        )))
    };
    match start.await {
        Ok(handle) => {
            *task = Some(handle);
            web.certificates.listening.store(true, Ordering::Release);
        }
        Err(error) => eprintln!("HTTPS 启动失败，继续提供 HTTP：{error}"),
    }
}

fn bind_control(path: &Path) -> io::Result<(UnixListener, File)> {
    let lock = OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .open(path.with_extension("lock"))?;
    flock(&lock, FlockOperation::NonBlockingLockExclusive)?;
    match fs::symlink_metadata(path) {
        Ok(metadata) if metadata.file_type().is_socket() => fs::remove_file(path)?,
        Ok(_) => return Err(io::Error::other("管理套接字路径已被占用")),
        Err(error) if error.kind() == io::ErrorKind::NotFound => {}
        Err(error) => return Err(error),
    }
    let listener = UnixListener::bind(path)?;
    fs::set_permissions(path, fs::Permissions::from_mode(0o660))?;
    Ok((listener, lock))
}

async fn control_loop(listener: UnixListener, web: Arc<web::Web>, connections: Arc<Semaphore>) {
    let mut tls = None;
    configure_tls(&web, &connections, &mut tls).await;
    loop {
        match listener.accept().await {
            Ok((mut socket, _)) => {
                let reply = handle_control(&mut socket, &web, &connections, &mut tls)
                    .await
                    .unwrap_or_else(|error| Reply::Status {
                        error: Some(error.to_string()),
                    });
                if let Ok(bytes) = serde_json::to_vec(&reply) {
                    let _ = timeout(Duration::from_secs(5), socket.write_all(&bytes)).await;
                }
            }
            Err(error) => {
                eprintln!("接收站点管理连接失败：{error}");
                tokio::time::sleep(Duration::from_millis(250)).await;
            }
        }
    }
}

async fn handle_control(
    socket: &mut UnixStream,
    web: &Arc<web::Web>,
    connections: &Arc<Semaphore>,
    tls: &mut Option<tokio::task::JoinHandle<()>>,
) -> io::Result<Reply> {
    let mut bytes = Vec::new();
    timeout(
        Duration::from_secs(10),
        socket.take(MAX_CONTROL_BYTES + 1).read_to_end(&mut bytes),
    )
    .await??;
    limit_control(&bytes)?;
    let command = serde_json::from_slice(&bytes)?;
    let refresh = matches!(
        command,
        Command::System { .. }
            | Command::Ssl {
                action: ssl::Action::Status
            }
    );
    let status = matches!(
        command,
        Command::Ssl {
            action: ssl::Action::Status
        }
    );
    let sites = web.sites.clone();
    let traffic = web.access.traffic.clone();
    let certificates = web.certificates.clone();
    let reply = tokio::task::spawn_blocking(move || {
        match command {
            Command::System { system } => sites.system(system)?,
            Command::Ssl { action } => certificates.update(action)?,
            Command::Delete { site } => sites.delete(site.id)?,
            Command::Sync { site } => sites.apply(vec![site], false)?,
            Command::Import { sites: records } => sites.apply(records, true)?,
            Command::Arrears { changes } => {
                // 控制命令串行处理。忽略已经删除的站点，一次性持久化本批所有变化。
                let mut records = Vec::new();
                for (id, arrears) in changes {
                    if let Some(site) = sites.by_id(id) {
                        let mut site = (*site).clone();
                        site.arrears = arrears;
                        records.push(site);
                    }
                }
                sites.apply(records, false)?;
            }
            Command::Traffic { date } => {
                return traffic
                    .list(date.as_deref(), sites.ids())
                    .map(Reply::Traffic)
            }
        }
        Ok(Reply::Status { error: None })
    })
    .await??;
    if refresh {
        configure_tls(web, connections, tls).await;
    }
    if status {
        let system = web.sites.system_settings();
        return Ok(Reply::Https {
            ready: web.certificates.ready(),
            admin: web.admin.as_ref().and(system.admin),
            attachments: system.attachments,
        });
    }
    Ok(reply)
}
