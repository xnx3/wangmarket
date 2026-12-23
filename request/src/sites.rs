use std::collections::{BTreeMap, HashMap};
use std::fs::{self, File, OpenOptions};
use std::io::{self, BufReader, BufWriter, Write};
use std::os::unix::fs::{OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, RwLock};

use rustix::fs::{flock, open, FlockOperation, Mode, OFlags};
use serde::{Deserialize, Serialize};

#[derive(Clone, Debug, Deserialize, Eq, PartialEq, Serialize)]
#[serde(deny_unknown_fields)]
pub struct Site {
    pub id: u32,
    pub domain: String,
    pub aliases: Vec<String>,
    pub frozen: bool,
    pub expires_at: u64,
}

impl Site {
    fn normalize(&mut self) -> io::Result<()> {
        if self.id == 0 {
            return Err(invalid("站点 ID 必须大于零"));
        }
        self.domain = normalize_domain(&self.domain).ok_or_else(|| invalid("主域名格式不正确"))?;
        if self.domain.bytes().all(|byte| byte.is_ascii_digit()) {
            return Err(invalid("主域名不能只包含数字"));
        }
        for alias in &mut self.aliases {
            *alias = normalize_domain(alias).ok_or_else(|| invalid("附加域名格式不正确"))?;
        }
        self.aliases.sort_unstable();
        self.aliases.dedup();
        self.aliases.retain(|alias| alias != &self.domain);
        Ok(())
    }
}

