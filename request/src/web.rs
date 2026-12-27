use std::fs::File;
use std::io;
use std::net::IpAddr;
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use futures_util::StreamExt;
use http_body_util::{BodyExt, Full, StreamBody};
use hyper::body::{Body as HttpBody, Bytes, Frame, Incoming};
use hyper::{header, Method, Request, Response, StatusCode};
use percent_encoding::percent_decode_str;
use rustix::fs::{openat, Mode, OFlags};
use tokio::io::{AsyncReadExt, AsyncSeekExt, SeekFrom};
use tokio_util::io::ReaderStream;

use crate::access::Access;
use crate::sites::{normalize_domain, Site, Sites};

type Body = http_body_util::combinators::UnsyncBoxBody<Bytes, io::Error>;

const MAX_PATH_BYTES: usize = 4096;
const MAX_RANGE_HEADER_BYTES: usize = 128;

pub struct Web {
    pub root: File,
    pub sites: Arc<Sites>,
    pub access: Arc<Access>,
}

impl Web {
    pub async fn respond(
        &self,
        request: Request<Incoming>,
        ip: IpAddr,
    ) -> Result<Response<Body>, std::convert::Infallible> {
        let head = request.method() == Method::HEAD;
        Ok(self.serve(request, head, ip).await)
    }

    async fn serve(&self, request: Request<Incoming>, head: bool, ip: IpAddr) -> Response<Body> {
        // 公网端只读取文件。带请求体的连接直接关闭，避免等待客户端继续发送数据。
        if request.headers().contains_key(header::TRANSFER_ENCODING)
            || !request.body().is_end_stream()
        {
            let mut response = message(StatusCode::BAD_REQUEST, "请求不能包含正文", head);
            response.headers_mut().insert(
                header::CONNECTION,
                header::HeaderValue::from_static("close"),
            );
            return response;
        }
        let mut hosts = request.headers().get_all(header::HOST).iter();
        let authority = hosts
            .next()
            .and_then(|value| value.to_str().ok())
            .and_then(|value| value.parse::<hyper::http::uri::Authority>().ok());
        let Some(authority) =
            authority.filter(|value| !value.as_str().contains('@') && hosts.next().is_none())
        else {
            return message(StatusCode::BAD_REQUEST, "请求域名格式不正确", head);
        };
        if request
            .uri()
            .authority()
            .is_some_and(|target| !target.as_str().eq_ignore_ascii_case(authority.as_str()))
        {
            return message(StatusCode::BAD_REQUEST, "请求域名格式不正确", head);
        }
        // 健康检查允许直接访问公网机 IP。只读内存，不计入任何网站的访问明细或流量。
        if request.uri().path() == "/health" && (head || request.method() == Method::GET) {
            return match self.access.error() {
                Some(error) => message(StatusCode::INTERNAL_SERVER_ERROR, error, head),
                None => message(StatusCode::OK, "OK", head),
            };
        }
        let site = normalize_domain(authority.host()).and_then(|domain| self.sites.lookup(&domain));
        let Some(site) = site else {
            return message(StatusCode::NOT_FOUND, "网站不存在", head);
        };
        // 写盘故障期间照常提供文件，跳过日志字段复制和流量统计。
        if self.access.error().is_some() {
            return self.serve_site(request, head, site).await;
        }
        // 主域名与附加域名共用站点编号，日志保留本次访问使用的域名。
        let mut visit = self.access.begin(site.id, authority.host(), ip, &request);
        let response = self.serve_site(request, head, site).await;
        visit.set_status(response.status().as_u16());
        if head || !response.status().is_success() {
            return response;
        }
        // 只累计交给 Hyper 的文件数据块。分段请求和提前中断都按已输出的部分计量。
        response.map(|body| {
            body.map_frame(move |frame| {
                if let Some(bytes) = frame.data_ref() {
                    visit.add_bytes(bytes.len());
                }
                frame
            })
            .boxed_unsync()
        })
    }

