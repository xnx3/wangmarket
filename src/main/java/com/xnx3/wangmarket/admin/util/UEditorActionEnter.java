package com.xnx3.wangmarket.admin.util;

import java.io.File;
import java.io.IOException;
import java.util.Map;
import javax.servlet.http.HttpServletRequest;
import org.json.JSONArray;
import org.json.JSONObject;
import cn.zvo.fileupload.FileUpload;
import cn.zvo.fileupload.storage.local.LocalStorage;
import com.baidu.ueditor.ActionEnter;
import com.baidu.ueditor.ConfigManager;
import com.baidu.ueditor.define.ActionMap;
import com.xnx3.j2ee.util.SystemUtil;
import com.xnx3.wangmarket.admin.entity.Site;
import com.xnx3.wangmarket.admin.service.impl.SeparatedSitePublisher;
import com.xnx3.wangmarket.admin.service.impl.SeparatedSitePublisher.AttachmentType;
import com.xnx3.wangmarket.system.PublishUtil;

/** UEditor 操作入口，保留编辑器的上传处理及远程图片的会话权限检查。 */
public class UEditorActionEnter extends ActionEnter {
    private final HttpServletRequest request;
    private final String rootPath;

    public UEditorActionEnter(HttpServletRequest request, String rootPath) {
        super(request, rootPath);
        this.request = request;
        this.rootPath = rootPath;
    }

    @Override
    public String invoke() {
        String action = request.getParameter("action");
        if ("uploadscrawl".equals(action)) {
            return result("涂鸦功能已移除，请使用图片上传");
        }
        int type = ActionMap.mapping.getOrDefault(action, -1);
        AttachmentType attachment = attachmentType(type);
        if (attachment == null) {
            return super.invoke();
        }
        Site site = SessionUtil.getSite();
        String domainError = PublishUtil.getAttachmentUploadError(site);
        if (domainError != null) {
            return result(domainError);
        }
        if (type != ActionMap.CATCH_IMAGE) {
            // 图片、附件和视频共用 UEditor 的上传流程，由编辑器按动作校验权限、后缀和大小。
            String response = super.invoke();
            if (site == null) {
                return response;
            }
            return syncUploadResponse(response, url -> {
                FileUpload editorUpload = ConfigManager.getFileUpload();
                if (!editorUpload.isStorage(LocalStorage.class)) {
                    return url;
                }
                String path = storagePath(url, editorUpload.getDomain(),
                        com.baidu.qikemi.packages.utils.SystemUtil.getProjectName());
                // UEditor 1.4 的本地文件写到 ConfigManager 的根目录下。
                String localRoot = new File(getConfigRoot()).getPath() + File.separator;
                return SeparatedSitePublisher.syncUploadedNewsAttachment(site.getId(), path, url, localRoot, attachment);
            });
        }
        // 抓图按每张图片分别同步和返回结果。
        if (!SessionUtil.isLogin()) {
            return result("请先登陆");
        }
        int requested = 0;
        int succeeded = 0;
        String outcome = "失败";
        try {
            if (!SessionUtil.isAllowUploadForUEditor()) {
                return result("不允许上传文件，可能是您允许上传的存储空间已满");
            }
            ConfigManager manager = ConfigManager.getInstance(getConfigRoot(), request.getContextPath(), request.getRequestURI());
            if (manager == null || !manager.valid()) {
                return result("配置加载失败");
            }
            Map<String, Object> config = manager.getConfig(ActionMap.CATCH_IMAGE);
            String[] sources = request.getParameterValues((String) config.get("fieldName"));
            requested = sources == null ? 0 : sources.length;
            if (requested > RemoteImageCapture.MAX_IMAGES) {
                return result("本次图片数量过多，请分批处理");
            }
            JSONArray list = new JSONArray();
            try (RemoteImageCapture capture = new RemoteImageCapture(config)) {
                if (sources != null) {
                    for (String source : sources) {
                        JSONObject item = capture.capture(source, site);
                        list.put(item);
                        if ("SUCCESS".equals(item.optString("state"))) {
                            succeeded++;
                        }
                    }
                }
            }
            outcome = "完成";
            return new JSONObject().put("state", "SUCCESS").put("list", list).toString();
        } catch (Exception e) {
            return result("图片抓取失败");
        } finally {
            ActionLogUtil.insert(request, "抓取远程图片", "请求：" + requested + "，成功：" + succeeded + "，结果：" + outcome);
        }
    }

    /** 只有写入附件的动作需要检查站点域名，配置、列表等请求直接交给编辑器。 */
    static AttachmentType attachmentType(int type) {
        switch (type) {
            case ActionMap.UPLOAD_IMAGE:
            case ActionMap.CATCH_IMAGE:
                return AttachmentType.IMAGE;
            case ActionMap.UPLOAD_FILE:
                return AttachmentType.FILE;
            case ActionMap.UPLOAD_VIDEO:
                return AttachmentType.VIDEO;
            default:
                return null;
        }
    }

    /** 与 ActionEnter 使用相同的根目录选择规则，兼容源码目录启动。 */
    private String getConfigRoot() {
        String normalized = rootPath.replace(File.separatorChar, '/');
        if (normalized.endsWith("/src/main/webapp/")) {
            String projectPath = SystemUtil.getProjectPath();
            if (projectPath.endsWith("/target/classes/")) {
                return projectPath;
            }
        }
        return rootPath;
    }

    /** 按 UEditor 的拼接方式去掉附件域名和项目名，由同步入口校验剩余的站点路径。 */
    static String storagePath(String url, String domain, String projectName) {
        if (url == null) {
            return null;
        }
        String prefix = domain + projectName;
        return url.startsWith(prefix) ? url.substring(prefix.length()) : null;
    }

    /** 保留原始文件名、类型及大小。同步失败时去掉本地地址，避免编辑器将其写入正文。 */
    static String syncUploadResponse(String response, AttachmentSync sync) {
        JSONObject upload = new JSONObject(response);
        if (!"SUCCESS".equals(upload.optString("state"))) {
            return response;
        }
        String originalUrl = upload.optString("url");
        try {
            String publicUrl = sync.upload(originalUrl);
            return originalUrl.equals(publicUrl) ? response : upload.put("url", publicUrl).toString();
        } catch (IOException e) {
            return new JSONObject().put("state", e.getMessage()).toString();
        }
    }

    @FunctionalInterface
    interface AttachmentSync {
        String upload(String originalUrl) throws IOException;
    }

    private static String result(String message) {
        return new JSONObject().put("state", message).put("list", new JSONArray()).toString();
    }
}
