use std::collections::{BTreeMap, HashMap};
use std::fs::File;
use std::io::{self, BufReader, BufWriter, Write};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, RwLock};

use serde::{Deserialize, Serialize};

#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(deny_unknown_fields)]
pub struct Site {
    pub id: u32,
    pub domains: Vec<String>,
    pub frozen: bool,
    /// 按余额暂停访问与人工冻结相互独立。此前保存的站点及未安装计费插件的站点默认为正常。
    #[serde(default)]
    pub arrears: bool,
    pub expires_at: u64,
    /// 只在整站发布成功后置位。常规同步省略此字段，合并时保留已有状态。
    #[serde(default)]
    pub full_site_published: bool,
}

impl Site {
    fn normalize(&mut self) -> io::Result<()> {
        if self.id == 0 {
            return Err(invalid("站点 ID 必须大于零"));
        }
        for domain in &mut self.domains {
            *domain = normalize_domain(domain).ok_or_else(|| invalid("站点域名格式不正确"))?;
        }
        self.domains.sort_unstable();
        self.domains.dedup();
        Ok(())
    }
}

/// HTTP 域名和后台登记使用同一规则。国际化域名由后台转成 ASCII 后传入。
pub fn normalize_domain(domain: &str) -> Option<String> {
    let domain = domain.strip_suffix('.').unwrap_or(domain);
    if domain.parse::<std::net::IpAddr>().is_ok()
        || domain.len() > 253
        || domain.split('.').any(|label| {
            label.is_empty()
                || label.len() > 63
                || label.starts_with('-')
                || label.ends_with('-')
                || !label
                    .bytes()
                    .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-')
        })
    {
        return None;
    }
    Some(domain.to_ascii_lowercase())
}

/// 系统入口与站点表共用一个快照，防止同一域名同时指向两个处理方。
#[derive(Clone, Debug, Default, Deserialize, Eq, PartialEq, Serialize)]
#[serde(default, deny_unknown_fields)]
pub struct System {
    /// ? Java ?????????????????????? HTTP ???
    #[serde(skip_serializing_if = "std::ops::Not::not")]
    pub https: bool,
    pub admin: Option<String>,
    pub attachments: Option<String>,
    pub origin: Option<String>,
    /// Java 只同步存储模式。附件副本启用时，历史页面地址由公网机配置决定。
    pub keep_local_copy: bool,
}

#[derive(Deserialize, Serialize)]
struct Snapshot {
    system: System,
    sites: Vec<Site>,
}

#[derive(Default)]
struct Registry {
    system: System,
    sites: BTreeMap<u32, Arc<Site>>,
    domains: HashMap<String, Arc<Site>>,
}

impl Registry {
    fn build(
        mut system: System,
        mut sites: BTreeMap<u32, Arc<Site>>,
        importing: bool,
    ) -> io::Result<Self> {
        let mut domains: HashMap<String, Arc<Site>> = HashMap::new();
        // BTreeMap 按编号升序遍历合并后的整张表，历史重名的归属与导入顺序和分批无关。
        for site in sites.values_mut() {
            if let Some(conflict) = site.domains.iter().find(|name| domains.contains_key(*name)) {
                // 日常新绑域名仍向管理员报告冲突。仅批量导入时容忍历史重复绑定。
                if !importing {
                    return Err(invalid(format!("域名已被其他站点绑定：{conflict}")));
                }
                let id = site.id;
                // 只复制有冲突的站点，保留其他域名、状态及零域名站点，避免改变生效中的快照。
                Arc::make_mut(site).domains.retain(|name| {
                    if let Some(owner) = domains.get(name) {
                        eprintln!(
                            "导入时域名 {name} 重复，保留站点 {}，跳过站点 {id} 的该域名",
                            owner.id
                        );
                        return false;
                    }
                    true
                });
            }
            for domain in &site.domains {
                domains.insert(domain.clone(), Arc::clone(site));
            }
        }
        for host in [&mut system.admin, &mut system.attachments]
            .into_iter()
            .flatten()
        {
            *host = normalize_domain(host).ok_or_else(|| invalid("系统域名格式不正确"))?;
            if domains.contains_key(host) {
                return Err(invalid(format!("系统域名已被站点绑定：{host}")));
            }
        }
        if system.admin.is_some() && system.admin == system.attachments {
            return Err(invalid("后台和独立附件入口不能使用同一域名"));
        }
        if let Some(base) = &mut system.origin {
            // 老站的 //域名/路径 由浏览器跟随页面协议。服务端回源需要绝对地址，
            // 只为内部回源补齐 HTTP，保留显式协议，再统一校验主机名和域名冲突。
            if base.starts_with("//") {
                base.insert_str(0, "http:");
            }
            let uri = base
                .parse::<hyper::Uri>()
                .map_err(|_| invalid("云存储地址无效"))?;
            let host = uri.host().ok_or_else(|| invalid("云存储地址缺少主机名"))?;
            let host = host.trim_end_matches('.').to_ascii_lowercase();
            if !matches!(uri.scheme_str(), Some("http" | "https"))
                || uri.query().is_some()
                || base.contains('@')
                || domains.contains_key(&host)
                || system.attachments.as_ref() == Some(&host)
                || system.admin.as_ref() == Some(&host)
            {
                return Err(invalid("请配置独立的 HTTP 或 HTTPS 云存储公开地址"));
            }
        }
        Ok(Self {
            system,
            sites,
            domains,
        })
    }

