package com.xnx3.wangmarket.system;

import org.springframework.stereotype.Component;

import com.xnx3.j2ee.util.ApplicationPropertiesUtil;
import com.xnx3.wangmarket.admin.entity.Site;

/**
 * 提供整套 WangMarket 安装共用的部署模式。
 * Spring 启动时加载本组件，复用现有的 application.properties 读取逻辑。
 */
@Component
public final class DeploymentMode {
	private static final String PROPERTY = "wangmarket.deployment.mode";

	// 类加载时完成校验并保存结果，确保其他组件即使先调用也能取得正确的模式。
	private static volatile boolean separated = parseMode(ApplicationPropertiesUtil.getProperty(PROPERTY));

	/**
	 * @return 网站访问与管理后台分离时返回 true，同机部署时返回 false
	 */
	public static boolean isSeparated() {
		return separated;
	}

	/**
	 * 判断站点是否显式选择了自己的发布目标。站点会将旧数据中的空值视为默认存储。
	 * 已安装的网站分离插件也会为默认站点返回写入器，因此须以站点设置为准。
	 */
	public static boolean hasCustomPublishTarget(Site site) {
		return site != null && !Site.GENERATE_HTML_STORAGE_TYPE_DEFAULT.equals(site.getGenerateHtmlStorageType());
	}

	/** 全局分离部署只决定使用默认发布目标的站点是否走 SEO 整站发布。 */
	public static boolean usesSeoPublisher(Site site) {
		return usesSeoPublisher(site, isSeparated());
	}

	static boolean usesSeoPublisher(Site site, boolean separatedMode) {
		return separatedMode && !hasCustomPublishTarget(site);
	}

	/**
	 * 缺少配置时兼容旧安装。已填写的值必须是有效模式，避免误用同机部署。
	 */
	static boolean parseMode(String mode) {
		if (mode == null || "combined".equals(mode)) {
			return false;
		}
		if ("separated".equals(mode)) {
			return true;
		}
		throw new IllegalArgumentException(PROPERTY + " 只能设置为 combined 或 separated");
	}
}
