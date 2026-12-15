use std::fs;
use std::io::{self, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::process::{Child, Command, Stdio};
use std::thread;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use serde_json::json;

struct Running(Child);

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
    let directory = root.join("example.com");
    fs::create_dir_all(directory.join("fileupload"))?;
    fs::write(directory.join("index.html"), "site home")?;
    fs::write(directory.join("fileupload/photo.png"), b"photo")?;
    fs::write(directory.join("fileupload/index.html"), "files home")?;
    fs::write(directory.join(".unpublished"), "local fixture")?;
    fs::write(temp.path().join("outside.txt"), "local fixture")?;
    std::os::unix::fs::symlink("../../outside.txt", directory.join("fileupload/link.txt"))?;
    let address = TcpListener::bind("127.0.0.1:0")?.local_addr()?;
    let socket = temp.path().join("control.sock");
    let application = || {
        // 交叉编译的测试在 Linux 运行时，使用实际上传的二进制路径。
        let binary = std::env::var_os("SITE_REQUEST_TEST_BINARY")
            .unwrap_or_else(|| env!("CARGO_BIN_EXE_site-request").into());
        let mut cmd = Command::new(binary);
        cmd.env("WANGMARKET_SEO_LISTEN", address.to_string())
            .env("WANGMARKET_SEO_SOCKET", &socket)
            .env("WANGMARKET_SEO_WEB_ROOT", &root)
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

    let service = start()?;
    let mut record = json!({ "id": 42, "domain": "example.com", "aliases": ["www.example.com"], "frozen": false, "expires_at": 0 });
    update("import", json!([record]))?;
    assert!(request("example.com", "/", "")?.ends_with("site home"));
    assert!(request("unregistered.example", "/", "")?.ends_with("网站不存在"));
    let partial = request(
        "WWW.Example.com",
        "/fileupload/photo.png",
        "Range: bytes=1-3\r\n",
    )?;
    assert!(partial.starts_with("HTTP/1.1 206"));
    assert!(partial.ends_with("hot"));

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
    record["domain"] = json!("new.example.com");
    update("bind", json!({"site": record, "previous": "example.com"}))?;
    assert!(request("example.com", "/", "")?.ends_with("网站不存在"));
    assert!(request("www.example.com", "/", "")?.ends_with("网站已冻结"));
    drop(service);
    let _restarted = start()?;
    assert!(request("new.example.com", "/", "")?.ends_with("网站已冻结"));
    record["frozen"] = json!(false);
    update("sync", record.clone())?;
    assert!(request("www.example.com", "/fileupload/photo.png", "")?.ends_with("photo"));
    // 解绑撤下全部域名。重启后仍不可访问，换一个主域名重新绑定即可取回原文件。
    update("unbind", json!({"id": 42, "domain": "new.example.com"}))?;
    for host in ["new.example.com", "www.example.com"] {
        assert!(request(host, "/", "")?.ends_with("网站不存在"));
    }
    assert_eq!(fs::read(root.join("42/fileupload/photo.png"))?, b"photo");
    drop(_restarted);
    let _unbound = start()?;
    assert!(request("new.example.com", "/", "")?.ends_with("网站不存在"));
    assert!(request("www.example.com", "/", "")?.ends_with("网站不存在"));
    record["domain"] = json!("rebound.example.com");
    update("bind", json!({"site": record, "previous": null}))?;
    assert!(request("rebound.example.com", "/", "")?.ends_with("site home"));
    assert!(request("www.example.com", "/fileupload/photo.png", "")?.ends_with("photo"));
    assert!(!root.join("42").exists());

    record["aliases"] = json!([]);
    update("sync", record)?;
    assert!(request("www.example.com", "/", "")?.ends_with("网站不存在"));
    Ok(())
}
