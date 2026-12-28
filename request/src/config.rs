use hyper::http::uri::Authority;
use std::fs;
use std::io;
use std::path::Path;

/// 配置只在服务启动时读取，省略后台地址表示纯网站访问。
pub struct Config {
    pub port: u16,
    pub admin: Option<Authority>,
    pub retention: u32,
    pub origin: Option<String>,
}

impl Config {
    pub fn load(path: &Path) -> io::Result<Self> {
        let input = match fs::read_to_string(path) {
            Ok(text) => text,
            Err(e) if e.kind() == io::ErrorKind::NotFound => String::new(),
            Err(e) => return Err(io::Error::new(e.kind(), format!("{}: {e}", path.display()))),
        };
        let mut config = Self {
            port: 80,
            admin: None,
            retention: 30,
            origin: None,
        };
        for line in input.lines().map(str::trim) {
            if line.starts_with(['#', '!']) || line.is_empty() {
                continue;
            }
            let (key, value) = line.split_once('=').unwrap_or((line, ""));
            let value = value.trim();
            let bad = |reason: &str| {
                io::Error::new(
                    io::ErrorKind::InvalidInput,
                    format!("{} 中的 {} {reason}", path.display(), key.trim()),
                )
            };
            match key.trim() {
                "server.port" => {
                    config.port = value
                        .parse::<u16>()
                        .ok()
                        .filter(|p| *p > 0)
                        .ok_or_else(|| bad("必须为 1 到 65535 的整数"))?
                }
                "server.admin.domain" if value.is_empty() => config.admin = None,
                "server.admin.domain" => {
                    let target = value
                        .parse::<Authority>()
                        .ok()
                        .filter(|a| {
                            !a.host().is_empty()
                                && !value.contains('@')
                                && a.port_u16().is_some_and(|p| p > 0)
                        })
                        .ok_or_else(|| bad("应为主机:端口"))?;
                    config.admin = Some(target);
                }
                // 仅开启第三方存储附件副本时使用，由站点表统一校验地址与域名冲突。
                "fileupload.origin-url" => {
                    config.origin = (!value.is_empty()).then(|| value.to_owned());
                }
                "logs.retention.days" => {
                    config.retention = value.parse().unwrap_or_else(|_| {
                        eprintln!("{}", bad("必须为非负整数，已暂停自动清理访问日志"));
                        0
                    });
                }
                _ => {}
            }
        }
        Ok(config)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn defaults_custom_ports_and_invalid_values() -> io::Result<()> {
        let tmp = tempfile::tempdir()?;
        let path = tmp.path().join("config.properties");
        let load = || Config::load(&path);
        assert_eq!(load()?.port, 80);
        assert_eq!(load()?.retention, 30);
        for value in ["", " ", "-1", "30天"] {
            fs::write(
                &path,
                format!("server.port=8090\nserver.admin.domain=  \nlogs.retention.days={value}"),
            )?;
            let config = load()?;
            assert!(config.admin.is_none());
            assert_eq!((config.port, config.retention), (8090, 0));
        }
        fs::write(&path, "server.admin.domain=192.168.0.1:8085")?;
        assert_eq!(load()?.admin.unwrap().port_u16(), Some(8085));
        for input in [
            "server.port=0",
            "server.port=65536",
            "server.admin.domain=bad",
            "server.admin.domain=http://host:80",
        ] {
            fs::write(&path, input)?;
            assert!(load().is_err());
        }
        Ok(())
    }
}
