package com.xnx3.wangmarket.admin.util;

import java.net.URI;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.xnx3.j2ee.util.AttachmentUtil;
import com.xnx3.j2ee.util.SystemUtil;
import com.xnx3.wangmarket.admin.entity.Site;
import com.xnx3.wangmarket.system.PublishUtil;

import cn.zvo.fileupload.storage.local.LocalStorage;

/** 编辑器在后台域名下运行。分离部署的附件保存为站点根路径，编辑时通过公共附件入口预览。 */
public final class EditorAttachment {
    private static final String ROOT = "/fileupload/news/";
    private static final Pattern TAG = Pattern.compile("(?i)<(?:img|a|video|audio|source|embed)\\b[^<>]*>");
    private static final Pattern ATTRIBUTE = Pattern.compile("(?i)\\s(?:_?src|href|poster)\\s*=\\s*['\"]");

    private EditorAttachment() {}

    /** 仅由本地上传成功分支调用，保留发布端已经编码过的文件路径。 */
    public static String uploaded(Site site, String url) {
        if (url == null) {
            return null;
        }
        if (PublishUtil.getPublishType(site) == PublishUtil.TYPE_SEO) {
            int start = url.indexOf(ROOT);
            if (start >= 0) {
                return previewBase(site) + url.substring(start);
            }
        }
        return followProtocol(url);
    }

    private static String followProtocol(String url) {
        return url.replaceFirst("(?i)^https?:", "");
    }

    private static String previewBase(Site site) {
        String cdn = SystemUtil.get("ATTACHMENT_FILE_URL");
        if (cdn != null && !cdn.trim().isEmpty()) {
            String base = followProtocol(cdn.trim()).replaceFirst("/+$", "");
            try {
                if (base.startsWith("//") && URI.create(base).getHost() != null) {
                    return base + "/site/" + site.getId();
                }
            } catch (IllegalArgumentException ignored) {
                // 旧配置不是有效的独立附件入口，沿用站点公开地址。
            }
        }
        return followProtocol(DomainUtil.publicUrl(site)).replaceFirst("/+$", "");
    }

    public static String content(Site site, String html, boolean editing) {
        if (html == null || !html.contains(ROOT) || PublishUtil.getPublishType(site) != PublishUtil.TYPE_SEO
                || !(AttachmentUtil.getStorageMode() instanceof LocalStorage)) {
            return html;
        }
        return rewrite(html, previewBase(site), editing);
    }

    /** 只替换资源属性值起始处的精确前缀。保留正文文字、历史绝对地址和其他站点的链接。 */
    static String rewrite(String html, String base, boolean editing) {
        String from = editing ? ROOT : base + ROOT;
        String to = editing ? base + ROOT : ROOT;
        Matcher tags = TAG.matcher(html);
        StringBuilder output = new StringBuilder(html.length());
        int copied = 0;
        while (tags.find()) {
            Matcher attributes = ATTRIBUTE.matcher(html).region(tags.start(), tags.end());
            while (attributes.find()) {
                int start = attributes.end();
                if (html.startsWith(from, start)) {
                    output.append(html, copied, start).append(to);
                    copied = start + from.length();
                }
            }
        }
        return output.append(html, copied, html.length()).toString();
    }
}
