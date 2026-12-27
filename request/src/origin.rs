//! 仅为旧云站补齐本地缺少的公开页面。请求间只共享连接池和短期的 404 记录。
use std::collections::HashMap;
use std::fs::File;
use std::io;
use std::os::fd::AsRawFd;
use std::sync::Mutex;
use std::time::{Duration, Instant};

use http_body_util::{BodyExt, Empty};
use hyper::{body::Bytes, StatusCode, Uri};
use hyper_rustls::{HttpsConnector, HttpsConnectorBuilder};
use hyper_util::client::legacy::{connect::HttpConnector, Client};
use percent_encoding::{utf8_percent_encode, NON_ALPHANUMERIC};
use rustix::fs::{mkdirat, openat, Mode, OFlags};
use tokio::io::AsyncWriteExt;

use crate::sites::Sites;

const SEGMENT: &percent_encoding::AsciiSet = &NON_ALPHANUMERIC
    .remove(b'.')
    .remove(b'-')
    .remove(b'_')
    .remove(b'~');
const MAX_MISSES: usize = 4096;
const TTL: Duration = Duration::from_secs(60);

pub struct Origin {
    client: Client<HttpsConnector<HttpConnector>, Empty<Bytes>>,
    misses: Mutex<HashMap<String, Instant>>,
}

impl Origin {
    pub fn new() -> io::Result<Self> {
        let connector = HttpsConnectorBuilder::new()
            .with_provider_and_webpki_roots(rustls::crypto::ring::default_provider())
            .map_err(io::Error::other)?
            .https_or_http()
            .enable_http1()
            .build();
        Ok(Self {
            client: Client::builder(hyper_util::rt::TokioExecutor::new()).build(connector),
            misses: Mutex::new(HashMap::new()),
        })
    }

    /// 只传递已解码并通过路径检查的页面名称，浏览器的 Cookie、查询和 Range 均不带到云端。
    pub async fn fetch(&self, sites: &Sites, root: &File, id: u32, path: &str) -> io::Result<()> {
        let Some(base) = sites.origin(id) else {
            return Ok(());
        };
        let encoded = path
            .split('/')
            .map(|part| utf8_percent_encode(part, SEGMENT).to_string())
            .collect::<Vec<_>>()
            .join("/");
        let url = format!("{}/site/{id}/{encoded}", base.trim_end_matches('/'));
        if self
            .misses
            .lock()
            .unwrap()
            .get(&url)
            .is_some_and(|at| at.elapsed() < TTL)
        {
            return Ok(());
        }
        let uri: Uri = url.parse().map_err(io::Error::other)?;
        let response = self.client.get(uri).await.map_err(io::Error::other)?;
        match response.status() {
            StatusCode::NOT_FOUND => {
                let mut misses = self.misses.lock().unwrap();
                if misses.len() >= MAX_MISSES {
                    misses.retain(|_, at| at.elapsed() < TTL);
                }
                if misses.len() < MAX_MISSES {
                    misses.insert(url, Instant::now());
                }
                return Ok(());
            }
            StatusCode::OK => (),
            status => return Err(io::Error::other(status.to_string())),
        }

        // 目录逐层以 NOFOLLOW 打开，临时文件与最终页面位于同一文件系统。
        let (parent, name) = path.rsplit_once('/').unwrap_or(("", path));
        let directory = page_directory(root, id, parent)?;
        let folder = std::path::PathBuf::from(format!("/proc/self/fd/{}", directory.as_raw_fd()));
        let staged = tempfile::NamedTempFile::new_in(&folder)?;
        let mut output = tokio::fs::File::from_std(staged.as_file().try_clone()?);
        let mut body = response.into_body();
        while let Some(chunk) = body.frame().await {
            if let Ok(data) = chunk.map_err(io::Error::other)?.into_data() {
                output.write_all(&data).await?;
            }
        }
        output.flush().await?;
        // 其他访客或发布进程可能已生成同名文件。始终以最终目录中的文件为准。
        if sites.origin(id).as_ref() == Some(&base) {
            if let Err(error) = staged.persist_noclobber(folder.join(name)) {
                if error.error.kind() != io::ErrorKind::AlreadyExists {
                    return Err(error.error);
                }
            }
        }
        Ok(())
    }
}

fn page_directory(root: &File, id: u32, parent: &str) -> io::Result<File> {
    let mut directory = root.try_clone()?;
    let flags = OFlags::CLOEXEC | OFlags::DIRECTORY | OFlags::NOFOLLOW | OFlags::RDONLY;
    let site = id.to_string();
    for part in std::iter::once(site.as_str()).chain(parent.split('/').filter(|s| !s.is_empty())) {
        match mkdirat(&directory, part, Mode::from_raw_mode(0o755)) {
            Ok(()) | Err(rustix::io::Errno::EXIST) => (),
            Err(error) => return Err(error.into()),
        }
        directory = File::from(openat(&directory, part, flags, Mode::empty())?);
    }
    Ok(directory)
}