    // 先合并整批记录再校验最终归属，允许同一批次内转移域名。
    fn merge(&self, records: Vec<Site>, importing: bool) -> io::Result<Self> {
        let mut sites = self.sites.clone();
        let mut seen = std::collections::HashSet::new();
        for mut site in records {
            site.normalize()?;
            if !seen.insert(site.id) {
                return Err(invalid("站点 ID 重复"));
            }
            if let Some(old) = sites.get(&site.id) {
                site.full_site_published |= old.full_site_published;
            }
            sites.insert(site.id, Arc::new(site));
        }
        Self::build(self.system.clone(), sites, importing)
    }
}

pub enum Route {
    Admin,
    Attachments,
    Website(Arc<Site>),
    Unknown,
}

pub struct Sites {
    path: PathBuf,
    registry: RwLock<Registry>,
    update: Mutex<()>,
    configured_origin: Option<String>,
}

impl Sites {
    pub fn load(path: PathBuf, configured_origin: Option<String>) -> io::Result<Self> {
        let registry = match File::open(&path) {
            Ok(file) => {
                let mut snapshot: Snapshot = serde_json::from_reader(BufReader::new(file))?;
                // 重启时重新应用本机配置，清空配置也必须撤销此前的地址。
                if snapshot.system.keep_local_copy {
                    snapshot.system.origin = configured_origin.clone();
                }
                Registry {
                    system: snapshot.system,
                    ..Registry::default()
                }
                .merge(snapshot.sites, false)?
            }
            Err(error) if error.kind() == io::ErrorKind::NotFound => Registry::default(),
            Err(error) => return Err(error),
        };
        Ok(Self {
            path,
            registry: RwLock::new(registry),
            update: Mutex::new(()),
            configured_origin,
        })
    }

    /// 仅持锁查表。路由完成后交给 HTTP 层的引用不依赖读锁。
    pub fn route(&self, host: &str) -> Route {
        if host
            .trim_matches(['[', ']'])
            .parse::<std::net::IpAddr>()
            .is_ok()
        {
            return Route::Admin;
        }
        let Some(domain) = normalize_domain(host) else {
            return Route::Unknown;
        };
        let map = self.registry.read().unwrap();
        if map.system.admin.as_ref() == Some(&domain) {
            Route::Admin
        } else if map.system.attachments.as_ref() == Some(&domain) {
            Route::Attachments
        } else {
            map.domains
                .get(&domain)
                .cloned()
                .map_or(Route::Unknown, Route::Website)
        }
    }

    /// 下载前和写入前均复查，防止用已经撤销的云端地址或已发布站点的历史文件。
    pub fn origin(&self, id: u32) -> Option<String> {
        let map = self.registry.read().unwrap();
        let site = map.sites.get(&id)?;
        if site.full_site_published || site.frozen || site.arrears {
            return None;
        }
        map.system.origin.clone()
    }

    pub fn system_settings(&self) -> System {
        self.registry.read().unwrap().system.clone()
    }

