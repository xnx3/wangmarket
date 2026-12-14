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
        Integer type = ActionMap.mapping.get(action);
        Site site = SessionUtil.getSite();
        if (type != null && writesAttachment(type)) {
            String domainError = PublishUtil.getAttachmentUploadError(site);
            if (domainError != null) {
                return result(domainError);
            }
        }
        if ("uploadimage".equals(action) || "uploadscrawl".equals(action)) {
            // 先由编辑器完成登录、上传权限和文件校验，再处理本次上传的成功回包。
            String response = super.invoke();
            if (site == null) {
                return response;
            }
            return syncImageResponse(response, url -> {
                FileUpload editorUpload = ConfigManager.getFileUpload();
                if (!editorUpload.isStorage(LocalStorage.class)) {
                    return url;
                }
                String path = imageStoragePath(url, editorUpload.getDomain(),
                        com.baidu.qikemi.packages.utils.SystemUtil.getProjectName());
                // UEditor 1.4 的本地文件写到 ConfigManager 的根目录下。
                String localRoot = new File(getConfigRoot()).getPath() + File.separator;
                return SeparatedSitePublisher.syncUploadedNewsImage(site.getId(), path, url, localRoot);
            });
        }
        if (!ActionMap.mapping.containsKey(action) || ActionMap.getType(action) != ActionMap.CATCH_IMAGE) {
            return super.invoke();
        }
        if (!SessionUtil.isLogin()) {
            return result("请先登陆");
        }
        int requested = 0;
        int succeeded = 0;
        String outcome = "失败";
        FileUpload editorUpload = ConfigManager.getFileUpload();
        String localRoot = new File(getConfigRoot()).getPath() + File.separator;
        String editorDomain = editorUpload.getDomain();
        String projectName = com.baidu.qikemi.packages.utils.SystemUtil.getProjectName();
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
                        JSONObject item = capture.capture(source);
                        if ("SUCCESS".equals(item.optString("state")) && site != null
                                && editorUpload.isStorage(LocalStorage.class)) {
                            String originalUrl = item.optString("url");
                            String path = imageStoragePath(originalUrl, editorDomain, projectName);
                            String publicUrl = SeparatedSitePublisher.syncUploadedNewsImage(
                                    site.getId(), path, originalUrl, localRoot);
                            item.put("url", publicUrl);
                        }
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

    /** 图片、涂鸦、视频、附件和抓取图片都会写出文件，配置和列表动作不需要域名。 */
    static boolean writesAttachment(int type) {
        return type == ActionMap.UPLOAD_IMAGE || type == ActionMap.UPLOAD_SCRAWL
                || type == ActionMap.UPLOAD_VIDEO || type == ActionMap.UPLOAD_FILE || type == ActionMap.CATCH_IMAGE;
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
    static String imageStoragePath(String url, String domain, String projectName) {
        if (url != null && url.startsWith("/")) {
            return url.substring(1);
        }
        if (url == null || domain == null || projectName == null) {
            return null;
        }
        String prefix = domain + projectName;
        return url.startsWith(prefix) ? url.substring(prefix.length()) : null;
    }

    static String syncImageResponse(String response, ImageSync sync) {
        JSONObject image = new JSONObject(response);
        if (!"SUCCESS".equals(image.optString("state"))) {
            return response;
        }
        String originalUrl = image.optString("url");
        try {
            String publicUrl = sync.upload(originalUrl);
            return originalUrl.equals(publicUrl) ? response : image.put("url", publicUrl).toString();
        } catch (IOException e) {
            return new JSONObject().put("state", e.getMessage()).toString();
        }
    }

    @FunctionalInterface
    interface ImageSync {
        String upload(String originalUrl) throws IOException;
    }

    private static String result(String message) {
        return new JSONObject().put("state", message).put("list", new JSONArray()).toString();
    }
}
