//! 证书签发、续期和重试由 Java 负责。访问服务只接受本机管理套接字下发的材料。
//! 每个域名的证书链、私钥和归属在一个 0600 文件内原子替换，握手只查内存。
use std::collections::HashMap;
use std::fs::{self, File};
use std::io;
use std::path::PathBuf;
use std::sync::{Arc, RwLock};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use rustls::pki_types::{pem::PemObject, CertificateDer, PrivateKeyDer, ServerName};
use rustls::server::{ClientHello, ResolvesServerCert};
use rustls::sign::CertifiedKey;
use serde::{Deserialize, Serialize};

use crate::sites::{normalize_domain, Route, Sites};

#[derive(Deserialize, Serialize)]
#[serde(tag = "action", rename_all = "snake_case", deny_unknown_fields)]
pub enum Action {
    Status,
    Challenge {
        domain: String,
        id: u32,
        token: String,
        value: String,
    },
    Install(Bundle),
    Remove {
        domain: String,
        id: u32,
    },
}

#[derive(Deserialize, Serialize)]
pub struct Bundle {
    domain: String,
    id: u32,
    expires: u64,
    chain: String,
    key: String,
}

struct Loaded {
    id: u32,
    expires: u64,
    key: Arc<CertifiedKey>,
}

struct Challenge {
    id: u32,
    token: String,
    value: String,
    started: Instant,
}

pub struct Certificates {
    root: PathBuf,
    sites: Arc<Sites>,
    keys: RwLock<HashMap<String, Loaded>>,
    challenges: RwLock<HashMap<String, Challenge>>,
    pub listening: std::sync::atomic::AtomicBool,
}

// rustls 需要 Debug，禁止把证书私钥及验证材料写进调试日志。
impl std::fmt::Debug for Certificates {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("Certificates")
    }
}

fn now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

fn check_name(domain: &str) -> io::Result<()> {
    if normalize_domain(domain).as_deref() != Some(domain) {
        return Err(io::Error::other("证书域名格式不正确"));
    }
    Ok(())
}

impl Bundle {
    fn parse(&self) -> io::Result<Loaded> {
        check_name(&self.domain)?;
        if self.expires <= now() {
            return Err(io::Error::other("证书已过期"));
        }
        let chain = CertificateDer::pem_slice_iter(self.chain.as_bytes())
            .collect::<Result<Vec<_>, _>>()
            .map_err(io::Error::other)?;
        let leaf = chain
            .first()
            .ok_or_else(|| io::Error::other("证书链为空"))?;
        let name = ServerName::try_from(self.domain.as_str()).map_err(io::Error::other)?;
        webpki::EndEntityCert::try_from(leaf)
            .and_then(|cert| cert.verify_is_valid_for_subject_name(&name))
            .map_err(|_| io::Error::other("证书与访问域名不匹配"))?;
        let private = PrivateKeyDer::from_pem_slice(self.key.as_bytes())
            .map_err(|_| io::Error::other("无法读取证书私钥"))?;
        let key = CertifiedKey::from_der(chain, private, &rustls::crypto::ring::default_provider())
            .map_err(|_| io::Error::other("证书与私钥不匹配"))?;
        Ok(Loaded {
            id: self.id,
            expires: self.expires,
            key: Arc::new(key),
        })
    }
}

impl Certificates {
    pub fn new(root: PathBuf, sites: Arc<Sites>) -> Self {
        Self {
            root,
            sites,
            keys: RwLock::new(HashMap::new()),
            challenges: RwLock::new(HashMap::new()),
            listening: false.into(),
        }
    }