    /// ?????????????????????????????????
    pub fn owns(&self, domain: &str, id: u32) -> bool {
        let map = self.registry.read().unwrap();
        if id == 0 {
            return map.system.admin.as_deref() == Some(domain)
                || map.system.attachments.as_deref() == Some(domain);
        }
        map.domains.get(domain).is_some_and(|site| site.id == id)
    }

    pub fn by_id(&self, id: u32) -> Option<Arc<Site>> {
        self.registry.read().unwrap().sites.get(&id).cloned()
    }

    #[cfg(test)]
    pub fn lookup(&self, domain: &str) -> Option<Arc<Site>> {
        self.registry.read().unwrap().domains.get(domain).cloned()
    }

    /// 流量查询只需要站点编号，避免为每个附加域名重复生成结果。
    pub fn ids(&self) -> Vec<u32> {
        self.registry
            .read()
            .unwrap()
            .sites
            .keys()
            .copied()
            .collect()
    }

    /// 所有写入串行提交；文件落盘期间读请求继续使用原快照。
    pub fn apply(&self, records: Vec<Site>, importing: bool) -> io::Result<()> {
        let _update = self.update.lock().unwrap();
        let next = self.registry.read().unwrap().merge(records, importing)?;
        self.save(next)
    }

    pub fn system(&self, mut system: System) -> io::Result<()> {
        if system.keep_local_copy {
            system.origin = self.configured_origin.clone();
        }
        let _update = self.update.lock().unwrap();
        let sites = self.registry.read().unwrap().sites.clone();
        self.save(Registry::build(system, sites, false)?)
    }

    /// 仅显式删除站点时移除记录。解绑最后一个域名使用空域名列表同步。
    pub fn delete(&self, id: u32) -> io::Result<()> {
        if id == 0 {
            return Err(invalid("站点 ID 必须大于零"));
        }
        let _update = self.update.lock().unwrap();
        let (system, mut sites) = {
            let current = self.registry.read().unwrap();
            (current.system.clone(), current.sites.clone())
        };
        if sites.remove(&id).is_none() {
            return Ok(());
        }
        self.save(Registry::build(system, sites, false)?)
    }

    fn save(&self, next: Registry) -> io::Result<()> {
        let unchanged = {
            let current = self.registry.read().unwrap();
            current.system == next.system && current.sites == next.sites
        };
        if unchanged && self.path.exists() {
            return Ok(());
        }
        self.persist(&next)?;
        *self.registry.write().unwrap() = next;
        Ok(())
    }

    fn persist(&self, registry: &Registry) -> io::Result<()> {
        let directory = self.path.parent().unwrap_or(Path::new("."));
        let directory = if directory.as_os_str().is_empty() {
            Path::new(".")
        } else {
            directory
        };
        let directory_file = File::open(directory)?;
        let mut staged = tempfile::NamedTempFile::new_in(directory)?;
        {
            let mut output = BufWriter::new(staged.as_file_mut());
            let snapshot = Snapshot {
                system: registry.system.clone(),
                sites: registry.sites.values().map(|s| (**s).clone()).collect(),
            };
            serde_json::to_writer(&mut output, &snapshot)?;
            output.flush()?;
        }
        staged.as_file().sync_all()?;
        staged.persist(&self.path)?;
        // 原子替换后磁盘已显示新状态。目录同步失败时仍切换内存，并记下持久化告警。
        if let Err(error) = directory_file.sync_all() {
            eprintln!("站点状态已替换，目录同步失败：{error}");
        }
        Ok(())
    }
}

