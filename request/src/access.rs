use std::fs::OpenOptions;
use std::io::{self, Write};
use std::net::IpAddr;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, AtomicU8, Ordering};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError, SyncSender};
use std::sync::Arc;
use std::time::{Duration, Instant};

use chrono::{Local, NaiveDate};
use hyper::{header, Request};
use serde::Serialize;

use crate::traffic::Traffic;

const BATCH_SIZE: usize = 50;
const MAX_WAIT: Duration = Duration::from_secs(60);
const HEALTHY: u8 = 0;
const DISK_FULL: u8 = 1;
const WRITE_FAILED: u8 = 2;

// 每行一个 JSON 对象，使用序列化器转义来自请求的引号和换行。
#[derive(Default, Serialize)]
#[serde(rename_all = "camelCase")]
struct Record {
    #[serde(skip)]
    day: NaiveDate,
    time: i64,
    site_id: u32,
    domain: String,
    path: String,
    ip: String,
    method: String,
    status: u16,
    bytes: u64,
    user_agent: String,
    referer: String,
}

pub struct Access {
    pub traffic: Arc<Traffic>,
    logs: SyncSender<(Instant, Record)>,
    dropped: AtomicU64,
    health: Arc<AtomicU8>,
    // 最后一个请求端释放时自动断开，唤醒可能正在等待磁盘恢复的写入任务。
    _running: mpsc::Sender<()>,
}

/// 只有后台写入任务调用文件系统。HTTP 请求通过共享标记读取结果。
struct LogWriter {
    health: Arc<AtomicU8>,
    shutdown: Receiver<()>,
}

pub struct Visit {
    access: Arc<Access>,
    record: Record,
}

impl Access {
    pub fn start(directory: PathBuf, retention: u32) -> Arc<Self> {
        let (logs, receiver) = mpsc::sync_channel(1024);
        let (running, shutdown) = mpsc::channel();
        let health = Arc::new(AtomicU8::new(HEALTHY));
        let writer = LogWriter {
            health: Arc::clone(&health),
            shutdown,
        };
        let traffic = Arc::new(Traffic::default());
        let totals = Arc::clone(&traffic);
        // 运行时关闭时先释放请求端，写入任务读完队列及最后一批后退出。
        let log_dir = directory.clone();
        tokio::task::spawn_blocking(move || write_logs(&directory, receiver, &totals, writer));
        // 无访问或写盘暂停期间也释放过期日期。按自然日比较，兼容夏令时变化。
        let retained = Arc::clone(&traffic);
        tokio::spawn(async move {
            let mut cleaned = None;
            loop {
                let today = Local::now().date_naive();
                retained.prune(today);
                // 与写入任务独立，磁盘写满时仍可清理过期文件并释放空间。
                if retention > 0 && cleaned != Some(today) {
                    let dir = log_dir.clone();
                    if let Err(e) =
                        tokio::task::spawn_blocking(move || prune_logs(&dir, today, retention))
                            .await
                    {
                        eprintln!("清理日志任务失败：{e}");
                    }
                    cleaned = Some(today);
                }
                tokio::time::sleep(Duration::from_secs(60)).await;
            }
        });
        Arc::new(Self {
            health,
            _running: running,
            traffic,
            logs,
            dropped: AtomicU64::new(0),
        })
    }

    pub fn error(&self) -> Option<&'static str> {
        match self.health.load(Ordering::Relaxed) {
            HEALTHY => None,
            DISK_FULL => Some("Disk full"),
            _ => Some("Log write failed"),
        }
    }

    pub fn begin<B>(
        self: &Arc<Self>,
        site_id: u32,
        domain: &str,
        ip: IpAddr,
        request: &Request<B>,
    ) -> Visit {
        // 文件名与时间戳取自同一个请求时刻。URL 只记录路径，避免混入查询参数。
        let now = Local::now();
        let header = |name: header::HeaderName| {
            request
                .headers()
                .get(name)
                .map(|value| String::from_utf8_lossy(value.as_bytes()).into_owned())
                .unwrap_or_default()
        };
        Visit {
            access: Arc::clone(self),
            record: Record {
                day: now.date_naive(),
                time: now.timestamp(),
                site_id,
                domain: domain.to_owned(),
                path: request.uri().path().to_owned(),
                ip: ip.to_string(),
                method: request.method().to_string(),
                user_agent: header(header::USER_AGENT),
                referer: header(header::REFERER),
                ..Record::default()
            },
        }
    }

    fn finish(&self, record: Record) {
        // 可能在大文件传输期间进入暂停状态，此时也跳过结算。
        if self.error().is_some() {
            return;
        }
        // 下载完成时只尝试入队。磁盘跟不上时限制队列长度和告警频率。
        if self.logs.try_send((Instant::now(), record)).is_err() {
            let lost = self.dropped.fetch_add(1, Ordering::Relaxed) + 1;
            if lost.is_power_of_two() {
                eprintln!("访问日志队列不可用，累计丢弃 {lost} 条明细");
            }
        }
    }
}

