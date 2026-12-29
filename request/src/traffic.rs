use std::collections::BTreeMap;
use std::io;
use std::sync::Mutex;

use chrono::{Local, NaiveDate};
use serde::{Deserialize, Serialize};

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Usage {
    pub site_id: u32,
    pub bytes: u64,
}

/// 只存本次运行的站点日累计值。日期和日志使用相同的请求开始时间。
#[derive(Default)]
pub struct Traffic {
    days: Mutex<BTreeMap<NaiveDate, BTreeMap<u32, u64>>>,
}

fn recent(date: NaiveDate, today: NaiveDate) -> bool {
    (0..3).contains(&(today - date).num_days())
}

impl Traffic {
    pub fn add(&self, date: NaiveDate, site_id: u32, bytes: u64) {
        if bytes == 0 {
            return;
        }
        // 日志任务是唯一的写入方。锁仅用于与本机管理命令共享数据，文件写入期间不持锁。
        let mut days = self.days.lock().unwrap();
        *days.entry(date).or_default().entry(site_id).or_default() += bytes;
    }

    pub fn prune(&self, today: NaiveDate) {
        self.days
            .lock()
            .unwrap()
            .retain(|&date, _| recent(date, today));
    }

    pub fn list(&self, date: Option<&str>, site_ids: Vec<u32>) -> io::Result<Vec<Usage>> {
        let today = Local::now().date_naive();
        let date = match date {
            None => today,
            Some(text) => text
                .parse::<NaiveDate>()
                .ok()
                .filter(|date| date.to_string() == text)
                .ok_or_else(|| io::Error::other("请输入 YYYY-MM-DD 格式的有效日期"))?,
        };
        if !recent(date, today) {
            return Err(io::Error::other(
                "只能查询公网服务器本地日期的今天、昨天或前天",
            ));
        }
        // 未产生流量的在册站点也返回零。当天解绑的站点仍保留其原有用量。
        let mut totals = self
            .days
            .lock()
            .unwrap()
            .get(&date)
            .cloned()
            .unwrap_or_default();
        for id in site_ids {
            totals.entry(id).or_default();
        }
        Ok(totals
            .into_iter()
            .map(|(site_id, bytes)| Usage { site_id, bytes })
            .collect())
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use chrono::Days;
    use std::thread;

    #[test]
    fn keeps_three_calendar_days_and_counts_concurrent_requests() -> io::Result<()> {
        let traffic = Traffic::default();
        let today = Local::now().date_naive();
        let oldest = today - Days::new(2);
        let expired = today - Days::new(3);
        traffic.add(expired, 42, 12);
        traffic.add(oldest, 42, 34);
        traffic.add(today - Days::new(1), 42, 56);
        thread::scope(|scope| {
            for _ in 0..8 {
                scope.spawn(|| {
                    for _ in 0..1000 {
                        traffic.add(today, 42, 10);
                    }
                });
            }
        });
        traffic.prune(today);
        assert_eq!(traffic.days.lock().unwrap().len(), 3);
        let rows = traffic.list(None, vec![42, 1])?;
        assert_eq!((rows[0].site_id, rows[0].bytes), (1, 0));
        assert_eq!((rows[1].site_id, rows[1].bytes), (42, 80_000));
        let old = traffic.list(Some(&oldest.to_string()), vec![])?;
        assert_eq!((old[0].site_id, old[0].bytes), (42, 34));
        for date in [expired, today + Days::new(1)] {
            assert!(traffic.list(Some(&date.to_string()), vec![]).is_err());
        }
        Ok(())
    }
}
