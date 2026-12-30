package com.xnx3.wangmarket.plugin.ssl;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.xnx3.j2ee.pluginManage.PluginManage;
import com.xnx3.j2ee.pluginManage.PluginRegister;

/** 总管始终能看到开通说明。只有启用 HTTPS 的平台向站长提供查询入口。 */
@Component("sslPlugin")
@PluginRegister(id = "ssl", menuTitle = "SSL管理", menuHref = "/plugin/ssl/index.do",
        applyToSuperAdmin = true, version = "1.0", versionMin = "8.0",
        intro = "自动申请和续期网站证书，查看各域名的 HTTPS 启用状态。")
public class Plugin {
    @Value("${https.enabled:false}")
    private boolean enabled;

    @EventListener(ApplicationReadyEvent.class)
    public void registerMenu() {
        // 框架可能在数据库就绪后再次扫描注解。按开关单独注册站长菜单，避免关闭后被重新加入。
        if (enabled) {
            PluginManage.cmsSiteClassManage.put("ssl", Plugin.class.getAnnotation(PluginRegister.class));
        } else {
            PluginManage.cmsSiteClassManage.remove("ssl");
        }
    }
}
