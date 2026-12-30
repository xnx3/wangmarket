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
use crate::sites::{Route, Site, Sites};
use hyper::http::uri::Authority;
use hyper_util::client::legacy::{connect::HttpConnector, Client};

type Body = http_body_util::combinators::UnsyncBoxBody<Bytes, io::Error>;

const MAX_PATH_BYTES: usize = 4096;
const MAX_RANGE_HEADER_BYTES: usize = 128;

pub struct Web {
    pub origin: crate::origin::Origin,
    pub root: File,
    pub admin: Option<Authority>,
    pub backend: Client<HttpConnector, Incoming>,
    pub templates: std::path::PathBuf,
    pub sites: Arc<Sites>,
    pub certificates: Arc<crate::ssl::Certificates>,
    pub access: Arc<Access>,
}

impl Web {
    pub async fn respond(
        &self,
        request: Request<Incoming>,
        ip: IpAddr,
        sni: Option<&str>,
    ) -> Result<Response<Body>, std::convert::Infallible> {
        let head = request.method() == Method::HEAD;
        Ok(self.serve(request, head, ip, sni).await)
    }

    async fn serve(
        &self,
        request: Request<Incoming>,
        head: bool,
        ip: IpAddr,
        sni: Option<&str>,
    ) -> Response<Body> {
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
        let domain = authority.host().trim_end_matches('.').to_ascii_lowercase();
        if sni.is_some_and(|name| name != domain || !self.certificates.ready()) {
            return message(StatusCode::MISDIRECTED_REQUEST, "HTTPS 域名不匹配", head);
        }
        // 健康检查允许直接访问公网机 IP。只读内存，不计入任何网站的访问明细或流量。
        if request.uri().path() == "/health" && (head || request.method() == Method::GET) {
            return match self.access.error() {
                Some(error) => message(StatusCode::INTERNAL_SERVER_ERROR, error, head),
                None => message(StatusCode::OK, "OK", head),
            };
        }
        let route = self.sites.route(authority.host());
        // HTTP-01 必须先于跳转、后台转发和站点文件处理，验证请求不计入网站流量。
        if head || request.method() == Method::GET {
            if let Some(token) = request
                .uri()
                .path()
                .strip_prefix("/.well-known/acme-challenge/")
            {
                return match self.certificates.answer(&domain, token) {
                    Some(value) => Response::builder()
                        .header(header::CONTENT_TYPE, "text/plain")
                        .header(header::CONTENT_LENGTH, value.len())
                        .body(if head {
                            empty()
                        } else {
                            full(Bytes::from(value))
                        })
                        .unwrap(),
                    None => message(StatusCode::NOT_FOUND, "验证文件不存在", head),
                };
            }
            if sni.is_none() && self.certificates.redirect(&domain, &route) {
                let target = request
                    .uri()
                    .path_and_query()
                    .map_or("/", |part| part.as_str());
                return Response::builder()
                    .status(StatusCode::MOVED_PERMANENTLY)
                    .header(header::LOCATION, format!("https://{domain}{target}"))
                    .body(empty())
                    .unwrap();
            }
        }
        if matches!(route, Route::Admin) {
            return match &self.admin {
                Some(target) => self.proxy(request, target, head, ip, sni.is_some()).await,
                None => message(StatusCode::NOT_FOUND, "网站不存在", head),
            };
        }
        // 静态文件入口只允许无正文的请求。带请求体的连接直接关闭，避免等待客户端继续发送数据。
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

        let raw = request.uri().path();
        if raw.len() > MAX_PATH_BYTES {
            return message(StatusCode::URI_TOO_LONG, "请求地址过长", head);
        }
        let Some(mut path) = relative_path(raw) else {
            return message(StatusCode::NOT_FOUND, "文件不存在", head);
        };
        let website = matches!(route, Route::Website(_));
        let site = match route {
            Route::Website(site) => site,
            Route::Attachments => {
                let Some((namespace, rest)) = path.split_once('/') else {
                    return message(StatusCode::NOT_FOUND, "文件不存在", head);
                };
                let Some((key, resource)) = rest.split_once('/') else {
                    return message(StatusCode::NOT_FOUND, "文件不存在", head);
                };
                if namespace == "websiteTemplate" {
                    return self.serve_template(&request, head, key, resource).await;
                }
                let Some(site) = key
                    .parse::<u32>()
                    .ok()
                    .filter(|id| id.to_string() == key)
                    .and_then(|id| self.sites.by_id(id))
                else {
                    return message(StatusCode::NOT_FOUND, "网站不存在", head);
                };
                if namespace != "site" || !is_public_attachment(resource) || raw.ends_with('/') {
                    return message(StatusCode::NOT_FOUND, "文件不存在", head);
                }
                path = resource.to_owned();
                site
            }
            _ => return message(StatusCode::NOT_FOUND, "网站不存在", head),
        };
        // 写盘故障期间照常提供文件，跳过日志字段复制和流量统计。
        if self.access.error().is_some() {
            return self.serve_site(request, head, site, path, website).await;
        }
        // 主域名与附加域名共用站点编号，日志保留本次访问使用的域名。
        let mut visit = self.access.begin(site.id, authority.host(), ip, &request);
        let response = self.serve_site(request, head, site, path, website).await;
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

    /// 后台的连接目标仅取自服务器配置，保留公网 Host、请求体和业务响应头。
    async fn proxy(
        &self,
        mut request: Request<Incoming>,
        target: &Authority,
        head: bool,
        ip: IpAddr,
        secure: bool,
    ) -> Response<Body> {
        let path = request.uri().path_and_query().map_or("/", |p| p.as_str());
        let Ok(uri) = hyper::Uri::builder()
            .scheme("http")
            .authority(target.clone())
            .path_and_query(path)
            .build()
        else {
            return message(StatusCode::BAD_REQUEST, "请求地址无效", head);
        };
        *request.uri_mut() = uri;
        strip_hop_headers(request.headers_mut());
        request
            .headers_mut()
            .insert("x-forwarded-for", ip.to_string().parse().unwrap());
        let scheme = if secure { "https" } else { "http" };
        request.headers_mut().insert(
            "x-forwarded-proto",
            header::HeaderValue::from_static(scheme),
        );
        // Incoming 直接传给客户端，下载流同样按块回传，避免按整个上传文件分配内存。
        match self.backend.request(request).await {
            Ok(mut response) => {
                strip_hop_headers(response.headers_mut());
                response.map(|body| body.map_err(io::Error::other).boxed_unsync())
            }
            Err(error) => {
                eprintln!("转发管理后台请求失败：{error}");
                message(StatusCode::BAD_GATEWAY, "管理后台暂不可用", head)
            }
        }
    }

    /// 多站共用的模板资源没有站点编号，直接返回公开文件，跳过站点流量统计。
    async fn serve_template(
        &self,
        request: &Request<Incoming>,
        head: bool,
        code: &str,
        path: &str,
    ) -> Response<Body> {
        if !head && request.method() != Method::GET {
            return message(StatusCode::METHOD_NOT_ALLOWED, "请求方法不支持", head);
        }
        if request.uri().path().ends_with('/')
            || !matches!(
                extension(path).as_str(),
                "css"
                    | "js"
                    | "woff"
                    | "woff2"
                    | "ttf"
                    | "otf"
                    | "eot"
                    | "ico"
                    | "jpeg"
                    | "jpg"
                    | "png"
                    | "gif"
                    | "webp"
                    | "svg"
                    | "avif"
                    | "bmp"
            )
        {
            return message(StatusCode::NOT_FOUND, "文件不存在", head);
        }
        let (templates, code, path) = (self.templates.clone(), code.to_owned(), path.to_owned());
        match tokio::task::spawn_blocking(move || {
            open_asset(&File::open(templates)?, &code, &path, false)
        })
        .await
        {
            Ok(Ok(Asset::File(file, meta, name))) => {
                file_response(file, meta, &name, request.headers(), head).await
            }
            _ => message(StatusCode::NOT_FOUND, "文件不存在", head),
        }
    }

    async fn serve_site(
        &self,
        request: Request<Incoming>,
        head: bool,
        site: Arc<Site>,
        path: String,
        website: bool,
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
        // 网站域名和独立附件域名共用这个入口。先判断再读文件，欠费响应不产生计费流量。
        if site.arrears {
            return message(StatusCode::FORBIDDEN, "网站已欠费，暂停访问", head);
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
        let trailing_slash = raw_path.ends_with('/');
        let root = match self.root.try_clone() {
            Ok(root) => root,
            Err(_) => return message(StatusCode::SERVICE_UNAVAILABLE, "网站暂不可用", head),
        };
        let id = site.id;
        let read = || {
            let path = path.clone();
            let file = root.try_clone();
            tokio::task::spawn_blocking(move || {
                open_asset(&file?, &id.to_string(), &path, trailing_slash)
            })
        };
        let mut opened = read().await;
        // 只有网站入口中确认缺失的旧页面才回源。附件、目录和本地权限错误不触发网络请求。
        let page = if path.is_empty() { "index.html" } else { &path };
        if website
            && (!trailing_slash || path.is_empty())
            && !page.starts_with("fileupload/")
            && (page.ends_with(".html") || page.ends_with(".txt") || page == "sitemap.xml")
            && matches!(&opened, Ok(Err(err)) if err.kind() == io::ErrorKind::NotFound)
            && self.sites.origin(id).is_some()
        {
            let fetched = tokio::time::timeout(
                Duration::from_secs(30),
                self.origin.fetch(&self.sites, &root, id, page),
            )
            .await;
            // 下载期间可能已完成整站发布，即使云端出错也优先返回最新本地页面。
            opened = read().await;
            if !matches!(&opened, Ok(Ok(_))) && !matches!(fetched, Ok(Ok(()))) {
                return message(
                    StatusCode::SERVICE_UNAVAILABLE,
                    "云端页面暂时无法读取",
                    head,
                );
            }
        }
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

/// 逐跳首部由当前连接重新生成，包括 Connection 额外列出的字段。
fn strip_hop_headers(headers: &mut header::HeaderMap) {
    let names: Vec<_> = headers
        .get_all(header::CONNECTION)
        .iter()
        .filter_map(|v| v.to_str().ok())
        .flat_map(|s| s.split(','))
        .filter_map(|s| header::HeaderName::from_bytes(s.trim().as_bytes()).ok())
        .collect();
    for name in names {
        headers.remove(name);
    }
    for name in [
        "connection",
        "keep-alive",
        "proxy-connection",
        "proxy-authenticate",
        "proxy-authorization",
        "te",
        "trailer",
        "transfer-encoding",
        "upgrade",
    ] {
        headers.remove(name);
    }
}

fn extension(path: &str) -> String {
    std::path::Path::new(path)
        .extension()
        .and_then(|s| s.to_str())
        .unwrap_or_default()
        .to_ascii_lowercase()
}

fn is_public_attachment(path: &str) -> bool {
    !path.is_empty()
        && !matches!(
            extension(path).as_str(),
            "wscso" | "properties" | "class" | "jar" | "log" | "jsp" | "key" | "pem"
        )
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