    async fn serve_site(
        &self,
        request: Request<Incoming>,
        head: bool,
        site: Arc<Site>,
    ) -> Response<Body> {
        if site.frozen {
            return message(StatusCode::FORBIDDEN, "网站已冻结", head);
        }
        let now = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_secs();
        if site.expires_at != 0 && site.expires_at <= now {
            return message(StatusCode::FORBIDDEN, "网站已到期", head);
        }
        if !head && request.method() != Method::GET {
            let mut response = message(StatusCode::METHOD_NOT_ALLOWED, "请求方法不支持", head);
            response
                .headers_mut()
                .insert(header::ALLOW, header::HeaderValue::from_static("GET, HEAD"));
            return response;
        }
        // 查询参数原样保留给目录跳转，选站和文件读取始终只使用域名和路径。
        let raw_path = request.uri().path();
        if raw_path.len() > MAX_PATH_BYTES {
            return message(StatusCode::URI_TOO_LONG, "请求路径过长", head);
        }
        let Some(path) = relative_path(raw_path) else {
            return message(StatusCode::NOT_FOUND, "文件不存在", head);
        };
        let trailing_slash = raw_path.ends_with('/');
        let root = match self.root.try_clone() {
            Ok(root) => root,
            Err(_) => return message(StatusCode::SERVICE_UNAVAILABLE, "网站暂不可用", head),
        };
        let opened = tokio::task::spawn_blocking(move || {
            open_asset(&root, &site.id.to_string(), &path, trailing_slash)
        })
        .await;
        match opened {
            Ok(Ok(Asset::File(file, metadata, name))) => {
                file_response(file, metadata, &name, request.headers(), head).await
            }
            Ok(Ok(Asset::Redirect)) => {
                let target = match request.uri().query() {
                    Some(query) => format!("{raw_path}/?{query}"),
                    None => format!("{raw_path}/"),
                };
                let Ok(location) = header::HeaderValue::from_str(&target) else {
                    return message(StatusCode::BAD_REQUEST, "请求地址格式不正确", head);
                };
                let mut response = message(StatusCode::MOVED_PERMANENTLY, "目录地址已更新", head);
                response.headers_mut().insert(header::LOCATION, location);
                response
            }
            _ => message(StatusCode::NOT_FOUND, "文件不存在", head),
        }
    }
}

fn relative_path(raw: &str) -> Option<String> {
    let raw = raw.strip_prefix('/')?;
    if raw.starts_with('/') {
        return None;
    }
    let mut path = String::new();
    for part in raw.split('/').filter(|part| !part.is_empty()) {
        let part = percent_decode_str(part).decode_utf8().ok()?;
        // 隐藏发布临时文件，阻止路径段在解码后变成分隔符或上级目录。
        if part.starts_with('.')
            || part
                .chars()
                .any(|c| c == '/' || c == '\\' || c.is_control())
        {
            return None;
        }
        if !path.is_empty() {
            path.push('/');
        }
        path.push_str(&part);
    }
    Some(path)
}

enum Asset {
    File(File, std::fs::Metadata, String),
    Redirect,
}

fn open_asset(root: &File, directory: &str, path: &str, trailing_slash: bool) -> io::Result<Asset> {
    // CentOS 7 支持 openat。逐级使用已打开的目录和 NOFOLLOW，路径校验与打开由内核同时完成。
    let flags =
        OFlags::CLOEXEC | OFlags::NONBLOCK | OFlags::NOCTTY | OFlags::RDONLY | OFlags::NOFOLLOW;
    let directory_flags = flags | OFlags::DIRECTORY;
    let mut file = File::from(openat(root, directory, directory_flags, Mode::empty())?);
    let mut parts = path.split('/').filter(|part| !part.is_empty()).peekable();
    while let Some(part) = parts.next() {
        let flags = if parts.peek().is_some() {
            directory_flags
        } else {
            flags
        };
        file = File::from(openat(&file, part, flags, Mode::empty())?);
    }
    let mut metadata = file.metadata()?;
    let mut name = path.to_owned();
    if metadata.is_dir() {
        if !trailing_slash {
            return Ok(Asset::Redirect);
        }
        name = "index.html".to_owned();
        file = File::from(openat(&file, name.as_str(), flags, Mode::empty())?);
        metadata = file.metadata()?;
    } else if trailing_slash {
        return Err(io::ErrorKind::NotFound.into());
    }
    if !metadata.is_file() {
        return Err(io::ErrorKind::NotFound.into());
    }
    Ok(Asset::File(file, metadata, name))
}

