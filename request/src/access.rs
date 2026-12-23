use std::fs::OpenOptions;
use std::io::{self, Write};
use std::net::IpAddr;
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{self, Receiver, SyncSender};
use std::sync::Arc;
use std::time::{Duration, Instant};

use chrono::{Local, NaiveDate};
use hyper::{header, Request};
use serde::Serialize;

use crate::traffic::Traffic;

const BATCH_SIZE: usize = 50;
const MAX_WAIT: Duration = Duration::from_secs(60);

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
}

pub struct Visit {
    access: Arc<Access>,
    record: Record,
}

impl Access {
    pub fn start(directory: PathBuf) -> Arc<Self> {
        let (logs, receiver) = mpsc::sync_channel(1024);
        let traffic = Arc::new(Traffic::default());
        let totals = Arc::clone(&traffic);
        // 运行时关闭时先释放请求端，写入任务读完队列及最后一批后退出。
        tokio::task::spawn_blocking(move || write_logs(&directory, receiver, &totals));
        // 无访问或写盘暂停期间也释放过期日期。按自然日比较，兼容夏令时变化。
        let retained = Arc::clone(&traffic);
        tokio::spawn(async move {
            loop {
                tokio::time::sleep(Duration::from_secs(60)).await;
                retained.prune(Local::now().date_naive());
            }
        });
        Arc::new(Self {
            traffic,
            logs,
            dropped: AtomicU64::new(0),
        })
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

fn write_logs(directory: &Path, receiver: Receiver<(Instant, Record)>, traffic: &Traffic) {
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
            let path = directory.join(format!("{}.log", rows[0].day));
            if let Err(error) = append(&path, &buffer) {
                eprintln!(
                    "追加访问日志 {} 失败，丢失最多 {} 条：{error}",
                    path.display(),
                    rows.len()
                );
            }
        }
        batch.clear();
    }
}

fn append(path: &Path, bytes: &[u8]) -> io::Result<()> {
    let mut file = OpenOptions::new()
        .create(true)
        .append(true)
        .mode(0o640)
        .open(path)?;
    file.write_all(bytes)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{fs, thread};

    #[test]
    fn flushes_at_fifty_or_one_minute_and_drains_the_last_batch() -> io::Result<()> {
        let temp = tempfile::tempdir()?;
        let directory = temp.path().to_owned();
        let file = directory.join("2026-05-02.log");
        let (sender, receiver) = mpsc::sync_channel(0);
        let writer = thread::spawn(move || write_logs(&directory, receiver, &Traffic::default()));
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
}
