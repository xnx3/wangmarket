use std::fs;
use std::io::{self, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::process::{Child, Command, Stdio};
use std::thread;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};

struct Running(Child);

impl Running {
    // 模拟 systemd 正常停服，验证进程退出前写完尚未凑满一批的明细。
    fn stop(mut self) -> io::Result<()> {
        let status = Command::new("sh")
            .args(["-c", "kill -TERM \"$1\"", "stop"])
            .arg(self.0.id().to_string())
            .status()?;
        assert!(status.success());
        for _ in 0..250 {
            if let Some(status) = self.0.try_wait()? {
                assert!(status.success());
                return Ok(());
            }
            thread::sleep(Duration::from_millis(20));
        }
        Err(io::Error::other("访问服务停服超时"))
    }
}

impl Drop for Running {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

#[test]
fn serves_all_domains_and_recovers_committed_state() -> io::Result<()> {
    let temp = tempfile::tempdir()?;
    let root = temp.path().join("web");
    let logs = temp.path().join("logs");
    fs::create_dir(&logs)?;
    let directory = root.join("42");
    fs::create_dir_all(directory.join("fileupload"))?;
    fs::write(directory.join("index.html"), "site home")?;
    fs::write(directory.join("fileupload/photo.png"), b"photo")?;
    fs::write(directory.join("fileupload/index.html"), "files home")?;
    fs::write(directory.join(".unpublished"), "local fixture")?;
    fs::write(temp.path().join("outside.txt"), "local fixture")?;
    std::os::unix::fs::symlink("../../outside.txt", directory.join("fileupload/link.txt"))?;
    let backend = TcpListener::bind("127.0.0.1:0")?;
    let config = temp.path().join("config.properties");
    fs::write(
        &config,
        format!("server.admin.domain={}", backend.local_addr()?),
    )?;
    let address = TcpListener::bind("127.0.0.1:0")?.local_addr()?;
    let socket = temp.path().join("control.sock");
    let application = || {
        // 交叉编译的测试在 Linux 运行时，使用实际上传的二进制路径。
        let binary = std::env::var_os("SITE_REQUEST_TEST_BINARY")
            .unwrap_or_else(|| env!("CARGO_BIN_EXE_site-request").into());
        let mut cmd = Command::new(binary);
        cmd.env("WANGMARKET_CONFIG", &config)
            .env("WANGMARKET_SEO_LISTEN", address.to_string())
            .env("WANGMARKET_SEO_SOCKET", &socket)
            .env("WANGMARKET_SEO_WEB_ROOT", &root)
            .env("WANGMARKET_SEO_LOGS", &logs)
            .env("WANGMARKET_SEO_STATE", temp.path().join("sites.json"));
        cmd
    };
    let start = || -> io::Result<Running> {
        let mut service = Running(application().arg("serve").spawn()?);
        for _ in 0..100 {
            if TcpStream::connect(address).is_ok() {
                return Ok(service);
            }
            if service.0.try_wait()?.is_some() {
                return Err(io::Error::other("网站访问进程提前退出"));
            }
            thread::sleep(Duration::from_millis(20));
        }
        Err(io::Error::other("网站访问进程未启动"))
    };
    let update = |operation: &str, value: serde_json::Value| -> io::Result<()> {
        let mut child = application()
            .args(["site", operation])
            .stdin(Stdio::piped())
            .spawn()?;
        child
            .stdin
            .take()
            .unwrap()
            .write_all(value.to_string().as_bytes())?;
        assert!(child.wait()?.success());
        Ok(())
    };
    let request_raw = |request: String| -> io::Result<String> {
        let mut connection = TcpStream::connect(address)?;
        connection.set_read_timeout(Some(Duration::from_secs(5)))?;
        connection.write_all(request.as_bytes())?;
        let mut response = String::new();
        connection.read_to_string(&mut response)?;
        Ok(response)
    };
    let request = |host: &str, target: &str, extra_headers: &str| -> io::Result<String> {
        request_raw(format!(
            "GET {target} HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\n{extra_headers}\r\n"
        ))
    };

    let traffic = |args: &[&str]| -> io::Result<Value> {
        let output = application()
            .args(["traffic", "list"])
            .args(args)
            .output()?;
        assert!(
            output.status.success(),
            "{}",
            String::from_utf8_lossy(&output.stderr)
        );
        Ok(serde_json::from_slice(&output.stdout)?)
    };
    let service = start()?;
    update(
        "system",
        json!({"admin":"admin.example.com","attachments":"cdn.example.com"}),
    )?;
    let worker = thread::spawn(move || {
        let (mut connection, _) = backend.accept().unwrap();
        connection
            .set_read_timeout(Some(Duration::from_secs(3)))
            .unwrap();
        let mut data = Vec::new();
        while !data.ends_with(b"hello") {
            let mut chunk = [0; 512];
            let len = connection.read(&mut chunk).unwrap();
            assert!(len > 0);
            data.extend_from_slice(&chunk[..len]);
        }
        let received = String::from_utf8(data).unwrap().to_ascii_lowercase();
        assert!(received.contains("post /login.do?x=1 "));
        assert!(received.contains("host: admin.example.com:8084"));
        assert!(received.contains("cookie: sid=abc"));
        connection.write_all(b"HTTP/1.1 302 Found\r\nLocation: /home\r\nSet-Cookie: a=1\r\nSet-Cookie: b=2\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").unwrap();
    });
    let reply=request_raw("POST /login.do?x=1 HTTP/1.1\r\nHost: admin.example.com:8084\r\nConnection: close\r\nCookie: sid=abc\r\nContent-Length: 5\r\n\r\nhello".into())?;
    assert!(reply.starts_with("HTTP/1.1 302"));
    assert_eq!(reply.to_ascii_lowercase().matches("set-cookie:").count(), 2);
    worker.join().unwrap();
    let template = temp.path().join("websiteTemplate/abc");
    fs::create_dir_all(&template)?;
    fs::write(template.join("style.css"), "body{}")?;
    fs::write(template.join("template.wscso"), "private")?;
    assert!(request("cdn.example.com", "/websiteTemplate/abc/style.css", "")?.ends_with("body{}"));
    assert!(
        request("cdn.example.com", "/websiteTemplate/abc/template.wscso", "")?
            .starts_with("HTTP/1.1 404")
    );
    let mut record = json!({ "id": 42, "domains": ["example.com", "www.example.com"], "frozen": false, "expires_at": 0 });
    update("import", json!([record]))?;
    for host in ["127.0.0.1", "example.com"] {
        let health = request(host, "/health", "")?;
        assert!(health.starts_with("HTTP/1.1 200"));
        assert!(health.ends_with("\r\n\r\nOK"));
    }
    assert_eq!(traffic(&[])?, json!([{"siteId":42,"bytes":0}]));
    let invalid = application()
        .args(["traffic", "list", "2026-02-30"])
        .output()?;
    assert!(!invalid.status.success());
    assert!(String::from_utf8_lossy(&invalid.stderr).contains("YYYY-MM-DD"));
    assert!(request("example.com", "/", "")?.ends_with("site home"));
    assert!(request("unregistered.example", "/", "")?.ends_with("网站不存在"));
    let partial = request(
        "WWW.Example.com",
        "/fileupload/photo.png",
        "Range: bytes=1-3\r\nUser-Agent: Test/1.0\r\nReferer: https://origin.example/\r\n",
    )?;
    assert!(partial.starts_with("HTTP/1.1 206"));
    assert!(partial.ends_with("hot"));
    let head =
        request_raw("HEAD / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n".into())?;
    assert!(head.starts_with("HTTP/1.1 200"));
    let cached = request(
        "example.com",
        "/",
        "If-Modified-Since: Fri, 01 Jan 2100 00:00:00 GMT\r\n",
    )?;
    assert!(cached.starts_with("HTTP/1.1 304"));
    let date = chrono::Local::now().date_naive().to_string();
    let expected = json!([{"siteId":42,"bytes":12}]);
    assert_eq!(traffic(&[&date])?, expected);
    assert_eq!(traffic(&[])?, expected);

    // 欠费后包括附件独立入口、分段与预览请求都走同一个拒绝路径。充值后恢复原有映射。
    record["arrears"] = json!(true);
    update("sync", record.clone())?;
    for (host, path) in [
        ("example.com", "/?preview=1"),
        ("www.example.com", "/fileupload/photo.png"),
        ("cdn.example.com", "/site/42/fileupload/photo.png"),
    ] {
        let reply = request(host, path, "Range: bytes=0-1\r\n")?;
        assert!(reply.starts_with("HTTP/1.1 403"), "{reply}");
        assert!(reply.ends_with("网站已欠费，暂停访问"));
    }
    assert_eq!(traffic(&[])?, expected);
    // 批量支付通知含有已删除的编号时，其余站点仍正常解限。
    update("arrears", json!([[42, false], [99, true]]))?;
    record["arrears"] = json!(false);

    // 查询参数仅影响目录跳转的 Location。选站和读取文件仍依据已登记域名及路径。
    let redirect = request("example.com", "/fileupload?preview=1", "")?;
    assert!(redirect.starts_with("HTTP/1.1 301"));
    assert!(redirect.contains("\r\nlocation: /fileupload/?preview=1\r\n"));
    assert!(request("example.com", "/?path=outside.txt", "")?.ends_with("site home"));
    for path in [
        "/.unpublished",
        "/fileupload/link.txt",
        "/admin/site/syncSeoSite.json",
    ] {
        assert!(request("example.com", path, "")?.starts_with("HTTP/1.1 404"));
    }
    assert!(
        request("example.com", &format!("/{}", "a/".repeat(2048)), "")?.starts_with("HTTP/1.1 414")
    );
    assert!(request("example.com", "/", "Host: other.example\r\n")?.starts_with("HTTP/1.1 400"));

    // 客户端只发请求头，服务端应立即拒绝并关闭，无需等待正文。
    for header in ["Content-Length: 1", "Transfer-Encoding: chunked"] {
        let response = request_raw(format!(
            "GET / HTTP/1.1\r\nHost: example.com\r\n{header}\r\n\r\n"
        ))?;
        assert!(response.starts_with("HTTP/1.1 400"));
        assert!(response.contains("\r\nconnection: close\r\n"));
    }
    assert!(request_raw(
        "POST / HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n".into()
    )?
    .starts_with("HTTP/1.1 405"));
    for header in [
        "Range: bytes=0-0,2-2\r\n",
        "Range: bytes=1-3\r\nRange: bytes=0-0\r\n",
    ] {
        let response = request("example.com", "/fileupload/photo.png", header)?;
        assert!(response.starts_with("HTTP/1.1 200"));
        assert!(response.ends_with("photo"));
    }

    // 用稀疏文件模拟大视频，读取一部分后断开。缓冲区可提前接收数据，仅断言合理的范围。
    let video_size = 128 * 1024 * 1024;
    fs::File::create(directory.join("fileupload/movie.mp4"))?.set_len(video_size)?;
    let mut download = TcpStream::connect(address)?;
    download.set_read_timeout(Some(Duration::from_secs(5)))?;
    download.write_all(b"GET /fileupload/movie.mp4 HTTP/1.1\r\nHost: example.com\r\n\r\n")?;
    let mut prefix = [0; 4096];
    download.read_exact(&mut prefix)?;
    assert!(prefix.starts_with(b"HTTP/1.1 200"));
    drop(download);

    record["expires_at"] = json!(1);
    update("sync", record.clone())?;
    for host in ["example.com", "www.example.com"] {
        let response = request(host, "/fileupload/photo.png?preview=1", "")?;
        assert!(response.starts_with("HTTP/1.1 403"));
        assert!(response.ends_with("网站已到期"));
    }
    let head = request_raw(
        "HEAD / HTTP/1.1\r\nHost: www.example.com\r\nConnection: close\r\n\r\n".into(),
    )?;
    assert!(head.starts_with("HTTP/1.1 403"));
    assert!(head.ends_with("\r\n\r\n"));

    // 续期只更新有效期，主域名和附加域名无需换绑即可恢复访问。
    let renewed_expiry = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs()
        + 3600;
    record["expires_at"] = json!(renewed_expiry);
    update("sync", record.clone())?;
    for host in ["example.com", "www.example.com"] {
        let response = request(host, "/fileupload/photo.png", "")?;
        assert!(response.starts_with("HTTP/1.1 200"));
        assert!(response.ends_with("photo"));
    }

    record["expires_at"] = json!(1);
    record["frozen"] = json!(true);
    update("sync", record.clone())?;
    assert!(request("example.com", "/?preview=1", "")?.ends_with("网站已冻结"));

    // 续期保留人工冻结。换绑后旧别名仍使用同一站点及附件。
    record["expires_at"] = json!(renewed_expiry);
    update("sync", record.clone())?;
    for host in ["example.com", "www.example.com"] {
        let response = request(host, "/", "")?;
        assert!(response.starts_with("HTTP/1.1 403"));
        assert!(response.ends_with("网站已冻结"));
    }
    record["domains"] = json!(["new.example.com", "www.example.com"]);
    update("sync", record.clone())?;
    assert!(request("example.com", "/", "")?.ends_with("网站不存在"));
    assert!(request("www.example.com", "/", "")?.ends_with("网站已冻结"));
    service.stop()?;
    let mut records = Vec::new();
    for file in fs::read_dir(&logs)? {
        for line in fs::read_to_string(file?.path())?.lines() {
            records.push(serde_json::from_str::<Value>(line)?);
        }
    }
    assert!(!records.is_empty());
    assert!(records.iter().all(|row| row["path"] != "/health"));
    assert!(records
        .iter()
        .all(|row| row["siteId"] == 42 && row["ip"] == "127.0.0.1"));
    let range = records.iter().find(|row| row["status"] == 206).unwrap();
    assert_eq!(range["domain"], "WWW.Example.com");
    assert_eq!(range["path"], "/fileupload/photo.png");
    assert_eq!(range["bytes"], 3);
    assert_eq!(range["userAgent"], "Test/1.0");
    assert_eq!(range["referer"], "https://origin.example/");
    assert!(records
        .iter()
        .any(|row| row["method"] == "HEAD" && row["bytes"] == 0));
    assert!(records
        .iter()
        .any(|row| row["status"] == 304 && row["bytes"] == 0));
    assert!(records
        .iter()
        .any(|row| row["status"] == 404 && row["bytes"] == 0));
    let movie = records
        .iter()
        .find(|row| row["path"] == "/fileupload/movie.mp4")
        .unwrap();
    let partial_bytes = movie["bytes"].as_u64().unwrap();
    assert!((1..video_size).contains(&partial_bytes));
    // 两次首页、一次分段、四次完整图片及一次中断的视频下载。
    let total = records
        .iter()
        .map(|row| row["bytes"].as_u64().unwrap())
        .sum::<u64>();
    assert_eq!(total, 2 * 9 + 3 + 4 * 5 + partial_bytes);
    let _restarted = start()?;
    assert_eq!(traffic(&[])?, json!([{"siteId":42,"bytes":0}]));
    assert!(request("new.example.com", "/", "")?.ends_with("网站已冻结"));
    record["frozen"] = json!(false);
    update("sync", record.clone())?;
    assert!(request("www.example.com", "/fileupload/photo.png", "")?.ends_with("photo"));
    // 解绑撤下全部域名。重启后仍不可访问，换一个主域名重新绑定即可取回原文件。
    record["domains"] = json!([]);
    update("sync", record.clone())?;
    for host in ["new.example.com", "www.example.com"] {
        assert!(request(host, "/", "")?.ends_with("网站不存在"));
    }
    assert_eq!(fs::read(root.join("42/fileupload/photo.png"))?, b"photo");
    assert!(request("cdn.example.com", "/site/42/fileupload/photo.png", "")?.ends_with("photo"));
    record["frozen"] = json!(true);
    update("sync", record.clone())?;
    assert!(
        request("cdn.example.com", "/site/42/fileupload/photo.png", "")?
            .starts_with("HTTP/1.1 403")
    );
    record["frozen"] = json!(false);
    drop(_restarted);
    let _unbound = start()?;
    assert!(request("new.example.com", "/", "")?.ends_with("网站不存在"));
    assert!(request("www.example.com", "/", "")?.ends_with("网站不存在"));
    record["domains"] = json!(["rebound.example.com", "www.example.com"]);
    update("sync", record.clone())?;
    assert!(request("rebound.example.com", "/", "")?.ends_with("site home"));
    assert!(request("www.example.com", "/fileupload/photo.png", "")?.ends_with("photo"));
    assert!(root.join("42").is_dir());

    // 模拟旧站同步 //域名/路径。由实际监听的 HTTP 服务验证补全协议后能取回页面，
    // 云端仅收到完整的 GET，分段下载和多域名复用均在本地完成。
    let origin = TcpListener::bind("127.0.0.1:0")?;
    update(
        "system",
        json!({"origin":format!("//{}/old/",origin.local_addr()?)}),
    )?;
    let publish_dir = directory.clone();
    let worker = thread::spawn(move || -> io::Result<()> {
        let mut interrupt = true;
        for (name, status) in [
            ("before.html", "200 OK"),
            ("missing.txt", "404 Not Found"),
            ("retry.html", "503 Unavailable"),
            ("retry.html", "200 OK"),
            ("partial.html", "200 OK"),
            ("partial.html", "200 OK"),
            ("published.html", "200 OK"),
        ] {
            let (mut stream, _) = origin.accept()?;
            let mut buf = [0; 2048];
            let size = stream.read(&mut buf)?;
            let raw = String::from_utf8_lossy(&buf[..size]);
            assert!(raw.starts_with(&format!("GET /old/site/42/{name} HTTP/1.1")));
            assert!(!raw.to_lowercase().contains("range:"));
            // 请求已到达云端，模拟 Java 在旧页面返回之前完成同名页面发布。
            if name == "published.html" {
                fs::write(publish_dir.join(name), "new edition")?;
            }
            // 首次仅发送声明长度的一半后断开，重试才返回完整文件。
            let content = if name == "partial.html" && interrupt {
                interrupt = false;
                "abc"
            } else {
                "abcdef"
            };
            write!(
                stream,
                "HTTP/1.1 {status}\r\nContent-Length: 6\r\nConnection: close\r\n\r\n{content}"
            )?;
        }
        Ok(())
    });
    assert!(request(
        "www.example.com",
        "/before.html?v=1",
        "Range: bytes=1-2\r\n"
    )?
    .ends_with("bc"));
    assert!(request("rebound.example.com", "/before.html", "")?.ends_with("abcdef"));
    for _ in 0..2 {
        assert!(request("www.example.com", "/missing.txt", "")?.starts_with("HTTP/1.1 404"));
    }
    fs::write(directory.join("missing.txt"), "new")?;
    assert!(request("www.example.com", "/missing.txt", "")?.ends_with("new"));
    assert!(request("www.example.com", "/retry.html", "")?.starts_with("HTTP/1.1 503"));
    assert!(request("www.example.com", "/retry.html", "")?.ends_with("abcdef"));
    assert!(request("www.example.com", "/partial.html", "")?.starts_with("HTTP/1.1 503"));
    assert!(!directory.join("partial.html").exists());
    assert!(request("www.example.com", "/partial.html", "")?.ends_with("abcdef"));
    assert!(request("www.example.com", "/published.html", "")?.ends_with("new edition"));
    assert_eq!(
        fs::read_to_string(directory.join("published.html"))?,
        "new edition"
    );
    worker.join().unwrap()?;
    // 从已有云端地址切换到附件副本模式。缺省时不能再请求旧地址。
    let copies = json!({"attachments":"cdn.example.com", "keep_local_copy":true});
    update("system", copies.clone())?;
    assert!(request("www.example.com", "/legacy.html", "")?.starts_with("HTTP/1.1 404"));
    drop(_unbound);

    let source = TcpListener::bind("127.0.0.1:0")?;
    fs::write(
        &config,
        format!(
            "fileupload.origin-url=http://{}/backup/",
            source.local_addr()?
        ),
    )?;
    let with_origin = start()?;
    update("system", copies.clone())?;
    assert!(request("cdn.example.com", "/site/42/news/lost.jpg", "")?.starts_with("HTTP/1.1 404"));
    assert!(request("cdn.example.com", "/site/42/lost.html", "")?.starts_with("HTTP/1.1 404"));
    assert!(request("cdn.example.com", "/site/42/fileupload/photo.png", "")?.ends_with("photo"));
    // 若缺失的附件也发起回源，监听端收到的首个请求就会出错。
    let worker = thread::spawn(move || -> io::Result<()> {
        let (mut stream, _) = source.accept()?;
        let mut buf = [0; 2048];
        let size = stream.read(&mut buf)?;
        assert!(buf[..size].starts_with(b"GET /backup/site/42/legacy.html HTTP/1.1"));
        write!(stream, "HTTP/1.1 200 OK\r\nContent-Length: 3\r\n\r\nold")
    });
    assert!(request("www.example.com", "/legacy.html", "")?.ends_with("old"));
    worker.join().unwrap()?;
    drop(with_origin);

    fs::write(&config, "fileupload.origin-url=  ")?;
    let _cleared = start()?;
    assert!(request("www.example.com", "/cleared.html", "")?.starts_with("HTTP/1.1 404"));
    update("system", copies)?;
    assert!(request("www.example.com", "/cleared.html", "")?.starts_with("HTTP/1.1 404"));
    record["full_site_published"] = json!(true);
    update("sync", record.clone())?;
    assert!(request("www.example.com", "/other.html", "")?.starts_with("HTTP/1.1 404"));

    record["domains"] = json!([]);
    update("sync", record)?;
    assert!(request("www.example.com", "/", "")?.ends_with("网站不存在"));
    Ok(())
}
