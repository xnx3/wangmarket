use std::fs::File;
use std::io::{self, BufReader, BufWriter, Write};
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};
use std::time::Duration;

use chrono::{Local, Timelike};
use rustix::fs::{openat, statat, AtFlags, Dir, FileType, Mode, OFlags};
use rustix::io::Errno;
use serde::{Deserialize, Serialize};

use crate::traffic::Usage;

/// date 表示公网机实际扫描日。插件用当日凌晨的空间结算前一天，不能将过期文件当作今天的结果。
#[derive(Deserialize, Serialize)]
struct Snapshot {
    date: String,
    sites: Vec<Usage>,
}

pub fn path(state: &Path) -> PathBuf {
    state.with_file_name("storage.json")
}

/// 独立线程串行扫描，不占用 HTTP、站点管理或日志线程。重启从完整快照判断是否已经采集。
pub fn start(root: File, path: PathBuf) -> io::Result<()> {
    std::thread::Builder::new()
        .name("site-storage".into())
        .spawn(move || {
            let mut completed = File::open(&path)
                .ok()
                .and_then(|file| serde_json::from_reader::<_, Snapshot>(BufReader::new(file)).ok())
                .map(|snapshot| snapshot.date);
            loop {
                let now = Local::now();
                let day = now.date_naive().to_string();
                if now.hour() >= 1 && completed.as_ref() != Some(&day) {
                    match collect(&root, &path, &day) {
                        Ok(()) => completed = Some(day),
                        Err(error) => {
                            eprintln!("统计网站空间失败：{error}，30 分钟后重试");
                            std::thread::sleep(Duration::from_secs(1800));
                            continue;
                        }
                    }
                }
                std::thread::sleep(Duration::from_secs(60));
            }
        })?;
    Ok(())
}

const DIRECTORY: OFlags = OFlags::RDONLY
    .union(OFlags::DIRECTORY)
    .union(OFlags::NOFOLLOW)
    .union(OFlags::CLOEXEC);

/// 直接按磁盘上的编号目录统计，开机时无需等待 Java 导入站点。冻结和欠费期间仍占用空间。
fn collect(root: &File, path: &Path, day: &str) -> io::Result<()> {
    let mut sites = Vec::new();
    for entry in Dir::read_from(root)? {
        let entry = entry?;
        let name = entry.file_name();
        let Some(id) = name.to_str().ok().and_then(|s| s.parse::<u32>().ok()) else {
            continue;
        };
        if id == 0 || name.to_bytes() != id.to_string().as_bytes() {
            continue;
        }
        let directory = match openat(root, name, DIRECTORY, Mode::empty()) {
            Ok(fd) => File::from(fd),
            Err(Errno::NOENT | Errno::NOTDIR | Errno::LOOP) => continue,
            Err(e) => return Err(e.into()),
        };
        let bytes =
            size(&directory).map_err(|e| io::Error::new(e.kind(), format!("站点 {id}：{e}")))?;
        sites.push(Usage { site_id: id, bytes });
    }
    sites.sort_unstable_by_key(|s| s.site_id);
    // 临时文件和正式文件在同一目录，读者只能看到完整的一版。沿用管理账号的属组读取权限。
    let mut temp = tempfile::NamedTempFile::new_in(path.parent().unwrap())?;
    temp.as_file()
        .set_permissions(std::fs::Permissions::from_mode(0o640))?;
    {
        let mut out = BufWriter::new(temp.as_file_mut());
        serde_json::to_writer(
            &mut out,
            &Snapshot {
                date: day.to_owned(),
                sites,
            },
        )?;
        out.flush()?;
    }
    temp.as_file().sync_all()?;
    temp.persist(path)?;
    Ok(())
}

/// 只取普通文件逻辑长度。相对已打开的目录逐级读取，跳过符号链接和扫描中被删除的文件。
fn size(dir: &File) -> io::Result<u64> {
    let mut total = 0u64;
    for entry in Dir::read_from(dir)? {
        let entry = entry?;
        let name = entry.file_name();
        if matches!(name.to_bytes(), b"." | b"..") {
            continue;
        }
        let stat = match statat(dir, name, AtFlags::SYMLINK_NOFOLLOW) {
            Ok(meta) => meta,
            Err(Errno::NOENT) => continue,
            Err(e) => return Err(e.into()),
        };
        let bytes = match FileType::from_raw_mode(stat.st_mode) {
            FileType::RegularFile => stat.st_size as u64,
            FileType::Directory => match openat(dir, name, DIRECTORY, Mode::empty()) {
                Ok(fd) => size(&File::from(fd))?,
                Err(Errno::NOENT | Errno::NOTDIR | Errno::LOOP) => continue,
                Err(e) => return Err(e.into()),
            },
            _ => continue,
        };
        total = total
            .checked_add(bytes)
            .ok_or_else(|| io::Error::other("站点文件总大小溢出"))?;
    }
    Ok(total)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::os::unix::fs::symlink;

    #[test]
    fn counts_each_site_once_and_replaces_only_a_complete_day() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let root = temp.path().join("site");
        fs::create_dir_all(root.join("42/news"))?;
        fs::create_dir(root.join("3"))?;
        fs::create_dir(root.join("042"))?;
        fs::create_dir(root.join("backup"))?;
        fs::write(root.join("42/index.html"), b"hello")?;
        File::create(root.join("42/news/movie.mp4"))?.set_len(5_000_000_000)?;
        symlink(root.join("42"), root.join("9"))?;
        symlink(root.join("42/index.html"), root.join("42/news/link"))?;
        symlink(&root, root.join("42/news/back"))?;
        let root = File::open(root)?;
        let output = path(&temp.path().join("sites.json"));
        collect(&root, &output, "2026-12-29")?;
        let previous = fs::read(&output)?;
        let report: serde_json::Value = serde_json::from_slice(&previous)?;
        assert_eq!(
            report,
            serde_json::json!({
                "date":"2026-12-29",
                "sites":[{"siteId":3,"bytes":0},{"siteId":42,"bytes":5_000_000_005u64}]
            })
        );
        // 模拟扫描根目录不可用，失败不能把昨日完整结果覆盖为空文件。
        assert!(collect(&File::open(&output)?, &output, "2026-12-30").is_err());
        assert_eq!(fs::read(&output)?, previous);
        collect(&root, &output, "2026-12-30")?;
        let updated: Snapshot = serde_json::from_slice(&fs::read(output)?)?;
        assert_eq!(updated.date, "2026-12-30");
        assert_eq!(updated.sites.len(), 2);
        Ok(())
    }
}