impl Visit {
    pub fn set_status(&mut self, status: u16) {
        self.record.status = status;
    }

    pub fn add_bytes(&mut self, bytes: usize) {
        self.record.bytes += bytes as u64;
    }
}

// 响应流正常结束、读文件失败或客户端中断都会释放 Visit，统一结算一次。
impl Drop for Visit {
    fn drop(&mut self) {
        self.access.finish(std::mem::take(&mut self.record));
    }
}

/// 仅删除日志根目录下严格以有效日期命名的普通文件。按自然日差值计算，包含当天。
fn prune_logs(directory: &Path, today: NaiveDate, days: u32) {
    if days == 0 {
        return;
    }
    let entries = match std::fs::read_dir(directory) {
        Ok(entries) => entries,
        Err(e) => {
            eprintln!("读取日志目录失败：{e}");
            return;
        }
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        let Some(date) = name.to_str().and_then(|s| s.strip_suffix(".log")) else {
            continue;
        };
        let Ok(day) = date.parse::<NaiveDate>() else {
            continue;
        };
        if date.len() != 10
            || day.to_string() != date
            || (today - day).num_days() < i64::from(days)
            || !entry.file_type().is_ok_and(|kind| kind.is_file())
        {
            continue;
        }
        if let Err(e) = std::fs::remove_file(entry.path()) {
            eprintln!("清理访问日志 {date} 失败：{e}");
        }
    }
}

fn write_logs(
    directory: &Path,
    receiver: Receiver<(Instant, Record)>,
    traffic: &Traffic,
    writer: LogWriter,
) {
    let mut batch = Vec::with_capacity(BATCH_SIZE);
    let mut buffer = Vec::new();
    while let Ok((queued, mut record)) = receiver.recv() {
        // 从最早一条明细入队时计时，后续请求不会推迟该批的截止时间。
        loop {
            // 只有日志任务接收的明细才参与统计。队列溢出或写盘挂起时，两者一起停下。
            traffic.add(record.day, record.site_id, record.bytes);
            batch.push(record);
            if batch.len() == BATCH_SIZE {
                break;
            }
            let remaining = MAX_WAIT.saturating_sub(queued.elapsed());
            let Ok((_, next)) = receiver.recv_timeout(remaining) else {
                break;
            };
            record = next;
        }
        // 一批可能跨零点，长下载仍按请求开始的日期归档。
        batch.sort_by_key(|record| record.day);
        for rows in batch.chunk_by(|a, b| a.day == b.day) {
            buffer.clear();
            for record in rows {
                // 记录仅包含字符串和整数，内存写入完成后整批追加到磁盘。
                serde_json::to_writer(&mut buffer, record).expect("序列化访问记录");
                buffer.push(b'\n');
            }
            if !writer.append(directory, rows[0].day, &buffer) {
                return;
            }
        }
        batch.clear();
    }
}

#[derive(Default)]
struct Failures {
    last: Option<(io::ErrorKind, Option<i32>)>,
    count: u32,
}

impl Failures {
    // 用系统错误码区分相同 ErrorKind 下的不同故障。每批成功后重新计数。
    fn repeated(&mut self, error: &io::Error) -> bool {
        let key = (error.kind(), error.raw_os_error());
        if self.last != Some(key) {
            self.last = Some(key);
            self.count = 0;
        }
        self.count = self.count.saturating_add(1);
        self.count > 10
    }
}

impl LogWriter {
    /// 重试期间保留当前批次，暂停接收后续明细，因此内存统计最多领先一批。
    /// 返回 false 表示停服时磁盘仍不可写，结束任务以免阻塞进程退出。
    fn append(&self, directory: &Path, day: NaiveDate, mut remaining: &[u8]) -> bool {
        let path = directory.join(format!("{day}.log"));
        let mut failures = Failures::default();
        while let Err(error) = append_remaining(&path, &mut remaining) {
            let paused = self.health.load(Ordering::Relaxed) != HEALTHY;
            let delay = if paused || failures.repeated(&error) {
                // 日志目录所在的文件系统可能单独挂载。使用普通账号可分配的块和 inode 数。
                let full = rustix::fs::statvfs(directory)
                    .is_ok_and(|fs| fs.f_bavail == 0 || (fs.f_files > 0 && fs.f_favail == 0));
                self.health.store(
                    if full { DISK_FULL } else { WRITE_FAILED },
                    Ordering::Relaxed,
                );
                Duration::from_secs(60)
            } else {
                Duration::from_secs(1)
            };
            eprintln!(
                "追加访问日志 {} 失败：{error}，{} 秒后重试",
                path.display(),
                delay.as_secs()
            );
            if self.shutdown.recv_timeout(delay) != Err(RecvTimeoutError::Timeout) {
                return false;
            }
        }
        // 只有实际补写完本批剩余内容才恢复，避免仅凭可用空间误判。
        self.health.store(HEALTHY, Ordering::Relaxed);
        true
    }
}

