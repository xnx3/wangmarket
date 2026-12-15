# Wangmarket SEO 暂缓迁移的功能

2026-12-15 决定暂缓以下五项功能。当前优先使用 Wangmarket 后台手动生成整站、通过 SSH/SFTP 发布、由 `site-request` 提供访问的流程。后续按实际需求逐项评估。

## 原项目功能与代码入口

核对版本为 `wangmarket_seo` 的 `00fe259` 和 `wangmarket` 的 `9fb9255b`。下文 Java 源码路径均相对于原项目的 `src/main/java/com/xnx3/wangmarket/`。

| 暂缓项 | 原项目入口 | 后续接手时先核对 |
| --- | --- | --- |
| AI 栏目和文章自动生成 | `seo/service/impl/SiteAdminServiceImpl.java` 的 `generateDayHTML()` | 该方法按日期筛选 AI 栏目已有文章，生成列表页和详情页。栏目创建和文章内容生成的来源需另查，原仓库包含 `wangmarket.seo.newsPublish-1.0.jar`。 |
| 每日定时增量生成和发布 | `seo/thread/PublishSharedCloudServerThread.java`、`seo/util/PublishToCloudServer.java` | 自动任务按站点和日期判断前一天是否已发布，再调用 `generateDayHTML()`。迁移时核对增量文件范围和重复执行时的处理。 |
| 多语言 HTML 自动翻译 | `seo/thread/HtmlTranslateThread.java`、`seo/util/TranslateUtil.java` 的 `translateTodayAiHtml()` | 查看语言配置、译文存放路径及翻译结果如何随增量页面一起发布。 |
| 搜索引擎主动推送 | `plugin/seo/Plugin.java`、`plugin/seo/PushThread.java`、`seo/thread/Manage.java` | `Manage.java` 中启动搜索引擎推送线程的代码已注释。原仓库另有 `wangmarket.plugin.seo-3.1.jar`，后续需核实实际触发入口及提交的网址范围。 |
| 自动运行报告及可选附件备份 | `seo/util/RunLog.java`、`seo/controller/RunLogController.java`、`seo/util/SiteUploadFile.java`、`seo/util/Backups.java` | 已定位站点运行日志的写入和查询，自动汇总报告的入口待核实。附件备份从 `uploadAttachmentBackup()` 追踪，HTML 和正文备份另见 `Backups.html()`、`Backups.text()`。 |

## 已确认的旧栏目页面处理方式

删除栏目或列表页数减少后，保留发布机上的旧栏目页和多余分页。重新生成整站时，以当前栏目生成页面链接和 `sitemap.xml`。旧文件清理不列入迁移待办。

保留文件意味着旧网址仍可直接访问。搜索引擎也可能通过历史收录记录或外部链接再次抓取这些页面。