fn invalid(message: impl Into<String>) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message.into())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    fn record(id: u32, host: &str) -> Site {
        Site {
            id,
            domains: vec![host.into()],
            frozen: false,
            arrears: false,
            expires_at: 0,
            full_site_published: false,
        }
    }

    #[test]
    fn merge_keeps_published_state_and_rejects_conflicts_atomically() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let path = temp.path().join("sites.json");
        let sites = Sites::load(path.clone(), None)?;
        let mut first = record(1, "One.example.");
        first.full_site_published = true;
        sites.apply(vec![first, record(2, "two.example")], false)?;
        sites.apply(vec![record(1, "new.example")], false)?;
        assert!(sites.lookup("one.example").is_none());
        assert!(sites.lookup("new.example").unwrap().full_site_published);
        assert!(sites
            .apply(
                vec![record(1, "Two.example"), record(3, "three.example")],
                false
            )
            .is_err());
        assert!(sites
            .system(System {
                admin: Some("NEW.example".into()),
                ..Default::default()
            })
            .is_err());
        let restored = Sites::load(path.clone(), None)?;
        assert_eq!(restored.ids(), vec![1, 2]);
        assert!(restored.lookup("new.example").unwrap().full_site_published);
        restored.delete(1)?;
        restored.delete(1)?;
        assert_eq!(Sites::load(path, None)?.ids(), vec![2]);
        Ok(())
    }

    #[test]
    fn import_keeps_lowest_id_across_batches_and_preserves_other_bindings() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let path = temp.path().join("sites.json");
        let sites = Sites::load(path.clone(), None)?;
        let mut late = record(220, "Same.Test.");
        late.domains.push("other.test".into());
        late.full_site_published = true;
        late.frozen = true;
        late.expires_at = 123;
        sites.apply(vec![late.clone()], true)?;
        let old = sites.lookup("same.test").unwrap();

        // 小编号最后到达，另一个站点失去唯一的重复域名。重发旧记录也应得到相同结果。
        sites.apply(
            vec![record(221, "SAME.TEST"), record(219, "same.test")],
            true,
        )?;
        sites.apply(vec![late], true)?;
        assert!(old.domains.contains(&"same.test".to_string()));
        let restored = Sites::load(path, None)?;
        assert_eq!(restored.lookup("same.test").unwrap().id, 219);
        assert!(restored.by_id(221).unwrap().domains.is_empty());
        let other = restored.lookup("other.test").unwrap();
        assert_eq!(other.id, 220);
        assert_eq!(other.domains, ["other.test"]);
        assert!(other.full_site_published && other.frozen);
        assert_eq!(other.expires_at, 123);

        // 即使站点编号更小，日常绑定也不能夺取已分配域名，系统入口同样受保护。
        assert!(restored.apply(vec![record(1, "same.test")], false).is_err());
        restored.system(System {
            admin: Some("admin.test".into()),
            ..Default::default()
        })?;
        assert!(restored.apply(vec![record(2, "admin.test")], true).is_err());
        assert_eq!(restored.lookup("same.test").unwrap().id, 219);
        Ok(())
    }

    #[test]
    fn cloud_origin_defaults_only_protocol_relative_urls_to_http() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let path = temp.path().join("sites.json");
        let sites = Sites::load(path.clone(), None)?;
        let cloud = |url: &str| System {
            origin: Some(url.into()),
            ..Default::default()
        };

        // 首次升级时先同步系统入口，再分批导入站点。重启后还应保留端口和路径。
        sites.system(cloud("//cdn.example:8081/old/"))?;
        sites.apply(vec![record(42, "www.example")], true)?;
        let restored = Sites::load(path, None)?;
        assert_eq!(
            restored.origin(42).as_deref(),
            Some("http://cdn.example:8081/old/")
        );
        for url in ["http://cdn.example/", "https://cdn.example:8443/files/"] {
            restored.system(cloud(url))?;
            assert_eq!(restored.origin(42).as_deref(), Some(url));
        }

        // 补协议后仍需验证主机名并阻止回源指向站点自身，失败时保留上次配置。
        for invalid in ["//", "/old/", "//www.example/"] {
            assert!(restored.system(cloud(invalid)).is_err());
        }
        assert_eq!(
            restored.origin(42).as_deref(),
            Some("https://cdn.example:8443/files/")
        );
        Ok(())
    }

    #[test]
    fn failed_write_keeps_live_map() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let path = temp.path().join("state");
        let sites = Sites::load(path.clone(), None)?;
        sites.apply(vec![record(5, "old.example")], false)?;
        fs::remove_file(&path)?;
        fs::create_dir(&path)?;
        assert!(sites.apply(vec![record(5, "new.example")], false).is_err());
        assert_eq!(sites.lookup("old.example").unwrap().id, 5);
        Ok(())
    }
}