fn append_remaining(path: &Path, remaining: &mut &[u8]) -> io::Result<()> {
    let mut file = OpenOptions::new()
        .create(true)
        .append(true)
        .mode(0o640)
        .open(path)?;
    // 磁盘可能在批次中途写满。保留未写入的后缀，防止重试重复追加前半批。
    while !remaining.is_empty() {
        match file.write(remaining) {
            Ok(0) => return Err(io::ErrorKind::WriteZero.into()),
            Ok(n) => *remaining = &remaining[n..],
            Err(error) if error.kind() == io::ErrorKind::Interrupted => continue,
            Err(error) => return Err(error),
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{fs, thread};

    #[test]
    fn retention_preserves_non_logs_and_calendar_boundary() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let dir = temp.path();
        let today = NaiveDate::from_ymd_opt(2026, 12, 27).unwrap();
        for name in [
            "2026-11-27.log",
            "2026-11-28.log",
            "2026-02-30.log",
            "2026-01-01.log.bak",
            "2026-12-27.log",
        ] {
            fs::write(dir.join(name), b"test")?;
        }
        fs::create_dir(dir.join("2026-01-01.log"))?;
        std::os::unix::fs::symlink("2026-12-27.log", dir.join("2026-01-02.log"))?;
        prune_logs(dir, today, 0);
        assert_eq!(fs::read_dir(dir)?.count(), 7);
        prune_logs(dir, today, 30);
        assert!(!dir.join("2026-11-27.log").exists());
        assert_eq!(fs::read_dir(dir)?.count(), 6);
        prune_logs(dir, today, 1);
        assert!(!dir.join("2026-11-28.log").exists());
        assert!(dir.join("2026-12-27.log").exists());
        assert_eq!(fs::read_dir(dir)?.count(), 5);
        Ok(())
    }

    #[test]
    fn flushes_at_fifty_or_one_minute_and_drains_the_last_batch() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let directory = temp.path().to_owned();
        let file = directory.join("2026-05-02.log");
        let (sender, receiver) = mpsc::sync_channel(0);
        let (_running, shutdown) = mpsc::channel();
        let writer = thread::spawn(move || {
            write_logs(
                &directory,
                receiver,
                &Traffic::default(),
                LogWriter {
                    health: Arc::default(),
                    shutdown,
                },
            )
        });
        let record = || Record {
            day: NaiveDate::from_ymd_opt(2026, 5, 2).unwrap(),
            ..Record::default()
        };
        let wait_for = |lines| {
            for _ in 0..200 {
                if fs::read_to_string(&file)
                    .unwrap_or_default()
                    .lines()
                    .count()
                    == lines
                {
                    return;
                }
                thread::sleep(Duration::from_millis(10));
            }
            panic!("未写出预期的 {lines} 条访问日志");
        };
        for _ in 0..49 {
            sender.send((Instant::now(), record())).unwrap();
        }
        assert!(!file.exists());
        sender.send((Instant::now(), record())).unwrap();
        wait_for(50);
        // 模拟最早一条已等待 60 秒，即使没有下一次请求也必须及时写出。
        sender
            .send((Instant::now() - Duration::from_secs(60), record()))
            .unwrap();
        wait_for(51);
        sender.send((Instant::now(), record())).unwrap();
        sender
            .send((
                Instant::now(),
                Record {
                    day: NaiveDate::from_ymd_opt(2026, 5, 3).unwrap(),
                    ..record()
                },
            ))
            .unwrap();
        drop(sender);
        writer.join().unwrap();
        assert_eq!(fs::read_to_string(file)?.lines().count(), 52);
        assert_eq!(
            fs::read_to_string(temp.path().join("2026-05-03.log"))?
                .lines()
                .count(),
            1
        );
        Ok(())
    }

    #[test]
    fn only_eleven_consecutive_identical_errors_trigger_the_check() {
        let mut failures = Failures::default();
        for code in [28, 13] {
            for _ in 0..10 {
                assert!(!failures.repeated(&io::Error::from_raw_os_error(code)));
            }
        }
        assert!(failures.repeated(&io::Error::from_raw_os_error(13)));
    }

    #[tokio::test]
    async fn paused_requests_skip_logs_and_totals_until_the_batch_is_written() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let access = Access::start(temp.path().into(), 30);
        let (_, shutdown) = mpsc::channel();
        let writer = LogWriter {
            health: Arc::clone(&access.health),
            shutdown,
        };
        let day = Local::now().date_naive();
        for (status, message) in [(DISK_FULL, "Disk full"), (WRITE_FAILED, "Log write failed")] {
            access.health.store(status, Ordering::Relaxed);
            assert_eq!(access.error(), Some(message));
            access.finish(Record {
                day,
                site_id: 1,
                bytes: 77,
                ..Record::default()
            });
            assert!(writer.append(temp.path(), day, b"{}\n"));
            assert_eq!(access.error(), None);
        }
        let traffic = Arc::clone(&access.traffic);
        drop(access);
        assert!(traffic.list(None, vec![])?.is_empty());
        assert_eq!(
            std::fs::read_to_string(temp.path().join(format!("{day}.log")))?,
            "{}\n{}\n"
        );
        Ok(())
    }
}