    /// 单个文件损坏或到期时只跳过该域名，其余站点照常启动。
    pub fn restore(&self) -> io::Result<()> {
        let mut keys = HashMap::new();
        use std::os::unix::fs::DirBuilderExt;
        if !self.root.try_exists()? {
            fs::DirBuilder::new().mode(0o700).create(&self.root)?;
        }
        if !fs::symlink_metadata(&self.root)?.is_dir() {
            return Err(io::Error::other("证书目录必须是真实目录"));
        }
        {
            for file in fs::read_dir(&self.root)? {
                let file = file?;
                let domain = file.file_name().to_string_lossy().into_owned();
                if !file.file_type()?.is_file() || check_name(&domain).is_err() {
                    continue;
                }
                let read = || -> io::Result<Loaded> {
                    let bundle: Bundle = serde_json::from_reader(File::open(file.path())?)?;
                    if bundle.domain != domain {
                        return Err(io::Error::other("证书文件名不匹配"));
                    }
                    bundle.parse()
                };
                match read() {
                    Ok(cert) => {
                        keys.insert(domain, cert);
                    }
                    Err(error) => eprintln!("跳过 {domain} 证书：{error}"),
                }
            }
        }
        *self.keys.write().unwrap() = keys;
        Ok(())
    }

    pub fn ready(&self) -> bool {
        self.listening.load(std::sync::atomic::Ordering::Acquire)
    }

    fn key(&self, domain: &str) -> Option<Arc<CertifiedKey>> {
        let keys = self.keys.read().unwrap();
        let cert = keys.get(domain)?;
        (cert.expires > now() && self.sites.owns(domain, cert.id)).then(|| cert.key.clone())
    }

    pub fn redirect(&self, domain: &str, route: &Route) -> bool {
        if !self.ready() || self.key(domain).is_none() {
            return false;
        }
        // 后台编辑器依赖公共附件。网站独立启用，后台要等本机附件入口的证书就绪。
        if matches!(route, Route::Admin) {
            if let Some(cdn) = self.sites.system_settings().attachments {
                return self.key(&cdn).is_some();
            }
        }
        true
    }

    pub fn answer(&self, domain: &str, token: &str) -> Option<String> {
        let challenges = self.challenges.read().unwrap();
        let check = challenges.get(domain)?;
        (self.ready()
            && check.token == token
            && check.started.elapsed() < Duration::from_secs(600)
            && self.sites.owns(domain, check.id))
        .then(|| check.value.clone())
    }

    pub fn update(&self, action: Action) -> io::Result<()> {
        match action {
            Action::Status => {}
            Action::Challenge {
                domain,
                id,
                token,
                value,
            } => {
                let mut checks = self.challenges.write().unwrap();
                if value.is_empty() {
                    if checks
                        .get(&domain)
                        .is_some_and(|c| c.token == token && c.id == id)
                    {
                        checks.remove(&domain);
                    }
                } else {
                    if !self.ready()
                        || !self.sites.owns(&domain, id)
                        || token.is_empty()
                        || !value.starts_with(&format!("{token}."))
                    {
                        return Err(io::Error::other("HTTPS 未就绪或域名验证信息无效"));
                    }
                    checks.retain(|_, c| c.started.elapsed() < Duration::from_secs(600));
                    checks.insert(
                        domain,
                        Challenge {
                            id,
                            token,
                            value,
                            started: Instant::now(),
                        },
                    );
                }
            }
            Action::Install(bundle) => {
                if !self.ready() || !self.sites.owns(&bundle.domain, bundle.id) {
                    return Err(io::Error::other("HTTPS 未就绪或域名已解绑"));
                }
                let cert = bundle.parse()?;
                let mut staged = tempfile::NamedTempFile::new_in(&self.root)?;
                serde_json::to_writer(&mut staged, &bundle)?;
                staged.as_file().sync_all()?;
                staged.persist(self.root.join(&bundle.domain))?;
                File::open(&self.root)?.sync_all()?;
                self.keys.write().unwrap().insert(bundle.domain, cert);
            }
            Action::Remove { domain, id } => {
                check_name(&domain)?;
                let mut keys = self.keys.write().unwrap();
                if keys.get(&domain).is_some_and(|cert| cert.id != id) {
                    return Ok(());
                }
                if let Err(error) = fs::remove_file(self.root.join(&domain)) {
                    if error.kind() != io::ErrorKind::NotFound {
                        return Err(error);
                    }
                }
                keys.remove(&domain);
            }
        }
        Ok(())
    }
}

impl ResolvesServerCert for Certificates {
    fn resolve(&self, hello: ClientHello<'_>) -> Option<Arc<CertifiedKey>> {
        let name = normalize_domain(hello.server_name()?)?;
        self.key(&name)
    }
}