async fn file_response(
    file: File,
    metadata: std::fs::Metadata,
    name: &str,
    headers: &header::HeaderMap,
    head: bool,
) -> Response<Body> {
    let size = metadata.len();
    let modified = metadata.modified().ok().filter(|value| {
        // HTTP 日期只能表示公元 1970 至 9999 年之间的修改时间。
        value
            .duration_since(UNIX_EPOCH)
            .is_ok_and(|age| age.as_secs() < 253_402_300_800)
    });
    let mut response = Response::builder()
        .header(
            header::CONTENT_TYPE,
            mime_guess::from_path(name).first_or_octet_stream().as_ref(),
        )
        .header(header::ACCEPT_RANGES, "bytes")
        .header(header::CACHE_CONTROL, "no-cache")
        .header("x-content-type-options", "nosniff");
    if let Some(modified) = modified {
        response = response.header(header::LAST_MODIFIED, httpdate::fmt_http_date(modified));
        if date_header(headers, header::IF_MODIFIED_SINCE)
            .is_some_and(|date| !newer_than(modified, date))
        {
            return response
                .status(StatusCode::NOT_MODIFIED)
                .body(empty())
                .unwrap();
        }
    }
    let mut file = tokio::fs::File::from_std(file);
    let mut length = size;
    // 只解析单个、大小受限的范围。多个范围直接返回完整文件，省去解析和分配。
    if !head
        && (!headers.contains_key(header::IF_RANGE)
            || matches!((modified, date_header(headers, header::IF_RANGE)), (Some(m), Some(date)) if !newer_than(m, date)))
    {
        let mut ranges = headers.get_all(header::RANGE).iter();
        let range = ranges.next().and_then(|value| value.to_str().ok());
        if let Some(range) = range.filter(|range| {
            range.len() <= MAX_RANGE_HEADER_BYTES && !range.contains(',') && ranges.next().is_none()
        }) {
            match http_range::HttpRange::parse(range, size).as_deref() {
                Ok([range]) if range.length > 0 => {
                    if file.seek(SeekFrom::Start(range.start)).await.is_err() {
                        return message(StatusCode::NOT_FOUND, "文件不存在", head);
                    }
                    length = range.length;
                    response = response.status(StatusCode::PARTIAL_CONTENT).header(
                        header::CONTENT_RANGE,
                        format!("bytes {}-{}/{size}", range.start, range.start + length - 1),
                    );
                }
                Err(http_range::HttpRangeParseError::NoOverlap) => {
                    return response
                        .status(StatusCode::RANGE_NOT_SATISFIABLE)
                        .header(header::CONTENT_RANGE, format!("bytes */{size}"))
                        .body(empty())
                        .unwrap();
                }
                _ => {}
            }
        }
    }
    let body = if head {
        empty()
    } else {
        let chunks = ReaderStream::with_capacity(file.take(length), 32 * 1024);
        StreamBody::new(chunks.map(|chunk| chunk.map(Frame::data))).boxed_unsync()
    };
    response
        .header(header::CONTENT_LENGTH, length)
        .body(body)
        .unwrap()
}

fn date_header(headers: &header::HeaderMap, name: header::HeaderName) -> Option<SystemTime> {
    httpdate::parse_http_date(headers.get(name)?.to_str().ok()?).ok()
}

fn newer_than(modified: SystemTime, date: SystemTime) -> bool {
    modified >= date + Duration::from_secs(1)
}

fn message(status: StatusCode, text: &'static str, head: bool) -> Response<Body> {
    let body = if head {
        empty()
    } else {
        full(Bytes::from_static(text.as_bytes()))
    };
    Response::builder()
        .status(status)
        .header(header::CONTENT_TYPE, "text/plain; charset=utf-8")
        .header(header::CONTENT_LENGTH, text.len())
        .header(header::CACHE_CONTROL, "no-store")
        .body(body)
        .unwrap()
}

fn empty() -> Body {
    full(Bytes::new())
}

fn full(bytes: Bytes) -> Body {
    Full::new(bytes)
        .map_err(|never| match never {})
        .boxed_unsync()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn restricts_site_paths_and_allows_encoded_file_names() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let site = temp.path().join("example.com");
        fs::create_dir(&site)?;
        fs::write(site.join("index.html"), "home")?;
        fs::write(temp.path().join("private"), "private")?;
        std::os::unix::fs::symlink("../private", site.join("outside"))?;
        let root = File::open(temp.path())?;
        assert!(matches!(
            open_asset(&root, "example.com", "", true)?,
            Asset::File(..)
        ));
        assert!(open_asset(&root, "example.com", "outside", false).is_err());
        assert_eq!(
            relative_path("/fileupload/%E5%9B%BE%E7%89%87.png").as_deref(),
            Some("fileupload/图片.png")
        );
        for path in [
            "/%2e%2e/private",
            "/.temp",
            "/%2fexample.com",
            "//example.com",
            "/%5cprivate",
        ] {
            assert!(relative_path(path).is_none(), "{path}");
        }
        Ok(())
    }
}