/// HTTP 域名和后台登记使用同一规则。国际化域名由后台转成 ASCII 后传入。
pub fn normalize_domain(domain: &str) -> Option<String> {
    let domain = domain.strip_suffix('.').unwrap_or(domain);
    if domain.len() > 253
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

#[derive(Default)]
struct Registry {
    sites: BTreeMap<u32, Arc<Site>>,
    domains: HashMap<String, Arc<Site>>,
}

impl Registry {
    fn from_sites(sites: Vec<Site>) -> io::Result<Self> {
        let mut registry = Self::default();
        for mut site in sites {
            site.normalize()?;
            let site = Arc::new(site);
            for domain in std::iter::once(&site.domain).chain(&site.aliases) {
                if registry
                    .domains
                    .insert(domain.clone(), Arc::clone(&site))
                    .is_some()
                {
                    return Err(invalid(format!("域名已被其他站点绑定：{domain}")));
                }
            }
            if registry.sites.insert(site.id, site).is_some() {
                return Err(invalid("站点 ID 重复"));
            }
        }
        Ok(registry)
    }
}

pub struct Sites {
    path: PathBuf,
    root: PathBuf,
    registry: RwLock<Registry>,
    update: Mutex<()>,
}

impl Sites {
    pub fn load(path: PathBuf, root: PathBuf) -> io::Result<Self> {
        let records = match File::open(&path) {
            Ok(file) => serde_json::from_reader(BufReader::new(file))?,
            Err(error) if error.kind() == io::ErrorKind::NotFound => Vec::new(),
            Err(error) => return Err(error),
        };
        Ok(Self {
            path,
            root,
            registry: RwLock::new(Registry::from_sites(records)?),
            update: Mutex::new(()),
        })
    }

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

    /// 单站覆盖和迁移导入共用校验。磁盘写入期间，请求继续使用已生效的快照。
    pub fn apply(&self, records: Vec<Site>) -> io::Result<()> {
        let _update = self.update.lock().unwrap();
        let records = Registry::from_sites(records)?;
        for site in records.sites.values() {
            if !directory_exists(&self.root.join(&site.domain))? {
                return Err(invalid(format!("站点目录不存在：{}", site.domain)));
            }
            if self
                .registry
                .read()
                .unwrap()
                .sites
                .get(&site.id)
                .is_some_and(|old| old.domain != site.domain)
            {
                return Err(invalid("主域名已变更，请使用站点绑定命令"));
            }
        }
        self.save(self.merge(records)?)
    }

    /// 与整站发布共用目录锁，换绑只移动主域名目录，已上传的附件随目录保留。
    pub fn bind(&self, mut site: Site, previous: Option<&str>) -> io::Result<()> {
        let _update = self.update.lock().unwrap();
        site.normalize()?;
        let previous = previous
            .map(|domain| normalize_domain(domain).ok_or_else(|| invalid("原域名格式不正确")))
            .transpose()?;
        {
            let current = self.registry.read().unwrap();
            if current.sites.get(&site.id).is_some_and(|old| {
                old.domain != site.domain && Some(&old.domain) != previous.as_ref()
            }) {
                return Err(invalid("站点当前主域名已变更，请重新读取后重试"));
            }
            if previous
                .as_ref()
                .and_then(|domain| current.domains.get(domain))
                .is_some_and(|owner| owner.id != site.id)
            {
                return Err(invalid("原域名已有其他站点绑定"));
            }
        }
        let next = self.merge(Registry::from_sites(vec![site.clone()])?)?;
        let target = self.root.join(&site.domain);
        let original = previous.as_deref().filter(|domain| *domain != site.domain);
        let source_name = original
            .map(str::to_owned)
            .unwrap_or_else(|| site.id.to_string());
        let _source_lock = self.lock_directory(&source_name)?;
        let _target_lock = self.lock_directory(&site.domain)?;
        let mut source = self.root.join(source_name);
        let legacy_draft = if original.is_none() && !directory_exists(&source)? {
            if let Some(parent) = self.root.parent() {
                source = parent.join("wangmarket-drafts").join(site.id.to_string());
            }
            true
        } else {
            original.is_none()
        };
        let has_source = directory_exists(&source)?;
        let has_target = directory_exists(&target)?;
        let mut restore_mode = None;
        if has_source {
            if has_target {
                return Err(invalid("目标域名目录已存在，原站点目录已保留"));
            }
            if legacy_draft {
                restore_mode = Some(fs::metadata(&source)?.permissions());
            }
            // 源与目标同时持有发布锁。站点目录由绑定流程创建，发布端只向已存在的目录写入。
            fs::rename(&source, &target)?;
        } else if !has_target {
            if original.is_some() {
                return Err(invalid("原域名目录不存在"));
            }
            fs::create_dir(&target)?;
        }
        let result = (|| {
            if restore_mode.is_some() || (!has_source && !has_target) {
                fs::set_permissions(&target, fs::Permissions::from_mode(0o755))?;
            }
            self.save(next)
        })();
        if let Err(error) = result {
            let rollback = if has_source {
                fs::rename(&target, &source).and_then(|()| match restore_mode {
                    Some(mode) => fs::set_permissions(&source, mode),
                    None => Ok(()),
                })
            } else if !has_target {
                fs::remove_dir(&target)
            } else {
                Ok(())
            };
            return match rollback {
                Ok(()) => Err(error),
                Err(rollback) => Err(io::Error::other(format!(
                    "站点绑定失败：{error}。恢复目录失败：{rollback}"
                ))),
            };
        }
        Ok(())
    }

    /// 解绑只撤下访问记录。按站点 ID 暂存整个目录，再次绑定时由 bind 恢复。
    pub fn unbind(&self, id: u32, domain: &str) -> io::Result<()> {
        let _update = self.update.lock().unwrap();
        let domain = normalize_domain(domain).ok_or_else(|| invalid("主域名格式不正确"))?;
        let name = id.to_string();
        let target = self.root.join(&name);
        let mut remaining = self.registry.read().unwrap().sites.clone();
        let Some(site) = remaining.remove(&id) else {
            // 发布机已成功、后台未收到回执时，重试只确认暂存目录，避免触碰已转给其他站点的域名。
            return if id > 0 && directory_exists(&target)? {
                Ok(())
            } else {
                Err(invalid("未找到对应的站点绑定记录"))
            };
        };
        if site.domain != domain {
            return Err(invalid("站点当前主域名已变更，请重新读取后重试"));
        }
        let next = Registry::from_sites(remaining.values().map(|site| (**site).clone()).collect())?;
        let _source_lock = self.lock_directory(&domain)?;
        let _target_lock = self.lock_directory(&name)?;
        let source = self.root.join(&domain);
        if directory_exists(&target)? {
            if directory_exists(&source)? {
                return Err(invalid("站点 ID 目录已存在，无法暂存当前站点"));
            }
            // 上次改名后服务中断，磁盘仍是旧记录时，只需完成状态保存。
            return self.save(next);
        }
        if !directory_exists(&source)? {
            return Err(invalid("原域名目录不存在"));
        }
        fs::rename(&source, &target)?;
        if let Err(error) = self.save(next) {
            if let Err(rollback) = fs::rename(&target, &source) {
                return Err(io::Error::other(format!(
                    "站点解绑失败：{error}。恢复目录失败：{rollback}"
                )));
            }
            return Err(error);
        }
        Ok(())
    }

    fn lock_directory(&self, name: &str) -> io::Result<File> {
        let path = self.root.join(format!(".{name}.publish.lock"));
        let lock = match OpenOptions::new()
            .read(true)
            .write(true)
            .create_new(true)
            .mode(0o664)
            .open(&path)
        {
            Ok(file) => file,
            Err(error) if error.kind() == io::ErrorKind::AlreadyExists => File::from(open(
                path,
                OFlags::NOFOLLOW | OFlags::RDONLY | OFlags::CLOEXEC | OFlags::NONBLOCK,
                Mode::empty(),
            )?),
            Err(error) => return Err(error),
        };
        if !lock.metadata()?.is_file() {
            return Err(invalid("站点发布锁不是普通文件"));
        }
        // 后台发布命令最多等待 60 秒。绑定遇到正在发布的目录时由后台提示重试。
        flock(&lock, FlockOperation::NonBlockingLockExclusive)
            .map_err(|error| io::Error::other(format!("站点目录正在发布或无法加锁：{error}")))?;
        Ok(lock)
    }

    fn merge(&self, records: Registry) -> io::Result<Registry> {
        let mut merged = self.registry.read().unwrap().sites.clone();
        merged.extend(records.sites);
        Registry::from_sites(merged.values().map(|site| (**site).clone()).collect())
    }

    fn save(&self, next: Registry) -> io::Result<()> {
        if self.registry.read().unwrap().sites == next.sites && self.path.exists() {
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
            let sites: Vec<&Site> = registry.sites.values().map(Arc::as_ref).collect();
            serde_json::to_writer(&mut output, &sites)?;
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

fn directory_exists(path: &Path) -> io::Result<bool> {
    match fs::symlink_metadata(path) {
        Ok(metadata) if metadata.is_dir() => Ok(true),
        Ok(_) => Err(invalid(format!("站点路径不是普通目录：{}", path.display()))),
        Err(error) if error.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(error) => Err(error),
    }
}

fn invalid(message: impl Into<String>) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message.into())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn site(id: u32, domain: &str, aliases: &[&str]) -> Site {
        Site {
            id,
            domain: domain.into(),
            aliases: aliases.iter().map(|alias| (*alias).into()).collect(),
            frozen: false,
            expires_at: 0,
        }
    }

    #[test]
    fn aliases_share_state_and_survive_restart() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let path = temp.path().join("sites.json");
        let sites = Sites::load(path.clone(), temp.path().into())?;
        let mut current = site(42, "example.com", &["WWW.Example.com."]);
        sites.bind(current.clone(), None)?;
        fs::write(temp.path().join("example.com/index.html"), "home")?;
        assert!(Arc::ptr_eq(
            &sites.lookup("example.com").unwrap(),
            &sites.lookup("www.example.com").unwrap()
        ));
        current.domain = "other.example".into();
        current.frozen = true;
        current.expires_at = 1;
        sites.bind(current, Some("example.com"))?;
        assert!(sites.lookup("example.com").is_none());
        assert_eq!(
            fs::read_to_string(temp.path().join("other.example/index.html"))?,
            "home"
        );
        let restarted = Sites::load(path, temp.path().into())?;
        let alias = restarted.lookup("www.example.com").unwrap();
        assert_eq!(alias.domain, "other.example");
        assert!(alias.frozen);
        assert_eq!(alias.expires_at, 1);
        Ok(())
    }

    #[test]
    fn unbind_checks_current_owner_and_preserves_existing_directories() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let root = temp.path();
        let sites = Sites::load(root.join("sites.json"), root.into())?;
        sites.bind(site(42, "example.com", &["www.example.com"]), None)?;
        sites.bind(site(43, "other.example", &[]), None)?;
        assert!(sites.unbind(43, "example.com").is_err());
        assert!(sites.unbind(42, "www.example.com").is_err());
        let lock = sites.lock_directory("example.com")?;
        assert!(sites.unbind(42, "example.com").is_err());
        drop(lock);
        fs::create_dir(root.join("42"))?;
        assert!(sites.unbind(42, "example.com").is_err());
        assert!(root.join("example.com").is_dir());
        assert_eq!(sites.lookup("www.example.com").unwrap().id, 42);
        fs::remove_dir(root.join("42"))?;
        sites.unbind(42, "example.com")?;
        sites.unbind(42, "example.com")?;
        assert_eq!(sites.lookup("other.example").unwrap().id, 43);
        sites.bind(site(42, "example.com", &[]), None)?;
        assert!(root.join("example.com").is_dir());
        Ok(())
    }

    #[test]
    fn conflicting_alias_in_an_import_leaves_both_sites_unchanged() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let root = temp.path();
        let state = root.join("sites.json");
        let sites = Sites::load(state.clone(), root.into())?;
        let first = site(42, "first.example", &["www.first.example"]);
        let second = site(43, "second.example", &["www.second.example"]);
        sites.bind(first.clone(), None)?;
        sites.bind(second.clone(), None)?;

        // 一次导入中的冻结变更和冲突别名不能只生效一半。
        let mut frozen = first.clone();
        frozen.frozen = true;
        let conflict = site(second.id, &second.domain, &["WWW.First.Example."]);
        assert!(sites.apply(vec![frozen.clone(), conflict]).is_err());
        let restarted = Sites::load(state, root.into())?;
        for registry in [&sites, &restarted] {
            assert_eq!(
                registry.lookup("www.first.example").as_deref(),
                Some(&first)
            );
            assert_eq!(
                registry.lookup("www.second.example").as_deref(),
                Some(&second)
            );
        }

        // 随后仍可正常保存冻结状态，另一个站点的域名及状态不受影响。
        sites.apply(vec![frozen.clone()])?;
        assert_eq!(sites.lookup("www.first.example").as_deref(), Some(&frozen));
        assert_eq!(sites.lookup("www.second.example").as_deref(), Some(&second));
        Ok(())
    }

    #[test]
    fn conflicting_domain_and_failed_persistence_keep_current_state() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let path = temp.path().join("sites.json");
        let sites = Sites::load(path.clone(), temp.path().into())?;
        sites.bind(site(1, "example.com", &["www.example.com"]), None)?;
        assert!(sites.bind(site(2, "www.example.com", &[]), None).is_err());
        assert_eq!(sites.lookup("www.example.com").unwrap().id, 1);
        std::fs::remove_file(&path)?;
        std::fs::create_dir(path)?;
        assert!(sites.unbind(1, "example.com").is_err());
        assert!(temp.path().join("example.com").is_dir());
        assert!(!temp.path().join("1").exists());
        assert_eq!(sites.lookup("www.example.com").unwrap().id, 1);
        assert!(sites
            .bind(site(1, "example.org", &[]), Some("example.com"))
            .is_err());
        assert!(sites.lookup("example.org").is_none());
        assert_eq!(sites.lookup("example.com").unwrap().id, 1);
        assert!(temp.path().join("example.com").is_dir());
        Ok(())
    }
}
