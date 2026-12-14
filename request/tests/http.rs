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
    let address = TcpListener::bind("127.0.0.1:0")?.local_addr()?;
    let socket = temp.path().join("control.sock");
    let application = || {
        let mut cmd = Command::new(env!("CARGO_BIN_EXE_wangmarket-seo-public"));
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
    let request = |host: &str, target: &str, range: &str| -> io::Result<String> {
        let mut connection = TcpStream::connect(address)?;
        connection.set_read_timeout(Some(Duration::from_secs(5)))?;
        write!(
            connection,
            "GET {target} HTTP/1.1\r\nHost: {host}\r\nConnection: close\r\n{range}\r\n"
        )?;
        let mut response = String::new();
        connection.read_to_string(&mut response)?;
        Ok(response)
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

    record["expires_at"] = json!(1);
    update("sync", record.clone())?;
    assert!(request("www.example.com", "/fileupload/photo.png", "")?.ends_with("网站已到期"));
    record["frozen"] = json!(true);
    update("sync", record.clone())?;
    assert!(request("example.com", "/", "")?.ends_with("网站已冻结"));

    // 续期保留人工冻结。换绑后旧别名仍使用同一站点及附件。
    record["expires_at"] = json!(
        SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_secs()
            + 3600
    );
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
    record["aliases"] = json!([]);
    update("sync", record)?;
    assert!(request("www.example.com", "/", "")?.ends_with("网站不存在"));
    Ok(())
}
