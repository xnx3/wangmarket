package com.xnx3.wangmarket.admin.util;

import java.io.File;
import java.util.Map;
import java.util.Collections;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.Function;
import com.xnx3.j2ee.util.ConsoleUtil;
import com.xnx3.wangmarket.admin.cache.generateSite.GenerateHtmlInterface;
import com.xnx3.wangmarket.admin.pluginManage.interfaces.manage.GenerateHtmlStorateInterfaceManage;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import com.xnx3.j2ee.util.AttachmentUtil;
import com.xnx3.j2ee.util.SpringUtil;
import com.xnx3.j2ee.vo.BaseVO;
import com.xnx3.wangmarket.admin.entity.News;
import com.xnx3.wangmarket.admin.entity.Site;
import com.xnx3.wangmarket.admin.service.impl.SeparatedSitePublisher;
import com.xnx3.wangmarket.system.PublishUtil;
import cn.zvo.fileupload.StorageInterface;
import cn.zvo.fileupload.storage.local.LocalStorage;

/** 与整站发布共用站点、存储方式和路径规则。清理范围始终是单个 HTML。 */
public final class NewsFileUtil {
    private NewsFileUtil() { }

    // 每个栏目只排一个内存任务，避免上万条信息创建上万个线程或远程连接。
    private static final Executor CLEANUP = Executors.newSingleThreadExecutor(task -> {
        Thread worker = new Thread(task, "column-html-cleanup");
        worker.setDaemon(true);
        return worker;
    });

    public static BaseVO deleteHtmlPage(News news, String pageName) {
        try {
            Site site = SpringUtil.getSqlService().findById(Site.class, news.getSiteid());
            return deleteHtmlPage(site, pageName);
        } catch (RuntimeException e) {
            return BaseVO.failure("读取文章所属站点失败：" + e.getMessage());
        }
    }

    /** 同步删除单页，汇总每个发布位置的失败原因，交给原请求提示。 */
    public static BaseVO deleteHtmlPage(Site site, String pageName) {
        StringBuilder errors = new StringBuilder();
        deletePages(site, Collections.singletonMap(0, pageName), errors);
        return errors.length() == 0 ? BaseVO.success() : BaseVO.failure(errors.toString());
    }

    /** 调用方在数据库提交后交出清单。工作线程只依赖站点和页面信息，不读取请求会话。 */
    public static void queueColumn(Site site, int columnId, Map<Integer, String> pages) {
        if (pages.isEmpty()) {
            return;
        }
        try {
            CLEANUP.execute(() -> {
                try {
                    deletePages(site, pages, null);
                } catch (RuntimeException e) {
                    ConsoleUtil.error("站点 " + site.getId() + " 栏目 " + columnId + " 清理异常：" + e);
                }
            });
        } catch (RuntimeException e) {
            ConsoleUtil.error("站点 " + site.getId() + " 栏目 " + columnId + " 启动清理失败：" + e);
        }
    }

    private static void deletePages(Site site, Map<Integer, String> pages, StringBuilder errors) {
        if (site == null || site.getId() == null || site.getId() <= 0) {
            report(errors, "无法确定页面所属站点");
            return;
        }
        String prefix = "site/" + site.getId() + "/";
        // 先删云端，避免旧站在本地删除后又从云端取回旧页。某个位置失败仍清理另一份。
        try {
            if (PublishUtil.getPublishType(site) == PublishUtil.TYPE_CUSTOM) {
                GenerateHtmlInterface writer = GenerateHtmlStorateInterfaceManage.getGenerateHtmlInterfaceImpl(null, site);
                if (writer == null) {
                    throw new IllegalStateException("找不到单站存储插件");
                }
                remove(site, pages, "单站存储", writer::deleteHtmlFile, errors);
            } else {
                StorageInterface storage = AttachmentUtil.getStorageMode();
                if (!(storage instanceof LocalStorage)) {
                    remove(site, pages, "共享云存储", filename -> {
                        com.xnx3.BaseVO result = storage.delete(prefix + filename);
                        if (result == null) {
                            return BaseVO.failure("存储接口未返回结果");
                        }
                        return result.getResult() == com.xnx3.BaseVO.SUCCESS
                                ? BaseVO.success() : BaseVO.failure(result.getInfo());
                    }, errors);
                }
            }
        } catch (Exception e) {
            report(errors, "站点 " + site.getId() + " 获取云端存储失败：" + e);
        }
        if (PublishUtil.getConfig().type == PublishUtil.TYPE_SEO) {
            try {
                SeparatedSitePublisher.withPageDelete(delete -> remove(site, pages, "网站服务器",
                        filename -> SeparatedSitePublisher.deletePublishedPage(site, filename, delete), errors));
            } catch (Exception e) {
                report(errors, "站点 " + site.getId() + " 连接网站服务器失败：" + e);
            }
        } else {
            remove(site, pages, "网站服务器", filename -> deleteLocal(SeparatedSitePublisher.WEB_ROOT,
                    site.getId() + "/" + filename), errors);
        }
    }

    /** 逐个验证和删除，单个文件错误不影响后续页面。异步任务只写日志，避免在内存拼接大量错误。 */
    static void remove(Site site, Map<Integer, String> pages, String destination,
            Function<String, BaseVO> delete, StringBuilder errors) {
        pages.forEach((id, name) -> {
            String error = SitePageUtil.relativePathError(name, "HTML 页面名称");
            if (error == null && name.contains("/")) {
                error = "页面名不能包含目录";
            }
            if (error == null) {
                try {
                    BaseVO result = delete.apply(name + ".html");
                    if (result != null && result.getResult() == BaseVO.SUCCESS) {
                        return;
                    }
                    error = result == null ? "删除接口未返回结果" : result.getInfo();
                } catch (RuntimeException e) {
                    error = e.toString();
                }
            }
            String message = destination + " " + name + ".html：" + error;
            report(errors, errors == null ? "站点 " + site.getId() + " 文章 " + id + " " + message : message);
        });
    }

    private static void report(StringBuilder errors, String message) {
        if (errors == null) {
            ConsoleUtil.error(message);
        } else {
            errors.append(message).append("；");
        }
    }

    static BaseVO deleteLocal(String localRoot, String storagePath) {
        try {
            SitePageUtil.checkLocalPath(localRoot, storagePath);
            Path target = new File(localRoot + storagePath).toPath().toAbsolutePath().normalize();
            BasicFileAttributes attributes;
            try {
                attributes = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            } catch (NoSuchFileException e) {
                return BaseVO.success();
            }
            if (!attributes.isRegularFile()) {
                return BaseVO.failure("目标是目录或其他非普通文件；文章文件清理仅允许删除单个普通文件");
            }
            Files.deleteIfExists(target);
            return BaseVO.success();
        } catch (Exception e) {
            return BaseVO.failure(e.toString());
        }
    }
}
